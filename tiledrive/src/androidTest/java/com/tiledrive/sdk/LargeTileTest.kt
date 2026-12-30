package com.tiledrive.sdk

import android.graphics.RectF
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tiledrive.sdk.MapHarness.Companion.onMain
import com.tiledrive.sdk.MapHarness.Companion.waitFor
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import okio.GzipSink
import okio.GzipSource
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.tile.TileOperation
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.sinh

/**
 * On-device tests for large vector tiles.
 *
 * The tests that use real tiles run only when the `largeTiles` instrumentation
 * argument names a directory, inside the test app's external files directory,
 * that holds gzip-compressed tiles named `{tileset}_{z}_{x}_{y}_{layer}.gz`.
 */
@RunWith(AndroidJUnit4::class)
class LargeTileTest {
    private val server = MockWebServer()
    private val tiles = ConcurrentHashMap<String, ByteString>()
    private val styles = ConcurrentHashMap<String, String>()
    private lateinit var o: String
    private lateinit var client: TileDriveClient
    private var harness: MapHarness? = null

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                styles[path]?.let { return MockResponse().setHeader("Content-Type", "application/json").setBody(it) }
                val tile = tiles[path] ?: tiles[path.substringBeforeLast('/').substringBeforeLast('/').substringBeforeLast('/')]
                    ?: return MockResponse().setResponseCode(204)
                return MockResponse().setHeader("Content-Type", "application/vnd.mapbox-vector-tile")
                    .setHeader("Content-Encoding", "gzip").setHeader("Cache-Control", "private, no-store")
                    .setBody(Buffer().write(tile))
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        o = "http://127.0.0.1:${server.port}"
        client = TileDriveClient(TileDriveConfig(url = o, timeoutMs = 180_000))
    }

    @After
    fun tearDown() {
        harness?.close()
        server.shutdown()
    }

    private fun style(name: String, z: Int, layer: String, bounds: List<Double>? = null): String {
        val source = JSONObject().put("type", "vector").put("minzoom", z).put("maxzoom", z)
            .put("tiles", JSONArray().put("$o/tiles/services/$name/{z}/{x}/{y}.pbf"))
        if (bounds != null) source.put("bounds", JSONArray(bounds))
        fun layer(type: String, geometry: String, paint: JSONObject) = JSONObject().put("id", type).put("type", type)
            .put("source", "s").put("source-layer", layer).put("paint", paint)
            .put("filter", JSONArray(listOf("==", "\$type", geometry)))
        val layers = JSONArray()
            .put(JSONObject().put("id", "bg").put("type", "background").put("paint", JSONObject().put("background-color", "#ffffff")))
            .put(layer("fill", "Polygon", JSONObject().put("fill-color", "#3388ff")))
            .put(layer("line", "LineString", JSONObject().put("line-color", "#3388ff")))
            .put(layer("circle", "Point", JSONObject().put("circle-color", "#3388ff").put("circle-radius", 3)))
        styles["/$name.json"] = JSONObject().put("version", 8).put("sources", JSONObject().put("s", source)).put("layers", layers).toString()
        return "$o/$name.json"
    }

    private fun lon(x: Double, z: Int) = x / (1 shl z) * 360 - 180
    private fun lat(y: Double, z: Int) = Math.toDegrees(atan(sinh(PI * (1 - 2 * y / (1 shl z)))))

    private fun parsed(h: MapHarness): CopyOnWriteArrayList<TileCoordinates> {
        val done = CopyOnWriteArrayList<TileCoordinates>()
        onMain {
            h.view.addOnTileActionListener { op, x, y, z, _, _, _ ->
                if (op == TileOperation.EndParse) done.add(TileCoordinates(z, x, y))
            }
        }
        return done
    }

    private fun open(): MapHarness = MapHarness(client).also { harness = it }

    @Test
    fun largeTileRendersEveryFeature() {
        tiles["/tiles/services/1"] = gzip(pointTile(2000, 4 * 1024 * 1024))
        val sizes = CopyOnWriteArrayList<Long>()
        client.tileLoader!!.observer = { _, _, size -> sizes.add(size) }
        val url = style("1", 0, "pts")
        val h = open()
        onMain { h.map.moveCamera(0.0, 0.0, 0.0) }
        h.load { loadStyle(url, it) }
        waitFor("features") { h.renderedCount("circle") > 0 }
        h.awaitIdle()
        assertTrue(sizes.any { it > 4 * 1024 * 1024 })
        val count = h.renderedCount("circle")
        assertTrue("rendered $count", count >= 1900)
    }

    @Test
    fun tileOverTheLimitIsReported() {
        tiles["/tiles/services/2"] = gzip(pointTile(10, 3 * 1024 * 1024))
        client.maxTileBytes = 1_000_000
        val url = style("2", 0, "pts")
        val errors = CopyOnWriteArrayList<TileLoadError>()
        val h = open()
        onMain { h.map.onTileError = { errors.add(it) } }
        h.load { loadStyle(url, it) }
        waitFor("tile error") { errors.isNotEmpty() }
        assertTrue(errors[0].message, errors[0].message!!.contains("exceeds the limit"))
        assertEquals(0, errors[0].z)
    }

    private class Real(val id: String, val z: Int, val x: Int, val y: Int, val layer: String, val wire: ByteString) {
        val name get() = "$id/$z/$x/$y"
    }

    private fun realTiles(): List<Real> {
        val dir = InstrumentationRegistry.getArguments().getString("largeTiles")
        assumeTrue("largeTiles not set", dir != null)
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), dir!!)
        val found = root.listFiles().orEmpty().filter { it.name.endsWith(".gz") }.sortedBy { it.length() }.map { file ->
            val p = file.name.removeSuffix(".gz").split('_', limit = 5)
            Real(p[0], p[1].toInt(), p[2].toInt(), p[3].toInt(), p[4], file.readBytes().toByteString())
        }
        assertTrue("no tiles in $dir", found.isNotEmpty())
        return found
    }

    private fun log(message: String) {
        Log.i("TileDriveAcceptance", message)
    }

    private fun mb(bytes: Long) = TileLoader.megabytes(bytes)

    /** Samples Java heap and native heap use. */
    private class Sampler {
        private val runtime = Runtime.getRuntime()
        private fun java() = runtime.totalMemory() - runtime.freeMemory()
        val javaStart: Long
        val nativeStart: Long
        @Volatile var javaPeak: Long
        @Volatile var nativePeak: Long
        @Volatile private var running = true
        private val thread: Thread

        init {
            repeat(2) { runtime.gc(); Thread.sleep(200) }
            javaStart = java(); nativeStart = Debug.getNativeHeapAllocatedSize()
            javaPeak = javaStart; nativePeak = nativeStart
            thread = Thread {
                while (running) {
                    javaPeak = maxOf(javaPeak, java())
                    nativePeak = maxOf(nativePeak, Debug.getNativeHeapAllocatedSize())
                    Thread.sleep(2)
                }
            }.apply { start() }
        }

        fun stop(): Sampler { running = false; thread.join(); return this }
        val javaGrowth get() = javaPeak - javaStart
        val nativeGrowth get() = nativePeak - nativeStart
        fun nativeNow() = Debug.getNativeHeapAllocatedSize() - nativeStart
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toByteString()

    /** Loads [count] copies at once the way MapLibre does. Returns digests, or the failure. */
    private fun fetch(count: Int, path: String, legacy: Boolean): List<Any> {
        val out = CopyOnWriteArrayList<Any>()
        val done = CountDownLatch(count)
        repeat(count) {
            val request = Request.Builder().url(o + path).build()
            val callback = object : Callback {
                override fun onFailure(call: Call, e: IOException) { out.add(e.toString()); done.countDown() }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        out.add(digest(response.use { it.body!!.bytes() }))
                    } catch (error: OutOfMemoryError) {
                        out.add("OutOfMemoryError")
                    } finally {
                        done.countDown()
                    }
                }
            }
            val factory: Call.Factory = if (legacy) client.mapHttp else TileLoader(
                client.mapHttp, { true }, {}, { TileReceiver { _, body -> out.add(digest(body)); done.countDown() } },
            )
            factory.newCall(request).enqueue(callback)
        }
        assertTrue(done.await(300, TimeUnit.SECONDS))
        return out
    }

    @Test
    fun realTilesUseLessHeap() {
        val real = realTiles()
        log("heap limit ${mb(Runtime.getRuntime().maxMemory())}")
        // The default path can exhaust the heap and end the process, so it runs last.
        val modes = when (InstrumentationRegistry.getArguments().getString("legacy")) {
            "true" -> listOf(true)
            "false" -> listOf(false)
            else -> listOf(false, true)
        }
        for (tile in real) {
            val path = "/tiles/services/${tile.name}.pbf"
            tiles[path] = tile.wire
            val sha = MessageDigest.getInstance("SHA-256")
            var size = 0L
            GzipSource(Buffer().write(tile.wire)).buffer().inputStream().use { input ->
                val chunk = ByteArray(65536)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    sha.update(chunk, 0, n); size += n
                }
            }
            val expected = sha.digest().toByteString()
            for (count in listOf(1, 4)) {
                for (legacy in modes) {
                    val sampler = Sampler()
                    val start = System.currentTimeMillis()
                    val result = fetch(count, path, legacy)
                    sampler.stop()
                    val good = result.count { it == expected }
                    log("${tile.name} wire=${mb(tile.wire.size.toLong())} raw=${mb(size)} x$count ${if (legacy) "before" else "after"}: " +
                        "heap +${mb(sampler.javaGrowth)} ok=$good/$count ${result.filterIsInstance<String>().distinct()} ${System.currentTimeMillis() - start}ms")
                    if (!legacy) assertEquals("${tile.name}: $result", count, good)
                }
            }
        }
    }

    @Test
    fun realTilesRender() {
        val real = realTiles()
        val legacy = InstrumentationRegistry.getArguments().getString("legacy") == "true"
        val h = open()
        if (legacy) HttpRequestUtil.setOkHttpClient(client.mapHttp)
        val done = parsed(h)
        val errors = CopyOnWriteArrayList<String>()
        onMain { h.map.onTileError = { errors.add(it.message.orEmpty()) } }
        styles["/blank.json"] = """{"version":8,"sources":{},"layers":[]}"""
        fun clear() {
            h.load { loadStyle("$o/blank.json", it) }
            h.awaitIdle()
            Thread.sleep(1000)
        }
        clear()
        for (tile in real) {
            val id = "${tile.id}${tile.z}"
            tiles["/tiles/services/$id/${tile.z}/${tile.x}/${tile.y}.pbf"] = tile.wire
            val e = 0.01
            val url = style(id, tile.z, tile.layer, listOf(
                lon(tile.x + e, tile.z), lat(tile.y + 1 - e, tile.z), lon(tile.x + 1 - e, tile.z), lat(tile.y + e, tile.z),
            ))
            onMain { h.map.moveCamera(lat(tile.y + 0.5, tile.z), lon(tile.x + 0.5, tile.z), tile.z + 0.5) }
            val sampler = Sampler()
            val start = System.currentTimeMillis()
            h.load { loadStyle(url, it) }
            waitFor("parse of ${tile.name}", 240_000) { TileCoordinates(tile.z, tile.x, tile.y) in done || errors.isNotEmpty() }
            assertTrue("$errors", errors.isEmpty())
            h.awaitIdle()
            val ms = System.currentTimeMillis() - start
            sampler.stop()
            val features = onMain {
                h.map.map!!.queryRenderedFeatures(RectF(h.view.width / 2f - 50, h.view.height / 2f - 50, h.view.width / 2f + 50, h.view.height / 2f + 50), "fill", "line", "circle").size
            }
            log("${tile.name} render ${if (legacy) "before" else "after"}: heap +${mb(sampler.javaGrowth)} native peak +${mb(sampler.nativeGrowth)} " +
                "native kept +${mb(sampler.nativeNow())} ${ms}ms features near center=$features")
            assertTrue("nothing drawn for ${tile.name}", MapHarness.lumaSpread(h.snapshot("large-${tile.name.replace('/', '-')}")) > 0)
            clear()
        }
        // Several copies of the largest tile on screen together, then repeated visits.
        val big = real.last()
        tiles["/tiles/services/999"] = big.wire
        val url = style("999", big.z, big.layer)
        val sampler = Sampler()
        done.clear()
        onMain { h.map.moveCamera(lat(big.y.toDouble(), big.z), lon(big.x.toDouble(), big.z), big.z + 0.2) }
        h.load { loadStyle(url, it) }
        waitFor("four large tiles", 300_000) { done.toSet().size >= 4 || errors.isNotEmpty() }
        assertTrue("$errors", errors.isEmpty())
        sampler.stop()
        log("${big.name} x4 render ${if (legacy) "before" else "after"}: heap +${mb(sampler.javaGrowth)} native peak +${mb(sampler.nativeGrowth)}")
        clear()
        val again = Sampler()
        for (visit in 1..3) {
            done.clear()
            onMain { h.map.moveCamera(lat(big.y + 0.5, big.z), lon(big.x + 0.5 + visit, big.z), big.z + 0.5) }
            h.load { loadStyle(url, it) }
            waitFor("visit $visit", 240_000) { done.isNotEmpty() || errors.isNotEmpty() }
            assertTrue("$errors", errors.isEmpty())
            h.awaitIdle()
            clear()
        }
        again.stop()
        log("${big.name} 3 visits ${if (legacy) "before" else "after"}: heap +${mb(again.javaGrowth)} native peak +${mb(again.nativeGrowth)} native kept +${mb(again.nativeNow())}")
    }

    /** Loads the same tiles from the server they came from. Needs `largeTilesLive` and the live credentials. */
    @Test
    fun liveTilesRender() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("largeTilesLive not set", args.getString("largeTilesLive") == "true")
        val real = realTiles()
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
        val key = File(dir, args.getString("tiledriveTokenFile")!!).readText().trim()
        client = TileDriveClient(TileDriveConfig(url = args.getString("tiledriveUrl")!!, apiKey = key, timeoutMs = 180_000))
        val sizes = ConcurrentHashMap<String, Long>()
        client.tileLoader!!.observer = { u, _, size -> sizes[u.encodedPath] = size }
        val h = open()
        val done = parsed(h)
        val errors = CopyOnWriteArrayList<String>()
        onMain { h.map.onTileError = { errors.add(it.message.orEmpty()) } }
        for (tile in real) {
            done.clear()
            onMain { h.map.moveCamera(lat(tile.y + 0.5, tile.z), lon(tile.x + 0.5, tile.z), tile.z + 0.5) }
            val sampler = Sampler()
            h.load { loadTileset(tile.id, it) }
            waitFor("live ${tile.name}", 240_000) { TileCoordinates(tile.z, tile.x, tile.y) in done || errors.isNotEmpty() }
            assertTrue("$errors", errors.isEmpty())
            h.awaitIdle()
            sampler.stop()
            val size = sizes["/tiles/services/${tile.name}.pbf"]
            assertTrue("${tile.name} bypassed the loader", size != null)
            log("${tile.name} live: raw=${mb(size!!)} heap +${mb(sampler.javaGrowth)} native peak +${mb(sampler.nativeGrowth)}")
        }
    }

    private companion object {
        fun gzip(bytes: ByteArray): ByteString {
            val out = Buffer()
            GzipSink(out).buffer().use { it.write(bytes) }
            return out.readByteString()
        }

        /** A grid of points plus one unused attribute value of [padding] bytes. */
        fun pointTile(count: Int, padding: Int): ByteArray {
            fun varint(out: ByteArrayOutputStream, value: Int) {
                var v = value
                while (v >= 0x80) { out.write((v and 0x7f) or 0x80); v = v ushr 7 }
                out.write(v)
            }
            fun field(out: ByteArrayOutputStream, n: Int, body: ByteArray) {
                varint(out, (n shl 3) or 2); varint(out, body.size); out.write(body)
            }
            fun int(out: ByteArrayOutputStream, n: Int, v: Int) { varint(out, n shl 3); varint(out, v) }
            val layer = ByteArrayOutputStream()
            int(layer, 15, 2)
            field(layer, 1, "pts".toByteArray())
            for (i in 0 until count) {
                val geometry = ByteArrayOutputStream().also { g ->
                    varint(g, 9); varint(g, (1300 + (i % 50) * 30) shl 1); varint(g, (1400 + (i / 50) * 30) shl 1)
                }.toByteArray()
                field(layer, 2, ByteArrayOutputStream().also { int(it, 1, i + 1); int(it, 3, 1); field(it, 4, geometry) }.toByteArray())
            }
            field(layer, 3, "pad".toByteArray())
            field(layer, 4, ByteArrayOutputStream().also { field(it, 1, ByteArray(padding) { i -> (97 + i % 26).toByte() }) }.toByteArray())
            int(layer, 5, 4096)
            return ByteArrayOutputStream().also { field(it, 3, layer.toByteArray()) }.toByteArray()
        }
    }
}
