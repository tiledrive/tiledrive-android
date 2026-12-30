package com.tiledrive.sdk

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tiledrive.sdk.MapHarness.Companion.lumaSpread
import com.tiledrive.sdk.MapHarness.Companion.onMain
import com.tiledrive.sdk.MapHarness.Companion.samples
import com.tiledrive.sdk.MapHarness.Companion.waitFor
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.maplibre.android.log.Logger
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.PropertyFactory
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlin.math.sin

/** On-device tests for delivery renewal, tileset sources, saved camera, and error callbacks. */
@RunWith(AndroidJUnit4::class)
class MapRenewalTest {
    @get:Rule val name = TestName()
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val now = AtomicLong(System.currentTimeMillis() / 1000)
    private val serial = AtomicInteger()
    private val revoked = CopyOnWriteArrayList<String>()
    private val issuedTokens = CopyOnWriteArrayList<String>()
    @Volatile private var issuerDown = false
    @Volatile private var tileStatus = 200
    private lateinit var o: String
    private lateinit var client: TileDriveClient
    private lateinit var harness: MapHarness

    private fun issue(prefix: String, suffix: String = ""): String {
        val token = "$prefix.${now.get() + TTL}$suffix." + "%064x".format(0xabc000 + serial.incrementAndGet())
        issuedTokens.add(token)
        return token
    }

    private fun json(body: Any, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body.toString())

    private fun bytes(body: ByteArray, type: String) =
        MockResponse().setHeader("Content-Type", type).setBody(Buffer().write(body))

    private fun style(sources: JSONObject = JSONObject(), vararg layers: JSONObject): JSONObject {
        val all = JSONArray().put(
            JSONObject().put("id", "bg").put("type", "background").put("paint", JSONObject().put("background-color", "#808080")),
        )
        layers.forEach { all.put(it) }
        return JSONObject().put("version", 8).put("sources", sources).put("layers", all)
    }

    private fun raster(url: String) = JSONObject().put("type", "raster").put("tileSize", 256).put("tiles", JSONArray().put(url))
    private fun rasterLayer(id: String) = JSONObject().put("id", id).put("type", "raster").put("source", id)

    private fun signedStyle(token: String) =
        style(JSONObject().put("base", raster("$o/basemap-svc/tiles/planet/{z}/{x}/{y}.png?delivery=$token")), rasterLayer("base"))

    private fun dem(token: String?, encoding: String = "terrarium"): JSONObject {
        val query = if (token == null) "" else "?delivery=$token"
        return JSONObject().put("type", "raster-dem").put("tiles", JSONArray().put("$o/tiles/services/76/{z}/{x}/{y}.png$query"))
            .put("tileSize", 512).put("encoding", encoding).put("minzoom", 0).put("maxzoom", 10)
            .put("bounds", JSONArray(listOf(-20, -20, 40, 40))).put("attribution", "Community elevation")
    }

    private fun handle(request: RecordedRequest): MockResponse {
        val url = request.requestUrl!!
        val path = url.encodedPath
        val delivery = url.queryParameter("delivery")
        val authed = request.getHeader("Authorization") == "Bearer $KEY"
        if (delivery != null) {
            val token = DeliveryToken.parse(delivery)
            if (token == null || token.expires < now.get() || delivery in revoked) return json("""{"detail":"authentication required"}""", 401)
        }
        fun issuer(build: () -> JSONObject): MockResponse = if (issuerDown) json("""{"detail":"down"}""", 503) else json(build())
        return when {
            path == "/basemap-svc/styles/test/plain.json" -> json(style())
            path == "/basemap-svc/styles/test/signed.json" ->
                if (authed) issuer { signedStyle(issue("hbd1.30.ms", ".28")) } else json("{}", 401)
            path == "/basemap-svc/styles/test/broken.json" ->
                json(style(JSONObject().put("bad", raster("$o/bad/{z}/{x}/{y}.png?delivery=${issue("hmd1.30.19")}")), rasterLayer("bad")))
            path == "/basemap-svc/styles/test/described.json" -> json(
                style().put("metadata", JSONObject().put("tiledrive:terrain", JSONObject().put("service", dem(null)))),
            )
            path == "/maps/19/style.json" -> issuer {
                val token = issue("hmd1.30.19")
                val doc = signedStyle(token)
                doc.getJSONObject("sources").put(
                    "scbm-protomaps",
                    JSONObject().put("type", "vector").put("tiles", JSONArray().put("$o/basemap-svc/tiles/v/{z}/{x}/{y}.pbf?delivery=$token")),
                )
                doc.getJSONArray("layers").put(
                    JSONObject().put("id", "scbm-buildings").put("type", "fill").put("source", "scbm-protomaps").put("source-layer", "buildings"),
                )
                doc.put("center", JSONArray(listOf(-75.7, 45.42))).put("zoom", 11).put("bearing", 30).put("pitch", 20)
            }
            path == "/api/v1/tilesets/76/tilejson" ->
                if (authed) issuer { dem(issue("hcd1.30.76", ".28")).put("format", "png") } else json("{}", 401)
            path == "/api/v1/tilesets/80/tilejson" -> json("""{"kind":"raster","tilejson_url":"$o/raster/s/80/tiles/WebMercatorQuad/{z}/{x}/{y}.png?bidx=1"}""")
            path == "/api/v1/tilesets/80/integration" -> json(
                JSONObject().put("kind", "raster").put("tile_size", 512).put("minzoom", 4).put("maxzoom", 9)
                    .put("bounds", JSONArray(listOf(9, 9, 11, 11))).put("attribution", "Aerial survey").put("attribution_declared", true)
                    .put("urls", JSONObject().put("tiles", "$o/raster/s/80/tiles/WebMercatorQuad/{z}/{x}/{y}.png?bidx=1")),
            )
            path == "/tiles/services/7/tiles.json" -> json(
                JSONObject().put("tilejson", "3.0.0").put("maxzoom", 14).put("tiles", JSONArray().put("$o/tiles/services/7/{z}/{x}/{y}.pbf")),
            )
            path.startsWith("/tiles/services/7/") -> bytes(vectorTile("parcels"), "application/x-protobuf")
            path.startsWith("/basemap-svc/tiles/v/") -> bytes(vectorTile("buildings"), "application/x-protobuf")
            path.startsWith("/tiles/services/76/") -> bytes(demTile, "image/png")
            path.startsWith("/basemap-svc/tiles/planet/") || path.startsWith("/raster/s/80/") ->
                if (tileStatus == 200) bytes(solid, "image/png") else json("{}", tileStatus)
            path.startsWith("/bad/") -> json("{}", 403)
            else -> json("{}", 404)
        }
    }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request)
                return handle(request).setHeader("Cache-Control", "no-store")
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        o = "http://127.0.0.1:${server.port}"
        open(if (name.methodName.startsWith("anonymous")) null else KEY)
    }


    private fun open(key: String?) {
        if (::harness.isInitialized) harness.close()
        client = TileDriveClient(TileDriveConfig(url = o, apiKey = key))
        client.renewal!!.clock = { now.get() }
        client.renewal!!.followServerClock = false
        harness = MapHarness(client)
        onMain { harness.map.moveCamera(10.0, 10.0, 8.0) }
    }

    @After
    fun tearDown() {
        if (::harness.isInitialized) harness.close()
        server.shutdown()
    }

    private fun at(prefix: String) = requests.filter { it.requestUrl!!.encodedPath.startsWith(prefix) }
    private fun RecordedRequest.delivery() = requestUrl!!.queryParameter("delivery")
    private fun tiles(token: String) = requests.filter { it.delivery() == token }

    private fun await(start: ((Any) -> Unit) -> Unit): Any {
        val result = AtomicReference<Any>()
        onMain { start { result.set(it) } }
        waitFor("callback") { result.get() != null }
        return result.get()
    }

    @Test
    fun renewalKeepsCameraOverlaysAndAuthentication() {
        val style = harness.load { loadBasemap("test", "signed", it) }
        onMain {
            val layer = FillLayer("overlay", "overlay").withProperties(PropertyFactory.fillColor("#ff0000"))
            harness.map.addVectorTileset("overlay", 7, "parcels", layer)
            harness.map.moveCamera(11.0, 12.0, 9.0, 15.0, 10.0)
        }
        waitFor("overlay") { harness.renderedCount("overlay") > 0 }
        val first = issuedTokens[0]
        waitFor("tiles") { tiles(first).isNotEmpty() }

        now.addAndGet(TTL + 60)
        onMain { harness.map.moveCamera(20.0, 25.0, 9.0, 15.0, 10.0) }
        waitFor("renewed tiles") { issuedTokens.size > 1 && tiles(issuedTokens[1]).isNotEmpty() }
        harness.awaitIdle()
        assertEquals(2, at("/basemap-svc/styles/test/signed.json").size)
        assertTrue(requests.all { it.getHeader("Authorization") == "Bearer $KEY" })
        onMain {
            assertTrue(harness.map.map!!.style === style)
            assertNotNull(style.getLayer("overlay"))
            val camera = harness.map.map!!.cameraPosition
            assertEquals(20.0, camera.target!!.latitude, 0.01)
            assertEquals(25.0, camera.target!!.longitude, 0.01)
            assertEquals(9.0, camera.zoom, 0.01)
            assertEquals(15.0, camera.bearing, 0.1)
        }
        waitFor("overlay after renewal") { harness.renderedCount("overlay") > 0 }
    }

    @Test
    fun rejectedTokenIsReplacedAndRetried() {
        val errors = CopyOnWriteArrayList<TileLoadError>()
        harness.map.onTileError = { errors.add(it) }
        harness.load { loadBasemap("test", "signed", it) }
        val first = issuedTokens[0]
        waitFor("tiles") { tiles(first).isNotEmpty() }
        revoked.add(first)
        onMain { harness.map.moveCamera(-30.0, 100.0, 8.0) }
        waitFor("retried tiles") { issuedTokens.size > 1 && tiles(issuedTokens[1]).isNotEmpty() }
        harness.awaitIdle()
        assertEquals(2, issuedTokens.size)
        assertTrue(errors.joinToString { it.message.orEmpty() }, errors.isEmpty())
    }

    @Test
    fun anonymousPublicMapRenewsAndAppliesSavedCamera() {
        val style = harness.load { loadPublishedMap(19, it) }
        onMain {
            val camera = harness.map.map!!.cameraPosition
            assertEquals(45.42, camera.target!!.latitude, 0.01)
            assertEquals(-75.7, camera.target!!.longitude, 0.01)
            assertEquals(11.0, camera.zoom, 0.01)
            assertEquals(30.0, camera.bearing, 0.1)
            assertEquals(20.0, camera.tilt, 0.1)
            harness.map.enable3dBuildings()
            val layer = style.getLayerAs<FillExtrusionLayer>("tiledrive-3d-buildings")!!
            assertEquals("scbm-protomaps", layer.sourceId)
            assertEquals("buildings", layer.sourceLayer)
        }
        waitFor("tiles") { tiles(issuedTokens[0]).isNotEmpty() }
        now.addAndGet(TTL + 60)
        onMain { harness.map.moveCamera(40.0, -70.0, 11.0) }
        waitFor("renewed tiles") { issuedTokens.size > 1 && tiles(issuedTokens[1]).isNotEmpty() }
        assertTrue(requests.all { it.getHeader("Authorization") == null })
    }

    @Test
    fun authenticatedPublicMapKeepsItsOwnDeliveryToken() {
        onMain { harness.map.moveCamera(5.0, 6.0, 7.0) }
        harness.load { loadPublishedMap(19, false, it) }
        assertEquals(5.0, onMain { harness.map.map!!.cameraPosition.target!!.latitude }, 0.01)
        waitFor("tiles") { tiles(issuedTokens[0]).isNotEmpty() }
        now.addAndGet(TTL + 60)
        onMain { harness.map.moveCamera(30.0, 60.0, 8.0) }
        waitFor("renewed tiles") { issuedTokens.size > 1 && tiles(issuedTokens[1]).isNotEmpty() }
        val base = at("/basemap-svc/tiles/")
        assertTrue(base.all { it.delivery()!!.startsWith("hmd1.30.19.") })
        assertTrue(base.all { it.getHeader("Authorization") == "Bearer $KEY" })
    }

    @Test
    fun failedRenewalIsReported() {
        val mapErrors = CopyOnWriteArrayList<TileDriveError>()
        val tileErrors = CopyOnWriteArrayList<TileLoadError>()
        onMain {
            harness.map.onMapError = { mapErrors.add(it) }
            harness.map.onTileError = { tileErrors.add(it) }
        }
        harness.load { loadBasemap("test", "signed", it) }
        waitFor("tiles") { tiles(issuedTokens[0]).isNotEmpty() }
        issuerDown = true
        now.addAndGet(TTL + 60)
        onMain { harness.map.moveCamera(-30.0, 100.0, 8.0) }
        waitFor("errors") { mapErrors.isNotEmpty() && tileErrors.isNotEmpty() }
        harness.awaitIdle()
        assertEquals(503, mapErrors[0].status)
        assertEquals(1, mapErrors.size)
        assertEquals(401, tileErrors[0].status)
        assertNotNull(tileErrors[0].z)
        assertFalse(tileErrors.any { it.url.contains("hbd1") || it.message!!.contains("hbd1") })
    }

    @Test
    fun resumeAfterBackgroundRenews() {
        harness.load { loadBasemap("test", "signed", it) }
        waitFor("tiles") { tiles(issuedTokens[0]).isNotEmpty() }
        harness.awaitIdle()
        harness.background()
        now.addAndGet(TTL * 2)
        harness.resume()
        waitFor("renewal on resume") { issuedTokens.size == 2 }
        onMain { harness.map.moveCamera(-30.0, 100.0, 8.0) }
        waitFor("renewed tiles") { tiles(issuedTokens[1]).isNotEmpty() }
        assertEquals(2, issuedTokens.size)
    }

    @Test
    fun tilesetTerrainRenders() {
        val style = harness.load { loadBasemap("test", "plain", it) }
        val result = await { done -> harness.map.enableTerrain(76, 0.8f, null, { done(it) }, { done(it) }) }
        assertEquals(TerrainEncoding.TERRARIUM, result)
        assertEquals("Community elevation", onMain { style.getSource("tiledrive-terrain")!!.attribution })
        waitFor("dem tiles") { at("/tiles/services/76/").isNotEmpty() }
        harness.awaitIdle()
        val zooms = at("/tiles/services/76/").map { TileCoordinates.parse(it.requestUrl!!.encodedPath)!!.z }
        // 512-pixel tiles at map zoom 8 are requested at zoom 8 or lower.
        assertTrue("zooms $zooms", zooms.max() <= 8)
        assertTrue(lumaSpread(harness.snapshot("tileset-relief")) > 20)
    }

    @Test
    fun styleTerrainRenders() {
        harness.load { loadBasemap("test", "plain", it) }
        assertTrue(await { done -> harness.map.enableStyleTerrain(0.8f, { done(it) }, { done(it) }) } is NotFoundError)
        harness.load { loadBasemap("test", "described", it) }
        assertEquals(TerrainEncoding.TERRARIUM, await { done -> harness.map.enableStyleTerrain(0.8f, { done(it) }, { done(it) }) })
        waitFor("dem tiles") { at("/tiles/services/76/").isNotEmpty() }
        harness.awaitIdle()
        assertTrue(lumaSpread(harness.snapshot()) > 20)
    }

    @Test
    fun rasterTilesetHonorsMetadata() {
        val style = harness.load { loadBasemap("test", "plain", it) }
        onMain { harness.map.moveCamera(10.0, 10.0, 12.0) }
        val result = await { done -> harness.map.addRasterTileset("aerial", 80, onLoaded = { done(it) }, onError = { done(it) }) }
        assertFalse("$result", result is Exception)
        onMain {
            assertNotNull(style.getLayer("aerial-raster"))
            assertEquals("Aerial survey", style.getSource("aerial")!!.attribution)
        }
        waitFor("raster tiles") { at("/raster/s/80/").isNotEmpty() }
        harness.awaitIdle()
        val seen = at("/raster/s/80/")
        assertTrue(seen.all { it.requestUrl!!.queryParameter("bidx") == "1" })
        assertTrue(seen.all { TileCoordinates.parse(it.requestUrl!!.encodedPath)!!.z in 4..9 })
        assertTrue(samples(harness.snapshot()).count { Color.blue(it) > 140 && Color.red(it) < 80 } > 100)

        harness.awaitIdle()
        val before = at("/raster/s/80/").size
        onMain { harness.map.moveCamera(-40.0, 120.0, 8.0) }
        harness.awaitIdle()
        assertEquals(before, at("/raster/s/80/").size)

        val errors = CopyOnWriteArrayList<TileDriveError>()
        onMain {
            harness.map.onMapError = { errors.add(it) }
            harness.map.addRasterTileset("missing", 404)
        }
        waitFor("overlay error") { errors.isNotEmpty() }
        assertTrue(errors[0] is NotFoundError)
        assertNull(onMain { style.getSource("missing") })
    }

    @Test
    fun loadErrorsAreReportedWithoutCredentials() {
        val mapErrors = CopyOnWriteArrayList<TileDriveError>()
        val tileErrors = CopyOnWriteArrayList<TileLoadError>()
        onMain {
            harness.map.onMapError = { mapErrors.add(it) }
            harness.map.onTileError = { tileErrors.add(it) }
            harness.map.loadBasemap("test", "absent")
        }
        waitFor("style error") { mapErrors.isNotEmpty() }
        assertTrue(mapErrors[0] is NotFoundError)
        assertEquals(404, mapErrors[0].status)

        harness.failure.set(null)
        harness.load { loadBasemap("test", "broken", it) }
        waitFor("tile error") { tileErrors.isNotEmpty() }
        assertEquals(403, tileErrors[0].status)
        assertTrue(tileErrors[0].url.contains("/bad/"))

        val token = issuedTokens[0]
        Logger.e("TileDriveTest", "probe $o/x?delivery=$token&key=$KEY")
        Logger.w("TileDriveTest", "probe", IllegalStateException("cause $token $KEY"))
        Thread.sleep(500)
        val log = Runtime.getRuntime().exec(arrayOf("logcat", "-d")).inputStream.bufferedReader().readText()
        assertTrue(log.contains("delivery=<redacted>"))
        assertFalse("delivery token in logcat", log.contains(token))
        assertFalse("API token in logcat", log.contains(KEY))
    }

    private companion object {
        const val KEY = "sct_renewdevice"
        const val TTL = 43_200L

        val solid by lazy { png(256) { _, _ -> Color.rgb(40, 90, 160) } }
        val demTile by lazy {
            png(512) { x, y ->
                val h = 4000 + 3500 * sin(x / 512.0 * 4 * Math.PI) * sin(y / 512.0 * 4 * Math.PI)
                val v = ((h + 32768) * 256).roundToInt()
                Color.rgb(v shr 16, (v shr 8) and 255, v and 255)
            }
        }

        fun png(size: Int, pixel: (Int, Int) -> Int): ByteArray {
            val pixels = IntArray(size * size) { pixel(it % size, it / size) }
            val bitmap = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
            return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }

        fun vectorTile(layer: String): ByteArray {
            fun varint(out: ByteArrayOutputStream, value: Int) {
                var v = value
                while (v >= 0x80) { out.write((v and 0x7f) or 0x80); v = v ushr 7 }
                out.write(v)
            }
            fun field(out: ByteArrayOutputStream, n: Int, body: ByteArray) {
                varint(out, (n shl 3) or 2); varint(out, body.size); out.write(body)
            }
            fun int(out: ByteArrayOutputStream, n: Int, v: Int) { varint(out, n shl 3); varint(out, v) }
            fun zz(v: Int) = (v shl 1) xor (v shr 31)
            val geometry = ByteArrayOutputStream().also { g ->
                listOf(9, zz(512), zz(512), 26, zz(3072), zz(0), zz(0), zz(3072), zz(-3072), zz(0), 15).forEach { varint(g, it) }
            }.toByteArray()
            val feature = ByteArrayOutputStream().also { int(it, 1, 1); int(it, 3, 3); field(it, 4, geometry) }
            val body = ByteArrayOutputStream().also {
                int(it, 15, 2); field(it, 1, layer.toByteArray()); field(it, 2, feature.toByteArray()); int(it, 5, 4096)
            }
            return ByteArrayOutputStream().also { field(it, 3, body.toByteArray()) }.toByteArray()
        }
    }
}
