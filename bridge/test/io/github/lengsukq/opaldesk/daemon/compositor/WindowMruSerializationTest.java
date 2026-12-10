package io.github.lengsukq.opaldesk.daemon.compositor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import org.junit.Test;

/**
 * The Alt+Tab row needs a usage order, not a stacking order. The daemon already records
 * {@code lastActiveAtMs} on every focus change; this pins that it reaches the scene JSON as a
 * read-only {@code lastActiveAt} field so the helper never has to infer MRU from z-order.
 */
public class WindowMruSerializationTest {

    private static WindowSession session(int id, long nowMs) {
        return new WindowSession(
                id,
                "com.example.app" + id,
                "",
                "Window " + id,
                WindowProfile.DESKTOP,
                new IntRect(0, 0, 800, 600),
                800,
                600,
                240,
                nowMs);
    }

    @Test
    public void windowJsonCarriesTheReadOnlyMruStamp() {
        WindowSession ws = session(7, 10_000L);
        ws.lastActiveAtMs = 42_000L;
        String json = ws.toJson("", null);
        assertTrue("MRU must be serialized for the helper row", json.contains("\"lastActiveAt\":42000"));
        assertTrue("z-order remains a separate stacking value", json.contains("\"zOrder\":0"));
    }

    @Test
    public void aFreshWindowStartsAsTheMostRecentlyUsed() {
        WindowSession older = session(1, 10_000L);
        WindowSession newer = session(2, 20_000L);
        assertEquals(20_000L, newer.lastActiveAtMs);
        assertTrue(
                "a newly opened window carries a later usage stamp than the window it joins",
                newer.lastActiveAtMs > older.lastActiveAtMs);
    }
}
