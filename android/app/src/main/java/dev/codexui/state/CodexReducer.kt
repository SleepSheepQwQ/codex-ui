package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.MAX_TOOL_OUTPUT
import dev.codexui.domain.StreamItem
import dev.codexui.domain.objects
import dev.codexui.domain.streamItem
import dev.codexui.domain.string
import dev.codexui.domain.threadCwd
import dev.codexui.domain.TokenUsage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure app-server event reducer. No Compose or networking code belongs here.
 * This is the single place where wire events become conversation state.
 */
object CodexReducer {
    private const val MAX_EVENTS = 500

    fun reduce(state: ConversationState, action: CodexAction): ConversationState {
        return when (action) {
            is CodexAction.SocketStateChanged -> state.copy(
                connection = action.status,
                connectionMessage = action.message,
            )

            is CodexAction.BridgeStarted -> state.copy(
                connection = ConnectionStatus.CONNECTING,
                bridgePid = action.pid,
                cwd = action.cwd ?: state.cwd,
                connectionMessage = null,
            )

            is CodexAction.BridgeExited -> state.copy(
                connection = ConnectionStatus.ERROR,
                connectionMessage = action.message,
                bridgePid = null,
                requests = emptyList(),
                submitting = false,
                busy = false,
                turnId = null,
            )

            is CodexAction.Notification -> reduceNotification(state, action.event)

            is CodexAction.RequestReceived -> state.copy(
                requests = state.requests.filterNot { it.id == action.request.id } + action.request,
            )

            is CodexAction.RequestResolved -> state.copy(
                requests = state.requests.filterNot { it.id == action.id },
            )

            is CodexAction.ModelsLoaded -> {
                val selected = action.models.firstOrNull { it.id == state.model }
                    ?: action.models.firstOrNull { it.isDefault } ?: action.models.firstOrNull()
                state.copy(
                    models = action.models,
                    model = selected?.id,
                    effort = state.effort?.takeIf { selected?.supportedEfforts?.contains(it) == true }
                        ?: selected?.defaultEffort,
                )
            }

            is CodexAction.ThreadsLoaded -> state.copy(threads = action.threads)

            is CodexAction.ThreadSelected -> restore(state, action)

            is CodexAction.TurnSelected -> state.copy(
                turnId = action.turnId,
                busy = true,
            )

            is CodexAction.Error -> state.copy(
                connectionMessage = action.message,
            )
        }
    }

    private fun restore(state: ConversationState, action: CodexAction.ThreadSelected): ConversationState {
        val items = linkedMapOf<String, StreamItem>()
        var completed = 0
        var lastError: JsonObject? = null
        var lastAgentText: String? = null
        for (turn in action.turns) {
            val finished = turn.string("status") in setOf("completed", "failed", "interrupted")
            if (finished) completed++
            lastError = turn["error"] as? JsonObject ?: lastError
            for (raw in turn.objects("items")) {
                val item = raw.streamItem(turn.string("id"), finished) ?: continue
                items[item.id] = item
                if (item.type == "agentMessage") lastAgentText = item.text
            }
        }
        val active = action.turns.lastOrNull()?.takeIf { it.string("status") == "inProgress" }
        val model = action.model ?: state.model
        return state.copy(
            threadId = action.threadId,
            cwd = action.cwd,
            model = model,
            effort = action.effort ?: if (model == state.model) state.effort
                else state.models.firstOrNull { it.id == model }?.defaultEffort,
            turnId = active?.string("id"),
            busy = active != null || action.active,
            turnCount = completed,
            usage = state.usage.takeIf { state.threadId == action.threadId },
            events = emptyList(),
            items = items,
            lastError = lastError,
            lastAgentText = lastAgentText,
        )
    }

    private fun reduceNotification(state: ConversationState, event: CodexEvent): ConversationState {
        val p = event.params
        if (event.method == "serverRequest/resolved") {
            val id = p["requestId"] as? JsonPrimitive ?: return state
            return reduce(state, CodexAction.RequestResolved(id))
        }
        val thread = p["thread"] as? JsonObject
        val source = p.string("threadId") ?: thread?.string("id")
        if (source != null && state.threadId != null && source != state.threadId) return state
        val turn = p["turn"] as? JsonObject
        val turnId = turn?.string("id") ?: p.string("turnId")
        // A bridge replay can start mid-turn without any thread/started frame.
        // Bind the first scoped event before accepting further thread traffic.
        var next = state.copy(
            threadId = state.threadId ?: source,
            events = (state.events + event).takeLast(MAX_EVENTS),
        )
        when (event.method) {
            "thread/started" -> {
                next = next.copy(
                    threadId = source ?: state.threadId,
                    cwd = thread?.threadCwd()
                        ?: p.string("cwd")
                        ?: state.cwd,
                )
            }

            "turn/started" -> {
                next = next.copy(
                    turnId = turnId ?: state.turnId,
                    busy = true,
                )
            }

            "turn/completed" -> {
                // A completion without a currently selected turn is usually a
                // replay/background notification. Do not let it invent a turn
                // count for the visible conversation.
                if (state.turnId == null) return state
                if (turnId != null && turnId != state.turnId) return state
                val error = turn?.get("error") as? JsonObject
                next = next.copy(
                    turnId = null,
                    busy = false,
                    turnCount = state.turnCount + 1,
                    lastError = error ?: state.lastError,
                )
            }

            "thread/status/changed" -> {
                val type = (p["status"] as? JsonObject)?.string("type")
                next = next.copy(
                    turnId = state.turnId.takeUnless { type == "idle" },
                    busy = when (type) {
                        "active" -> true
                        "idle" -> false
                        else -> state.busy
                    },
                )
            }

            "thread/tokenUsage/updated" -> {
                next = next.copy(usage = TokenUsage.from(p["tokenUsage"] as? JsonObject ?: p))
            }

            "item/started", "item/completed" -> {
                val raw = p["item"] as? JsonObject ?: return next
                val id = raw.string("id") ?: return next
                val old = state.items[id]
                if (old?.completed == true && event.method == "item/started") return next
                val item = raw.streamItem(turnId, event.method == "item/completed", old) ?: return next
                next = next.copy(
                    items = state.items + (id to item),
                    lastAgentText = if (item.type == "agentMessage" && item.text.isNotEmpty()) {
                        item.text
                    } else state.lastAgentText,
                )
            }

            "item/reasoning/textDelta", "item/reasoning/summaryTextDelta", "item/agentMessage/delta",
            "item/commandExecution/outputDelta", "item/plan/delta" -> {
                val id = p.string("itemId") ?: return next
                val delta = p.string("delta") ?: return next
                val type = event.method.substringAfter('/').substringBefore('/')
                val old = state.items[id] ?: StreamItem(id, type, turnId = turnId)
                if (old.completed) return next
                val item = if (type == "commandExecution") {
                    old.copy(output = (old.output + delta).takeLast(MAX_TOOL_OUTPUT))
                } else {
                    old.copy(text = old.text + delta)
                }
                next = next.copy(
                    items = state.items + (id to item),
                    lastAgentText = if (type == "agentMessage") item.text else state.lastAgentText,
                )
            }

            "error" -> {
                next = next.copy(lastError = p["error"] as? JsonObject ?: p)
            }
        }
        return next
    }

}
