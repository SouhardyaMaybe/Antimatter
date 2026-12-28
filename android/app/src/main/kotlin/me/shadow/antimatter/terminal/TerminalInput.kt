package me.shadow.antimatter.terminal

/** Pure key/paste encoding helpers shared by the terminal UI and tests. */
object TerminalInput {
    const val ESC = "\u001b"
    const val TAB = "\t"
    const val ENTER = "\r"
    const val BACKSPACE = "\u007f"
    const val CTRL_C = "\u0003"

    data class Encoded(val data: String, val ctrlConsumed: Boolean)

    enum class Arrow { UP, DOWN, LEFT, RIGHT }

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

    /** Encodes soft-keyboard input, consuming a pending Ctrl modifier on the first character. */
    fun encodeKeyboardInput(text: String, ctrlPending: Boolean): Encoded {
        if (text.isEmpty()) return Encoded("", false)
        val normalized = normalizeNewlines(text)
        if (!ctrlPending) return Encoded(normalized, false)
        val first = normalized[0]
        val converted = controlCodeFor(first) ?: first
        return Encoded(converted + normalized.substring(1), true)
    }

    fun normalizeNewlines(text: String): String =
        text.replace("\r\n", "\r").replace('\n', '\r')

    fun pastePayload(text: String, bracketedPaste: Boolean): String {
        val normalized = normalizeNewlines(text)
        return if (bracketedPaste) "$ESC[200~$normalized$ESC[201~" else normalized
    }
}
