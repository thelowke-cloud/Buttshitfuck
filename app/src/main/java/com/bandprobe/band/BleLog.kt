package com.bandprobe.band

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Records every TX/RX frame plus connection events as `timestamp | dir | cmd | hex`.
 *
 * dir values:
 *   TX   full frame written        RX   full frame reassembled from notifications
 *   TX~  one GATT write chunk      RX~  one raw notification fragment
 *   GATT characteristic read/notify on a non-Moyoung characteristic
 *   INFO / WARN / ERR              free text in the hex column
 */
class BleLog(private val capacity: Int = 5000, private val clock: () -> Long = { System.currentTimeMillis() }) {

    data class Entry(val timeMs: Long, val dir: String, val cmd: String, val text: String) {
        fun format(): String = "${TIME.format(Instant.ofEpochMilli(timeMs))} | ${dir.padEnd(4)} | ${cmd.padEnd(26)} | $text"
    }

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    fun add(dir: String, cmd: String, text: String) {
        val e = Entry(clock(), dir, cmd, text)
        _entries.update { old -> if (old.size >= capacity) old.drop(old.size - capacity + 1) + e else old + e }
    }

    fun txFrame(frame: ByteArray, label: String) = add("TX", cmdOf(frame), "${frame.toHex()}   ($label)")
    fun txChunk(chunk: ByteArray, index: Int, count: Int) = add("TX~", "chunk ${index + 1}/$count", chunk.toHex())
    fun rxFragment(fragment: ByteArray) = add("RX~", "fragment", fragment.toHex())
    fun rxFrame(frame: ByteArray) = add("RX", cmdOf(frame), frame.toHex())
    fun gatt(what: String, value: ByteArray) = add("GATT", what, value.toHex())
    fun info(msg: String) = add("INFO", "-", msg)
    fun warn(msg: String) = add("WARN", "-", msg)
    fun error(msg: String) = add("ERR", "-", msg)

    fun clear() = _entries.update { emptyList() }

    fun export(): String = buildString {
        appendLine("# BandProbe log, exported ${TIME_FULL.format(Instant.ofEpochMilli(clock()))}")
        appendLine("# timestamp | dir | cmd | hex")
        entries.value.forEach { appendLine(it.format()) }
    }

    private fun cmdOf(frame: ByteArray): String = when {
        frame.size >= 6 && CrpProtocol.frameLength(frame) > 0 -> "CRP " + CrpCmd.label(frame[4].toInt() and 0xFF, frame[5].toInt() and 0xFF)
        frame.size >= 5 -> MoyoungCmd.label(frame[4].toInt())
        else -> "?"
    }

    companion object {
        private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
        private val TIME_FULL: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    }
}
