package io.github.lengsukq.opaldesk.input

/** Tracks the consumer of a physical key until its sequence ends. */
internal data class KeySequenceId(val deviceId: Int, val keyCode: Int, val scanCode: Int)

internal class KeySequenceOwners<T> {
    private val owners = mutableMapOf<KeySequenceId, T>()

    @Synchronized fun remember(id: KeySequenceId, owner: T) {
        owners[id] = owner
    }

    @Synchronized fun owner(id: KeySequenceId): T? = owners[id]

    @Synchronized fun finish(id: KeySequenceId): T? = owners.remove(id)

    @Synchronized fun clear() { owners.clear() }
}
