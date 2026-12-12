package com.bandprobe.app

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.bandprobe.band.BandException
import com.bandprobe.band.BandFamily
import com.bandprobe.band.BleLog
import com.bandprobe.band.CrpCmd
import com.bandprobe.band.CrpProtocol
import com.bandprobe.band.MoyoungClient
import com.bandprobe.band.MoyoungClient.ConnState
import com.bandprobe.band.MoyoungClient.ResponseSpec
import com.bandprobe.band.toHex
import com.bandprobe.health.HealthController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Result of the last key handshake, for the Lab screen. ok = null while running. */
data class HandshakeStatus(val ok: Boolean?, val text: String, val running: Boolean = false)

/**
 * The one connection to the band, shared by the screens and [BandService]. Lives as long as the
 * app process (not a screen), so the link, the health tracking and the notifications keep going
 * when the app is closed while the background service runs.
 */
class BandHub(private val app: Application) {

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val log = BleLog()
    val client = MoyoungClient(app, log, scope)
    val health = HealthController(app, client, log, scope)

    /** The link to the stream widget on the PC (home network only); created after [health]. */
    val link: StreamLink by lazy { StreamLink(this, app) }

    private val prefs = app.getSharedPreferences("bandprobe", Context.MODE_PRIVATE)

    private val _bindKey = MutableStateFlow(prefs.getString(PREF_BIND_KEY, "") ?: "")
    /** The 8-digit key Da Halo sends in 1/41 (read it from your own capture). Stored on this phone only. */
    val bindKey: StateFlow<String> = _bindKey.asStateFlow()

    private val _lastMac = MutableStateFlow(prefs.getString(PREF_LAST_MAC, null))
    /** The band connected to last time; the app and the service reconnect to it. */
    val lastMac: StateFlow<String?> = _lastMac.asStateFlow()

    private val _handshake = MutableStateFlow<HandshakeStatus?>(null)
    val handshake: StateFlow<HandshakeStatus?> = _handshake.asStateFlow()

    private val _connectError = MutableStateFlow<String?>(null)
    /** Last failed connect started by the user (shown as a dialog). */
    val connectError: StateFlow<String?> = _connectError.asStateFlow()

    private var userDisconnected = false
    private var reconnectJob: Job? = null

    private val isCrp get() = client.family.value == BandFamily.CRP

    init {
        // Link dropped by the band (out of range, Bluetooth toggled): tell the health side and
        // keep retrying, unless the user pressed Disconnect or the app was closed without the
        // background service.
        scope.launch {
            var wasReady = false
            client.state.collect { st ->
                if (st == ConnState.Ready) {
                    wasReady = true
                    if (health.settings.value.background) startService()
                } else if (wasReady && (st is ConnState.Disconnected || st is ConnState.Failed)) {
                    wasReady = false
                    val reason = (st as? ConnState.Disconnected)?.reason
                    val user = userDisconnected || reason == "user" || reason == "app closed" || reason == "reconnect"
                    health.onLinkLost(user)
                    if (!user) scheduleReconnect()
                }
            }
        }
        // Home-screen widgets: today's numbers at most every 30 s, last night after each sync.
        scope.launch {
            kotlinx.coroutines.flow.combine(client.state, health.today, health.settings) { _, _, _ -> }
                .conflate()
                .collect { runCatching { Widgets.updateToday(app, this@BandHub) }; delay(30_000) }
        }
        scope.launch {
            health.today.map { it.lastSync }.distinctUntilChanged().collect { runCatching { Widgets.updateSleep(app, this@BandHub) } }
        }
        // The stream link starts itself if it was on.
        scope.launch { link }
        // Background setting switched: start or stop the service right away.
        scope.launch {
            health.settings.map { it.background }.distinctUntilChanged().collect { on ->
                if (on && (client.isReady || reconnectJob?.isActive == true)) startService()
                if (!on) stopService()
            }
        }
    }

    fun setBindKey(k: String) {
        val v = k.filter(Char::isDigit).take(8)
        _bindKey.value = v
        prefs.edit().putString(PREF_BIND_KEY, v).apply()
    }

    fun clearConnectError() { _connectError.value = null }

    // ---------------------------------------------------------------- connect

    /** Connect started by the user (Lab, Connect button). */
    fun connect(address: String) {
        userDisconnected = false
        reconnectJob?.cancel()
        scope.launch {
            try {
                connectAndSetUp(address)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _connectError.value = "Connect failed: ${e.message}"
            }
        }
    }

    /**
     * Reconnect to the last band if nothing is connected or connecting. Called when the app
     * opens, when the service (re)starts and after boot. Does nothing after the user pressed
     * Disconnect in this process.
     */
    fun autoConnect() {
        if (userDisconnected) return
        val mac = _lastMac.value ?: return
        if (reconnectJob?.isActive == true) return
        val st = client.state.value
        if (st is ConnState.Idle || st is ConnState.Disconnected || st is ConnState.Failed) {
            reconnectJob = scope.launch {
                try {
                    connectAndSetUp(mac)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("auto-connect failed: ${e.message}")
                    reconnectJob = null
                    scheduleReconnect()
                }
            }
        }
    }

    /** Connect, remember the MAC, do the key handshake, then let the health side sync. */
    private suspend fun connectAndSetUp(address: String) {
        client.connect(address)
        val mac = address.uppercase()
        _lastMac.value = mac
        prefs.edit().putString(PREF_LAST_MAC, mac).apply()
        if (isCrp) {
            if (_bindKey.value.length == 8) {
                _handshake.value = HandshakeStatus(null, "running…", running = true)
                _handshake.value = try {
                    HandshakeStatus(true, handshake())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    HandshakeStatus(false, e.message ?: e.toString())
                }
            } else {
                _handshake.value = HandshakeStatus(false, "No key set. The LC116 ignores HR, find, alarms and history until it gets the key Da Halo sends (1/41).")
            }
        }
        health.onConnected()
    }

    private fun scheduleReconnect() {
        if (!health.settings.value.autoReconnect) return
        val mac = _lastMac.value ?: return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            var wait = 10_000L
            while (!userDisconnected && !client.isReady) {
                delay(wait)
                val st = client.state.value
                if (userDisconnected || client.isReady || st is ConnState.Connecting || st is ConnState.Setup) continue
                log.info("auto-reconnect to $mac")
                try {
                    connectAndSetUp(mac)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("auto-reconnect failed: ${e.message}")
                }
                // In range again usually means within a minute; out of range overnight backs off to 5 min.
                wait = (wait * 2).coerceAtMost(5 * 60_000L)
            }
        }
    }

    /** Disconnect pressed by the user (Lab, notification): no reconnect, service stops. */
    fun disconnect() {
        userDisconnected = true
        reconnectJob?.cancel()
        client.disconnect()
        stopService()
    }

    /** Last screen closed while the background service is off: drop the link quietly. */
    fun releaseForAppClose() {
        if (health.settings.value.background) return
        reconnectJob?.cancel()
        client.disconnect("app closed")
    }

    // ---------------------------------------------------------------- key handshake

    /**
     * Replays Da Halo's opening handshake from the 2026-12-11 capture: 1/41 [00] (state), then
     * 1/41 [01, 08, key]. Da Halo got [00 01] and, with its current key, [01 00]. Its other
     * steps (10/11, 1/41 [02], an older key) are not replayed: their meaning is unknown.
     */
    suspend fun handshake(): String {
        if (!isCrp) throw BandException("Only for CRP bands (service FDDA)")
        val key = _bindKey.value
        if (key.length != 8) throw BandException("Enter the 8-digit key from the Da Halo capture first")
        val out = StringBuilder()
        val q = CrpProtocol.queryBindState()
        val s = client.send(q, ResponseSpec(3_000) { it.group == 1 && it.cmd == CrpCmd.BIND_KEY && it.payload.firstOrNull()?.toInt() == 0 })
        out.appendLine("state 1/41 00 → ${s?.payload?.toHex()}  (Da Halo got 00 01)")
        val k = CrpProtocol.presentBindKey(key)
        val r = client.send(k, ResponseSpec(3_000) { it.group == 1 && it.cmd == CrpCmd.BIND_KEY && it.payload.firstOrNull()?.toInt() == 1 })
        val res = r?.payload?.getOrNull(1)?.toInt()
        out.append("key → ${r?.payload?.toHex()}  " + when (res) {
            0 -> "(01 00: same answer Da Halo got before everything worked)"
            1 -> "(01 01: Da Halo got this for its OLD key, then switched keys. Check the key)"
            else -> "(unexpected)"
        })
        return out.toString()
    }

    // ---------------------------------------------------------------- background service

    fun hasBluetoothPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            ContextCompat.checkSelfPermission(app, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    /**
     * Starts [BandService] if the background setting is on and it isn't running. Android only
     * allows this while the app is visible, after boot, or while the service already runs, so
     * a refusal is logged and ignored.
     */
    fun startService() {
        // After Disconnect (e.g. to hand the band to Da Halo) only an explicit Connect restarts it.
        if (userDisconnected) return
        if (!health.settings.value.background || BandService.running || _lastMac.value == null || !hasBluetoothPermission()) return
        try {
            ContextCompat.startForegroundService(app, Intent(app, BandService::class.java))
        } catch (e: Exception) {
            log.warn("background service not started: ${e.message}")
        }
    }

    fun stopService() {
        if (BandService.running) app.stopService(Intent(app, BandService::class.java))
    }

    companion object {
        private const val PREF_BIND_KEY = "crp_bind_key"
        private const val PREF_LAST_MAC = "last_mac"
    }
}

/** Holds the [BandHub]; declared in the manifest. */
class BandProbeApp : Application() {
    val hub: BandHub by lazy { BandHub(this) }
}

val Context.hub: BandHub get() = (applicationContext as BandProbeApp).hub
