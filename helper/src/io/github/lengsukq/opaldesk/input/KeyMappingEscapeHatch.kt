package io.github.lengsukq.opaldesk.input

/**
 * Escape hatch for [KeyMappingMode.APP], shaped after macdesk's `guestKeyGrab` (`DesktopView.java:624`):
 * a double `Esc` inside [DEFAULT_DOUBLE_TAP_MS] hands the keyboard back to the desktop for
 * [DEFAULT_DESKTOP_OVERRIDE_MS], so a keyboard-only user can never be locked out of the desktop.
 *
 * The state is deliberately in-memory only: the persisted switch does not change, a later `Esc×2`
 * or any explicit `adb` broadcast decides again. The override expiring is enough to re-arm `APP`
 * mode, which is why no "click to re-arm" hook into the window layer is needed.
 *
 * The first `Esc` is forwarded to the app unchanged (apps use `Esc` constantly); only the second
 * press is consumed as the hatch. Its `ACTION_UP` is consumed too so the app never sees a lone
 * release without a press.
 */
object KeyMappingEscapeHatch {
    /** Two presses further apart than this are two unrelated `Esc` presses. */
    const val DEFAULT_DOUBLE_TAP_MS = 500L

    /** How long the keyboard stays with the desktop after the hatch fires. */
    const val DEFAULT_DESKTOP_OVERRIDE_MS = 30_000L

    /** A pressed-and-lost `Esc` release must not swallow a later one forever. */
    private const val SWALLOW_UP_WINDOW_MS = 2_000L

    private var lastEscapeDownMs = 0L
    private var desktopUntilMs = 0L
    private var swallowEscapeUpUntilMs = 0L

    /** Result of feeding one `Esc ACTION_DOWN`. */
    enum class EscapeOutcome(val wire: String) {
        /** No second press inside the window yet: the event still belongs to the app. */
        FIRST_PRESS("first-press"),

        /** The hatch fired; the desktop owns the keyboard until the override expires. */
        SWAPPED_TO_DESKTOP("swapped-to-desktop"),
    }

    data class Snapshot(
        val doubleTapMs: Long,
        val overrideDurationMs: Long,
        val desktopOverrideActive: Boolean,
        val desktopOverrideRemainingMs: Long,
        val lastEscapeDownAgeMs: Long,
    )

    @Synchronized
    fun onEscapeDown(
        nowMs: Long,
        doubleTapMs: Long = DEFAULT_DOUBLE_TAP_MS,
        overrideMs: Long = DEFAULT_DESKTOP_OVERRIDE_MS,
    ): EscapeOutcome {
        val safeDoubleTap = doubleTapMs.coerceAtLeast(1L)
        val safeOverride = overrideMs.coerceAtLeast(1L)
        val previous = lastEscapeDownMs
        if (previous > 0L && nowMs >= previous && nowMs - previous <= safeDoubleTap) {
            desktopUntilMs = nowMs + safeOverride
            lastEscapeDownMs = 0L
            swallowEscapeUpUntilMs = nowMs + SWALLOW_UP_WINDOW_MS
            return EscapeOutcome.SWAPPED_TO_DESKTOP
        }
        lastEscapeDownMs = nowMs
        return EscapeOutcome.FIRST_PRESS
    }

    @Synchronized
    fun isDesktopOverrideActive(nowMs: Long): Boolean = nowMs < desktopUntilMs

    /** Milliseconds left on the override; 0 when inactive. */
    @Synchronized
    fun desktopOverrideRemainingMs(nowMs: Long): Long =
        (desktopUntilMs - nowMs).coerceAtLeast(0L)

    /**
     * True exactly once when an armed override has just run out, so the caller can log the automatic
     * return to `APP` mode (`OPALDESK_KEYMAP mode=app source=escape-expired`).
     */
    @Synchronized
    fun consumeExpired(nowMs: Long): Boolean {
        if (desktopUntilMs == 0L || nowMs < desktopUntilMs) return false
        desktopUntilMs = 0L
        lastEscapeDownMs = 0L
        return true
    }

    /** Consumes the `ACTION_UP` that belongs to the consumed swap `Esc`; true once. */
    @Synchronized
    fun swallowEscapeUp(nowMs: Long): Boolean {
        if (swallowEscapeUpUntilMs == 0L || nowMs > swallowEscapeUpUntilMs) {
            swallowEscapeUpUntilMs = 0L
            return false
        }
        swallowEscapeUpUntilMs = 0L
        return true
    }

    @Synchronized
    fun reset() {
        lastEscapeDownMs = 0L
        desktopUntilMs = 0L
        swallowEscapeUpUntilMs = 0L
    }

    @Synchronized
    fun snapshot(nowMs: Long): Snapshot {
        val lastAge = if (lastEscapeDownMs > 0L && nowMs >= lastEscapeDownMs) {
            nowMs - lastEscapeDownMs
        } else {
            -1L
        }
        return Snapshot(
            doubleTapMs = DEFAULT_DOUBLE_TAP_MS,
            overrideDurationMs = DEFAULT_DESKTOP_OVERRIDE_MS,
            desktopOverrideActive = isDesktopOverrideActive(nowMs),
            desktopOverrideRemainingMs = desktopOverrideRemainingMs(nowMs),
            lastEscapeDownAgeMs = lastAge,
        )
    }
}
