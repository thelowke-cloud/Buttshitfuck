package com.bandprobe.health

/**
 * The link to the stream widget on the PC (see docs/stream-link.md): only ever to one address on
 * the home network, never the internet. Pure parts here, unit-tested; the HTTP side is
 * [com.bandprobe.app.StreamLink].
 */
object StreamLinkProtocol {
    const val TOKEN_HEADER = "X-Band-Token"
    const val VERSION = 1

    /** host:port of a private (LAN) address, typed as an IP: names could resolve to anywhere. */
    data class Target(val host: String, val port: Int) {
        val base: String get() = if (':' in host) "http://[$host]:$port" else "http://$host:$port"
    }

    /** Parses "10.0.0.5:7777" (or "[fd00::5]:7777"); null unless it is a private address with a port. */
    fun parseTarget(text: String): Target? {
        val t = text.trim().removePrefix("http://").trimEnd('/')
        val host: String
        val portText: String
        if (t.startsWith("[")) {
            val end = t.indexOf(']').takeIf { it > 0 } ?: return null
            host = t.substring(1, end)
            portText = t.substring(end + 1).removePrefix(":")
        } else {
            host = t.substringBefore(':')
            portText = t.substringAfter(':', "")
        }
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return if (isPrivate(host)) Target(host, port) else null
    }

    /** 10/8, 172.16/12, 192.168/16, or IPv6 unique-local (fc00::/7) / link-local (fe80::/10). */
    fun isPrivate(host: String): Boolean {
        if (':' in host) {
            val first = host.substringBefore(':').toIntOrNull(16) ?: return false
            return first and 0xFE00 == 0xFC00 || first and 0xFFC0 == 0xFE80
        }
        val p = host.split('.')
        if (p.size != 4) return false
        val b = p.map { s -> s.toIntOrNull()?.takeIf { it in 0..255 && s == it.toString() } ?: return false }
        return b[0] == 10 || (b[0] == 172 && b[1] in 16..31) || (b[0] == 192 && b[1] == 168)
    }

    /** What the widget can ask for. */
    sealed class Event(val id: Long) {
        /** Buzz [count] (1–3) short times, then a long one if [long]. [reason] goes to the log. */
        class Buzz(id: Long, val count: Int, val long: Boolean, val reason: String) : Event(id)
        /** A match started or ended: live heart rate runs in between. */
        class Match(id: Long, val started: Boolean, val map: String?) : Event(id)
        /** The stream went live or ended: live heart rate runs in between (for the overlay). */
        class Stream(id: Long, val started: Boolean) : Event(id)
        class Unknown(id: Long, val type: String) : Event(id)
    }

    /** Reply of GET /api/band/events: {"events":[{"id":1,"type":"buzz",...}], "next": 1}. */
    fun parseEvents(body: String): List<Event> {
        val root = MiniJson.parse(body) as? Map<*, *> ?: return emptyList()
        val list = root["events"] as? List<*> ?: return emptyList()
        return list.mapNotNull { e ->
            val o = e as? Map<*, *> ?: return@mapNotNull null
            val id = (o["id"] as? Number)?.toLong() ?: return@mapNotNull null
            when (val type = o["type"] as? String ?: "") {
                "buzz" -> Event.Buzz(
                    id,
                    ((o["count"] as? Number)?.toInt() ?: 1).coerceIn(1, 3),
                    o["long"] == true,
                    (o["reason"] as? String ?: "").take(60),
                )
                "match" -> Event.Match(id, o["state"] == "start", (o["map"] as? String)?.take(30))
                "stream" -> Event.Stream(id, o["state"] == "start")
                else -> Event.Unknown(id, type.take(30))
            }
        }
    }

    /** "next" of an events reply: the id to wait after. */
    fun parseNext(body: String): Long? = ((MiniJson.parse(body) as? Map<*, *>)?.get("next") as? Number)?.toLong()

    /** JSON string with the few characters that need escaping escaped. */
    fun str(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }

    fun hrBody(samples: List<Pair<Long, Int>>, battery: Int?, worn: Boolean?): String =
        "{\"samples\":[" + samples.joinToString(",") { "{\"t\":${it.first},\"bpm\":${it.second}}" } + "]" +
            (battery?.let { ",\"battery\":$it" } ?: "") + (worn?.let { ",\"worn\":$it" } ?: "") + "}"
}

/** Just enough JSON for the widget's replies: objects, arrays, strings, numbers, true/false/null. */
object MiniJson {
    fun parse(s: String): Any? = runCatching { P(s).run { value().also { ws(); if (i != s.length) error("trailing") } } }.getOrNull()

    private class P(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            if (i >= s.length) error("end")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> string()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else error("bad char $c")
            }
        }
        fun lit(w: String, v: Any?): Any? { if (!s.startsWith(w, i)) error("bad literal"); i += w.length; return v }
        fun num(): Number {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            val t = s.substring(st, i)
            return t.toLongOrNull() ?: t.toDouble()
        }
        fun string(): String {
            i++
            val b = StringBuilder()
            while (true) {
                if (i >= s.length) error("unterminated")
                when (val c = s[i++]) {
                    '"' -> return b.toString()
                    '\\' -> {
                        when (val e = s[i++]) {
                            'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r')
                            'b' -> b.append('\b'); 'f' -> b.append('\u000c')
                            'u' -> { b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> b.append(e)
                        }
                    }
                    else -> b.append(c)
                }
            }
        }
        fun arr(): List<Any?> {
            i++
            val out = ArrayList<Any?>()
            ws()
            if (s[i] == ']') { i++; return out }
            while (true) {
                out += value(); ws()
                when (s[i++]) { ',' -> continue; ']' -> return out; else -> error("bad array") }
            }
        }
        fun obj(): Map<String, Any?> {
            i++
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (s[i] == '}') { i++; return out }
            while (true) {
                ws()
                val k = string()
                ws(); if (s[i++] != ':') error("colon")
                out[k] = value(); ws()
                when (s[i++]) { ',' -> continue; '}' -> return out; else -> error("bad object") }
            }
        }
    }
}
