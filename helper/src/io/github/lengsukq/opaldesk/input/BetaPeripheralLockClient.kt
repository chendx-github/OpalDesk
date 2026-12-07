package io.github.lengsukq.opaldesk.input

import android.os.IBinder
import android.os.SystemClock
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/** Session-only experiment, independent of the legacy IME IPC ordering. */
internal object BetaPeripheralLockClient {
    data class State(
        val enabled: Boolean = false,
        val pending: Boolean = false,
        val failed: Boolean = false,
        val bound: Int = 0,
        val transitioning: Int = 0,
        val unsupported: Int = 0,
        val recovery: Int = 0,
    )

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private val executor by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "OpalBetaLock").apply { isDaemon = true } } }
    private var epoch = 0L
    private var generation = 0L
    private var desired = false
    private var lastActive = false
    private var polling = false

    @Synchronized
    fun reset() {
        epoch++
        desired = false
        lastActive = false
        polling = false
        mutableState.value = State()
    }

    @Synchronized
    fun setEnabled(enabled: Boolean) {
        if (mutableState.value.pending || (desired == enabled && !mutableState.value.failed)) return
        val service = BridgeClient.getService() ?: return
        desired = enabled
        lastActive = BridgeClient.activeDexSessionTags.isNotEmpty()
        send(service, enabled, lastActive)
    }

    @Synchronized
    fun onSessionChanged() {
        if (!desired) return
        val active = BridgeClient.activeDexSessionTags.isNotEmpty()
        if (active == lastActive) return
        val service = BridgeClient.getService() ?: return
        lastActive = active
        send(service, desired, active)
    }

    private fun send(service: IBinder, enabled: Boolean, active: Boolean) {
        val connection = epoch
        generation = maxOf(generation + 1L, SystemClock.elapsedRealtimeNanos())
        val sequence = generation
        mutableState.value = mutableState.value.copy(pending = true, failed = false)
        executor.execute {
            synchronized(this) {
                if (connection != epoch || BridgeClient.getService() !== service) return@execute
            }
            val result = BridgeClient.transact(
                service, BridgeProtocol.Tx.SET_BETA_PERIPHERAL_LOCK, oneway = false,
                writeArgs = {
                    it.writeInt(if (enabled) 1 else 0)
                    it.writeInt(if (active) 1 else 0)
                    it.writeLong(sequence)
                },
            ) { (it.readInt() != 0) to parse(it.readString()) }
            synchronized(this) {
                if (connection == epoch && sequence == generation && BridgeClient.getService() === service) {
                    val actual = result?.second
                    mutableState.value = (actual ?: mutableState.value).copy(pending = false, failed = result?.first != true || actual == null)
                    desired = actual?.enabled ?: enabled
                }
            }
        }
    }

    @Synchronized
    fun refreshStatus() {
        if (polling || mutableState.value.pending) return
        val service = BridgeClient.getService() ?: return
        val connection = epoch
        val sequence = generation
        polling = true
        executor.execute {
            val actual = BridgeClient.transact(service, BridgeProtocol.Tx.GET_BETA_PERIPHERAL_STATE,
                oneway = false, writeArgs = {}) { parse(it.readString()) }
            synchronized(this) {
                if (connection == epoch) {
                    polling = false
                    if (sequence == generation && BridgeClient.getService() === service && actual != null) {
                        mutableState.value = actual.copy(failed = mutableState.value.failed)
                        desired = actual.enabled
                    }
                }
            }
        }
    }

    private fun parse(value: String?): State? {
        val parts = value?.split(",") ?: return null
        if (parts.size != 5) return null
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        return State(enabled = numbers[0] == 1, bound = numbers[1],
            transitioning = numbers[2], unsupported = numbers[3], recovery = numbers[4])
    }
}
