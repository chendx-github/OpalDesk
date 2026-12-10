package io.github.lengsukq.opaldesk.input

import android.content.Context
import android.view.KeyEvent
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.evdevHotkeyWatchingFlow
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.ui.WorkstationKeyDispatcher

/**
 * Self-test for the "fully map the keyboard to the app" switch, modelled on lane N's
 * `RegionScreenshotSelfTest`: each link of the switch is reported as one greppable line so a
 * device without a debugger can answer "why did `Alt+Tab` still open the desktop switcher?" with a
 * single `am broadcast`.
 *
 * Wire shape is one line per ring:
 * `keymap selftest <ring>=ok|fail reason=<token[,token]>`.
 *
 * Trigger (`0` = desktop, `1` = app):
 * `adb shell am broadcast -a io.github.lengsukq.opaldesk.KEYMAP_SELFTEST -p io.github.lengsukq.opaldesk`
 */
internal enum class KeyMappingSelfTestRing(val wire: String) {
    PREF("pref"),
    MODE("mode"),
    POLICY("policy"),
    ESCAPE("escape"),
    DISPATCH("dispatch"),
    MOUSE("mouse"),
    EVDEV("evdev"),
}

internal data class KeyMappingSelfTestRingResult(
    val ring: KeyMappingSelfTestRing,
    val ok: Boolean,
    val reason: String,
) {
    fun format(): String = "keymap selftest ${ring.wire}=${if (ok) "ok" else "fail"} reason=$reason"
}

/**
 * Last live decision, written by `WorkstationKeyDispatcher`'s gate. Volatile-ish probe state only,
 * never used for behaviour: a stale value must only affect the self-test's wording.
 */
internal data class KeyMappingProbeSnapshot(
    val lastKeyCode: Int = 0,
    val lastKeyAgeMs: Long = -1L,
    val lastDecision: KeyMappingDecision? = null,
    val lastForwardOk: Boolean? = null,
    val forwardedKeysSinceModeChange: Int = 0,
    val firstSupportedKeyForwarded: Boolean = false,
)

internal object KeyMappingProbe {
    private var lastKeyCode = 0
    private var lastKeyAtMs = 0L
    private var lastDecision: KeyMappingDecision? = null
    private var lastForwardOk: Boolean? = null
    private var forwardedKeysSinceModeChange = 0
    private var firstSupportedKeyForwarded = false

    @Synchronized
    fun reset() {
        lastKeyCode = 0
        lastKeyAtMs = 0L
        lastDecision = null
        lastForwardOk = null
        forwardedKeysSinceModeChange = 0
        firstSupportedKeyForwarded = false
    }

    /**
     * Records one `ACTION_DOWN`. Returns true when this was the first successful app-mode forward
     * since the switch was turned on, which is the only per-key line worth writing to the ring log
     * (typing every character into a 600-entry store would bury every other anchor).
     */
    @Synchronized
    fun record(
        keyCode: Int,
        decision: KeyMappingDecision,
        forwardOk: Boolean?,
        nowMs: Long,
    ): Boolean {
        lastKeyCode = keyCode
        lastKeyAtMs = nowMs
        lastDecision = decision
        lastForwardOk = forwardOk
        if (decision == KeyMappingDecision.FORWARD_TO_APP && forwardOk == true) {
            forwardedKeysSinceModeChange++
            if (!firstSupportedKeyForwarded) {
                firstSupportedKeyForwarded = true
                return true
            }
        }
        return false
    }

    @Synchronized
    fun snapshot(nowMs: Long): KeyMappingProbeSnapshot = KeyMappingProbeSnapshot(
        lastKeyCode = lastKeyCode,
        lastKeyAgeMs = if (lastKeyAtMs > 0L && nowMs >= lastKeyAtMs) nowMs - lastKeyAtMs else -1L,
        lastDecision = lastDecision,
        lastForwardOk = lastForwardOk,
        forwardedKeysSinceModeChange = forwardedKeysSinceModeChange,
        firstSupportedKeyForwarded = firstSupportedKeyForwarded,
    )
}

/** Everything the verdicts need, as plain data; filled by `runKeyMappingSelfTest`. */
internal data class KeyMappingSelfTestSnapshot(
    val persistedAppMode: Boolean = false,
    val processAppMode: Boolean = false,
    val effectiveMode: KeyMappingMode = KeyMappingMode.DESKTOP,
    val desktopOverrideActive: Boolean = false,
    val desktopOverrideRemainingMs: Long = 0L,
    val escapeDoubleTapMs: Long = KeyMappingEscapeHatch.DEFAULT_DOUBLE_TAP_MS,
    val escapeOverrideMs: Long = KeyMappingEscapeHatch.DEFAULT_DESKTOP_OVERRIDE_MS,
    val altTabDecision: KeyMappingDecision = KeyMappingDecision.DESKTOP_PIPELINE,
    val winTapDecision: KeyMappingDecision = KeyMappingDecision.DESKTOP_PIPELINE,
    val regionShotDecision: KeyMappingDecision = KeyMappingDecision.DESKTOP_PIPELINE,
    val lastKeyCode: Int = 0,
    val lastKeyAgeMs: Long = -1L,
    val lastDecision: KeyMappingDecision? = null,
    val lastForwardOk: Boolean? = null,
    val forwardedKeysSinceModeChange: Int = 0,
    val daemonConnected: Boolean = false,
    val evdevWatching: Boolean? = null,
)

internal object KeyMappingSelfTest {

    /**
     * The desktop entries that must keep working while the keyboard is mapped into an app. They are
     * `MotionEvent` paths — Dock clicks, Control Center, window title bars, the region marquee — and
     * the switch only ever looks at key events, so none of them can be swallowed by it.
     */
    const val MOUSE_ENTRIES = "dock,control-center,titlebar,marquee"

    fun evaluate(snapshot: KeyMappingSelfTestSnapshot): List<KeyMappingSelfTestRingResult> = listOf(
        prefRing(snapshot),
        modeRing(snapshot),
        policyRing(snapshot),
        escapeRing(snapshot),
        dispatchRing(snapshot),
        mouseRing(),
        evdevRing(snapshot),
    )

    fun summaryLine(results: List<KeyMappingSelfTestRingResult>): String {
        val failed = results.filterNot { it.ok }
        return if (failed.isEmpty()) {
            "keymap selftest result=ok rings=${results.size}"
        } else {
            "keymap selftest result=fail failed=${failed.size}/${results.size} rings=" +
                failed.joinToString(",") { it.ring.wire }
        }
    }

    /** Ring 1: the persisted switch and the process flow must not disagree. */
    private fun prefRing(snapshot: KeyMappingSelfTestSnapshot): KeyMappingSelfTestRingResult {
        val persisted = if (snapshot.persistedAppMode) "app" else "desktop"
        val process = if (snapshot.processAppMode) "app" else "desktop"
        val ok = snapshot.persistedAppMode == snapshot.processAppMode
        val reason = if (ok) "ok,persisted=$persisted,process=$process" else "persisted=$persisted,process=$process"
        return KeyMappingSelfTestRingResult(KeyMappingSelfTestRing.PREF, ok, reason)
    }

    /** Ring 2: the effective mode, including the temporary `Esc×2` desktop override. */
    private fun modeRing(snapshot: KeyMappingSelfTestSnapshot): KeyMappingSelfTestRingResult {
        val override = if (snapshot.desktopOverrideActive) {
            "active,remaining=${snapshot.desktopOverrideRemainingMs}ms"
        } else {
            "off"
        }
        // A negative remaining value cannot be produced by the hatch; treat it as a broken state.
        val ok = snapshot.desktopOverrideRemainingMs >= 0L
        return KeyMappingSelfTestRingResult(
            KeyMappingSelfTestRing.MODE,
            ok,
            "mode=${snapshot.effectiveMode.wire},override=$override",
        )
    }

    /**
     * Ring 3: with an app target present, the representative chords of this lane must all be owned
     * by the app while the switch is on, and all stay desktop-owned while it is off. This is a pure
     * classification check; the live context is reflected in ring 5.
     */
    private fun policyRing(snapshot: KeyMappingSelfTestSnapshot): KeyMappingSelfTestRingResult {
        val expected = if (snapshot.effectiveMode.mapsToApp) {
            KeyMappingDecision.FORWARD_TO_APP
        } else {
            KeyMappingDecision.DESKTOP_PIPELINE
        }
        val actual = listOf(
            "alt_tab" to snapshot.altTabDecision,
            "win" to snapshot.winTapDecision,
            "ctrl_alt_q" to snapshot.regionShotDecision,
        )
        val mismatched = actual.filter { it.second != expected }.map { "${it.first}=${it.second.wire}" }
        val ok = mismatched.isEmpty()
        val reason = if (ok) "ok,mode=${snapshot.effectiveMode.wire},expected=${expected.wire}" else mismatched.joinToString(",")
        return KeyMappingSelfTestRingResult(KeyMappingSelfTestRing.POLICY, ok, reason)
    }

    /** Ring 4: the escape hatch is armed with sane thresholds (`Esc`×2 → temporary desktop override). */
    private fun escapeRing(snapshot: KeyMappingSelfTestSnapshot): KeyMappingSelfTestRingResult {
        val ok = snapshot.escapeDoubleTapMs > 0L && snapshot.escapeOverrideMs > 0L
        val state = if (snapshot.desktopOverrideActive) "override-active" else "armed"
        val reason = if (ok) {
            "ok,double-tap=${snapshot.escapeDoubleTapMs}ms,override=${snapshot.escapeOverrideMs}ms,state=$state"
        } else {
            "invalid-thresholds,double-tap=${snapshot.escapeDoubleTapMs}ms,override=${snapshot.escapeOverrideMs}ms"
        }
        return KeyMappingSelfTestRingResult(KeyMappingSelfTestRing.ESCAPE, ok, reason)
    }

    /** Ring 5: did a key actually reach the gate, and was its forward accepted for the app? */
    private fun dispatchRing(snapshot: KeyMappingSelfTestSnapshot): KeyMappingSelfTestRingResult {
        if (snapshot.lastKeyAgeMs < 0L) {
            return KeyMappingSelfTestRingResult(KeyMappingSelfTestRing.DISPATCH, true, "no-key-seen")
        }
        val decision = snapshot.lastDecision?.wire ?: "none"
        val forwarded = snapshot.lastForwardOk
        val ok = !(forwarded == false && snapshot.effectiveMode.mapsToApp)
        val reason = when {
            !ok -> "forward-failed,key=${snapshot.lastKeyCode}"
            else -> "ok,key=${snapshot.lastKeyCode},age=${snapshot.lastKeyAgeMs}ms,decision=$decision," +
                "forwarded=${snapshot.forwardedKeysSinceModeChange}"
        }
        return KeyMappingSelfTestRingResult(KeyMappingSelfTestRing.DISPATCH, ok, reason)
    }

    /**
     * Ring 6: the mouse entries are keyboard-independent by construction, so the switch can never lock
     * a user out of the desktop's own buttons. Reported every run so the invariant is visible in the log.
     */
    private fun mouseRing(): KeyMappingSelfTestRingResult =
        KeyMappingSelfTestRingResult(KeyMappingSelfTestRing.MOUSE, true, "ok,entries=$MOUSE_ENTRIES")

    /**
     * Ring 7: the daemon evdev side-channel is the only desktop hotkey entry that survives a guest
     * owning the keyboard, so it must stay disarmed while the switch maps keys to the app. `null`
     * means the daemon was never asked (absent), which cannot fire a desktop chord either.
     */
    private fun evdevRing(snapshot: KeyMappingSelfTestSnapshot): KeyMappingSelfTestRingResult {
        if (!snapshot.effectiveMode.mapsToApp) {
            return KeyMappingSelfTestRingResult(
                KeyMappingSelfTestRing.EVDEV,
                true,
                "mode=desktop,watching=${snapshot.evdevWatching ?: "none"}",
            )
        }
        return when (snapshot.evdevWatching) {
            true -> KeyMappingSelfTestRingResult(KeyMappingSelfTestRing.EVDEV, false, "still-armed-while-mapping-to-app")
            false -> KeyMappingSelfTestRingResult(KeyMappingSelfTestRing.EVDEV, true, "ok,disarmed")
            null -> KeyMappingSelfTestRingResult(
                KeyMappingSelfTestRing.EVDEV,
                true,
                if (snapshot.daemonConnected) "ok,not-armed-yet" else "ok,daemon-not-connected",
            )
        }
    }
}

/**
 * Android glue: reads the live switches, the gate's last verdict and the daemon side-channel, runs
 * the pure table and prints one line per ring. Called from the `KEYMAP_SELFTEST` broadcast.
 */
internal fun runKeyMappingSelfTest(ctx: Context) {
    val appCtx = ctx.applicationContext
    val persisted = AppPrefs.isKeyMappingToAppEnabled(appCtx)
    val process = AppPrefs.keyMappingToAppEnabledFlow.value
    val now = android.os.SystemClock.uptimeMillis()
    val overrideActive = KeyMappingEscapeHatch.isDesktopOverrideActive(now)
    val effective = when {
        !persisted -> KeyMappingMode.DESKTOP
        overrideActive -> KeyMappingMode.DESKTOP
        else -> KeyMappingMode.APP
    }
    val cleanAppRequest = KeyMappingRequest(
        mode = KeyMappingMode.APP,
        action = KeyEvent.ACTION_DOWN,
        keyCode = 0,
        hasFocusedLiveWindow = true,
    )
    val cleanDesktopRequest = cleanAppRequest.copy(mode = KeyMappingMode.DESKTOP)
    val probe = KeyMappingProbe.snapshot(now)
    val hatch = KeyMappingEscapeHatch.snapshot(now)
    fun decide(keyCode: Int): KeyMappingDecision =
        (if (effective.mapsToApp) cleanAppRequest else cleanDesktopRequest).copy(keyCode = keyCode).let {
            KeyMappingPolicy.decide(it)
        }
    val snapshot = KeyMappingSelfTestSnapshot(
        persistedAppMode = persisted,
        processAppMode = process,
        effectiveMode = effective,
        desktopOverrideActive = overrideActive,
        desktopOverrideRemainingMs = hatch.desktopOverrideRemainingMs,
        escapeDoubleTapMs = AppPrefs.keyMappingDoubleTapMsFlow.value,
        escapeOverrideMs = hatch.overrideDurationMs,
        altTabDecision = decide(KeyEvent.KEYCODE_TAB),
        winTapDecision = decide(KeyEvent.KEYCODE_META_LEFT),
        regionShotDecision = decide(KeyEvent.KEYCODE_Q),
        lastKeyCode = probe.lastKeyCode,
        lastKeyAgeMs = probe.lastKeyAgeMs,
        lastDecision = probe.lastDecision,
        lastForwardOk = probe.lastForwardOk,
        forwardedKeysSinceModeChange = probe.forwardedKeysSinceModeChange,
        daemonConnected = BridgeClient.statusFlow.value.connected,
        evdevWatching = BridgeClient.evdevHotkeyWatchingFlow.value,
    )
    OpalLogStore.i(
        "KeyMap",
        "keymap selftest begin mode=${effective.wire} persisted=$persisted " +
            "last-host-key=${WorkstationKeyDispatcher.lastHostKeyCode} source=KEYMAP_SELFTEST",
    )
    val results = KeyMappingSelfTest.evaluate(snapshot)
    for (result in results) OpalLogStore.i("KeyMap", result.format())
    OpalLogStore.i("KeyMap", KeyMappingSelfTest.summaryLine(results))
}
