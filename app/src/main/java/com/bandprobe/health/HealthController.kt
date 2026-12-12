package com.bandprobe.health

import android.app.Application
import android.content.Context
import com.bandprobe.band.BandAlarm
import com.bandprobe.band.BandException
import com.bandprobe.band.BandFamily
import com.bandprobe.band.BleLog
import com.bandprobe.band.CrpCmd
import com.bandprobe.band.CrpProtocol
import com.bandprobe.band.CrpUuids
import com.bandprobe.band.Frame
import com.bandprobe.band.MoyoungClient
import com.bandprobe.band.MoyoungClient.ResponseSpec
import com.bandprobe.band.MoyoungProtocol
import com.bandprobe.band.MoyoungUuids
import com.bandprobe.band.ProtocolException
import com.bandprobe.band.StepsReading
import com.bandprobe.band.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** What the Today screen shows. Everything is null until the band has told us. */
data class Today(
    val battery: Int? = null,
    val charging: Boolean = false,
    val steps: StepsReading? = null,
    val worn: Boolean? = null,
    val liveBpm: Int? = null,
    /** When [liveBpm] arrived (System.currentTimeMillis). */
    val liveAt: Long = 0,
    val vibration: Int? = null,
    val alarms: List<BandAlarm>? = null,
    /** Today's 288 five-minute HR slots from the band's own log (2/15), 0 = none. */
    val hr: IntArray? = null,
    val lastSync: Instant? = null,
    /** Non-null while a sync runs: what it is doing now. */
    val syncing: String? = null,
    val syncProblems: List<String> = emptyList(),
)

/** Raw band logs for one day, shown as "decoding in progress" until their meaning is confirmed. */
data class RawLogs(
    val date: LocalDate,
    val hrv: IntArray? = null,
    val minutes: IntArray? = null,
    val halfHours: IntArray? = null,
    val summary: IntArray? = null,
    val sleep: List<String> = emptyList(),
    val features: String? = null,
)

/** Settings the band applies by itself (work without the phone). Null = not read yet. */
data class BandSettings(
    val sedentary: CrpProtocol.Sedentary? = null,
    val hrAlert: CrpProtocol.HrAlert? = null,
    val hrvInterval: Int? = null,
    val message: String? = null,
)

data class MeasureState(val metric: Metric, val startedAt: Long, val expectedMs: Long, val live: Int? = null, val note: String? = null)

data class HealthSettings(
    val stepGoal: Int = 8000,
    val notifyGoal: Boolean = true,
    val notifyBattery: Boolean = true,
    val notifyWear: Boolean = false,
    val notifyLink: Boolean = true,
    /** 0 = off. Notify when a heart-rate value above this arrives. */
    val hrHigh: Int = 0,
    /** 0 = off. Buzz the band when fewer than [MOVE_MIN_STEPS] steps in this many minutes (09–21 h). */
    val moveMinutes: Int = 0,
    val autoReconnect: Boolean = true,
    /** Keep the band connected with a foreground service when the app is closed. */
    val background: Boolean = true,
    /** Start that service after the phone reboots. */
    val startOnBoot: Boolean = true,
    /** Minutes between background syncs while connected. The band's logs fill every 5 min. */
    val syncMinutes: Int = 5,
    /** Keep the band measuring heart rate all the time (restarting 1/9 01), except at night. */
    val liveHr: Boolean = false,
    /** Apps whose notifications buzz the band: package -> number of short buzzes (needs Notification access). */
    val appBuzz: Map<String, Int> = emptyMap(),
    /** Buzz while the phone rings. */
    val buzzCalls: Boolean = false,
    /** Only for messages, not likes, comments or follows. */
    val buzzMessagesOnly: Boolean = true,
    /** Not from 22:00 to 08:00. */
    val buzzQuietNight: Boolean = true,
    /** Not when the phone's Do Not Disturb would hide the notification. */
    val buzzFollowDnd: Boolean = true,
    /** Apps that count as scrolling/gaming for the screen-time nudge (needs Usage access). */
    val scrollApps: Set<String> = emptySet(),
    /** Minutes in those apps in one go before the band nudges. */
    val scrollLimit: Int = 20,
    /** Minute of day from which phone use (screen on 5+ min) gets nudged until 05:00; -1 = off. */
    val curfew: Int = -1,
) {
    companion object {
        const val MOVE_MIN_STEPS = 50
        val SYNC_CHOICES = listOf(5, 10, 15, 30)
        /** Live heart rate pauses from 22:00 to 08:00 so the band's own sleep tracking isn't disturbed. */
        const val LIVE_PAUSE_FROM = 22
        const val LIVE_PAUSE_UNTIL = 8
        /** And when the band's battery is at or below this. */
        const val LIVE_MIN_BATTERY = 20

        fun livePaused(hour: Int) = hour >= LIVE_PAUSE_FROM || hour < LIVE_PAUSE_UNTIL
    }
}

/**
 * The "health app" side: keeps today's numbers, spot measurements, history and notifications.
 * Uses only commands already on [CrpCmd.ALLOWED] (all captured from Da Halo). Lives as long as
 * the app process ([com.bandprobe.app.BandHub]); [com.bandprobe.app.BandService] keeps that alive.
 */
class HealthController(
    app: Application,
    private val client: MoyoungClient,
    private val log: BleLog,
    private val scope: CoroutineScope,
) {
    private val appContext: Context = app
    val store = HealthStore(File(app.filesDir, "health"))
    val notifier = Notifier(app)
    private val prefs = app.getSharedPreferences("bandprobe", Context.MODE_PRIVATE)
    private val zone: ZoneId get() = ZoneId.systemDefault()

    private val _today = MutableStateFlow(Today())
    val today: StateFlow<Today> = _today.asStateFlow()

    private val _measuring = MutableStateFlow<MeasureState?>(null)
    val measuring: StateFlow<MeasureState?> = _measuring.asStateFlow()

    private val _lastResult = MutableStateFlow<String?>(null)
    /** Text of the last finished/failed measurement, for the Measure screen. */
    val lastResult: StateFlow<String?> = _lastResult.asStateFlow()

    private val _measurements = MutableStateFlow(store.measurements())
    val measurements: StateFlow<List<Measurement>> = _measurements.asStateFlow()

    private val _stepsHistory = MutableStateFlow(store.stepsByDay())
    val stepsHistory: StateFlow<Map<LocalDate, DaySteps>> = _stepsHistory.asStateFlow()

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<HealthSettings> = _settings.asStateFlow()

    private var features: String? = prefs.getString(PREF_FEATURES, null)
    private val _raw = MutableStateFlow(loadRaw(LocalDate.now(zone)))
    /** The raw logs of [RawLogs.date] (today unless [showRawDay] picked another day). */
    val raw: StateFlow<RawLogs> = _raw.asStateFlow()

    fun showRawDay(date: LocalDate) { _raw.value = loadRaw(date) }

    private fun loadRaw(date: LocalDate) = RawLogs(
        date = date,
        hrv = store.log(DayLog.HRV, date),
        minutes = store.log(DayLog.MINUTES, date),
        halfHours = store.log(DayLog.HALF_HOURS, date),
        summary = store.log(DayLog.SUMMARY, date),
        sleep = store.sleepRaw(),
        features = features,
    )

    /** The night that ends on the morning of [date], from the stored logs. Reads files: call off the main thread. */
    fun night(date: LocalDate): Night = Night.of(date, { store.log(DayLog.MINUTES, it) }, store::hrDay, { store.log(DayLog.HRV, it) }, bandSleeps())

    /** Every sleep the band reported (7/7 replies kept in sleep_raw.txt), oldest first, no repeats. */
    fun bandSleeps(): List<CrpProtocol.BandSleep> {
        val full = store.bandSleepLines().mapNotNull(::decodeBandSleepLine)
        val starts = full.map { it.start }.toSet()
        return (full + latestOnly().filter { it.start !in starts }).sortedBy { it.start }
    }

    private fun decodeBandSleepLine(line: String): CrpProtocol.BandSleep? {
        val p = line.split('|')
        if (p.size != 3) return null
        val sum = CrpProtocol.decodeSleepSummary(p[1].hexOrNull() ?: return null) ?: return null
        val blocks = p[2].hexOrNull()?.let { CrpProtocol.decodeSleepStages(it, sum.start, sum.end) } ?: emptyList()
        return CrpProtocol.BandSleep(sum.start, sum.end, sum.asleepMin, sum.efficiency, blocks)
    }

    private fun String.hexOrNull(): ByteArray? = runCatching { trim().split(' ').map { it.toInt(16).toByte() }.toByteArray() }.getOrNull()

    /** 7/7 replies: start and end only. */
    private fun latestOnly(): List<CrpProtocol.BandSleep> =
        store.sleepRaw().mapNotNull { line ->
            val p = line.split(' ', limit = 3)
            if (p.size < 3 || p[1] != "7/7") return@mapNotNull null
            val bytes = runCatching { p[2].trim().split(' ').map { it.toInt(16).toByte() }.toByteArray() }.getOrNull() ?: return@mapNotNull null
            CrpProtocol.decodeSleepSession(bytes)
        }.distinctBy { it.start }

    /** Non-empty replies to the band's own sleep queries (7/x), kept until their format is decoded. */
    fun sleepRaw(): List<String> = store.sleepRaw()

    fun rawDayText(date: LocalDate): String = store.rawDayText(date) + (features?.let { "features(2/29): $it\n" } ?: "")

    private val _bandSettings = MutableStateFlow(BandSettings())
    val bandSettings: StateFlow<BandSettings> = _bandSettings.asStateFlow()

    private suspend fun readBandSettings() {
        val q1 = CrpProtocol.querySedentary()
        val sed = client.send(q1, ResponseSpec.crp(q1, 3_000))?.let(CrpProtocol::decodeSedentary)
        val q2 = CrpProtocol.queryHrAlert()
        val hr = client.send(q2, ResponseSpec.crp(q2, 3_000))?.let(CrpProtocol::decodeHrAlert)
        val q3 = CrpProtocol.queryHrvInterval()
        val hrv = client.send(q3, ResponseSpec.crp(q3, 3_000))?.let(CrpProtocol::decodeHrvInterval)
        _bandSettings.update { it.copy(sedentary = sed ?: it.sedentary, hrAlert = hr ?: it.hrAlert, hrvInterval = hrv ?: it.hrvInterval) }
    }

    /** Send one band setting, then read all three back so the screen shows what the band kept. */
    private fun changeBandSetting(what: String, cmd: () -> com.bandprobe.band.Command) {
        if (!client.isReady || !isCrp) { _bandSettings.update { it.copy(message = "Not connected") }; return }
        scope.launch {
            _bandSettings.update { it.copy(message = "$what…") }
            val msg = try {
                client.send(cmd(), null)
                delay(300)
                readBandSettings()
                "$what: saved on the band"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "$what failed: ${e.message}"
            }
            _bandSettings.update { it.copy(message = msg) }
        }
    }

    private val _profile = MutableStateFlow(loadProfile())
    /** Your body data, kept on this phone and sent to the band (1/0) like Da Halo does. Null = not set. */
    val profile: StateFlow<CrpProtocol.Profile?> = _profile.asStateFlow()

    private fun loadProfile(): CrpProtocol.Profile? {
        val h = prefs.getInt("p_height", 0)
        if (h == 0) return null
        return CrpProtocol.Profile(h, prefs.getInt("p_weight", 0), prefs.getInt("p_age", 0), prefs.getInt("p_sex", 0), prefs.getInt("p_step", 0))
    }

    fun setProfile(p: CrpProtocol.Profile) {
        CrpProtocol.setUserInfo(p) // validates
        prefs.edit().putInt("p_height", p.heightCm).putInt("p_weight", p.weightKg).putInt("p_age", p.age)
            .putInt("p_sex", p.sex).putInt("p_step", p.stepCm).apply()
        _profile.value = p
        if (client.isReady && isCrp) changeBandSetting("Profile") { CrpProtocol.setUserInfo(p) }
    }

    fun setSedentary(s: CrpProtocol.Sedentary) = changeBandSetting("Sedentary reminder") { CrpProtocol.setSedentary(s) }
    fun setHrAlert(a: CrpProtocol.HrAlert) = changeBandSetting("Heart-rate alert") { CrpProtocol.setHrAlert(a) }
    fun setHrvInterval(code: Int) = changeBandSetting("HRV interval") { CrpProtocol.setHrvInterval(code) }

    private val _alarmMessage = MutableStateFlow<String?>(null)
    val alarmMessage: StateFlow<String?> = _alarmMessage.asStateFlow()

    private var syncJob: Job? = null
    private var measureJob: Job? = null
    private var periodicJob: Job? = null
    private var lastStepsSave = 0L
    private var lastHrHighAt = 0L

    private val isCrp get() = client.family.value == BandFamily.CRP

    init {
        _today.update { it.copy(hr = store.hrDay(LocalDate.now(zone)), steps = store.stepsByDay()[LocalDate.now(zone)]?.let { d -> StepsReading(d.steps, d.meters, d.kcal) }) }
        scope.launch { client.batteryNotifications.collect { onBattery(it.percent, it.charging) } }
        scope.launch { client.stepsNotifications.collect { onSteps(it) } }
        scope.launch { client.standardHeartRate.collect { onLiveBpm(it) } }
        scope.launch {
            client.incoming.collect { inc ->
                val f = inc.frame
                CrpProtocol.decodeWearState(f)?.let { onWear(it) }
                CrpProtocol.decodeHeartRate(f)?.let { hrFinalAt = System.currentTimeMillis(); onLiveBpm(it) }
                // The band pushes its sleep list (7/4) by itself when a sleep ends: read it now.
                if (!inc.solicited && f.group == CrpCmd.GROUP_SLEEP7 && f.cmd == CrpCmd.SLEEP_LIST && f.payload.any { it.toInt() != 0 }) {
                    scope.launch { delay(3_000); sync() }
                }
            }
        }
        scope.launch { moveReminderLoop() }
        scope.launch { screenTimeLoop() }
    }

    // ------------------------------------------------------------------ connection hooks

    /** Called by the hub once the link is up and the key handshake is done. */
    fun onConnected() {
        sync()
        startPeriodic()
        startLive()
    }

    // ------------------------------------------------------------------ live heart rate

    private var liveJob: Job? = null
    /** When the band last sent a final 1/9 value: its measurement is over and needs a restart. */
    @Volatile private var hrFinalAt = 0L

    private val _liveStatus = MutableStateFlow<String?>(null)
    /** Why live heart rate is paused right now, or null when it runs (or is off). */
    val liveStatus: StateFlow<String?> = _liveStatus.asStateFlow()

    private val _liveSeries = MutableStateFlow<List<Int>>(emptyList())
    /** The last few minutes of live values, for a sparkline. */
    val liveSeries: StateFlow<List<Int>> = _liveSeries.asStateFlow()

    private fun startLive() {
        liveJob?.cancel()
        if (!_settings.value.liveHr && !forcedLive) return
        liveJob = scope.launch { liveLoop() }
    }

    /** Why live heart rate is forced on besides the setting: a match, the stream, or a tap in the app. */
    enum class LiveReason(val label: String, val maxMs: Long) {
        MATCH("Match running", 2 * 3_600_000L),
        STREAM("Stream live", 8 * 3_600_000L),
        MANUAL("Live heart rate for stream", 6 * 3_600_000L),
    }

    private val _liveReasons = MutableStateFlow<Set<LiveReason>>(emptySet())
    /** Live heart rate runs while this isn't empty, night pause or not. */
    val liveReasons: StateFlow<Set<LiveReason>> = _liveReasons.asStateFlow()
    private val liveGuards = HashMap<LiveReason, Job>()
    private val forcedLive get() = _liveReasons.value.isNotEmpty()

    /** Turns a reason on or off; each switches itself off after its [LiveReason.maxMs]. */
    fun setLiveReason(r: LiveReason, on: Boolean) {
        liveGuards.remove(r)?.cancel()
        val was = forcedLive
        _liveReasons.update { if (on) it + r else it - r }
        if (on) liveGuards[r] = scope.launch { delay(r.maxMs); setLiveReason(r, false) }
        if (was == forcedLive) return
        log.info("live heart rate ${if (forcedLive) "on" else "off"} (${r.name.lowercase()})")
        if (forcedLive) { if (liveJob?.isActive != true) startLive() }
        else if (!_settings.value.liveHr) liveJob?.cancel()
    }

    private val _bpmSamples = kotlinx.coroutines.flow.MutableSharedFlow<Pair<Long, Int>>(extraBufferCapacity = 64)
    /** Every live heart-rate value as (time, bpm), for the stream link. */
    val bpmSamples: kotlinx.coroutines.flow.SharedFlow<Pair<Long, Int>> = _bpmSamples

    /** A buzz asked for by the stream widget. False if the band can't buzz now. */
    fun remoteBuzz(count: Int, long: Boolean): Boolean {
        if (!client.isReady || !isCrp || buzzJob?.isActive == true || wakeJob?.isActive == true || ringJob?.isActive == true) return false
        buzzOnce {
            pattern(count.coerceIn(1, 3))
            if (long) { delay(500); buzz(2_000) }
        }
        return true
    }

    /**
     * Keeps the band's on-demand HR measurement (1/9 01, the same command as "Measure") running:
     * the band ends each measurement with a final 1/9 value, so it is started again. Pauses at
     * night, when the band is off the wrist or low, and while another measurement or a sync of
     * the settings runs; sends 1/9 00 whenever it pauses or stops.
     */
    private suspend fun liveLoop() {
        var running = false
        var startedAt = 0L
        try {
            while (true) {
                val now = System.currentTimeMillis()
                val t = _today.value
                val pause = when {
                    !client.isReady || !isCrp -> "not connected"
                    !forcedLive && HealthSettings.livePaused(LocalTime.now(zone).hour) -> "paused at night (%02d:00–%02d:00) so the band can track sleep".format(HealthSettings.LIVE_PAUSE_FROM, HealthSettings.LIVE_PAUSE_UNTIL)
                    t.worn == false -> "paused: band is off your wrist"
                    (t.battery ?: 100) <= HealthSettings.LIVE_MIN_BATTERY && !t.charging -> "paused: band battery ${t.battery} %"
                    t.charging -> "paused: band is charging"
                    _measuring.value != null -> "paused during the measurement"
                    else -> null
                }
                _liveStatus.value = pause
                if (pause != null) {
                    if (running) { runCatching { client.send(CrpProtocol.measureHeartRate(false), null) }; running = false }
                    delay(5_000)
                    continue
                }
                val ended = hrFinalAt > startedAt
                val silent = now - startedAt > 90_000 && now - t.liveAt > 60_000
                if (!running || ended || silent) {
                    if (ended) delay(1_000)
                    runCatching { client.send(CrpProtocol.measureHeartRate(true), null) }
                    running = true
                    startedAt = System.currentTimeMillis()
                }
                delay(2_000)
            }
        } finally {
            _liveStatus.value = null
            if (running && client.isReady) withContext(NonCancellable) { runCatching { client.send(CrpProtocol.measureHeartRate(false), null) } }
        }
    }

    /** Quick sync every [HealthSettings.syncMinutes] while connected. Restarted when that setting changes. */
    private fun startPeriodic() {
        periodicJob?.cancel()
        periodicJob = scope.launch {
            while (true) {
                delay(_settings.value.syncMinutes * 60_000L)
                if (client.isReady && syncJob?.isActive != true) doSync(full = false)
            }
        }
    }

    fun onLinkLost(userInitiated: Boolean) {
        periodicJob?.cancel()
        liveJob?.cancel()
        measureJob?.cancel()
        _today.update { it.copy(liveBpm = null, worn = null, syncing = null) }
        if (!userInitiated && _settings.value.notifyLink) {
            notifier.post(Notifier.ID_LINK, Notifier.Channel.BAND, "Band disconnected", if (_settings.value.autoReconnect) "Out of reach or Bluetooth off. Reconnecting when it's back." else "Open the app to reconnect.")
        }
    }

    // ------------------------------------------------------------------ sync

    fun sync() {
        if (syncJob?.isActive == true || !client.isReady) return
        syncJob = scope.launch { doSync(full = true) }
    }

    /**
     * Full sync: band clock, battery, steps, HR log for the last 7 days, vibration level and
     * alarms. The periodic one skips the older HR days and the settings.
     */
    private suspend fun doSync(full: Boolean) {
        val problems = mutableListOf<String>()
        suspend fun step(name: String, block: suspend () -> Unit) {
            _today.update { it.copy(syncing = name) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problems += "$name: ${e.message}"
                log.warn("sync $name: ${e.message}")
            }
        }
        if (isCrp && full) step("Setting band clock") {
            client.send(CrpProtocol.setTime(LocalDateTime.now(TIME_ZONE).withNano(0)), null)
        }
        step("Battery") {
            val b = MoyoungProtocol.decodeBattery(client.readCharacteristic(MoyoungUuids.SERVICE_BATTERY, MoyoungUuids.CHAR_BATTERY_LEVEL))
            onBattery(b.percent, b.charging)
        }
        if (isCrp) {
            step("Steps") { onSteps(MoyoungProtocol.decodeSteps(client.readCharacteristic(CrpUuids.SERVICE, CrpUuids.CHAR_STEPS)), force = true) }
            val today = LocalDate.now(zone)
            // The periodic sync also finishes yesterday once after midnight, so the evening
            // part of last night is complete (sleep uses 20:00–12:00).
            for (day in 0..(if (full) 6 else 1)) {
                if (day > 0 && store.isComplete(null, today.minusDays(day.toLong()), zone)) continue
                step(if (day == 0) "Heart-rate log" else "Heart-rate log, $day day(s) ago") { fetchHrDay(day, pagesFor(day, full, 2)) }
            }
            // Logs Da Halo reads whose meaning is still being worked out: stored raw.
            for (day in 0..(if (full) 6 else 1)) {
                val date = today.minusDays(day.toLong())
                val ago = if (day == 0) "" else ", $day day(s) ago"
                for (kind in DayLog.entries) {
                    if (day > 0 && store.isComplete(kind, date, zone)) continue
                    step("${kind.title}$ago") { fetchLog(kind, day, date, pagesFor(day, full, kind.pages)) }
                }
            }
            step("Sleep") { fetchSleepRaw() }
            if (full && features == null) step("Feature list") {
                val q = CrpProtocol.queryFeatures()
                client.send(q, ResponseSpec.crp(q, 5_000))?.let { f ->
                    features = f.payload.toHex()
                    prefs.edit().putString(PREF_FEATURES, features).apply()
                }
            }
            _raw.value = loadRaw(_raw.value.date)
            if (full) {
                step("Vibration level") {
                    val f = client.send(CrpProtocol.queryVibration(), ResponseSpec(3_000) { CrpProtocol.isVibrationReply(it) }, attempts = 2)
                    f?.let { r -> _today.update { it.copy(vibration = CrpProtocol.decodeVibration(r)) } }
                }
                step("Alarms") { loadAlarms() }
                step("Band settings") { readBandSettings() }
                _profile.value?.let { p -> step("Profile") { client.send(CrpProtocol.setUserInfo(p), null) } }
            }
        }
        _today.update { it.copy(syncing = null, lastSync = Instant.now(), syncProblems = problems) }
    }

    /** One day of a raw log. Stops at the first header-only page: the band has no log that day. */
    private suspend fun fetchLog(kind: DayLog, day: Int, date: LocalDate, wanted: IntRange) {
        val values = IntArray(kind.slots)
        when (kind) {
            DayLog.HRV, DayLog.MINUTES -> {
                val pages = kind.pages
                val size = kind.slots / pages
                val cmd = if (kind == DayLog.HRV) CrpCmd.QUERY_TIMING_HRV else CrpCmd.QUERY_MINUTES
                for (page in 0 until pages) {
                    if (page !in wanted) continue
                    val q = if (kind == DayLog.HRV) CrpProtocol.queryHrvLog(day, page) else CrpProtocol.queryMinuteLog(day, page)
                    val f = client.send(q, ResponseSpec.crp(q, 6_000)) ?: throw BandException("no reply")
                    if (kind == DayLog.HRV) {
                        // 72 x u16 LE per page (144 bytes): one value per 5 minutes.
                        val body = CrpProtocol.decodeLogPage(f, cmd, 2, size * 2).body ?: return
                        CrpProtocol.decodeU16Le(body).copyInto(values, page * size)
                    } else {
                        val body = CrpProtocol.decodeLogPage(f, cmd, 2, size).body ?: return
                        for (i in body.indices) values[page * size + i] = body[i].toInt() and 0xFF
                    }
                }
            }
            DayLog.HALF_HOURS -> {
                val q = CrpProtocol.queryHalfHourLog(day)
                val f = client.send(q, ResponseSpec.crp(q, 6_000)) ?: throw BandException("no reply")
                val body = CrpProtocol.decodeLogPage(f, CrpCmd.QUERY_HALF_HOURS, 1, 96).body ?: return
                CrpProtocol.decodeHalfHours(body).copyInto(values)
            }
            DayLog.SUMMARY -> {
                val q = CrpProtocol.queryDaySummary(day)
                val f = client.send(q, ResponseSpec.crp(q, 6_000)) ?: throw BandException("no reply")
                val body = CrpProtocol.decodeLogPage(f, CrpCmd.QUERY_DAY_SUMMARY, 1, 16).body ?: return
                for (i in body.indices) values[i] = body[i].toInt() and 0xFF
            }
        }
        if (values.any { it != 0 }) store.saveLog(kind, date, values)
    }

    /**
     * 7/4, 7/7, 7/8 as Da Halo polls them (non-empty replies kept raw), then for every night in
     * the 7/4 list that isn't stored yet its summary (7/5 slot) and stages (7/6 slot), the way Da
     * Halo reads them.
     */
    private suspend fun fetchSleepRaw() {
        var list: ByteArray? = null
        for (c in listOf(CrpCmd.SLEEP_LIST, CrpCmd.SLEEP_7_7, CrpCmd.SLEEP_7_8)) {
            val q = CrpProtocol.querySleep7(c)
            val f = client.send(q, ResponseSpec.crp(q, 5_000)) ?: continue
            if (c == CrpCmd.SLEEP_LIST) list = f.payload
            if (f.payload.any { it.toInt() != 0 }) store.addSleepRaw(Instant.now(), "7/$c", f.payload.toHex())
        }
        val have = store.bandSleepLines().map { it.substringBefore('|') }.toSet()
        for ((slot, start) in CrpProtocol.sleepSlots(list ?: return)) {
            if (start.toString() in have) continue
            val q5 = CrpProtocol.querySleepSummary(slot)
            val sum = client.send(q5, ResponseSpec.crp(q5, 5_000)) ?: continue
            val decoded = CrpProtocol.decodeSleepSummary(sum.payload) ?: continue
            if (decoded.start != start) { log.warn("7/5 slot $slot: start ${decoded.start} != list $start"); continue }
            val q6 = CrpProtocol.querySleepStages(slot)
            val stages = client.send(q6, ResponseSpec.crp(q6, 5_000)) ?: continue
            store.saveBandSleep(start, sum.payload.toHex(), stages.payload.toHex())
        }
    }

    /**
     * Which pages of a paged day log to read. The quick sync of today only reads the page that
     * holds "now" (and the one before it just after a page boundary): the older pages can't
     * change, and that makes a 5-minute sync cheap. [pages] = 1 for the unpaged logs.
     */
    private fun pagesFor(day: Int, full: Boolean, pages: Int): IntRange {
        if (full || day != 0 || pages <= 1) return 0 until pages
        val now = LocalTime.now(zone)
        return recentPages(now.hour * 60 + now.minute, pages)
    }

    private suspend fun fetchHrDay(day: Int, wanted: IntRange) {
        val date = LocalDate.now(zone).minusDays(day.toLong())
        val slots = IntArray(HealthStore.SLOTS_PER_DAY)
        var any = false
        for (page in 0..1) {
            if (page !in wanted) continue
            val q = CrpProtocol.queryTimingHr(day, page)
            val f = client.send(q, ResponseSpec.crp(q, 6_000)) ?: throw BandException("no 2/15 reply")
            val p = CrpProtocol.decodeTimingHr(f)
            p.bpm.copyInto(slots, page * 144)
            any = any || p.bpm.any { it > 0 }
        }
        if (any) store.saveHrDay(date, slots)
        if (day == 0) _today.update { it.copy(hr = store.hrDay(date)) }
    }

    // ------------------------------------------------------------------ pushes from the band

    private fun onBattery(percent: Int, charging: Boolean) {
        _today.update { it.copy(battery = percent, charging = charging) }
        val warned = prefs.getBoolean(PREF_BATTERY_WARNED, false)
        if (_settings.value.notifyBattery && !charging && percent <= 20 && !warned) {
            notifier.post(Notifier.ID_BATTERY, Notifier.Channel.BAND, "Band battery $percent %", "Charge it today so tomorrow's alarm still works.")
            prefs.edit().putBoolean(PREF_BATTERY_WARNED, true).apply()
        } else if ((charging || percent >= 30) && warned) {
            prefs.edit().putBoolean(PREF_BATTERY_WARNED, false).apply()
        }
    }

    private fun onSteps(s: StepsReading, force: Boolean = false) {
        _today.update { it.copy(steps = s) }
        val today = LocalDate.now(zone)
        val now = System.currentTimeMillis()
        if (force || now - lastStepsSave > 60_000) {
            lastStepsSave = now
            store.saveSteps(DaySteps(today, s.steps, s.distanceMeters, s.calories))
            _stepsHistory.value = store.stepsByDay()
        }
        val goal = _settings.value.stepGoal
        if (_settings.value.notifyGoal && goal > 0 && s.steps >= goal && prefs.getString(PREF_GOAL_DAY, null) != today.toString()) {
            prefs.edit().putString(PREF_GOAL_DAY, today.toString()).apply()
            notifier.post(Notifier.ID_GOAL, Notifier.Channel.GOALS, "🎉 Step goal reached", "${s.steps} steps today (goal $goal).")
        }
    }

    private fun onWear(worn: Boolean) {
        val was = _today.value.worn
        _today.update { it.copy(worn = worn) }
        if (!worn && was != false && _settings.value.notifyWear) {
            notifier.post(Notifier.ID_WEAR, Notifier.Channel.BAND, "Band is off your wrist", "Put it back on so heart rate and steps keep counting.")
        }
    }

    private fun onLiveBpm(bpm: Int) {
        _today.update { it.copy(liveBpm = bpm, liveAt = System.currentTimeMillis()) }
        _liveSeries.update { (it + bpm).takeLast(300) }
        _bpmSamples.tryEmit(System.currentTimeMillis() to bpm)
        _measuring.update { m -> if (m?.metric == Metric.HR) m.copy(live = bpm) else m }
        val high = _settings.value.hrHigh
        val now = System.currentTimeMillis()
        if (high > 0 && bpm >= high && now - lastHrHighAt > 10 * 60_000L) {
            lastHrHighAt = now
            notifier.post(Notifier.ID_HR_HIGH, Notifier.Channel.BAND, "High heart rate: $bpm bpm", "Above your alert level of $high bpm.")
        }
    }

    // ------------------------------------------------------------------ spot measurements

    /**
     * HR: 1/9 01, the band streams 2A37 and ends with a final 1/9 value (~30 s), then 1/9 00.
     * SpO2: 1/11 01, one 1/11 value ~43 s later. Stress: 1/14 01, one 1/14 value ~31 s later.
     * SpO2/stress have no captured stop command: Cancel only stops waiting.
     */
    fun measure(metric: Metric) {
        if (measureJob?.isActive == true) return
        if (!client.isReady) { _lastResult.value = "Not connected"; return }
        if (!isCrp) { _lastResult.value = "Only for CRP bands like the LC116"; return }
        val expected = when (metric) { Metric.HR -> 30_000L; Metric.SPO2 -> 45_000L; Metric.STRESS -> 35_000L }
        val timeout = expected * 2 + 15_000
        _lastResult.value = null
        measureJob = scope.launch {
            _measuring.value = MeasureState(metric, System.currentTimeMillis(), expected)
            // The live loop sees _measuring and stops its own run; give its 1/9 00 time to go out.
            if (liveJob?.isActive == true) delay(2_500)
            var result: Int? = null
            var offWrist = false
            try {
                val done = kotlinx.coroutines.CompletableDeferred<Int>()
                val listener = launch(start = CoroutineStart.UNDISPATCHED) {
                    client.incoming.collect { inc ->
                        val f: Frame = inc.frame
                        if (CrpProtocol.decodeWearState(f) == false) { offWrist = true; done.completeExceptionally(BandException("off wrist")) }
                        val v = when (metric) {
                            Metric.HR -> CrpProtocol.decodeHeartRate(f)
                            Metric.SPO2 -> CrpProtocol.decodeSpO2(f)
                            Metric.STRESS -> CrpProtocol.decodeStress(f)
                        }
                        if (v != null) done.complete(v)
                        else if (f.group == CrpCmd.GROUP_DEVICE && f.cmd == startCommand(metric).cmd && f.payload.isNotEmpty()) {
                            _measuring.update { it?.copy(note = "band answered ${f.payload.toHex()} (no reading)") }
                        }
                    }
                }
                client.send(startCommand(metric), null)
                result = kotlinx.coroutines.withTimeoutOrNull(timeout) { runCatching { done.await() }.getOrNull() }
                listener.cancel()
                // HR: fall back to the last streamed value if the final 1/9 never came.
                if (result == null && metric == Metric.HR && !offWrist) result = _measuring.value?.live
            } catch (e: CancellationException) {
                _lastResult.value = "Cancelled"
                throw e
            } catch (e: Exception) {
                _lastResult.value = "Failed: ${e.message}"
            } finally {
                if (metric == Metric.HR) withContext(NonCancellable) { runCatching { client.send(CrpProtocol.measureHeartRate(false), null) } }
                _measuring.value = null
            }
            val r = result
            if (r != null) {
                val m = Measurement(metric, Instant.now(), r)
                store.addMeasurement(m)
                _measurements.value = store.measurements()
                _lastResult.value = "${metric.title}: $r ${metric.unit}".trim()
                notifier.post(Notifier.ID_MEASURE, Notifier.Channel.MEASURE, "${metric.emoji} ${metric.title}", "$r ${metric.unit}".trim())
            } else if (_lastResult.value == null) {
                _lastResult.value = if (offWrist) "The band says it's not on your wrist. Put it on snugly and try again."
                else "No reading. Keep still with the band snug above the wrist bone, then try again."
            }
        }
    }

    fun cancelMeasure() { measureJob?.cancel() }

    fun deleteMeasurement(m: Measurement) {
        store.deleteMeasurement(m)
        _measurements.value = store.measurements()
    }

    private fun startCommand(metric: Metric) = when (metric) {
        Metric.HR -> CrpProtocol.measureHeartRate(true)
        Metric.SPO2 -> CrpProtocol.measureSpO2()
        Metric.STRESS -> CrpProtocol.measureStress()
    }

    // ------------------------------------------------------------------ alarms (9/1)

    private suspend fun loadAlarms() {
        val f = client.send(CrpProtocol.queryAlarms(), ResponseSpec(5_000) { CrpProtocol.isAlarmList(it) }, attempts = 2)
            ?: throw BandException("no alarm list")
        _today.update { it.copy(alarms = CrpProtocol.decodeAlarmList(f)) }
    }

    fun refreshAlarms() = alarmOp("Read") { loadAlarms(); "Alarms read from the band" }

    /** 9/1 00 + body; the band answers with the full list, which replaces ours. */
    fun saveAlarm(alarm: BandAlarm) = alarmOp("Save") {
        val cmd = try { CrpProtocol.setAlarm(alarm) } catch (e: ProtocolException) { throw BandException(e.message ?: "refused") }
        val f = client.send(cmd, ResponseSpec(5_000) { CrpProtocol.isAlarmList(it) }, attempts = 1)
        if (f != null) _today.update { it.copy(alarms = CrpProtocol.decodeAlarmList(f)) } else loadAlarms()
        val stored = _today.value.alarms?.firstOrNull { it.slot == alarm.slot }
        when {
            stored == null -> "⚠️ The band didn't keep slot ${alarm.slot}. It may hold fewer alarms."
            stored == alarm -> "Saved %02d:%02d %s".format(alarm.hour, alarm.minute, if (alarm.enabled) "on" else "off")
            else -> "⚠️ Band stored something different: ${stored.describe()}"
        }
    }

    private fun alarmOp(name: String, block: suspend () -> String) {
        if (!client.isReady) { _alarmMessage.value = "Not connected"; return }
        if (!isCrp) { _alarmMessage.value = "Only for CRP bands like the LC116"; return }
        scope.launch {
            _alarmMessage.value = "$name…"
            _alarmMessage.value = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "$name failed: ${e.message}"
            }
        }
    }

    // ------------------------------------------------------------------ vibration + find

    private val _buzzing = MutableStateFlow(false)
    /** True while a Find / vibration-preview buzz runs; the buttons are disabled meanwhile. */
    val buzzing: StateFlow<Boolean> = _buzzing.asStateFlow()
    private var buzzJob: Job? = null

    /** One buzz job at a time: 19:45 log showed 12 taps in 2 s each starting their own 9/2 on/off pair. */
    private fun buzzOnce(block: suspend () -> Unit) {
        if (!client.isReady || !isCrp || buzzJob?.isActive == true || wakeJob?.isActive == true || ringJob?.isActive == true) return
        buzzJob = scope.launch {
            _buzzing.value = true
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("buzz: ${e.message}")
            } finally {
                _buzzing.value = false
            }
        }
    }

    fun setVibration(level: Int) = buzzOnce {
        client.send(CrpProtocol.setVibration(level), null)
        delay(300)
        val f = client.send(CrpProtocol.queryVibration(), ResponseSpec(3_000) { CrpProtocol.isVibrationReply(it) })
        f?.let { r -> _today.update { it.copy(vibration = CrpProtocol.decodeVibration(r)) } }
        buzz(1_500)
    }

    fun findBand() = buzzOnce { buzz(3_500) }

    private suspend fun buzz(ms: Long) {
        client.send(CrpProtocol.findDevice(true), null)
        try {
            delay(ms)
        } finally {
            withContext(NonCancellable) { runCatching { client.send(CrpProtocol.findDevice(false), null) } }
        }
    }

    // ------------------------------------------------------------------ app notifications

    private val lastAppBuzz = HashMap<String, Long>()
    private var ringJob: Job? = null
    private var ringKey: String? = null
    private val _appAlerts = MutableStateFlow<List<String>>(emptyList())
    /** The last few notifications looked at, newest first: "15:52 Instagram message → buzz ×2". */
    val appAlerts: StateFlow<List<String>> = _appAlerts.asStateFlow()

    /** Called by [com.bandprobe.app.AlertListener] on the main thread. */
    fun onAppNotification(key: String, p: AppAlerts.Posted) {
        val s = _settings.value
        val call = AppAlerts.isIncomingCall(p)
        // A call notification changing from ringing to answered ends the ringing.
        if (!call && key == ringKey) ringJob?.cancel()
        if (!call && p.pkg !in s.appBuzz) return
        if (call && !s.buzzCalls) return
        val now = System.currentTimeMillis()
        var d = AppAlerts.decide(p, s, LocalTime.now(zone).hour, now, lastAppBuzz[p.pkg] ?: 0L)
        if (d !is AppAlerts.Decision.Skip && (!client.isReady || !isCrp)) d = AppAlerts.Decision.Skip("band not connected")
        if (d is AppAlerts.Decision.Buzz && (buzzJob?.isActive == true || wakeJob?.isActive == true)) d = AppAlerts.Decision.Skip("band already buzzing")
        if (call && key == ringKey && ringJob?.isActive == true) return // same call updated
        val what = when {
            call -> "call"
            AppAlerts.isMessage(p) -> "message"
            else -> "notification"
        }
        log.info("${appName(p.pkg)} $what (channel ${p.channelId}, category ${p.category}) -> ${d.text}")
        _appAlerts.update { (listOf("${LocalTime.now(zone).format(HM)} ${appName(p.pkg)} $what → ${d.text}") + it).take(5) }
        when (d) {
            is AppAlerts.Decision.Buzz -> { lastAppBuzz[p.pkg] = now; buzzOnce { pattern(d.count) } }
            AppAlerts.Decision.Ring -> ring(key)
            is AppAlerts.Decision.Skip -> Unit
        }
    }

    fun onAppNotificationRemoved(key: String) {
        if (key == ringKey) ringJob?.cancel()
    }

    /** Long buzzes until the call notification goes away (answered, declined, missed) or [AppAlerts.CALL_MAX_MS]. */
    private fun ring(key: String) {
        if (wakeJob?.isActive == true) return
        buzzJob?.cancel()
        ringJob?.cancel()
        ringKey = key
        ringJob = scope.launch {
            try {
                withTimeoutOrNull(AppAlerts.CALL_MAX_MS) {
                    while (true) { buzz(AppAlerts.CALL_ON_MS); delay(AppAlerts.CALL_OFF_MS) }
                }
            } finally {
                ringKey = null
            }
        }
    }

    private suspend fun pattern(count: Int) {
        repeat(count) { i ->
            if (i > 0) delay(AppAlerts.GAP_MS)
            buzz(AppAlerts.BUZZ_MS)
        }
    }

    /** Feel a pattern from the settings card. */
    fun testAppBuzz(count: Int) = buzzOnce { pattern(count) }

    private val appNames = HashMap<String, String>()
    fun appName(pkg: String): String = appNames.getOrPut(pkg) {
        AppAlerts.KNOWN.firstOrNull { it.first == pkg }?.second
            ?: runCatching { appContext.packageManager.let { pm -> pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() } }.getOrDefault(pkg)
    }

    // ------------------------------------------------------------------ wake-up + smart alarm

    /** One step of an escalating wake-up: vibration level, buzz, pause, and how many buzzes. */
    private class WakeStage(val level: Int, val onMs: Long, val offMs: Long, val buzzes: Int)

    /** Gentle -> hard over about 2 minutes, then level 3 with long buzzes until dismissed. */
    private val escalation = listOf(
        WakeStage(1, 2_000, 10_000, 3),
        WakeStage(2, 3_000, 6_000, 4),
        WakeStage(3, 5_000, 2_000, Int.MAX_VALUE),
    )

    data class WakeStatus(val text: String, val running: Boolean)

    private val _wake = MutableStateFlow<WakeStatus?>(null)
    /** The running or last wake-up, for the Alarms screen. */
    val wake: StateFlow<WakeStatus?> = _wake.asStateFlow()
    private var wakeJob: Job? = null

    /**
     * Escalating wake-up: the phone buzzes the band until the step counter has gone up by
     * [stepGoal], the band reports it was taken off (3/7 00), [stopWake] is called, or
     * [SmartAlarm.MAX_WAKE_MS] passes. Shaking the wrist also counts steps.
     */
    fun wakeUp(reason: String, stepGoal: Int = 20) {
        if (wakeJob?.isActive == true) return
        if (!client.isReady || !isCrp) { _wake.value = WakeStatus("Band not connected: can't buzz", false); return }
        ringJob?.cancel()
        buzzJob?.cancel()
        wakeJob = scope.launch {
            val t0 = System.currentTimeMillis()
            var baseline: Int? = _today.value.steps?.steps
            var latest = baseline
            var removed = false
            var buzzes = 0
            fun walked() = if (baseline == null || latest == null) 0 else latest!! - baseline!!
            fun done() = walked() >= stepGoal || removed
            notifier.postWake(reason)
            val watchers = listOf(
                launch(start = CoroutineStart.UNDISPATCHED) {
                    client.stepsNotifications.collect { if (baseline == null) baseline = it.steps; latest = it.steps }
                },
                launch(start = CoroutineStart.UNDISPATCHED) {
                    client.incoming.collect { inc -> if (CrpProtocol.decodeWearState(inc.frame) == false) removed = true }
                },
                // The band doesn't always push steps while buzzing: read the counter too.
                launch {
                    while (true) {
                        delay(2_000)
                        runCatching { MoyoungProtocol.decodeSteps(client.readCharacteristic(CrpUuids.SERVICE, CrpUuids.CHAR_STEPS)).steps }
                            .getOrNull()?.let { s -> if (baseline == null) baseline = s; latest = s }
                    }
                },
            )
            suspend fun waitUnlessDone(ms: Long) {
                val end = System.currentTimeMillis() + ms
                while (!done() && System.currentTimeMillis() < end) delay(200)
            }
            var result = "stopped"
            try {
                var level = -1
                while (!done() && System.currentTimeMillis() - t0 < SmartAlarm.MAX_WAKE_MS) {
                    buzzes++
                    var n = buzzes
                    val st = escalation.first { s -> (n <= s.buzzes).also { if (!it) n -= s.buzzes } }
                    if (st.level != level) { client.send(CrpProtocol.setVibration(st.level), null); level = st.level }
                    _wake.value = WakeStatus("$reason · buzz $buzzes, level $level · steps ${walked()}/$stepGoal. Walk or shake your wrist to stop it.", true)
                    client.send(CrpProtocol.findDevice(true), null)
                    try {
                        waitUnlessDone(st.onMs)
                    } finally {
                        withContext(NonCancellable) { runCatching { client.send(CrpProtocol.findDevice(false), null) } }
                    }
                    waitUnlessDone(st.offMs)
                }
                val secs = (System.currentTimeMillis() - t0) / 1000
                result = when {
                    walked() >= stepGoal -> "Stopped by ${walked()} steps after $secs s"
                    removed -> "Stopped: band taken off after $secs s"
                    else -> "Gave up after $secs s without steps"
                }
            } catch (e: CancellationException) {
                result = "Stopped"
                throw e
            } catch (e: Exception) {
                result = "Failed: ${e.message}"
            } finally {
                watchers.forEach { it.cancel() }
                // Leave the band on 3 so its own alarms stay strong.
                withContext(NonCancellable) { runCatching { client.send(CrpProtocol.setVibration(3), null) } }
                _wake.value = WakeStatus("$reason · $result", false)
                notifier.cancel(Notifier.ID_WAKE)
                log.info("wake-up: $reason, $result, $buzzes buzzes")
            }
        }
    }

    fun stopWake() { wakeJob?.cancel(); smartJob?.cancel() }

    private val _smartAlarm = MutableStateFlow(loadSmartAlarm())
    val smartAlarm: StateFlow<SmartAlarmConfig> = _smartAlarm.asStateFlow()

    private val _smartStatus = MutableStateFlow<String?>(null)
    /** While a window runs: what the last check saw. */
    val smartStatus: StateFlow<String?> = _smartStatus.asStateFlow()
    private var smartJob: Job? = null

    fun setSmartAlarm(c: SmartAlarmConfig) {
        _smartAlarm.value = c
        prefs.edit()
            .putBoolean("sa_enabled", c.enabled).putInt("sa_hour", c.hour).putInt("sa_minute", c.minute)
            .putInt("sa_window", c.window).putString("sa_days", SmartAlarm.encodeDays(c.days))
            .apply()
        com.bandprobe.app.SmartAlarmScheduler.schedule(appContext, c)
    }

    private fun loadSmartAlarm() = SmartAlarmConfig(
        enabled = prefs.getBoolean("sa_enabled", false),
        hour = prefs.getInt("sa_hour", 7),
        minute = prefs.getInt("sa_minute", 0),
        window = prefs.getInt("sa_window", 30).takeIf { it in SmartAlarm.WINDOWS } ?: 30,
        days = SmartAlarm.decodeDays(prefs.getString("sa_days", null)) ?: SmartAlarmConfig().days,
    )

    /**
     * The window before [target]: read today's minute log every [SmartAlarm.CHECK_MS] and wake
     * as soon as it shows movement, else at [target]. [done] runs at the end (wake lock).
     */
    fun runSmartWindow(target: LocalDateTime, done: () -> Unit) {
        if (smartJob?.isActive == true || wakeJob?.isActive == true) { done(); return }
        smartJob = scope.launch {
            try {
                log.info("smart alarm: window until ${target.toLocalTime()}")
                while (LocalDateTime.now(zone).isBefore(target)) {
                    val now = LocalTime.now(zone)
                    val seen = if (client.isReady && isCrp) runCatching { minuteMoving(now) }.getOrElse { log.warn("smart alarm check: ${it.message}"); null } else null
                    _smartStatus.value = "${now.format(HM)}: " + when (seen) {
                        true -> "moving, waking you"
                        false -> "still, checking again in ${SmartAlarm.CHECK_MS / 60_000} min (latest ${target.toLocalTime()})"
                        null -> "band not connected"
                    }
                    if (seen == true) { wakeUp("Smart alarm: moving at ${now.format(HM)}"); break }
                    delay(minOf(SmartAlarm.CHECK_MS, java.time.Duration.between(LocalDateTime.now(zone), target).toMillis().coerceAtLeast(1_000)))
                }
                if (wakeJob?.isActive != true) {
                    if (client.isReady && isCrp) wakeUp("Alarm ${target.toLocalTime()}")
                    else notifier.postAlarmFallback(target.toLocalTime().format(HM))
                }
                wakeJob?.join()
            } finally {
                _smartStatus.value = null
                done()
            }
        }
    }

    /** Reads the page of today's minute log holding [now] (and the one before at a page start). */
    private suspend fun minuteMoving(now: LocalTime): Boolean {
        val minute = now.hour * 60 + now.minute
        return SmartAlarm.moving(readMinutes(minute - SmartAlarm.LOOK, minute), minute)
    }

    /** Today's raw minute log (2/19), only the pages covering minutes [from]..[to] read from the band. */
    private suspend fun readMinutes(from: Int, to: Int): IntArray {
        val values = IntArray(1440)
        val per = DayLog.MINUTES.slots / DayLog.MINUTES.pages
        val pages = (from.coerceAtLeast(0) / per)..(to / per).coerceAtMost(DayLog.MINUTES.pages - 1)
        for (page in pages) {
            val q = CrpProtocol.queryMinuteLog(0, page)
            val f = client.send(q, ResponseSpec.crp(q, 6_000)) ?: throw BandException("no reply")
            val body = CrpProtocol.decodeLogPage(f, CrpCmd.QUERY_MINUTES, 2, per).body ?: continue
            for (i in body.indices) values[page * per + i] = body[i].toInt() and 0xFF
        }
        return values
    }

    // ------------------------------------------------------------------ power nap

    data class NapStatus(val text: String, val running: Boolean)
    private val _nap = MutableStateFlow<NapStatus?>(null)
    val nap: StateFlow<NapStatus?> = _nap.asStateFlow()
    private var napJob: Job? = null

    /** Wakes you [length] minutes after the band's minute log shows you've fallen asleep. */
    fun startNap(length: Int) {
        if (napJob?.isActive == true || wakeJob?.isActive == true) return
        if (!client.isReady || !isCrp) { _nap.value = NapStatus("Connect the band first", false); return }
        val pm = appContext.getSystemService(android.os.PowerManager::class.java)
        val wl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "BandProbe:nap")
            .apply { acquire((length + PowerNap.FALL_ASLEEP_MAX + 15) * 60_000L) }
        napJob = scope.launch {
            val t0 = LocalTime.now(zone)
            val start = t0.hour * 60 + t0.minute
            var onset: Int? = null
            var done = "Stopped"
            try {
                log.info("power nap: $length min")
                while (true) {
                    val nowT = LocalTime.now(zone)
                    var now = nowT.hour * 60 + nowT.minute
                    if (now < start) now += 1440 // past midnight: only the timer counts
                    if (onset == null && now < 1440 && client.isReady) {
                        onset = runCatching { PowerNap.onset(readMinutes(start, now), start, now) }
                            .getOrElse { log.warn("nap check: ${it.message}"); null }
                        if (onset != null) log.info("power nap: asleep from ${hm(onset)}")
                    }
                    val wakeAt = PowerNap.wakeAt(start, onset, length)
                    if (now >= wakeAt) break
                    _nap.value = NapStatus(
                        if (onset == null) "Waiting for you to fall asleep (5 still minutes). Started ${hm(start)}; ends by ${hm(wakeAt)} at the latest."
                        else "Asleep since ${hm(onset)} · waking you at ${hm(wakeAt)}",
                        true,
                    )
                    delay(PowerNap.CHECK_MS)
                }
                done = if (onset != null) "Slept from ${hm(onset)}" else "Didn't see you fall asleep"
                wakeUp("Nap over · $done")
                wakeJob?.join()
            } finally {
                if (wl.isHeld) wl.release()
                _nap.value = NapStatus("Last nap: $done", false)
            }
        }
    }

    fun stopNap() { napJob?.cancel(); wakeJob?.cancel() }

    private fun hm(minuteOfDay: Int) = "%02d:%02d".format((minuteOfDay / 60) % 24, minuteOfDay % 60)

    // ------------------------------------------------------------------ screen time

    private val _screenTime = MutableStateFlow<String?>(null)
    /** "Instagram + TikTok for 23 min, nudged twice" while a session runs. */
    val screenTime: StateFlow<String?> = _screenTime.asStateFlow()

    private suspend fun screenTimeLoop() {
        var sessionKey: Long? = null
        var sent = 0
        var screenOnSince: Long? = null
        var curfewSent = 0
        val pm = appContext.getSystemService(android.os.PowerManager::class.java)
        while (true) {
            delay(30_000)
            val s = _settings.value
            val now = System.currentTimeMillis()
            // Watched apps in one go.
            val start = if (s.scrollApps.isEmpty()) null else runCatching { ScreenTime.sessionStart(usageEvents(now), s.scrollApps) }.getOrNull()
            if (start != sessionKey) { sessionKey = start; sent = 0 }
            if (start != null) {
                val mins = (now - start) / 60_000
                val due = ScreenTime.nudgesDue(mins, s.scrollLimit)
                _screenTime.value = "In ${s.scrollApps.joinToString(" / ") { appName(it) }} for $mins min" + if (sent > 0) " · nudged $sent×" else ""
                if (due > sent && nudge(due, "$mins min of scrolling")) sent = due
            } else {
                _screenTime.value = null
            }
            // Phone in bed.
            val on = pm?.isInteractive == true
            if (!on) { screenOnSince = null; curfewSent = 0; continue }
            if (screenOnSince == null) screenOnSince = now
            val t = LocalTime.now(zone)
            if (ScreenTime.inCurfew(t.hour * 60 + t.minute, s.curfew)) {
                val mins = (now - screenOnSince!!) / 60_000
                if (mins >= ScreenTime.CURFEW_GRACE_MIN) {
                    val due = 1 + ((mins - ScreenTime.CURFEW_GRACE_MIN) / ScreenTime.CURFEW_REPEAT_MIN).toInt()
                    if (due > curfewSent && nudge(due, "phone after bedtime")) curfewSent = due
                }
            }
        }
    }

    /** Nudge [n] (stronger each time). False if the band couldn't buzz, so it's tried again. */
    private fun nudge(n: Int, why: String): Boolean {
        if (!client.isReady || !isCrp || buzzJob?.isActive == true || wakeJob?.isActive == true || ringJob?.isActive == true) return false
        log.info("nudge $n: $why")
        buzzOnce {
            pattern(ScreenTime.buzzesFor(n))
            if (ScreenTime.longBuzzFor(n)) { delay(500); buzz(2_000) }
        }
        return true
    }

    /** Foreground changes of the last 4 hours from Android (needs Usage access). */
    private fun usageEvents(now: Long): List<ScreenTime.Event> {
        val usm = appContext.getSystemService(android.app.usage.UsageStatsManager::class.java) ?: return emptyList()
        val evs = usm.queryEvents(now - 4 * 3_600_000L, now)
        val out = ArrayList<ScreenTime.Event>()
        val e = android.app.usage.UsageEvents.Event()
        while (evs.hasNextEvent()) {
            evs.getNextEvent(e)
            when (e.eventType) {
                android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED -> out += ScreenTime.Event(e.timeStamp, e.packageName, true)
                android.app.usage.UsageEvents.Event.ACTIVITY_PAUSED -> out += ScreenTime.Event(e.timeStamp, e.packageName, false)
                android.app.usage.UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                android.app.usage.UsageEvents.Event.KEYGUARD_SHOWN -> out += ScreenTime.Event(e.timeStamp, null, false)
            }
        }
        return out
    }

    // ------------------------------------------------------------------ session timer

    private val _timer = MutableStateFlow<String?>(null)
    /** For things the phone can't see (a game on the PC): "Ends 21:40". */
    val timer: StateFlow<String?> = _timer.asStateFlow()
    private var timerJob: Job? = null
    private var timerEndMs = 0L

    val timerLengths = listOf(30, 45, 60, 90, 120)

    fun startTimer(minutes: Int) {
        timerJob?.cancel()
        timerEndMs = System.currentTimeMillis() + minutes * 60_000L
        val pm = appContext.getSystemService(android.os.PowerManager::class.java)
        val wl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "BandProbe:timer").apply { acquire((minutes + 35) * 60_000L) }
        timerJob = scope.launch {
            val end = LocalTime.now(zone).plusMinutes(minutes.toLong())
            try {
                _timer.value = "$minutes min · ends ${end.format(HM)}"
                delay(minutes * 60_000L)
                // Time's up, then a stronger reminder every 10 min (three at most).
                for (n in 1..4) {
                    _timer.value = if (n == 1) "Time's up (${end.format(HM)})" else "Time's up ${(n - 1) * 10} min ago"
                    var tries = 0
                    // 3 buzzes, then 3 buzzes and a long one.
                    while (!nudge(if (n == 1) 3 else 4, "timer") && tries++ < 20) delay(3_000)
                    if (n < 4) delay(10 * 60_000L)
                }
            } finally {
                if (wl.isHeld) wl.release()
                _timer.value = null
            }
        }
    }

    fun stopTimer() { timerJob?.cancel() }

    /** Adds [minutes] to the running timer (or starts a new one once time's up). */
    fun extendTimer(minutes: Int) {
        val left = timerEndMs - System.currentTimeMillis()
        startTimer(if (timerJob?.isActive == true && left > 0) ((left + 59_999) / 60_000).toInt() + minutes else minutes)
    }

    // ------------------------------------------------------------------ move reminder

    /**
     * Phone-driven sedentary reminder: between 09:00 and 21:00, if the band is connected and worn
     * and fewer than 50 steps were counted in the last [HealthSettings.moveMinutes], buzz twice
     * and post a notification. Only while the app process is alive.
     */
    private suspend fun moveReminderLoop() {
        var windowStart = System.currentTimeMillis()
        var windowSteps: Int? = null
        while (true) {
            delay(60_000)
            val mins = _settings.value.moveMinutes
            val steps = _today.value.steps?.steps
            val hourOk = LocalTime.now(zone).hour in 9..20
            if (mins <= 0 || !client.isReady || !isCrp || steps == null || !hourOk || _today.value.worn == false || measureJob?.isActive == true) {
                windowStart = System.currentTimeMillis()
                windowSteps = steps
                continue
            }
            val base = windowSteps ?: steps.also { windowSteps = it }
            if (steps - base >= HealthSettings.MOVE_MIN_STEPS || steps < base) {
                windowStart = System.currentTimeMillis()
                windowSteps = steps
                continue
            }
            if (System.currentTimeMillis() - windowStart >= mins * 60_000L) {
                notifier.post(Notifier.ID_MOVE, Notifier.Channel.GOALS, "Time to move", "Only ${steps - base} steps in the last $mins minutes.")
                runCatching { buzz(1_200); delay(800); buzz(1_200) }
                windowStart = System.currentTimeMillis()
                windowSteps = steps
            }
        }
    }

    // ------------------------------------------------------------------ settings

    fun updateSettings(f: (HealthSettings) -> HealthSettings) {
        val old = _settings.value
        val s = f(old)
        _settings.value = s
        if (s.syncMinutes != old.syncMinutes && periodicJob?.isActive == true) startPeriodic()
        if (s.liveHr != old.liveHr) { if (s.liveHr) startLive() else if (!forcedLive) liveJob?.cancel() }
        prefs.edit()
            .putInt("h_step_goal", s.stepGoal)
            .putBoolean("h_notify_goal", s.notifyGoal)
            .putBoolean("h_notify_battery", s.notifyBattery)
            .putBoolean("h_notify_wear", s.notifyWear)
            .putBoolean("h_notify_link", s.notifyLink)
            .putInt("h_hr_high", s.hrHigh)
            .putInt("h_move_minutes", s.moveMinutes)
            .putInt("h_sync_minutes", s.syncMinutes)
            .putBoolean("h_live_hr", s.liveHr)
            .putString("h_app_buzz", AppAlerts.encode(s.appBuzz))
            .putBoolean("h_buzz_calls", s.buzzCalls)
            .putBoolean("h_buzz_dnd", s.buzzFollowDnd)
            .putString("h_scroll_apps", ScreenTime.encode(s.scrollApps))
            .putInt("h_scroll_limit", s.scrollLimit)
            .putInt("h_curfew", s.curfew)
            .putBoolean("h_buzz_msg_only", s.buzzMessagesOnly)
            .putBoolean("h_buzz_quiet", s.buzzQuietNight)
            .putBoolean("h_auto_reconnect", s.autoReconnect)
            .putBoolean("h_background", s.background)
            .putBoolean("h_start_on_boot", s.startOnBoot)
            .apply()
    }

    private fun loadSettings() = HealthSettings(
        stepGoal = prefs.getInt("h_step_goal", 8000),
        notifyGoal = prefs.getBoolean("h_notify_goal", true),
        notifyBattery = prefs.getBoolean("h_notify_battery", true),
        notifyWear = prefs.getBoolean("h_notify_wear", false),
        notifyLink = prefs.getBoolean("h_notify_link", true),
        hrHigh = prefs.getInt("h_hr_high", 0),
        moveMinutes = prefs.getInt("h_move_minutes", 0),
        autoReconnect = prefs.getBoolean("h_auto_reconnect", true),
        background = prefs.getBoolean("h_background", true),
        startOnBoot = prefs.getBoolean("h_start_on_boot", true),
        syncMinutes = prefs.getInt("h_sync_minutes", 5).takeIf { it in HealthSettings.SYNC_CHOICES } ?: 5,
        liveHr = prefs.getBoolean("h_live_hr", false),
        // The first version had one Instagram switch (two buzzes).
        appBuzz = prefs.getString("h_app_buzz", null)?.let(AppAlerts::decode)
            ?: if (prefs.getBoolean("h_buzz_ig", false)) mapOf(AppAlerts.INSTAGRAM to 2) else emptyMap(),
        buzzCalls = prefs.getBoolean("h_buzz_calls", false),
        buzzFollowDnd = prefs.getBoolean("h_buzz_dnd", true),
        scrollApps = ScreenTime.decode(prefs.getString("h_scroll_apps", null)),
        scrollLimit = prefs.getInt("h_scroll_limit", 20).takeIf { it in ScreenTime.LIMITS } ?: 20,
        curfew = prefs.getInt("h_curfew", -1).takeIf { it in ScreenTime.CURFEWS } ?: -1,
        buzzMessagesOnly = prefs.getBoolean("h_buzz_msg_only", true),
        buzzQuietNight = prefs.getBoolean("h_buzz_quiet", true),
    )

    /**
     * The latest night that is over: before 20:00 the one that ended this morning, later still
     * that one until tonight's sleep has started; the night before if you're still asleep.
     */
    fun finishedNight(now: LocalDateTime = LocalDateTime.now(zone)): Pair<Night, SleepEstimate>? {
        var date = latestNightDate(now)
        var n = night(date)
        var e = SleepEstimator.estimate(n, now)
        if (e == null || e.ongoing) {
            date = date.minusDays(1)
            n = night(date)
            e = SleepEstimator.estimate(n, now)?.takeIf { !it.ongoing }
        }
        return e?.let { n to it }
    }

    fun hrDay(date: LocalDate): IntArray? = store.hrDay(date)

    fun exportText(): String = store.exportText()

    companion object {
        /** The band's clock: same zone the Lab "Set time" uses. */
        val TIME_ZONE: ZoneId = ZoneId.of("Europe/Prague")
        private val HM: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
        private const val PREF_GOAL_DAY = "h_goal_notified_day"
        private const val PREF_BATTERY_WARNED = "h_battery_warned"
        private const val PREF_FEATURES = "h_features_2_29"

        /** The page of a day log (split into [pages] equal pages) holding [minuteOfDay], plus the previous one for 15 min after a boundary. */
        fun recentPages(minuteOfDay: Int, pages: Int): IntRange {
            val per = 1440 / pages
            val cur = (minuteOfDay / per).coerceIn(0, pages - 1)
            val from = if (cur > 0 && minuteOfDay % per < 15) cur - 1 else cur
            return from..cur
        }
    }
}
