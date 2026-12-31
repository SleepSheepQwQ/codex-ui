package dev.codexui

import android.view.View
import android.view.WindowManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue

// The Compose clock does not control WindowManager. Inspect the actual
// attached window, and keep its root so removing just the content cannot pass.
internal fun AndroidComposeTestRule<*, MainActivity>.assertInstantWindow(
    content: SemanticsNodeInteraction,
    parent: View? = null,
    requireSecure: Boolean = false,
): View {
    val node = content.assertIsDisplayed().fetchSemanticsNode()
    return runOnUiThread {
        val root = (node.root as ViewRootForTest).view.rootView
        assertNotSame("Expected a separate overlay window", activity.window.decorView, root)
        if (parent != null) assertNotSame("Expected a nested popup", parent, root)
        assertTrue("Overlay window is detached", root.isAttachedToWindow)
        val params = root.layoutParams as WindowManager.LayoutParams
        assertEquals("Overlay requests a window animation", 0, params.windowAnimations)
        assertEquals("System dim layer may animate independently", 0,
            params.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        if (requireSecure) {
            assertTrue("Secret question must keep FLAG_SECURE",
                params.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        }
        root
    }
}

internal fun AndroidComposeTestRule<*, MainActivity>.assertWindowRemoved(root: View) {
    runOnUiThread { assertFalse("Overlay window is still attached", root.isAttachedToWindow) }
}
