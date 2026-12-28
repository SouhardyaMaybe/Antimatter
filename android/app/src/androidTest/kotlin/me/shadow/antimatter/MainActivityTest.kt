package me.shadow.antimatter

import android.content.Context
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivityTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun opensToChatEmptyStateWithDisabledComposer() {
        composeTestRule.onNodeWithText("Add a model provider").assertIsDisplayed()
        composeTestRule.onNodeWithText("Hello from Antimatter").assertDoesNotExist()
        composeTestRule.onNodeWithTag("chat_input").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("chat_send").assertIsNotEnabled()
        composeTestRule.onNodeWithText("Userland SHA-256").assertDoesNotExist()
    }

    @Test
    fun leftDrawerNavigatesToProjectsAndSettingsAbout() {
        composeTestRule.onNodeWithTag("nav_menu").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("drawer_conversations").assertIsDisplayed()
        composeTestRule.onNodeWithTag("drawer_projects").assertIsDisplayed()
        composeTestRule.onNodeWithTag("drawer_terminal").assertIsDisplayed()
        composeTestRule.onNodeWithTag("drawer_settings").assertIsDisplayed()

        composeTestRule.onNodeWithTag("drawer_projects").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("project_name_input").assertIsDisplayed()
        composeTestRule.onNodeWithTag("project_create").assertIsDisplayed()
        composeTestRule.onNodeWithTag("project_import").assertIsDisplayed()

        composeTestRule.onNodeWithTag("nav_menu").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("drawer_settings").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("open_about").assertIsDisplayed()
        composeTestRule.onNodeWithTag("open_about").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("about_version").assertIsDisplayed()
        composeTestRule.onNodeWithTag("about_version")
            .assertTextContains("0.1.0", substring = true)
        composeTestRule.onNodeWithTag("about_userland_hash").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_back").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("open_about").assertIsDisplayed()
    }

    @Test
    fun topBarOpensProjectsAndTerminalEmptyStateThenBackReturnsToChat() {
        composeTestRule.activityRule.scenario.onActivity { activity ->
            activity.getSharedPreferences("workspace_ui", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("notification_permission_asked", true)
                .commit()
        }

        composeTestRule.onNodeWithTag("top_projects").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("project_name_input").assertIsDisplayed()

        composeTestRule.onNodeWithTag("top_terminal").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("terminal_screen").assertIsDisplayed()
        composeTestRule.onNodeWithText("No terminal sessions").assertIsDisplayed()
        composeTestRule.onNodeWithTag("empty_new_session").assertIsDisplayed()
        composeTestRule.onNodeWithTag("top_terminal").assertDoesNotExist()
        composeTestRule.onNodeWithText("Hello from Antimatter").assertDoesNotExist()

        composeTestRule.activityRule.scenario.onActivity { activity ->
            activity.onBackPressedDispatcher.onBackPressed()
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Add a model provider").assertIsDisplayed()
    }

    @Test
    fun testUnsupportedAbiDegradesGracefully() {
        assumeFalse(
            "Bootstrap runs on arm64-v8a devices",
            Build.SUPPORTED_ABIS.contains("arm64-v8a"),
        )
        composeTestRule
            .onNodeWithText("Bootstrap userland requires arm64-v8a", substring = true)
            .assertIsDisplayed()
    }
}
