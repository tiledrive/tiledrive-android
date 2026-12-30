package com.tiledrive.sdk

import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class TileLoaderTest {
    private val server = MockWebServer()
    private val failures = CopyOnWriteArrayList<MapFailure>()
    private lateinit var url: String

    @Before
    fun setUp() {
        server.start()
        url = server.url("/tiles/services/7/1/0/0.pbf").toString()
    }

    @After
    fun tearDown() = server.shutdown()

    private fun gzip(bytes: ByteArray): Buffer {
        val out = Buffer()
        GzipSink(out).buffer().use { it.write(bytes) }
        return out
    }

    private fun zipped(bytes: ByteArray) = MockResponse().setHeader("Content-Encoding", "gzip").setBody(gzip(bytes))

    private class Result(val bytes: ByteArray?, val direct: Boolean, val error: IOException?, val code: Int)

    private fun loader(receiver: () -> TileReceiver?) = TileLoader(OkHttpClient(), { true }, { failures.add(it) }, receiver)

    private fun start(loader: TileLoader, done: CompletableFuture<Result>, target: String = url): Call {
        val call = loader.newCall(Request.Builder().url(target).build())
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { done.complete(Result(null, false, e, 0)) }
            override fun onResponse(call: Call, response: Response) {
                done.complete(Result(response.use { it.body!!.bytes() }, false, null, response.code))
            }
        })
        return call
    }

    private fun load(limit: Long = 0, target: String = url): Result {
        val done = CompletableFuture<Result>()
        val loader = loader { TileReceiver { r, b -> done.complete(Result(b, true, null, r.code)) } }
        loader.limit = limit
        start(loader, done, target)
        return done.get(20, TimeUnit.SECONDS)
    }

    private val small = Random(1).nextBytes(5000) + ByteArray(20000)
    private val large = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }

    @Test
    fun tilesArriveComplete() {
        server.enqueue(zipped(small))
        server.enqueue(zipped(large))
        server.enqueue(MockResponse().setBody(Buffer().write(small)))
        server.enqueue(MockResponse().setChunkedBody(Buffer().write(large), 4096))
        server.enqueue(MockResponse().setHeader("Content-Encoding", "gzip").setChunkedBody(gzip(large), 4096))
        for (expected in listOf(small, large, small, large, large)) {
            val result = load()
            assertTrue(result.direct)
            assertArrayEquals(expected, result.bytes)
        }
        assertEquals("gzip", server.takeRequest().getHeader("Accept-Encoding"))
    }

    @Test
    fun multiMemberGzipIsComplete() {
        server.enqueue(MockResponse().setHeader("Content-Encoding", "gzip").setBody(gzip(small).apply { writeAll(gzip(large)) }))
        assertArrayEquals(small + large, load().bytes)
    }

    @Test
    fun otherResponsesUseTheNormalPath() {
        server.enqueue(zipped(small).setResponseCode(403))
        val refused = load()
        assertEquals(403, refused.code)
        assertArrayEquals(small, refused.bytes)
        server.enqueue(MockResponse().setResponseCode(204))
        assertEquals(204, load().code)
        server.enqueue(zipped(small))
        val document = load(target = server.url("/tiles/services/7/tiles.json").toString())
        assertTrue(!document.direct)
        assertArrayEquals(small, document.bytes)
    }

    @Test
    fun foreignAndUnknownCallersAreUntouched() {
        val plain = OkHttpClient()
        val request = Request.Builder().url(url).build()
        assertNull(loader { null }.newCall(request).request().header("Accept-Encoding"))
        val foreign = TileLoader(plain, { false }, {}, { TileReceiver { _, _ -> } })
        assertSame(request, foreign.newCall(request).request())
        val ranged = request.newBuilder().header("Range", "bytes=0-9").build()
        assertSame(ranged, loader { TileReceiver { _, _ -> } }.newCall(ranged).request())
    }

    @Test
    fun corruptGzipFails() {
        val body = gzip(small)
        server.enqueue(MockResponse().setHeader("Content-Encoding", "gzip").setBody(body.readByteString(body.size / 2).let { Buffer().write(it) }))
        assertTrue(load().error is IOException)
    }

    @Test
    fun oversizedTileIsReported() {
        server.enqueue(zipped(large))
        server.enqueue(MockResponse().setBody(Buffer().write(large)))
        server.enqueue(zipped(small))
        repeat(2) {
            val result = load(limit = 1_000_000)
            assertNull(result.bytes)
            assertEquals(IOException::class.java, result.error!!.javaClass)
        }
        assertEquals(2, failures.size)
        assertTrue(failures[0].message("Tile").contains("exceeds the limit of 1.0 MB"))
        assertArrayEquals(small, load(limit = 1_000_000).bytes)
    }

    @Test
    fun outOfMemoryIsReportedAndReleasesTheTurn() {
        server.enqueue(zipped(large))
        server.enqueue(zipped(large))
        val done = CompletableFuture<Result>()
        start(loader { TileReceiver { _, _ -> throw OutOfMemoryError() } }, done)
        assertTrue(done.get(20, TimeUnit.SECONDS).error!!.message!!.contains("not enough memory for tile of 3.1 MB"))
        assertEquals(1, failures.size)
        assertArrayEquals(large, load().bytes)
    }

    @Test
    fun largeTilesTakeTurns() {
        val body = gzip(large).readByteString()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse().setHeader("Content-Encoding", "gzip").setBody(Buffer().write(body))
        }
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val all = (0 until 5).map { i ->
            val done = CompletableFuture<Result>()
            val loader = loader {
                TileReceiver { r, b ->
                    peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                    Thread.sleep(50)
                    active.decrementAndGet()
                    done.complete(Result(b, true, null, r.code))
                }
            }
            start(loader, done, server.url("/tiles/services/7/3/$i/0.pbf").toString())
            done
        }
        for (done in all) assertEquals(large.size, done.get(20, TimeUnit.SECONDS).bytes!!.size)
        assertEquals(1, peak.get())
    }
}
