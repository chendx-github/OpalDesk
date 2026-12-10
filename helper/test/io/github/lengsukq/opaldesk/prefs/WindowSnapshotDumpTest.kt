package io.github.lengsukq.opaldesk.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reading the daemon's unified window-snapshot dump on the client: the helper only needs "which Apps have
 * a record and when was it written" to show that window parameters are saved continuously, and an older
 * daemon that sends no such key must decode to an empty map instead of failing the bounds pull.
 */
class WindowSnapshotDumpTest {

    @Test
    fun `the snapshot dump lists every app with its last write time`() {
        val json = """{"globalCustomDpi":240,
            "appWindowBounds":{"com.example.notes":{"l":1000,"t":1000,"r":5000,"b":7000,"p":"FLOATING"}},
            "windowSnapshots":[
              {"key":"com.example.notes","pkg":"com.example.notes","userId":0,
               "presentation":"MAXIMIZED","updatedAtMs":1700000000123},
              {"key":"com.example.notes@10","pkg":"com.example.notes","userId":10,
               "presentation":"FLOATING","updatedAtMs":1700000000456},
              {"key":"","updatedAtMs":1}
            ]}"""
        val parsed = ProfileConfigCodec.parseDaemonWindowSnapshots(json)
        assertEquals(2, parsed.size)
        assertEquals(1_700_000_000_123L, parsed["com.example.notes"])
        assertEquals("an app clone is its own record", 1_700_000_000_456L, parsed["com.example.notes@10"])
    }

    @Test
    fun `a daemon without the snapshot key decodes to an empty map`() {
        assertTrue(ProfileConfigCodec.parseDaemonWindowSnapshots("""{"globalCustomDpi":240}""").isEmpty())
        assertTrue(ProfileConfigCodec.parseDaemonWindowSnapshots(null).isEmpty())
        assertTrue(ProfileConfigCodec.parseDaemonWindowSnapshots("not json at all").isEmpty())
    }
}
