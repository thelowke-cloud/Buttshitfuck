package com.bandprobe.health

import com.bandprobe.health.StreamLinkProtocol.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamLinkTest {
    @Test fun onlyPrivateAddresses() {
        listOf("10.0.0.5", "172.16.0.1", "172.31.255.255", "192.168.1.20", "fd00::5", "fe80::1").forEach { assertTrue(it, StreamLinkProtocol.isPrivate(it)) }
        listOf("8.8.8.8", "172.32.0.1", "192.169.0.1", "11.0.0.1", "localhost", "example.com", "10.0.0", "10.0.0.256", "010.0.0.5", "2001:db8::1", "")
            .forEach { assertFalse(it, StreamLinkProtocol.isPrivate(it)) }
    }

    @Test fun targetNeedsPrivateIpAndPort() {
        assertEquals("http://10.0.0.5:7777", StreamLinkProtocol.parseTarget("10.0.0.5:7777")!!.base)
        assertEquals("http://10.0.0.5:7777", StreamLinkProtocol.parseTarget(" http://10.0.0.5:7777/ ")!!.base)
        assertEquals("http://[fd00::5]:7777", StreamLinkProtocol.parseTarget("[fd00::5]:7777")!!.base)
        assertNull(StreamLinkProtocol.parseTarget("10.0.0.5"))
        assertNull(StreamLinkProtocol.parseTarget("10.0.0.5:99999"))
        assertNull(StreamLinkProtocol.parseTarget("my-pc:7777"))
        assertNull(StreamLinkProtocol.parseTarget("93.184.216.34:80"))
        assertNull(StreamLinkProtocol.parseTarget("10.0.0.5:7777@evil.com"))
    }

    @Test fun parsesEvents() {
        val ev = StreamLinkProtocol.parseEvents(
            """{"events":[{"id":7,"type":"buzz","count":5,"long":true,"reason":"Match found"},
                {"id":8,"type":"match","state":"start","map":"Haven"},{"id":9,"type":"match","state":"end"},
                {"id":10,"type":"confetti"},{"type":"buzz"},{"id":11,"type":"stream","state":"start"}],"next":11}""",
        )
        assertEquals(5, ev.size)
        assertTrue((ev[4] as Event.Stream).started)
        val b = ev[0] as Event.Buzz
        assertEquals(7L, b.id); assertEquals(3, b.count); assertTrue(b.long); assertEquals("Match found", b.reason)
        val m = ev[1] as Event.Match
        assertTrue(m.started); assertEquals("Haven", m.map)
        assertFalse((ev[2] as Event.Match).started)
        assertEquals("confetti", (ev[3] as Event.Unknown).type)
    }

    @Test fun parsesMockWidgetReply() {
        // Exactly what tools/mock_widget.py (Python json.dumps) answers.
        val body = "{\"events\": [{\"type\": \"buzz\", \"count\": 2, \"long\": true, \"reason\": \"test\", \"id\": 1}], \"next\": 1}"
        val b = StreamLinkProtocol.parseEvents(body).single() as Event.Buzz
        assertEquals(2, b.count); assertTrue(b.long)
        assertEquals(1L, StreamLinkProtocol.parseNext(body))
        assertEquals(0L, StreamLinkProtocol.parseNext("{\"events\": [], \"next\": 0}"))
    }

    @Test fun badRepliesGiveNothing() {
        assertEquals(0, StreamLinkProtocol.parseEvents("").size)
        assertEquals(0, StreamLinkProtocol.parseEvents("<html>").size)
        assertEquals(0, StreamLinkProtocol.parseEvents("""{"events":5}""").size)
        assertEquals(0, StreamLinkProtocol.parseEvents("""{"events":[1,"x"]}""").size)
    }

    @Test fun miniJson() {
        val v = MiniJson.parse("""{"a":[1,-2.5,"x\"yA",true,null],"b":{}}""") as Map<*, *>
        assertEquals(listOf(1L, -2.5, "x\"yA", true, null), v["a"])
        assertEquals(emptyMap<String, Any?>(), v["b"])
        assertNull(MiniJson.parse("{\"a\":1} x"))
        assertNull(MiniJson.parse("{\"a\":"))
    }

    @Test fun bodies() {
        assertEquals("""{"samples":[{"t":1,"bpm":120}],"battery":80,"worn":true}""", StreamLinkProtocol.hrBody(listOf(1L to 120), 80, true))
        assertEquals("\"a\\\"b\\n\"", StreamLinkProtocol.str("a\"b\n"))
    }
}
