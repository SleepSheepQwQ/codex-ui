package dev.codexui.transport

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Frames spoken by server.mjs. The bridge deliberately keeps the app-server
 * JSON-RPC payload opaque so new app-server fields survive a native client
 * update without requiring a matching APK release.
 */
sealed interface BridgeMessage {
    data class Result(
        val id: Long,
        val result: JsonElement?,
    ) : BridgeMessage

    data class Error(
        val id: Long?,
        val message: String,
        val data: JsonElement? = null,
    ) : BridgeMessage

    data class Note(
        val method: String,
        val params: JsonObject,
    ) : BridgeMessage

    data class Request(
        val id: JsonPrimitive,
        val method: String,
        val params: JsonObject,
    ) : BridgeMessage

    data class Closed(val reason: String) : BridgeMessage

    data class Bridge(
        val state: String,
        val pid: Long? = null,
        val cwd: String? = null,
        val code: Int? = null,
        val signal: String? = null,
    ) : BridgeMessage
}
