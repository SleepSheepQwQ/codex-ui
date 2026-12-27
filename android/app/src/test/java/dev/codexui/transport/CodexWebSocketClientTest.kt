package dev.codexui.transport

import org.junit.Assert.assertEquals
import org.junit.Test

class CodexWebSocketClientTest {
    @Test
    fun convertsHttpEndpointToBridgeSocketPath() {
        assertEquals(
            "ws://127.0.0.1:8787/ws",
            CodexWebSocketClient.toWebSocketUrl("http://127.0.0.1:8787"),
        )
        assertEquals(
            "wss://example.test/codex/ws",
            CodexWebSocketClient.toWebSocketUrl("https://example.test/codex"),
        )
    }

    @Test
    fun keepsExplicitWebSocketPath() {
        assertEquals(
            "ws://127.0.0.1:8787/ws",
            CodexWebSocketClient.toWebSocketUrl("ws://127.0.0.1:8787/ws"),
        )
    }
}
