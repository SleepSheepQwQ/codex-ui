package dev.codexui.ui.settings

import kotlin.math.roundToInt

// Names are preference keys. Never use translated labels or list positions as IDs.
internal enum class Element(val label: String) {
    USER("用户消息"), REPLY("Codex 正文"), SPEAKER("消息署名"), ACTIVITY("过程条"),
    REASONING("推理"), COMMAND("命令"), FILES("文件变更"), PLAN("计划"),
    TOOLS("搜索与工具调用"), OUTPUT("工具输出"), INPUT("消息输入框"), SEND("发送 / 中断按钮"),
    USAGE("回合与用量"), NOTICE("提示与警告"), TITLE("顶栏标题"), STATUS("连接状态点"),
    DRAWER("菜单按钮"), NEW("抽屉 · 新建对话"), HISTORY("抽屉 · 对话列表"),
    CONNECTION_BUTTON("抽屉 · 连接管理"), SETTINGS_BUTTON("抽屉 · 设置"),
    PLUGINS_BUTTON("抽屉 · 插件"), BACK("返回按钮"),
    ENDPOINT("连接地址"), TOKEN("令牌输入框"), CONNECT("连接 / 断开按钮"),
    LIST_HEADER("会话分区标题"), THREAD("会话标题"), DIRECTORY("工作目录"),
    CHECK("会话勾选框"), ACTIONS("列表操作按钮"), MENU("会话菜单按钮"), PREVIEW("预览按钮"),
    DROPDOWN("下拉菜单"), DIALOG("会话弹窗"), SETTINGS("设置内容"), MODEL("模型选择"),
    EFFORT("思考档位"), PLUGINS("插件管理"), SCRIPT("脚本编辑器"), LOG("运行日志"),
    APPROVAL("审批与提问"), ANSWER("回答输入框"),
}

internal const val MIN_PERCENT = 80
internal const val MAX_PERCENT = 130
internal const val STEP = 5

internal fun percent(value: Int): Int =
    (value.coerceIn(MIN_PERCENT, MAX_PERCENT) / STEP.toFloat()).roundToInt() * STEP

internal data class DisplayScale(
    val adaptive: Boolean = false,
    val linked: Boolean = true,
    val controls: Int = 100,
    val text: Int = 100,
    val overrides: Map<Element, Int> = emptyMap(),
    val renderMarkdown: Boolean = true,
) {
    val summary: String get() {
        val mode = when {
            adaptive -> "自适应"
            controls == 100 && text == 100 && overrides.isEmpty() -> "标准"
            else -> "自定义"
        }
        val scale = if (text == controls) "$controls%" else "文字 $text% · 控件 $controls%"
        return "$mode · $scale · " + if (renderMarkdown) "Markdown" else "原文"
    }

    fun withControls(value: Int) = copy(
        adaptive = false, controls = percent(value), text = if (linked) percent(value) else text,
    )

    fun withLink(enabled: Boolean) = copy(linked = enabled, text = if (enabled) controls else text)

    fun local(element: Element) = overrides[element] ?: 100

    fun withLocal(element: Element, value: Int): DisplayScale {
        val size = percent(value)
        return copy(overrides = if (size == 100) overrides - element else overrides + (element to size))
    }

    // Adaptive mode tightens chrome, not text. Leave manual settings intact.
    fun resolve(width: Int, height: Int, fontScale: Float): DisplayScale {
        if (!adaptive) return this
        val size = when {
            width < 360 || height < 360 -> 90
            width < 400 || height < 480 || fontScale > 1.2f -> 95
            else -> 100
        }
        return copy(controls = size, text = 100)
    }

    fun factor(element: Element? = null) = (element?.let(::local) ?: 100) / 100f

    fun encode(): Map<String, Int> = buildMap {
        put("adaptive", if (adaptive) 1 else 0)
        put("linked", if (linked) 1 else 0)
        put("controls", controls)
        put("text", text)
        put("renderMarkdown", if (renderMarkdown) 1 else 0)
        overrides.forEach { (element, value) -> put(element.name, value) }
    }

    companion object {
        fun decode(values: Map<String, *>): DisplayScale {
            fun read(key: String) = percent(values[key] as? Int ?: 100)
            val linked = values["linked"] != 0
            val controls = read("controls")
            return DisplayScale(
                adaptive = values["adaptive"] == 1, linked = linked, controls = controls,
                text = if (linked) controls else read("text"),
                renderMarkdown = values["renderMarkdown"] != 0,
                overrides = Element.values().associateWith { read(it.name) }.filterValues { it != 100 },
            )
        }
    }
}
