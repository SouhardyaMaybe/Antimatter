package me.shadow.antimatter.terminal

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.shadow.antimatter.ui.theme.AntimatterTheme
import me.shadow.antimatter.uniffi.TerminalRow
import me.shadow.antimatter.uniffi.TerminalRun
import me.shadow.antimatter.uniffi.TerminalSnapshot
import me.shadow.antimatter.uniffi.TerminalStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalTabTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var backend: RecordingBackend
    private var sessionId = -1L

    @Before
    fun setUp() {
        backend = RecordingBackend()
        TerminalRepository.installTestHooks(backend, NoopGateway())
        assertTrue(TerminalRepository.newTab(composeRule.activity))
        sessionId = TerminalRepository.state.value.tabs.single().sessionId
        composeRule.setContent {
            AntimatterTheme {
                TerminalScreen(
                    onExit = {},
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        composeRule.waitForIdle()
    }

    @After
    fun tearDown() {
        TerminalRepository.resetTestHooks()
    }

    @Test
    fun onScreenTabButtonWritesSingleTabByteAndKeepsInputFocus() {
        val inputView = waitForFocusedInputView()
        composeRule.onNodeWithText("TAB").performClick()
        composeRule.waitForIdle()

        assertWritesSingleTab()
        assertTrue(onMain { inputView.hasFocus() })
        composeRule.onNodeWithText("TAB").assertIsNotFocused()
    }

    @Test
    fun preImeTabOnFocusedInputWritesOnceAndKeepsFocus() {
        val inputView = waitForFocusedInputView()
        val decor = composeRule.activity.window.decorView
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)
        val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB)
        val handled = onMain {
            listOf(
                decor.dispatchKeyEventPreIme(down),
                decor.dispatchKeyEventPreIme(up),
            )
        }

        assertEquals(listOf(true, true), handled)
        assertWritesSingleTab()
        assertTrue(onMain { inputView.hasFocus() })
        composeRule.onNodeWithText("TAB").assertIsNotFocused()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun composeFocusedControlTabDoesNotMoveFocusAndWritesOnce() {
        val inputView = waitForFocusedInputView()
        // Clickable Compose controls use Focusability.SystemDefined, which only
        // accepts focus outside touch mode (e.g. hardware keyboard input).
        instrumentation.setInTouchMode(false)
        try {
            onMain { inputView.clearFocus() }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                composeRule.onNodeWithText("TAB").requestFocus()
                composeRule.onNodeWithText("TAB").fetchSemanticsNode()
                    .config.getOrNull(SemanticsProperties.Focused) == true
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("TAB").assertIsFocused()
            assertTrue(onMain { !inputView.hasFocus() })

            composeRule.onNodeWithText("TAB").performKeyInput {
                pressKey(Key.Tab)
            }
            composeRule.waitForIdle()

            assertWritesSingleTab()
            composeRule.onNodeWithText("TAB").assertIsFocused()
            assertTrue(onMain { !inputView.hasFocus() })
        } finally {
            instrumentation.setInTouchMode(true)
        }
    }

    private fun assertWritesSingleTab() {
        val writes = synchronized(backend.writes) { backend.writes.toList() }
        assertEquals(listOf(sessionId to "\t"), writes)
        assertEquals(0x09, writes.single().second.toByteArray().single().toInt())
    }

    private fun waitForFocusedInputView(): TerminalInputView {
        val decorView = composeRule.activity.window.decorView
        try {
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                var focused = false
                instrumentation.runOnMainSync {
                    focused = findInputView(decorView)?.hasFocus() == true
                }
                focused
            }
        } catch (error: Throwable) {
            val details = onMain {
                val views = findInputViews(decorView)
                val input = views.firstOrNull()
                buildString {
                    append("TerminalInputView did not gain focus; matches=")
                    append(views.size)
                    if (input != null) {
                        append(", attached=")
                        append(input.isAttachedToWindow)
                        append(", focus=")
                        append(input.hasFocus())
                        append(", focusable=")
                        append(input.isFocusable)
                        append(", focusableInTouchMode=")
                        append(input.isFocusableInTouchMode)
                        append(", visibility=")
                        append(input.visibility)
                        append(", laidOut=")
                        append(input.isLaidOut)
                        append(", size=")
                        append(input.width)
                        append('x')
                        append(input.height)
                        append(", parentExamined=")
                        append(input.parent != null)
                    }
                    val rootFocus = decorView.findFocus()
                    append(", decorFocus=")
                    append(rootFocus?.javaClass?.simpleName)
                    append(", decorHasFocus=")
                    append(decorView.hasFocus())
                }
            }
            throw AssertionError(details).also { it.initCause(error) }
        }
        var found: TerminalInputView? = null
        instrumentation.runOnMainSync {
            found = findInputView(decorView)
        }
        return found ?: error("TerminalInputView was not found")
    }

    private fun findInputView(view: View): TerminalInputView? =
        findInputViews(view).firstOrNull()

    private fun findInputViews(view: View, result: MutableList<TerminalInputView> = mutableListOf()): List<TerminalInputView> {
        if (view is TerminalInputView) result.add(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findInputViews(view.getChildAt(index), result)
            }
        }
        return result
    }

    private fun <T> onMain(block: () -> T): T {
        var result: T? = null
        instrumentation.runOnMainSync {
            result = block()
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private class NoopGateway : TerminalServiceGateway {
        override fun update(context: Context, sessionCount: Int) = Unit
        override fun stop(context: Context) = Unit
    }

    private class RecordingBackend : TerminalBackend {
        private var nextId = 1L
        val writes = mutableListOf<Pair<Long, String>>()
        private val snapshots = mutableMapOf<Long, TerminalSnapshot>()

        @Synchronized
        override fun createSession(rows: Int, cols: Int, cwd: String?): Long {
            val id = nextId++
            snapshots[id] = fakeSnapshot()
            return id
        }

        override fun closeSession(sessionId: Long): Boolean = true

        override fun write(sessionId: Long, data: String) {
            synchronized(writes) { writes.add(sessionId to data) }
        }

        override fun resize(sessionId: Long, rows: Int, cols: Int) = Unit

        override fun scroll(sessionId: Long, offset: Int) = Unit

        override fun status(sessionId: Long): TerminalStatus =
            TerminalStatus(
                revision = 1L,
                exited = false,
                exitStatus = "",
                scrollbackLen = 0,
                scrollbackOffset = 0,
            )

        @Synchronized
        override fun snapshot(sessionId: Long): TerminalSnapshot? = snapshots[sessionId]

        private fun fakeSnapshot(): TerminalSnapshot {
            val foreground = 0xFFE0E0E0.toInt()
            val background = 0xFF000000.toInt()
            val rows = ArrayList<TerminalRow>(24)
            rows.add(TerminalRow(listOf(TerminalRun("user@antimatter:~$ ", foreground, background, 0))))
            while (rows.size < 24) {
                rows.add(TerminalRow(emptyList()))
            }
            return TerminalSnapshot(
                rows = rows,
                cols = 80,
                rowCount = 24,
                cursorRow = 0,
                cursorCol = 20,
                cursorVisible = true,
                alternateScreen = false,
                scrollbackLen = 0,
                scrollbackOffset = 0,
                applicationCursor = false,
                bracketedPaste = false,
                revision = 1L,
                exited = false,
                exitStatus = "",
            )
        }
    }
}
