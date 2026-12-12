package com.bandprobe.app

import android.content.Context
import com.bandprobe.health.HealthController.LiveReason
import com.bandprobe.health.SleepScorer
import com.bandprobe.band.SleepStage
import com.bandprobe.health.StreamLinkProtocol
import com.bandprobe.health.StreamLinkProtocol.Event
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Link to the stream widget on the PC, over the home network only (docs/stream-link.md).
 * Band Probe asks the widget for events (long poll) and sends live heart rate and each night's
 * sleep. Every request goes to the one private address set in the app ([StreamLinkProtocol.parseTarget]
 * refuses anything else), carries the pairing token, and never follows redirects.
 */
class StreamLink(private val hub: BandHub, context: Context) {
    private val prefs = context.getSharedPreferences("bandprobe", Context.MODE_PRIVATE)
    private val health get() = hub.health

    private val _enabled = MutableStateFlow(prefs.getBoolean(P_ENABLED, false))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val _address = MutableStateFlow(prefs.getString(P_ADDRESS, "") ?: "")
    val address: StateFlow<String> = _address.asStateFlow()
    private val _token = MutableStateFlow(prefs.getString(P_TOKEN, null) ?: newTokenValue().also { prefs.edit().putString(P_TOKEN, it).apply() })
    /** Pairing token: typed into the widget's settings, sent with every request. */
    val token: StateFlow<String> = _token.asStateFlow()
    private val _status = MutableStateFlow("Off")
    val status: StateFlow<String> = _status.asStateFlow()
    private val _recent = MutableStateFlow<List<String>>(emptyList())
    /** Last few things the widget asked for, newest first. */
    val recent: StateFlow<List<String>> = _recent.asStateFlow()

    private var job: Job? = null
    private var lastBuzzAt = 0L

    init { restart() }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        prefs.edit().putBoolean(P_ENABLED, on).apply()
        restart()
    }

    fun setAddress(text: String) {
        _address.value = text.trim()
        prefs.edit().putString(P_ADDRESS, _address.value).apply()
        restart()
    }

    fun newToken() {
        _token.value = newTokenValue()
        prefs.edit().putString(P_TOKEN, _token.value).apply()
        restart()
    }

    private fun restart() {
        job?.cancel()
        dropRemoteLive()
        if (!_enabled.value) { _status.value = "Off"; return }
        val t = StreamLinkProtocol.parseTarget(_address.value)
        if (t == null) { _status.value = "Type the PC's address on your home network, e.g. 10.0.0.5:7777"; return }
        job = hub.scope.launch {
            launch { eventLoop(t) }
            launch { hrLoop(t) }
            launch { sleepLoop(t) }
        }
    }

    // ---------------------------------------------------------------- loops

    private suspend fun eventLoop(t: StreamLinkProtocol.Target) {
        var since: Long? = null
        var wait = 5_000L
        while (true) {
            try {
                if (since == null) {
                    _status.value = "Connecting to ${t.base}…"
                    val (code, body) = http(t, "POST", "/api/band/hello", helloBody())
                    check(code, body)
                    since = StreamLinkProtocol.parseNext(http(t, "GET", "/api/band/events", null).also { check(it.first, it.second) }.second) ?: 0
                }
                val (code, body) = http(t, "GET", "/api/band/events?since=$since&wait=25", null)
                check(code, body)
                _status.value = "Linked to ${t.base} · ${LocalTime.now().format(HM)}"
                wait = 5_000L
                StreamLinkProtocol.parseEvents(body).forEach { handle(it) }
                StreamLinkProtocol.parseNext(body)?.let { since = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _status.value = "Can't reach the widget: ${e.message}. Retrying in ${wait / 1000} s."
                dropRemoteLive()
                since = null
                delay(wait)
                wait = (wait * 2).coerceAtMost(60_000L)
            }
        }
    }

    private fun handle(e: Event) {
        val now = System.currentTimeMillis()
        val text = when (e) {
            is Event.Buzz -> {
                val ok = now - lastBuzzAt >= MIN_BUZZ_GAP_MS && health.remoteBuzz(e.count, e.long)
                if (ok) lastBuzzAt = now
                "buzz ×${e.count}${if (e.long) " + long" else ""} (${e.reason.ifEmpty { "no reason" }})" + if (ok) "" else " · skipped: band busy or not connected"
            }
            is Event.Match -> {
                health.setLiveReason(LiveReason.MATCH, e.started)
                "match ${if (e.started) "started" else "ended"}${e.map?.let { " · $it" } ?: ""}"
            }
            is Event.Stream -> {
                health.setLiveReason(LiveReason.STREAM, e.started)
                "stream ${if (e.started) "live: heart rate on" else "ended"}"
            }
            is Event.Unknown -> "ignored unknown event '${e.type}'"
        }
        hub.log.info("stream link: $text")
        _recent.update { (listOf("${LocalTime.now().format(HM)} $text") + it).take(6) }
    }

    /** What the widget switched on goes off when the link drops; the app's own switch stays. */
    private fun dropRemoteLive() {
        health.setLiveReason(LiveReason.MATCH, false)
        health.setLiveReason(LiveReason.STREAM, false)
    }

    /** Live heart rate, every second for the overlay; dropped (not resent) if the widget is away. */
    private suspend fun hrLoop(t: StreamLinkProtocol.Target) {
        val buf = ArrayList<Pair<Long, Int>>()
        val collector = hub.scope.launch { health.bpmSamples.collect { synchronized(buf) { buf += it } } }
        try {
            while (true) {
                delay(1_000)
                val batch = synchronized(buf) { buf.toList().also { buf.clear() } }
                if (batch.isEmpty()) continue
                val today = health.today.value
                runCatching { http(t, "POST", "/api/band/hr", StreamLinkProtocol.hrBody(batch, today.battery, today.worn)) }
            }
        } finally {
            collector.cancel()
        }
    }

    /** Each finished night once, after the sync that brought it. */
    private suspend fun sleepLoop(t: StreamLinkProtocol.Target) {
        health.today.map { it.lastSync }.distinctUntilChanged().collect {
            val (night, e) = health.finishedNight() ?: return@collect
            val date = night.date.toString()
            if (prefs.getString(P_SLEEP_SENT, null) == date) return@collect
            val score = SleepScorer.score(night, e)
            val m = e.stageMinutes()
            val hm = DateTimeFormatter.ofPattern("HH:mm")
            val body = buildString {
                append("{\"date\":\"$date\",\"asleepMin\":${e.asleepMin},\"inBedMin\":${e.inBedMin},\"efficiency\":${e.efficiency}")
                append(",\"inBed\":\"${night.timeAt(e.onset).format(hm)}\",\"wokeUp\":\"${night.timeAt(e.wake).format(hm)}\"")
                e.latencyMin?.let { append(",\"latencyMin\":$it") }
                score?.let { append(",\"score\":${it.score},\"scoreLabel\":${StreamLinkProtocol.str(it.label)}") }
                if (e.hasStages) append(",\"stages\":{\"deep\":${m[SleepStage.DEEP]},\"rem\":${m[SleepStage.REM]},\"light\":${m[SleepStage.LIGHT]},\"awake\":${m[SleepStage.AWAKE]}}")
                e.lowestHr?.let { append(",\"lowestHr\":$it") }
                e.avgHr?.let { append(",\"avgHr\":$it") }
                e.avgHrv?.let { append(",\"avgHrv\":$it") }
                append(",\"fromBand\":${e.fromBand}}")
            }
            val ok = runCatching { http(t, "POST", "/api/band/sleep", body).first in 200..299 }.getOrDefault(false)
            if (ok) prefs.edit().putString(P_SLEEP_SENT, date).apply()
        }
    }

    // ---------------------------------------------------------------- HTTP

    private fun helloBody(): String {
        val today = health.today.value
        return "{\"app\":\"band-probe\",\"version\":${StreamLinkProtocol.VERSION},\"bandConnected\":${hub.client.isReady}" +
            (today.battery?.let { ",\"battery\":$it" } ?: "") + "}"
    }

    private fun check(code: Int, body: String) {
        when {
            code == 401 || code == 403 -> throw IllegalStateException("token refused: type the token from Band Probe into the widget's settings")
            code == 404 -> throw IllegalStateException("the widget doesn't have the Band Probe link yet (404)")
            code !in 200..299 -> throw IllegalStateException("HTTP $code ${body.take(80)}")
        }
    }

    private suspend fun http(t: StreamLinkProtocol.Target, method: String, path: String, body: String?): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            // Checked again here, so nothing but a private address is ever contacted.
            require(StreamLinkProtocol.isPrivate(t.host)) { "not a home-network address" }
            val c = URL(t.base + path).openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.useCaches = false
                c.connectTimeout = 5_000
                c.readTimeout = 35_000
                c.requestMethod = method
                c.setRequestProperty(StreamLinkProtocol.TOKEN_HEADER, _token.value)
                c.setRequestProperty("Accept", "application/json")
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toByteArray()) }
                }
                val code = c.responseCode
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                val text = stream?.use { readCapped(it) } ?: ""
                code to text
            } finally {
                c.disconnect()
            }
        }

    /** At most 64 KB of a reply: the widget's answers are tiny. */
    private fun readCapped(input: java.io.InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (out.size() < 64 * 1024) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toString("UTF-8")
    }

    companion object {
        private const val P_ENABLED = "sl_enabled"
        private const val P_ADDRESS = "sl_address"
        private const val P_TOKEN = "sl_token"
        private const val P_SLEEP_SENT = "sl_sleep_sent"
        private const val MIN_BUZZ_GAP_MS = 3_000L
        private val HM = DateTimeFormatter.ofPattern("HH:mm")

        private fun newTokenValue(): String {
            val b = ByteArray(8).also { SecureRandom().nextBytes(it) }
            return b.joinToString("") { "%02x".format(it) }
        }
    }
}
