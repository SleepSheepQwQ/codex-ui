package dev.codexui.ui.conversation

import dev.codexui.domain.ConversationState
import dev.codexui.domain.StreamItem

// Local display data only. No RPC frames, ViewModel, plugin events or real commands.
internal object DemoConversation {
    private const val turn = "timer"
    private const val reply = "找到了。原来的计时器靠界面刷新来扣秒，切到后台就停了。\n\n" +
        "现在按结束时间计算剩余秒数。倒计时 60 秒，切到后台 10 秒再回来，屏幕显示 50 秒。"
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
            threadId = "offline-demo", turnCount = 1,
            turnId = if (outcome == null) turn else null,
            busy = outcome == null, lastTurnStatus = outcome,
            finishedTurns = if (outcome == null) emptyMap() else mapOf(turn to outcome),
            items = items.associateBy { it.key },
        )
    }
}
