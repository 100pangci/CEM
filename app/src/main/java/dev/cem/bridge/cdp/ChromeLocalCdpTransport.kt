package dev.cem.bridge.cdp

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

/**
 * Same-process transport to Chrome's already-running DevTools socket. It does not discover targets,
 * change browser settings, start a service, or establish target/document authorization. The current
 * caller is the explicit debug lab; production must add a separately verified host identity adapter.
 */
internal object ChromeLocalCdpTransport {
    private const val HANDSHAKE_TIMEOUT_MILLIS = 4_000

    suspend fun connect(): CdpTransport {
        val socket = LocalSocket()
        try {
            return runInterruptible(Dispatchers.IO) {
                socket.connect(LocalSocketAddress("chrome_devtools_remote", LocalSocketAddress.Namespace.ABSTRACT))
                val peer = socket.peerCredentials
                if (peer.uid != Process.myUid() || peer.pid != Process.myPid()) {
                    throw IOException("Chrome DevTools socket is not owned by this process")
                }
                // Bound only the HTTP upgrade. An idle CDP browser session is a valid long-lived
                // state; a read timeout here would tear it down after four quiet seconds.
                socket.soTimeout = HANDSHAKE_TIMEOUT_MILLIS
                val input = BufferedInputStream(socket.inputStream)
                val output = socket.outputStream
                ChromeDevToolsWebSocket.upgrade(input, output)
                socket.soTimeout = 0 // LocalSocket uses zero for an unbounded idle read.
                LocalTransport(socket, input, output)
            }
        } catch (failure: Exception) {
            runCatching { socket.close() }
            throw failure
        }
    }

    private class LocalTransport(
        private val socket: LocalSocket,
        private val input: InputStream,
        private val output: OutputStream,
    ) : CdpTransport {
        private val state = Any()
        private val writes = Any()
        @Volatile private var closed = false
        private var listener: CdpTransport.Listener? = null

        override fun start(listener: CdpTransport.Listener) {
            synchronized(state) {
                check(!closed && this.listener == null)
                this.listener = listener
                Thread({ read() }, "cem-cdp-reader").apply { isDaemon = true }.start()
            }
        }

        override suspend fun send(frame: String): Boolean {
            val context = currentCoroutineContext()
            return try {
                runInterruptible(Dispatchers.IO) {
                    synchronized(writes) {
                        context.ensureActive()
                        if (closed) false else {
                            ChromeDevToolsWebSocket.write(output, 1, frame.toByteArray(Charsets.UTF_8))
                            true
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                close()
                throw cancelled
            } catch (failure: IOException) {
                terminate(failure)
                throw failure
            }
        }

        private fun read() {
            var failure: Exception? = null
            try {
                ChromeDevToolsWebSocket.read(input,
                    text = { message -> synchronized(state) { if (!closed) listener?.onFrame(message) } },
                    ping = { data -> synchronized(writes) { if (!closed) ChromeDevToolsWebSocket.write(output, 10, data) } },
                )
            } catch (error: Exception) {
                failure = error
            } finally {
                terminate(failure)
            }
        }

        override fun close() = terminate(null)

        private fun terminate(cause: Exception?) {
            val notify = synchronized(state) {
                if (closed) return
                closed = true
                listener.also { listener = null }
            }
            // Android LocalSocket closes the kernel descriptor, also releasing a blocked reader.
            runCatching { socket.close() }
            notify?.onClosed("Chrome DevTools socket closed", cause)
        }
    }
}

/** RFC 6455's bounded text subset for Chrome's local DevTools endpoint. */
internal object ChromeDevToolsWebSocket {
    private const val LIMIT = 1024 * 1024
    private val random = SecureRandom()
    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    fun upgrade(input: InputStream, output: OutputStream) {
        val key = Base64.getEncoder().encodeToString(ByteArray(16).also(random::nextBytes))
        output.write(("GET /devtools/browser HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\n" +
            "Connection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n")
            .toByteArray(Charsets.US_ASCII))
        output.flush()
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.US_ASCII)),
        )
        readUpgrade(input, accept)
    }

    fun readUpgrade(input: InputStream, accept: String) {
        var total = 0
        fun line(): String = buildString {
            while (true) {
                if (++total > 8192) throw invalid()
                val byte = input.octet()
                if (byte == 13) {
                    if (input.octet() != 10 || ++total > 8192) throw invalid()
                    break
                }
                if (byte !in 32..126 && byte != 9) throw invalid()
                append(byte.toChar())
            }
        }
        if (!Regex("HTTP/1\\.1 101(?: .*)?").matches(line())) throw invalid()
        val headers = hashMapOf<String, String>()
        while (true) {
            val line = line()
            if (line.isEmpty()) break
            val split = line.indexOf(':')
            if (split <= 0 || headers.size >= 64) throw invalid()
            val name = line.substring(0, split).lowercase()
            if (!Regex("[a-z0-9-]+").matches(name) || headers.put(name, line.substring(split + 1).trim()) != null) {
                throw invalid()
            }
        }
        if (!headers["upgrade"].equals("websocket", ignoreCase = true) ||
            headers["connection"]?.split(',')?.none { it.trim().equals("upgrade", ignoreCase = true) } != false ||
            headers["sec-websocket-accept"] != accept ||
            "sec-websocket-extensions" in headers || "sec-websocket-protocol" in headers
        ) throw invalid()
    }

    fun read(input: InputStream, text: (String) -> Unit, ping: (ByteArray) -> Unit) {
        var fragmented: ByteArrayOutputStream? = null
        while (true) {
            val first = input.octet()
            val second = input.octet()
            val fin = first and 0x80 != 0
            val op = first and 15
            if (first and 0x70 != 0 || second and 0x80 != 0 || op !in setOf(0, 1, 8, 9, 10)) throw invalid()
            val short = second and 0x7f
            if (op >= 8 && (!fin || short > 125)) throw invalid()
            val size = when (short) {
                126 -> input.size(2).also { if (it < 126) throw invalid() }
                127 -> input.size(8).also { if (it <= 65535) throw invalid() }
                else -> short
            }
            if (op == 0 && (fragmented == null || size > LIMIT - fragmented.size()) || op == 1 && fragmented != null) {
                throw invalid()
            }
            val payload = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val n = input.read(payload, offset, size - offset)
                if (n <= 0) throw EOFException()
                offset += n
            }
            when (op) {
                0 -> {
                    val partial = checkNotNull(fragmented)
                    partial.write(payload)
                    if (fin) {
                        text(utf8(partial.toByteArray()))
                        fragmented = null
                    }
                }
                1 -> if (fin) text(utf8(payload)) else fragmented = ByteArrayOutputStream().apply { write(payload) }
                8 -> {
                    if (size == 1) throw invalid()
                    if (size >= 2) {
                        val code = ((payload[0].toInt() and 255) shl 8) or (payload[1].toInt() and 255)
                        if (code !in 1000..1014 && code !in 3000..4999 || code in 1004..1006) throw invalid()
                        utf8(payload.copyOfRange(2, size))
                    }
                    return
                }
                9 -> ping(payload)
            }
        }
    }

    fun write(output: OutputStream, opcode: Int, payload: ByteArray) {
        val size = payload.size
        if (size > LIMIT || (opcode == 10 && size > 125) || opcode !in setOf(1, 10)) throw invalid()
        val wire = ByteArrayOutputStream(size + 16)
        wire.write(0x80 or opcode)
        when {
            size < 126 -> wire.write(0x80 or size)
            size <= 65535 -> {
                wire.write(0x80 or 126); wire.write(size ushr 8); wire.write(size)
            }
            else -> {
                wire.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) wire.write((size.toLong() ushr shift).toInt())
            }
        }
        val mask = ByteArray(4).also(random::nextBytes)
        wire.write(mask)
        for (index in payload.indices) wire.write(payload[index].toInt() xor mask[index % 4].toInt())
        wire.writeTo(output)
        output.flush()
    }

    private fun InputStream.octet(): Int = read().takeIf { it >= 0 } ?: throw EOFException()

    private fun InputStream.size(count: Int): Int {
        var size = 0L
        repeat(count) {
            size = size * 256 + octet()
            if (size > LIMIT) throw invalid()
        }
        return size.toInt()
    }

    private fun utf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()

    private fun invalid() = IOException("malformed Chrome lab WebSocket")
}
