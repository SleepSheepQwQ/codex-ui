package dev.codexui.state

import dev.codexui.domain.CodexAction
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ModelOption
import dev.codexui.domain.ThreadOperation
import dev.codexui.domain.string
import dev.codexui.domain.threadSelection
import dev.codexui.domain.threadSummary
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal data class Page(val rows: List<JsonObject>, val next: String?)

/** Stateless requests shared by the live UI and protocol tests. No calls create a thread implicitly. */
internal class ChatApi(private val rpc: suspend (String, JsonObject, Long) -> JsonElement?) {
    private suspend fun page(
        method: String,
        cursor: String?,
        limit: Int = 100,
        extra: JsonObject = JsonObject(emptyMap()),
    ): Page {
        val reply = rpc(method, buildJsonObject {
            extra.forEach { (key, value) -> put(key, value) }
            put("limit", limit)
            cursor?.let { put("cursor", it) }
        }, 30_000)
        val obj = reply as? JsonObject
        val data = reply as? JsonArray ?: (obj?.get("data") as? JsonArray)
            ?: error("$method 未返回分页数据")
        val next = obj?.cursor("nextCursor")
        check(next == null || next != cursor) { "$method 分页游标未前进" }
        return Page(data.map { it as? JsonObject ?: error("$method 分页记录格式错误") }, next)
    }

    private fun JsonObject.cursor(key: String): String? = when (val value = this[key]) {
        null, JsonNull -> null
        else -> (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotEmpty() } ?: error("无效的分页游标：$key")
    }

    private suspend fun allPages(method: String, extra: JsonObject): List<JsonObject> {
        val seen = mutableSetOf<String>()
        val rows = mutableListOf<JsonObject>()
        var cursor: String? = null
        do {
            val page = page(method, cursor, extra = extra)
            rows += page.rows
            cursor = page.next
            check(cursor == null || seen.add(cursor)) { "$method 分页游标重复" }
        } while (cursor != null)
        return rows
    }

    suspend fun models(): List<ModelOption> =
        allPages("model/list", JsonObject(emptyMap())).mapNotNull { row ->
            val model = row.string("model") ?: row.string("id") ?: return@mapNotNull null
            val efforts = (row["supportedReasoningEfforts"] as? JsonArray).orEmpty().mapNotNull {
                (it as? JsonObject)?.string("reasoningEffort") ?: (it as? JsonPrimitive)?.contentOrNull
            }.distinct()
            ModelOption(
                id = model,
                displayName = row.string("displayName") ?: model,
                isDefault = (row["isDefault"] as? JsonPrimitive)?.booleanOrNull == true,
                supportedEfforts = efforts,
                defaultEffort = row.string("defaultReasoningEffort")?.takeIf { it in efforts },
                // TUI 使用当前模型的 serviceTiers[].name，不是请求中的档位 ID。
                serviceTierNames = (row["serviceTiers"] as? JsonArray).orEmpty().asSequence()
                    .take(32).mapNotNull { tier ->
                        val name = (tier as? JsonObject)?.get("name") as? JsonPrimitive
                        name?.takeIf { it.isString }?.content?.takeIf {
                            it.length in 1..64 && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' }
                        }?.lowercase()
                    }.distinct().toList(),
            )
        }.distinctBy { it.id }

    suspend fun threads(cursor: String?): CodexAction.ThreadsLoaded {
        val page = page("thread/list", cursor)
        val rows = page.rows.map { it.threadSummary() }
        return CodexAction.ThreadsLoaded(rows, page.next, append = cursor != null)
    }

    suspend fun removeThread(id: String, operation: ThreadOperation) {
        require(id.isNotBlank())
        val result = rpc(operation.method, buildJsonObject { put("threadId", id) }, 30_000)
        check(result is JsonObject && result.isEmpty()) { "${operation.label}结果未知，请刷新核对" }
    }

    suspend fun history(threadId: String, cursor: String?, limit: Int = 20): Page {
        val page = page("thread/turns/list", cursor, limit, buildJsonObject {
            put("threadId", threadId)
            put("sortDirection", "desc")
            put("itemsView", "full")
        })
        val turns = page.rows.distinctBy { it.string("id") ?: error("历史回合缺少 ID") }.map { turn ->
            val id = checkNotNull(turn.string("id"))
            if (turn.string("itemsView") in setOf("notLoaded", "summary")) {
                val entries = allPages("thread/items/list", buildJsonObject {
                    put("threadId", threadId)
                    put("turnId", id)
                    put("sortDirection", "asc")
                })
                val items = entries.map {
                    check(it.string("turnId") == id) { "返回的回合 ID 不匹配" }
                    it["item"] as? JsonObject ?: error("历史条目格式错误")
                }
                JsonObject(turn + ("items" to JsonArray(items)) + ("itemsView" to JsonPrimitive("full")))
            } else {
                check(turn["items"] is JsonArray) { "历史回合缺少条目" }
                turn
            }
        }
        return Page(turns.asReversed(), page.next)
    }

    suspend fun open(threadId: String, preview: Boolean): CodexAction.ThreadSelected {
        val method = if (preview) "thread/read" else "thread/resume"
        val reply = rpc(method, buildJsonObject {
            put("threadId", threadId)
            if (preview) put("includeTurns", false) else put("excludeTurns", true)
        }, 30_000) as? JsonObject ?: error("未返回会话")
        val selected = reply.threadSelection(threadId)
        val anchor = if (preview) null else reply.cursor("turnsBackwardsCursor")
        val page = history(threadId, anchor, if (preview) 3 else 20)
        return selected.copy(turns = page.rows, historyCursor = page.next)
    }

    suspend fun start(state: ConversationState): CodexAction.ThreadSelected {
        val reply = rpc("thread/start", buildJsonObject {
            state.cwd?.let { put("cwd", it) }
            state.model?.let { put("model", it) }
            state.effort?.let { put("config", buildJsonObject { put("model_reasoning_effort", it) }) }
        }, 60_000) as? JsonObject ?: error("新建会话失败")
        val selection = reply.threadSelection()
        val cwd = selection.cwd ?: state.cwd
        return selection.copy(
            cwd = cwd,
            createdThread = (reply.getValue("thread") as JsonObject).threadSummary().copy(cwd = cwd),
            model = state.model ?: selection.model,
            effort = if (state.model != null) state.effort else selection.effort,
        )
    }

    suspend fun send(state: ConversationState, text: String): CodexAction.TurnSelected {
        val threadId = checkNotNull(state.threadId) { "尚未选择会话" }
        val steer = state.busy
        val method = if (steer) "turn/steer" else "turn/start"
        val reply = rpc(method, buildJsonObject {
            put("threadId", threadId)
            put("input", buildJsonArray {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", text)
                })
            })
            if (steer) {
                put("expectedTurnId", checkNotNull(state.turnId) { "活动回合尚未同步" })
            } else {
                state.model?.let { put("model", it) }
                state.effort?.let { put("effort", it) }
                state.cwd?.let { put("cwd", it) }
            }
        }, 60_000) as? JsonObject ?: error("发送结果未知，请先核对会话")
        val id = if (steer) reply.string("turnId") else (reply["turn"] as? JsonObject)?.string("id")
        check(!id.isNullOrBlank() && (!steer || id == state.turnId)) { "回合未确认，请先核对会话" }
        return CodexAction.TurnSelected(id, threadId)
    }

    suspend fun interrupt(state: ConversationState) {
        rpc("turn/interrupt", buildJsonObject {
            put("threadId", checkNotNull(state.threadId))
            put("turnId", checkNotNull(state.turnId))
        }, 15_000)
    }
}
