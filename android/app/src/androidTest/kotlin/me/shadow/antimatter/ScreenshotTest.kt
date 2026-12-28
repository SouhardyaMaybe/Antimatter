package me.shadow.antimatter

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.shadow.antimatter.terminal.TerminalBackend
import me.shadow.antimatter.terminal.TerminalRepository
import me.shadow.antimatter.terminal.TerminalScreen
import me.shadow.antimatter.terminal.TerminalServiceGateway
import me.shadow.antimatter.ui.AppShell
import me.shadow.antimatter.ui.InstallState
import me.shadow.antimatter.ui.theme.AntimatterTheme
import me.shadow.antimatter.uniffi.TerminalRow
import me.shadow.antimatter.uniffi.TerminalRun
import me.shadow.antimatter.uniffi.TerminalSnapshot
import me.shadow.antimatter.uniffi.TerminalStatus
import me.shadow.antimatter.workspace.ProjectTransfer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Drives the real app shell and terminal screen on the emulator and saves
 * screenshots to a public device directory that CI pulls into an artifact.
 * Terminal sessions use a test-only fake backend because the bundled userland
 * (and Rust PTY) is arm64-only while the CI emulator is x86_64.
 */
@RunWith(AndroidJUnit4::class)
class ScreenshotTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var demoProject: File? = null

    @Before
    fun setUp() {
        TerminalRepository.installTestHooks(ScreenshotTerminalBackend(), ScreenshotGateway())
        runShell("mkdir -p $REMOTE_SCREENSHOT_DIR")
    }

    @After
    fun tearDown() {
        TerminalRepository.resetTestHooks()
        demoProject?.deleteRecursively()
    }

    @Test
    fun captureEveryScreen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val project = ProjectTransfer.createProject("demo-project")
        demoProject = project

        composeRule.activityRule.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
        }
        composeRule.setContent {
            AntimatterTheme {
                var showTerminal by remember { mutableStateOf(false) }
                if (showTerminal) {
                    TerminalScreen(
                        onExit = { showTerminal = false },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    AppShell(
                        installState = InstallState.Installed(TEST_USERLAND_HASH, false),
                        onRetry = {},
                        onOpenTerminal = { showTerminal = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // 1. Chat opens as the empty state with a disabled composer.
        composeRule.onNodeWithTag("chat_input").assertIsDisplayed()
        capture("01-chat.png")

        // 2. Left navigation drawer.
        composeRule.onNodeWithTag("nav_menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_conversations").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_projects").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_terminal").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_settings").assertIsDisplayed()
        capture("02-left-drawer.png")

        // 3. Projects with a real project card and contained action buttons.
        composeRule.onNodeWithTag("drawer_projects").performClick()
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText(project.name).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("project_name_input").assertIsDisplayed()
        capture("03-projects.png")

        // 4. Settings and 5. Settings > About (version + userland hash).
        composeRule.onNodeWithTag("nav_menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("open_about").assertIsDisplayed()
        capture("04-settings.png")

        composeRule.onNodeWithTag("open_about").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("about_version").assertIsDisplayed()
        composeRule.onNodeWithTag("about_userland_hash").assertIsDisplayed()
        capture("05-about.png")

        // 6. Terminal empty state, then a populated terminal using an injected
        // snapshot (arm64-only PTY cannot run on this emulator).
        composeRule.onNodeWithTag("top_terminal").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("terminal_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("empty_new_session").assertIsDisplayed()
        capture("06-terminal-empty.png")

        assertTrue(TerminalRepository.newTab(context))
        assertTrue(
            TerminalRepository.newTab(
                context,
                cwd = project.absolutePath,
                titleHint = project.name,
            ),
        )
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("xterm-256color").fetchSemanticsNodes().isNotEmpty()
        }
        capture("07-terminal.png")

        // 8. Right-hand sessions drawer with per-row Rename/Close controls.
        composeRule.onNodeWithTag("open_sessions").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sessions_drawer").assertIsDisplayed()
        capture("08-sessions-drawer.png")
    }

    private fun capture(name: String) {
        composeRule.waitForIdle()
        // Give SurfaceFlinger time to present the settled frame before capture.
        Thread.sleep(300L)
        runShell("screencap -p $REMOTE_SCREENSHOT_DIR/$name")
    }

    private fun runShell(command: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val descriptor = instrumentation.uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
            input.readBytes()
        }
    }

    private class ScreenshotGateway : TerminalServiceGateway {
        override fun update(context: Context, sessionCount: Int) = Unit
        override fun stop(context: Context) = Unit
    }

    private class ScreenshotTerminalBackend : TerminalBackend {
        private var nextId = 1L

        @Synchronized
        override fun createSession(rows: Int, cols: Int, cwd: String?): Long = nextId++

        override fun closeSession(sessionId: Long): Boolean = true

        override fun write(sessionId: Long, data: String) = Unit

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

        override fun snapshot(sessionId: Long): TerminalSnapshot {
            val foreground = 0xFFE0E0E0.toInt()
            val background = 0xFF000000.toInt()
            val lines = listOf(
                "Welcome to Antimatter",
                "",
                "user@antimatter:~\$ echo \$TERM",
                "xterm-256color",
                "\$ ls",
                "docs  projects  tmp",
                "\$ echo \"ready\"",
                "ready",
            )
            val rows = ArrayList<TerminalRow>(24)
            for (line in lines) {
                rows.add(
                    TerminalRow(
                        listOf(TerminalRun(line, foreground, background, 0)),
                    ),
                )
            }
            rows.add(
                TerminalRow(
                    listOf(
                        TerminalRun("user@antimatter:\$ ", foreground, background, 0),
                        TerminalRun(" ", foreground, background, 16),
                    ),
                ),
            )
            while (rows.size < 24) {
                rows.add(TerminalRow(emptyList()))
            }
            return TerminalSnapshot(
                rows = rows,
                cols = 80,
                rowCount = 24,
                cursorRow = 8,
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

    companion object {
        private const val REMOTE_SCREENSHOT_DIR = "/sdcard/antimatter-screenshots"
        private const val TEST_USERLAND_HASH =
            "6c1d74ab47d63e297c338a20b1020b8cb1262a80814312422fb0dd83aba6bc83"
    }
}
