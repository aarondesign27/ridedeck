package app.ridedeck

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** One HTTP answer carried over the link. [body] is still gzip-compressed when [gzip] is set. */
class HttpResp(val status: Int, val gzip: Boolean, val ctype: String, val body: ByteArray)

/**
 * The Bluetooth conversation between the display and the pocket phone, over any pair of streams.
 *
 * Frames are: 4-byte length, 1-byte type, payload. Three types travel on it:
 * small JSON messages (music, status), HTTP requests from the display, and the phone's answers.
 * Plain JVM code, so it is tested without a device.
 */
class Link(private val input: InputStream, output: OutputStream, private val listener: Listener) {

    interface Listener {
        fun onJson(text: String)
        fun onHttpRequest(id: Int, url: String)
        fun onClosed()
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("7d0e3b52-9c1a-4f6e-8a57-52494445434b")
        const val T_JSON = 1
        const val T_REQ = 2
        const val T_RESP = 3
        const val MAX_FRAME = 16 shl 20
    }

    private val out = DataOutputStream(BufferedOutputStream(output, 1 shl 16))
    private val pending = ConcurrentHashMap<Int, CompletableFuture<HttpResp?>>()
    private val nextId = AtomicInteger(1)
    private val closed = AtomicBoolean(false)
    val open: Boolean get() = !closed.get()

    fun start() {
        thread(name = "link-read", isDaemon = true) { readLoop() }
    }

    private fun readLoop() {
        try {
            val din = DataInputStream(BufferedInputStream(input, 1 shl 16))
            while (true) {
                val len = din.readInt()
                if (len < 1 || len > MAX_FRAME) throw IOException("bad frame length $len")
                val type = din.readUnsignedByte()
                val buf = ByteArray(len - 1)
                din.readFully(buf)
                dispatch(type, buf)
            }
        } catch (e: Exception) {
            // stream ended or broke; either way the link is over
        } finally {
            close()
        }
    }

    private fun dispatch(type: Int, buf: ByteArray) {
        when (type) {
            T_JSON -> listener.onJson(String(buf, Charsets.UTF_8))
            T_REQ -> {
                val id = ByteBuffer.wrap(buf, 0, 4).int
                listener.onHttpRequest(id, String(buf, 4, buf.size - 4, Charsets.UTF_8))
            }
            T_RESP -> {
                val bb = ByteBuffer.wrap(buf)
                val id = bb.int
                val status = bb.short.toInt() and 0xffff
                val gzip = bb.get().toInt() != 0
                val ctypeLen = bb.short.toInt() and 0xffff
                val ctype = String(buf, bb.position(), ctypeLen, Charsets.UTF_8)
                val bodyAt = bb.position() + ctypeLen
                pending.remove(id)?.complete(HttpResp(status, gzip, ctype, buf.copyOfRange(bodyAt, buf.size)))
            }
        }
    }

    private fun send(type: Int, vararg parts: ByteArray): Boolean {
        if (!open) return false
        return try {
            synchronized(out) {
                out.writeInt(1 + parts.sumOf { it.size })
                out.writeByte(type)
                for (p in parts) out.write(p)
                out.flush()
            }
            true
        } catch (e: IOException) {
            close()
            false
        }
    }

    fun sendJson(text: String): Boolean = send(T_JSON, text.toByteArray(Charsets.UTF_8))

    /** Display side: ask the phone to fetch [url]. Blocks; null means no answer in time. */
    fun fetch(url: String, timeoutMs: Long): HttpResp? {
        val id = nextId.getAndIncrement()
        val future = CompletableFuture<HttpResp?>()
        pending[id] = future
        try {
            if (!send(T_REQ, ByteBuffer.allocate(4).putInt(id).array(), url.toByteArray(Charsets.UTF_8))) return null
            return future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            return null
        } finally {
            pending.remove(id)
        }
    }

    /** Phone side: answer request [id]. */
    fun sendResponse(id: Int, resp: HttpResp): Boolean {
        val ctype = resp.ctype.toByteArray(Charsets.UTF_8)
        val head = ByteBuffer.allocate(9)
            .putInt(id).putShort(resp.status.toShort()).put(if (resp.gzip) 1 else 0).putShort(ctype.size.toShort()).array()
        return send(T_RESP, head, ctype, resp.body)
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { input.close() } catch (e: Exception) {}
        try { out.close() } catch (e: Exception) {}
        pending.values.forEach { it.complete(null) }
        pending.clear()
        listener.onClosed()
    }
}
