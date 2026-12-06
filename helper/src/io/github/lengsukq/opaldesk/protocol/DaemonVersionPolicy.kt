package io.github.lengsukq.opaldesk.protocol

enum class DaemonVersionState { UNKNOWN, MATCH, RESTART_REQUIRED }

/** Protocol version alone cannot identify changes to a compatible IPC protocol. */
object DaemonVersionPolicy {
    private val shaPattern = Regex("^[0-9a-f]{64}$")

    fun evaluate(connected: Boolean, protocol: Int, embedded: String, running: String?): DaemonVersionState {
        if (!connected) return DaemonVersionState.UNKNOWN
        if (protocol > 0 && protocol != BridgeProtocol.PROTOCOL_VERSION) return DaemonVersionState.RESTART_REQUIRED
        if (!shaPattern.matches(embedded)) return DaemonVersionState.UNKNOWN
        // Missing field means a pre-fingerprint daemon, not merely a failed hash.
        if (running == null) return DaemonVersionState.RESTART_REQUIRED
        if (!shaPattern.matches(running)) return DaemonVersionState.UNKNOWN
        return if (embedded == running) DaemonVersionState.MATCH else DaemonVersionState.RESTART_REQUIRED
    }
}
