package me.shadow.antimatter

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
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
    fun testRustTextAppears() {
        composeTestRule.onNodeWithText("Hello from Antimatter").assertExists()
    }

    @Test
    fun testUnsupportedAbiDegradesGracefully() {
        assumeFalse(
            "Bootstrap runs on arm64-v8a devices",
            android.os.Build.SUPPORTED_ABIS.contains("arm64-v8a"),
        )
        composeTestRule
            .onNodeWithText("Bootstrap userland requires arm64-v8a", substring = true)
            .assertExists()
    }
}
