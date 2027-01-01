package dev.codexui

import android.os.Build
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OverlayFrameTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun nestedMenuAndDialogRestoreTheUnderlyingPage() {
        ui.onNodeWithContentDescription("打开菜单").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("drawer:设置").performSemanticsAction(SemanticsActions.OnClick)
        val open = ui.onNodeWithText("显示与布局")
        val picker = ui.onNodeWithTag("elementPicker")
        val current = ui.onNodeWithText("Codex 正文 · 100%")
        val scrim = ui.onNodeWithTag("dialogScrim")
        open.assertIsDisplayed()

        // Use semantic clicks to exclude the allowed press colors. Selecting the
        // same option must restore the exact editor pixels, including its scrim.
        recordOnCi { mark ->
            open.performSemanticsAction(SemanticsActions.OnClick)
            val editor = ui.assertInstantWindow(picker)
            mark()
            picker.performSemanticsAction(SemanticsActions.OnClick)
            val menu = ui.assertInstantWindow(current, parent = editor)
            mark()
            current.performSemanticsAction(SemanticsActions.OnClick)
            current.assertDoesNotExist()
            ui.assertWindowRemoved(menu)
            picker.assertIsDisplayed()
            mark()
            scrim.performTouchInput { click(Offset(5f, center.y)) }
            scrim.assertDoesNotExist()
            ui.assertWindowRemoved(editor)
            open.assertIsDisplayed()
            mark()
        }
        open.performTouchInput { click() }
        picker.assertIsDisplayed()
        ui.onNodeWithText("取消").performTouchInput { click() }
        scrim.assertDoesNotExist()
    }

    private fun recordOnCi(actions: (mark: () -> Unit) -> Unit) {
        val path = InstrumentationRegistry.getArguments().getString("d35Frames")
            ?: return actions {}
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation.targetContext.packageName in setOf(
            "dev.codexui.preview.instant", "dev.codexui.preview.agentfix",
        ))
        check(Build.VERSION.SDK_INT == 34 && path.matches(Regex("/data/local/tmp/d35\\.[a-zA-Z0-9]+")))
        val automation = instrumentation.uiAutomation
        fun shell(command: String) = AutoCloseInputStream(automation.executeShellCommand(command))
        fun size() = shell("stat -c %s $path").bufferedReader().use { it.readText().trim().toLong() }
        check(shell("getprop ro.boot.qemu").bufferedReader().use { it.readText().trim() } == "1")
        check(size() == 0L)
        val marks = mutableListOf<Long>()
        // Android 14's unencoded output loop ignores --time-limit. Bound the
        // child explicitly and drain it before leaving this offline screen.
        shell("timeout -s INT -k 2 9 screenrecord --size 360x780 --output-format=frames $path").use {
            try {
                ui.waitUntil(4_000) { size() > 0 }
                fun mark() {
                    // Reference frames only. The recorder keeps ALL samples
                    // between references, including any independent WM fades.
                    SystemClock.sleep(500)
                    marks.add(size())
                }
                mark()
                actions(::mark)
            } finally {
                it.readBytes()
            }
        }
        Log.i("CodexUiFrames", "D35 bytes=${marks.joinToString(",")}")
    }
}
