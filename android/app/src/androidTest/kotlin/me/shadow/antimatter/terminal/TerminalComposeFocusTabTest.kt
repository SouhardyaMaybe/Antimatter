package me.shadow.antimatter.terminal

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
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

/**
 * Keyboard-input-mode coverage for the Compose-focused Tab path.
 *
 * Clickable Compose controls are focusable only outside touch mode. The v2 rule
 * with InputMode.Keyboard sets the input mode before the Activity and content
 * start, so the clickable TAB control is focusable without manual touch-mode
 * timing changes mid-test.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class TerminalComposeFocusTabTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>(
        ComposeUiTestConfig(inputMode = InputMode.Keyboard),
    )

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
    fun composeFocusedControlTabDoesNotMoveFocusAndWritesOnce() {
        val inputView = waitForFocusedInputView()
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
    }

    private fun assertWritesSingleTab() {
        val writes = synchronized(backend.writes) { backend.writes.toList() }
        assertEquals(listOf(sessionId to "\t"), writes)
        assertEquals(0x09, writes.single().second.toByteArray().single().toInt())
    }

    private fun waitForFocusedInputView(): TerminalInputView {
        val decorView = composeRule.activity.window.decorView
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            var focused = false
            instrumentation.runOnMainSync {
                focused = findInputView(decorView)?.hasFocus() == true
            }
            focused
        }
        var found: TerminalInputView? = null
        instrumentation.runOnMainSync {
            found = findInputView(decorView)
        }
        return found ?: error("TerminalInputView was not found")
    }

    private fun findInputView(view: View): TerminalInputView? =
        findInputViews(view).firstOrNull()

    private fun findInputViews(
        view: View,
        result: MutableList<TerminalInputView> = mutableListOf(),
    ): List<TerminalInputView> {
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
