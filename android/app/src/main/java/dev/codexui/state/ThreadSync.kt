package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.streamItem
import dev.codexui.domain.string
import kotlinx.serialization.json.JsonObject

/**
 * A resume subscribes before the first history page arrives. Keep the current
 * screen intact until both calls succeed, then merge the new thread in one
 * state update. Never replay buffered notifications through plugin dispatch.
 */
internal class ThreadSync(val threadId: String) {
    private class Prefix(val full: String, var offset: Int)

    private val pending = mutableListOf<CodexEvent>()
    private var overflow = false

    fun record(event: CodexEvent) {
        if (event.threadId != threadId || event.method == "serverRequest/resolved") return
        if (pending.size >= 4096) overflow = true else pending += event
    }

    fun restore(current: ConversationState, selection: CodexAction.ThreadSelected): ConversationState {
        check(selection.threadId == threadId)
        check(!overflow) { "同步期间消息过多，请重新打开会话" }
        val snapshot = CodexReducer.reduce(current, selection)
        var merged = snapshot
        // Only an item/started gives us a known stream origin. Matching a
        // suffix alone would drop legitimate repeated tokens ("ha" + "ha").
        val hydrated = mutableMapOf<String, Prefix>()
        for (event in pending) {
            // A full terminal snapshot already includes the final value. Do not
            // overwrite it with an earlier item/completed from the same turn.
            val turnId = event.params.string("turnId")
            if (event.method.startsWith("item/") && turnId != null && turnId in snapshot.finishedTurnIds) continue
            if (event.method == "item/started") {
                val start = (event.params["item"] as? JsonObject)?.streamItem(turnId, false)
                val saved = start?.let { snapshot.items[it.key] }
                if (start != null && saved != null && !saved.completed) {
                    val tool = start.type == "commandExecution" || start.type == "fileChange"
                    val prefix = if (tool) start.output else start.text
                    val full = if (tool) saved.output else saved.text
                    if (full.startsWith(prefix)) {
                        hydrated[start.key] = Prefix(full, prefix.length)
                        continue
                    }
                }
            }
            val itemId = event.params.string("itemId")
            val delta = event.params.string("delta")
            if (itemId != null && delta != null) {
                val key = StreamItem.keyFor(turnId, itemId)
                val prefix = hydrated[key]
                if (prefix != null) {
                    if (prefix.offset < prefix.full.length && prefix.full.startsWith(delta, prefix.offset)) {
                        prefix.offset += delta.length
                        continue
                    }
                    // After a mismatch even a later matching token is live.
                    hydrated.remove(key)
                }
            }
            merged = CodexReducer.reduce(merged, CodexAction.Notification(event))
        }
        return merged
    }
}
