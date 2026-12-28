package dev.codexui.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

data class FileEdit(val action: String, val path: String, val target: String?, val diff: String)

internal data class ItemRef(val thread: String, val turn: String, val item: String)

internal fun JsonObject.itemRef(itemId: String? = text("itemId")): ItemRef? {
    return ItemRef(text("threadId") ?: return null, text("turnId") ?: return null, itemId ?: return null)
}

// A partial or unrecognized patch must never appear to be the whole change.
internal fun JsonObject.fileEdits(): List<FileEdit> {
    val rows = this["changes"] as? JsonArray ?: return emptyList()
    return rows.map { raw ->
        val change = raw as? JsonObject ?: return emptyList()
        val kind = change["kind"] as? JsonObject ?: return emptyList()
        val action = when (kind.text("type")) {
            "add" -> "新增"
            "delete" -> "删除"
            "update" -> "修改"
            else -> return emptyList()
        }
        val path = change.text("path") ?: return emptyList()
        val target = kind.text("move_path")
        if (kind["move_path"] != null && kind["move_path"] != JsonNull && target == null) return emptyList()
        val diff = (change["diff"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return emptyList()
        FileEdit(action, path, target, diff)
    }
}

internal fun ServerRequest.invalidRequestCode(): Int? {
    if (method !in approvalMethods && method != USER_INPUT) return -32601
    if (params.itemRef() == null) return -32602
    if (method == USER_INPUT) {
        val blocking = params["isBlocking"] as? JsonPrimitive
        if (blocking == null || blocking.isString || blocking.booleanOrNull == null || questions().isEmpty()) {
            return -32602
        }
    } else {
        val started = params["startedAtMs"] as? JsonPrimitive
        if (started == null || started.isString || started.longOrNull == null) return -32602
    }
    return null
}

internal val ServerRequest.canApprove: Boolean
    get() = when (method) {
        COMMAND_APPROVAL -> {
            val kind = if ("kind" in params) params.text("kind") else "command"
            val network = params["networkApprovalContext"]
            val decisions = params["availableDecisions"]
            kind == "command" && params.text("command") != null &&
                (network == null || network == JsonNull ||
                    (network is JsonObject && network.text("host") != null && network.text("protocol") != null)) &&
                (decisions == null || decisions == JsonNull ||
                    (decisions is JsonArray && JsonPrimitive("accept") in decisions)) &&
                (params["additionalPermissions"] ?: JsonNull) == JsonNull
        }
        FILE_APPROVAL -> changes.isNotEmpty() && (params["grantRoot"] ?: JsonNull) == JsonNull
        else -> false
    }

internal fun ServerRequest.decision(allow: Boolean): JsonObject? {
    if (method !in approvalMethods || (allow && !canApprove)) return null
    return buildJsonObject { put("decision", if (allow) "accept" else "decline") }
}
