package dev.codexui.transport

import dev.codexui.domain.FILE_APPROVAL
import dev.codexui.domain.FileEdit
import dev.codexui.domain.ItemRef
import dev.codexui.domain.ServerRequest
import dev.codexui.domain.fileEdits
import dev.codexui.domain.itemRef
import dev.codexui.domain.text
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One connection, accessed under the socket lock. Never stores user replies. */
internal class ServerRequestInbox {
    class ConflictingId : IllegalStateException("后端重复使用待处理请求 ID，请重新连接")

    private val active = mutableMapOf<JsonPrimitive, ServerRequest>()
    private val retired = mutableSetOf<JsonPrimitive>()
    private val patches = linkedMapOf<ItemRef, List<FileEdit>>()

    fun receive(request: ServerRequest): ServerRequest? {
        if (request.id in retired) return null
        val previous = active[request.id]
        if (previous != null) {
            if (previous.method == request.method && previous.params == request.params) return null
            // No response can unambiguously target either action now.
            retire(request.id)
            throw ConflictingId()
        }
        val entry = if (request.method == FILE_APPROVAL) {
            request.copy(changes = request.params.itemRef()?.let { patches[it] }.orEmpty())
        } else request
        active[entry.id] = entry
        return entry
    }

    // Check identity, not structural equality: a reconnect or patch update
    // invalidates callbacks from the dialog that was on screen before it.
    fun isCurrent(request: ServerRequest): Boolean = active[request.id] === request

    fun retire(id: JsonPrimitive) {
        active.remove(id)
        retired.add(id)
    }

    private fun expire(matches: (ItemRef) -> Boolean): List<CodexMessage> {
        patches.keys.removeAll(matches)
        val ended = active.values.filter { it.params.itemRef()?.let(matches) == true }
        return ended.map {
            retire(it.id)
            CodexMessage.RequestExpired(it.id)
        }
    }

    fun observe(note: CodexMessage.Notification): List<CodexMessage> {
        val p = note.params
        if (note.method == "serverRequest/resolved") {
            val id = p["requestId"] as? JsonPrimitive ?: return emptyList()
            val thread = p.text("threadId") ?: return emptyList()
            if (active[id]?.params?.text("threadId") == thread) retire(id)
            return emptyList()
        }
        if (note.method == "thread/archived" || note.method == "thread/deleted") {
            val thread = p.text("threadId") ?: return emptyList()
            return expire { it.thread == thread }
        }
        if (note.method == "turn/completed") {
            val thread = p.text("threadId") ?: return emptyList()
            val turn = (p["turn"] as? JsonObject)?.text("id") ?: return emptyList()
            return expire { it.thread == thread && it.turn == turn }
        }
        val key: ItemRef
        val edits: List<FileEdit>
        when (note.method) {
            "item/started", "item/completed" -> {
                val item = p["item"] as? JsonObject ?: return emptyList()
                key = p.itemRef(item.text("id")) ?: return emptyList()
                if (note.method == "item/completed") return expire { it == key }
                if (item.text("type") != "fileChange") return emptyList()
                edits = item.fileEdits()
            }
            "item/fileChange/patchUpdated" -> {
                key = p.itemRef() ?: return emptyList()
                edits = p.fileEdits()
            }
            else -> return emptyList()
        }
        patches.remove(key)
        if (edits.isNotEmpty()) patches[key] = edits
        if (patches.size > 64) patches.remove(patches.keys.first())
        return active.values.filter {
            it.method == FILE_APPROVAL && it.params.itemRef() == key && it.changes != edits
        }.map { previous ->
            val updated = previous.copy(changes = edits)
            active[updated.id] = updated
            CodexMessage.Request(updated)
        }
    }
}
