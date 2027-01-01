package me.shadow.antimatter.workspace

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.shadow.antimatter.ui.AppShell
import me.shadow.antimatter.ui.InstallState
import me.shadow.antimatter.ui.theme.AntimatterTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ProjectsUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val createdProjects = ArrayList<File>()

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.getSharedPreferences("workspace_picker", 0).edit().clear().commit()
    }

    @After
    fun tearDown() {
        for (project in createdProjects) {
            runCatching { ProjectTransfer.deleteProject(project) }
        }
    }

    private fun launchShell() {
        composeRule.setContent {
            AntimatterTheme {
                AppShell(
                    installState = InstallState.Installed("test-hash", false),
                    onRetry = {},
                    onOpenTerminal = {},
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        composeRule.waitForIdle()
    }

    private fun waitForTag(tag: String, timeoutMs: Long = 10_000L) {
        composeRule.waitUntil(timeoutMillis = timeoutMs) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun openDrawerAndProjects() {
        composeRule.onNodeWithTag("nav_menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_projects").performClick()
        composeRule.waitForIdle()
    }

    @Test
    fun designDrawerAndHeadersAvoidNonWorkingControls() {
        launchShell()

        composeRule.onNodeWithText("No conversations yet").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_input").assertDoesNotExist()
        composeRule.onNodeWithTag("chat_send").assertDoesNotExist()
        composeRule.onNodeWithTag("top_terminal").assertDoesNotExist()
        composeRule.onNodeWithTag("top_projects").assertDoesNotExist()
        composeRule.onNodeWithTag("nav_menu").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_recents").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_view_all").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_projects").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_settings").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_new_chat").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_terminal").assertDoesNotExist()

        composeRule.onNodeWithTag("drawer_view_all").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_back").assertIsDisplayed()
        composeRule.onNodeWithText("No conversations").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("No conversations yet").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_menu").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("open_about").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_menu_about").assertIsDisplayed()
    }

    @Test
    fun projectRenameAndDeleteRequireConfirmation() {
        val originalName = "ui-project-${System.nanoTime()}"
        val project = ProjectTransfer.createProject(originalName)
        createdProjects.add(project)
        val renamedName = "ui-renamed-${System.nanoTime()}"

        launchShell()
        openDrawerAndProjects()
        waitForTag("project_row_$originalName")
        composeRule.onNodeWithTag("project_row_$originalName").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("projects_new_project").assertIsDisplayed()
        composeRule.onNodeWithTag("projects_import").assertIsDisplayed()
        composeRule.onNodeWithTag("projects_open_terminal").assertIsDisplayed()
        composeRule.onNodeWithTag("projects_new_project").performClick()
        composeRule.waitForIdle()
        val nameText = "created-${System.nanoTime()}"
        composeRule.onNodeWithTag("project_name_input").performTextReplacement(nameText)
        composeRule.onNodeWithTag("project_create").performClick()
        waitForTag("project_row_$nameText")
        ProjectTransfer.listProjects().firstOrNull { it.name == nameText }?.let { createdProjects.add(it) }

        composeRule.onNodeWithTag("project_menu_$originalName").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("project_action_rename").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rename_project_input").performTextReplacement(renamedName)
        composeRule.onNodeWithTag("rename_project_save").performClick()
        waitForTag("project_row_$renamedName")
        assertTrue(File(ProjectTransfer.ensureProjectsDir(), renamedName).isDirectory)
        assertFalse(File(ProjectTransfer.ensureProjectsDir(), originalName).exists())
        createdProjects.add(File(ProjectTransfer.ensureProjectsDir(), renamedName))

        composeRule.onNodeWithTag("project_menu_$renamedName").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("project_action_delete").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("delete_project_confirm_button").assertIsDisplayed()
        val renamedDir = File(ProjectTransfer.ensureProjectsDir(), renamedName)
        assertTrue(renamedDir.isDirectory)
        composeRule.onNodeWithTag("delete_project_cancel").performClick()
        composeRule.waitForIdle()
        assertTrue(renamedDir.isDirectory)

        composeRule.onNodeWithTag("project_menu_$renamedName").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("project_action_delete").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("delete_project_confirm_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("project_row_$renamedName").fetchSemanticsNodes().isEmpty()
        }
        assertFalse(renamedDir.exists())
    }

    @Test
    fun fileExplorerCreateEditRenameMoveAndDelete() {
        val projectName = "explorer-${System.nanoTime()}"
        val project = ProjectTransfer.createProject(projectName)
        createdProjects.add(project)
        File(project, "readme.txt").writeText("hello")
        File(project, "docs").mkdirs()

        launchShell()
        openDrawerAndProjects()
        waitForTag("project_row_$projectName")
        composeRule.onNodeWithTag("project_row_$projectName").performClick()
        waitForTag("explorer_entry_readme.txt")
        composeRule.onNodeWithTag("explorer_back").assertIsDisplayed()
        composeRule.onNodeWithTag("explorer_path").assertTextContains(projectName, substring = true)
        composeRule.onNodeWithTag("explorer_entry_docs").assertIsDisplayed()
        composeRule.onNodeWithTag("explorer_entry_readme.txt").assertIsDisplayed()

        composeRule.onNodeWithTag("explorer_entry_docs").performClick()
        composeRule.waitForIdle()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.onAllNodesWithText("Empty folder").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("explorer_path").assertTextContains("docs", substring = true)
        composeRule.onNodeWithTag("explorer_back").performClick()
        composeRule.waitForIdle()
        waitForTag("explorer_entry_readme.txt")

        composeRule.onNodeWithTag("explorer_entry_readme.txt").performClick()
        waitForTag("editor_text")
        composeRule.onNodeWithTag("editor_text").assertTextContains("hello")
        composeRule.onNodeWithTag("editor_text").performTextReplacement("updated text")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_status").assertTextContains("Unsaved", substring = true)
        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_share").assertIsDisplayed()
        composeRule.onNodeWithTag("editor_save").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            File(project, "readme.txt").readText() == "updated text" &&
                composeRule.onAllNodesWithText("Unsaved", substring = true).fetchSemanticsNodes().isEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("editor_back").performClick()
        waitForTag("explorer_entry_readme.txt")

        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("explorer_new_file").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("create_file_input").performTextReplacement("new.txt")
        composeRule.onNodeWithTag("create_file_save").performClick()
        waitForTag("explorer_entry_new.txt")

        composeRule.onNodeWithTag("nav_more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("explorer_new_folder").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("create_folder_input").performTextReplacement("archive")
        composeRule.onNodeWithTag("create_folder_save").performClick()
        waitForTag("explorer_entry_archive")

        composeRule.onNodeWithTag("entry_menu_new.txt").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("entry_action_share").assertIsDisplayed()
        composeRule.onNodeWithTag("entry_action_rename").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rename_entry_input").performTextReplacement("renamed.txt")
        composeRule.onNodeWithTag("rename_entry_save").performClick()
        waitForTag("explorer_entry_renamed.txt")

        composeRule.onNodeWithTag("entry_menu_renamed.txt").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("entry_action_move").performClick()
        waitForTag("move_target_archive")
        composeRule.onNodeWithTag("move_target_archive").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("explorer_entry_renamed.txt").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(File(project, "archive/renamed.txt").isFile)

        composeRule.onNodeWithTag("explorer_entry_archive").performClick()
        waitForTag("explorer_entry_renamed.txt")
        composeRule.onNodeWithTag("entry_menu_renamed.txt").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("entry_action_delete").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("delete_entry_confirm_button").assertIsDisplayed()
        composeRule.onNodeWithTag("delete_entry_confirm_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithTag("explorer_entry_renamed.txt").fetchSemanticsNodes().isEmpty()
        }
        assertFalse(File(project, "archive/renamed.txt").exists())

        composeRule.onNodeWithTag("explorer_back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("explorer_back").performClick()
        composeRule.waitForIdle()
        waitForTag("project_row_$projectName")
        composeRule.onNodeWithTag("project_row_$projectName").assertIsDisplayed()
    }
}
