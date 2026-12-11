package io.github.lengsukq.opaldesk

import android.content.Context
import android.os.IBinder
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.input.CapturedInputEvent
import io.github.lengsukq.opaldesk.input.InputBindingCodec
import io.github.lengsukq.opaldesk.input.InputBindingRule
import io.github.lengsukq.opaldesk.input.applyAppRightClickRule
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.DisplayAndInputPrefs
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol

internal fun BridgeClient.fetchInputBindingsSyncImpl(): List<InputBindingRule> {
    val svc = getService() ?: return _inputBindingsFlow.value
    // Same rule as the connect handshake: a durable local copy wins, otherwise the daemon's rules are
    // adopted. That keeps the panel, the daemon and the local file from ever disagreeing.
    syncInputBindingsOnConnectSync(svc, appContext)
    return _inputBindingsFlow.value
}

internal fun BridgeClient.fetchInputBindingsAsyncImpl(
    onDone: ((List<InputBindingRule>) -> Unit)? = null,
) {
    ioExec.execute {
        val rules = fetchInputBindingsSyncImpl()
        if (onDone != null) {
            mainHandler.post { onDone(rules) }
        }
    }
}

/**
 * Persists the full rule list: the helper's durable copy first, then the daemon.
 *
 * <p>Local-first is deliberate — the daemon may be down, restarting or replaced by a fresh install,
 * and none of that may lose what the user just configured. The daemon's normalized echo (it caps the
 * list at `MAX_RULES`) is written back so both copies stay identical.
 */
internal fun BridgeClient.saveInputBindingsAsyncImpl(
    rules: List<InputBindingRule>,
    onDone: ((Boolean, List<InputBindingRule>) -> Unit)? = null,
) {
    val normalizedRules = rules.map { it.normalized() }.filter { it.isValid() }
    val payload = InputBindingCodec.encodeRules(normalizedRules)
    val ctx = appContext
    DisplayAndInputPrefs.setInputBindingsLocal(ctx, normalizedRules)
    _inputBindingsFlow.value = normalizedRules
    ioExec.execute {
        val svc = getService()
        if (svc == null) {
            if (onDone != null) mainHandler.post { onDone(false, normalizedRules) }
            return@execute
        }
        val res = transact(
            svc,
            BridgeProtocol.TX_SET_INPUT_BINDINGS,
            oneway = false,
            writeArgs = { d -> d.writeString(payload) },
        ) { reply ->
            val ok = reply.readInt() != 0
            val normalizedJson = if (reply.dataAvail() > 0) reply.readString().orEmpty() else payload
            ok to InputBindingCodec.decodeRules(normalizedJson)
        }
        val ok = res?.first == true
        val finalRules = res?.second ?: normalizedRules
        if (ok) DisplayAndInputPrefs.setInputBindingsLocal(ctx, finalRules)
        _inputBindingsFlow.value = finalRules
        OpalLogStore.i("InputBinding", "Saved ${finalRules.size} input binding rule(s) ok=$ok")
        if (onDone != null) {
            mainHandler.post { onDone(ok, finalRules) }
        }
    }
}

internal fun BridgeClient.resetInputBindingsAsyncImpl(
    onDone: ((Boolean, List<InputBindingRule>) -> Unit)? = null,
) {
    val defaults = InputBindingRule.defaultRules()
    val ctx = appContext
    DisplayAndInputPrefs.setInputBindingsLocal(ctx, defaults)
    _inputBindingsFlow.value = defaults
    ioExec.execute {
        val svc = getService()
        if (svc == null) {
            if (onDone != null) mainHandler.post { onDone(false, defaults) }
            return@execute
        }
        val res = transact(
            svc,
            BridgeProtocol.TX_SET_INPUT_BINDINGS,
            oneway = false,
            writeArgs = { d -> d.writeString("") },
        ) { reply ->
            val ok = reply.readInt() != 0
            val normalizedJson = if (reply.dataAvail() > 0) reply.readString().orEmpty() else ""
            val parsed = if (normalizedJson.isBlank()) defaults else InputBindingCodec.decodeRules(normalizedJson)
            ok to parsed
        }
        val ok = res?.first == true
        val finalRules = res?.second ?: defaults
        if (ok) DisplayAndInputPrefs.setInputBindingsLocal(ctx, finalRules)
        _inputBindingsFlow.value = finalRules
        OpalLogStore.i("InputBinding", "Reset input binding rules to defaults (${finalRules.size}) ok=$ok")
        if (onDone != null) {
            mainHandler.post { onDone(ok, finalRules) }
        }
    }
}

/**
 * Gives one app its own right-click mapping, or clears it so the app follows the global again.
 *
 * <p>[actionId] `null` removes the app's rule (the "follow global" choice); it deliberately does not
 * write an `actionId = back` copy, which would pin the app to today's global action. The write goes
 * through [saveInputBindingsAsyncImpl], so it is stored locally before it is pushed.
 */
internal fun BridgeClient.setAppRightClickAsyncImpl(appKey: String, actionId: String?) {
    val ctx = appContext
    AppPrefs.hydrateFlows(ctx)
    val base = DisplayAndInputPrefs.inputBindingsLocal(ctx)
        ?: _inputBindingsFlow.value.ifEmpty { InputBindingRule.defaultRules() }
    saveInputBindingsAsyncImpl(applyAppRightClickRule(base, appKey, actionId))
}

/**
 * Connect handshake for the unified rules: re-push the local copy in full, or — on a device that has
 * no copy yet — adopt the daemon's rules and store them, so a later reinstall keeps them.
 *
 * <p>The re-push is skipped only when the daemon already holds exactly this list, which keeps a
 * duplicate handshake (binder-ready plus workspace connect) from rewriting the daemon rules file.
 */
internal fun BridgeClient.syncInputBindingsOnConnectSync(svc: IBinder, ctx: Context?) {
    val local = DisplayAndInputPrefs.inputBindingsLocal(ctx)
    val pushRules = inputBindingsConnectPush(local)
    if (pushRules != null) {
        _inputBindingsFlow.value = pushRules
        val daemonJson = transact(
            svc,
            BridgeProtocol.TX_GET_INPUT_BINDINGS,
            oneway = false,
            writeArgs = {},
        ) { reply -> reply.readString().orEmpty() }
        if (daemonJson != null && InputBindingCodec.decodeRules(daemonJson) == pushRules) return
        val payload = InputBindingCodec.encodeRules(pushRules)
        val ok = transact(
            svc,
            BridgeProtocol.TX_SET_INPUT_BINDINGS,
            oneway = false,
            writeArgs = { d -> d.writeString(payload) },
        ) { reply -> reply.readInt() != 0 } == true
        OpalLogStore.i("InputBinding", "Re-pushed ${pushRules.size} local input binding rule(s) ok=$ok")
        return
    }
    val daemonJson = transact(
        svc,
        BridgeProtocol.TX_GET_INPUT_BINDINGS,
        oneway = false,
        writeArgs = {},
    ) { reply -> reply.readString().orEmpty() }
    if (daemonJson == null) return
    val daemonRules = InputBindingCodec.decodeRules(daemonJson)
    val adopt = inputBindingsConnectAdopt(local, daemonRules)
    if (adopt != null) {
        DisplayAndInputPrefs.setInputBindingsLocal(ctx, adopt)
        OpalLogStore.i("InputBinding", "Adopted ${adopt.size} daemon input binding rule(s) as the local copy")
    }
    _inputBindingsFlow.value = daemonRules
}

internal fun BridgeClient.controlInputBindingCaptureAsyncImpl(
    op: Int,
    onResult: (Boolean, CapturedInputEvent?) -> Unit,
) {
    ioExec.execute {
        val svc = getService()
        if (svc == null) {
            mainHandler.post { onResult(false, null) }
            return@execute
        }
        val res = transact(
            svc,
            BridgeProtocol.TX_INPUT_BINDING_CAPTURE,
            oneway = false,
            writeArgs = { d -> d.writeInt(op) },
        ) { reply ->
            val active = reply.readInt() != 0
            val capturedJson = if (reply.dataAvail() > 0) reply.readString().orEmpty() else ""
            active to InputBindingCodec.decodeCapturedEvent(capturedJson)
        }
        val active = res?.first == true
        val captured = res?.second
        mainHandler.post { onResult(active, captured) }
    }
}
