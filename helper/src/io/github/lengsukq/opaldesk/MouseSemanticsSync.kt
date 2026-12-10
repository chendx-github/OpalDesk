package io.github.lengsukq.opaldesk

import android.content.Context
import android.os.IBinder
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.DisplayAndInputPrefs
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol

/**
 * Sync of the per-app mouse semantics (plus the global default) to the daemon.
 *
 * <p>The helper owns the durable copy — it is the only side with `SharedPreferences` — and the
 * daemon keeps the runtime map it decides injection with. That split is why every binder connect
 * re-pushes the whole map ([syncMouseSemanticsSync]): a daemon restart must never fall back to a
 * stale grade for one app while the user's choice still says otherwise.
 */
internal fun BridgeClient.setAppMouseSchemeAsyncImpl(ctx: Context?, pkg: String, scheme: Int) {
    if (pkg.isBlank()) return
    AppPrefs.hydrateFlows(ctx)
    DisplayAndInputPrefs.setAppMouseScheme(ctx, pkg, scheme)
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.SET_MOUSE_SCHEME,
            oneway = false,
            writeArgs = { d ->
                d.writeInt(BridgeProtocol.MOUSE_SCHEME_OP_SET_ONE)
                d.writeString(pkg)
                d.writeInt(BridgeProtocol.MouseScheme.normalize(scheme))
            },
        ) { it.readInt() }
    }
}

/** Drops one app's override so it follows the global default again. */
internal fun BridgeClient.clearAppMouseSchemeAsyncImpl(ctx: Context?, pkg: String) {
    if (pkg.isBlank()) return
    AppPrefs.hydrateFlows(ctx)
    DisplayAndInputPrefs.clearAppMouseScheme(ctx, pkg)
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.SET_MOUSE_SCHEME,
            oneway = false,
            writeArgs = { d ->
                d.writeInt(BridgeProtocol.MOUSE_SCHEME_OP_CLEAR_ONE)
                d.writeString(pkg)
            },
        ) { it.readInt() }
    }
}

internal fun BridgeClient.setMouseSchemeDefaultAsyncImpl(ctx: Context?, scheme: Int) {
    AppPrefs.hydrateFlows(ctx)
    DisplayAndInputPrefs.setMouseSchemeDefault(ctx, scheme)
    ioExec.execute {
        val svc = getService() ?: return@execute
        transact(
            svc,
            BridgeProtocol.Tx.SET_MOUSE_SCHEME,
            oneway = false,
            writeArgs = { d ->
                d.writeInt(BridgeProtocol.MOUSE_SCHEME_OP_SET_DEFAULT)
                d.writeInt(BridgeProtocol.MouseScheme.normalize(scheme))
            },
        ) { it.readInt() }
    }
}

/** Connect-time full sync: global default first, then every per-app override in one payload. */
internal fun BridgeClient.syncMouseSemanticsSync(svc: IBinder, ctx: Context) {
    AppPrefs.hydrateFlows(ctx)
    transact(
        svc,
        BridgeProtocol.Tx.SET_MOUSE_SCHEME,
        oneway = false,
        writeArgs = { d ->
            d.writeInt(BridgeProtocol.MOUSE_SCHEME_OP_SET_DEFAULT)
            d.writeInt(DisplayAndInputPrefs.getMouseSchemeDefault(ctx))
        },
    ) { it.readInt() }
    transact(
        svc,
        BridgeProtocol.Tx.SET_MOUSE_SCHEME,
        oneway = false,
        writeArgs = { d ->
            d.writeInt(BridgeProtocol.MOUSE_SCHEME_OP_REPLACE_ALL)
            d.writeString(DisplayAndInputPrefs.formatAppMouseSchemesForDaemon(ctx))
        },
    ) { it.readInt() }
}
