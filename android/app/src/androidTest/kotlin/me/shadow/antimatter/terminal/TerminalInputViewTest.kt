package me.shadow.antimatter.terminal

import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalInputViewTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val writes = mutableListOf<String>()
    private var ctrlConsumedEvents = 0
    private var altConsumedEvents = 0
    private lateinit var view: TerminalInputView

    @Before
    fun setUp() {
        instrumentation.runOnMainSync {
            view = TerminalInputView(instrumentation.targetContext)
        }
        configure()
    }

    private fun configure(
        ctrlPending: Boolean = false,
        altPending: Boolean = false,
        applicationCursor: Boolean = false,
    ) {
        instrumentation.runOnMainSync {
            view.configure(
                ctrlPending = ctrlPending,
                altPending = altPending,
                applicationCursor = applicationCursor,
                onWrite = { data -> writes.add(data) },
                onModifiersConsumed = { consumedCtrl, consumedAlt ->
                    if (consumedCtrl) ctrlConsumedEvents += 1
                    if (consumedAlt) altConsumedEvents += 1
                },
            )
        }
    }

    private fun requestConnection(info: EditorInfo = EditorInfo()): InputConnection {
        var result: InputConnection? = null
        instrumentation.runOnMainSync {
            result = view.onCreateInputConnection(info)
        }
        return result ?: error("TerminalInputView did not return an InputConnection")
    }

    @Test
    fun connectionIsStableAndEditorAvoidsSuggestions() {
        val info = EditorInfo()
        val first = requestConnection(info)
        val second = requestConnection()
        val third = requestConnection()

        assertSame(first, second)
        assertSame(second, third)
        assertEquals(3, view.inputConnectionRequestCount)
        assertTrue(view.onCheckIsTextEditor())

        assertEquals(InputType.TYPE_CLASS_TEXT, info.inputType and InputType.TYPE_MASK_CLASS)
        assertEquals(
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            info.inputType and InputType.TYPE_MASK_VARIATION,
        )
        assertTrue(info.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        assertEquals(0, info.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        assertEquals(0, info.inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        assertEquals(0, info.inputType and InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE)
        assertEquals(EditorInfo.IME_FLAG_NO_FULLSCREEN, info.imeOptions)
        assertEquals(0, info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION)
    }

    @Test
    fun tabPreImeSendsExactlyOneRawTabByteAndConsumesKeyUp() {
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)
        val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB)
        var downHandled = false
        var upHandled = false
        instrumentation.runOnMainSync {
            downHandled = view.onKeyPreIme(KeyEvent.KEYCODE_TAB, down)
            upHandled = view.onKeyPreIme(KeyEvent.KEYCODE_TAB, up)
        }

        assertTrue(downHandled)
        assertTrue(upHandled)
        assertEquals(listOf("\t"), writes)
        assertEquals(0x09, writes.single().toByteArray().single().toInt())
    }

    @Test
    fun tabPreImeFlushesCompositionAndRespectsStickyModifiers() {
        val connection = requestConnection()
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)
        writes.clear()
        assertTrue(connection.setComposingText("ls", 1))
        instrumentation.runOnMainSync {
            assertTrue(view.onKeyPreIme(KeyEvent.KEYCODE_TAB, down))
        }
        assertEquals(listOf("ls", "\t"), writes)

        writes.clear()
        configure(ctrlPending = true)
        instrumentation.runOnMainSync {
            assertTrue(view.onKeyPreIme(KeyEvent.KEYCODE_TAB, down))
        }
        assertEquals(listOf("\t"), writes)
        assertEquals(1, ctrlConsumedEvents)
        assertEquals(0, altConsumedEvents)

        writes.clear()
        configure(altPending = true)
        instrumentation.runOnMainSync {
            assertTrue(view.onKeyPreIme(KeyEvent.KEYCODE_TAB, down))
        }
        assertEquals(listOf("\u001b\t"), writes)
        assertEquals(1, ctrlConsumedEvents)
        assertEquals(1, altConsumedEvents)

        writes.clear()
        configure()
        val hardwareAltTab = KeyEvent(
            0L,
            0L,
            KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_TAB,
            0,
            KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON,
        )
        instrumentation.runOnMainSync {
            assertTrue(view.onKeyPreIme(KeyEvent.KEYCODE_TAB, hardwareAltTab))
        }
        assertEquals(listOf("\u001b\t"), writes)
    }

    @Test
    fun rapidCommitTextArrivesInOrderWithoutRecreatingConnection() {
        val connection = requestConnection()
        writes.clear()
        val expected = StringBuilder()
        for (index in 0 until 500) {
            val chunk = when (index % 5) {
                0 -> "a"
                1 -> "bc"
                2 -> "d"
                3 -> "efg"
                else -> "h"
            }
            expected.append(chunk)
            assertTrue(connection.commitText(chunk, 1))
        }

        assertEquals(expected.toString(), writes.joinToString(""))
        assertEquals(500, writes.size)
        assertSame(connection, requestConnection())
        assertEquals(2, view.inputConnectionRequestCount)

        // Updating callbacks/flags for a recomposition must not replace the
        // connection either.
        configure(ctrlPending = false, altPending = false, applicationCursor = true)
        assertTrue(connection.commitText("z", 1))
        assertEquals(expected.toString() + "z", writes.joinToString(""))
        assertSame(connection, requestConnection())
        assertEquals(3, view.inputConnectionRequestCount)
    }

    @Test
    fun composingTextIsPreviewedLocallyAndCommittedOnce() {
        val connection = requestConnection()
        writes.clear()

        assertTrue(connection.setComposingText("你", 1))
        assertTrue(connection.setComposingText("你好", 1))
        assertTrue(writes.isEmpty())
        assertEquals("你好", connection.getTextBeforeCursor(10, 0)?.toString())
        assertTrue(connection.getTextAfterCursor(10, 0).isNullOrEmpty())

        assertTrue(connection.commitText("你好", 1))
        assertEquals(listOf("你好"), writes)
        assertTrue(connection.getTextBeforeCursor(10, 0).isNullOrEmpty())

        assertTrue(connection.setComposingText("ni", 1))
        assertTrue(connection.setComposingText("nihao", 1))
        assertTrue(connection.finishComposingText())
        assertEquals(listOf("你好", "nihao"), writes)
        assertTrue(connection.finishComposingText())
        assertEquals(2, writes.size)

        assertTrue(connection.setComposingText("", 1))
        assertTrue(connection.finishComposingText())
        assertEquals(2, writes.size)

        for (index in 0 until 200) {
            val word = "w$index"
            connection.setComposingText(word, 1)
            connection.commitText(word, 1)
        }
        val expectedTail = (0 until 200).joinToString("") { "w$it" }
        assertEquals("你好nihao$expectedTail", writes.joinToString(""))
    }

    @Test
    fun deleteSurroundingTextDeletesCompositionBeforeSendingBackspaces() {
        val connection = requestConnection()
        writes.clear()

        connection.setComposingText("abc", 1)
        connection.deleteSurroundingText(1, 0)
        assertTrue(writes.isEmpty())
        assertEquals("ab", connection.getTextBeforeCursor(10, 0)?.toString())
        connection.deleteSurroundingTextInCodePoints(1, 0)
        assertTrue(writes.isEmpty())
        assertEquals("a", connection.getTextBeforeCursor(10, 0)?.toString())
        connection.deleteSurroundingText(3, 0)
        assertEquals(listOf("\u007f\u007f"), writes)
        assertTrue(connection.getTextBeforeCursor(10, 0).isNullOrEmpty())

        writes.clear()
        connection.setComposingText("😀", 1)
        connection.deleteSurroundingTextInCodePoints(1, 0)
        assertTrue(writes.isEmpty())
        assertTrue(connection.getTextBeforeCursor(10, 0).isNullOrEmpty())

        connection.deleteSurroundingText(0, 2)
        assertEquals(listOf("\u001b[3~\u001b[3~"), writes)
    }

    @Test
    fun sendKeyEventHandlesSpecialKeysAndHardwareModifiers() {
        val connection = requestConnection()
        writes.clear()

        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_UP)))
        assertEquals(listOf("\u001b[A"), writes)

        configure(applicationCursor = true)
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MOVE_HOME)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MOVE_END)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_UP)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PAGE_DOWN)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        assertTrue(connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertTrue(connection.performEditorAction(EditorInfo.IME_ACTION_DONE))
        assertEquals(
            listOf(
                "\u001b[A",
                "\u001bOA",
                "\u001bOB",
                "\u001bOD",
                "\u001bOC",
                "\u001bOH",
                "\u001bOF",
                "\u001b[5~",
                "\u001b[6~",
                "\t",
                "\u001b",
                "\u007f",
                "\r",
                "\r",
            ),
            writes,
        )

        writes.clear()
        configure()
        val ctrlC = KeyEvent(
            0L,
            0L,
            KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_C,
            0,
            KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON,
        )
        assertTrue(connection.sendKeyEvent(ctrlC))
        assertEquals(listOf("\u0003"), writes)
    }

    @Test
    fun stickyModifiersApplyToNextKeyAndNotifyListener() {
        val connection = requestConnection()
        writes.clear()

        configure(ctrlPending = true)
        connection.commitText("c", 1)
        assertEquals(listOf("\u0003"), writes)
        assertEquals(1, ctrlConsumedEvents)
        assertEquals(0, altConsumedEvents)
        connection.commitText("c", 1)
        assertEquals(listOf("\u0003", "c"), writes)
        assertEquals(1, ctrlConsumedEvents)

        configure(altPending = true)
        connection.commitText("x", 1)
        assertEquals("\u001bx", writes.last())
        assertEquals(1, ctrlConsumedEvents)
        assertEquals(1, altConsumedEvents)

        configure(ctrlPending = true, altPending = true)
        connection.commitText("a", 1)
        assertEquals("\u001b\u0001", writes.last())
        assertEquals(2, ctrlConsumedEvents)
        assertEquals(2, altConsumedEvents)

        configure(ctrlPending = true)
        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
        assertEquals("\u0017", writes.last())
        assertEquals(3, ctrlConsumedEvents)
        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
        assertEquals("\u007f", writes.last())
        assertEquals(3, ctrlConsumedEvents)

        configure(ctrlPending = true)
        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals("\u001b[1;5D", writes.last())
        assertEquals(4, ctrlConsumedEvents)
    }
}
