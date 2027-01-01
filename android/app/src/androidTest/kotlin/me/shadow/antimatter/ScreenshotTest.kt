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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performTextReplacement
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
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Drives the real app shell, projects, file explorer/editor and terminal
 * screen on the emulator and saves screenshots to a public device directory
 * that CI pulls into an artifact. Terminal sessions use a test-only fake
 * backend so the screenshot pass stays deterministic; real PTY behavior is
 * covered separately by [me.shadow.antimatter.terminal.RealTerminalPtyTest].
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
        demoProject?.let { project ->
            runCatching { ProjectTransfer.deleteProject(project) }
            runCatching { project.deleteRecursively() }
        }
    }

    @Test
    fun captureEveryScreen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val project = ProjectTransfer.createProject("demo-project")
        demoProject = project
        assertTrue(ProjectTransfer.createEntry(project, "", "src", directory = true).isDirectory)
        assertTrue(
            ProjectTransfer.createEntry(project, "src", "main.kt", directory = false).isFile,
        )
        ProjectTransfer.writeTextFile(
            File(project, "src/main.kt"),
            "fun main() {\n    println(\"hello\")\n}\n",
        )
        ProjectTransfer.writeTextFile(
            File(project, "README.md"),
            "# Demo project\n\nSample notes for Antimatter.\n",
        )
        ProjectTransfer.writeTextFile(File(project, "notes.txt"), "buy milk\n")
        val projectName = project.name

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

        // 1. Chat opens as the empty state without a non-working composer.
        composeRule.onNodeWithText("No conversations yet").assertIsDisplayed()
        capture("01-chat.png")

        // 2. Left navigation drawer.
        composeRule.onNodeWithTag("nav_menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_recents").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_view_all").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_projects").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_settings").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_new_chat").assertIsDisplayed()
        capture("02-drawer.png")

        // 3. Recents / View all.
        composeRule.onNodeWithTag("drawer_view_all").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_back").assertIsDisplayed()
        composeRule.onNodeWithText("No conversations").assertIsDisplayed()
        capture("03-recents.png")
        composeRule.onNodeWithTag("nav_back").performClick()
        composeRule.waitForIdle()

        // 4. Projects list with a clean row and overflow menus.
        composeRule.onNodeWithTag("nav_menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_projects").performClick()
        composeRule.waitForIdle()
        waitForTag("project_row_$projectName")
        capture("04-projects.png")

        composeRule.onNodeWithTag("project_menu_$projectName").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("project_action_rename").assertIsDisplayed()
        capture("05-project-menu.png")
        composeRule.onNodeWithTag("project_action_rename").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rename_project_input").assertIsDisplayed()
        capture("06-project-rename.png")
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("project_menu_$projectName").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("project_action_delete").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("delete_project_confirm_button").assertIsDisplayed()
        capture("07-project-delete-confirm.png")
        composeRule.onNodeWithTag("delete_project_cancel").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("projects_new_project").assertIsDisplayed()
        composeRule.onNodeWithTag("projects_import").assertIsDisplayed()
        composeRule.onNodeWithTag("projects_open_terminal").assertIsDisplayed()
        capture("08-projects-menu.png")
        composeRule.onNodeWithTag("projects_new_project").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("project_name_input").assertIsDisplayed()
        capture("09-new-project.png")
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()

        // 5. File explorer, menus and dialogs.
        composeRule.onNodeWithTag("project_row_$projectName").performClick()
        composeRule.waitForIdle()
        waitForTag("explorer_entry_README.md")
        composeRule.onNodeWithTag("explorer_entry_src").assertIsDisplayed()
        capture("10-explorer.png")

        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("explorer_new_file").assertIsDisplayed()
        composeRule.onNodeWithTag("explorer_new_folder").assertIsDisplayed()
        composeRule.onNodeWithTag("explorer_open_terminal").assertIsDisplayed()
        capture("11-explorer-menu.png")
        composeRule.onNodeWithTag("explorer_new_file").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("create_file_input").assertIsDisplayed()
        capture("12-new-file-dialog.png")
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("explorer_new_folder").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("create_folder_input").assertIsDisplayed()
        capture("13-new-folder-dialog.png")
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("entry_menu_README.md").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("entry_action_rename").assertIsDisplayed()
        composeRule.onNodeWithTag("entry_action_move").assertIsDisplayed()
        composeRule.onNodeWithTag("entry_action_share").assertIsDisplayed()
        composeRule.onNodeWithTag("entry_action_delete").assertIsDisplayed()
        capture("14-file-menu.png")
        composeRule.onNodeWithTag("entry_action_rename").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rename_entry_input").assertIsDisplayed()
        capture("15-rename-file-dialog.png")
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("entry_menu_README.md").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("entry_action_move").performClick()
        composeRule.waitForIdle()
        waitForTag("move_target_src")
        composeRule.onNodeWithTag("move_target_root").assertIsDisplayed()
        capture("16-move-file-dialog.png")
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("entry_menu_README.md").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("entry_action_delete").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("delete_entry_confirm_button").assertIsDisplayed()
        capture("17-delete-file-confirm.png")
        composeRule.onNodeWithTag("delete_entry_cancel").performClick()
        composeRule.waitForIdle()

        // 6. Text editor with Save/Share menu and unsaved-changes dialog.
        composeRule.onNodeWithTag("explorer_entry_README.md").performClick()
        composeRule.waitForIdle()
        waitForTag("editor_text")
        composeRule.onNodeWithTag("editor_text").assertTextContains("Demo project", substring = true)
        capture("18-editor.png")
        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_save").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_share").assertIsDisplayed()
        capture("19-editor-menu.png")
        composeRule.onNodeWithTag("editor_save").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_text").performTextReplacement("# Demo project\n\nEdited.\n")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_status").assertTextContains("Unsaved", substring = true)
        composeRule.onNodeWithTag("editor_back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_discard").assertIsDisplayed()
        capture("20-editor-discard.png")
        composeRule.onNodeWithTag("editor_discard").performClick()
        composeRule.waitForIdle()
        waitForTag("explorer_entry_README.md")
        composeRule.onNodeWithTag("explorer_back").performClick()
        composeRule.waitForIdle()
        waitForTag("project_row_$projectName")

        // 7. Settings and About.
        composeRule.onNodeWithTag("nav_menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("open_about").assertIsDisplayed()
        capture("21-settings.png")
        composeRule.onNodeWithTag("open_about").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("about_version").assertIsDisplayed()
        composeRule.onNodeWithTag("about_userland_hash").assertIsDisplayed()
        capture("22-about.png")
        composeRule.onNodeWithTag("nav_back").performClick()
        composeRule.waitForIdle()

        // 8. Terminal screens (empty, live, sessions drawer/menu, rename).
        composeRule.onNodeWithTag("nav_menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_projects").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("projects_open_terminal").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("terminal_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("empty_new_session").assertIsDisplayed()
        capture("23-terminal-empty.png")

        assertTrue(
            TerminalRepository.newTab(
                context,
                cwd = project.absolutePath,
                titleHint = project.name,
            ),
        )
        assertTrue(TerminalRepository.newTab(context))
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("xterm-256color").fetchSemanticsNodes().isNotEmpty()
        }
        capture("24-terminal.png")

        composeRule.onNodeWithTag("terminal_menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("open_sessions").assertIsDisplayed()
        capture("25-terminal-menu.png")
        composeRule.onNodeWithTag("open_sessions").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sessions_drawer").assertIsDisplayed()
        capture("26-sessions-drawer.png")

        val activeId = TerminalRepository.state.value.activeId
        assertTrue(activeId != null)
        composeRule.onNodeWithTag("session_menu_$activeId").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("session_rename").assertIsDisplayed()
        capture("27-session-menu.png")
        composeRule.onNodeWithTag("session_rename").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rename_input").assertIsDisplayed()
        capture("28-session-rename.png")
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("sessions_close").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("terminal_back").assertIsDisplayed()
    }

    @Test
    fun captureTerminalScrollback() {
        launchDirectTerminal()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(TerminalRepository.newTab(context))
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("xterm-256color", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        val sessionId = TerminalRepository.state.value.activeId
        assertTrue(sessionId != null)
        TerminalRepository.scroll(sessionId!!, 24)
        waitForTag("scrollback_indicator")
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Scrollback -24", substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        capture("29-terminal-scrollback.png")
    }

    @Test
    fun captureTerminalSelection() {
        launchDirectTerminal()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(TerminalRepository.newTab(context))
        val line = "alpha selectme beta"
        waitForText(line)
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
        capture("30-terminal-selection.png")
    }

    @Test
    fun captureTerminalUrlDialog() {
        launchDirectTerminal()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(TerminalRepository.newTab(context))
        val line = "check https://example.com/status"
        waitForText(line)
        val textNode = composeRule
            .onAllNodesWithText(line, substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().first()
        val viewport = composeRule.onNodeWithTag("terminal_viewport")
            .fetchSemanticsNode().boundsInRoot
        val bounds = textNode.boundsInRoot
        val charWidth = bounds.width / line.length.toFloat()
        val urlStart = line.indexOf("https://")
        val localX = (bounds.left - viewport.left) + charWidth * (urlStart + 8f)
        val localY = (bounds.top - viewport.top) + (bounds.height / 2f)
        composeRule.onNodeWithTag("terminal_viewport").performTouchInput {
            click(Offset(localX, localY))
        }
        waitForTag("url_dialog_address")
        composeRule.onNodeWithTag("url_dialog_address")
            .assertTextContains("https://example.com/status")
        capture("31-terminal-url-dialog.png")
        composeRule.onNodeWithTag("url_dialog_cancel").performClick()
        composeRule.waitForIdle()
    }

    private fun launchDirectTerminal() {
        composeRule.activityRule.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
        }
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

    private fun waitForText(text: String, timeoutMs: Long = 5_000L) {
        composeRule.waitUntil(timeoutMillis = timeoutMs) {
            composeRule.onAllNodesWithText(text, substring = true, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForTag(tag: String, timeoutMs: Long = 10_000L) {
        composeRule.waitUntil(timeoutMillis = timeoutMs) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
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

        @Volatile
        private var scrollOffset = 0

        @Synchronized
        override fun createSession(rows: Int, cols: Int, cwd: String?): Long {
            scrollOffset = 0
            return nextId++
        }

        override fun closeSession(sessionId: Long): Boolean = true

        override fun write(sessionId: Long, data: String) = Unit

        override fun resize(sessionId: Long, rows: Int, cols: Int) = Unit

        override fun scroll(sessionId: Long, offset: Int) {
            scrollOffset = offset.coerceIn(0, SCROLLBACK_LINES)
        }

        override fun status(sessionId: Long): TerminalStatus =
            TerminalStatus(
                revision = 1L + scrollOffset,
                exited = false,
                exitStatus = "",
                scrollbackLen = SCROLLBACK_LINES,
                scrollbackOffset = scrollOffset,
            )

        override fun snapshot(sessionId: Long): TerminalSnapshot {
            val foreground = 0xFFE0E0E0.toInt()
            val background = 0xFF000000.toInt()
            val offset = scrollOffset
            val rows = ArrayList<TerminalRow>(24)
            if (offset > 0) {
                val firstLine = (80 - offset - 23).coerceAtLeast(1)
                for (i in 0 until 24) {
                    rows.add(
                        TerminalRow(
                            listOf(
                                TerminalRun(
                                    "LINE-${firstLine + i}",
                                    foreground,
                                    background,
                                    0,
                                ),
                            ),
                        ),
                    )
                }
            } else {
                val lines = listOf(
                    "Welcome to Antimatter",
                    "",
                    "user@antimatter:~\$ echo \$TERM",
                    "xterm-256color",
                    "\$ ls",
                    "docs  projects  tmp",
                    "\$ echo \"ready\"",
                    "ready",
                    "alpha selectme beta",
                    "check https://example.com/status",
                )
                for (line in lines) {
                    rows.add(
                        if (line.isEmpty()) {
                            TerminalRow(emptyList())
                        } else {
                            TerminalRow(
                                listOf(TerminalRun(line, foreground, background, 0)),
                            )
                        },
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
            }
            return TerminalSnapshot(
                rows = rows,
                cols = 80,
                rowCount = 24,
                cursorRow = if (offset == 0) 10 else 0,
                cursorCol = if (offset == 0) 19 else 0,
                cursorVisible = offset == 0,
                alternateScreen = false,
                scrollbackLen = SCROLLBACK_LINES,
                scrollbackOffset = offset,
                applicationCursor = false,
                bracketedPaste = false,
                revision = 1L + offset,
                exited = false,
                exitStatus = "",
            )
        }

        private companion object {
            const val SCROLLBACK_LINES = 200
        }
    }

    companion object {
        private const val REMOTE_SCREENSHOT_DIR = "/sdcard/antimatter-screenshots"
        private const val TEST_USERLAND_HASH =
            "6c1d74ab47d63e297c338a20b1020b8cb1262a80814312422fb0dd83aba6bc83"

        @JvmStatic
        @BeforeClass
        fun clearScreenshots() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val descriptor = instrumentation.uiAutomation.executeShellCommand(
                "rm -rf $REMOTE_SCREENSHOT_DIR && mkdir -p $REMOTE_SCREENSHOT_DIR",
            )
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                input.readBytes()
            }
        }
    }
}
