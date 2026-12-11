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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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
    BATTERY("Read battery"),
    INFO("Device info / firmware"),
    TIME("Sync time (Europe/Prague)"),
    FIND("Vibrate / find band"),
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

    private val jobs = mutableMapOf<Action, Job>()
    private var hrJob: Job? = null

    init {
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
        viewModelScope.launch {
            try {
                client.connect(address)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiError.value = "Connect failed: ${e.message}"
            }
        }
    }

    fun disconnect() {
        stopHeartRate(sendStop = false)
        jobs.values.forEach { it.cancel() }
        client.disconnect()
    }

    fun setVersionOverride(v: MoyoungClient.VersionOverride) { client.versionOverride = v }
    fun setForce20(b: Boolean) { client.force20ByteChunks = b }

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

    fun findBand() = run(Action.FIND) {
        val cmd = findCommand()
        val resp = client.send(cmd, if (isCrp) ResponseSpec.crp(cmd, 1_500, optional = true) else ResponseSpec.sameCmd(MoyoungCmd.FIND_MY_WATCH, 1_500, optional = true))
        "find command sent. Did the band vibrate?" + responseNote(resp)
    }

    fun buzzFive() = run(Action.FIND) {
        for (i in 1..5) {
            set(Action.FIND, null, "buzz $i/5…", running = true)
            client.send(findCommand(), null)
            if (i < 5) delay(3_000)
        }
        "5 find commands sent, 3 s apart. Count the buzzes you felt."
    }

    private fun findCommand(): Command = if (isCrp) CrpProtocol.findDevice(true) else MoyoungProtocol.findBand()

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

    /** No alarm command is known for CRP bands: refuse instead of guessing bytes. */
    private fun requireAlarmSupport() {
        if (isCrp) throw BandException(
            "This band speaks CRP (service FDDA). No CRP alarm command is known (not in Gadgetbridge or PulseLoop), " +
                "so nothing was sent. Capture Da Halo setting an alarm (docs/SNOOP.md) and send me the btsnoop log.",
        )
    }

    fun setAlarm(slot: Int, hour: Int, minute: Int, days: Set<DayOfWeek>, enabled: Boolean, mode: AlarmMode) = run(Action.SET_ALARM) {
        requireAlarmSupport()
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
        requireAlarmSupport()
        val c = MoyoungProtocol.deleteAlarmAdvanced(slot)
        val r = client.send(c, ResponseSpec.sameCmd(MoyoungCmd.ADVANCED_QUERY, 1_500, optional = true))
        "delete slot $slot sent (${c.payload.toHex()})" + responseNote(r)
    }

    fun readAlarms() = run(Action.READ_ALARMS) {
        requireAlarmSupport()
        val list = queryAlarmList()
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

    private suspend fun syncSleepCrp(): String {
        val now = LocalDateTime.now(PRAGUE)
        val sessions = mutableListOf<SleepSession>()
        val out = StringBuilder()
        if (CrpProtocol.nearSleepRollover(now)) {
            out.appendLine("⚠️ within 5 min of 20:00, when the band's sleep day turns over; dates may be off by one")
        }
        for (day in 0..2) {
            val cmd = CrpProtocol.querySleep(day)
            val label = "CRP day $day (2/14 ${"%02X".format(day)})"
            set(Action.SLEEP, null, out.toString() + "requesting $label…", running = true)
            val frame = try {
                client.send(cmd, ResponseSpec.crp(cmd, SLEEP_TIMEOUT_MS))
            } catch (e: BandException) {
                out.appendLine("❌ $label: ${e.message}")
                continue
            } ?: continue
            try {
                val (_, entries) = CrpProtocol.parseSleep(frame.payload, now)
                val s = MoyoungSleep.buildSession(entries, label)
                if (s == null) {
                    out.appendLine("✅ $label: no sleep recorded (raw ${frame.payload.toHex()})")
                } else {
                    sessions += s
                    appendSession(out, label, s, frame)
                }
            } catch (e: ProtocolException) {
                out.appendLine("⚠️ $label: parse failed (${e.message})")
                out.appendLine("     raw ${frame.label} ${frame.payload.toHex()}")
            }
        }
        return finishSleep(out, sessions)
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
                "Below: read-only CRP queries instead.",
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

    /** Read-only CRP queries: what the band reports about itself, nothing is changed. */
    private fun crpProbeSteps() = listOf(
        Step("3/3 firmware version") { crpInfo(CrpProtocol.queryFirmware()) { CrpProtocol.decodeFirmware(it) } },
        Step("3/6 battery") { crpInfo(CrpProtocol.queryBattery()) },
        Step("2/37 SpO2 support") { crpInfo(CrpProtocol.querySupportSpO2()) },
        Step("2/6 all-day HR interval") { crpInfo(CrpProtocol.queryTimingHrState()) { p -> if (p.isNotEmpty() && p[0].toInt() == 0) "off" else "${p.firstOrNull()?.toInt()?.and(0xFF)} min" } },
        Step("2/15 HR timeline today, frame 0") { crpInfo(CrpProtocol.queryTimingHr(0, 0)) },
        Step("2/14 sleep day 0") { crpInfo(CrpProtocol.querySleep(0)) },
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
    }
}
