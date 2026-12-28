package dev.codexui.plugin

/**
 * `api.call` is deliberately read-only. Mutating operations have dedicated
 * host methods with fixed parameter construction, so a nested object cannot
 * smuggle approval, config, or permission fields into the app-server call.
 */
internal object PluginCallPolicy {
    private val parameters = mapOf(
        "thread/list" to setOf("cursor", "limit", "sortDirection"),
        "thread/read" to setOf("threadId", "includeTurns"),
        "thread/turns/list" to setOf("threadId", "cursor", "limit", "sortDirection", "itemsView"),
        "thread/items/list" to setOf("threadId", "turnId", "cursor", "limit", "sortDirection"),
        "model/list" to setOf("cursor", "limit"),
        "modelProvider/list" to emptySet(),
        "account/read" to emptySet(),
        "account/usage/read" to emptySet(),
        "account/rateLimits/read" to emptySet(),
        "skills/list" to emptySet(),
        "hooks/list" to emptySet(),
        "mcpServerStatus/list" to emptySet(),
    )

    fun validate(method: String, keys: Set<String>) {
        val allowed = parameters[method]
            ?: error("不允许调用 $method（只开放只读会话、模型和用量方法）")
        val unknown = keys - allowed
        check(unknown.isEmpty()) {
            "调用 $method 含不允许的参数：${unknown.sorted().joinToString()}"
        }
    }
}
