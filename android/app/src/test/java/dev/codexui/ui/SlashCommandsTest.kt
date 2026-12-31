package dev.codexui.ui

import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ModelOption
import dev.codexui.domain.ThreadSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlashCommandsTest {
    private val models = listOf(
        ModelOption(
            id = "gpt-5",
            displayName = "GPT-5",
            isDefault = true,
            supportedEfforts = listOf("low", "high"),
            defaultEffort = "low",
        ),
        ModelOption(
            id = "kimi-k2",
            displayName = "Kimi K2",
            supportedEfforts = listOf("balanced"),
            defaultEffort = "balanced",
        ),
    )

    private val connected = ConversationState(
        connection = ConnectionStatus.CONNECTED,
        threadId = "thread-1",
        model = "gpt-5",
        effort = "low",
        models = models,
    )

    @Test
    fun ordinaryTextAndEscapedSlashStayPrompts() {
        assertNull(commandMenu("hello /status", connected))
        assertNull(commandMenu("//status", connected))
        assertEquals("/status", messageText("//status"))
        assertEquals("hello", messageText("hello"))
    }

    @Test
    fun commandPrefixOffersOnlyMatchingCommandsAndExecutesExactCommand() {
        val prefix = checkNotNull(commandMenu("/sta", connected))
        assertEquals(listOf("/status"), prefix.choices.map { it.text })
        assertNull(prefix.action)

        val exact = checkNotNull(commandMenu("/status", connected))
        assertEquals(CommandAction(SlashCommand.STATUS), exact.action)
        assertTrue(exact.choices.any { it.text == "/status" })
    }

    @Test
    fun modelAndEffortArgumentsCompleteByIdAndRejectUnknownValues() {
        val empty = checkNotNull(commandMenu("/model ", connected))
        assertEquals(listOf("/model gpt-5", "/model kimi-k2"), empty.choices.map { it.text })
        assertNull(empty.action)

        val model = checkNotNull(commandMenu("/model ki", connected))
        assertEquals(listOf("/model kimi-k2"), model.choices.map { it.text })
        assertNull(model.action)

        val exactModel = checkNotNull(commandMenu("/model kimi-k2", connected))
        assertEquals(CommandAction(SlashCommand.MODEL, "kimi-k2"), exactModel.action)
        val caseInsensitive = checkNotNull(commandMenu("/model KIMI-K2", connected))
        assertEquals(CommandAction(SlashCommand.MODEL, "kimi-k2"), caseInsensitive.action)

        val effort = checkNotNull(commandMenu("/effort h", connected))
        assertEquals(listOf("/effort high"), effort.choices.map { it.text })
        assertNull(effort.action)

        val unknown = checkNotNull(commandMenu("/effort nope", connected))
        assertTrue(unknown.choices.isEmpty())
        assertNull(unknown.action)
        assertEquals("没有匹配的选项", unknown.hint)
    }

    @Test
    fun unavailableCommandsExplainWhyAndDemoHasStrictOfflineBoundary() {
        val disconnected = ConversationState()
        val newThread = checkNotNull(commandMenu("/new", disconnected))
        assertEquals("请先连接后端", newThread.hint)
        assertNull(newThread.action)

        val demo = checkNotNull(commandMenu("/demo", disconnected))
        assertEquals(CommandAction(SlashCommand.DEMO), demo.action)

        val withThread = disconnected.copy(threadId = "thread-1", threads = listOf(ThreadSummary("thread-1")))
        val blockedDemo = checkNotNull(commandMenu("/demo", withThread))
        assertEquals("仅未连接且无会话时可用", blockedDemo.hint)
        assertNull(blockedDemo.action)
    }

    @Test
    fun stopRequiresAnActiveTurnAndNewRequiresAnIdleReadyState() {
        val idle = connected.copy(busy = false, turnId = null)
        assertEquals("没有可中断的回合", checkNotNull(commandMenu("/stop", idle)).hint)

        val active = connected.copy(busy = true, turnId = "turn-1")
        assertEquals(CommandAction(SlashCommand.STOP), checkNotNull(commandMenu("/stop", active)).action)

        val creating = connected.copy(creatingThread = true)
        val blockedNew = checkNotNull(commandMenu("/new", creating))
        assertFalse(creating.ready)
        assertEquals("请等待当前操作完成", blockedNew.hint)
    }
}
