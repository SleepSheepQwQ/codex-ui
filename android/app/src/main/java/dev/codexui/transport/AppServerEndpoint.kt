package dev.codexui.transport

import okhttp3.Request

/** The first direct client supports only local app-server listeners, not proxies or URL credentials. */
object AppServerEndpoint {
    const val DEFAULT = "ws://127.0.0.1:8787"
    private val address = Regex(
        """(?:(wss?|https?)://)?(127\.0\.0\.1|localhost|\[::1])(?::([0-9]{1,5}))?(/ws)?/?""",
        RegexOption.IGNORE_CASE,
    )

    private fun parse(input: String): Pair<String, Boolean>? {
        val match = address.matchEntire(input.trim().ifEmpty { DEFAULT }) ?: return null
        val (scheme, host, port, path) = match.destructured
        if (port.isNotEmpty() && port.toInt() !in 1..65535) return null
        val secure = scheme.lowercase() in setOf("wss", "https")
        val direct = if (secure) "wss" else "ws"
        val legacy = scheme.startsWith("http", ignoreCase = true) || path.isNotEmpty()
        return "$direct://${host.lowercase()}${if (port.isEmpty()) "" else ":$port"}" to legacy
    }

    fun migration(input: String): String? = parse(input)?.takeIf { it.second }?.first

    fun request(input: String, token: String?): Pair<String, Request> {
        val (url, legacy) = requireNotNull(parse(input)) {
            "请填写本机回环地址，例如 $DEFAULT。不要在地址中添加路径、账号或令牌。"
        }
        require(!legacy) { "检测到旧桥地址，请先确认迁移再连接" }
        val builder = Request.Builder().url(url)
        token?.takeIf { it.isNotEmpty() }?.let {
            require(it.all { c -> c in '!'..'~' }) { "令牌格式无效，请检查空格或换行" }
            builder.header("Authorization", "Bearer $it")
        }
        return url to builder.build()
    }
}
