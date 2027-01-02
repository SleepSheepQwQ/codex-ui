package dev.codexui.ui

import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ModelOption
import dev.codexui.domain.ThreadChoice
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
        assertEquals(listOf("/status", "/statusline"), prefix.choices.map { it.text })
        assertFalse(prefix.choices.last().enabled)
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

    @Test
    fun commandWhitespaceAndCaseNeverLeakCommandsIntoPrompts() {
        listOf("  /STATUS", "\t/status\r\n", "\r\n /status \n").forEach { text ->
            assertEquals(text, CommandAction(SlashCommand.STATUS), checkNotNull(commandMenu(text, connected)).action)
        }
        listOf("/unknown", " /unknown", "/unknown\ntext", "\r\n/unknown\r\ntext").forEach { text ->
            val menu = checkNotNull(commandMenu(text, connected))
            assertNull(text, menu.action)
            assertTrue(text, menu.choices.isEmpty())
            assertTrue(text, checkNotNull(menu.hint).startsWith("未知命令"))
        }
        val extraArgument = checkNotNull(commandMenu(" /status\r\nextra", connected))
        assertNull(extraArgument.action)
        assertEquals("/status 不接受参数", extraArgument.hint)
    }

    @Test
    fun absolutePathsAndEscapesPreserveTheirOriginalWhitespace() {
        listOf("/sdcard/Download/a.txt", " /data/local/tmp", "/status/notes\ntext", "/ text").forEach { text ->
            assertNull(text, commandMenu(text, connected))
            assertEquals(text, messageText(text))
        }
        listOf(
            "//status" to "/status",
            "  //unknown\r\ntext" to "  /unknown\r\ntext",
            "\n\t//goal clear" to "\n\t/goal clear",
            "///sdcard/file" to "//sdcard/file",
        ).forEach { (draft, sent) ->
            assertNull(draft, commandMenu(draft, connected))
            assertEquals(sent, messageText(draft))
        }
    }

    @Test
    fun goalCompletesAndNoArgumentGetsTheCurrentGoal() {
        val prefix = checkNotNull(commandMenu("/go", connected))
        assertEquals(listOf("/goal "), prefix.choices.map { it.text })
        assertNull(prefix.action)
        val choices = checkNotNull(commandMenu("/", connected)).choices.map { it.text.trimEnd() }
        assertTrue(choices.containsAll(SlashCommand.entries.map { it.token }))
        assertEquals(choices.distinct(), choices)
        listOf("/goal", " /GOAL  \r\n").forEach { text ->
            assertEquals(text, CommandAction(SlashCommand.GOAL, goalOperation = GoalOperation.GET),
                checkNotNull(commandMenu(text, connected)).action)
        }
    }

    @Test
    fun goalObjectivePreservesSpacesIndentationAndLineEndings() {
        listOf(
            "/goal Build a useful app" to "Build a useful app",
            "\t /GoAl  Keep  these spaces  " to " Keep  these spaces  ",
            "/goal First line\r\n  second line\nlast  " to "First line\r\n  second line\nlast  ",
            "/goal\r\n  indented objective\r\n" to "  indented objective\r\n",
            "/goal\nfirst\n\nlast" to "first\n\nlast",
            "/goal get" to "get",
            "/goal /sdcard/Download/output" to "/sdcard/Download/output",
        ).forEach { (draft, objective) ->
            assertEquals(draft, CommandAction(SlashCommand.GOAL, objective, GoalOperation.SET),
                checkNotNull(commandMenu(draft, connected)).action)
        }
    }

    @Test
    fun goalControlCommandsAreLocalActionsAndEditIsExplicitlyUnsupported() {
        mapOf("clear" to GoalOperation.CLEAR, "pause" to GoalOperation.PAUSE, "resume" to GoalOperation.RESUME)
            .forEach { (token, operation) ->
                assertEquals(CommandAction(SlashCommand.GOAL, goalOperation = operation),
                    checkNotNull(commandMenu("/GOAL ${token.uppercase()} \r\n", connected)).action)
            }
        listOf("/goal edit", "/goal EDIT new target", " /goal edit\r\nnew target").forEach { text ->
            val menu = checkNotNull(commandMenu(text, connected))
            assertNull(text, menu.action)
            assertEquals("暂不支持目标编辑界面，请使用 /goal 新目标", menu.hint)
        }
        listOf("clear", "pause", "resume").forEach { token ->
            val menu = checkNotNull(commandMenu("/goal $token extra", connected))
            assertNull(menu.action)
            assertEquals("/goal $token 不接受参数；设置目标请直接使用 /goal 新目标", menu.hint)
        }
    }

    @Test
    fun goalRequiresAConnectedReadySavedThreadButAllowsAnActiveTurn() {
        listOf("/goal", "/goal new target", "/goal pause").forEach { text ->
            val disconnected = checkNotNull(commandMenu(text, ConversationState()))
            assertNull(disconnected.action)
            assertEquals("请先连接后端", disconnected.hint)
            val unsaved = checkNotNull(commandMenu(text, connected.copy(threadId = null)))
            assertNull(unsaved.action)
            assertEquals("请先创建或打开已保存的对话", unsaved.hint)
        }
        listOf(connected.copy(submitting = true), connected.copy(creatingThread = true), connected.copy(batchRunning = true))
            .forEach { state ->
                assertEquals("请等待当前操作完成", checkNotNull(commandMenu("/goal", state)).hint)
            }
        listOf(connected.copy(resumeFailed = true), connected.copy(deliveryUncertain = true)).forEach { state ->
            assertEquals("请先核对当前会话", checkNotNull(commandMenu("/goal", state)).hint)
        }
        assertEquals("请先创建或打开已保存的对话",
            checkNotNull(commandMenu("/goal", connected.copy(threadId = "  "))).hint)
        assertEquals(CommandAction(SlashCommand.GOAL, goalOperation = GoalOperation.PAUSE),
            checkNotNull(commandMenu("/goal pause", connected.copy(busy = true, turnId = "turn-1"))).action)
    }

    @Test
    fun modelAndEffortArgumentsRemainCanonicalWithWhitespaceAndCase() {
        assertEquals(CommandAction(SlashCommand.MODEL, "kimi-k2"),
            checkNotNull(commandMenu(" \t/MODEL\r\nKIMI-K2 \r\n", connected)).action)
        assertEquals(CommandAction(SlashCommand.EFFORT, "high"),
            checkNotNull(commandMenu(" /EFFORT\tHIGH\r\n", connected)).action)
        assertNull(checkNotNull(commandMenu("/effort hi\ngh", connected)).action)
        assertNull(checkNotNull(commandMenu("/model unknown\nextra", connected)).action)
        // Only values actually supplied by model/list can be selected.
        assertNull(checkNotNull(commandMenu("/effort max", connected)).action)
        assertEquals(CommandAction(SlashCommand.EFFORT, "balanced"),
            checkNotNull(commandMenu("/effort BALANCED", connected.copy(model = "kimi-k2"))).action)
    }

    @Test
    fun newCommandsCompletePreciselyAndRejectArgumentsWithoutBecomingPrompts() {
        mapOf(
            "/compa" to SlashCommand.COMPACT,
            "/fo" to SlashCommand.FORK,
            "/ag" to SlashCommand.AGENTS,
            "/sub" to SlashCommand.SUBAGENTS,
            "/ta" to SlashCommand.TASKS,
        ).forEach { (prefix, command) ->
            val menu = checkNotNull(commandMenu(prefix, connected))
            assertEquals(listOf(command.token), menu.choices.map { it.text })
            assertTrue(menu.choices.single().enabled)
            assertNull(menu.action)
            assertEquals(CommandAction(command),
                checkNotNull(commandMenu(" \t${command.token.uppercase()}\r\n", connected)).action)
            listOf(" extra", "\r\nextra").forEach { suffix ->
                val invalid = checkNotNull(commandMenu(command.token + suffix, connected))
                assertNull(invalid.action)
                assertEquals(if (command == SlashCommand.FORK) "本版本尚未接入 /fork 的行内参数，不会发送给模型"
                    else "${command.token} 不接受参数", invalid.hint)
            }
        }
        assertEquals("打开会话列表查看代理", SlashCommand.AGENTS.description)
        assertEquals("打开会话列表查看代理", SlashCommand.SUBAGENTS.description)
        assertNull(checkNotNull(commandMenu("/full", connected)).action)
        assertTrue(checkNotNull(commandMenu("/full", connected)).choices.isEmpty())
    }

    @Test
    fun compactAndForkRequireAnAvailableSavedThread() {
        listOf(SlashCommand.COMPACT, SlashCommand.FORK).forEach { command ->
            assertEquals("请先连接后端", checkNotNull(commandMenu(command.token, ConversationState())).hint)
            assertEquals("请先创建或打开已保存的对话",
                checkNotNull(commandMenu(command.token, connected.copy(threadId = null))).hint)
            assertEquals("请先创建或打开已保存的对话",
                checkNotNull(commandMenu(command.token, connected.copy(threadId = "  "))).hint)
            listOf(connected.copy(submitting = true), connected.copy(creatingThread = true), connected.copy(batchRunning = true))
                .forEach { state ->
                    val menu = checkNotNull(commandMenu(command.token, state))
                    assertNull(menu.action)
                    assertEquals("请等待当前操作完成", menu.hint)
                    assertFalse(menu.choices.single().enabled)
                }
            listOf(connected.copy(deliveryUncertain = true), connected.copy(resumeFailed = true)).forEach { state ->
                assertEquals("请先核对当前会话", checkNotNull(commandMenu(command.token, state)).hint)
            }
            assertEquals(CommandAction(command), checkNotNull(commandMenu(command.token, connected)).action)
        }
        val active = connected.copy(busy = true, turnId = "turn-1")
        assertEquals("请先结束当前回合", checkNotNull(commandMenu("/compact", active)).hint)
        assertEquals(CommandAction(SlashCommand.FORK), checkNotNull(commandMenu("/fork", active)).action)
        val pendingChoice = connected.copy(models = emptyList(), threadChoices = mapOf("thread-1" to ThreadChoice("gpt-5")))
        assertTrue(pendingChoice.pendingChoice)
        assertEquals("请先核对当前会话", checkNotNull(commandMenu("/compact", pendingChoice)).hint)
        assertEquals(CommandAction(SlashCommand.FORK), checkNotNull(commandMenu("/fork", pendingChoice)).action)
    }

    @Test
    fun agentListsOnlyNeedConnectionAndNoBatchAndTasksAreAlwaysLocal() {
        listOf(SlashCommand.AGENTS, SlashCommand.SUBAGENTS).forEach { command ->
            assertEquals("请先连接后端", checkNotNull(commandMenu(command.token, ConversationState())).hint)
            assertEquals("请等待当前操作完成",
                checkNotNull(commandMenu(command.token, connected.copy(batchRunning = true))).hint)
            val pending = connected.copy(threadId = null, submitting = true, creatingThread = true,
                busy = true, deliveryUncertain = true, resumeFailed = true)
            assertEquals(CommandAction(command), checkNotNull(commandMenu(command.token, pending)).action)
        }
        ConnectionStatus.entries.forEach { status ->
            assertEquals(CommandAction(SlashCommand.TASKS),
                checkNotNull(commandMenu("/tasks", ConversationState(connection = status, batchRunning = true))).action)
        }
    }

    @Test
    fun completionRequiresAnEndCursorWithoutSelectionOrImeComposition() {
        assertTrue(canCompleteCommand(7, 7, 7, false))
        assertTrue(canCompleteCommand(0, 0, 0, false))
        assertFalse(canCompleteCommand(7, 3, 3, false))
        assertFalse(canCompleteCommand(7, 0, 7, false))
        assertFalse(canCompleteCommand(7, 7, 0, false))
        assertFalse(canCompleteCommand(7, 7, 7, true))
        assertFalse(canCompleteCommand(7, 3, 3, true))
        assertFalse(canCompleteCommand(7, 8, 8, false))
        assertEquals("  /status", commandCompletionText("  /sta", "/status"))
        assertEquals("\r\n\t/model kimi-k2", commandCompletionText("\r\n\t/model ki", "/model kimi-k2"))
        assertEquals("/effort high", commandCompletionText("/effort h", "/effort high"))
    }

    @Test
    fun knownUnimplementedCommandsExplainTheirExactBoundaryWithoutRegisteringSupport() {
        listOf("review", "permissions", "approvals", "mcp", "skills").forEach { token ->
            listOf("/$token", " \t/${token.uppercase()}\r\nextra").forEach { text ->
                val menu = checkNotNull(commandMenu(text, connected))
                assertNull(text, menu.action)
                assertTrue(text, menu.choices.isEmpty())
                assertTrue(text, checkNotNull(menu.hint).contains("本版本尚未接入 /$token"))
                assertTrue(text, checkNotNull(menu.hint).contains("不会发送给模型"))
            }
            assertFalse(SlashCommand.entries.any { it.token == "/$token" })
            val longerToken = checkNotNull(commandMenu("/${token}Extra", connected))
            assertTrue(checkNotNull(longerToken.hint).startsWith("未知命令"))
        }
    }

    @Test
    fun compactSpellingsAreExactAndShareEveryDispatchGuard() {
        val spellings = listOf("/compact", "/compress", "/comprss")
        assertEquals(spellings.take(2), checkNotNull(commandMenu("/comp", connected)).choices.map { it.text })
        assertEquals(listOf("/compress"), checkNotNull(commandMenu("/compr", connected)).choices.map { it.text })
        for (token in spellings) {
            assertEquals(CommandAction(SlashCommand.COMPACT),
                checkNotNull(commandMenu(" \t${token.uppercase()}\r\n", connected)).action)
            for (state in listOf(ConversationState(), connected.copy(busy = true), connected.copy(threadId = null),
                connected.copy(submitting = true), connected.copy(resumeFailed = true), connected.copy(deliveryUncertain = true))) {
                val blocked = checkNotNull(commandMenu(token, state))
                assertNull(token, blocked.action)
                assertFalse(blocked.choices.single().enabled)
                assertEquals(commandMenu("/compact", state)?.hint, blocked.hint)
            }
            assertEquals("$token 不接受参数", commandMenu("$token\n不要丢失", connected)?.hint)
            assertNull(commandMenu("/$token", connected))
            assertEquals(token, messageText("/$token"))
        }
        for (text in listOf("/comp", "/compr", "/compression", "/comress", "/comprss!")) {
            assertNull(text, checkNotNull(commandMenu(text, connected)).action)
        }
    }

    @Test
    fun allCliNamesAndAliasesParseLosslesslyWithoutInventingHandlers() {
        val local = SlashCommand.entries.associateBy { it.token }
        val all = CliSlashCatalog.inlineArguments.keys.associateWith { it } + CliSlashCatalog.aliases
        val suffix = "\t --option=\"a b\"  \r\n   保留  \n"
        for ((name, canonical) in all) {
            val input = "  ${name.uppercase()}$suffix"
            val parsed = checkNotNull(parseSlash(input))
            assertEquals(name.uppercase(), parsed.token)
            assertEquals(canonical, parsed.canonical)
            assertEquals(suffix, parsed.suffix)
            assertEquals(CliSlashCatalog.inlineArguments.getValue(canonical), parsed.acceptsInlineArgs)
            assertEquals(local[name], parsed.handler)
            if (name !in local) {
                for (draft in listOf(input, name)) {
                    val menu = checkNotNull(commandMenu(draft, connected))
                    assertNull(name, menu.action)
                    assertTrue(name, checkNotNull(menu.hint).contains("尚未接入 $name"))
                    assertTrue(name, menu.choices.isEmpty())
                }
            }
        }
        val active = connected.copy(busy = true, turnId = "active")
        assertNull(checkNotNull(commandMenu("/clean", active)).action)
        assertEquals(CommandAction(SlashCommand.STOP), commandMenu("/stop", active)?.action)
        assertEquals(commandMenu("/goal  a\r\n b", connected), commandMenu("/GOOOAL  a\r\n b", connected))
        assertTrue(checkNotNull(commandMenu("/gal", connected)?.hint).startsWith("未知命令"))
    }

    @Test
    fun serviceTierNamesFollowTheCurrentModelAndCannotReplaceBuiltins() {
        val state = connected.copy(models = listOf(models.first().copy(
            serviceTierNames = listOf("fast", "compact", "review", "clean")), models.last()))
        val tier = checkNotNull(commandMenu("/fa", state)).choices.single()
        assertEquals("/fast", tier.text)
        assertFalse(tier.enabled)
        assertTrue(checkNotNull(commandMenu("/FAST", state)?.hint).contains("模型服务档位"))
        assertTrue(checkNotNull(commandMenu("/fast", state.copy(model = "kimi-k2"))?.hint).startsWith("未知命令"))
        assertEquals(CommandAction(SlashCommand.COMPACT), commandMenu("/compact", state)?.action)
        val names = checkNotNull(commandMenu("/", state)).choices.map { it.text }
        assertEquals(names.distinct(), names)
    }
}
