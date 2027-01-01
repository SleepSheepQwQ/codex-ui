package dev.codexui.plugin

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConversationState
import dev.codexui.domain.string
import dev.codexui.state.CodexReducer
import kotlinx.serialization.json.JsonObject

/** In-memory monitoring only. Full transcripts and durable execution belong elsewhere. */
internal class PluginSessions {
    private val snapshots = mutableMapOf<String, ConversationState>()
    private val managed = mutableSetOf<String>()
    private val sending = mutableSetOf<String>()
    private val textTurns = mutableMapOf<String, String?>()

    fun clear() {
        snapshots.clear()
        managed.clear()
        sending.clear()
        textTurns.clear()
    }

    fun selected(state: ConversationState) {
        val id = state.threadId ?: return
        snapshots[id] = compact(state)
        textTurns[id] = state.turnId ?: state.lastFinishedTurnId
        managed += id
    }

    fun created(selection: CodexAction.ThreadSelected) {
        val id = selection.threadId
        if (id !in snapshots) selected(CodexReducer.reduce(ConversationState(), selection).copy(
            model = selection.model, effort = selection.effort,
        ))
        managed += id
    }

    fun state(id: String?, foreground: ConversationState): ConversationState {
        requireNotNull(id) { "尚未绑定目标会话" }
        val snapshot = snapshots[id] ?: error("目标会话尚未核对，请先打开或创建会话")
        val choice = foreground.threadChoices[id]
        return snapshot.copy(
            connection = foreground.connection,
            models = foreground.models,
            threadChoices = foreground.threadChoices,
            model = if (id == foreground.threadId) foreground.model else choice?.model ?: snapshot.model,
            effort = if (id == foreground.threadId) foreground.effort else if (choice != null) choice.effort else snapshot.effort,
            cwd = if (id == foreground.threadId) foreground.cwd else snapshot.cwd,
        )
    }

    fun managed(id: String?) = id != null && id in managed

    fun removed(id: String) {
        snapshots.remove(id)
        managed -= id
        sending -= id
        textTurns.remove(id)
    }

    fun beginSend(id: String) {
        check(id in managed) { "目标会话尚未核对" }
        check(sending.add(id)) { "目标会话仍在发送，请先核对结果" }
        check(snapshots[id]?.deliveryUncertain != true) {
            sending.remove(id)
            "发送结果未知，请先打开目标会话核对，禁止自动重发"
        }
    }

    fun endSend(id: String) { sending -= id }

    fun sending(id: String?) = id != null && id in sending

    fun uncertain(id: String) {
        snapshots[id]?.let { snapshots[id] = it.copy(deliveryUncertain = true, awaitingTurn = false) }
    }

    fun confirmDeliveryChecked(id: String?) {
        if (id == null) return
        snapshots[id]?.let { snapshots[id] = it.copy(deliveryUncertain = false) }
    }

    fun sent(action: CodexAction.TurnSelected) {
        val old = snapshots[action.threadId] ?: return
        val next = CodexReducer.reduce(old, action)
        // The answer can arrive before the RPC acknowledgement, not only before its terminal event.
        snapshots[action.threadId] = compact(
            if (next.turnId == action.turnId && textTurns[action.threadId] == action.turnId)
                next.copy(lastAgentText = old.lastAgentText) else next,
        )
    }

    fun inFlight(id: String) = id in sending || snapshots[id]?.let { it.busy || it.deliveryUncertain } == true

    /** False for unidentifiable, duplicate or stale turn events; never infer IDs from the UI. */
    fun accept(event: CodexEvent): Boolean {
        val id = event.threadId ?: return false
        if (event.method == "thread/archived" || event.method == "thread/deleted") {
            removed(id)
            return true
        }
        val relevant = event.method in setOf(
            "thread/started", "turn/started", "turn/completed", "thread/status/changed",
            "thread/tokenUsage/updated", "item/completed", "error",
        )
        var old = snapshots[id] ?: return false // Unrelated server sessions cannot run our plugins.
        val turn = event.params["turn"] as? JsonObject
        val turnId = event.params.string("turnId") ?: turn?.string("id")
        if (event.method.startsWith("turn/") && turnId == null) return false
        if (turnId != null && turnId in old.finishedTurnIds &&
            event.method != "thread/tokenUsage/updated") return false
        if (turnId != null && old.turnId != null && old.turnId != turnId) return false
        if (!relevant) return true // Tool/progress events can still satisfy a scoped wait.
        if (event.method == "item/completed" &&
            (event.params["item"] as? JsonObject)?.string("type") == "agentMessage") textTurns[id] = turnId
        // A very fast turn can finish before the turn/start RPC acknowledgement.
        if (event.method == "turn/completed" && old.turnId == null) {
            old = old.copy(turnId = turnId, busy = true,
                lastAgentText = old.lastAgentText.takeIf { textTurns[id] == turnId })
        }
        snapshots[id] = compact(CodexReducer.reduce(old, CodexAction.Notification(event)))
        if (event.method == "turn/completed") textTurns[id] = turnId
        return true
    }

    private fun compact(state: ConversationState) = state.copy(
        events = emptyList(), items = emptyMap(), requests = emptyList(),
        threads = emptyList(), newThreads = emptyList(), models = emptyList(),
        finishedTurns = state.finishedTurns.entries.toList().takeLast(512).associate { it.toPair() },
    )
}
