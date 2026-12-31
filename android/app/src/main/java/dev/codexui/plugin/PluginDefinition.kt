package dev.codexui.plugin

import kotlinx.serialization.Serializable

/**
 * User-authored automation kept deliberately small: a name, an app-server
 * notification to listen for, and the sandboxed script source.
 */
@Serializable
data class PluginDefinition(
    val id: String,
    val name: String,
    val trigger: String = "manual",
    val enabled: Boolean = false,
    val code: String = "",
    val builtIn: Boolean = false,
    // String keys allow older hosts to ignore unfamiliar surfaces without
    // invalidating the user's entire serialized collection of scripts.
    val shortcuts: Set<String> = emptySet(),
)

internal enum class ShortcutSlot(val key: String, val title: String) {
    DRAWER("drawer", "侧栏"),
    SETTINGS("settings", "设置首页"),
}

internal data class PluginLink(val id: String, val title: String)

internal fun List<PluginDefinition>.links(slot: ShortcutSlot): List<PluginLink> =
    asSequence().filter { it.enabled && it.id.isNotBlank() && slot.key in it.shortcuts }
        .distinctBy { it.id }
        .map { PluginLink(it.id, it.name.trim().ifBlank { "未命名插件" }) }
        .toList()

// Publish scripts and their indexes as one snapshot. Closing a surface drops
// its subscription, not the index. Unvisited surfaces don't build any links.
class PluginCatalog internal constructor(private val scripts: List<PluginDefinition>) : AbstractList<PluginDefinition>() {
    override val size get() = scripts.size
    override fun get(index: Int) = scripts[index]

    internal val drawerLinks by lazy { scripts.links(ShortcutSlot.DRAWER) }
    internal val settingsLinks by lazy { scripts.links(ShortcutSlot.SETTINGS) }
    internal val enabledCount by lazy { scripts.count { it.enabled } }

    // Group only configured triggers. Never cache incoming method names or
    // events, and keep the original order even for plugins with equal names.
    private val handlers by lazy { scripts.asSequence().filter { it.enabled }.groupBy { it.trigger } }
    internal fun handlersFor(method: String): List<PluginDefinition> = handlers[method].orEmpty()
}

object PluginDefaults {
    val triggers = listOf(
        "manual",
        "turn/started",
        "turn/completed",
        "thread/started",
        "thread/tokenUsage/updated",
        "item/completed",
        "error",
    )

    val all = listOf(
        PluginDefinition(
            id = "ctx-report",
            name = "上下文体检",
            trigger = "manual",
            enabled = true,
            builtIn = true,
            code = """
                var w = ctx.window;
                if (w == null) { api.log("还没有用量数据，先发一条消息"); return null; }
                var free = w - ctx.used;
                api.log("窗口 " + w + "，已用 " + ctx.used + "，剩 " + free);
                if (free < 30000) { api.toast("上下文快满了，剩 " + free); }
                return free;
            """.trimIndent(),
        ),
        PluginDefinition(
            id = "auto-handoff",
            name = "自动交接（阈值换会话）",
            trigger = "turn/completed",
            enabled = false,
            builtIn = true,
            code = """
                var threshold = 30000;
                if (ctx.free == null || ctx.free > threshold) return ctx.free;
                var old = ctx.threadId;
                api.log("剩余 " + ctx.free + "，开始交接");
                await api.send("把当前进度、已做的决定、未完成项写成一份简短交接说明，直接输出正文，不要写文件。");
                await api.wait("turn/completed", 180000);
                var next = await api.newThread({});
                await api.archive(old);
                await api.send("接手上一个会话。交接说明：\n" + ctx.lastAgentText, { threadId: next });
                api.toast("已交接，新会话已就绪");
                return next;
            """.trimIndent(),
        ),
        PluginDefinition(
            id = "error-watch",
            name = "报错翻译",
            trigger = "error",
            enabled = true,
            builtIn = true,
            code = """
                var e = ctx.lastError || {};
                var msg = e.message || "";
                if (msg.indexOf("429") >= 0) api.toast("限流或并发满了，先停一会儿");
                else if (msg.indexOf("503") >= 0) api.toast("站点算力紧张，稍后再试");
                else if (msg) api.toast(msg);
                api.log("错误：" + msg);
                return msg;
            """.trimIndent(),
        ),
        PluginDefinition(
            id = "turn-counter",
            name = "轮数统计",
            trigger = "turn/completed",
            enabled = false,
            builtIn = true,
            code = """
                var n = api.get("turns") || 0;
                n = n + 1;
                api.set("turns", n);
                if (n >= 90) api.log("已 " + n + " 轮，建议准备交接");
                return n;
            """.trimIndent(),
        ),
    )
}
