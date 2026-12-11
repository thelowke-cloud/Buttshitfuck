package com.bandprobe.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bandprobe.band.BandAlarm
import com.bandprobe.band.BandFamily
import com.bandprobe.band.BandException
import com.bandprobe.band.BleLog
import com.bandprobe.band.Command
import com.bandprobe.band.CrpCmd
import com.bandprobe.band.CrpProtocol
import com.bandprobe.band.Frame
import com.bandprobe.band.MoyoungClient
import com.bandprobe.band.MoyoungClient.ResponseSpec
import com.bandprobe.band.MoyoungCmd
import com.bandprobe.band.MoyoungProtocol
import com.bandprobe.band.MoyoungSleep
import com.bandprobe.band.MoyoungUuids
import com.bandprobe.band.ProtocolException
import com.bandprobe.band.SleepRequest
import com.bandprobe.band.SleepSession
import com.bandprobe.band.toHex
import com.bandprobe.band.MoyoungClient.ConnState
import com.bandprobe.health.HealthController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.ZoneId

enum class Action(val title: String) {
    HANDSHAKE("Key handshake (1/41, CRP)"),
    BATTERY("Read battery"),
    INFO("Device info / firmware"),
    TIME("Sync time (Europe/Prague)"),
    FIND("Vibrate / find band"),
    VIBRATION("Vibration strength (9/0, CRP)"),
    WAKE("Wake-up test: buzz until you walk (CRP)"),
    HR("Live heart rate"),
    SET_ALARM("Set alarm"),
    READ_ALARMS("Read alarms"),
    SLEEP("Sync sleep"),
    FETCH("Gadgetbridge fetch replica / CRP read-only probe"),
}

data class ActionResult(val running: Boolean, val ok: Boolean?, val text: String)

enum class AlarmMode(val label: String) { LEGACY("0x11 only"), ADVANCED("0xB9 only"), BOTH("both (GB default)") }

class ProbeViewModel(app: Application) : AndroidViewModel(app) {

    val log = BleLog()
    val client = MoyoungClient(app, log, viewModelScope)

    private val _results = MutableStateFlow<Map<Action, ActionResult>>(emptyMap())
    val results: StateFlow<Map<Action, ActionResult>> = _results.asStateFlow()

    private val _hrActive = MutableStateFlow(false)
    val hrActive: StateFlow<Boolean> = _hrActive.asStateFlow()

    private val _bpm = MutableStateFlow<String?>(null)
    val bpm: StateFlow<String?> = _bpm.asStateFlow()

    private val _sleepSessions = MutableStateFlow<List<SleepSession>>(emptyList())
    val sleepSessions: StateFlow<List<SleepSession>> = _sleepSessions.asStateFlow()

    private val _uiError = MutableStateFlow<String?>(null)
    val uiError: StateFlow<String?> = _uiError.asStateFlow()

    private val prefs = app.getSharedPreferences("bandprobe", android.content.Context.MODE_PRIVATE)
    private val _bindKey = MutableStateFlow(prefs.getString(PREF_BIND_KEY, "") ?: "")
    /** The 8-digit key Da Halo sends in 1/41 (read it from your own capture). Stored on this phone only. */
    val bindKey: StateFlow<String> = _bindKey.asStateFlow()

    fun setBindKey(k: String) {
        val v = k.filter(Char::isDigit).take(8)
        _bindKey.value = v
        prefs.edit().putString(PREF_BIND_KEY, v).apply()
    }

    private val jobs = mutableMapOf<Action, Job>()
    private var hrJob: Job? = null

    /** Today / Measure / Alarms tabs: history, notifications and spot measurements. */
    val health = HealthController(app, client, log, viewModelScope)

    private val _lastMac = MutableStateFlow(prefs.getString(PREF_LAST_MAC, null))
    /** The band connected to last time; the app reconnects to it on start. */
    val lastMac: StateFlow<String?> = _lastMac.asStateFlow()

    private var userDisconnected = false
    private var autoConnectTried = false
    private var reconnectJob: Job? = null

    init {
        // Link dropped by the band (out of range, Bluetooth toggled): tell the health side and
        // keep retrying while the app is alive, unless the user pressed Disconnect.
        viewModelScope.launch {
            var wasReady = false
            client.state.collect { st ->
                if (st == ConnState.Ready) {
                    wasReady = true
                } else if (wasReady && (st is ConnState.Disconnected || st is ConnState.Failed)) {
                    wasReady = false
                    val reason = (st as? ConnState.Disconnected)?.reason
                    val user = userDisconnected || reason == "user" || reason == "app closed" || reason == "reconnect"
                    health.onLinkLost(user)
                    if (!user) scheduleReconnect()
                }
            }
        }
        // Battery level changes pushed by the band.
        viewModelScope.launch {
            client.batteryNotifications.collect { b ->
                set(Action.BATTERY, true, "${b.percent}%${if (b.charging) " (charging)" else ""}  (notification, raw ${b.raw})")
            }
        }
    }

    fun clearUiError() { _uiError.value = null }

    private val isCrp: Boolean get() = client.family.value == BandFamily.CRP

    // ---------------------------------------------------------------- scan / connect

    fun startScan() = guard { client.startScan() }
    fun stopScan() = client.stopScan()

    fun connect(address: String) {
        userDisconnected = false
        reconnectJob?.cancel()
        viewModelScope.launch {
            try {
                connectAndSetUp(address)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiError.value = "Connect failed: ${e.message}"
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
                set(Action.HANDSHAKE, null, "running…", running = true)
                try {
                    set(Action.HANDSHAKE, true, doHandshake())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    set(Action.HANDSHAKE, false, e.message ?: e.toString())
                }
            } else {
                set(Action.HANDSHAKE, false, "No key set. The LC116 ignores HR, find, alarms and history until it gets the key Da Halo sends (1/41).")
            }
        }
        health.onConnected()
    }

    /** Called once permissions are granted: reconnect to the last band if there is one. */
    fun autoConnect() {
        if (autoConnectTried) return
        autoConnectTried = true
        val mac = _lastMac.value ?: return
        val st = client.state.value
        if (st is ConnState.Idle || st is ConnState.Disconnected || st is ConnState.Failed) connect(mac)
    }

    private fun scheduleReconnect() {
        if (!health.settings.value.autoReconnect) return
        val mac = _lastMac.value ?: return
        if (reconnectJob?.isActive == true) return
        reconnectJob = viewModelScope.launch {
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
                wait = (wait * 2).coerceAtMost(120_000L)
            }
        }
    }

    fun disconnect() {
        userDisconnected = true
        reconnectJob?.cancel()
        stopHeartRate(sendStop = false)
        jobs.values.forEach { it.cancel() }
        client.disconnect()
    }

    fun setVersionOverride(v: MoyoungClient.VersionOverride) { client.versionOverride = v }
    fun setForce20(b: Boolean) { client.force20ByteChunks = b }

    // ---------------------------------------------------------------- 0. CRP key handshake

    /**
     * Replays Da Halo's opening handshake from the 2026-12-11 capture: 1/41 [00] (state), then
     * 1/41 [01, 08, key]. Da Halo got [00 01] and, with its current key, [01 00]. Its other
     * steps (10/11, 1/41 [02], an older key) are not replayed: their meaning is unknown.
     */
    fun handshake() = run(Action.HANDSHAKE) { doHandshake() }

    private suspend fun doHandshake(): String {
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

    // ---------------------------------------------------------------- 1. battery

    fun readBattery() = run(Action.BATTERY) {
        val v = client.readCharacteristic(MoyoungUuids.SERVICE_BATTERY, MoyoungUuids.CHAR_BATTERY_LEVEL)
        val b = MoyoungProtocol.decodeBattery(v)
        "${b.percent}%${if (b.charging) " (charging)" else ""}   raw ${v.toHex()}"
    }

    // ---------------------------------------------------------------- 2. device info

    fun readInfo() = run(Action.INFO) {
        val i = client.readDeviceInfo()
        val l = client.link.value
        buildString {
            appendLine("manufacturer: ${i.manufacturer ?: "-"}")
            appendLine("model:        ${i.model ?: "-"}")
            appendLine("firmware:     ${i.firmware ?: "-"}")
            appendLine("software:     ${i.software ?: "-"}")
            appendLine("hardware:     ${i.hardware ?: "-"}")
            appendLine("serial:       ${i.serial ?: "-"}")
            if (isCrp) {
                val fw = try {
                    val c = CrpProtocol.queryFirmware()
                    val f = client.send(c, ResponseSpec.crp(c, 3_000))
                    f?.let { CrpProtocol.decodeFirmware(it.payload) } ?: "-"
                } catch (e: Exception) {
                    "query 3/3 failed: ${e.message}"
                }
                appendLine("CRP firmware: $fw")
            }
            if (l != null) {
                if (l.family == BandFamily.CRP) appendLine("protocol:     CRP (service FDDA, FD DA frames)")
                else appendLine("protocol:     classic Moyoung FEEA, detected ${l.detected}, using ${client.effectiveVersion}")
                append("MTU ${l.mtu}, chunk ${client.chunkSize} B, ${l.writeType}")
            }
        }.trim()
    }

    // ---------------------------------------------------------------- 3. time

    fun syncTime() = run(Action.TIME) {
        val now = LocalDateTime.now(PRAGUE).withNano(0)
        val cmd = if (isCrp) CrpProtocol.setTime(now) else MoyoungProtocol.syncTime(now)
        val resp = client.send(cmd, if (isCrp) ResponseSpec.crp(cmd, 2_000, optional = true) else ResponseSpec.sameCmd(MoyoungCmd.SYNC_TIME, 2_000, optional = true))
        "sent $now (payload ${cmd.payload.toHex()})" + responseNote(resp)
    }

    // ---------------------------------------------------------------- 4. find / buzz

    /**
     * Classic: one 0x61. CRP: 9/2 [01], wait [holdMs], 9/2 [00]: Da Halo stopped it after 3.5 s.
     * "Stop" cancels the wait and still sends the off command.
     */
    fun findBand(holdMs: Long = 3_500) = run(Action.FIND) {
        if (!isCrp) {
            val resp = client.send(MoyoungProtocol.findBand(), ResponseSpec.sameCmd(MoyoungCmd.FIND_MY_WATCH, 1_500, optional = true))
            return@run "find command sent. Did the band vibrate?" + responseNote(resp)
        }
        buzz(holdMs)
        "9/2 on, ${holdMs / 1000.0} s, 9/2 off. Did it vibrate the whole time?"
    }

    fun buzzFive() = run(Action.FIND) {
        for (i in 1..5) {
            set(Action.FIND, null, "buzz $i/5…", running = true)
            if (isCrp) buzz(1_500) else client.send(MoyoungProtocol.findBand(), null)
            if (i < 5) delay(3_000)
        }
        "5 buzzes sent, 3 s apart. Count the buzzes you felt."
    }

    // ---------------------------------------------------------------- vibration strength (CRP)

    private suspend fun readVibrationLevel(): Int {
        val f = client.send(CrpProtocol.queryVibration(), ResponseSpec(3_000) { CrpProtocol.isVibrationReply(it) }, attempts = 2)
            ?: throw BandException("no 9/0 reply")
        return CrpProtocol.decodeVibration(f)
    }

    fun readVibration() = run(Action.VIBRATION) {
        if (!isCrp) throw BandException("Only for CRP bands")
        "level ${readVibrationLevel()}  (range 1–3; 4 and 5 are ignored by the band)"
    }

    /** 9/0 [00, level] (no reply in the capture), read it back, then a 3 s buzz to feel it. */
    fun setVibration(level: Int) = run(Action.VIBRATION) {
        if (!isCrp) throw BandException("Only for CRP bands")
        val c = try {
            CrpProtocol.setVibration(level)
        } catch (e: ProtocolException) {
            throw BandException(e.message ?: "refused")
        }
        client.send(c, null)
        delay(300)
        val back = readVibrationLevel()
        set(Action.VIBRATION, null, "band reports level $back; buzzing 3 s…", running = true)
        buzz(3_000)
        (if (back == level) "✅ band reports level $back" else "⚠️ asked for $level, band reports $back (clamped or ignored)") +
            "\nBuzzed 3 s at this level. Compare with Set 3." +
            ""
    }

    // ---------------------------------------------------------------- phone-driven wake-up (CRP)

    /**
     * Prototype of a Budík alarm: the phone buzzes the band (9/2 on [onMs], off [offMs]) until
     * the band's step counter (FDD1 push) has gone up by [stepGoal], the band reports it was
     * taken off (3/7 00), Stop is pressed, or [maxMs] passes. Shaking the wrist also counts steps.
     */
    /** One step of an escalating wake-up: vibration level, buzz, pause, and how many buzzes. */
    private class WakeStage(val level: Int, val onMs: Long, val offMs: Long, val buzzes: Int)

    /** Gentle → hard over about 2 minutes, then level 3 with long buzzes until dismissed. */
    private val escalation = listOf(
        WakeStage(1, 2_000, 10_000, 3),
        WakeStage(2, 3_000, 6_000, 4),
        WakeStage(3, 5_000, 2_000, Int.MAX_VALUE),
    )

    fun wakeEscalating(stepGoal: Int = 20) = wakeTest(stepGoal, escalate = true)

    fun wakeTest(
        stepGoal: Int = 20, onMs: Long = 5_000, offMs: Long = 2_000, maxMs: Long = 5 * 60_000L, escalate: Boolean = false,
    ) = run(Action.WAKE) {
        if (!isCrp) throw BandException("Only for CRP bands")
        val t0 = System.currentTimeMillis()
        suspend fun readSteps(): Int? = runCatching {
            MoyoungProtocol.decodeSteps(client.readCharacteristic(com.bandprobe.band.CrpUuids.SERVICE, com.bandprobe.band.CrpUuids.CHAR_STEPS)).steps
        }.getOrNull()
        var baseline: Int? = readSteps()
        val trace = StringBuilder()
        var latest = baseline
        var removed = false
        var buzzes = 0
        fun walked() = if (baseline == null || latest == null) 0 else latest!! - baseline!!
        fun done() = walked() >= stepGoal || removed
        coroutineScope {
            val watchers = listOf(
                launch(start = CoroutineStart.UNDISPATCHED) {
                    client.stepsNotifications.collect {
                        if (baseline == null) baseline = it.steps
                        if (it.steps != latest) trace.append(" ${(System.currentTimeMillis() - t0) / 1000}s:${it.steps}")
                        latest = it.steps
                    }
                },
                launch(start = CoroutineStart.UNDISPATCHED) {
                    client.incoming.collect { inc -> if (CrpProtocol.decodeWearState(inc.frame) == false) removed = true }
                },
                // 19:15 test: no FDD1 push at all while walking during the buzz loop, so also
                // read the counter every 2 s to see whether it counts but doesn't push.
                launch {
                    while (true) {
                        delay(2_000)
                        readSteps()?.let { s ->
                            if (baseline == null) baseline = s
                            if (s != latest) trace.append(" ${(System.currentTimeMillis() - t0) / 1000}s:$s")
                            latest = s
                        }
                    }
                },
            )
            suspend fun waitUnlessDone(ms: Long) {
                val end = System.currentTimeMillis() + ms
                while (!done() && System.currentTimeMillis() < end) delay(200)
            }
            try {
                var level = -1
                while (!done() && System.currentTimeMillis() - t0 < maxMs) {
                    buzzes++
                    var on = onMs
                    var off = offMs
                    if (escalate) {
                        var n = buzzes
                        val st = escalation.first { s -> (n <= s.buzzes).also { if (!it) n -= s.buzzes } }
                        if (st.level != level) {
                            client.send(CrpProtocol.setVibration(st.level), null)
                            level = st.level
                        }
                        on = st.onMs
                        off = st.offMs
                    }
                    val lvl = if (escalate) " level $level," else ""
                    set(Action.WAKE, null, "buzz #$buzzes,$lvl ${on / 1000} s on / ${off / 1000} s off — steps ${walked()}/$stepGoal. Walk or shake your wrist to stop it.", running = true)
                    client.send(CrpProtocol.findDevice(true), null)
                    try {
                        waitUnlessDone(on)
                    } finally {
                        withContext(NonCancellable) { runCatching { client.send(CrpProtocol.findDevice(false), null) } }
                    }
                    waitUnlessDone(off)
                }
            } finally {
                watchers.forEach { it.cancel() }
                // Leave the band on 3 (the level you chose) so its own alarm stays strong.
                if (escalate) withContext(NonCancellable) { runCatching { client.send(CrpProtocol.setVibration(3), null) } }
            }
        }
        val secs = (System.currentTimeMillis() - t0) / 1000
        log.info("wake test step counter: start $baseline,${trace.ifEmpty { " no change" }}")
        when {
            walked() >= stepGoal -> "✅ dismissed by ${walked()} steps after $secs s ($buzzes buzzes)"
            removed -> "dismissed: band taken off (3/7 00) after $secs s"
            else -> "⚠️ gave up after $secs s; steps counted: ${walked()}" + if (baseline == null) " (no steps push received)" else ""
        } + "\nstep counter: start $baseline," + trace.ifEmpty { " no change" }
    }

    private suspend fun buzz(holdMs: Long) {
        client.send(CrpProtocol.findDevice(true), null)
        try {
            delay(holdMs)
        } finally {
            withContext(NonCancellable) { runCatching { client.send(CrpProtocol.findDevice(false), null) } }
        }
    }

    fun cancel(action: Action) {
        jobs[action]?.cancel()
    }

    // ---------------------------------------------------------------- 5. heart rate

    fun startHeartRate() {
        if (_hrActive.value) return
        if (!client.isReady) { _uiError.value = "Not connected"; return }
        _hrActive.value = true
        _bpm.value = null
        hrJob = viewModelScope.launch {
            var lastBpmAt = System.currentTimeMillis()
            var count = 0
            set(Action.HR, null, "measuring… (put the band on, the first value can take ~30 s)", running = true)
            launch(start = CoroutineStart.UNDISPATCHED) {
                client.incoming.collect { inc ->
                    val f = inc.frame
                    CrpProtocol.decodeWearState(f)?.let { worn ->
                        set(Action.HR, null, if (worn) "band reports: worn" else "band reports: NOT worn (3/7 = 00). Put it on.", running = true)
                        return@collect
                    }
                    val isHr = if (f.group >= 0) f.group == CrpCmd.GROUP_DEVICE && f.cmd == CrpCmd.MEASURE_HR
                    else f.cmd == MoyoungCmd.TRIGGER_MEASURE_HEARTRATE
                    if (!isHr) return@collect
                    val bpm = if (f.group >= 0) CrpProtocol.decodeHeartRate(f) else MoyoungProtocol.decodeHeartRateResult(f)
                    if (bpm == null) {
                        // Could be an ack or "no reading"; don't re-trigger (avoids a 1 Hz loop),
                        // the 45 s watchdog below retries.
                        set(Action.HR, null, "band answered ${f.label} with ${f.payload.toHex()} (no valid bpm); waiting…", running = true)
                        return@collect
                    }
                    count++
                    lastBpmAt = System.currentTimeMillis()
                    _bpm.value = "$bpm bpm"
                    set(Action.HR, true, "$bpm bpm (${f.label} result #$count)", running = true)
                    // Gadgetbridge re-triggers a measurement after each result in real-time mode;
                    // CRP spot measurements end after one value too.
                    delay(1_000)
                    runCatching { client.send(hrCommand(true), null) }
                }
            }
            launch(start = CoroutineStart.UNDISPATCHED) {
                client.standardHeartRate.collect { bpm ->
                    lastBpmAt = System.currentTimeMillis()
                    _bpm.value = "$bpm bpm (std)"
                    set(Action.HR, true, "$bpm bpm via standard HR profile 0x2A37", running = true)
                }
            }
            try {
                client.send(hrCommand(true), null)
                while (true) {
                    delay(5_000)
                    val silent = (System.currentTimeMillis() - lastBpmAt) / 1000
                    if (silent >= 45) {
                        set(Action.HR, false, "no heart-rate value for $silent s. See the log for what the band sent. Retrying…", running = true)
                        client.send(hrCommand(true), null)
                        lastBpmAt = System.currentTimeMillis()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                set(Action.HR, false, "error: ${e.message}")
                _hrActive.value = false
            }
        }
    }

    fun stopHeartRate(sendStop: Boolean = true) {
        hrJob?.cancel()
        hrJob = null
        if (!_hrActive.value) return
        _hrActive.value = false
        val last = _results.value[Action.HR]?.text ?: ""
        set(Action.HR, _results.value[Action.HR]?.ok, "stopped. Last: $last")
        if (sendStop && client.isReady) viewModelScope.launch {
            runCatching { client.send(hrCommand(false), null) }
                .onFailure { log.error("HR stop failed: ${it.message}") }
        }
    }

    private fun hrCommand(start: Boolean): Command =
        if (isCrp) CrpProtocol.measureHeartRate(start) else MoyoungProtocol.heartRateMeasure(start)

    // ---------------------------------------------------------------- 6/7. alarms

    private suspend fun crpAlarmList(cmd: Command): Pair<Frame, List<BandAlarm>> {
        val f = client.send(cmd, ResponseSpec(5_000) { CrpProtocol.isAlarmList(it) }, attempts = 2)
            ?: throw BandException("no 9/1 alarm list")
        return try {
            f to CrpProtocol.decodeAlarmList(f)
        } catch (e: ProtocolException) {
            throw BandException("could not decode alarm list (${e.message}); raw ${f.payload.toHex()}")
        }
    }

    private suspend fun setAlarmCrp(alarm: BandAlarm): String {
        val c = try {
            CrpProtocol.setAlarm(alarm)
        } catch (e: ProtocolException) {
            throw BandException(e.message ?: "refused")
        }
        val (f, list) = crpAlarmList(c)
        val back = list.firstOrNull { it.slot == alarm.slot }
        return "wrote: ${alarm.describe()}\n9/1 payload ${c.payload.toHex()}\nband list: ${f.payload.toHex()}\n" + when {
            back == null -> "⚠️ band reports no slot ${alarm.slot} (${list.size} alarm(s))"
            back == alarm -> "✅ band confirms: ${back.describe()}"
            else -> "⚠️ band reports: ${back.describe()}"
        } + if (!alarm.enabled) "\n(turning an alarm OFF wasn't captured; same command with the enabled byte 0)" else ""
    }

    fun setAlarm(slot: Int, hour: Int, minute: Int, days: Set<DayOfWeek>, enabled: Boolean, mode: AlarmMode) = run(Action.SET_ALARM) {
        if (isCrp) return@run setAlarmCrp(BandAlarm(slot, enabled, hour, minute, days))
        val now = LocalDateTime.now(PRAGUE)
        val alarm = BandAlarm(
            slot, enabled, hour, minute, days,
            oneShotDate = if (days.isEmpty()) MoyoungProtocol.nextOneShotDate(now, hour, minute) else null,
        )
        val out = StringBuilder("wrote: ${alarm.describe()}\n")
        if (mode != AlarmMode.ADVANCED) {
            val c = MoyoungProtocol.setAlarmLegacy(alarm)
            val r = client.send(c, ResponseSpec.sameCmd(MoyoungCmd.SET_ALARM_CLOCK, 1_500, optional = true))
            out.appendLine("0x11 payload ${c.payload.toHex()}" + responseNote(r))
        }
        if (mode != AlarmMode.LEGACY) {
            val c = MoyoungProtocol.setAlarmAdvanced(alarm)
            val r = client.send(c, ResponseSpec.sameCmd(MoyoungCmd.ADVANCED_QUERY, 1_500, optional = true))
            out.appendLine("0xB9 payload ${c.payload.toHex()}" + responseNote(r))
        }
        // Read back to verify.
        try {
            val list = queryAlarmList()
            val back = list.firstOrNull { it.slot == slot }
            out.append(
                when {
                    back == null -> "⚠️ read-back: band reports no slot $slot (${list.size} alarm(s) returned)"
                    back == alarm -> "✅ read-back matches: ${back.describe()}"
                    else -> "⚠️ read-back differs: ${back.describe()}"
                },
            )
        } catch (e: BandException) {
            out.append("⚠️ read-back failed: ${e.message}")
        }
        out.toString()
    }

    fun deleteAlarm(slot: Int) = run(Action.SET_ALARM) {
        if (isCrp) throw BandException("Deleting wasn't captured from Da Halo, so nothing was sent. Set the slot OFF instead.")
        val c = MoyoungProtocol.deleteAlarmAdvanced(slot)
        val r = client.send(c, ResponseSpec.sameCmd(MoyoungCmd.ADVANCED_QUERY, 1_500, optional = true))
        "delete slot $slot sent (${c.payload.toHex()})" + responseNote(r)
    }

    fun readAlarms() = run(Action.READ_ALARMS) {
        val list = if (isCrp) crpAlarmList(CrpProtocol.queryAlarms()).second else queryAlarmList()
        if (list.isEmpty()) "band returned an empty alarm list"
        else list.joinToString("\n") { it.describe() }
    }

    private suspend fun queryAlarmList(): List<BandAlarm> {
        val f = client.send(MoyoungProtocol.queryAlarms(), ResponseSpec(5_000) { MoyoungProtocol.isAlarmResponse(it) }, attempts = 2)
            ?: throw BandException("no alarm response")
        return try {
            MoyoungProtocol.decodeAlarmList(f)
        } catch (e: ProtocolException) {
            throw BandException("could not decode alarm list (${e.message}); raw ${MoyoungCmd.label(f.cmd)} ${f.payload.toHex()}")
        }
    }

    // ---------------------------------------------------------------- 8. sleep

    fun syncSleep() = run(Action.SLEEP) { if (isCrp) syncSleepCrp() else syncSleepClassic() }

    /**
     * What Da Halo's sync polls on the LC116: 7/4, 7/7, 7/8. In the capture they were all zeros
     * (no night recorded yet), so the format is unknown: show raw bytes only.
     */
    private suspend fun syncSleepCrp(): String {
        _sleepSessions.value = emptyList()
        val out = StringBuilder()
        var answered = 0
        for (c in listOf(CrpCmd.SLEEP_LIST, CrpCmd.SLEEP_7_7, CrpCmd.SLEEP_7_8)) {
            val cmd = CrpProtocol.querySleep7(c)
            set(Action.SLEEP, null, out.toString() + "requesting 7/$c…", running = true)
            try {
                val f = client.send(cmd, ResponseSpec.crp(cmd, SLEEP_TIMEOUT_MS)) ?: continue
                answered++
                val empty = f.payload.all { it.toInt() == 0 }
                out.appendLine("✅ 7/$c: ${f.payload.size} B${if (empty) " (all zeros: nothing recorded)" else ""}")
                out.appendLine("     raw ${f.payload.toHex()}")
            } catch (e: BandException) {
                out.appendLine("❌ 7/$c: ${e.message}")
            }
        }
        if (answered == 0) throw BandException(out.toString().trim() + "\n(Did the key handshake run?)")
        out.append("Sleep format unknown until there's a night with data: wear it overnight, then Sync and share the log.")
        return out.toString()
    }

    private fun appendSession(out: StringBuilder, label: String, s: SleepSession, frame: Frame) {
        out.appendLine("✅ $label: ${s.start.toLocalTime()}–${s.end.toLocalTime()} (${s.start.toLocalDate()}), asleep ${MoyoungSleep.formatDuration(s.totalSleep)}")
        s.stageTotals().forEach { (k, v) -> out.appendLine("     ${k.label}: ${MoyoungSleep.formatDuration(v)}") }
        s.warnings.forEach { out.appendLine("     ⚠️ $it") }
        out.appendLine("     raw ${frame.payload.toHex()}")
    }

    private fun finishSleep(out: StringBuilder, sessions: List<SleepSession>): String {
        _sleepSessions.value = sessions
        if (out.contains("❌") && sessions.isEmpty() && !out.contains("✅")) throw BandException(out.toString().trim())
        return out.toString().trim()
    }

    private suspend fun syncSleepClassic(): String {
        val now = LocalDateTime.now(PRAGUE)
        val sessions = mutableListOf<SleepSession>()
        val out = StringBuilder()
        val requests = listOf(
            SleepRequest.TODAY to MoyoungProtocol.syncSleepToday(),
            SleepRequest.YESTERDAY to MoyoungProtocol.syncPast(MoyoungCmd.ARG_YESTERDAY_SLEEP),
            SleepRequest.DAY_BEFORE to MoyoungProtocol.syncPast(MoyoungCmd.ARG_DAY_BEFORE_YESTERDAY_SLEEP),
        )
        for ((req, cmd) in requests) {
            set(Action.SLEEP, null, out.toString() + "requesting ${req.label}…", running = true)
            val frame: Frame? = try {
                client.send(cmd, ResponseSpec(SLEEP_TIMEOUT_MS) { matchesRequest(it, cmd) })
            } catch (e: BandException) {
                out.appendLine("❌ ${req.label}: ${e.message}")
                continue
            }
            if (frame == null) continue
            try {
                val data = MoyoungSleep.sleepDataFromFrame(frame)
                val entries = MoyoungSleep.parseEntries(data, req, now)
                val s = MoyoungSleep.buildSession(entries, req.label)
                if (s == null) {
                    out.appendLine("✅ ${req.label}: no sleep recorded (raw ${frame.payload.toHex()})")
                } else {
                    sessions += s
                    appendSession(out, req.label, s, frame)
                }
            } catch (e: ProtocolException) {
                out.appendLine("⚠️ ${req.label}: parse failed (${e.message})")
                out.appendLine("     raw ${MoyoungCmd.label(frame.cmd)} ${frame.payload.toHex()}")
            }
        }
        return finishSleep(out, sessions)
    }

    // ---------------------------------------------------------------- 9. GB fetch replica

    /**
     * Sends, one at a time, every request Gadgetbridge's FetchDataOperation sends in one batch,
     * and reports which ones the band answers. GB waits for 3 sleep + 3 steps answers with no
     * timeout, so any missing one here explains "Fetching activity data" hanging forever.
     */
    fun gbFetchReplica() = run(Action.FETCH) {
        val out = StringBuilder()
        if (isCrp) out.appendLine(
            "This band speaks CRP (FDDA), not classic Moyoung (FEEA). Gadgetbridge writes its fetch requests " +
                "to FEE2, which this band doesn't have, then waits for answers with no timeout: that is the 20-min hang. " +
                "Below: read-only CRP queries Da Halo uses. Run the key handshake first or most of them stay silent.",
        )
        val steps = if (isCrp) crpProbeSteps() else listOf(
            Step("0x33 03 sleep yesterday") { frameInfo(MoyoungProtocol.syncPast(3)) },
            Step("0x33 04 sleep day-before") { frameInfo(MoyoungProtocol.syncPast(4)) },
            Step("0x32 sleep today") { frameInfo(MoyoungProtocol.syncSleepToday()) },
            Step("0x33 01 steps yesterday") { stepsInfo(MoyoungProtocol.syncPast(1)) },
            Step("0x33 02 steps day-before") { stepsInfo(MoyoungProtocol.syncPast(2)) },
            Step("read FEE1 steps today") {
                val v = client.readCharacteristic(MoyoungUuids.SERVICE, MoyoungUuids.CHAR_STEPS)
                "${v.toHex()} → ${runCatching { MoyoungProtocol.decodeSteps(v) }.getOrElse { it.message }}"
            },
            Step("0x37 training summary (GB doesn't wait for it)") { frameInfo(MoyoungProtocol.queryMovementHeartRate()) },
            Step("0x35 00 past HR (GB doesn't wait for it)") { frameInfo(MoyoungProtocol.queryPastHeartRate1(0)) },
        )
        var answered = 0
        for ((label, block) in steps) {
            set(Action.FETCH, null, out.toString() + "→ $label …", running = true)
            try {
                out.appendLine("✅ $label: ${block()}")
                answered++
            } catch (e: BandException) {
                out.appendLine("❌ $label: ${e.message}")
            }
        }
        out.append("$answered/${steps.size} answered")
        out.toString()
    }

    /** Read-only CRP queries Da Halo sends (plus 3/6). Nothing is changed. */
    private fun crpProbeSteps() = listOf(
        Step("3/3 firmware version") { crpInfo(CrpProtocol.queryFirmware()) { CrpProtocol.decodeFirmware(it) } },
        Step("3/4 firmware hash") { crpInfo(CrpProtocol.queryFwHash()) { String(it, Charsets.US_ASCII) } },
        Step("3/6 battery") { crpInfo(CrpProtocol.queryBattery()) },
        Step("2/6 all-day HR interval") { crpInfo(CrpProtocol.queryTimingHrState()) { p -> "raw ${p.firstOrNull()?.toInt()?.and(0xFF)} (Da Halo saw 01)" } },
        Step("2/15 HR timeline today, page 1") {
            crpInfo(CrpProtocol.queryTimingHr(0, 1)) { p -> p.drop(2).map { it.toInt() and 0xFF }.filter { it != 0 }.joinToString(" ", "nonzero bpm: ") }
        },
        Step("9/1 03 alarm list") { crpInfo(CrpProtocol.queryAlarms()) { p -> "${p.getOrNull(1)?.toInt() ?: "?"} alarm(s)" } },
        Step("7/4 sleep list") { crpInfo(CrpProtocol.querySleep7(CrpCmd.SLEEP_LIST)) },
    )

    private suspend fun crpInfo(cmd: Command, decode: ((ByteArray) -> String)? = null): String {
        val f = client.send(cmd, ResponseSpec.crp(cmd, FETCH_TIMEOUT_MS)) ?: throw BandException("no response")
        val d = decode?.let { runCatching { it(f.payload) }.getOrElse { e -> "decode failed: ${e.message}" } }
        return "${f.payload.size} B: ${f.payload.toHex()}" + (d?.let { " → $it" } ?: "")
    }

    private class Step(val label: String, val block: suspend () -> String) {
        operator fun component1() = label
        operator fun component2() = block
    }

    private suspend fun frameInfo(cmd: Command): String {
        val f = client.send(cmd, ResponseSpec(FETCH_TIMEOUT_MS) { matchesRequest(it, cmd) })
            ?: throw BandException("no response")
        return "${f.payload.size} B: ${f.payload.toHex()}"
    }

    private suspend fun stepsInfo(cmd: Command): String {
        val f = client.send(cmd, ResponseSpec(FETCH_TIMEOUT_MS) { matchesRequest(it, cmd) })
            ?: throw BandException("no response")
        val decoded = runCatching { MoyoungProtocol.decodeSteps(f.payload.copyOfRange(1, f.payload.size)) }
            .map { "${it.steps} steps, ${it.distanceMeters} m, ${it.calories} kcal" }
            .getOrElse { "decode failed: ${it.message}" }
        return "${f.payload.toHex()} → $decoded"
    }

    /** 0x33 responses echo the arg byte, so match it too. */
    private fun matchesRequest(f: Frame, cmd: Command): Boolean {
        if (f.cmd != cmd.cmd) return false
        if (cmd.cmd == MoyoungCmd.SYNC_PAST_SLEEP_AND_STEP) return f.payload.isNotEmpty() && f.payload[0] == cmd.payload[0]
        return true
    }

    // ---------------------------------------------------------------- helpers

    private fun responseNote(f: Frame?): String =
        if (f == null) "\n(no response frame — normal for set commands)" else "\nresponse ${f.label}: ${f.payload.toHex()}"

    private fun set(action: Action, ok: Boolean?, text: String, running: Boolean = false) =
        _results.update { it + (action to ActionResult(running, ok, text)) }

    private fun guard(block: () -> Unit) {
        try {
            block()
        } catch (e: BandException) {
            _uiError.value = e.message
        }
    }

    /** Runs a button action: one at a time per button, never silent, never unbounded. */
    private fun run(action: Action, block: suspend () -> String) {
        if (jobs[action]?.isActive == true) return
        if (!client.isReady) {
            set(action, false, "Not connected")
            return
        }
        jobs[action] = viewModelScope.launch {
            set(action, null, "running…", running = true)
            try {
                set(action, true, block())
            } catch (e: CancellationException) {
                set(action, false, "cancelled")
                throw e
            } catch (e: BandException) {
                log.error("${action.title}: ${e.message}")
                set(action, false, e.message ?: e.toString())
            } catch (e: Exception) {
                log.error("${action.title}: unexpected ${e::class.simpleName}: ${e.message}")
                set(action, false, "${e::class.simpleName}: ${e.message}")
            }
        }
    }

    override fun onCleared() {
        client.disconnect("app closed")
        super.onCleared()
    }

    companion object {
        val PRAGUE: ZoneId = ZoneId.of("Europe/Prague")
        const val SLEEP_TIMEOUT_MS = 30_000L
        const val FETCH_TIMEOUT_MS = 10_000L
        const val DEFAULT_MAC = "D9:D3:A7:41:71:55"
        private const val PREF_BIND_KEY = "crp_bind_key"
        private const val PREF_LAST_MAC = "last_mac"
    }
}
