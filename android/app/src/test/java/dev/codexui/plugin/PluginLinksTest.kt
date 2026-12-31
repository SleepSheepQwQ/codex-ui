package dev.codexui.plugin

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginLinksTest {
    @Test fun oldScriptsStayUnpinnedAndUnknownSlotsRoundTrip() {
        val serializer = PluginDefinition.serializer()
        val old = Json.decodeFromString(serializer, """{"id":"x","name":"demo","enabled":true}""")
        assertTrue(old.shortcuts.isEmpty())
        val next = old.copy(shortcuts = setOf("settings", "future"))
        assertEquals(next, Json.decodeFromString(serializer, Json.encodeToString(serializer, next)))
        assertTrue(listOf(next).links(ShortcutSlot.DRAWER).isEmpty())
        assertEquals(listOf(PluginLink("x", "demo")), listOf(next).links(ShortcutSlot.SETTINGS))
    }

    @Test fun stableIdsDoNotMergeNamesOrExposeDisabledScripts() {
        val first = PluginDefinition("a", "同名", enabled = true, shortcuts = setOf("drawer", "settings"))
        val second = first.copy(id = "b", shortcuts = setOf("drawer"))
        val scripts = listOf(first, second, first, first.copy(id = "off", enabled = false))
        assertEquals(listOf("a", "b"), scripts.links(ShortcutSlot.DRAWER).map { it.id })
        assertEquals(listOf(PluginLink("a", "同名")), scripts.links(ShortcutSlot.SETTINGS))
        assertEquals(listOf(PluginLink("b", "改名")), listOf(second.copy(name = "改名")).links(ShortcutSlot.DRAWER))
        assertTrue(emptyList<PluginDefinition>().links(ShortcutSlot.SETTINGS).isEmpty())
    }
}
