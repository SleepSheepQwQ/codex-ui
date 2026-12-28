package dev.codexui.plugin

import org.junit.Assert.assertTrue
import org.junit.Test

class PluginCallPolicyTest {
    @Test
    fun allowsOnlyDocumentedReadParameters() {
        PluginCallPolicy.validate("thread/read", setOf("threadId", "includeTurns"))
        PluginCallPolicy.validate("model/list", setOf("cursor", "limit"))
    }

    @Test
    fun rejectsMutationsAndNestedPermissionOrConfigFields() {
        assertTrue(runCatching {
            PluginCallPolicy.validate("thread/archive", emptySet())
        }.isFailure)
        assertTrue(runCatching {
            PluginCallPolicy.validate("thread/read", setOf("threadId", "config"))
        }.isFailure)
        assertTrue(runCatching {
            PluginCallPolicy.validate("turn/start", setOf("input"))
        }.isFailure)
    }
}
