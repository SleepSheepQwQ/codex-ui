package dev.codexui.plugin

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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

    @Test fun repeatedNavigationAndStreamingReuseOnlyTheCurrentConfiguration() {
        for (size in listOf(0, 4, 200)) {
            val scripts = List(size) {
                PluginDefinition("p$it", "同名", if (it % 2 == 0) "turn/completed" else "error",
                    enabled = it % 3 != 0, shortcuts = if (it % 5 == 0) setOf("drawer") else setOf("settings"))
            }
            var reads = 0
            val catalog = PluginCatalog(object : AbstractList<PluginDefinition>() {
                override val size = scripts.size
                override fun get(index: Int): PluginDefinition {
                    reads++
                    return scripts[index]
                }
            })
            assertEquals(0, reads)
            val drawer = catalog.drawerLinks
            val settings = catalog.settingsLinks
            val enabled = catalog.enabledCount
            val handlers = catalog.handlersFor("turn/completed")
            assertEquals(scripts.links(ShortcutSlot.DRAWER), drawer)
            assertEquals(scripts.links(ShortcutSlot.SETTINGS), settings)
            assertEquals(scripts.count { it.enabled }, enabled)
            for (event in listOf("error", "turn/completed", "item/agentMessage/delta")) {
                assertEquals(scripts.filter { it.enabled && it.trigger == event }, catalog.handlersFor(event))
            }
            val initialReads = reads
            repeat(600) {
                assertTrue(catalog.handlersFor("item/agentMessage/delta").isEmpty())
                assertSame(handlers, catalog.handlersFor("turn/completed"))
                assertSame(drawer, catalog.drawerLinks)
                assertSame(settings, catalog.settingsLinks)
                assertEquals(enabled, catalog.enabledCount)
            }
            assertEquals(initialReads, reads)
        }
    }

    @Test fun newSnapshotReplacesLinksAndHandlersTogetherWithoutChangingThePreviousOne() {
        val a = PluginDefinition("a", "旧名称", "error", enabled = true, shortcuts = setOf("drawer"))
        val b = a.copy(id = "b")
        val c = a.copy(id = "c")
        val old = PluginCatalog(listOf(a, b, c))
        val original = old.drawerLinks
        assertEquals(listOf(a, b, c), old.handlersFor("error"))
        val changed = a.copy(name = "改名", trigger = "turn/completed", shortcuts = setOf("settings"))
        val current = PluginCatalog(listOf(changed, b.copy(enabled = false)))
        assertTrue(current.drawerLinks.isEmpty())
        assertEquals(listOf(PluginLink("a", "改名")), current.settingsLinks)
        assertEquals(1, current.enabledCount)
        assertTrue(current.handlersFor("error").isEmpty())
        assertEquals(listOf(changed), current.handlersFor("turn/completed"))
        assertSame(original, old.drawerLinks)
        assertEquals(listOf(a, b, c), old.handlersFor("error"))
    }
}
