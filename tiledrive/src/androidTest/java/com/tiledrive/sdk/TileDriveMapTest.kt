package com.tiledrive.sdk

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tiledrive.sdk.MapHarness.Companion.lumaSpread
import com.tiledrive.sdk.MapHarness.Companion.meanDifference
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
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.BackgroundLayer
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.HeatmapLayer
import org.maplibre.android.style.layers.HillshadeLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.RasterDemSource
import org.maplibre.android.style.sources.TileSet
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlin.math.sin

/** On-device regression tests that use local servers and generated tiles. */
@RunWith(AndroidJUnit4::class)
class TileDriveMapTest {
    private class Server(val handler: (RecordedRequest) -> MockResponse) {
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.add(request)
                    return handler(request).setHeader("Cache-Control", "no-store")
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        val origin = "http://127.0.0.1:${server.port}"
        fun auth() = requests.map { it.getHeader("Authorization") }
    }

    private lateinit var home: Server
    private lateinit var other: Server
    private lateinit var harness: MapHarness
    private lateinit var style: Style

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    private fun bytes(body: ByteArray, type: String) =
        MockResponse().setHeader("Content-Type", type).setBody(Buffer().write(body))

    private fun styleJson(sources: JSONObject = JSONObject(), layers: JSONArray = JSONArray()): String {
        val all = JSONArray().put(
            JSONObject().put("id", "bg").put("type", "background")
                .put("paint", JSONObject().put("background-color", "#808080")),
        )
        for (i in 0 until layers.length()) all.put(layers.get(i))
        return JSONObject().put("version", 8).put("sources", sources).put("layers", all).toString()
    }

    private fun rasterSource(url: String) =
        JSONObject().put("type", "raster").put("tileSize", 256).put("tiles", JSONArray().put(url))

    private fun rasterLayer(id: String) = JSONObject().put("id", id).put("type", "raster").put("source", id)

    private fun handle(request: RecordedRequest): MockResponse {
        val url = request.requestUrl!!
        val path = url.encodedPath
        val o = home.origin
        return when {
            path == "/basemap-svc/styles/test/plain.json" -> json(styleJson())
            path == "/basemap-svc/styles/test/mixed.json" -> json(
                styleJson(
                    JSONObject()
                        .put("own", rasterSource("$o/own/{z}/{x}/{y}.png"))
                        .put("third", rasterSource("${other.origin}/third/{z}/{x}/{y}.png"))
                        .put("hop", rasterSource("$o/hop/{z}/{x}/{y}.png")),
                    JSONArray().put(rasterLayer("own")).put(rasterLayer("third")).put(rasterLayer("hop")),
                ),
            )
            path == "/basemap-svc/styles/test/keyed.json" -> json(
                styleJson(
                    JSONObject()
                        .put("own", rasterSource("$o/own/{z}/{x}/{y}.png?key=sct_device"))
                        .put("shared", JSONObject().put("type", "vector").put("url", "$o/tiles/services/9/tiles.json")),
                    JSONArray().put(rasterLayer("own")).put(
                        JSONObject().put("id", "shared").put("type", "fill").put("source", "shared")
                            .put("source-layer", "parcels"),
                    ),
                ),
            )
            // Like TileDrive Cloud, this route ignores the Authorization header.
            path.startsWith("/tiles/services/9/") && url.queryParameter("key") != "sct_device" ->
                MockResponse().setResponseCode(401)
            path == "/tiles/services/9/tiles.json" -> json(
                JSONObject().put("tilejson", "3.0.0").put("minzoom", 0).put("maxzoom", 14)
                    .put("tiles", JSONArray().put("$o/tiles/services/9/{z}/{x}/{y}.pbf?key=sct_device")).toString(),
            )
            path.startsWith("/tiles/services/9/") -> bytes(vectorTile("parcels"), "application/x-protobuf")
            path.startsWith("/own/") -> bytes(solid, "image/png")
            path.startsWith("/hop/") -> MockResponse().setResponseCode(302).setHeader("Location", other.origin + path)
            path == "/tiles/services/7/tiles.json" -> json(
                JSONObject().put("tilejson", "3.0.0").put("minzoom", 0).put("maxzoom", 14)
                    .put("tiles", JSONArray().put("$o/tiles/services/7/{z}/{x}/{y}.pbf")).toString(),
            )
            path.startsWith("/tiles/services/7/") -> bytes(vectorTile("parcels"), "application/x-protobuf")
            path.startsWith("/basemap-svc/elevation/") -> {
                val parts = path.removePrefix("/basemap-svc/elevation/").split("/")
                val dataset = parts[0]
                val advertised = when (dataset) {
                    "terrarium-dem" -> "terrarium"
                    "mapbox-dem" -> "mapbox"
                    else -> return json("""{"error":"dataset not found"}""")
                }
                val encoding = url.queryParameter("encoding") ?: advertised
                if (parts[1] == "terrain.json") {
                    json(
                        JSONObject().put("tilejson", "3.0.0").put("encoding", encoding)
                            .put("minzoom", 0).put("maxzoom", 10)
                            .put("bounds", JSONArray(listOf(-20, -20, 40, 40)))
                            .put("attribution", "Test elevation")
                            .put("tiles", JSONArray().put("$o/basemap-svc/elevation/$dataset/terrain/{z}/{x}/{y}.png"))
                            .toString(),
                    )
                } else {
                    bytes(if (encoding == "mapbox") mapboxTile else terrariumTile, "image/png")
                }
            }
            else -> MockResponse().setResponseCode(404)
        }
    }

    @Before
    fun setUp() {
        other = Server { bytes(solid, "image/png") }
        home = Server(::handle)
        harness = MapHarness(TileDriveClient(TileDriveConfig(url = home.origin, apiKey = "sct_device")))
        onMain { harness.map.moveCamera(10.0, 10.0, 8.0) }
    }

    @After
    fun tearDown() {
        if (::harness.isInitialized) harness.close()
        if (::home.isInitialized) home.server.shutdown()
        if (::other.isInitialized) other.server.shutdown()
    }

    private fun loadPlain() {
        style = harness.load { harness.map.loadBasemap("test", "plain", it) }
    }

    private fun enable(dataset: String, encoding: TerrainEncoding? = null, exaggeration: Float = 0.8f): Any {
        val result = AtomicReference<Any>()
        onMain { harness.map.enableTerrain(dataset, exaggeration, encoding, { result.set(it) }, { result.set(it) }) }
        waitFor("terrain") { result.get() != null }
        return result.get()
    }

    @Test
    fun mapRequestsSendTokenOnlyToTileDriveOrigin() {
        harness.load { harness.map.loadBasemap("test", "mixed", it) }
        waitFor("tile requests") {
            home.requests.any { it.path!!.startsWith("/own/") } &&
                other.requests.any { it.path!!.startsWith("/third/") } &&
                other.requests.any { it.path!!.startsWith("/hop/") }
        }
        assertTrue(home.auth().all { it == "Bearer sct_device" })
        assertTrue(other.auth().all { it == null })
    }

    @Test
    fun embeddedTokenStaysOutOfMapLibre() {
        style = harness.load { harness.map.loadBasemap("test", "keyed", it) }
        waitFor("keyed tiles") { home.requests.any { it.path!!.startsWith("/own/") } }
        waitFor("community features") { harness.renderedCount("shared") > 0 }
        assertTrue(home.requests.filter { it.path!!.startsWith("/own/") }.none { it.path!!.contains("sct_device") })
        assertFalse(onMain { style.json }.contains("sct_device"))
    }

    @Test
    fun vectorTilesetAppliesSourceLayerAndRenders() {
        loadPlain()
        onMain {
            val layer = FillLayer("fill", "src").withProperties(PropertyFactory.fillColor("#ff0000"))
            harness.map.addVectorTileset("src", 7, "parcels", layer)
            assertEquals("parcels", layer.sourceLayer)
        }
        waitFor("vector features") { harness.renderedCount("fill") > 0 }
        val red = samples(harness.snapshot()).count { Color.red(it) > 200 && Color.green(it) < 60 }
        assertTrue("red samples: $red", red > 100)
    }

    @Test
    fun everyVectorLayerTypeReceivesSourceLayer() {
        loadPlain()
        onMain {
            val fill = FillLayer("f", "src").withSourceLayer("stale")
            val line = LineLayer("l", "src")
            val circle = CircleLayer("c", "src")
            val symbol = SymbolLayer("s", "src")
            val heat = HeatmapLayer("h", "src")
            val extrusion = FillExtrusionLayer("e", "src")
            listOf(fill, line, circle, symbol, heat, extrusion).forEach {
                harness.map.addVectorTileset("src", 7, "parcels", it)
            }
            listOf(fill.sourceLayer, line.sourceLayer, circle.sourceLayer, symbol.sourceLayer,
                heat.sourceLayer, extrusion.sourceLayer).forEach { assertEquals("parcels", it) }

            val kept = FillLayer("k", "src").withSourceLayer("kept")
            harness.map.addVectorTileset("src", 7, "", kept)
            assertEquals("kept", kept.sourceLayer)

            assertThrows(IllegalArgumentException::class.java) {
                harness.map.addVectorTileset("unused", 7, "parcels", BackgroundLayer("b"))
            }
            assertNull(style.getSource("unused"))
        }
    }

    @Test
    fun terrariumAndMapboxRenderTheSameRelief() {
        loadPlain()
        harness.awaitIdle()
        val plain = harness.snapshot()

        assertEquals(TerrainEncoding.TERRARIUM, enable("terrarium-dem"))
        harness.awaitIdle()
        val terrarium = harness.snapshot("relief-terrarium")
        assertTrue("relief spread ${lumaSpread(terrarium)}", lumaSpread(terrarium) > 20)
        assertTrue(meanDifference(plain, terrarium) > 2)

        assertEquals(TerrainEncoding.MAPBOX, enable("mapbox-dem"))
        harness.awaitIdle()
        val mapbox = harness.snapshot("relief-mapbox")
        val same = meanDifference(terrarium, mapbox)
        assertTrue("encodings differ by $same", same < 2)

        // The 0.1.0 behavior: Terrarium tiles decoded as Mapbox.
        onMain {
            harness.map.disableTerrain()
            assertNull(style.getLayer("tiledrive-hillshade"))
            val tiles = TileSet("2.2.0", "${home.origin}/basemap-svc/elevation/terrarium-dem/terrain/{z}/{x}/{y}.png")
            tiles.maxZoom = 10f
            style.addSource(RasterDemSource("old", tiles, 256))
            style.addLayer(HillshadeLayer("old", "old").withProperties(PropertyFactory.hillshadeExaggeration(0.8f)))
        }
        harness.awaitIdle()
        val wrong = meanDifference(terrarium, harness.snapshot("relief-old"))
        assertTrue("corrected relief differs from 0.1.0 by $wrong", wrong > same + 2)
    }

    @Test
    fun terrainHonorsRequestedEncodingClampsAndKeepsCamera() {
        loadPlain()
        assertEquals(TerrainEncoding.MAPBOX, enable("terrarium-dem", TerrainEncoding.MAPBOX, 1.2f))
        onMain {
            val layer = style.getLayerAs<HillshadeLayer>("tiledrive-hillshade")!!
            assertEquals(1f, layer.hillshadeExaggeration.value)
            assertEquals(0.0, harness.map.map!!.cameraPosition.tilt, 0.01)
        }
        waitFor("mapbox tiles") { home.requests.any { it.path!!.endsWith(".png?encoding=mapbox") } }
        enable("terrarium-dem", TerrainEncoding.MAPBOX, 0.3f)
        onMain {
            assertEquals(0.3f, style.getLayerAs<HillshadeLayer>("tiledrive-hillshade")!!.hillshadeExaggeration.value!!, 0.001f)
        }
    }

    @Test
    fun legacyTerrainCallAddsRelief() {
        loadPlain()
        onMain { harness.map.enableTerrain("terrarium-dem") }
        waitFor("hillshade") { onMain { style.getLayer("tiledrive-hillshade") != null } }
        onMain { assertNotNull(style.getSource("tiledrive-terrain")) }
    }

    @Test
    fun terrainReportsErrors() {
        assertTrue(enable("terrarium-dem") is IllegalStateException)
        loadPlain()
        val error = enable("missing")
        assertTrue(error is NotFoundError)
        onMain { assertNull(style.getSource("tiledrive-terrain")) }
    }

    companion object {
        private val solid by lazy { png { _, _ -> Color.rgb(40, 90, 160) } }
        private val terrariumTile by lazy {
            png { x, y ->
                val v = ((height(x, y) + 32768) * 256).roundToInt()
                Color.rgb(v shr 16, (v shr 8) and 255, v and 255)
            }
        }
        private val mapboxTile by lazy {
            png { x, y ->
                val v = ((height(x, y) + 10000) * 10).roundToInt()
                Color.rgb(v shr 16, (v shr 8) and 255, v and 255)
            }
        }

        // Amplitudes are large so that slopes stay steep at the low zoom used here.
        private fun height(x: Int, y: Int): Double =
            4000 + 3500 * sin(x / 256.0 * 4 * Math.PI) * sin(y / 256.0 * 4 * Math.PI)

        private fun png(pixel: (Int, Int) -> Int): ByteArray {
            val pixels = IntArray(256 * 256) { pixel(it % 256, it / 256) }
            val bitmap = Bitmap.createBitmap(pixels, 256, 256, Bitmap.Config.ARGB_8888)
            return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }

        /** Minimal Mapbox Vector Tile with one square polygon. */
        private fun vectorTile(layer: String): ByteArray {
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
                listOf(9, zz(512), zz(512), 26, zz(3072), zz(0), zz(0), zz(3072), zz(-3072), zz(0), 15)
                    .forEach { varint(g, it) }
            }.toByteArray()
            val feature = ByteArrayOutputStream().also { int(it, 1, 1); int(it, 3, 3); field(it, 4, geometry) }
            val body = ByteArrayOutputStream().also {
                int(it, 15, 2); field(it, 1, layer.toByteArray()); field(it, 2, feature.toByteArray()); int(it, 5, 4096)
            }
            return ByteArrayOutputStream().also { field(it, 3, body.toByteArray()) }.toByteArray()
        }
    }
}
