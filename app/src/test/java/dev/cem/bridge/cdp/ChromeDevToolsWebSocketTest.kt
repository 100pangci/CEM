package dev.cem.bridge.cdp

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ChromeDevToolsWebSocketTest {
    @Test fun upgradeRequiresExactProofWithoutNegotiatedExtensions() {
        val good = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: WebSocket\r\n" +
            "Connection: keep-alive, Upgrade\r\nSec-WebSocket-Accept: challenge\r\n"
        ChromeDevToolsWebSocket.readUpgrade((good + "\r\n").byteInputStream(), "challenge")
        for (invalid in listOf(
            good.replace("101", "307"),
            good.replace("challenge", "wrong"),
            good + "Sec-WebSocket-Accept: challenge\r\n",
            good + "Sec-WebSocket-Extensions: permessage-deflate\r\n",
            good + "X-Limit: ${"x".repeat(8192)}\r\n",
        )) assertThrows(IOException::class.java) {
            ChromeDevToolsWebSocket.readUpgrade((invalid + "\r\n").byteInputStream(), "challenge")
        }
    }

    @Test fun fragmentationCannotMixMessagesAndPingDoesNotAffectText() {
        val wire = byteArrayOf(0x01, 2, 0x7b, 0x22, 0x89.toByte(), 1, 42, 0x81.toByte(), 0, 0x88.toByte(), 0)
        assertThrows(IOException::class.java) { ChromeDevToolsWebSocket.read(wire.inputStream(), {}, {}) }
        val proper = byteArrayOf(0x01, 2, 0x7b, 0x22, 0x89.toByte(), 1, 42, 0x80.toByte(), 5, 0x78, 0x22, 0x3a, 0x30, 0x7d,
            0x88.toByte(), 0)
        val messages = mutableListOf<String>()
        val pings = mutableListOf<Byte>()
        ChromeDevToolsWebSocket.read(proper.inputStream(), { messages += it }, { pings += it.single() })
        assertEquals(listOf("{\"x\":0}"), messages)
        assertEquals(listOf(42.toByte()), pings)
    }

    @Test fun malformedOrOversizeServerFramesAreRejected() {
        for (wire in listOf(
            byteArrayOf(0x81.toByte(), 0x80.toByte()), // masked server data
            byteArrayOf(0x81.toByte(), 1, 0xff.toByte()), // invalid UTF-8
            byteArrayOf(0x81.toByte(), 127, 0, 0, 0, 0, 1, 0, 0, 0), // too large
            byteArrayOf(0x81.toByte(), 126, 0, 1), // non-canonical length
        )) assertThrows(IOException::class.java) { ChromeDevToolsWebSocket.read(wire.inputStream(), {}, {}) }
    }

    @Test fun outboundTextUsesMaskedFramesAndNetworkByteOrder() {
        val bytes = ByteArray(300) { it.toByte() }
        val wire = ByteArrayOutputStream().also { ChromeDevToolsWebSocket.write(it, 1, bytes) }.toByteArray()
        assertArrayEquals(byteArrayOf(0x81.toByte(), 0xfe.toByte(), 1, 44), wire.copyOf(4))
        assertArrayEquals(bytes, ByteArray(300) { (wire[8 + it].toInt() xor wire[4 + it % 4].toInt()).toByte() })
    }
}
