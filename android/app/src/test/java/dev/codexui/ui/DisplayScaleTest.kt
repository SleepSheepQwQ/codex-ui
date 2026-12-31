package dev.codexui.ui

import dev.codexui.ui.settings.DisplayScale
import dev.codexui.ui.settings.Element
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayScaleTest {
    @Test fun markdownDefaultsOnAndRawModeSurvivesScalingAndRestart() {
        val previous = DisplayScale.decode(mapOf("REPLY" to 115))
        assertTrue(previous.renderMarkdown)
        val raw = previous.copy(renderMarkdown = false).withControls(90)
        assertEquals(raw, DisplayScale.decode(raw.encode()))
        assertFalse(raw.copy(adaptive = true).resolve(280, 500, 1.6f).renderMarkdown)
        assertTrue(DisplayScale().renderMarkdown)
    }

    @Test fun linkedAndIndependentSlidersRespectBoundsAndSteps() {
        val low = DisplayScale().withControls(-1)
        assertEquals(80, low.controls)
        assertEquals(80, low.text)
        val independent = low.withLink(false).withControls(200)
        assertEquals(130, independent.controls)
        assertEquals(80, independent.text)
        assertEquals(130, independent.withLink(true).text)
        assertEquals(95, independent.withControls(94).controls)
    }

    @Test fun localOverridesComposeOnceAndPersistByStableName() {
        val scale = DisplayScale().withControls(90).withLocal(Element.REPLY, 120)
            .withLocal(Element.INPUT, 500)
        assertEquals(108f, scale.text * scale.factor(Element.REPLY), 0.001f)
        assertEquals(90f, scale.text * scale.factor(Element.USER), 0.001f)
        assertEquals(130, scale.local(Element.INPUT))
        assertEquals(scale, DisplayScale.decode(scale.encode()))
        val reset = scale.withLocal(Element.REPLY, 100)
        assertFalse(reset.encode().containsKey("REPLY"))
        assertEquals(130, reset.local(Element.INPUT))
        assertEquals(DisplayScale(), DisplayScale.decode(mapOf("REPLY" to "bad", "unknown" to 150)))
    }

    @Test fun adaptiveRecomputesWithoutOverwritingManualOrLocalValues() {
        val scale = DisplayScale(adaptive = true, linked = false, controls = 110, text = 120)
            .withLocal(Element.FILES, 85)
        assertEquals(90, scale.resolve(320, 600, 1f).controls)
        assertEquals(90, scale.resolve(720, 320, 1f).controls)
        assertEquals(95, scale.resolve(720, 600, 1.6f).controls)
        assertEquals(100, scale.resolve(720, 600, 1.6f).text)
        assertEquals(85, scale.resolve(720, 600, 1f).local(Element.FILES))
        assertEquals(scale, DisplayScale.decode(scale.encode()))
        assertEquals(120, scale.copy(adaptive = false).resolve(320, 600, 1f).text)
        assertTrue(DisplayScale().overrides.isEmpty())
    }
}
