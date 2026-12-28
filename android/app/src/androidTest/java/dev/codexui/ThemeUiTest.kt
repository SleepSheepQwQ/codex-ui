package dev.codexui

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DarkMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.Notice
import dev.codexui.ui.NoticeTone
import dev.codexui.ui.conversation.Conversation
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ThemeUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun conversationFollowsSystemTheme() {
        val dark = mutableStateOf(false)
        val reply = "Long reply with multiple lines. ".repeat(5)
        val items = listOf(
            StreamItem("1", "userMessage", "User question"),
            StreamItem("2", "agentMessage", reply),
            StreamItem("3", "commandExecution", "Tool command", output = "Tool output"),
        )
        val state = ConversationState(items = items.associateBy { it.key })
        lateinit var palette: ColorScheme
        // Reuse the activity's ComposeView without adding a test activity to the debug APK.
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                DeviceConfigurationOverride(DeviceConfigurationOverride.DarkMode(dark.value)) {
                    CodexUiTheme {
                        val colors = MaterialTheme.colorScheme
                        SideEffect { palette = colors }
                        Surface(color = colors.background) {
                            Column {
                                Notice("Recovering", NoticeTone.INFO)
                                Notice("Check delivery", NoticeTone.WARNING)
                                Notice("Request failed", NoticeTone.ERROR)
                                Conversation(state)
                            }
                        }
                    }
                }
            }
        }

        for (night in listOf(false, true)) {
            ui.runOnIdle { dark.value = night }
            val colors = ui.runOnIdle { palette }
            assertTrue(if (night) colors.background.luminance() < 0.1f else colors.background.luminance() > 0.8f)
            assertTrue(colors.secondaryContainer.luminance() > 0.5f)
            assertTrue(colors.primaryContainer.luminance() < 0.15f)
            assertTrue(colors.tertiaryContainer.red > colors.tertiaryContainer.green)
            assertTrue(colors.tertiaryContainer.green > colors.tertiaryContainer.blue)
            assertTrue(colors.errorContainer.red > colors.errorContainer.green)
            assertTrue(colors.surfaceVariant.blue > colors.surfaceVariant.red)
            checkText("Recovering", colors.surfaceVariant)
            checkText("Check delivery", colors.tertiaryContainer)
            checkText("Request failed", colors.errorContainer)
            checkText("User question", colors.secondaryContainer)
            checkText(reply, colors.primaryContainer)
            val layouts = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(reply).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertTrue(layouts.single().let { it.lineCount > 1 && !it.hasVisualOverflow })
            ui.onNodeWithText("查看输出").performClick()
            checkText("Tool output", colors.surfaceVariant)
            ui.onNodeWithText("收起输出").performClick()
        }
    }

    // Check the rendered text area, not just the palette: swapping speakers or
    // overriding the inherited content color must also fail this test.
    private fun checkText(text: String, background: Color) {
        val pixels = ui.onNodeWithText(text).assertIsDisplayed().captureToImage().toPixelMap()
        val base = background.luminance()
        var matching = 0
        var contrasting = 0
        for (y in 0 until pixels.height step 2) {
            for (x in 0 until pixels.width step 2) {
                val pixel = pixels[x, y]
                if (abs(pixel.red - background.red) < 0.01f &&
                    abs(pixel.green - background.green) < 0.01f &&
                    abs(pixel.blue - background.blue) < 0.01f
                ) matching++
                val light = pixel.luminance()
                if ((maxOf(base, light) + 0.05f) / (minOf(base, light) + 0.05f) >= 4.5f) contrasting++
            }
        }
        assertTrue("Wrong background for $text", matching > pixels.width * pixels.height / 8)
        assertTrue("Low text contrast for $text", contrasting >= 10)
    }
}
