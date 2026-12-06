package com.ikeyai.keyboard.update

import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

/** Real HTTP against a local server; the GitHub host policy is replaced by a test policy. */
class ApkDownloaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val payload = ByteArray(300_000) { (it * 31 + 7).toByte() }
    private val size = payload.size.toLong()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun downloader(policy: (HttpUrl) -> Boolean = { true }) = ApkDownloader(OkHttpClient(), policy, "test-agent")

    private fun part(prefix: ByteArray? = null): File =
        File(tmp.root, "x.apk.part").apply { if (prefix != null) writeBytes(prefix) }

    private fun body(bytes: ByteArray) = Buffer().write(bytes)

    private fun rest(from: Int) = MockResponse().setResponseCode(206)
        .setHeader("Content-Range", "bytes $from-${payload.size - 1}/${payload.size}")
        .setBody(body(payload.copyOfRange(from, payload.size)))

    @Test
    fun freshDownloadWritesTheWholeFileAndReportsProgress() {
        server.enqueue(MockResponse().setBody(body(payload)))
        val part = part()
        var last = -1L
        downloader().download(server.url("/x.apk"), part, size, onProgress = { done, total ->
            assertEquals(size, total)
            assertTrue(done >= last)
            last = done
        })
        assertArrayEquals(payload, part.readBytes())
        assertEquals(size, last)
        val request = server.takeRequest()
        assertNull(request.getHeader("Range"))
        assertEquals("identity", request.getHeader("Accept-Encoding"))
        assertEquals("test-agent", request.getHeader("User-Agent"))
    }

    @Test
    fun resumesAPartialFileWithARangeRequest() {
        val part = part(payload.copyOfRange(0, 100_000))
        server.enqueue(rest(100_000))
        downloader().download(server.url("/x.apk"), part, size)
        assertEquals("bytes=100000-", server.takeRequest().getHeader("Range"))
        assertArrayEquals(payload, part.readBytes())
    }

    @Test
    fun serverIgnoringRangeRewritesFromTheStart() {
        val part = part(ByteArray(100_000) { 0x55 })
        server.enqueue(MockResponse().setBody(body(payload))) // 200 instead of 206
        downloader().download(server.url("/x.apk"), part, size)
        assertArrayEquals(payload, part.readBytes())
    }

    @Test
    fun unsatisfiableRangeDiscardsThePartialFileAndRestarts() {
        val part = part(ByteArray(100_000))
        server.enqueue(MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */$size"))
        server.enqueue(MockResponse().setBody(body(payload)))
        downloader().download(server.url("/x.apk"), part, size)
        assertArrayEquals(payload, part.readBytes())
        assertEquals("bytes=100000-", server.takeRequest().getHeader("Range"))
        assertNull(server.takeRequest().getHeader("Range"))
    }

    @Test
    fun completePartialFileNeedsNoRequest() {
        val part = part(payload)
        downloader().download(server.url("/x.apk"), part, size)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun followsRedirectsAndKeepsTheRangeHeader() {
        val part = part(payload.copyOfRange(0, 1000))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/cdn/x.apk?sig=abc"))
        server.enqueue(rest(1000))
        downloader().download(server.url("/x.apk"), part, size)
        assertArrayEquals(payload, part.readBytes())
        assertEquals("bytes=1000-", server.takeRequest().getHeader("Range"))
        val second = server.takeRequest()
        assertEquals("/cdn/x.apk?sig=abc", second.path)
        assertEquals("bytes=1000-", second.getHeader("Range"))
    }

    @Test
    fun redirectToADisallowedHostIsStoppedBeforeAnyRequest() {
        val other = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/evil.apk").toString()))
            val policy: (HttpUrl) -> Boolean = { it.port == server.port }
            val e = assertThrows(UpdateException::class.java) {
                downloader(policy).download(server.url("/x.apk"), part(), size)
            }
            assertTrue(e.message!!.contains("GitHub dışına"))
            assertEquals(0, other.requestCount)
        } finally {
            other.shutdown()
        }
    }

    @Test
    fun disallowedStartUrlIsNeverRequested() {
        assertThrows(UpdateException::class.java) {
            downloader { false }.download(server.url("/x.apk"), part(), size)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun tooManyRedirectsFail() {
        repeat(ApkDownloader.MAX_REDIRECTS + 1) {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/loop"))
        }
        val e = assertThrows(UpdateException::class.java) { downloader().download(server.url("/x.apk"), part(), size) }
        assertTrue(e.message!!.contains("yönlendirme"))
    }

    @Test
    fun httpErrorsBecomeTurkishMessages() {
        server.enqueue(MockResponse().setResponseCode(404))
        val e = assertThrows(UpdateException::class.java) { downloader().download(server.url("/x.apk"), part(), size) }
        assertTrue(e.message!!.contains("bulunamadı"))
    }

    @Test
    fun sizeMismatchIsRejectedAndNothingIsKept() {
        val part = part()
        server.enqueue(MockResponse().setBody(body(ByteArray(1000))))
        val e = assertThrows(UpdateException::class.java) { downloader().download(server.url("/x.apk"), part, size) }
        assertTrue(e.message!!.contains("boyutu"))
        assertFalse(part.exists())
    }

    @Test
    fun cancellationStopsAndKeepsThePartialFileForResume() {
        server.enqueue(MockResponse().setBody(body(payload)))
        val part = part()
        var progressCalls = 0
        assertThrows(CancellationException::class.java) {
            downloader().download(
                server.url("/x.apk"), part, size,
                isActive = { progressCalls < 2 },
                onProgress = { _, _ -> progressCalls++ }
            )
        }
        assertTrue(part.length() in 1 until size)
    }

    @Test
    fun droppedConnectionResumesAutomatically() {
        var first = true
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (first) {
                    first = false
                    return MockResponse().setBody(body(payload)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                }
                val from = request.getHeader("Range")!!.removePrefix("bytes=").removeSuffix("-").toInt()
                return rest(from)
            }
        }
        val part = part()
        downloader().download(server.url("/x.apk"), part, size)
        assertArrayEquals(payload, part.readBytes())
        assertEquals(2, server.requestCount)
    }
}
