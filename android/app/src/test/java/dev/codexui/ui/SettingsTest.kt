package dev.codexui.ui

import dev.codexui.domain.CodexAction
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ModelOption
import dev.codexui.domain.ThreadChoice
import dev.codexui.domain.ThreadOperation
import dev.codexui.state.CodexReducer
import dev.codexui.ui.settings.DisplayScale
import dev.codexui.ui.settings.Element
import dev.codexui.ui.settings.modelSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {
    private val models = listOf(ModelOption("base", isDefault = true),
        ModelOption("m", supportedEfforts = listOf("low", "high"), defaultEffort = "low"))
    private val selected = ConversationState(connection = ConnectionStatus.CONNECTED, threadId = "t",
        models = models, model = "m", effort = "high", threadChoices = mapOf("t" to ThreadChoice("m", "high")))

    @Test fun unavailableOrRestoringSessionsNeverShowPreviousValues() {
        val states = ConnectionStatus.values().filterNot { it == ConnectionStatus.CONNECTED }
            .map { selected.copy(connection = it) } + listOf(
            selected.copy(loadingModels = true), selected.copy(creatingThread = true),
            selected.copy(resumeFailed = true), selected.copy(models = emptyList()),
        )
        for (state in states) {
            val picker = state.modelSelection()
            assertTrue(picker.models.isEmpty() && picker.efforts.isEmpty())
            assertTrue(picker.model.isNotBlank() && picker.model != "m")
            assertTrue(picker.effort.isNotBlank() && picker.effort != "high")
        }
        assertEquals("已保存的选择待核对", selected.copy(models = emptyList()).modelSelection().model)
    }

    @Test fun choicesAreScopedToTheCurrentCatalogAndThread() {
        val choice = selected.modelSelection()
        assertEquals("m", choice.model)
        assertEquals("high", choice.effort)
        assertEquals(listOf("low", "high"), choice.efforts)
        val stale = selected.copy(model = "removed").modelSelection()
        assertEquals("待核对", stale.model)
        assertEquals(models, stale.models)
        assertTrue(stale.efforts.isEmpty())
        assertEquals("待核对", selected.copy(effort = "unsupported").modelSelection().effort)
        val other = CodexReducer.reduce(selected, CodexAction.ThreadSelected(threadId = "other"))
        assertEquals("base", other.modelSelection().model)
        assertTrue(other.modelSelection().efforts.isEmpty())
        val restored = CodexReducer.reduce(other, CodexAction.ThreadSelected(threadId = "t"))
        assertEquals(choice, restored.modelSelection())
    }

    @Test fun removingCurrentThreadResetsButRemovingOtherThreadKeepsSelection() {
        for (operation in ThreadOperation.values()) {
            val untouched = CodexReducer.reduce(selected, CodexAction.ThreadRemoved("other", operation))
            assertEquals(selected.modelSelection(), untouched.modelSelection())
            val removed = CodexReducer.reduce(selected, CodexAction.ThreadRemoved("t", operation))
            assertEquals("base", removed.modelSelection().model)
            assertEquals("无可选档位", removed.modelSelection().effort)
            assertEquals(null, removed.effort)
        }
    }

    @Test fun originalTextModePersistsWithoutChangingManualOrAdaptiveSizes() {
        val previous = DisplayScale.decode(mapOf("controls" to 90, "REPLY" to 120))
        assertTrue(previous.renderMarkdown)
        val raw = previous.copy(renderMarkdown = false)
        assertEquals(raw, DisplayScale.decode(raw.encode()))
        assertEquals(120, raw.local(Element.REPLY))
        assertEquals("自定义 · 90% · 原文", raw.summary)
        val small = raw.copy(adaptive = true).resolve(280, 600, 1.5f)
        assertFalse(small.renderMarkdown)
        assertEquals("自适应 · 文字 100% · 控件 90% · 原文", small.summary)
        assertEquals("标准 · 100% · Markdown", DisplayScale().summary)
    }
}
