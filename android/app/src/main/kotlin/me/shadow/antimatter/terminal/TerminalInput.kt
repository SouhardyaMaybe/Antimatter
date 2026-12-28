package me.shadow.antimatter.terminal

/** Pure key/paste encoding helpers shared by the terminal UI and tests. */
object TerminalInput {
    const val ESC = "\u001b"
    const val TAB = "\t"
    const val ENTER = "\r"
    const val BACKSPACE = "\u007f"
    const val CTRL_C = "\u0003"

    data class Encoded(
        val data: String,
        val ctrlConsumed: Boolean,
        val altConsumed: Boolean = false,
    )

    enum class Arrow { UP, DOWN, LEFT, RIGHT }

    /** Special keys emitted by the fixed terminal key rows and hardware keyboard. */
    enum class Key {
        ESC,
        SLASH,
        DASH,
        HOME,
        UP,
        END,
        PGUP,
        TAB,
        LEFT,
        DOWN,
        RIGHT,
        PGDN,
        ENTER,
        BACKSPACE,
    }

    fun arrowKey(direction: Arrow, applicationCursor: Boolean): String {
        val suffix = when (direction) {
            Arrow.UP -> "A"
            Arrow.DOWN -> "B"
            Arrow.RIGHT -> "C"
            Arrow.LEFT -> "D"
        }
        return if (applicationCursor) "$ESC" + "O$suffix" else "$ESC" + "[$suffix"
    }

    fun controlCodeFor(character: Char): Char? {
        return when (character) {
            '?' -> '\u007f'
            '@' -> '\u0000'
            '[' -> '\u001b'
            '\\' -> '\u001c'
            ']' -> '\u001d'
            '^' -> '\u001e'
            '_' -> '\u001f'
            else -> {
                val upper = character.uppercaseChar()
                if (upper !in 'A'..'Z') return null
                (upper.code and 0x1f).toChar()
            }
        }
    }

    /**
     * Encodes soft-keyboard text, consuming a pending Ctrl modifier on the
     * first character and/or prefixing Alt with ESC. Sticky modifiers are
     * consumed for the whole input event even if the character has no Ctrl
     * mapping.
     */
    fun encodeKeyboardInput(
        text: String,
        ctrlPending: Boolean,
        altPending: Boolean = false,
    ): Encoded {
        if (text.isEmpty()) return Encoded("", false, false)
        val normalized = normalizeNewlines(text)
        if (!ctrlPending && !altPending) return Encoded(normalized, false, false)
        val first = normalized[0]
        val encodedFirst = if (ctrlPending) controlCodeFor(first) ?: first else first
        val builder = StringBuilder(normalized.length + 1)
        if (altPending) builder.append(ESC)
        builder.append(encodedFirst)
        builder.append(normalized.substring(1))
        return Encoded(builder.toString(), ctrlConsumed = ctrlPending, altConsumed = altPending)
    }

    fun normalizeNewlines(text: String): String =
        text.replace("\r\n", "\r").replace('\n', '\r')

    fun pastePayload(text: String, bracketedPaste: Boolean): String {
        val normalized = normalizeNewlines(text)
        return if (bracketedPaste) "$ESC[200~$normalized$ESC[201~" else normalized
    }

    /**
     * Encodes a named/her terminal key. Ctrl/Alt are sticky modifiers and
     * apply to the next key only; arrows/home/end/page keys use standard xterm
     * modifier parameters when either modifier is active.
     */
    fun keySequence(
        key: Key,
        applicationCursor: Boolean = false,
        ctrlPending: Boolean = false,
        altPending: Boolean = false,
    ): String {
        val hasModifier = ctrlPending || altPending
        val modifier = 1 + (if (altPending) 2 else 0) + (if (ctrlPending) 4 else 0)
        fun csiModified(final: String): String = "$ESC[1;$modifier$final"
        fun tilde(number: Int): String =
            if (hasModifier) "$ESC[$number;$modifier~" else "$ESC[$number~"

        return when (key) {
            Key.ESC -> if (altPending) ESC + ESC else ESC
            Key.SLASH -> encodeKeyboardInput("/", ctrlPending, altPending).data
            Key.DASH -> encodeKeyboardInput("-", ctrlPending, altPending).data
            Key.HOME -> when {
                hasModifier -> csiModified("H")
                applicationCursor -> "$ESC" + "OH"
                else -> "$ESC" + "[H"
            }
            Key.UP -> if (hasModifier) {
                csiModified("A")
            } else {
                arrowKey(Arrow.UP, applicationCursor)
            }
            Key.END -> when {
                hasModifier -> csiModified("F")
                applicationCursor -> "$ESC" + "OF"
                else -> "$ESC" + "[F"
            }
            Key.PGUP -> tilde(5)
            Key.TAB -> if (altPending) ESC + TAB else TAB
            Key.LEFT -> if (hasModifier) {
                csiModified("D")
            } else {
                arrowKey(Arrow.LEFT, applicationCursor)
            }
            Key.DOWN -> if (hasModifier) {
                csiModified("B")
            } else {
                arrowKey(Arrow.DOWN, applicationCursor)
            }
            Key.RIGHT -> if (hasModifier) {
                csiModified("C")
            } else {
                arrowKey(Arrow.RIGHT, applicationCursor)
            }
            Key.PGDN -> tilde(6)
            Key.ENTER -> if (altPending) ESC + ENTER else ENTER
            Key.BACKSPACE -> deleteSequence(1, ctrlPending, altPending)
        }
    }

    /**
     * Sends terminal backspaces (DEL) for deletions. Ctrl+Backspace is the
     * usual word-delete control (ETX/0x17), Alt+Backspace prefixes ESC, and
     * any additional deleted characters are plain DEL because the sticky
     * modifier applies only to the next key.
     */
    fun deleteSequence(
        count: Int,
        ctrlPending: Boolean = false,
        altPending: Boolean = false,
    ): String {
        if (count <= 0) return ""
        val first = when {
            ctrlPending && altPending -> ESC + "\u0017"
            ctrlPending -> "\u0017"
            altPending -> ESC + BACKSPACE
            else -> BACKSPACE
        }
        if (count == 1) return first
        return first + BACKSPACE.repeat(count - 1)
    }

    /** Forward-delete key sequence for IMEs that delete text after the cursor. */
    fun forwardDeleteSequence(
        count: Int,
        ctrlPending: Boolean = false,
        altPending: Boolean = false,
    ): String {
        if (count <= 0) return ""
        val hasModifier = ctrlPending || altPending
        val modifier = 1 + (if (altPending) 2 else 0) + (if (ctrlPending) 4 else 0)
        val unit = if (hasModifier) "$ESC[3;$modifier~" else "$ESC[3~"
        return unit.repeat(count)
    }
}
