package dev.codexui

import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.codexui.tasks.TaskBoardClient
import dev.codexui.ui.CodexApp
import dev.codexui.ui.CodexUiTheme
import dev.codexui.ui.tasks.TaskBoardPage
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 只连接测试进程的数字回环 HTTP 服务；不连接聊天、真实任务服务或模型。 */
@RunWith(AndroidJUnit4::class)
class TaskBoardUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var server: MockWebServer
    private lateinit var replacementServer: MockWebServer
    private lateinit var http: OkHttpClient
    private val lastCall = AtomicReference<Call>()
    private val endpoint get() = "http://127.0.0.1:${server.port}"
    private val replacementEndpoint get() = "http://127.0.0.1:${replacementServer.port}"
    private val initialStatus = "尚未读取。请确认独立 HTTP 任务服务地址，再点击“读取任务”。"
    private val editedAddressStatus = "服务地址已修改，旧快照已清除。取消前的写入可能已提交，请核对原服务并重新读取当前服务。"

    @Before
    fun showTaskBoard() {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        server = MockWebServer().apply { start(loopback, 0) }
        replacementServer = MockWebServer().apply { start(loopback, 0) }
        http = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun callStart(call: Call) { lastCall.set(call) }
        }).build()
        val client = TaskBoardClient(http)
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent { CodexUiTheme { TaskBoardPage(client) } }
        }
    }

    @After
    fun closeTaskBoard() {
        // 先销毁组合以取消页面协程，再关闭真实回环连接。
        ui.activityRule.scenario.onActivity { activity -> activity.setContent {} }
        if (::http.isInitialized) {
            http.dispatcher.cancelAll()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdownNow()
        }
        if (::server.isInitialized) server.shutdown()
        if (::replacementServer.isInitialized) replacementServer.shutdown()
    }

    @Test
    fun enteringAndEditingAddressRemainOfflineUntilExplicitRead() {
        ui.onNodeWithTag("taskBoardPage").assertIsDisplayed()
        ui.onNodeWithTag("taskBoardStatus").assertTextEquals(initialStatus)
        ui.onNodeWithTag("taskBoardRow:root").assertDoesNotExist()
        assertIdle(server)
        assertNull("进入页面不得向默认地址发出 HTTP 请求", lastCall.get())

        setEndpoint(endpoint)
        awaitStatus(editedAddressStatus)
        assertIdle(server)
        assertNull("修改地址也不得自动发出 HTTP 请求", lastCall.get())
        server.enqueue(snapshot(7, "claimed"))
        read()
        assertRead(take(server), endpoint)
        awaitStatus(readStatus(7))
        selectRoot()
        ui.onNodeWithTag("taskBoardDetails").assertExists()
        ui.onNodeWithText("仅记录人工任务").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("会话标识：session（只显示文字，不自动跳转）")
            .performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("taskBoardPause").performScrollTo().assertIsEnabled()
        ui.onNodeWithTag("taskBoardResume").assertIsNotEnabled()
        assertIdle(server)
    }

    @Test
    fun pauseNeedsConfirmationAndResumeUsesTheReturnedRevision() {
        load(10, "ready")
        selectRoot()
        ui.onNodeWithTag("taskBoardPause").performScrollTo().performClick()
        ui.onNodeWithText("确认暂停任务记录？").assertIsDisplayed()
        assertIdle(server)
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithTag("taskBoardConfirmPause").assertDoesNotExist()
        assertIdle(server)

        server.enqueue(snapshot(11, "paused"))
        confirmPause()
        assertCommand(take(server), "pause", 10)
        awaitStatus("暂停记录已保存；真实工人未被中断。版本 11。")
        ui.onNodeWithTag("taskBoardPause").assertIsNotEnabled()
        ui.onNodeWithTag("taskBoardResume").performScrollTo().assertIsEnabled()
        assertIdle(server)

        server.enqueue(snapshot(12, "needs_reconcile"))
        ui.onNodeWithTag("taskBoardResume").performClick()
        assertCommand(take(server), "resume", 11)
        awaitStatus("已恢复到待核对；本页不会释放领取权或自动派发。版本 12。")
        ui.onNodeWithTag("taskBoardResume").assertIsNotEnabled()
        ui.onNodeWithText("请先在外部确认旧执行者已停止并核对工作区，再到网页人工完成核对。本页不提供核对释放。")
            .performScrollTo().assertIsDisplayed()
        assertIdle(server)
    }

    @Test
    fun failedWriteLocksBothActionsUntilAnExplicitSuccessfulRead() {
        load(20, "ready")
        selectRoot()
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        confirmPause()
        assertCommand(take(server), "pause", 20)
        awaitStatus("任务操作结果未确认（HTTP_503），可能已经提交；请显式重新读取核对，不要重试原命令。" +
            "请先读取任务核对；写入结果可能已提交，不要直接重复。")
        ui.onNodeWithTag("taskBoardRow:root").assertExists()
        ui.onNodeWithTag("taskBoardPause").assertIsNotEnabled()
        ui.onNodeWithTag("taskBoardResume").assertIsNotEnabled()
        // 即便服务器建议立即重试，写入也只能发送一次，页面不会自动刷新或重放。
        assertIdle(server)

        // 模拟失败响应之前实际上已提交；必须由用户读取后才能看到并继续。
        server.enqueue(snapshot(21, "paused"))
        read()
        assertRead(take(server), endpoint)
        awaitStatus(readStatus(21))
        ui.onNodeWithTag("taskBoardPause").assertIsNotEnabled()
        ui.onNodeWithTag("taskBoardResume").performScrollTo().assertIsEnabled()
        assertIdle(server)
    }

    @Test
    fun changingAddressCancelsPendingWriteAndClearsItsSnapshot() {
        load(30, "ready")
        selectRoot()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        confirmPause()
        assertCommand(take(server), "pause", 30)
        val pendingCall = requireNotNull(lastCall.get())
        ui.onNodeWithTag("taskBoardCancel").assertExists()

        setEndpoint(replacementEndpoint)
        awaitStatus(editedAddressStatus)
        ui.waitUntil(5_000) { pendingCall.isCanceled() }
        ui.onNodeWithTag("taskBoardRow:root").assertDoesNotExist()
        ui.onNodeWithTag("taskBoardDetails").assertDoesNotExist()
        ui.onNodeWithTag("taskBoardPause").assertDoesNotExist()
        ui.onNodeWithTag("taskBoardResume").assertDoesNotExist()
        ui.onNodeWithTag("taskBoardCancel").assertDoesNotExist()
        ui.onNodeWithTag("taskBoardRead").assertIsEnabled()
        assertIdle(server)
        assertIdle(replacementServer)

        replacementServer.enqueue(snapshot(40, "paused"))
        read()
        assertRead(take(replacementServer), replacementEndpoint)
        awaitStatus(readStatus(40))
        selectRoot()
        ui.onNodeWithTag("taskBoardPause").assertIsNotEnabled()
        ui.onNodeWithTag("taskBoardResume").performScrollTo().assertIsEnabled()
        assertIdle(server)
        assertIdle(replacementServer)
    }

    @Test
    fun offlineDrawerTaskBoardReturnsToChatWithoutLosingDraft() {
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent { CodexApp() }
        }
        ui.onNodeWithTag("composer").performTextReplacement("离线导航保留的草稿")
        ui.onNodeWithContentDescription("连接状态：未连接").assertIsDisplayed()
        ui.onNodeWithContentDescription("发送").assertIsNotEnabled()
        ui.onNodeWithContentDescription("打开菜单").performClick()
        ui.onNodeWithTag("drawer:任务栏").performScrollTo()
            .assertIsDisplayed().assertIsEnabled().performClick()

        ui.onNodeWithTag("taskBoardPage").assertIsDisplayed()
        ui.onNodeWithTag("taskBoardStatus").assertTextEquals(initialStatus)
        ui.onNodeWithTag("taskBoardRead").assertIsEnabled()
        ui.onNodeWithTag("taskBoardRow:root").assertDoesNotExist()
        ui.onNodeWithTag("composer").assertDoesNotExist()
        // 应用入口使用默认客户端；此处只检查离线状态，不推断未注入客户端的请求。
        ui.onNodeWithContentDescription("连接状态：未连接").assertIsDisplayed()
        ui.onNodeWithContentDescription("返回对话").performClick()

        ui.onNodeWithTag("taskBoardPage").assertDoesNotExist()
        ui.onNodeWithTag("composer").assertIsDisplayed().assertTextContains("离线导航保留的草稿")
        ui.onNodeWithContentDescription("连接状态：未连接").assertIsDisplayed()
        ui.onNodeWithContentDescription("发送").assertIsNotEnabled()
    }

    private fun setEndpoint(value: String) {
        ui.onNodeWithTag("taskBoardEndpoint").performScrollTo().performTextReplacement(value)
    }

    private fun read() {
        ui.onNodeWithTag("taskBoardRead").performScrollTo().performClick()
    }

    private fun load(revision: Long, status: String) {
        setEndpoint(endpoint)
        server.enqueue(snapshot(revision, status))
        read()
        assertRead(take(server), endpoint)
        awaitStatus(readStatus(revision))
    }

    private fun selectRoot() {
        ui.onNodeWithTag("taskBoardRow:root").performScrollTo().performClick()
    }

    private fun confirmPause() {
        ui.onNodeWithTag("taskBoardPause").performScrollTo().performClick()
        ui.onNodeWithTag("taskBoardConfirmPause").assertIsDisplayed().performClick()
    }

    private fun awaitStatus(value: String) {
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasTestTag("taskBoardStatus") and hasText(value))
                .fetchSemanticsNodes().size == 1
        }
        // assertTextContains 默认不是子串匹配；这里核对完整状态，连同安全提示一起验证。
        ui.onNodeWithTag("taskBoardStatus").assertTextEquals(value)
    }

    private fun readStatus(revision: Long) = "已读取版本 $revision；没有自动派发任务。"

    private fun take(peer: MockWebServer): RecordedRequest =
        requireNotNull(peer.takeRequest(3, TimeUnit.SECONDS)) { "预期收到一次任务栏 HTTP 请求" }

    private fun assertIdle(peer: MockWebServer) {
        assertNull("页面不应自动请求或重试", peer.takeRequest(150, TimeUnit.MILLISECONDS))
    }

    private fun assertRead(request: RecordedRequest, origin: String) {
        assertEquals("GET", request.method)
        assertEquals("/api/tasks", request.path)
        assertEquals(origin, request.getHeader("Origin"))
        assertEquals(0L, request.bodySize)
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Cookie"))
    }

    private fun assertCommand(request: RecordedRequest, command: String, revision: Long) {
        assertEquals("POST", request.method)
        assertEquals("/api/tasks/command", request.path)
        assertEquals(endpoint, request.getHeader("Origin"))
        assertEquals(
            Json.parseToJsonElement("""{"command":"$command","args":["root"],"expectedRevision":$revision}"""),
            Json.parseToJsonElement(request.body.readUtf8()),
        )
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("Cookie"))
    }

    private fun snapshot(revision: Long, status: String): MockResponse {
        val claim = if (status in setOf("claimed", "pending_review")) {
            """{"agentId":"agent","sessionId":"session","token":1}"""
        } else "null"
        return MockResponse().setHeader("Content-Type", "application/json; charset=utf-8").setBody(
            """{"revision":$revision,"board":{"version":1,"rootId":"root","tasks":[{"id":"root","title":"人工任务","status":"$status","progress":25.5,"depth":0,"parentId":null,"requirements":"仅记录人工任务","acceptance":["保留用户数据"],"claim":$claim}]}}""",
        )
    }
}
