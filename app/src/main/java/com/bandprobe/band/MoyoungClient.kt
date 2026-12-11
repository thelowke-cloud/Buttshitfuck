package com.bandprobe.band

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

open class BandException(message: String) : Exception(message)
class BandTimeoutException(message: String) : BandException(message)

/**
 * BLE transport for Moyoung bands, both families: classic (service 0xFEEA, `FE EA` frames,
 * what Gadgetbridge speaks) and CRP (service 0xFDDA, `FD DA` frames, see CrpProtocol.kt). The
 * family is chosen from the discovered services. No UI dependencies: state is exposed as Flows, errors as
 * [BandException]s from suspend functions. Every GATT operation is serialised and has a
 * timeout, so nothing can wait forever.
 *
 * Lifecycle: [startScan] -> [connect] (discover, MTU, notifications, device info, protocol
 * detection) -> [send] / [readCharacteristic] -> [disconnect].
 */
@SuppressLint("MissingPermission") // the UI asks for BLUETOOTH_SCAN/CONNECT; SecurityException is mapped to BandException
class MoyoungClient(
    context: Context,
    val log: BleLog,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? = appContext.getSystemService(BluetoothManager::class.java)?.adapter

    // ---------------------------------------------------------------- public state

    sealed interface ConnState {
        data object Idle : ConnState
        data class Connecting(val address: String) : ConnState
        data class Setup(val step: String) : ConnState
        data object Ready : ConnState
        data class Failed(val reason: String) : ConnState
        data class Disconnected(val reason: String) : ConnState
    }

    data class DeviceInfo(
        val manufacturer: String?,
        val model: String?,
        val serial: String?,
        val firmware: String?,
        val hardware: String?,
        val software: String?,
    )

    data class LinkInfo(
        val address: String,
        val mtu: Int,
        val chunkSize: Int,
        val family: BandFamily,
        val detected: ProtocolVersion,
        val effective: ProtocolVersion,
        val writeType: String,
        val services: List<String>,
    )

    data class ScanEntry(val address: String, val name: String?, val rssi: Int, val advertisesMoyoung: Boolean) {
        val looksLikeLc116: Boolean get() = name?.contains("LC116", ignoreCase = true) == true
    }

    class Incoming(val frame: Frame, val solicited: Boolean)

    /** Which response to wait for after a write, and for how long. */
    class ResponseSpec(
        val timeoutMs: Long,
        /** If true, a missing response is not an error (set commands that may not answer). */
        val optional: Boolean = false,
        val matcher: (Frame) -> Boolean,
    ) {
        companion object {
            fun sameCmd(cmd: Int, timeoutMs: Long, optional: Boolean = false) =
                ResponseSpec(timeoutMs, optional) { it.group < 0 && it.cmd == cmd }

            /** Reply on the same group/cmd (and, for day-indexed history queries, the same day). */
            fun crp(command: Command, timeoutMs: Long, optional: Boolean = false) =
                ResponseSpec(timeoutMs, optional) { CrpProtocol.matches(it, command) }
        }
    }

    enum class VersionOverride { AUTO, V1, V2 }

    private val _state = MutableStateFlow<ConnState>(ConnState.Idle)
    val state: StateFlow<ConnState> = _state.asStateFlow()

    private val _deviceInfo = MutableStateFlow<DeviceInfo?>(null)
    val deviceInfo: StateFlow<DeviceInfo?> = _deviceInfo.asStateFlow()

    private val _link = MutableStateFlow<LinkInfo?>(null)
    val link: StateFlow<LinkInfo?> = _link.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _scanResults = MutableStateFlow<List<ScanEntry>>(emptyList())
    val scanResults: StateFlow<List<ScanEntry>> = _scanResults.asStateFlow()

    private val _incoming = MutableSharedFlow<Incoming>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** Every complete frame from the band, solicited or not (e.g. heart-rate results). */
    val incoming: SharedFlow<Incoming> = _incoming.asSharedFlow()

    private val _battery = MutableSharedFlow<BatteryReading>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val batteryNotifications: SharedFlow<BatteryReading> = _battery.asSharedFlow()

    private val _family = MutableStateFlow<BandFamily?>(null)
    /** Protocol family of the connected band, null until services are discovered. */
    val family: StateFlow<BandFamily?> = _family.asStateFlow()

    private val _stdHeartRate = MutableSharedFlow<Int>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** bpm from the standard Heart Rate profile (0x2A37), which some Moyoung bands use instead. */
    val standardHeartRate: SharedFlow<Int> = _stdHeartRate.asSharedFlow()

    private val _steps = MutableSharedFlow<StepsReading>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val stepsNotifications: SharedFlow<StepsReading> = _steps.asSharedFlow()

    /** Debug overrides, applied to the next [send]. */
    @Volatile var versionOverride: VersionOverride = VersionOverride.AUTO
        set(value) { field = value; refreshLink() }
    @Volatile var force20ByteChunks: Boolean = false
        set(value) { field = value; refreshLink() }

    // ---------------------------------------------------------------- internals

    private var gatt: BluetoothGatt? = null
    private var mtu = 23
    private var detected = ProtocolVersion.UNKNOWN
    private var services: List<String> = emptyList()
    private var dataOut: BluetoothGattCharacteristic? = null

    private val gattMutex = Mutex()
    private val commandMutex = Mutex()

    private enum class OpKind { DISCOVER, MTU, READ, WRITE, DESCRIPTOR }
    private class OpResult(val status: Int, val value: ByteArray? = null, val intValue: Int = 0)
    private class PendingOp(val kind: OpKind, val uuid: UUID?, val deferred: CompletableDeferred<OpResult>)
    private class ResponseWaiter(val matcher: (Frame) -> Boolean, val deferred: CompletableDeferred<Frame>)

    @Volatile private var pendingOp: PendingOp? = null
    @Volatile private var responseWaiter: ResponseWaiter? = null
    @Volatile private var connectDeferred: CompletableDeferred<Unit>? = null

    private val assemblerLock = Any()
    private var assembler = FrameAssembler()
    private var scanStopJob: Job? = null

    val isReady: Boolean get() = _state.value == ConnState.Ready

    // ---------------------------------------------------------------- scanning

    fun startScan(durationMs: Long = 15_000) {
        val a = adapter ?: throw BandException("This phone has no Bluetooth adapter")
        if (!a.isEnabled) throw BandException("Bluetooth is off")
        val scanner = a.bluetoothLeScanner ?: throw BandException("BLE scanner unavailable (Bluetooth off?)")
        stopScan()
        _scanResults.value = emptyList()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(null, settings, scanCallback)
        } catch (e: SecurityException) {
            throw BandException("Missing Bluetooth scan permission: ${e.message}")
        }
        _scanning.value = true
        log.info("scan started (${durationMs / 1000} s)")
        scanStopJob = scope.launch {
            delay(durationMs)
            stopScan()
        }
    }

    fun stopScan() {
        scanStopJob?.cancel()
        scanStopJob = null
        if (!_scanning.value) return
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            log.warn("stopScan: ${e.message}")
        }
        _scanning.value = false
        log.info("scan stopped, ${_scanResults.value.size} device(s) seen")
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: try {
                result.device.name
            } catch (_: SecurityException) {
                null
            }
            val uuids = result.scanRecord?.serviceUuids
            val moyoung = uuids?.contains(ParcelUuid(MoyoungUuids.SERVICE)) == true || uuids?.contains(ParcelUuid(CrpUuids.SERVICE)) == true
            val entry = ScanEntry(result.device.address, name, result.rssi, moyoung)
            val list = _scanResults.value.filterNot { it.address == entry.address } + entry
            _scanResults.value = list.sortedWith(
                compareByDescending<ScanEntry> { it.looksLikeLc116 }
                    .thenByDescending { it.advertisesMoyoung }
                    .thenByDescending { it.name != null }
                    .thenByDescending { it.rssi },
            )
        }

        override fun onScanFailed(errorCode: Int) {
            _scanning.value = false
            log.error("scan failed, error code $errorCode")
        }
    }

    // ---------------------------------------------------------------- connection

    /**
     * Connect and prepare the link. Throws [BandException] with a readable reason on failure;
     * the state then becomes [ConnState.Failed].
     */
    suspend fun connect(address: String) {
        stopScan()
        if (gatt != null) disconnect("reconnect")
        val a = adapter ?: throw BandException("This phone has no Bluetooth adapter")
        if (!a.isEnabled) throw BandException("Bluetooth is off")
        val device: BluetoothDevice = try {
            a.getRemoteDevice(address.uppercase())
        } catch (e: IllegalArgumentException) {
            throw BandException("Invalid MAC address '$address'")
        }

        _state.value = ConnState.Connecting(address)
        _deviceInfo.value = null
        _link.value = null
        detected = ProtocolVersion.UNKNOWN
        mtu = 23
        _family.value = null
        synchronized(assemblerLock) { assembler.reset() }
        log.info("connecting to $address")

        try {
            val cd = CompletableDeferred<Unit>()
            connectDeferred = cd
            gatt = try {
                device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } catch (e: SecurityException) {
                throw BandException("Missing Bluetooth connect permission: ${e.message}")
            } ?: throw BandException("connectGatt returned null")

            withTimeoutOrNull(20_000) { cd.await() }
                ?: throw BandTimeoutException("No connection after 20 s. Is the band in range, and is Da Halo force-stopped?")
            connectDeferred = null
            delay(600) // some firmwares drop requests issued right after connecting

            _state.value = ConnState.Setup("discovering services")
            val disc = gattOp(OpKind.DISCOVER, null, 15_000) { it.discoverServices() }
            if (disc.status != BluetoothGatt.GATT_SUCCESS) throw BandException("Service discovery failed, GATT status ${disc.status}")
            val g = gatt ?: throw BandException("link lost during setup")
            services = g.services.map { s ->
                val chars = s.characteristics.joinToString(",") { "${it.uuid.short()}(${props(it.properties)})" }
                "${s.uuid.short()}: $chars"
            }
            services.forEach { log.info("service $it") }

            _state.value = ConnState.Setup("requesting MTU")
            try {
                val r = gattOp(OpKind.MTU, null, 5_000) { it.requestMtu(512) }
                if (r.status == BluetoothGatt.GATT_SUCCESS) mtu = r.intValue
                log.info("MTU negotiated: $mtu (status ${r.status})")
            } catch (e: BandException) {
                log.warn("MTU request failed (${e.message}); staying at $mtu")
            }

            val classic = g.getService(MoyoungUuids.SERVICE)
            val crp = g.getService(CrpUuids.SERVICE)
            val fam = when {
                classic != null -> BandFamily.MOYOUNG
                crp != null -> BandFamily.CRP
                else -> throw BandException("Neither Moyoung service 0xFEEA nor CRP service 0xFDDA found. Is this the right device?")
            }
            _family.value = fam
            log.info("protocol family: $fam (" + if (fam == BandFamily.CRP) "service FDDA, FD DA frames)" else "service FEEA, FE EA frames)")
            synchronized(assemblerLock) {
                assembler = if (fam == BandFamily.CRP) FrameAssembler(lengthOf = CrpProtocol::frameLength) else FrameAssembler()
            }
            val dataIn: BluetoothGattCharacteristic
            val stepsChar: BluetoothGattCharacteristic?
            if (fam == BandFamily.CRP) {
                // FDD5/FDD6 are OTA/recording: never touched.
                dataOut = crp!!.getCharacteristic(CrpUuids.CHAR_WRITE) ?: throw BandException("CRP write characteristic 0xFDD2 missing")
                dataIn = crp.getCharacteristic(CrpUuids.CHAR_REPLY) ?: throw BandException("CRP reply characteristic 0xFDD3 missing")
                stepsChar = crp.getCharacteristic(CrpUuids.CHAR_STEPS)
            } else {
                dataOut = classic!!.getCharacteristic(MoyoungUuids.CHAR_DATA_OUT)
                    ?: throw BandException("Data-out characteristic 0xFEE2 missing")
                dataIn = classic.getCharacteristic(MoyoungUuids.CHAR_DATA_IN)
                    ?: throw BandException("Data-in characteristic 0xFEE3 missing")
                stepsChar = classic.getCharacteristic(MoyoungUuids.CHAR_STEPS)
            }

            _state.value = ConnState.Setup("enabling notifications")
            enableNotifications(dataIn, required = true)
            stepsChar?.let { enableNotifications(it, required = false) }
            g.getService(MoyoungUuids.SERVICE_BATTERY)?.getCharacteristic(MoyoungUuids.CHAR_BATTERY_LEVEL)
                ?.let { enableNotifications(it, required = false) }
            g.getService(MoyoungUuids.SERVICE_HEART_RATE)?.getCharacteristic(MoyoungUuids.CHAR_HEART_RATE_MEASUREMENT)
                ?.let { enableNotifications(it, required = false) }

            _state.value = ConnState.Setup("reading device info")
            val info = readDeviceInfo()
            if (fam == BandFamily.MOYOUNG) {
                detected = MoyoungProtocol.detectVersion(info.manufacturer)
                log.info("manufacturer='${info.manufacturer}' -> detected protocol $detected")
            }
            refreshLink(address)
            _state.value = ConnState.Ready
            log.info("ready: ${_link.value}")
        } catch (e: Throwable) {
            val reason = if (e is CancellationException) "cancelled" else e.message ?: e.toString()
            log.error("connect failed: $reason")
            closeGatt()
            _state.value = ConnState.Failed(reason)
            throw e
        } finally {
            connectDeferred = null
        }
    }

    fun disconnect(reason: String = "user") {
        val g = gatt ?: run {
            _state.value = ConnState.Disconnected(reason)
            return
        }
        log.info("disconnecting ($reason)")
        try {
            g.disconnect()
        } catch (e: SecurityException) {
            log.warn("disconnect: ${e.message}")
        }
        // Don't wait for the callback: close now so a new connect starts clean.
        closeGatt()
        failPending("disconnected ($reason)")
        _state.value = ConnState.Disconnected(reason)
    }

    private fun closeGatt() {
        val g = gatt ?: return
        gatt = null
        dataOut = null
        try {
            g.close()
        } catch (_: Exception) {
        }
    }

    private fun failPending(reason: String) {
        val ex = BandException(reason)
        pendingOp?.deferred?.completeExceptionally(ex)
        responseWaiter?.deferred?.completeExceptionally(ex)
        connectDeferred?.completeExceptionally(ex)
    }

    // ---------------------------------------------------------------- protocol helpers

    /** Effective protocol version for framing (override > detected > guess from MTU). */
    val effectiveVersion: ProtocolVersion
        get() = when (versionOverride) {
            VersionOverride.V1 -> ProtocolVersion.V1
            VersionOverride.V2 -> ProtocolVersion.V2
            VersionOverride.AUTO -> when (detected) {
                ProtocolVersion.UNKNOWN -> if (mtu > 23) ProtocolVersion.V2 else ProtocolVersion.V1
                else -> detected
            }
        }

    val chunkSize: Int
        get() = when {
            force20ByteChunks -> 20
            _family.value == BandFamily.CRP -> (mtu - 3).coerceAtLeast(20)
            effectiveVersion == ProtocolVersion.V1 -> 20
            else -> (mtu - 3).coerceAtLeast(20)
        }

    private fun refreshLink(address: String? = _link.value?.address) {
        if (address == null) return
        val out = dataOut
        _link.value = LinkInfo(
            address = address,
            mtu = mtu,
            chunkSize = chunkSize,
            family = _family.value ?: BandFamily.MOYOUNG,
            detected = detected,
            effective = effectiveVersion,
            writeType = if (out == null) "-" else if (out.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) "write-with-response" else "write-without-response",
            services = services,
        )
    }

    /**
     * Send one command and optionally wait for its response. Commands are strictly serial.
     * Returns the response frame, or null if none was expected / an optional one didn't come.
     * Throws [BandTimeoutException] after [attempts] tries without a required response.
     */
    suspend fun send(command: Command, response: ResponseSpec?, attempts: Int = 1): Frame? = commandMutex.withLock {
        val out = dataOut
        if (!isReady || out == null) throw BandException("Not connected")
        val fam = _family.value ?: throw BandException("Not connected")
        if (command.family != fam) {
            throw BandException("${command.cmdLabel} (${command.label}) is a ${command.family} command; this band speaks $fam. Not sent.")
        }
        val frame = try {
            if (fam == BandFamily.CRP) CrpProtocol.encodeFrame(command) else MoyoungProtocol.encodeFrame(command, effectiveVersion)
        } catch (e: ProtocolException) {
            log.error("refused: ${e.message}")
            throw BandException(e.message ?: "refused")
        }
        val version = if (fam == BandFamily.CRP) "CRP" else effectiveVersion.toString()
        val chunks = MoyoungProtocol.chunk(frame, chunkSize)
        for (attempt in 1..attempts) {
            val waiter = response?.let { ResponseWaiter(it.matcher, CompletableDeferred()) }
            responseWaiter = waiter
            try {
                val suffix = if (attempts > 1) " try $attempt/$attempts" else ""
                log.txFrame(frame, "${command.label}, $version$suffix")
                chunks.forEachIndexed { i, c ->
                    if (chunks.size > 1) log.txChunk(c, i, chunks.size)
                    writeChunk(out, c)
                }
                if (waiter == null) return@withLock null
                val got = withTimeoutOrNull(response.timeoutMs) { waiter.deferred.await() }
                if (got != null) return@withLock got
                if (response.optional) {
                    log.info("no response frame to ${command.label} within ${response.timeoutMs} ms (ok for a set command)")
                    return@withLock null
                }
                log.warn("TIMEOUT: no response to ${command.cmdLabel} ${command.label} after ${response.timeoutMs} ms (attempt $attempt/$attempts)")
            } finally {
                if (responseWaiter === waiter) responseWaiter = null
            }
        }
        throw BandTimeoutException(
            "No response to ${command.cmdLabel} (${command.label}) after $attempts attempt(s) × ${response?.timeoutMs} ms",
        )
    }

    private suspend fun writeChunk(ch: BluetoothGattCharacteristic, data: ByteArray) {
        val withResponse = ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
        val type = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        val r = try {
            gattOp(OpKind.WRITE, ch.uuid, 5_000) { g ->
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(ch, data, type) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        ch.writeType = type
                        ch.value = data
                        g.writeCharacteristic(ch)
                    }
                }
            }
        } catch (e: BandTimeoutException) {
            if (!withResponse) {
                log.warn("no write callback for write-without-response chunk; continuing")
                return
            }
            throw e
        }
        if (r.status != BluetoothGatt.GATT_SUCCESS) throw BandException("Write failed, GATT status ${r.status}")
    }

    /** Read a characteristic (e.g. battery 0x2A19). */
    suspend fun readCharacteristic(service: UUID, characteristic: UUID, timeoutMs: Long = 5_000): ByteArray {
        val g = gatt ?: throw BandException("Not connected")
        val ch = g.getService(service)?.getCharacteristic(characteristic)
            ?: throw BandException("Characteristic ${characteristic.short()} not present on this band")
        val r = gattOp(OpKind.READ, characteristic, timeoutMs) { gg ->
            @Suppress("DEPRECATION")
            gg.readCharacteristic(ch)
        }
        if (r.status != BluetoothGatt.GATT_SUCCESS) throw BandException("Read ${characteristic.short()} failed, GATT status ${r.status}")
        val value = r.value ?: ByteArray(0)
        log.gatt("read ${characteristic.short()}", value)
        return value
    }

    fun hasCharacteristic(service: UUID, characteristic: UUID): Boolean =
        gatt?.getService(service)?.getCharacteristic(characteristic) != null

    suspend fun readDeviceInfo(): DeviceInfo {
        suspend fun str(c: UUID): String? = if (!hasCharacteristic(MoyoungUuids.SERVICE_DEVICE_INFO, c)) null else try {
            String(readCharacteristic(MoyoungUuids.SERVICE_DEVICE_INFO, c), Charsets.UTF_8).trim('\u0000', ' ')
        } catch (e: BandException) {
            log.warn("device info ${c.short()}: ${e.message}")
            null
        }
        val info = DeviceInfo(
            manufacturer = str(MoyoungUuids.CHAR_MANUFACTURER_NAME),
            model = str(MoyoungUuids.CHAR_MODEL_NUMBER),
            serial = str(MoyoungUuids.CHAR_SERIAL_NUMBER),
            firmware = str(MoyoungUuids.CHAR_FIRMWARE_REVISION),
            hardware = str(MoyoungUuids.CHAR_HARDWARE_REVISION),
            software = str(MoyoungUuids.CHAR_SOFTWARE_REVISION),
        )
        _deviceInfo.value = info
        return info
    }

    private suspend fun enableNotifications(ch: BluetoothGattCharacteristic, required: Boolean) {
        val name = ch.uuid.short()
        try {
            val g = gatt ?: throw BandException("Not connected")
            if (!g.setCharacteristicNotification(ch, true)) throw BandException("setCharacteristicNotification($name) failed")
            val d = ch.getDescriptor(MoyoungUuids.CCCD) ?: throw BandException("$name has no CCCD descriptor")
            val value = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            val r = gattOp(OpKind.DESCRIPTOR, ch.uuid, 5_000) { gg ->
                if (Build.VERSION.SDK_INT >= 33) {
                    gg.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        d.value = value
                        gg.writeDescriptor(d)
                    }
                }
            }
            if (r.status != BluetoothGatt.GATT_SUCCESS) throw BandException("enable notify $name: GATT status ${r.status}")
            log.info("notifications on $name")
        } catch (e: BandException) {
            if (required) throw e
            log.warn("optional notifications on $name not enabled: ${e.message}")
        }
    }

    /** Run one GATT operation; only one is in flight at a time and each has a timeout. */
    private suspend fun gattOp(kind: OpKind, uuid: UUID?, timeoutMs: Long, start: (BluetoothGatt) -> Boolean): OpResult =
        gattMutex.withLock {
            val g = gatt ?: throw BandException("Not connected")
            val d = CompletableDeferred<OpResult>()
            pendingOp = PendingOp(kind, uuid, d)
            try {
                val started = try {
                    start(g)
                } catch (e: SecurityException) {
                    throw BandException("Missing Bluetooth permission: ${e.message}")
                }
                if (!started) throw BandException("$kind ${uuid?.short() ?: ""} could not be started (stack busy?)")
                withTimeoutOrNull(timeoutMs) { d.await() }
                    ?: throw BandTimeoutException("$kind ${uuid?.short() ?: ""} timed out after $timeoutMs ms")
            } finally {
                pendingOp = null
            }
        }

    private fun completeOp(kind: OpKind, uuid: UUID?, result: OpResult) {
        val p = pendingOp ?: return
        if (p.kind == kind && (p.uuid == null || uuid == null || p.uuid == uuid)) p.deferred.complete(result)
    }

    // ---------------------------------------------------------------- incoming data

    private fun onNotify(uuid: UUID, value: ByteArray) {
        when (uuid) {
            MoyoungUuids.CHAR_DATA_IN, CrpUuids.CHAR_REPLY -> {
                log.rxFragment(value)
                val crp = uuid == CrpUuids.CHAR_REPLY
                val events = synchronized(assemblerLock) { assembler.push(value) }
                for (ev in events) when (ev) {
                    is FrameAssembler.Event.Dropped -> log.warn("dropped ${ev.bytes.size} bytes: ${ev.reason}: ${ev.bytes.toHex()}")
                    is FrameAssembler.Event.Complete -> {
                        log.rxFrame(ev.bytes)
                        val frame = try {
                            if (crp) CrpProtocol.decodeFrame(ev.bytes) else MoyoungProtocol.decodeFrame(ev.bytes)
                        } catch (e: ProtocolException) {
                            log.error("bad frame: ${e.message}")
                            null
                        }
                        if (frame != null) dispatch(frame)
                    }
                }
            }
            MoyoungUuids.CHAR_BATTERY_LEVEL -> {
                log.gatt("notify 2A19 battery", value)
                runCatching { MoyoungProtocol.decodeBattery(value) }.onSuccess { _battery.tryEmit(it) }
            }
            MoyoungUuids.CHAR_HEART_RATE_MEASUREMENT -> {
                log.gatt("notify 2A37 heart rate", value)
                runCatching { MoyoungProtocol.decodeStandardHeartRate(value) }.onSuccess { _stdHeartRate.tryEmit(it) }
            }
            MoyoungUuids.CHAR_STEPS -> {
                log.gatt("notify FEE1 steps", value)
                runCatching { MoyoungProtocol.decodeSteps(value) }.onSuccess { _steps.tryEmit(it) }
            }
            CrpUuids.CHAR_STEPS -> {
                // LC116 2026-12-11: 9 bytes = steps, distance (m), kcal as LE uint24, like classic FEE1.
                val d = runCatching { MoyoungProtocol.decodeSteps(value) }
                log.gatt("notify FDD1 steps" + d.fold({ " ${it.steps} st ${it.distanceMeters} m ${it.calories} kcal" }, { "" }), value)
                d.onSuccess { _steps.tryEmit(it) }
            }
            else -> log.gatt("notify ${uuid.short()}", value)
        }
    }

    private fun dispatch(frame: Frame) {
        val w = responseWaiter
        val consumed = w != null && w.matcher(frame) && w.deferred.complete(frame)
        if (!consumed) log.info("unsolicited frame ${frame.label} payload ${frame.payload.toHex()}")
        _incoming.tryEmit(Incoming(frame, consumed))
    }

    // ---------------------------------------------------------------- GATT callback

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            log.info("connection state -> ${stateName(newState)} (GATT status $status)")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connectDeferred?.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val reason = "link lost, GATT status $status" + if (status == 133) " (133: generic error, often busy/out of range; retry)" else ""
                failPending(reason)
                if (gatt === g) {
                    closeGatt()
                    if (_state.value == ConnState.Ready) _state.value = ConnState.Disconnected(reason)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) =
            completeOp(OpKind.DISCOVER, null, OpResult(status))

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) =
            completeOp(OpKind.MTU, null, OpResult(status, intValue = mtu))

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) =
            completeOp(OpKind.WRITE, ch.uuid, OpResult(status))

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            completeOp(OpKind.DESCRIPTOR, d.characteristic.uuid, OpResult(status))

        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            completeOp(OpKind.READ, ch.uuid, OpResult(status, value))

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) completeOp(OpKind.READ, ch.uuid, OpResult(status, ch.value?.copyOf()))
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) =
            onNotify(ch.uuid, value)

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) onNotify(ch.uuid, ch.value?.copyOf() ?: ByteArray(0))
        }
    }

    private companion object {
        fun UUID.short(): String {
            val s = toString()
            return if (s.endsWith("-0000-1000-8000-00805f9b34fb") && s.startsWith("0000")) s.substring(4, 8).uppercase() else s
        }

        fun props(p: Int): String = buildString {
            if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) append('R')
            if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) append('W')
            if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) append('w')
            if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) append('N')
            if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) append('I')
        }

        fun stateName(s: Int) = when (s) {
            BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
            BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
            BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
            BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
            else -> "state $s"
        }
    }
}
