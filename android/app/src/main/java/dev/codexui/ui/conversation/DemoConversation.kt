package dev.codexui.ui.conversation

import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem
import dev.codexui.domain.ThreadSummary

// Local display data only. No RPC frames, ViewModel, plugin events or real commands.
internal object DemoConversation {
    private const val turn = "timer"
    const val threadId = "offline-demo"
    private const val reply = "## 已修复倒计时\n\n原来靠界面刷新来扣秒，切到后台就停了。\n\n" +
        "- `Timer.kt` 改为按**结束时间**计算。\n- 倒计时 60 秒，切到后台 10 秒再回来，屏幕显示 50 秒。"
    private const val replyStart = 3
    val lastFrame = replyStart + (reply.length - 1) / 2

    fun delayMillis(frame: Int) = if (frame < replyStart) 1_200L else 150L

    fun snapshot(frame: Int, interrupted: Boolean): ConversationState {
        val finished = frame >= lastFrame
        val outcome = when {
            finished -> "completed"
            interrupted -> "interrupted"
            else -> null
        }
        val items = buildList {
            add(StreamItem("question", "userMessage", "切到后台，倒计时就停了。帮我修一下。", turn, completed = true))
            add(StreamItem(
                "test", "commandExecution", "./gradlew test --tests TimerTest", turn,
                completed = frame >= 2 || interrupted,
                status = if (interrupted && frame < 2) "interrupted" else null,
                output = buildString {
                    append("后台停留 10 秒：预期 50 秒，实际 60 秒")
                    if (frame >= 1) append("\n修正：按结束时间计算剩余秒数")
                    if (frame >= 2) append("\n再次测试：实际 50 秒 · 通过")
                },
            ))
            if (frame >= 1) add(StreamItem("edit", "fileChange", "Timer.kt · 修正剩余时间", turn, completed = true))
            if (frame >= replyStart) add(StreamItem(
                "reply", "agentMessage", reply.take(2 * (frame - replyStart + 1)), turn,
                completed = outcome != null,
            ))
        }
        return ConversationState(
            threadId = threadId, turnCount = 1,
            turnId = if (outcome == null) turn else null,
            busy = outcome == null, lastTurnStatus = outcome,
            finishedTurns = if (outcome == null) emptyMap() else mapOf(turn to outcome),
            items = items.associateBy { it.key },
        )
    }
}

// Created only when the sample list is opened. Build message bodies on preview, not per row.
internal object DemoHistory {
    val pending = listOf(
        ThreadSummary(DemoConversation.threadId, "当前回放 · 倒计时"),
        ThreadSummary("format", "Markdown · 代码与表格"),
    )
    val ready = buildList {
        add(ThreadSummary("failure", "失败示例 · 后台计时测试"))
        for (n in 4..200) add(ThreadSummary("case-$n", "示例 $n · 检查计时器切换到后台再返回后的剩余时间", cwd = "示例项目 / Timer"))
    }

    fun preview(thread: ThreadSummary, playback: ConversationState): ConversationState {
        if (thread.id == DemoConversation.threadId) return playback
        val failed = thread.id == "failure"
        val status = if (failed) "failed" else "completed"
        val turn = "sample"
        val reply = when (thread.id) {
            "format" -> "### 计算剩余秒数\n\n```kotlin\nval left = (endSeconds - nowSeconds).coerceAtLeast(0)\n```\n\n" +
                "| 后台时间 | 修复前 | 修复后 |\n| --- | ---: | ---: |\n| 10 秒 | 60 秒 | **50 秒** |\n| 65 秒 | 60 秒 | 0 秒 |"
            "failure" -> "**计时测试未通过。**\n\n> 切回前台后，倒计时没有减少。"
            else -> {
                val seconds = thread.id.removePrefix("case-").toInt()
                "倒计时 **300 秒**，在后台停留 $seconds 秒后，还剩 **${300 - seconds} 秒**。"
            }
        }
        val items = buildList {
            add(StreamItem("question", "userMessage", thread.name.orEmpty(), turn, completed = true))
            if (failed) add(StreamItem("test", "commandExecution", "./gradlew test --tests TimerTest", turn,
                completed = true, status = status, output = "预期 50 秒，实际 60 秒"))
            add(StreamItem("reply", "agentMessage", reply, turn, completed = true))
        }
        return ConversationState(threadId = thread.id, turnCount = 1, lastTurnStatus = status,
            finishedTurns = mapOf(turn to status), items = items.associateBy { it.key })
    }
}
