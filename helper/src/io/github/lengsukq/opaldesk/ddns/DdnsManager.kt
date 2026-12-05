package io.github.lengsukq.opaldesk.ddns

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import io.github.lengsukq.opaldesk.BridgeClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

internal enum class DdnsPhase { DISABLED, PAUSED, WAITING, UPDATING, SUCCESS, ERROR }
internal data class DdnsStatus(
    val phase: DdnsPhase = DdnsPhase.DISABLED,
    val publishedAddress: String = "",
    val updatedAt: Long = 0L,
    val error: DdnsError? = null,
)

/**
 * Lives in the existing BridgeService, never starts a foreground service or daemon by itself.
 * Network callbacks are registered only while both DDNS and the public IPv6 share are enabled.
 * A single cancellable worker serializes updates, coalesces network changes, and backs off on errors.
 */
internal object DdnsManager {
    private val config = MutableStateFlow<DdnsConfig?>(null)
    private val _settings = MutableStateFlow(DdnsSettings())
    val settings = _settings.asStateFlow()
    private val _status = MutableStateFlow(DdnsStatus())
    val status = _status.asStateFlow()
    private val storeLock = Mutex()
    private var initialized = false
    private var worker: Job? = null
    @Volatile private var attached = false
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val force = AtomicBoolean(false)

    suspend fun initialize(context: Context) = withContext(Dispatchers.IO) {
        storeLock.withLock {
            if (initialized) return@withLock
            try {
                val stored = DdnsStore(context).read()
                config.value = stored
                _settings.value = stored?.publicSettings() ?: DdnsSettings()
                _status.value = DdnsStatus(if (stored?.enabled == true) DdnsPhase.PAUSED else DdnsPhase.DISABLED)
            } catch (_: Exception) {
                _status.value = DdnsStatus(DdnsPhase.ERROR, error = DdnsError.STORAGE)
            }
            initialized = true
        }
    }

    fun start(context: Context, scope: CoroutineScope) {
        if (worker?.isActive == true) return
        val app = context.applicationContext
        attached = true
        worker = scope.launch {
            initialize(app)
            combine(config, BridgeClient.remoteStatusFlow.map { it.isPublicIpv6Enabled }.distinctUntilChanged(),
                BridgeClient.statusFlow.map { it.connected }.distinctUntilChanged()) { c, ipv6, daemon ->
                Triple(c, ipv6, daemon)
            }.collectLatest { (c, ipv6, daemon) ->
                if (c == null || !c.enabled || !ipv6 || !daemon) {
                    if (c != null || _status.value.error != DdnsError.STORAGE) {
                        _status.value = DdnsStatus(if (c?.enabled == true) DdnsPhase.PAUSED else DdnsPhase.DISABLED)
                    }
                    return@collectLatest
                }
                runLoop(app, c)
            }
        }
    }

    fun stop() {
        attached = false
        worker?.cancel()
        worker = null
        force.set(false)
        if (config.value?.enabled == true) _status.value = DdnsStatus(DdnsPhase.PAUSED)
    }

    private fun eligible(c: DdnsConfig) = config.value == c && DdnsUpdatePolicy.active(
        c.enabled, BridgeClient.remoteStatusFlow.value.isPublicIpv6Enabled,
        BridgeClient.statusFlow.value.connected, attached,
    )

    suspend fun save(context: Context, provider: DdnsProvider, hostname: String, zone: String, recordId: String,
                     accessId: String, secret: String, enabled: Boolean): DdnsError? {
        initialize(context)
        return withContext(Dispatchers.IO) {
            storeLock.withLock {
                if (!BridgeClient.remoteStatusFlow.value.isPublicIpv6Enabled || !BridgeClient.statusFlow.value.connected) return@withLock DdnsError.INACTIVE
                try {
                    val old = config.value?.takeIf { it.provider == provider }
                    val normalized = DdnsValidation.validate(DdnsConfig(provider, hostname, zone, recordId,
                        accessId.ifBlank { old?.accessId.orEmpty() }, secret.ifBlank { old?.secret.orEmpty() }, enabled))
                    DdnsStore(context).write(normalized)
                    if (config.value != normalized) {
                        _status.value = DdnsStatus(if (enabled) DdnsPhase.WAITING else DdnsPhase.DISABLED)
                    }
                    config.value = normalized
                    _settings.value = normalized.publicSettings()
                    if (enabled) requestUpdate()
                    null
                } catch (e: DdnsFailure) { e.kind }
                catch (_: Exception) { DdnsError.STORAGE }
            }
        }
    }

    suspend fun setEnabled(context: Context, enabled: Boolean): DdnsError? = withContext(Dispatchers.IO) {
        storeLock.withLock {
            val old = config.value ?: return@withLock DdnsError.INVALID_CONFIG
            if (enabled && (!BridgeClient.remoteStatusFlow.value.isPublicIpv6Enabled || !BridgeClient.statusFlow.value.connected)) return@withLock DdnsError.INACTIVE
            try {
                val new = old.copy(enabled = enabled)
                // Suspend outgoing requests immediately when turning off, even if disk persistence fails.
                if (!enabled) {
                    config.value = new
                    _settings.value = new.publicSettings()
                }
                DdnsStore(context).write(new)
                config.value = new
                _settings.value = new.publicSettings()
                if (enabled) requestUpdate() else force.set(false)
                null
            } catch (_: Exception) { DdnsError.STORAGE }
        }
    }

    fun requestUpdate() {
        val c = config.value ?: return
        if (!eligible(c)) return
        force.set(true)
        wake.trySend(Unit)
    }

    private suspend fun runLoop(context: Context, c: DdnsConfig) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { wake.trySend(Unit) }
            override fun onLost(network: Network) { wake.trySend(Unit) }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) { wake.trySend(Unit) }
        }
        val registered = runCatching {
            val request = android.net.NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
            cm?.registerNetworkCallback(request, callback)
            cm != null
        }.getOrDefault(false)
        var lastSuccessful: String? = null
        var lastAttempt: String? = null
        var failures = 0
        var retryAt = 0L
        val loopJob = currentCoroutineContext()[Job]
        val api = DdnsApi(HttpsDdnsTransport { loopJob?.isActive == true && eligible(c) })
        _status.value = DdnsStatus(DdnsPhase.WAITING)
        try {
            while (currentCoroutineContext().isActive && eligible(c)) {
                val manual = force.getAndSet(false)
                val address = withContext(Dispatchers.IO) { runCatching { currentAddress(cm) }.getOrNull() }
                currentCoroutineContext().ensureActive()
                if (!eligible(c)) break
                val now = SystemClock.elapsedRealtime()
                if (address == null) {
                    _status.value = _status.value.copy(phase = DdnsPhase.WAITING, error = DdnsError.NO_ADDRESS)
                } else {
                    if (address != lastAttempt) { failures = 0; retryAt = 0L }
                    if ((DdnsUpdatePolicy.needsUpdate(address, lastSuccessful, manual) || failures > 0) &&
                        (manual || now >= retryAt)) {
                        lastAttempt = address
                        _status.value = _status.value.copy(phase = DdnsPhase.UPDATING, error = null)
                        try {
                            api.update(c, address)
                            currentCoroutineContext().ensureActive()
                            if (!eligible(c)) break
                            lastSuccessful = address
                            failures = 0
                            retryAt = 0L
                            _status.value = DdnsStatus(DdnsPhase.SUCCESS, address, System.currentTimeMillis())
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            if (!eligible(c)) break
                            failures++
                            retryAt = SystemClock.elapsedRealtime() + DdnsUpdatePolicy.retryMs(failures)
                            _status.value = _status.value.copy(phase = DdnsPhase.ERROR, error = (e as? DdnsFailure)?.kind ?: DdnsError.NETWORK)
                        }
                    } else if (address == lastSuccessful && failures == 0 && _status.value.phase == DdnsPhase.WAITING) {
                        _status.value = _status.value.copy(phase = DdnsPhase.SUCCESS, error = null)
                    }
                }
                val wait = if (retryAt > SystemClock.elapsedRealtime()) {
                    minOf(DdnsUpdatePolicy.CHECK_INTERVAL_MS, retryAt - SystemClock.elapsedRealtime())
                } else DdnsUpdatePolicy.CHECK_INTERVAL_MS
                val signalled = withTimeoutOrNull(wait.coerceAtLeast(1L)) { wake.receive(); true } == true
                if (signalled && !force.get()) delay(2_000L)
            }
        } finally {
            if (registered) runCatching { cm?.unregisterNetworkCallback(callback) }
        }
    }

    /** Use the daemon's advertised address only if it is still assigned to a physical network. */
    private fun currentAddress(cm: ConnectivityManager?): String? {
        val remote = BridgeClient.freshRemoteStatusForDdns()
        if (!remote.isPublicIpv6Enabled) return null
        val literal = DdnsValidation.normalizeIpv6(remote.publicIpv6Address) ?: return null
        val ip = InetAddress.getByName(literal)
        val nic = NetworkInterface.getByInetAddress(ip) ?: return null
        if (!nic.isUp || nic.isLoopback) return null
        val networks = cm?.allNetworks ?: return null
        val valid = networks.any { n ->
            val cap = cm.getNetworkCapabilities(n) ?: return@any false
            !cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                cm.getLinkProperties(n)?.linkAddresses?.any { it.address == ip } == true
        }
        return literal.takeIf { valid }
    }
}
