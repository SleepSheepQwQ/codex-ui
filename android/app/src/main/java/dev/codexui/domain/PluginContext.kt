package dev.codexui.domain

import kotlinx.serialization.json.JsonObject

/**
 * Read-only projection exposed to the future native plugin runtime.
 *
 * Keeping this separate from Compose state prevents plugins from depending on
 * UI implementation details and makes the ctx.* contract testable on the JVM.
 */
data class PluginContext(
    val threadId: String?,
    val turnId: String?,
    val model: String?,
    val effort: String?,
    val cwd: String?,
    val busy: Boolean,
    val window: Long?,
    val used: Long?,
    val free: Long?,
    val usedPercent: Double?,
    val usedTotal: Long?,
    val output: Long?,
    val cached: Long?,
    val turns: Int?,
    val lastError: JsonObject?,
    val lastAgentText: String?,
    val models: List<String>,
    val event: CodexEvent?,
)

fun ConversationState.toPluginContext(event: CodexEvent? = events.lastOrNull()): PluginContext {
    val currentUsage = usage
    return PluginContext(
        threadId = threadId,
        turnId = turnId,
        model = model,
        effort = effort,
        cwd = cwd,
        busy = busy,
        window = currentUsage?.modelContextWindow,
        used = currentUsage?.lastInputTokens,
        free = currentUsage?.freeTokens,
        usedPercent = currentUsage?.usedPercent,
        usedTotal = currentUsage?.totalTokens,
        output = currentUsage?.outputTokens,
        cached = currentUsage?.lastCachedInputTokens,
        turns = knownTurnCount,
        lastError = lastError,
        lastAgentText = lastAgentText,
        models = models.map { it.id },
        event = event,
    )
}
