package dev.codexui.domain

import dev.codexui.state.CodexReducer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CollaborationContentTest {
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun call(extra: String = "") = obj("""{
        "id":"c","type":"collabAgentToolCall","tool":"spawnAgent","status":"completed",
        "senderThreadId":"parent-1","receiverThreadIds":["child-1"],
        "agentsStates":{"child-1":{"status":"running","message":"正在检查"}}$extra
    }""")

    @Test
    fun formatsSchemaFieldsAndKeepsThreadIdsSeparateFromPathsAndPrompts() {
        val item = call(""", "prompt":"检查项目", "model":"m", "reasoningEffort":"high"""")
            .streamItem("turn", true)!!
        val details = item.collaboration!!
        assertTrue(details.navigationAllowed)
        assertEquals(listOf(CollaborationTarget("child-1", "running", "正在检查")), details.targets)
        assertEquals("parent-1", details.senderThreadId)
        assertTrue(item.text.startsWith("创建子代理 · 已完成"))
        assertTrue(item.text.contains("检查项目"))
        assertTrue(item.text.contains("正在检查"))
        assertFalse(item.text.contains("\"agentsStates\""))
        val activity = obj("""{"id":"a","type":"subAgentActivity","kind":"started",
            "agentThreadId":"child-1","agentPath":"/root/reviewer","model":"m"}""")
            .streamItem("turn", false)!!
        assertTrue(activity.collaboration!!.navigationAllowed)
        assertEquals(listOf("child-1"), activity.collaboration!!.targets.map { it.threadId })
        assertTrue(activity.text.contains("/root/reviewer"))
    }

    @Test
    fun allProtocolToolsAndActivitiesHaveReadableLabels() {
        for (tool in listOf("spawnAgent", "sendInput", "resumeAgent", "wait", "closeAgent", "sendMessage",
            "followupTask", "interruptAgent", "listAgents")) {
            val item = JsonObject(call() + ("tool" to JsonPrimitive(tool))).streamItem("t", true)!!
            assertTrue(tool, item.collaboration!!.navigationAllowed)
            assertFalse(tool, item.text.contains("未知"))
            assertFalse(tool, item.text.startsWith("{"))
        }
        for (kind in listOf("started", "interacted", "interrupted", "completed")) {
            val item = obj("""{"id":"a","type":"subAgentActivity","kind":"$kind",
                "agentThreadId":"child","agentPath":"/root/task"}""").streamItem("t", true)!!
            assertTrue(kind, item.collaboration!!.navigationAllowed)
            assertFalse(kind, item.text.contains("未知"))
        }
    }

    @Test
    fun historyAndLiveNotificationsUseTheSameDecoder() {
        val payload = call(""", "prompt":"保持事实"""")
        val turn = buildJsonObject {
            put("id", "turn")
            put("status", "completed")
            put("items", buildJsonArray { add(payload) })
        }
        val history = CodexReducer.reduce(ConversationState(), CodexAction.ThreadSelected("parent-1", turns = listOf(turn)))
        val live = CodexReducer.reduce(ConversationState(threadId = "parent-1"), CodexAction.Notification(
            CodexEvent("item/completed", buildJsonObject {
                put("threadId", "parent-1")
                put("turnId", "turn")
                put("item", payload)
            }),
        ))
        assertEquals(history.items.values.single(), live.items.values.single())
    }

    @Test
    fun sparseSnapshotsKeepPreviousDetailsButExplicitInvalidFieldsDisableNavigation() {
        val previous = call(""", "prompt":"保留任务"""").streamItem("turn", false)!!
        val partial = obj("""{"id":"c","status":"interrupted"}""").streamItem(null, true, previous)!!
        assertEquals("保留任务", partial.collaboration!!.prompt)
        assertEquals("interrupted", partial.collaboration!!.status)
        assertEquals(previous.collaboration!!.targets, partial.collaboration!!.targets)
        assertTrue(partial.collaboration!!.navigationAllowed)
        assertTrue(partial.text.contains("已中断"))
        for (invalid in listOf(""""receiverThreadIds":null""", """"receiverThreadIds":[123]""",
            """"agentsStates":[]""", """"senderThreadId":false""", """"type":null""")) {
            val broken = obj("""{"id":"c",$invalid}""").streamItem(null, true, previous)!!
            assertFalse(invalid, broken.collaboration!!.navigationAllowed)
            assertTrue(invalid, broken.text.contains("未启用会话跳转"))
        }
        val repaired = obj("""{"id":"c","receiverThreadIds":["child-1"]}""").streamItem(
            null, true, obj("""{"id":"c","receiverThreadIds":null}""").streamItem(null, false, previous),
        )!!
        assertTrue(repaired.collaboration!!.navigationAllowed)
    }

    @Test
    fun malformedUnknownAndOversizedPayloadsFailClosedWithoutInventingSuccess() {
        for (extra in listOf(""", "tool":"newTool"""", """, "status":"newStatus"""",
            """, "receiverThreadIds":["/root/child"]""", """, "receiverThreadIds":["child\nother"]""",
            """, "agentsStates":{"child-1":{"status":"unexpected","message":"失败事实"}}""")) {
            val item = call(extra).streamItem("turn", true)!!
            assertFalse(item.collaboration!!.navigationAllowed)
            assertTrue(item.text.contains("未启用会话跳转"))
        }
        val unknown = call(""", "status":"newStatus"""").streamItem("t", true)!!
        assertTrue(unknown.text.contains("newStatus"))
        val receivers = buildJsonArray { repeat(1_000) { add(JsonPrimitive("child-$it")) } }
        val huge = JsonObject(call() + ("receiverThreadIds" to receivers))
            .streamItem("turn", true)!!
        assertTrue(huge.collaboration!!.targets.size <= MAX_COLLAB_TARGETS)
        assertFalse(huge.collaboration!!.navigationAllowed)
        val longPrompt = JsonObject(call() + ("prompt" to JsonPrimitive("x".repeat(100_000))))
            .streamItem("turn", true)!!
        assertFalse(longPrompt.collaboration!!.navigationAllowed)
        assertTrue(longPrompt.collaboration!!.prompt!!.length < 2_100)
        assertTrue(longPrompt.text.contains("已截断"))
        val manyMessages = buildJsonObject {
            repeat(MAX_COLLAB_TARGETS) { index ->
                put("child-$index", buildJsonObject {
                    put("status", "running")
                    put("message", "m".repeat(1_000))
                })
            }
        }
        val longSummary = JsonObject(call() + mapOf(
            "receiverThreadIds" to buildJsonArray { }, "agentsStates" to manyMessages,
        )).streamItem("turn", true)!!
        assertFalse(longSummary.collaboration!!.navigationAllowed)
        assertTrue(longSummary.text.length < 20_100)
        assertTrue(longSummary.text.contains("内容已截断"))
    }

    @Test
    fun incompleteRecordsAndUnprovenLegacyAliasNeverCreateNavigationTargets() {
        assertFalse(obj("""{"id":"c","type":"collabAgentToolCall","receiverThreadIds":["child"]}""")
            .streamItem("t", false)!!.collaboration!!.navigationAllowed)
        assertFalse(obj("""{"id":"a","type":"subAgentActivity","kind":"started","agentPath":"child"}""")
            .streamItem("t", true)!!.collaboration!!.navigationAllowed)
        assertNull(obj("""{"id":"x","type":"collabToolCall","receiverThreadIds":["child"]}""")
            .streamItem("t", true)!!.collaboration)
        assertNull(StreamItem("normal", "agentMessage").collaboration)
    }

    @Test
    fun maliciousReceiverOrStateOnlyTargetsCannotEnableNavigation() {
        for (target in listOf("https://example.invalid/child", "../child", " child", "child ",
            "child:123", "子会话", "x".repeat(129), "child\u0000suffix")) {
            val receiver = JsonObject(call() + ("receiverThreadIds" to buildJsonArray { add(JsonPrimitive(target)) }))
                .streamItem("turn", true)!!
            assertFalse(target, receiver.collaboration!!.navigationAllowed)
            val stateOnly = JsonObject(call() + mapOf(
                "receiverThreadIds" to buildJsonArray { },
                "agentsStates" to buildJsonObject {
                    put(target, buildJsonObject { put("status", "completed") })
                },
            )).streamItem("turn", true)!!
            assertFalse(target, stateOnly.collaboration!!.navigationAllowed)
        }
    }

    @Test
    fun backgroundCollaborationEventCannotReplaceParentOrAutomaticallyOpenItsTarget() {
        val initial = ConversationState(threadId = "parent-1", items = mapOf("existing" to StreamItem("a", "agentMessage", "父会话")))
        val background = CodexAction.Notification(CodexEvent("item/completed", buildJsonObject {
            put("threadId", "background")
            put("turnId", "turn")
            put("item", call())
        }))
        assertEquals(initial, CodexReducer.reduce(initial, background))
        val foreground = CodexAction.Notification(CodexEvent("item/completed", buildJsonObject {
            put("threadId", "parent-1")
            put("turnId", "turn")
            put("item", call())
        }))
        val shown = CodexReducer.reduce(initial, foreground)
        assertEquals("parent-1", shown.threadId)
        assertTrue(shown.items.values.any { it.collaboration?.navigationAllowed == true })
        assertTrue(shown.items.values.any { it.text == "父会话" })
    }
}
