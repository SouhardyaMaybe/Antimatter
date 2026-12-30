package me.shadow.antimatter.terminal

import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.shadow.antimatter.ui.theme.AntimatterTheme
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
    private lateinit var backend: RecordingTerminalBackend
    private var sessionId = -1L

    @Before
    fun setUp() {
        backend = RecordingTerminalBackend()
        TerminalRepository.installTestHooks(backend, NoopTerminalServiceGateway())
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
}
