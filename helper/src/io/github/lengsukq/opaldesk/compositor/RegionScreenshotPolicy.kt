package io.github.lengsukq.opaldesk.compositor

/**
 * Pure decision tables behind the Ctrl+Alt+Q region screenshot marquee (issue #14): keyboard
 * ownership while a selection is live, and which mounted workspace host owns the capture.
 */

/** What the host key dispatcher must do with a key event while the marquee may be visible. */
internal enum class RegionKeyDecision {
    /** No marquee is live; the key follows the normal workstation shortcut / guest forwarding path. */
    NOT_SELECTING,

    /** Marquee is live: swallow the key, nothing may reach the guest display or a workspace modal. */
    CONSUME,

    /** Marquee is live and this key cancels the selection (Esc / Back down-edge only). */
    CANCEL,
}

internal object RegionScreenshotKeyPolicy {

    /**
     * While a marquee is up, the workspace owns every key: the selection state is half-finished, so
     * forwarding Ctrl/Alt/Q/arrows into the guest would already have typed into the app underneath.
     * Esc and Back cancel, but only on the fresh down edge (Android also delivers auto-repeat downs
     * and the matching up edge, which must not cancel twice).
     *
     * One exception lives one level up, in `HostKeyRoutingPolicy`: the release / auto-repeat of a key
     * whose press was already injected into a window is delivered to that owner before this table may
     * swallow it. Dropping that tail left the guest with a stuck Ctrl/Alt after `Ctrl+Alt+Q`, because
     * the modifiers go down before the marquee exists (`REVIEW-KEYPIPELINE.md` Should-fix 3).
     *
     * The key combination itself is resolved by [io.github.lengsukq.opaldesk.ui.WorkstationShortcutCatalog],
     * the single source of truth for workstation shortcuts, so no chord test lives here.
     */
    fun resolveSelectionKey(
        selecting: Boolean,
        isEscapeLike: Boolean,
        isActionDown: Boolean,
        isAutoRepeat: Boolean,
    ): RegionKeyDecision {
        if (!selecting) return RegionKeyDecision.NOT_SELECTING
        if (isEscapeLike && isActionDown && !isAutoRepeat) return RegionKeyDecision.CANCEL
        return RegionKeyDecision.CONSUME
    }
}

/**
 * LIFO owner stack of mounted workspace surfaces. OpalDesk can compose the same workspace on
 * Display 0, on an HDMI/USB-C `Presentation` and inside a cast session at the same time; the
 * marquee must be drawn once, over the picture that was frozen, so only the most recently attached
 * host may capture, render the selection layer, or answer the adb entry point.
 */
internal class RegionHostOwnership<T : Any> {
    private val hosts = ArrayList<T>()

    val size: Int get() = hosts.size

    fun attach(host: T) {
        hosts.remove(host)
        hosts.add(host)
    }

    /** Removes [host] and returns whether it was the current owner (callers may need to clean up). */
    fun detach(host: T): Boolean {
        val owner = owner()
        val removed = hosts.remove(host)
        return removed && owner === host
    }

    fun owner(): T? = hosts.lastOrNull()

    fun isOwner(host: T): Boolean = hosts.lastOrNull() === host
}
