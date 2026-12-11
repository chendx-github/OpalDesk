package io.github.lengsukq.opaldesk.input

import android.view.KeyEvent

/**
 * The window-switcher chord the user records in the settings page, and the one place where the two
 * key-code vocabularies of this project meet.
 *
 * Why the stored code is an **evdev** `KEY_*` code and not an Android `KEYCODE_*`: the daemon reads
 * the raw `struct input_event` stream from `/dev/input` (the only witness while a guest window owns
 * the keyboard), and that stream never passes through the Android input layer. The conversion
 * therefore happens exactly once — here, at the recording boundary — and the persisted / wire form
 * is `"<modsMask>|<evdevKeyCode>"`, which the daemon hands straight to its state machine.
 *
 * The modifier bits are the fork's existing [InputBindingRule.META_*] convention (`Alt=1, Ctrl=2,
 * Shift=4, Win=8`); reusing it keeps one mask vocabulary in the helper, and the daemon's
 * `GlobalHotkeyPolicy.MOD_*` literals are asserted against these values because the daemon cannot
 * import Kotlin.
 */
object SwitcherChordMods {
    const val NONE = InputBindingRule.META_NONE
    const val ALT = InputBindingRule.META_ALT
    const val CTRL = InputBindingRule.META_CTRL
    const val SHIFT = InputBindingRule.META_SHIFT

    /** `Win` / `Meta` / `Super`: the modifier of the default chord `Win + ` `. */
    const val META = InputBindingRule.META_SUPER
    const val ALL = InputBindingRule.META_ALL_MASK

    /** Mask of the modifiers held in one Compose/`KeyEvent` `metaState`. */
    fun of(metaState: Int): Int = normalizeAndroidMetaState(metaState) and ALL

    /** Display order of the modifier caps: `Win`, `Ctrl`, `Alt`, `Shift`. */
    fun labels(mask: Int): List<String> {
        val out = ArrayList<String>(4)
        if ((mask and META) != 0) out.add("Win")
        if ((mask and CTRL) != 0) out.add("Ctrl")
        if ((mask and ALT) != 0) out.add("Alt")
        if ((mask and SHIFT) != 0) out.add("Shift")
        return out
    }
}

/**
 * Android `KeyEvent` key code ↔ Linux evdev key code ↔ the cap label the settings page renders.
 *
 * This table *is* the conversion boundary; a key that is not in it cannot be recorded, which is what
 * keeps the two delivery channels in agreement (the host channel compares Android key codes, the
 * daemon compares evdev ones). Any keyboard users would bind for a window switcher is covered:
 * letters, digits, `F1`–`F12`, `Tab`, `Space`, `Enter`, `Esc`, punctuation and the navigation keys.
 */
object SwitcherChordKeys {
    private class Row(val androidKeyCode: Int, val evdevKeyCode: Int, val label: String)

    private val ROWS: List<Row> = listOf(
        Row(KeyEvent.KEYCODE_GRAVE, 41, "`"),
        Row(KeyEvent.KEYCODE_1, 2, "1"),
        Row(KeyEvent.KEYCODE_2, 3, "2"),
        Row(KeyEvent.KEYCODE_3, 4, "3"),
        Row(KeyEvent.KEYCODE_4, 5, "4"),
        Row(KeyEvent.KEYCODE_5, 6, "5"),
        Row(KeyEvent.KEYCODE_6, 7, "6"),
        Row(KeyEvent.KEYCODE_7, 8, "7"),
        Row(KeyEvent.KEYCODE_8, 9, "8"),
        Row(KeyEvent.KEYCODE_9, 10, "9"),
        Row(KeyEvent.KEYCODE_0, 11, "0"),
        Row(KeyEvent.KEYCODE_MINUS, 12, "-"),
        Row(KeyEvent.KEYCODE_EQUALS, 13, "="),
        Row(KeyEvent.KEYCODE_DEL, 14, "Backspace"),
        Row(KeyEvent.KEYCODE_TAB, 15, "Tab"),
        Row(KeyEvent.KEYCODE_Q, 16, "Q"),
        Row(KeyEvent.KEYCODE_W, 17, "W"),
        Row(KeyEvent.KEYCODE_E, 18, "E"),
        Row(KeyEvent.KEYCODE_R, 19, "R"),
        Row(KeyEvent.KEYCODE_T, 20, "T"),
        Row(KeyEvent.KEYCODE_Y, 21, "Y"),
        Row(KeyEvent.KEYCODE_U, 22, "U"),
        Row(KeyEvent.KEYCODE_I, 23, "I"),
        Row(KeyEvent.KEYCODE_O, 24, "O"),
        Row(KeyEvent.KEYCODE_P, 25, "P"),
        Row(KeyEvent.KEYCODE_LEFT_BRACKET, 26, "["),
        Row(KeyEvent.KEYCODE_RIGHT_BRACKET, 27, "]"),
        Row(KeyEvent.KEYCODE_ENTER, 28, "Enter"),
        Row(KeyEvent.KEYCODE_A, 30, "A"),
        Row(KeyEvent.KEYCODE_S, 31, "S"),
        Row(KeyEvent.KEYCODE_D, 32, "D"),
        Row(KeyEvent.KEYCODE_F, 33, "F"),
        Row(KeyEvent.KEYCODE_G, 34, "G"),
        Row(KeyEvent.KEYCODE_H, 35, "H"),
        Row(KeyEvent.KEYCODE_J, 36, "J"),
        Row(KeyEvent.KEYCODE_K, 37, "K"),
        Row(KeyEvent.KEYCODE_L, 38, "L"),
        Row(KeyEvent.KEYCODE_SEMICOLON, 39, ";"),
        Row(KeyEvent.KEYCODE_APOSTROPHE, 40, "'"),
        Row(KeyEvent.KEYCODE_BACKSLASH, 43, "\\"),
        Row(KeyEvent.KEYCODE_Z, 44, "Z"),
        Row(KeyEvent.KEYCODE_X, 45, "X"),
        Row(KeyEvent.KEYCODE_C, 46, "C"),
        Row(KeyEvent.KEYCODE_V, 47, "V"),
        Row(KeyEvent.KEYCODE_B, 48, "B"),
        Row(KeyEvent.KEYCODE_N, 49, "N"),
        Row(KeyEvent.KEYCODE_M, 50, "M"),
        Row(KeyEvent.KEYCODE_COMMA, 51, ","),
        Row(KeyEvent.KEYCODE_PERIOD, 52, "."),
        Row(KeyEvent.KEYCODE_SLASH, 53, "/"),
        Row(KeyEvent.KEYCODE_SPACE, 57, "Space"),
        Row(KeyEvent.KEYCODE_F1, 59, "F1"),
        Row(KeyEvent.KEYCODE_F2, 60, "F2"),
        Row(KeyEvent.KEYCODE_F3, 61, "F3"),
        Row(KeyEvent.KEYCODE_F4, 62, "F4"),
        Row(KeyEvent.KEYCODE_F5, 63, "F5"),
        Row(KeyEvent.KEYCODE_F6, 64, "F6"),
        Row(KeyEvent.KEYCODE_F7, 65, "F7"),
        Row(KeyEvent.KEYCODE_F8, 66, "F8"),
        Row(KeyEvent.KEYCODE_F9, 67, "F9"),
        Row(KeyEvent.KEYCODE_F10, 68, "F10"),
        Row(KeyEvent.KEYCODE_F11, 87, "F11"),
        Row(KeyEvent.KEYCODE_F12, 88, "F12"),
        Row(KeyEvent.KEYCODE_ESCAPE, 1, "Esc"),
        Row(KeyEvent.KEYCODE_HOME, 102, "Home"),
        Row(KeyEvent.KEYCODE_DPAD_UP, 103, "↑"),
        Row(KeyEvent.KEYCODE_PAGE_UP, 104, "PgUp"),
        Row(KeyEvent.KEYCODE_DPAD_LEFT, 105, "←"),
        Row(KeyEvent.KEYCODE_DPAD_RIGHT, 106, "→"),
        Row(KeyEvent.KEYCODE_MOVE_END, 107, "End"),
        Row(KeyEvent.KEYCODE_DPAD_DOWN, 108, "↓"),
        Row(KeyEvent.KEYCODE_PAGE_DOWN, 109, "PgDn"),
        Row(KeyEvent.KEYCODE_INSERT, 110, "Insert"),
        Row(KeyEvent.KEYCODE_FORWARD_DEL, 111, "Del"),
    )

    private val BY_ANDROID: Map<Int, Int> = ROWS.associate { it.androidKeyCode to it.evdevKeyCode }
    private val BY_EVDEV: Map<Int, Row> = ROWS.associateBy { it.evdevKeyCode }

    /** @return the evdev key code, or `0` when this key is not recordable. */
    fun evdevKeyCodeFor(androidKeyCode: Int): Int = BY_ANDROID[androidKeyCode] ?: 0

    /** @return the Android key code, or `0` when the daemon's code has no host-side counterpart. */
    fun androidKeyCodeFor(evdevKeyCode: Int): Int = BY_EVDEV[evdevKeyCode]?.androidKeyCode ?: 0

    fun labelFor(evdevKeyCode: Int): String = BY_EVDEV[evdevKeyCode]?.label ?: "?"

    /** Every row, for the round-trip test that pins this table against the daemon's `KEY_*` codes. */
    internal fun rows(): List<Triple<Int, Int, String>> =
        ROWS.map { Triple(it.androidKeyCode, it.evdevKeyCode, it.label) }
}

/**
 * One recorded switcher chord: [modsMask] from [SwitcherChordMods] plus an evdev key code.
 *
 * [NONE] means "no recording" and [DEFAULT] is the shipped binding `Win + ` ` (`KEY_GRAVE = 41`),
 * which the daemon also reaches through its built-in `win_grave` alias — that identity is what makes
 * an untouched installation behave exactly as before the recording existed.
 */
data class SwitcherChord(
    val modsMask: Int,
    val evdevKeyCode: Int,
) {
    val isNone: Boolean get() = evdevKeyCode <= 0

    /** True when this chord can fire: a real main key plus only known modifier bits. */
    val isRunnable: Boolean
        get() = evdevKeyCode > 0 &&
            (modsMask and SwitcherChordMods.ALL.inv()) == 0 &&
            SwitcherChordKeys.androidKeyCodeFor(evdevKeyCode) != 0

    /** Key caps in display order, e.g. `[Win, `]` or `[Ctrl, Shift, X]`. */
    val labels: List<String>
        get() = if (isNone) emptyList() else SwitcherChordMods.labels(modsMask) + SwitcherChordKeys.labelFor(evdevKeyCode)

    fun describe(): String = labels.joinToString(" + ")

    companion object {
        val NONE = SwitcherChord(SwitcherChordMods.NONE, 0)

        /** `Win + ` ` — the shipped binding, identical to the daemon's `win_grave` alias. */
        val DEFAULT = SwitcherChord(SwitcherChordMods.META, 41)
    }
}

/** Why a key press cannot become a switcher chord; the settings page maps each to one message. */
enum class SwitcherChordRejection {
    /** Only modifiers were held: a chord needs a main key. */
    MODIFIER_ONLY,

    /** The key has no evdev counterpart in [SwitcherChordKeys], so the daemon could never see it. */
    UNSUPPORTED_KEY,

    /** `Tab` without a modifier: it belongs to the focused app (and to focus traversal). */
    NEEDS_MODIFIER,

    /** A chord the platform or OpalDesk itself already owns. */
    RESERVED,
}

sealed interface SwitcherChordCapture {
    data class Accepted(val chord: SwitcherChord) : SwitcherChordCapture
    data class Rejected(val reason: SwitcherChordRejection) : SwitcherChordCapture
}

/**
 * Pure rules behind the recorder row: one `ACTION_DOWN` in, one accepted chord or one rejection out.
 *
 * What is refused and why:
 * - a modifier alone (there is no chord yet) and any key outside [SwitcherChordKeys] (the daemon
 *   would never witness it);
 * - plain `Tab` — it belongs to the focused app, and the switcher already has `Win+`` `;
 * - `Win+Tab` / `Alt+Tab` (the platform answers them itself *and* they are built-in aliases),
 *   `Win+L` (lock screen), `Ctrl+Alt+Del`, and every chord the workstation catalogue already owns
 *   (`Alt+Space`, `Ctrl+K`, `Ctrl+Alt+Q`, `Alt+Enter`, the `Alt+digit` tilings, `Ctrl+W`), because a
 *   second owner for one chord is always a surprise.
 */
object SwitcherChordCodec {
    private const val SEPARATOR = "|"

    private val ALT_CHORDS = setOf(
        KeyEvent.KEYCODE_SPACE,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_TAB,
        KeyEvent.KEYCODE_2,
        KeyEvent.KEYCODE_3,
        KeyEvent.KEYCODE_4,
        KeyEvent.KEYCODE_5,
        KeyEvent.KEYCODE_6,
        KeyEvent.KEYCODE_8,
        KeyEvent.KEYCODE_G,
    )

    /** Persisted / wire form: `"<modsMask>|<evdevKeyCode>"`. */
    fun format(chord: SwitcherChord): String = "${chord.modsMask}$SEPARATOR${chord.evdevKeyCode}"

    /**
     * @return the stored chord, or [SwitcherChord.DEFAULT] for empty / malformed / unrunnable input —
     *         a recording that cannot fire must degrade to the shipped behavior, never to "switcher
     *         disabled"
     */
    fun parse(raw: String?): SwitcherChord {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return SwitcherChord.DEFAULT
        val parts = text.split(SEPARATOR)
        if (parts.size != 2) return SwitcherChord.DEFAULT
        val mods = parts[0].trim().toIntOrNull() ?: return SwitcherChord.DEFAULT
        val key = parts[1].trim().toIntOrNull() ?: return SwitcherChord.DEFAULT
        val chord = SwitcherChord(mods, key)
        return if (chord.isRunnable) chord else SwitcherChord.DEFAULT
    }

    fun capture(androidKeyCode: Int, metaState: Int): SwitcherChordCapture {
        if (isModifierOnlyKeyCode(androidKeyCode)) {
            return SwitcherChordCapture.Rejected(SwitcherChordRejection.MODIFIER_ONLY)
        }
        val evdevKeyCode = SwitcherChordKeys.evdevKeyCodeFor(androidKeyCode)
        if (evdevKeyCode == 0) {
            return SwitcherChordCapture.Rejected(SwitcherChordRejection.UNSUPPORTED_KEY)
        }
        val mods = SwitcherChordMods.of(metaState)
        if (androidKeyCode == KeyEvent.KEYCODE_TAB && mods == SwitcherChordMods.NONE) {
            return SwitcherChordCapture.Rejected(SwitcherChordRejection.NEEDS_MODIFIER)
        }
        if (isReserved(androidKeyCode, mods)) {
            return SwitcherChordCapture.Rejected(SwitcherChordRejection.RESERVED)
        }
        return SwitcherChordCapture.Accepted(SwitcherChord(mods, evdevKeyCode))
    }

    private fun isReserved(androidKeyCode: Int, mods: Int): Boolean {
        val meta = (mods and SwitcherChordMods.META) != 0
        val alt = (mods and SwitcherChordMods.ALT) != 0
        val ctrl = (mods and SwitcherChordMods.CTRL) != 0
        val shift = (mods and SwitcherChordMods.SHIFT) != 0
        // The three built-in switcher aliases: the platform answers the first two by itself, so a
        // recording cannot make them better, only noisier.
        if (androidKeyCode == KeyEvent.KEYCODE_TAB && (meta || alt)) return true
        // Win+L is the lock screen; Ctrl+Alt+Del is the system safety chord.
        if (androidKeyCode == KeyEvent.KEYCODE_L && meta && !alt && !ctrl && !shift) return true
        if (androidKeyCode == KeyEvent.KEYCODE_FORWARD_DEL && ctrl && alt && !meta && !shift) return true
        // The workstation catalogue already owns these.
        if (ctrl && alt && !meta && !shift && androidKeyCode == KeyEvent.KEYCODE_Q) return true
        if (ctrl && !alt && !meta && !shift &&
            (androidKeyCode == KeyEvent.KEYCODE_W || androidKeyCode == KeyEvent.KEYCODE_K)
        ) {
            return true
        }
        return alt && !ctrl && !meta && !shift && androidKeyCode in ALT_CHORDS
    }
}
