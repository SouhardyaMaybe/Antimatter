package me.shadow.antimatter.terminal

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuData
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeWithVelocity
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import me.shadow.antimatter.ui.theme.AntimatterTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalGestureActionsTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var backend: RecordingTerminalBackend
    private var sessionId = -1L

    @After
    fun tearDown() {
        TerminalRepository.resetTestHooks()
    }

    @Test
    fun dragDownScrollsBackAndTypingReturnsToLive() {
        launchTerminal(lines = listOf("drag-ready", "second-line"), scrollbackLen = 100)
        waitForText("drag-ready")

        composeRule.onNodeWithTag("terminal_viewport").performTouchInput {
            val lineHeight = with(this) { (FONT_SIZE_SP * LINE_HEIGHT_RATIO).sp.toPx() }
            val slop = viewConfiguration.touchSlop
            val startX = centerX
            val startY = height * 0.2f
            val totalDy = lineHeight * 6f + slop + 2f
            down(Offset(startX, startY))
            for (step in 1..8) {
                moveTo(
                    Offset(startX, startY + totalDy * step / 8f),
                    delayMillis = 20,
                )
            }
            moveTo(Offset(startX, startY + totalDy), delayMillis = 150)
            moveTo(Offset(startX, startY + totalDy), delayMillis = 100)
            up()
        }

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            synchronized(backend.scrolls) { backend.scrolls.lastOrNull()?.second } == 6
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Scrollback -6 (100 lines)")
                .fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithText("TAB").performClick()
        composeRule.waitForIdle()

        composeRule.waitUntil(timeoutMillis = 5_000L) {
            val scrolls = synchronized(backend.scrolls) { backend.scrolls.toList() }
            scrolls.lastOrNull() == (sessionId to 0)
        }
        val writes = synchronized(backend.writes) { backend.writes.toList() }
        assertEquals(listOf(sessionId to "\t"), writes)
        assertEquals(0, backend.snapshot(sessionId)?.scrollbackOffset)
    }

    @Test
    fun flingContinuesScrollbackThenStops() {
        launchTerminal(lines = listOf("fling-ready"), scrollbackLen = 200)
        waitForText("fling-ready")

        composeRule.onNodeWithTag("terminal_viewport").performTouchInput {
            val lineHeight = with(this) { (FONT_SIZE_SP * LINE_HEIGHT_RATIO).sp.toPx() }
            val start = Offset(centerX, height * 0.2f)
            val end = Offset(centerX, start.y + lineHeight * 3f)
            swipeWithVelocity(
                start = start,
                end = end,
                endVelocity = lineHeight * 60f,
            )
        }

        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(1_500L)
        composeRule.waitForIdle()
        val scrollsAfterFling = synchronized(backend.scrolls) { backend.scrolls.toList() }
        assertTrue(scrollsAfterFling.isNotEmpty())
        val maxOffset = scrollsAfterFling.maxOf { it.second }
        assertTrue("expected fling to continue past drag, max=$maxOffset", maxOffset >= 8)

        composeRule.mainClock.advanceTimeBy(500L)
        composeRule.waitForIdle()
        val scrollsAfterSettle = synchronized(backend.scrolls) { backend.scrolls.toList() }
        assertEquals(scrollsAfterFling.size, scrollsAfterSettle.size)
    }

    @Test
    fun tappingUrlShowsFullAddressAndOpensOnlyAfterConfirm() {
        val url = "https://example.com/full/path?q=1&x=2"
        val line = "visit $url now"
        val opened = mutableListOf<String>()
        val attemptContexts = mutableListOf<Context>()
        launchTerminal(
            lines = listOf(line),
            urlOpener = { context, target ->
                attemptContexts.add(context)
                opened.add(target)
                true
            },
        )
        waitForText(line)
        val urlStart = line.indexOf("https://")

        tapUrlCharacter(urlStart + 5)

        waitForUrlDialog(url)
        assertTrue(opened.isEmpty())
        composeRule.onNodeWithTag("url_dialog_address").assertTextEquals(url)

        composeRule.onNodeWithTag("url_dialog_cancel").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("url_dialog_address").assertDoesNotExist()
        assertTrue(opened.isEmpty())
        assertTrue(attemptContexts.isEmpty())

        tapUrlCharacter(urlStart + 8)
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("url_dialog_open").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Open link?").assertIsDisplayed()
        composeRule.onNodeWithTag("url_dialog_open").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("url_dialog_address").assertDoesNotExist()
        assertEquals(listOf(url), opened)
        assertEquals(1, attemptContexts.size)
    }

    @Test
    fun trailingPunctuationIsTrimmedAndFailedOpenClosesDialog() {
        val line = "see (https://example.org/doc)."
        val attempted = mutableListOf<String>()
        launchTerminal(
            lines = listOf(line),
            urlOpener = { _, target ->
                attempted.add(target)
                false
            },
        )
        waitForText(line)
        val urlStart = line.indexOf("https://")

        tapUrlCharacter(urlStart + 4)
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("url_dialog_address").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("url_dialog_address")
            .assertTextEquals("https://example.org/doc")
        composeRule.onNodeWithTag("url_dialog_open").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("url_dialog_address").assertDoesNotExist()
        assertEquals(listOf("https://example.org/doc"), attempted)
    }

    @Test
    fun longPressOnUrlStartsSelectionWithoutOpeningDialog() {
        val line = "alpha https://example.com/longpress beta"
        val opened = mutableListOf<String>()
        launchTerminal(
            lines = listOf(line),
            urlOpener = { _, target ->
                opened.add(target)
                true
            },
        )
        waitForText(line)
        val urlStart = line.indexOf("https://")

        composeRule.onNodeWithTag("terminal_viewport").performTouchInput {
            val charWidth = with(this) { FONT_SIZE_SP.sp.toPx() } * CHAR_WIDTH_RATIO
            val lineHeight = with(this) { (FONT_SIZE_SP * LINE_HEIGHT_RATIO).sp.toPx() }
            longClick(
                Offset(charWidth * (urlStart + 4.5f), lineHeight * 0.5f),
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("url_dialog_address").assertDoesNotExist()
        assertTrue(opened.isEmpty())
    }

    @Test
    fun shareSelectedTextFromContextMenuUsesSelectedText() {
        val line = "alpha sharetoken beta"
        val shared = mutableListOf<String>()
        launchTerminal(
            lines = listOf(line),
            textSharer = { _, text ->
                shared.add(text)
                true
            },
            useTestTextMenu = true,
        )
        waitForText(line)
        val tokenStart = line.indexOf("sharetoken")

        composeRule.onNodeWithTag("terminal_viewport").performTouchInput {
            val charWidth = with(this) { FONT_SIZE_SP.sp.toPx() } * CHAR_WIDTH_RATIO
            val lineHeight = with(this) { (FONT_SIZE_SP * LINE_HEIGHT_RATIO).sp.toPx() }
            longClick(
                Offset(charWidth * (tokenStart + 4.5f), lineHeight * 0.5f),
            )
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Share").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Share").performClick()
        composeRule.waitForIdle()

        assertTrue(shared.isNotEmpty())
        assertTrue(shared.single().contains("sharetoken"))
    }

    @Test
    fun pinchDoesNotScrollOrOpenUrl() {
        val line = "https://example.com/pinch"
        launchTerminal(lines = listOf(line), scrollbackLen = 50)
        waitForText(line)

        composeRule.onNodeWithTag("terminal_viewport").performTouchInput {
            pinch(
                start0 = Offset(centerX - 40f, height * 0.5f),
                end0 = Offset(centerX - 80f, height * 0.5f),
                start1 = Offset(centerX + 40f, height * 0.5f),
                end1 = Offset(centerX + 80f, height * 0.5f),
                durationMillis = 200L,
            )
        }
        composeRule.waitForIdle()
        assertTrue(synchronized(backend.scrolls) { backend.scrolls.isEmpty() })
        composeRule.onNodeWithTag("url_dialog_address").assertDoesNotExist()
    }

    private fun launchTerminal(
        lines: List<String>? = null,
        scrollbackLen: Int = 0,
        urlOpener: ((Context, String) -> Boolean)? = null,
        textSharer: ((Context, String) -> Boolean)? = null,
        useTestTextMenu: Boolean = false,
    ) {
        backend = RecordingTerminalBackend(lines, scrollbackLen)
        TerminalRepository.installTestHooks(backend, NoopTerminalServiceGateway())
        assertTrue(TerminalRepository.newTab(composeRule.activity))
        sessionId = TerminalRepository.state.value.tabs.single().sessionId
        composeRule.setContent {
            AntimatterTheme {
                if (useTestTextMenu) {
                    val menuProvider = remember { TestTextContextMenuProvider() }
                    CompositionLocalProvider(
                        LocalTextContextMenuToolbarProvider provides menuProvider,
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            TerminalScreen(
                                onExit = {},
                                modifier = Modifier.fillMaxSize(),
                                urlOpener = urlOpener,
                                textSharer = textSharer,
                            )
                            TestTextContextMenuOverlay(menuProvider)
                        }
                    }
                } else {
                    TerminalScreen(
                        onExit = {},
                        modifier = Modifier.fillMaxSize(),
                        urlOpener = urlOpener,
                        textSharer = textSharer,
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun waitForText(text: String) {
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun tapUrlCharacter(charIndex: Int) {
        composeRule.onNodeWithTag("terminal_viewport").performTouchInput {
            val charWidth = with(this) { FONT_SIZE_SP.sp.toPx() } * CHAR_WIDTH_RATIO
            val lineHeight = with(this) { (FONT_SIZE_SP * LINE_HEIGHT_RATIO).sp.toPx() }
            click(
                Offset(charWidth * (charIndex + 0.5f), lineHeight * 0.5f),
            )
        }
        composeRule.waitForIdle()
    }

    private fun waitForUrlDialog(url: String) {
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithTag("url_dialog_address").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("url_dialog_address").assertTextEquals(url)
    }

    private class TestTextContextMenuProvider : TextContextMenuProvider {
        var shownData by mutableStateOf<TextContextMenuData?>(null)
            private set
        var session by mutableStateOf<TextContextMenuSession?>(null)
            private set

        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            val done = CompletableDeferred<Unit>()
            val activeSession = object : TextContextMenuSession {
                override fun close() {
                    done.complete(Unit)
                }
            }
            session = activeSession
            shownData = dataProvider.data()
            try {
                done.await()
            } finally {
                if (session === activeSession) {
                    session = null
                    shownData = null
                }
            }
        }
    }

    @Composable
    private fun BoxScope.TestTextContextMenuOverlay(provider: TestTextContextMenuProvider) {
        val data = provider.shownData ?: return
        val session = provider.session ?: return
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .background(Color(0xFF202020)),
        ) {
            data.components.forEach { component ->
                if (component is TextContextMenuItem) {
                    TextButton(onClick = { component.onClick(session) }) {
                        Text(component.label)
                    }
                }
            }
        }
    }

    private companion object {
        const val FONT_SIZE_SP = 13f
        const val CHAR_WIDTH_RATIO = 0.6f
        const val LINE_HEIGHT_RATIO = 1.35f
    }
}
