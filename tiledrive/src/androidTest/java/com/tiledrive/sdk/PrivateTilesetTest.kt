package com.tiledrive.sdk

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tiledrive.sdk.MapHarness.Companion.lumaSpread
import com.tiledrive.sdk.MapHarness.Companion.onMain
import com.tiledrive.sdk.MapHarness.Companion.samples
import com.tiledrive.sdk.MapHarness.Companion.waitFor
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.log.Logger
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/** On-device tests for private tilesets that need the `X-Spatial-Token` header. */
@RunWith(AndroidJUnit4::class)
class PrivateTilesetTest {
    private val servers = ArrayList<MockWebServer>()
    private var harness: MapHarness? = null

    @After
    fun tearDown() {
        harness?.close()
        servers.forEach { it.shutdown() }
    }

    private class Site(val server: MockWebServer, val origin: String, val seen: CopyOnWriteArrayList<RecordedRequest>) {
        fun at(prefix: String) = seen.filter { it.requestUrl!!.encodedPath.startsWith(prefix) }
    }

    private fun site(handle: (String, RecordedRequest) -> MockResponse): Site {
        val server = MockWebServer().also { servers.add(it) }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val origin = "http://127.0.0.1:${server.port}"
        val seen = CopyOnWriteArrayList<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen.add(request)
                return handle(origin, request).setHeader("Cache-Control", "private, no-store")
            }
        }
        return Site(server, origin, seen)
    }

    private fun json(body: Any, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body.toString())

    private fun vector(): MockResponse {
        val out = Buffer()
        GzipSink(out).buffer().use { it.write(pointTile()) }
        return MockResponse().setHeader("Content-Type", "application/vnd.mapbox-vector-tile").setHeader("Content-Encoding", "gzip").setBody(out)
    }

    private fun image() = MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(png))

    private fun source(type: String, url: String) =
        JSONObject().put("type", type).put("tiles", JSONArray().put(url)).put("maxzoom", 12).apply { if (type == "raster") put("tileSize", 256) }

    private fun style(vararg sources: Pair<String, JSONObject>): JSONObject {
        val all = JSONObject()
        val layers = JSONArray().put(JSONObject().put("id", "bg").put("type", "background").put("paint", JSONObject().put("background-color", "#808080")))
        for ((id, src) in sources) {
            all.put(id, src)
            val layer = JSONObject().put("id", id).put("source", id)
            if (src.getString("type") == "raster") layer.put("type", "raster") else layer.put("type", "circle").put("source-layer", "pts")
            layers.put(layer)
        }
        return JSONObject().put("version", 8).put("sources", all).put("layers", layers)
    }

    private fun open(client: TileDriveClient, lat: Double = 10.0, lon: Double = 10.0, zoom: Double = 6.0): MapHarness {
        harness?.close()
        return MapHarness(client).also { h ->
            harness = h
            onMain { h.map.moveCamera(lat, lon, zoom) }
        }
    }

    private fun await(start: ((Any) -> Unit) -> Unit): Any {
        val result = AtomicReference<Any>()
        onMain { start { result.set(it) } }
        waitFor("callback") { result.get() != null }
        return result.get()
    }

    private fun overlay(h: MapHarness, id: Any): Any =
        await { done -> h.map.addRasterTileset("overlay", id, onLoaded = { done(it) }, onError = { done(it) }) }

    private fun signed(expires: Long, c: Char) = "hmd1.30.19.$expires." + c.toString().repeat(64)

    @Test
    fun privateTilesRenderAndTheTokenStaysHome() {
        val third = site { _, _ -> image() }
        val now = System.currentTimeMillis() / 1000
        val fresh = signed(now + 43200, 'b')
        val home = site { o, r ->
            val path = r.requestUrl!!.encodedPath
            val token = r.getHeader("X-Spatial-Token")
            when {
                path == "/maps/19/style.json" -> json(style("base" to source("vector", "$o/tiles/services/9/{z}/{x}/{y}.pbf?delivery=$fresh")))
                path.startsWith("/tiles/services/9/") ->
                    if (r.requestUrl!!.queryParameter("delivery") == fresh) vector() else json("{}", 401)
                path == "/tiles/services/7/style.json" && token == SECRET -> json(style(
                    "far" to source("raster", "${third.origin}/tiles/services/7/{z}/{x}/{y}.png"),
                    "hop" to source("raster", "$o/tiles/services/7/hop/{z}/{x}/{y}.png"),
                    "own" to source("vector", "$o/tiles/services/7/{z}/{x}/{y}.pbf"),
                ))
                path.startsWith("/tiles/services/7/hop/") ->
                    MockResponse().setResponseCode(302).setHeader("Location", "${third.origin}$path")
                path == "/tiles/services/7/tiles.json" && token == SECRET -> json(source("vector", "$o/tiles/services/7/{z}/{x}/{y}.pbf"))
                path.startsWith("/tiles/services/7/") && token == SECRET -> vector()
                path == "/raster/s/8/WebMercatorQuad/tilejson.json" && token == OTHER ->
                    json(source("raster", "$o/raster/s/8/tiles/WebMercatorQuad/{z}/{x}/{y}.png"))
                path.startsWith("/raster/s/8/") && token == OTHER -> image()
                else -> json("""{"detail":"unknown service"}""", 404)
            }
        }
        val client = TileDriveClient(TileDriveConfig(url = home.origin))
        client.setTilesetToken(7, SECRET)
        client.setTilesetToken(8, OTHER)
        client.setTilesetToken(9, "unused-secret")
        val h = open(client)

        h.load { loadTileset(7, it) }
        waitFor("private features") { h.renderedCount("own") > 0 }
        waitFor("third-party tiles") { third.at("/tiles/services/7/hop/").isNotEmpty() && third.seen.size > third.at("/tiles/services/7/hop/").size }
        assertTrue(third.seen.none { it.headers.toString().contains("secret") || it.path!!.contains("secret") })

        // A public map keeps working, renews its signed URLs, and carries a private overlay.
        h.load { loadPublishedMap(19, false, it) }
        waitFor("public features") { h.renderedCount("base") > 0 }
        assertTrue(overlay(h, 8) is Style)
        waitFor("overlay tiles") { home.at("/raster/s/8/tiles/").isNotEmpty() }
        onMain { h.map.addVectorTileset("mine", 7, "pts", CircleLayer("mine", "mine")) }
        waitFor("private overlay") { h.renderedCount("mine") > 0 }
        val stale = signed(now - 60, 'a')
        val code = client.http.newCall(Request.Builder().url("${home.origin}/tiles/services/9/3/1/1.pbf?delivery=$stale").build())
            .execute().use { it.code }
        assertEquals(200, code)
        assertTrue((home.at("/tiles/services/9/") + home.at("/maps/")).all { it.getHeader("X-Spatial-Token") == null })
        assertTrue(home.at("/raster/s/8/").all { it.getHeader("X-Spatial-Token") == OTHER })
        h.awaitIdle()
        assertTrue(samples(h.snapshot()).count { Color.blue(it) > 140 && Color.red(it) < 80 } > 100)

        Logger.e("TileDriveTest", "probe X-Spatial-Token: $SECRET and $OTHER")
        Thread.sleep(500)
        val log = Runtime.getRuntime().exec(arrayOf("logcat", "-d")).inputStream.bufferedReader().readText()
        assertFalse(log.contains(SECRET) || log.contains(OTHER))

        // MapLibre must not show its cached copy once the token is gone.
        Thread.sleep(2000)
        client.removeTilesetToken(7)
        val again = open(client)
        val errors = CopyOnWriteArrayList<TileDriveError>()
        val loaded = AtomicReference<Style>()
        onMain {
            again.map.onMapError = { errors.add(it) }
            again.map.loadTileset(7) { loaded.set(it) }
        }
        waitFor("refusal after removal") { errors.isNotEmpty() || loaded.get() != null }
        assertTrue("cached private style was reused", loaded.get() == null)
    }

    @Test
    fun wrongTokenIsReported() {
        val home = site { _, r -> if (r.path == "/plain.json") json(style()) else json("""{"detail":"unknown service"}""", 404) }
        val client = TileDriveClient(TileDriveConfig(url = home.origin, apiKey = "sct_example"))
        client.setTilesetToken(7, SECRET)
        val h = open(client)
        val mapErrors = CopyOnWriteArrayList<TileDriveError>()
        val tileErrors = CopyOnWriteArrayList<TileLoadError>()
        onMain {
            h.map.onMapError = { mapErrors.add(it) }
            h.map.onTileError = { tileErrors.add(it) }
            h.map.loadTileset(7)
        }
        waitFor("style error") { mapErrors.isNotEmpty() }
        assertTrue(mapErrors[0] is NotFoundError)
        h.failure.set(null)
        h.load { loadStyle("${home.origin}/plain.json", it) }
        onMain { h.map.addVectorTileset("mine", 7, "pts", CircleLayer("mine", "mine")) }
        waitFor("source error") { tileErrors.isNotEmpty() }
        assertEquals(404, tileErrors[0].status)
        assertTrue(overlay(h, 7) is NotFoundError)
        assertTrue(home.seen.none { it.path!!.contains("key=") })
    }

    /**
     * Runs against a TileDrive server when `privateServer` and `privateFixture` are set.
     * The fixture is a JSON file in the test app's external files directory.
     */
    @Test
    fun liveServer() {
        val args = InstrumentationRegistry.getArguments()
        val url = args.getString("privateServer")
        val file = args.getString("privateFixture")
        assumeTrue("privateServer not set", url != null && file != null)
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
        val fx = JSONObject(File(dir, file!!).readText())
        fun id(k: String) = fx.getJSONObject(k).getInt("id")
        fun token(k: String) = fx.getJSONObject(k).getString("token")
        val kinds = listOf("vec", "img", "dem", "cog")
        val comm = fx.getInt("comm")
        val map = fx.getInt("map")
        val seen = CopyOnWriteArrayList<Pair<HttpUrl, Int>>()
        fun client(key: String?, tokens: Boolean = true) = TileDriveClient(TileDriveConfig(url = url!!, apiKey = key)).apply {
            if (tokens) kinds.forEach { setTilesetToken(id(it), token(it)) }
            observeTraffic { u, code -> seen.add(u to code) }
        }
        fun status(c: OkHttpClient, u: String) = c.newCall(Request.Builder().url(u).build()).execute().use { it.code }
        fun log(m: String) { Log.i("TileDriveAcceptance", Redaction.redact(m)) }
        fun loaded(prefix: String) = seen.any { (u, code) -> code == 200 && u.encodedPath.startsWith(prefix) && TileCoordinates.parse(u.encodedPath) != null }

        val key = fx.getString("key")
        val tile = "$url/tiles/services/${id("vec")}/1/1/1.pbf"
        assertEquals(404, status(client(null, false).http, tile))
        assertEquals(404, status(client(key, false).http, tile))
        val wrong = client(null, false).apply { setTilesetToken(id("vec"), token("img")) }
        assertEquals(404, status(wrong.http, tile))

        for (k in listOf(null, key)) {
            val c = client(k)
            assertEquals(200, status(c.http, tile))
            runBlocking {
                assertTrue(c.tilesetTileJson(id("vec")).getJSONArray("tiles").length() > 0)
                assertTrue(c.tilesetStyleJson(id("cog")).has("sources"))
                assertTrue(TilesetResolver(c).raster(id("cog")).tiles[0].contains("/raster/s/"))
                assertEquals(TerrainEncoding.TERRARIUM, TilesetResolver(c).terrain(id("dem")).encoding)
            }
            log("private HTTP checks passed, with API token: ${k != null}")
        }

        val c = client(null)
        val h = open(c, -41.0, 135.0, 2.0)
        seen.clear()
        val style = h.load { loadTileset(id("vec"), it) }
        val layer = onMain { style.layers.first { it is CircleLayer }.id }
        waitFor("live private features") { h.renderedCount(layer) > 0 }
        assertTrue(overlay(h, id("img")) is Style)
        waitFor("live private raster") { loaded("/tiles/services/${id("img")}/") }
        assertEquals(TerrainEncoding.TERRARIUM, await { done -> h.map.enableTerrain(id("dem"), 0.8f, null, { done(it) }, { done(it) }) })
        waitFor("live private terrain") { loaded("/tiles/services/${id("dem")}/") }
        h.awaitIdle()
        h.snapshot("private-live")
        onMain { h.map.moveCamera(40.0, -105.0, 8.0) }
        val cog = await { done -> h.map.addRasterTileset("cog", id("cog"), onLoaded = { done(it) }, onError = { done(it) }) }
        assertTrue("$cog", cog is Style)
        waitFor("live private GeoTIFF") { loaded("/raster/s/${id("cog")}/") }
        h.awaitIdle()
        assertTrue(lumaSpread(h.snapshot("private-live-cog")) > 5)
        log("private map rendering passed")

        // Public map and renewal, with an access token registered for the same tileset.
        c.setTilesetToken(comm, "unused-secret")
        onMain { h.map.moveCamera(-41.0, 135.0, 2.0) }
        seen.clear()
        val pub = h.load { loadPublishedMap(map, false, it) }
        val pubLayer = onMain { pub.layers.first { it is CircleLayer }.id }
        waitFor("live public features") { h.renderedCount(pubLayer) > 0 }
        val base = "$url/tiles/services/$comm/1/1/1.pbf?delivery="
        assertEquals(401, status(OkHttpClient(), base + fx.getString("expired_m")))
        assertEquals(200, status(c.http, base + fx.getString("expired_m")))
        assertEquals(200, status(client(null).http, base + fx.getString("expired_m")))
        assertEquals(401, status(OkHttpClient(), base + fx.getString("expired_c")))
        assertEquals(200, status(client(key).http, base + fx.getString("expired_c")))
        log("public map and renewal passed")
    }

    private companion object {
        const val SECRET = "device-private-secret-7"
        const val OTHER = "device-private-secret-8"

        val png: ByteArray by lazy {
            val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 90, 160)) }
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }

        fun pointTile(): ByteArray {
            // One point at (2048, 2048) in layer "pts".
            val feature = byteArrayOf(0x18, 1, 0x22, 5, 9, 0x80.toByte(), 0x20, 0x80.toByte(), 0x20)
            val layer = byteArrayOf(0x0a, 3, 'p'.code.toByte(), 't'.code.toByte(), 's'.code.toByte(), 0x12, feature.size.toByte()) +
                feature + byteArrayOf(0x28, 0x80.toByte(), 0x20, 0x78, 2)
            return byteArrayOf(0x1a, layer.size.toByte()) + layer
        }
    }
}
