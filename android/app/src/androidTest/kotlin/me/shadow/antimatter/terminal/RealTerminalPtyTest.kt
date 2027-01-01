package me.shadow.antimatter.terminal

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.shadow.antimatter.ui.theme.AntimatterTheme
import me.shadow.antimatter.uniffi.TerminalSnapshot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/**
 * End-to-end instrumented tests against the real Rust PTY backend and a real
 * x86_64 bash staged from the CI-built test-only bootstrap archive. These
 * replace fake-terminal assumptions for terminal behavior.
 */
@RunWith(AndroidJUnit4::class)
class RealTerminalPtyTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Before
    fun setUp() {
        RealPtyBootstrap.ensureInstalled()
        TerminalRepository.resetTestHooks()
    }

    @After
    fun tearDown() {
        runCatching { TerminalRepository.closeAll(context) }
        TerminalRepository.resetTestHooks()
    }

    @Test
    fun realBashCompletesRealFileAndCommand() {
        val unique = "antimatter${System.nanoTime()}.txt"
        val file = File(RealPtyBootstrap.HOME, unique)
        file.writeText("completion-test\n")
        try {
            val sessionId = createRealTab()
            waitForSnapshot(sessionId) { snapshot ->
                snapshotText(snapshot).contains("$")
            }
            write(sessionId, "cat antima\u0009\n")
            waitForSnapshot(sessionId, timeoutMs = 10_000) { snapshot ->
                snapshotText(snapshot).contains("completion-test")
            }
            write(sessionId, "readl\u0009\n")
            waitForSnapshot(sessionId, timeoutMs = 10_000) { snapshot ->
                snapshotText(snapshot).contains("missing operand")
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun realShellReceivesProductionEnvironmentAndPrefix() {
        val sessionId = createRealTab()
        write(sessionId, "printf 'ENVCHK:%s:%s:%s\\n' \"\$HOME\" \"\$PREFIX\" \"\$TERM\"\n")
        waitForSnapshot(sessionId) { snapshot ->
            snapshotText(snapshot).replace("\n", "").contains(
                "ENVCHK:${RealPtyBootstrap.HOME}:${RealPtyBootstrap.PREFIX}:xterm-256color",
            )
        }
    }

    @Test
    fun scrollbackRowsFitViewportWithoutMissingBottomLines() {
        var exited by mutableStateOf(false)
        composeRule.setContent {
            AntimatterTheme {
                TerminalScreen(onExit = { exited = true }, modifier = Modifier.fillMaxSize())
            }
        }
        val sessionId = createRealTab()
        waitForSnapshot(sessionId) { snapshotText(it).contains("$") }
        // Wait until the terminal screen has rendered the live shell and applied
        // its initial viewport resize before scrolling. A resize after scrolling
        // legitimately resets vt100's scrollback offset.
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodes(hasText("$", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        val initialViewport = composeRule.onNodeWithTag("terminal_viewport")
            .fetchSemanticsNode().boundsInRoot
        val lineHeightPx = (FONT_SIZE_SP * LINE_HEIGHT_RATIO) *
            context.resources.displayMetrics.scaledDensity
        val expectedViewportRows = (initialViewport.height / lineHeightPx).toInt().coerceIn(4, 200)
        composeRule.waitUntil(timeoutMillis = 10_000) {
            TerminalRepository.snapshot(sessionId)?.rows?.size == expectedViewportRows
        }
        composeRule.waitForIdle()
        write(
            sessionId,
            "clear; i=1; while [ \$i -le 80 ]; do echo \"LINE-\$i\"; i=\$((i+1)); done\n",
        )
        waitForSnapshot(sessionId, timeoutMs = 15_000) { snapshot ->
            snapshot.scrollbackLen >= 40 && snapshotText(snapshot).contains("LINE-80")
        }
        TerminalRepository.scroll(sessionId, 12)
        waitForSnapshot(sessionId) { snapshot ->
            snapshot.scrollbackOffset == 12 && snapshot.rows.any { row ->
                row.runs.joinToString("") { it.text }.contains("LINE-")
            }
        }
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodes(hasText("LINE-", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag("scrollback_indicator").assertExists()
        val snapshot = TerminalRepository.snapshot(sessionId)
        assertNotNull(snapshot)
        assertEquals(
            "Scrollback offset should stay at 12 while the scroll indicator is visible",
            12,
            snapshot!!.scrollbackOffset,
        )
        val viewport = composeRule.onNodeWithTag("terminal_viewport")
            .fetchSemanticsNode().boundsInRoot
        assertEquals(
            "Scrollback indicator must not resize the terminal viewport",
            initialViewport,
            viewport,
        )
        val expectedRows = snapshot.rows.map { row ->
            row.runs.joinToString("") { it.text }.trimEnd()
        }
        val lastNonEmpty = expectedRows.indexOfLast { it.isNotEmpty() }
        assertTrue("Expected non-empty terminal rows", lastNonEmpty >= 0)
        val lastText = expectedRows[lastNonEmpty]
        val nodes = composeRule
            .onAllNodes(hasText(lastText, substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes()
        assertTrue("Last visible row '$lastText' was not rendered", nodes.isNotEmpty())
        val rowBottom = nodes.maxOf { it.boundsInRoot.bottom }
        val rowTop = nodes.minOf { it.boundsInRoot.top }
        assertTrue(
            "Row '$lastText' clipped at viewport bottom: rowBottom=$rowBottom viewportBottom=${viewport.bottom}",
            rowBottom <= viewport.bottom + 1f,
        )
        assertTrue(
            "Row '$lastText' starts outside viewport: rowTop=$rowTop viewportTop=${viewport.top}",
            rowTop >= viewport.top - 1f,
        )
        val bottomGap = viewport.bottom - rowBottom
        assertTrue(
            "Excessive blank space below last row: gap=$bottomGap lineHeight=$lineHeightPx",
            bottomGap <= lineHeightPx * 2.5f,
        )
    }

    @Test
    fun tappingRealTerminalUrlShowsConfirmationDialog() {
        val url = "https://example.com/device-url"
        val line = "CHECK $url ok"
        var opened: String? = null
        composeRule.setContent {
            AntimatterTheme {
                TerminalScreen(
                    onExit = {},
                    modifier = Modifier.fillMaxSize(),
                    urlOpener = { _, target ->
                        opened = target
                        true
                    },
                )
            }
        }
        val sessionId = createRealTab()
        waitForSnapshot(sessionId) { snapshotText(it).contains("$") }
        // Draw the URL away from the first row so row-height drift is exercised.
        write(sessionId, "printf '\\033[2J\\033[13;1HCHECK https://example.com/device\\x2durl ok\\n'\n")
        waitForSnapshot(sessionId, timeoutMs = 10_000) { snapshot ->
            snapshotText(snapshot).contains(line)
        }
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(line, substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        val textNode = composeRule
            .onAllNodesWithText(line, substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().first()
        val viewport = composeRule.onNodeWithTag("terminal_viewport")
            .fetchSemanticsNode().boundsInRoot
        val textBounds = textNode.boundsInRoot
        val urlStart = line.indexOf("https://")
        val charWidth = textBounds.width / line.length.toFloat()
        val localX = (textBounds.left - viewport.left) + charWidth * (urlStart + 5)
        val localY = textBounds.center.y - viewport.top
        composeRule.onNodeWithTag("terminal_viewport").performTouchInput {
            click(Offset(localX, localY))
        }
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag("url_dialog_address").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("url_dialog_address").assertTextEquals(url)
        composeRule.onNodeWithTag("url_dialog_cancel").performClick()
        composeRule.waitForIdle()
        assertTrue(opened == null)
    }

    @Test
    fun defaultCellsAreBlackAndSelectionHighlightIsStrong() {
        composeRule.setContent {
            AntimatterTheme {
                TerminalScreen(onExit = {}, modifier = Modifier.fillMaxSize())
            }
        }
        val sessionId = createRealTab()
        waitForSnapshot(sessionId) { snapshotText(it).contains("$") }
        val line = "alpha selectme beta"
        write(sessionId, "printf '\\033[2J\\033[4;1Halpha select\\x6de beta\\n'\n")
        waitForSnapshot(sessionId, timeoutMs = 10_000) { snapshot ->
            snapshotText(snapshot).contains(line)
        }
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(line, substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }

        val snapshot = TerminalRepository.snapshot(sessionId)
        assertNotNull(snapshot)
        val defaultBackground = 0xFF000000.toInt()
        val wrongBackground = snapshot!!.rows
            .flatMap { row -> row.runs }
            .map { it.bg }
            .filter { it != defaultBackground }
        assertTrue(
            "Terminal default cell background is not black: ${wrongBackground.take(3).map { Integer.toHexString(it) }}",
            wrongBackground.isEmpty(),
        )

        val textNode = composeRule
            .onAllNodesWithText(line, substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().first()
        val viewport = composeRule.onNodeWithTag("terminal_viewport")
            .fetchSemanticsNode().boundsInRoot
        val bounds = textNode.boundsInRoot
        val charWidth = bounds.width / line.length.toFloat()
        val wordStart = line.indexOf("selectme")
        val localX = (bounds.left - viewport.left) + charWidth * (wordStart + 4f)
        val localY = (bounds.top - viewport.top) + (bounds.height / 2f)
        composeRule.onNodeWithTag("terminal_viewport").performTouchInput {
            longClick(Offset(localX, localY))
        }
        composeRule.waitForIdle()
        Thread.sleep(200)
        val after = composeRule.onNodeWithTag("terminal_viewport").captureToImage().toPixelMap()
        var highlighted = 0
        for (y in 0 until after.height) {
            for (x in 0 until after.width) {
                val pixel = after[x, y]
                if (abs(pixel.red - 0.42f) < 0.08f &&
                    abs(pixel.green - 0.29f) < 0.08f &&
                    abs(pixel.blue - 0.71f) < 0.08f
                ) {
                    highlighted += 1
                }
            }
        }
        assertTrue("Selection highlight is not visible (matching pixels=$highlighted)", highlighted > 30)
    }

    @Test
    fun exitingShellClosesTabAndReturnsToChatWhenLast() {
        var exited by mutableStateOf(false)
        composeRule.setContent {
            AntimatterTheme {
                TerminalScreen(onExit = { exited = true }, modifier = Modifier.fillMaxSize())
            }
        }
        val sessionId = createRealTab()
        waitForSnapshot(sessionId) { snapshotText(it).contains("$") }
        write(sessionId, "exit\n")
        composeRule.waitUntil(timeoutMillis = 10_000) { exited }
        assertTrue(TerminalRepository.state.value.tabs.isEmpty())
    }

    @Test
    fun sessionsDrawerHasNoKeyboardButton() {
        composeRule.setContent {
            AntimatterTheme {
                TerminalScreen(onExit = {}, modifier = Modifier.fillMaxSize())
            }
        }
        createRealTab()
        val menuNodes = composeRule.onAllNodesWithTag("terminal_menu").fetchSemanticsNodes()
        if (menuNodes.isNotEmpty()) {
            composeRule.onNodeWithTag("terminal_menu").performClick()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag("open_sessions").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sessions_drawer").assertExists()
        composeRule.onNodeWithTag("sessions_keyboard").assertDoesNotExist()
    }

    @Test
    fun headerShowsBackButtonAndSystemBackExits() {
        var exits = 0
        composeRule.setContent {
            AntimatterTheme {
                TerminalScreen(onExit = { exits += 1 }, modifier = Modifier.fillMaxSize())
            }
        }
        composeRule.onNodeWithTag("terminal_back").assertExists()
        composeRule.onNodeWithTag("terminal_back").performClick()
        composeRule.waitForIdle()
        assertEquals(1, exits)
        composeRule.runOnUiThread {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
        assertEquals(2, exits)
    }

    private fun createRealTab(): Long {
        assertTrue(TerminalRepository.newTab(context))
        return TerminalRepository.state.value.tabs.last().sessionId
    }

    private fun write(sessionId: Long, data: String) {
        TerminalRepository.write(sessionId, data)
    }

    private fun waitForSnapshot(
        sessionId: Long,
        timeoutMs: Long = 10_000,
        predicate: (TerminalSnapshot) -> Boolean,
    ): TerminalSnapshot {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: TerminalSnapshot? = null
        while (System.currentTimeMillis() < deadline) {
            val snapshot = TerminalRepository.snapshot(sessionId)
            if (snapshot != null) {
                last = snapshot
                if (predicate(snapshot)) return snapshot
            }
            Thread.sleep(50)
        }
        throw AssertionError(
            "Timed out waiting for real PTY snapshot; last=${last?.let { snapshotText(it) }}",
        )
    }

    private fun snapshotText(snapshot: TerminalSnapshot): String =
        snapshot.rows.joinToString("\n") { row ->
            row.runs.joinToString("") { it.text }
        }.trimEnd()

    private companion object {
        const val FONT_SIZE_SP = 13f
        const val LINE_HEIGHT_RATIO = 1.35f
    }
}
