package dev.codexui.host

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout

/**
 * App 进程内的回环 MCP listener。只处理单请求连接，支持 Content-Length 和有界 chunked。
 * 无 CORS、重定向、日志凭证、后台自启；只在显式 start 后监听随机回环端口。
 */
class EmbeddedMcpServer(private val adapter: McpHostAdapter, private val scope: CoroutineScope) : AutoCloseable {
    private var listener: ServerSocket? = null
    private var acceptJob: Job? = null
    private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    val endpoint: String? get() = synchronized(this) { listener?.let { "http://127.0.0.1:${it.localPort}/mcp" } }

    @Synchronized
    fun start(): String {
        endpoint?.let { return it }
        check(scope.isActive) { "宿主作用域已结束" }
        val server = ServerSocket().apply {
            reuseAddress = false
            soTimeout = 1000 // scope 取消后，阻塞 accept 最迟一个周期内退出。
            bind(java.net.InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 8)
        }
        listener = server
        acceptJob = scope.launch(Dispatchers.IO) {
            while (isActive && !server.isClosed) {
                val socket = try { server.accept() } catch (_: SocketTimeoutException) { continue } catch (_: Exception) { break }
                val accepted = synchronized(this@EmbeddedMcpServer) {
                    if (listener !== server || !isActive || sockets.size >= 4) false else { sockets += socket; true }
                }
                if (!accepted) { socket.close(); continue }
                val handling = launch {
                    // 绝对时限：持续滴入数据也不能占用读取槽不释放。
                    val handler = currentCoroutineContext().job
                    val deadline = launch(Dispatchers.Default) {
                        delay(10_000); runCatching { socket.close() }; handler.cancel()
                    }
                    try { socket.use { serve(it, server.localPort) } }
                    catch (_: Exception) { /* 响应可能已经提交，关闭连接；不重放也不记录凭证。 */ }
                    finally { deadline.cancel(); sockets -= socket }
                }
                // 若父作用域在 launch 前取消，协程体的 finally 不执行，仍须关闭刚接收的 socket。
                handling.invokeOnCompletion { runCatching { socket.close() }; sockets -= socket }
            }
        }
        acceptJob?.invokeOnCompletion {
            runCatching { server.close() }
            synchronized(this@EmbeddedMcpServer) {
                if (listener === server) {
                    listener = null
                    synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
                    adapter.close()
                }
            }
        }
        return requireNotNull(endpoint)
    }

    @Synchronized
    override fun close() {
        listener?.let { runCatching { it.close() } }; listener = null
        synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
        acceptJob?.cancel(); acceptJob = null
        adapter.close()
    }

    /** close 本身不阻塞调用线程；需要确认阻塞 accept 已退出时，使用此有界挂起入口。 */
    suspend fun closeAndJoin() {
        val closing = synchronized(this) {
            val running = acceptJob
            close()
            running
        }
        // 某些 JVM 在 accept 返回前仍短暂持有 listener 的文件描述符。
        // 等到协程与子连接结束后，才能断言端口已经彻底释放；不在 Main 上阻塞等待。
        withTimeout(1500) { closing?.join() }
    }

    private suspend fun serve(socket: Socket, port: Int) {
        socket.soTimeout = 3_000
        val input = BufferedInputStream(socket.getInputStream())
        var headerBytes = 0
        fun line(max: Int = 8192): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val char = input.read()
                require(char >= 0) { "Unexpected EOF" }
                if (char == 13) { require(input.read() == 10); return bytes.toString(Charsets.US_ASCII.name()) }
                require(char in 32..126 || char == 9)
                require(bytes.size() < max)
                bytes.write(char)
            }
        }
        val requestLine = try { line().split(' ') } catch (_: Exception) { respond(socket, 400); return }
        if (requestLine.size != 3 || requestLine[2] != "HTTP/1.1") { respond(socket, 400); return }
        val headers = mutableMapOf<String, String>()
        try {
            while (true) {
                val row = line()
                headerBytes += row.length + 2
                require(headerBytes <= 16_384)
                if (row.isEmpty()) break
                val split = row.indexOf(':')
                require(split > 0)
                val name = row.substring(0, split).lowercase(java.util.Locale.ROOT)
                require(name.matches(Regex("[a-z0-9-]+")) && name !in headers)
                headers[name] = row.substring(split + 1).trim()
            }
        } catch (_: Exception) { respond(socket, 400); return }
        val origin = "http://127.0.0.1:$port"
        if (headers["host"] != "127.0.0.1:$port" || headers["origin"]?.let { it != origin } == true) { respond(socket, 403); return }
        if (requestLine[1] != "/mcp") { respond(socket, 404); return }
        if (requestLine[0] != "POST") { respond(socket, 405); return }
        if (!adapter.accepts(headers["authorization"])) { respond(socket, 401); return }
        if (headers["content-type"]?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT) != "application/json") { respond(socket, 415); return }
        val accepts = headers["accept"].orEmpty().split(',').map { it.substringBefore(';').trim().lowercase(java.util.Locale.ROOT) }
        if ("application/json" !in accepts || "text/event-stream" !in accepts) { respond(socket, 406); return }
        if ("expect" in headers) { respond(socket, 417); return }
        val bytes = ByteArrayOutputStream()
        try {
            fun readExactly(count: Int) {
                require(count >= 0 && count <= McpHostAdapter.MAX_BYTES - bytes.size())
                val buffer = ByteArray(minOf(8192, count.coerceAtLeast(1)))
                var remaining = count
                while (remaining > 0) {
                    val n = input.read(buffer, 0, minOf(buffer.size, remaining))
                    require(n > 0); bytes.write(buffer, 0, n); remaining -= n
                }
            }
            val transfer = headers["transfer-encoding"]
            if (transfer != null) {
                require(transfer.equals("chunked", ignoreCase = true) && "content-length" !in headers)
                var chunks = 0
                while (true) {
                    require(++chunks <= 1024)
                    val size = line(128)
                    require(size.matches(Regex("[0-9a-fA-F]{1,8}"))) // 不处理扩展或 trailers，明确拒绝而非错误解释。
                    val count = size.toLong(16)
                    if (count > McpHostAdapter.MAX_BYTES - bytes.size()) { respond(socket, 413); return }
                    if (count == 0L) { require(line().isEmpty()); break }
                    readExactly(count.toInt()); require(input.read() == 13 && input.read() == 10)
                }
            } else {
                val length = headers["content-length"] ?: error("Length required")
                require(length.matches(Regex("[0-9]{1,8}")))
                if (length.toInt() > McpHostAdapter.MAX_BYTES) { respond(socket, 413); return }
                readExactly(length.toInt())
            }
        } catch (_: Exception) { respond(socket, 400); return }
        val body = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (_: Exception) { respond(socket, 400); return }
        val response = adapter.handle(body, headers["authorization"], headers["mcp-protocol-version"])
        respond(socket, response.status, response.body)
    }

    private fun respond(socket: Socket, status: Int, body: String = "") {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $status ${if (status in 200..299) "OK" else "Rejected"}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
            "Connection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n" +
            (if (status == 401) "WWW-Authenticate: Bearer realm=\"codex-ui-host\"\r\n" else "") +
            (if (status == 405) "Allow: POST\r\n" else "") + "\r\n"
        socket.getOutputStream().apply { write(headers.toByteArray(Charsets.US_ASCII)); write(bytes); flush() }
    }
}
