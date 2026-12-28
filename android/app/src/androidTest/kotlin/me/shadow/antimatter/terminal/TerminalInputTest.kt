package me.shadow.antimatter.terminal

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalInputTest {

    @Test
    fun arrowKeysUseNormalAndApplicationCursorModes() {
        assertEquals("\u001b[A", TerminalInput.arrowKey(TerminalInput.Arrow.UP, false))
        assertEquals("\u001b[B", TerminalInput.arrowKey(TerminalInput.Arrow.DOWN, false))
        assertEquals("\u001b[C", TerminalInput.arrowKey(TerminalInput.Arrow.RIGHT, false))
        assertEquals("\u001b[D", TerminalInput.arrowKey(TerminalInput.Arrow.LEFT, false))

        assertEquals("\u001bOA", TerminalInput.arrowKey(TerminalInput.Arrow.UP, true))
        assertEquals("\u001bOB", TerminalInput.arrowKey(TerminalInput.Arrow.DOWN, true))
        assertEquals("\u001bOC", TerminalInput.arrowKey(TerminalInput.Arrow.RIGHT, true))
        assertEquals("\u001bOD", TerminalInput.arrowKey(TerminalInput.Arrow.LEFT, true))
    }

    @Test
    fun controlCodesMatchAsciiTerminalConventions() {
        assertEquals('\u007f', TerminalInput.controlCodeFor('?'))
        assertEquals('\u0000', TerminalInput.controlCodeFor('@'))
        assertEquals('\u001b', TerminalInput.controlCodeFor('['))
        assertEquals('\u001c', TerminalInput.controlCodeFor('\\'))
        assertEquals('\u001d', TerminalInput.controlCodeFor(']'))
        assertEquals('\u001e', TerminalInput.controlCodeFor('^'))
        assertEquals('\u001f', TerminalInput.controlCodeFor('_'))
        assertEquals('\u0001', TerminalInput.controlCodeFor('a'))
        assertEquals('\u0001', TerminalInput.controlCodeFor('A'))
        assertEquals('\u0003', TerminalInput.controlCodeFor('c'))
        assertEquals('\u0003', TerminalInput.controlCodeFor('C'))
        assertEquals('\u001a', TerminalInput.controlCodeFor('z'))
        assertNull(TerminalInput.controlCodeFor('1'))
        assertNull(TerminalInput.controlCodeFor(' '))
    }

    @Test
    fun keyboardInputConsumesPendingCtrlOnFirstCharacter() {
        assertEquals(
            TerminalInput.Encoded("", false),
            TerminalInput.encodeKeyboardInput("", true),
        )
        assertEquals(
            TerminalInput.Encoded("ls", false),
            TerminalInput.encodeKeyboardInput("ls", false),
        )
        assertEquals(
            TerminalInput.Encoded("\u0003", true),
            TerminalInput.encodeKeyboardInput("c", true),
        )
        assertEquals(
            TerminalInput.Encoded("\u0003at", true),
            TerminalInput.encodeKeyboardInput("cat", true),
        )
        assertEquals(
            TerminalInput.Encoded("1x", true),
            TerminalInput.encodeKeyboardInput("1x", true),
        )
    }

    @Test
    fun keyboardInputNormalizesNewlines() {
        assertEquals("a\rb\rc", TerminalInput.normalizeNewlines("a\r\nb\nc"))
        assertEquals(
            TerminalInput.Encoded("line1\rline2", false),
            TerminalInput.encodeKeyboardInput("line1\r\nline2", false),
        )
    }

    @Test
    fun pastePayloadWrapsOnlyWhenBracketedPasteIsEnabled() {
        assertEquals("one\rtwo", TerminalInput.pastePayload("one\r\ntwo", false))
        assertEquals(
            "\u001b[200~one\rtwo\u001b[201~",
            TerminalInput.pastePayload("one\r\ntwo", true),
        )
    }
}
