package io.github.lengsukq.opaldesk

import io.github.lengsukq.opaldesk.input.InputBindingRule

/**
 * Which side owns the unified input-binding rules when a daemon binder appears.
 *
 * <p>The helper is the durable side (it is the only one with `SharedPreferences`), so a local copy
 * always wins and is re-pushed in full: a daemon restart must not fall back to stale or default rules
 * while the user's file still says otherwise. Only a device that has never stored a copy adopts the
 * daemon's rules — that is the upgrade path for users whose rules only ever lived in the daemon.
 */
internal enum class InputBindingsConnectSource { PUSH_LOCAL, PULL_DAEMON }

internal fun inputBindingsConnectSource(hasLocalCopy: Boolean): InputBindingsConnectSource =
    if (hasLocalCopy) InputBindingsConnectSource.PUSH_LOCAL else InputBindingsConnectSource.PULL_DAEMON

/** The rules the connect handshake must write into the daemon, or `null` when it pushes instead. */
internal fun inputBindingsConnectAdopt(local: List<InputBindingRule>?, daemon: List<InputBindingRule>): List<InputBindingRule>? =
    when (inputBindingsConnectSource(local != null)) {
        InputBindingsConnectSource.PUSH_LOCAL -> null
        InputBindingsConnectSource.PULL_DAEMON -> daemon
    }

/** The full rule list a connect handshake pushes, or `null` when the daemon is the source instead. */
internal fun inputBindingsConnectPush(local: List<InputBindingRule>?): List<InputBindingRule>? =
    when (inputBindingsConnectSource(local != null)) {
        InputBindingsConnectSource.PUSH_LOCAL -> local
        InputBindingsConnectSource.PULL_DAEMON -> null
    }
