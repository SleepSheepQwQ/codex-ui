package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.CodexEvent
import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.StreamText
import dev.codexui.domain.ThreadOperation
import dev.codexui.domain.ThreadSummary
import dev.codexui.domain.blocking
import dev.codexui.domain.objects
import dev.codexui.domain.streamItem
import dev.codexui.domain.string
import dev.codexui.domain.text
import dev.codexui.domain.threadCwd
import dev.codexui.domain.withEvent
import dev.codexui.domain.withItem
import dev.codexui.domain.withToolOutput
import dev.codexui.domain.TokenUsage
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure app-server event reducer. No Compose or networking code belongs here.
 * This is the single place where wire events become conversation state.
 */
object CodexReducer {
    fun reduce(state: ConversationState, action: CodexAction): ConversationState {
        return when (action) {
            is CodexAction.SocketStateChanged -> state.copy(
                connection = action.status,
                connectionMessage = action.message,
            )

            is CodexAction.ConnectionLost -> state.copy(
                connection = ConnectionStatus.ERROR,
                connectionMessage = action.message,
                requests = emptyList(),
                submitting = false,
                awaitingTurn = false,
                loadingHistory = false,
                loadingThreads = false,
                loadingModels = false,
                creatingThread = false,
                batchRunning = false,
                busy = false,
                turnId = null,
            )

            is CodexAction.Notification -> reduceNotification(state, action.event)

            is CodexAction.RequestReceived -> {
                val pending = state.requests.toMutableList()
                val index = pending.indexOfFirst { it.id == action.request.id }
                if (index < 0) pending.add(action.request) else pending[index] = action.request
                // A deferred, non-blocking question must not hide the next approval.
                state.copy(requests = pending.sortedByDescending { it.blocking })
            }

            is CodexAction.RequestResolved -> state.copy(
                requests = state.requests.filterNot { it.id == action.id },
            )

            is CodexAction.ModelsLoaded -> {
                // Automatic recovery may finish before model/list.
                state.threadId?.let { state.threadChoices[it] }?.availableIn(action.models)?.let {
                    return state.copy(models = action.models, model = it.model, effort = it.effort)
                }
                if (state.threadId != null && state.model != null && action.models.none { it.id == state.model }) {
                    return state.copy(models = action.models)
                }
                val selected = action.models.firstOrNull { it.id == state.model }
                    ?: action.models.firstOrNull { it.isDefault } ?: action.models.firstOrNull()
                state.copy(
                    models = action.models,
                    model = selected?.id,
                    effort = state.effort?.takeIf { selected?.supportedEfforts?.contains(it) == true }
                        ?: selected?.defaultEffort,
                )
            }

            is CodexAction.ThreadsLoaded -> mergePage(state, action)

            is CodexAction.ThreadRemoved -> {
                val id = action.id
                val remaining = state.copy(
                    newThreads = state.newThreads.filterNot { it.id == id },
                    threads = state.threads.filterNot { it.id == id },
                    retainedThreadIds = state.retainedThreadIds - id,
                    checkedThreads = state.checkedThreads.toPersistentSet().remove(id),
                    threadFailures = state.threadFailures - id,
                    threadChoices = if (action.operation == ThreadOperation.DELETE) state.threadChoices - id
                        else state.threadChoices,
                    requests = state.requests.filterNot { it.params.string("threadId") == id },
                )
                if (id != state.threadId) return remaining
                val fallback = state.models.firstOrNull { it.isDefault } ?: state.models.firstOrNull()
                remaining.copy(
                    threadId = null, threadTitle = null, cwd = null, turnId = null, busy = false, awaitingTurn = false,
                    model = fallback?.id, effort = fallback?.defaultEffort,
                    turnCount = 0, finishedTurns = emptyMap(), lastFinishedTurnId = null,
                    lastTurnStatus = null, historyCursor = null, loadingHistory = false,
                    events = emptyList(), items = emptyMap(), lastError = null, lastReply = null,
                    usage = null, resumeFailed = false,
                )
            }

            is CodexAction.ThreadSelected -> {
                val selected = restore(state, action)
                val created = action.createdThread ?: return selected
                if (state.findThread(created.id) != null) return selected
                selected.copy(newThreads = listOf(created) + state.newThreads)
            }

            is CodexAction.OlderTurns -> {
                if (action.threadId != state.threadId || state.historyCursor != action.cursor) return state
                val earlier = restore(ConversationState(), CodexAction.ThreadSelected(
                    threadId = action.threadId,
                    turns = action.turns.filterNot {
                        val id = it.string("id")
                        id == null || id == state.turnId || id in state.finishedTurnIds
                    },
                ))
                state.copy(
                    items = earlier.items.toPersistentMap().putAll(state.items),
                    turnCount = state.turnCount + earlier.finishedTurns.size,
                    finishedTurns = earlier.finishedTurns + state.finishedTurns,
                    loadingHistory = false,
                    historyCursor = action.nextCursor,
                )
            }

            is CodexAction.TurnSelected -> {
                if (action.threadId != state.threadId || action.turnId in state.finishedTurnIds ||
                    state.turnId != null) return state
                state.copy(turnId = action.turnId, busy = true, awaitingTurn = false, lastReply = null,
                    lastError = null, lastTurnStatus = null)
            }

            is CodexAction.Error -> state.copy(
                connectionMessage = action.message,
            )
        }
    }

    private fun mergePage(state: ConversationState, page: CodexAction.ThreadsLoaded): ConversationState {
        // Index only the incoming page. The first occurrence determines order,
        // later sparse updates take precedence over both it and the old row.
        val incoming = linkedMapOf<String, ThreadSummary>()
        for (row in page.threads) {
            incoming[row.id] = row.withFallback(incoming[row.id])
        }
        val pending = mutableListOf<ThreadSummary>()
        for (local in state.newThreads) {
            val indexed = incoming[local.id]
            if (indexed == null) pending.add(local)
            else incoming[local.id] = indexed.withFallback(local)
        }
        val rows = ArrayList<ThreadSummary>(incoming.size + if (page.append) state.threads.size else 0)
        val retained = mutableListOf<ThreadSummary>()
        var title = state.threadTitle
        fun addListed(row: ThreadSummary) {
            rows.add(row)
            if (row.id == state.threadId) title = row.name ?: row.preview ?: title
        }
        for (old in state.threads) {
            if (page.append && old.id !in state.retainedThreadIds) {
                // An overlapping page updates this slot instead of moving it.
                val updated = incoming.remove(old.id)?.withFallback(old)
                addListed(if (updated == null || updated == old) old else updated)
            } else {
                val indexed = incoming[old.id]
                if (indexed != null) incoming[old.id] = indexed.withFallback(old)
                else if (old.id in state.checkedThreads) retained.add(old)
            }
        }
        for (row in incoming.values) addListed(row)
        // Checked rows not yet encountered in the new ordering stay at the end.
        rows.addAll(retained)
        return state.copy(
            threadTitle = title,
            newThreads = pending,
            threads = rows,
            retainedThreadIds = retained.mapTo(mutableSetOf()) { it.id },
            threadsCursor = page.nextCursor,
            loadingThreads = false,
        )
    }

    private fun restore(state: ConversationState, action: CodexAction.ThreadSelected): ConversationState {
        val items = persistentMapOf<String, StreamItem>().builder()
        val completed = linkedMapOf<String, String?>()
        var lastError: JsonObject? = null
        var lastReply: StreamText? = null
        for (turn in action.turns) {
            val status = turn.string("status")
            val finished = status == "completed" || status == "failed" || status == "interrupted"
            if (finished) turn.string("id")?.let { completed[it] = status }
            lastError = turn["error"] as? JsonObject
            lastReply = null
            for (raw in turn.objects("items")) {
                val item = raw.streamItem(turn.string("id"), finished) ?: continue
                items[item.key] = item
                if (item.type == "agentMessage") lastReply = item.body
            }
        }
        val active = action.turns.lastOrNull()?.takeIf { it.string("status") == "inProgress" }
        val choice = state.threadChoices[action.threadId]?.availableIn(state.models)
        val summary = action.createdThread ?: state.findThread(action.threadId)
        val model = choice?.model ?: action.model ?: state.models.firstOrNull { it.isDefault }?.id
            ?: state.models.firstOrNull()?.id
        return state.copy(
            threadId = action.threadId,
            threadTitle = summary?.name ?: action.threadTitle ?: summary?.preview,
            resumeFailed = false,
            cwd = action.cwd,
            model = model,
            effort = if (choice != null) choice.effort
                else action.effort ?: state.models.firstOrNull { it.id == model }?.defaultEffort,
            turnId = active?.string("id"),
            busy = active != null || action.active,
            awaitingTurn = false,
            turnCount = completed.size,
            finishedTurns = completed,
            lastFinishedTurnId = completed.keys.lastOrNull(),
            lastTurnStatus = action.turns.lastOrNull()?.string("status"),
            historyCursor = action.historyCursor,
            loadingHistory = false,
            usage = state.usage.takeIf { state.threadId == action.threadId },
            events = emptyList(),
            items = items.build(),
            lastError = lastError,
            lastReply = lastReply,
        )
    }

    private fun reduceNotification(state: ConversationState, event: CodexEvent): ConversationState {
        val p = event.params
        if (event.method == "serverRequest/resolved") {
            val id = p["requestId"] as? JsonPrimitive ?: return state
            val threadId = p.text("threadId") ?: return state
            if (state.requests.none { it.id == id && it.params.text("threadId") == threadId }) return state
            return reduce(state, CodexAction.RequestResolved(id))
        }
        val thread = p["thread"] as? JsonObject
        val source = event.threadId
        if (source != null && state.threadId != null && source != state.threadId) return state
        val turn = p["turn"] as? JsonObject
        val turnId = turn?.string("id") ?: p.string("turnId")
            ?: state.turnId.takeIf { event.method.startsWith("item/") }
        if (turnId != null && turnId in state.finishedTurnIds &&
            (event.method.startsWith("turn/") || event.method == "error" ||
                event.method.startsWith("item/") && event.method != "item/completed")
        ) return state
        if (turnId != null && state.turnId != null && state.turnId != turnId &&
            (event.method.startsWith("item/") || event.method == "thread/tokenUsage/updated" ||
                event.method == "error" || event.method == "turn/started")
        ) return state
        if (event.method == "thread/tokenUsage/updated" && turnId != null &&
            turnId in state.finishedTurnIds && turnId != state.lastFinishedTurnId) return state
        // A history/replay snapshot can start mid-turn without a thread/started frame.
        // Bind the first scoped event before accepting further thread traffic.
        var next = state.copy(
            threadId = state.threadId ?: source,
            events = state.events.withEvent(event),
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
                if (turnId != null && turnId == state.turnId) return next
                next = next.copy(
                    turnId = turnId ?: state.turnId,
                    busy = true,
                    awaitingTurn = false,
                    lastError = null,
                    lastReply = null,
                    lastTurnStatus = null,
                )
            }

            "turn/completed" -> {
                val id = turnId ?: state.turnId ?: return state
                if (state.turnId != id && !(state.turnId == null && (state.awaitingTurn || state.busy) &&
                        source != null && source == state.threadId)) return state
                var items = state.items
                var agent = state.lastReply.takeIf { id == state.turnId }
                for (raw in turn?.objects("items").orEmpty()) {
                    val itemId = raw.string("id") ?: continue
                    val item = raw.streamItem(id, true, items[StreamItem.keyFor(id, itemId)]) ?: continue
                    items = items.withItem(item)
                    if (item.type == "agentMessage") agent = item.body
                }
                // Iterate the snapshot after applying authoritative final items,
                // not the pre-completion text that those items may have replaced.
                for (value in items.values) {
                    if (value.turnId == id && !value.completed) items = items.withItem(value.copy(completed = true))
                }
                val error = turn?.get("error") as? JsonObject
                val status = turn?.string("status")
                next = next.copy(
                    turnId = null,
                    busy = false,
                    awaitingTurn = false,
                    turnCount = state.turnCount + 1,
                    finishedTurns = state.finishedTurns + (id to status),
                    lastFinishedTurnId = id,
                    lastTurnStatus = status,
                    items = items,
                    lastReply = agent,
                    lastError = error,
                )
            }

            "thread/status/changed" -> {
                val type = (p["status"] as? JsonObject)?.string("type")
                next = next.copy(
                    // An idle notification can precede the turn's authoritative terminal event.
                    busy = when (type) {
                        "active" -> true
                        "idle" -> state.turnId != null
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
                val old = state.items[StreamItem.keyFor(turnId, id)]
                if (old?.completed == true && event.method == "item/started") return next
                val item = raw.streamItem(turnId, event.method == "item/completed", old) ?: return next
                next = next.copy(
                    items = state.items.withItem(item),
                    lastReply = if (item.type == "agentMessage" && item.body.length > 0 &&
                        (turnId == null || turnId !in state.finishedTurnIds)) {
                        item.body
                    } else state.lastReply,
                )
            }

            "item/reasoning/textDelta", "item/reasoning/summaryTextDelta", "item/agentMessage/delta",
            "item/commandExecution/outputDelta", "item/fileChange/outputDelta", "item/plan/delta" -> {
                val id = p.string("itemId") ?: return next
                val delta = p.string("delta") ?: return next
                val type = when (event.method) {
                    "item/agentMessage/delta" -> "agentMessage"
                    "item/commandExecution/outputDelta" -> "commandExecution"
                    "item/fileChange/outputDelta" -> "fileChange"
                    "item/plan/delta" -> "plan"
                    else -> "reasoning"
                }
                val key = StreamItem.keyFor(turnId, id)
                val previous = state.items[key]
                val old = previous ?: StreamItem(id, type, turnId = turnId)
                if (old.completed) return next
                val item = if (type == "commandExecution" || type == "fileChange") {
                    old.withToolOutput(delta, append = true)
                } else {
                    old.copy(body = old.body.append(delta))
                }
                next = next.copy(
                    items = state.items.withItem(item, key, previous),
                    lastReply = if (type == "agentMessage") item.body else state.lastReply,
                )
            }

            "error" -> {
                next = next.copy(lastError = p["error"] as? JsonObject ?: p)
            }
        }
        return next
    }

}
