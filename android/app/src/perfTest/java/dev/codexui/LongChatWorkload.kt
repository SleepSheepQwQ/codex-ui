package dev.codexui

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Both drivers must replay the same items and every protocol notification.
internal object LongChatWorkload {
    val logs = (1..30).map {
        StreamItem("log$it", "commandExecution", "task $it", "t1000",
            output = "task-$it\n" + "0123456789abcdef".repeat(64))
    }
    val initial = ConversationState(threadId = "mock", turnId = "t1000", items = buildList {
        for (i in 1..1000) add(StreamItem("a", "agentMessage", "Reply $i", "t$i", completed = true))
        addAll(logs)
    }.associateBy { it.key })
    val batches = (1..20).map { step ->
        logs.map { tool ->
            CodexAction.Notification(CodexEvent("item/commandExecution/outputDelta", buildJsonObject {
                put("threadId", "mock")
                put("turnId", tool.turnId)
                put("itemId", tool.id)
                put("delta", "|$step:${tool.id}")
            }))
        }
    }
    val expected = initial.items.values.map { item ->
        if (item.type != "commandExecution") item
        else item.copy(output = item.output + (1..20).joinToString("") { "|$it:${item.id}" })
    }
}
