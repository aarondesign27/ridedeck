package app.ridedeck

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LinkTest {
    private class Pair(answer: (String) -> HttpResp?) {
        val displayJson = LinkedBlockingQueue<String>()
        val phoneJson = LinkedBlockingQueue<String>()
        val displayClosed = CountDownLatch(1)
        lateinit var display: Link
        lateinit var phone: Link
        private val pool = Executors.newFixedThreadPool(4)

        init {
            val d2p = PipedOutputStream(); val pIn = PipedInputStream(d2p, 1 shl 16)
            val p2d = PipedOutputStream(); val dIn = PipedInputStream(p2d, 1 shl 16)
            display = Link(dIn, d2p, object : Link.Listener {
                override fun onJson(text: String) { displayJson.add(text) }
                override fun onHttpRequest(id: Int, url: String) {}
                override fun onClosed() { displayClosed.countDown() }
            })
            phone = Link(pIn, p2d, object : Link.Listener {
                override fun onJson(text: String) { phoneJson.add(text) }
                override fun onHttpRequest(id: Int, url: String) {
                    pool.execute { answer(url)?.let { phone.sendResponse(id, it) } }
                }
                override fun onClosed() {}
            })
            display.start(); phone.start()
        }
    }

    @Test fun jsonTravelsBothWays() {
        val p = Pair { null }
        assertTrue(p.display.sendJson("""{"t":"media","cmd":"next"}"""))
        assertTrue(p.phone.sendJson("""{"t":"status","battery":82}"""))
        assertEquals("""{"t":"media","cmd":"next"}""", p.phoneJson.poll(2, TimeUnit.SECONDS))
        assertEquals("""{"t":"status","battery":82}""", p.displayJson.poll(2, TimeUnit.SECONDS))
    }

    @Test fun parallelFetchesGetTheirOwnAnswers() {
        val p = Pair { url ->
            Thread.sleep((30 - url.takeLast(2).toInt()).toLong()) // later requests answer first
            HttpResp(200, url.endsWith("7"), "application/x-protobuf", ByteArray(20_000) { url.takeLast(2).toInt().toByte() })
        }
        val results = arrayOfNulls<HttpResp>(20)
        (0 until 20).map { i -> thread { results[i] = p.display.fetch("https://tiles/%02d".format(i + 10), 5000) } }.forEach { it.join() }
        for (i in 0 until 20) {
            val r = results[i]!!
            assertEquals(200, r.status)
            assertEquals("application/x-protobuf", r.ctype)
            assertEquals((i + 10) % 10 == 7, r.gzip)
            assertArrayEquals(ByteArray(20_000) { (i + 10).toByte() }, r.body)
        }
    }

    @Test fun fetchTimesOutWhenPhoneNeverAnswers() {
        val p = Pair { null }
        assertNull(p.display.fetch("https://tiles/none", 200))
        assertTrue(p.display.open)
    }

    @Test fun closingOneSideEndsTheOtherAndFailsWaitingFetches() {
        val p = Pair { null }
        var result: HttpResp? = HttpResp(0, false, "", ByteArray(0))
        val t = thread { result = p.display.fetch("https://tiles/hang", 10_000) }
        Thread.sleep(100)
        p.phone.close()
        t.join(3000)
        assertNull(result)
        assertTrue(p.displayClosed.await(2, TimeUnit.SECONDS))
        assertFalse(p.display.open)
        assertFalse(p.display.sendJson("{}"))
    }
}
