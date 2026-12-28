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
    fun altPrefixesEscapeAndCombinesWithCtrl() {
        assertEquals(
            TerminalInput.Encoded("\u001bx", false, true),
            TerminalInput.encodeKeyboardInput("x", ctrlPending = false, altPending = true),
        )
        assertEquals(
            TerminalInput.Encoded("\u001b\u0003", true, true),
            TerminalInput.encodeKeyboardInput("c", ctrlPending = true, altPending = true),
        )
        assertEquals(
            TerminalInput.Encoded("\u001b1", false, true),
            TerminalInput.encodeKeyboardInput("1", ctrlPending = false, altPending = true),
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

    @Test
    fun keySequencesCoverPlainApplicationAndModifiedKeys() {
        assertEquals("\u001b", TerminalInput.keySequence(TerminalInput.Key.ESC))
        assertEquals("\u001b\u001b", TerminalInput.keySequence(TerminalInput.Key.ESC, altPending = true))
        assertEquals("/", TerminalInput.keySequence(TerminalInput.Key.SLASH))
        assertEquals("\u001b/", TerminalInput.keySequence(TerminalInput.Key.SLASH, altPending = true))
        assertEquals("-", TerminalInput.keySequence(TerminalInput.Key.DASH))
        assertEquals("\u001b-", TerminalInput.keySequence(TerminalInput.Key.DASH, altPending = true))
        assertEquals("\t", TerminalInput.keySequence(TerminalInput.Key.TAB))
        assertEquals("\u001b\t", TerminalInput.keySequence(TerminalInput.Key.TAB, altPending = true))
        assertEquals("\r", TerminalInput.keySequence(TerminalInput.Key.ENTER))
        assertEquals("\u001b\r", TerminalInput.keySequence(TerminalInput.Key.ENTER, altPending = true))

        assertEquals("\u001b[H", TerminalInput.keySequence(TerminalInput.Key.HOME))
        assertEquals("\u001bOH", TerminalInput.keySequence(TerminalInput.Key.HOME, applicationCursor = true))
        assertEquals("\u001b[F", TerminalInput.keySequence(TerminalInput.Key.END))
        assertEquals("\u001bOF", TerminalInput.keySequence(TerminalInput.Key.END, applicationCursor = true))
        assertEquals("\u001b[5~", TerminalInput.keySequence(TerminalInput.Key.PGUP))
        assertEquals("\u001b[6~", TerminalInput.keySequence(TerminalInput.Key.PGDN))
        assertEquals("\u001b[A", TerminalInput.keySequence(TerminalInput.Key.UP))
        assertEquals("\u001bOA", TerminalInput.keySequence(TerminalInput.Key.UP, applicationCursor = true))

        assertEquals("\u001b[1;5A", TerminalInput.keySequence(TerminalInput.Key.UP, ctrlPending = true))
        assertEquals("\u001b[1;3B", TerminalInput.keySequence(TerminalInput.Key.DOWN, altPending = true))
        assertEquals(
            "\u001b[1;7C",
            TerminalInput.keySequence(TerminalInput.Key.RIGHT, ctrlPending = true, altPending = true),
        )
        assertEquals("\u001b[1;5D", TerminalInput.keySequence(TerminalInput.Key.LEFT, ctrlPending = true))
        assertEquals("\u001b[1;5H", TerminalInput.keySequence(TerminalInput.Key.HOME, ctrlPending = true))
        assertEquals("\u001b[1;3F", TerminalInput.keySequence(TerminalInput.Key.END, altPending = true))
        assertEquals("\u001b[5;5~", TerminalInput.keySequence(TerminalInput.Key.PGUP, ctrlPending = true))
        assertEquals("\u001b[6;3~", TerminalInput.keySequence(TerminalInput.Key.PGDN, altPending = true))
    }

    @Test
    fun deleteSequencesRespectModifiersAndCounts() {
        assertEquals("", TerminalInput.deleteSequence(0))
        assertEquals("\u007f", TerminalInput.deleteSequence(1))
        assertEquals("\u007f\u007f\u007f", TerminalInput.deleteSequence(3))
        assertEquals("\u0017", TerminalInput.deleteSequence(1, ctrlPending = true))
        assertEquals("\u0017\u007f\u007f", TerminalInput.deleteSequence(3, ctrlPending = true))
        assertEquals("\u001b\u007f", TerminalInput.deleteSequence(1, altPending = true))
        assertEquals("\u001b\u0017", TerminalInput.deleteSequence(1, ctrlPending = true, altPending = true))

        assertEquals("", TerminalInput.forwardDeleteSequence(0))
        assertEquals("\u001b[3~", TerminalInput.forwardDeleteSequence(1))
        assertEquals("\u001b[3~\u001b[3~", TerminalInput.forwardDeleteSequence(2))
        assertEquals("\u001b[3;5~", TerminalInput.forwardDeleteSequence(1, ctrlPending = true))
        assertEquals("\u001b[3;3~", TerminalInput.forwardDeleteSequence(1, altPending = true))
        assertEquals(
            "\u001b[3;7~",
            TerminalInput.forwardDeleteSequence(1, ctrlPending = true, altPending = true),
        )
    }
}
