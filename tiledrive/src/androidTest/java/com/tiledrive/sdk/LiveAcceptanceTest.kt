package com.tiledrive.sdk

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tiledrive.sdk.MapHarness.Companion.lumaSpread
import com.tiledrive.sdk.MapHarness.Companion.meanDifference
import com.tiledrive.sdk.MapHarness.Companion.onMain
import com.tiledrive.sdk.MapHarness.Companion.samples
import com.tiledrive.sdk.MapHarness.Companion.waitFor
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.HillshadeLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.RasterDemSource
import org.maplibre.android.style.sources.TileSet
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * Acceptance tests against a running TileDrive installation. Skipped unless
 * instrumentation arguments are supplied. See README.md.
 */
@RunWith(AndroidJUnit4::class)
class LiveAcceptanceTest {
    private val args = InstrumentationRegistry.getArguments()
    private fun arg(name: String, default: String? = null): String? = args.getString(name) ?: default
    private val url get() = arg("tiledriveUrl")!!

    /** The token comes from an argument or from a file in the test app's external files directory. */
    private val suppliedToken: String? by lazy {
        arg("tiledriveToken") ?: arg("tiledriveTokenFile")?.let { name ->
            val dir = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
            File(dir, File(name).name).readText().trim()
        }
    }
    private val token get() = suppliedToken!!
    private val archive get() = arg("archive", "planet")!!
    private val mapLat get() = arg("mapLat", "49.6116")!!.toDouble()
    private val mapLon get() = arg("mapLon", "6.1319")!!.toDouble()
    private val skipped get() = arg("skip", "")!!.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    private val client by lazy { TileDriveClient(TileDriveConfig(url = url, apiKey = token)) }

    @Before
    fun requireServer() = assumeTrue("tiledriveUrl and token not set", arg("tiledriveUrl") != null && suppliedToken != null)

    private fun log(message: String) {
        Log.i("TileDriveAcceptance", message.replace(token, "<redacted>"))
    }

    private fun point(lat: Double, lon: Double) = JSONObject().put("lat", lat).put("lon", lon)
    private fun points(vararg p: JSONObject) = JSONArray(p.toList())
    private fun xy(x: Double, y: Double) = JSONArray(listOf(x, y))
    private fun JSONObject.objects(key: String): List<JSONObject> {
        val array = optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).map { array.getJSONObject(it) }
    }
    private fun JSONObject.filled(key: String) = (optJSONArray(key)?.length() ?: 0) > 0

    private val customArea get() = arg("locationLat") != null
    private val lat get() = arg("locationLat", "49.6116")!!.toDouble()
    private val lon get() = arg("locationLon", "6.1319")!!.toDouble()
    private val place get() = arg("place", "Luxembourg")!!.replace('_', ' ')
    private val a get() = point(lat, lon)
    private val b get() = if (customArea) point(lat + 0.02, lon + 0.02) else point(49.5044, 5.9472)
    private val c get() = if (customArea) point(lat - 0.02, lon + 0.015) else point(49.8153, 6.1296)
    private val d get() = if (customArea) point(lat + 0.01, lon - 0.015) else point(49.6, 6.1296)

    private fun withMap(block: (MapHarness) -> Unit) {
        val harness = MapHarness(client)
        try { block(harness) } finally { harness.close() }
    }

    private class Checks(val skipped: Set<String>, val log: (String) -> Unit) {
        val failures = mutableListOf<String>()
        suspend fun check(name: String, block: suspend () -> Boolean) {
            if (name in skipped) return log("SKIP $name")
            val outcome = runCatching { block() }
            if (outcome.getOrNull() == true) log("PASS $name")
            else failures.add("$name: ${outcome.exceptionOrNull() ?: "unexpected response"}")
        }
        fun verify() = assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun authenticationIsEnforced() = runBlocking {
        assertTrue(client.location.status().getJSONArray("services").length() > 0)
        assertTrue(client.hostedStyle(archive, "light").filled("layers"))
        for (key in listOf(null, "sct_invalid")) {
            val anonymous = TileDriveClient(TileDriveConfig(url = url, apiKey = key))
            val error = runCatching { anonymous.location.status() }.exceptionOrNull()
            assertTrue("expected 401, got $error", error is AuthenticationError)
            if ("rest" !in skipped) {
                val rest = runCatching { anonymous.account() }.exceptionOrNull()
                assertTrue("expected 401 from REST, got $rest", rest is AuthenticationError)
            }
        }
    }

    @Test
    fun tokenStaysOutOfDocumentsAndLogs() = withMap { h ->
        onMain { h.map.moveCamera(mapLat, mapLon, 13.0) }
        val style = h.load { h.map.loadBasemap(archive, "light", it) }
        waitFor("basemap features") { h.renderedCount("water") + h.renderedCount("earth") > 0 }
        assertFalse("style given to MapLibre contains the token", onMain { style.json }.contains(token))
        runBlocking {
            assertFalse("hosted style contains the token", client.hostedStyle(archive, "light").toString().contains(token))
            if ("rest" !in skipped) {
                assertFalse("tileset list contains the token", client.tilesets().toString().contains(token))
            }
        }
        val output = Runtime.getRuntime().exec(arrayOf("logcat", "-d")).inputStream.bufferedReader().readText()
        assertFalse("logcat contains the token", output.contains(token))
    }

    @Test
    fun restApiResponds() = runBlocking {
        assumeFalse("rest" in skipped)
        val checks = Checks(skipped, ::log)
        checks.check("account") { client.account().has("capabilities") }
        var maps = emptyList<JSONObject>()
        var tilesets = emptyList<JSONObject>()
        checks.check("maps") {
            val body = client.maps()
            maps = body.objects("maps")
            body.filled("maps") || body.getInt("total") == 0
        }
        checks.check("tilesets") {
            val body = client.tilesets()
            tilesets = body.objects("tilesets")
            body.filled("tilesets") || body.getInt("total") == 0
        }
        log("REST lists ${maps.size} maps and ${tilesets.size} tilesets")
        maps.firstOrNull()?.getInt("id")?.let { id ->
            checks.check("map") {
                val body = client.map(id)
                (body.optJSONObject("map") ?: body).getInt("id") == id
            }
        } ?: log("SKIP map (account has no maps)")
        val tileset = tilesets.firstOrNull { it.optString("kind") == "vector" } ?: tilesets.firstOrNull()
        if (tileset == null) {
            log("SKIP tileset (account has no tilesets)")
        } else {
            val id = tileset.getInt("id")
            val vector = tileset.optString("kind") == "vector"
            checks.check("tileset") { client.tileset(id).getInt("id") == id }
            checks.check("tilesetTileJson") {
                val body = client.tilesetTileJson(id)
                if (vector) body.filled("tiles") else body.length() > 0
            }
            checks.check("tilesetStyleJson") { client.tilesetStyleJson(id).filled("layers") }
        }
        checks.check("hostedStyle") { client.hostedStyle(archive, "light").filled("layers") }
        checks.verify()
    }

    @Test
    fun basemapRenders() = withMap { h ->
        onMain { h.map.moveCamera(mapLat, mapLon, 13.0) }
        val style = h.load { h.map.loadBasemap(archive, "light", it) }
        waitFor("basemap features") { h.renderedCount("water") + h.renderedCount("earth") > 0 }
        h.awaitIdle()
        assertTrue(onMain { style.layers.size } > 10)
        assertTrue(samples(h.snapshot("live-basemap")).toSet().size > 10)
        onMain { h.map.setLayerVisible("buildings", false) }
        assertEquals("none", onMain { style.getLayer("buildings")!!.visibility.value })
    }

    @Test
    fun basemapLabelsRender() {
        assumeFalse("labels" in skipped)
        withMap { h ->
            onMain { h.map.moveCamera(mapLat, mapLon, 13.0) }
            val style = h.load { h.map.loadBasemap(archive, "light", it) }
            val symbols = onMain {
                style.layers.filterIsInstance<SymbolLayer>()
                    .filter { it.visibility.value != "none" && !it.id.startsWith("org.maplibre") }.map { it.id }
            }
            waitFor("placed labels") { symbols.any { h.renderedCount(it) > 0 } }
            Thread.sleep(2000)
            h.awaitIdle()
            val placed = symbols.sumOf { h.renderedCount(it) }
            val labelled = h.snapshot("live-labels")
            onMain { symbols.forEach { h.map.setLayerVisible(it, false) } }
            Thread.sleep(1000)
            h.awaitIdle()
            val changed = changedPixels(labelled, h.snapshot("live-labels-hidden"))
            log("labels placed $placed, pixels drawn $changed")
            assertTrue(
                "$placed labels were placed but only $changed pixels were drawn. " +
                    "On an emulator, avoid the SwiftShader OpenGL renderer.",
                changed > 200,
            )
        }
    }

    private fun changedPixels(a: Bitmap, b: Bitmap): Int {
        var count = 0
        for (y in a.height / 10 until a.height * 9 / 10 step 2) {
            for (x in 0 until a.width step 2) {
                val p = a.getPixel(x, y)
                val q = b.getPixel(x, y)
                if (abs(Color.red(p) - Color.red(q)) + abs(Color.green(p) - Color.green(q)) + abs(Color.blue(p) - Color.blue(q)) > 30) count++
            }
        }
        return count
    }

    @Test
    fun vectorTilesetRenders() {
        val id = arg("tilesetId")
        assumeTrue(id != null)
        val layerName = arg("sourceLayer")!!
        val lat = arg("tilesetLat")?.toDouble() ?: mapLat
        val lon = arg("tilesetLon")?.toDouble() ?: mapLon
        val zoom = arg("tilesetZoom", "12")!!.toDouble()
        withMap { h ->
            onMain { h.map.moveCamera(lat, lon, zoom) }
            h.load { h.map.loadBasemap(archive, "light", it) }
            val layer = onMain {
                FillLayer("overlay", "overlay").withProperties(PropertyFactory.fillColor("#ff00ff"))
                    .also { h.map.addVectorTileset("overlay", id!!, layerName, it) }
            }
            assertEquals(layerName, onMain { layer.sourceLayer })
            waitFor("overlay features") { h.renderedCount("overlay") > 0 }
            h.awaitIdle()
            h.snapshot("live-vector")
        }
    }

    private fun JSONObject.covers(lat: Double, lon: Double): Boolean {
        val box = optJSONArray("bounds") ?: return false
        return lon in box.getDouble(0)..box.getDouble(2) && lat in box.getDouble(1)..box.getDouble(3)
    }

    /** Picks a dataset and a point inside it. */
    private suspend fun elevationArea(preferLat: Double, preferLon: Double): Triple<JSONObject, Double, Double> {
        val datasets = client.location.elevationDatasets().objects("datasets")
        assertTrue("no elevation datasets", datasets.isNotEmpty())
        val wanted = arg("dataset")
        val dataset = datasets.firstOrNull { it.getString("id") == wanted }
            ?: datasets.firstOrNull { it.covers(preferLat, preferLon) } ?: datasets.first()
        if (dataset.covers(preferLat, preferLon)) return Triple(dataset, preferLat, preferLon)
        val box = dataset.getJSONArray("bounds")
        return Triple(dataset, (box.getDouble(1) + box.getDouble(3)) / 2, (box.getDouble(0) + box.getDouble(2)) / 2)
    }

    @Test
    fun shadedReliefRenders() = withMap { h ->
        val preferLat = arg("reliefLat")?.toDouble() ?: if (customArea) lat else 49.85
        val preferLon = arg("reliefLon")?.toDouble() ?: if (customArea) lon else 6.1
        val (dataset, reliefLat, reliefLon) = runBlocking { elevationArea(preferLat, preferLon) }
        val id = dataset.getString("id")
        val advertised = TerrainEncoding.parse(dataset.optString("encoding")) ?: TerrainEncoding.TERRARIUM
        log("relief dataset $id at $reliefLat,$reliefLon")
        onMain { h.map.moveCamera(reliefLat, reliefLon, 11.0) }
        val style = h.load { h.map.loadBasemap(archive, "light", it) }
        onMain { style.layers.filter { it.id != "background" }.forEach { h.map.setLayerVisible(it.id, false) } }
        h.awaitIdle()
        val plain = h.snapshot()

        fun relief(encoding: TerrainEncoding?): TerrainEncoding {
            val result = AtomicReference<Any>()
            onMain { h.map.enableTerrain(id, 0.8f, encoding, { result.set(it) }, { result.set(it) }) }
            waitFor("terrain") { result.get() != null }
            (result.get() as? Exception)?.let { throw it }
            Thread.sleep(3000)
            h.awaitIdle()
            return result.get() as TerrainEncoding
        }
        assertEquals(advertised, relief(null))
        val detected = h.snapshot("live-relief")
        val spread = lumaSpread(detected)
        val change = meanDifference(plain, detected)
        log("relief spread $spread, change $change")
        assertTrue("relief spread $spread", spread > 15)
        assertTrue("relief change $change", change > 1)
        val alternate = TerrainEncoding.values().first { it != advertised }
        assertEquals(alternate, relief(alternate))
        val difference = meanDifference(detected, h.snapshot("live-relief-${alternate.value}"))

        // Reference for a wrong decoding: Terrarium tiles read as Mapbox, as in 0.1.0.
        onMain {
            h.map.disableTerrain()
            val tiles = TileSet("2.2.0", "${client.config.basemapOrigin}/elevation/$id/terrain/{z}/{x}/{y}.png?encoding=terrarium")
            tiles.maxZoom = 12f
            style.addSource(RasterDemSource("misdecoded", tiles, 256))
            style.addLayer(HillshadeLayer("misdecoded", "misdecoded").withProperties(PropertyFactory.hillshadeExaggeration(0.8f)))
        }
        Thread.sleep(3000)
        h.awaitIdle()
        val wrong = meanDifference(detected, h.snapshot("live-relief-misdecoded"))
        log("relief difference between encodings: $difference, misdecoded: $wrong")
        assertTrue("encodings differ by $difference", difference < 8 && difference < change / 2)
        assertTrue("misdecoded relief differs by $wrong", wrong > difference)
    }

    private class Traffic {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Pair<okhttp3.HttpUrl, Int>>()
        fun watch(client: TileDriveClient) = client.also { c -> c.observeTraffic { url, code -> seen.add(url to code) } }
        fun signed(kind: String) = seen.filter { it.first.queryParameter("delivery")?.startsWith("$kind.") == true }
        fun count(path: String) = seen.count { it.first.encodedPath == path }
    }

    private fun awaitResult(start: ((Any) -> Unit) -> Unit): Any {
        val result = AtomicReference<Any>()
        onMain { start { result.set(it) } }
        waitFor("callback") { result.get() != null }
        (result.get() as? Exception)?.let { throw it }
        return result.get()
    }

    private fun rendered(h: MapHarness, part: String): Int {
        val ids = onMain { h.map.map!!.style!!.layers.map { it.id }.filter { it.contains(part) } }
        return ids.sumOf { h.renderedCount(it) }
    }

    private fun assertNoCredentialsInLog() {
        val output = Runtime.getRuntime().exec(arrayOf("logcat", "-d")).inputStream.bufferedReader().readText()
        assertFalse("logcat contains the token", output.contains(token))
        assertFalse("logcat contains a delivery token", Regex("h[bmc]d1\\.[0-9]+\\.[0-9a-z]+\\.[0-9]+").containsMatchIn(output))
    }

    @Test
    fun publishedMapRenewsAnonymouslyAndAuthenticated() {
        val id = arg("mapId")
        assumeTrue(id != null)
        val saved = StyleInfo.camera(runBlocking { client.publishedMapStyle(id!!) })
        for (key in listOf(null, token)) {
            val label = if (key == null) "anonymous" else "authenticated"
            val traffic = Traffic()
            val c = traffic.watch(TileDriveClient(TileDriveConfig(url = url, apiKey = key)))
            val h = MapHarness(c)
            try {
                val errors = java.util.concurrent.CopyOnWriteArrayList<TileDriveError>()
                onMain {
                    h.map.onMapError = { errors.add(it) }
                    h.map.onTileError = { errors.add(it) }
                }
                val style = h.load { loadPublishedMap(id!!, it) }
                val camera = onMain { h.map.map!!.cameraPosition }
                if (saved != null) {
                    assertEquals(saved.lat, camera.target!!.latitude, 0.001)
                    assertEquals(saved.lon, camera.target!!.longitude, 0.001)
                    assertEquals(saved.zoom, camera.zoom, 0.01)
                }
                waitFor("published map features") { rendered(h, "earth") + rendered(h, "water") + rendered(h, "building") > 0 }
                h.awaitIdle()
                h.snapshot("live-published-$label")
                onMain { h.map.enable3dBuildings() }
                val buildings = onMain { style.getLayerAs<org.maplibre.android.style.layers.FillExtrusionLayer>("tiledrive-3d-buildings")?.sourceId }
                log("$label published map camera ${camera.target} z=${camera.zoom} buildings=$buildings")
                assertNotNull("3D buildings source", buildings)

                if ("renewal" !in skipped) {
                    val broken = c.renewal!!.invalidateForTest()
                    assertTrue("published map issued no delivery token", broken.isNotEmpty())
                    Thread.sleep(1500)
                    traffic.seen.clear()
                    val lat = camera.target!!.latitude + 1.3
                    val lon = camera.target!!.longitude + 4.5
                    onMain { h.map.moveCamera(lat, lon, 12.0) }
                    waitFor("renewed public tiles") {
                        traffic.signed("hmd1").any { it.second == 200 && it.first.queryParameter("delivery") !in broken }
                    }
                    waitFor("features after renewal") { rendered(h, "earth") + rendered(h, "water") > 0 }
                    h.awaitIdle()
                    assertEquals(1, traffic.count("/maps/$id/style.json"))
                    assertTrue(traffic.seen.none { it.second == 401 && it.first.queryParameter("delivery") !in broken })
                    assertEquals(lat, onMain { h.map.map!!.cameraPosition.target!!.latitude }, 0.001)
                    log("$label renewal ok, ${traffic.signed("hmd1").count { it.second == 200 }} signed responses")
                }
                assertTrue(errors.joinToString { it.message.orEmpty() }, errors.isEmpty())
            } finally {
                h.close()
            }
        }
        assertNoCredentialsInLog()
    }

    @Test
    fun basemapAndCommunityRenewAfterRejection() {
        assumeFalse("renewal" in skipped)
        val traffic = Traffic()
        val c = traffic.watch(TileDriveClient(TileDriveConfig(url = url, apiKey = token)))
        val id = arg("tilesetId")
        val lat = arg("tilesetLat")?.toDouble() ?: mapLat
        val lon = arg("tilesetLon")?.toDouble() ?: mapLon
        val zoom = arg("tilesetZoom", "12")!!.toDouble()
        val h = MapHarness(c)
        try {
            onMain { h.map.moveCamera(lat, lon, zoom) }
            val style = h.load { loadBasemap(archive, "light", it) }
            if (id != null) onMain {
                h.map.addVectorTileset("overlay", id, arg("sourceLayer")!!, FillLayer("overlay", "overlay"))
            }
            waitFor("features") { rendered(h, "earth") > 0 && (id == null || h.renderedCount("overlay") > 0) }
            Thread.sleep(1500)
            val broken = c.renewal!!.invalidateForTest()
            assertTrue(broken.isNotEmpty())
            traffic.seen.clear()
            onMain { h.map.moveCamera(lat - 0.1, lon + 0.13, zoom + 2) }
            waitFor("renewed basemap tiles") { traffic.signed("hbd1").any { it.second == 200 } }
            if (id != null) waitFor("renewed community tiles") { traffic.signed("hcd1").any { it.second in 200..299 } }
            waitFor("features after renewal") { rendered(h, "earth") > 0 && (id == null || h.renderedCount("overlay") > 0) }
            assertTrue(onMain { h.map.map!!.style === style })
            log("renewal after 401: ${traffic.seen.count { it.second == 401 }} rejected, ${traffic.seen.count { it.second == 200 }} served")
        } finally {
            h.close()
        }
    }

    @Test
    fun tilesetAndStyleTerrainRender() {
        val id = arg("terrainTilesetId")?.toInt()
        assumeTrue(id != null)
        val lat = arg("terrainLat", "40.25")!!.toDouble()
        val lon = arg("terrainLon", "-105.6")!!.toDouble()
        val expected = TerrainEncoding.parse(runBlocking { client.tilesetTileJson(id!!) }.optString("encoding"))
        withMap { h ->
            onMain { h.map.moveCamera(lat, lon, 9.0) }
            val style = h.load { loadBasemap(archive, "light", it) }
            onMain { style.layers.filter { it.id != "background" }.forEach { h.map.setLayerVisible(it.id, false) } }
            h.awaitIdle()
            val plain = h.snapshot()
            assertEquals(expected, awaitResult { done -> h.map.enableTerrain(id!!, 0.8f, null, { done(it) }, { done(it) }) })
            Thread.sleep(3000)
            h.awaitIdle()
            val relief = h.snapshot("live-tileset-relief")
            log("tileset relief spread ${lumaSpread(relief)}, change ${meanDifference(plain, relief)}")
            assertTrue(lumaSpread(relief) > 15)

            val described = h.load { loadTileset(id!!, it) }
            onMain { described.layers.filter { it.id != "background" }.forEach { h.map.setLayerVisible(it.id, false) } }
            assertEquals(expected, awaitResult { done -> h.map.enableStyleTerrain(0.8f, { done(it) }, { done(it) }) })
            Thread.sleep(3000)
            h.awaitIdle()
            val fromStyle = h.snapshot("live-style-relief")
            log("style relief spread ${lumaSpread(fromStyle)}")
            assertTrue(lumaSpread(fromStyle) > 15)
        }
    }

    @Test
    fun rasterTilesetRenders() {
        val id = arg("rasterTilesetId")
        assumeTrue(id != null)
        val source = runBlocking { TilesetResolver(client).raster(id!!) }
        val box = source.bounds!!
        val lat = arg("rasterLat")?.toDouble() ?: ((box[1] + box[3]) / 2.0)
        val lon = arg("rasterLon")?.toDouble() ?: ((box[0] + box[2]) / 2.0)
        val zoom = arg("rasterZoom")?.toDouble() ?: ((source.minZoom ?: 8f) + 2.0).coerceAtMost((source.maxZoom ?: 14f).toDouble())
        log("raster tileset size=${source.tileSize} zoom=${source.minZoom}-${source.maxZoom} attribution=${source.attribution}")
        val traffic = Traffic()
        val h = MapHarness(traffic.watch(client))
        try {
            onMain { h.map.moveCamera(lat, lon, zoom) }
            val style = h.load { loadBasemap(archive, "light", it) }
            onMain { style.layers.filter { it.id != "background" }.forEach { h.map.setLayerVisible(it.id, false) } }
            h.awaitIdle()
            val plain = h.snapshot()
            awaitResult { done -> h.map.addRasterTileset("raster", id!!, onLoaded = { done(it) }, onError = { done(it) }) }
            Thread.sleep(3000)
            h.awaitIdle()
            val change = meanDifference(plain, h.snapshot("live-raster"))
            val prefix = source.tiles[0].substringBefore("{z}").substringAfter("://").substringAfter('/')
            val tiles = traffic.seen.filter { it.first.encodedPath.contains(prefix) }
            log("raster change $change, tiles ${tiles.map { it.second }}")
            assertTrue(tiles.any { it.second == 200 })
            assertTrue(change > 1)
            if (source.attribution != null) assertTrue(onMain { style.getSource("raster")!!.attribution }.isNotEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun coordinateTransformationWorks() = runBlocking {
        assumeFalse("coordinates" in skipped)
        val l = client.location
        val checks = Checks(skipped, ::log)
        val x = 6.1319
        val y = 49.6116
        val radius = 6378137.0
        val expectedX = radius * x * PI / 180
        val expectedY = radius * asinh(tan(y * PI / 180))
        fun pair(source: String, target: String) = JSONObject().put("source_crs", source).put("target_crs", target)
        fun near(values: JSONArray, ex: Double, ey: Double, tolerance: Double = 1.0) =
            abs(values.getDouble(0) - ex) < tolerance && abs(values.getDouble(1) - ey) < tolerance

        checks.check("searchCrs") { l.searchCrs("Mercator").getInt("total") > 0 }
        checks.check("crs") { l.crs("EPSG:3857").optString("code") == "3857" }
        checks.check("coordinateOperations") { l.coordinateOperations("EPSG:4326", "EPSG:3857").filled("operations") }
        checks.check("transform") {
            near(l.transform(pair("EPSG:4326", "EPSG:3857").put("coordinates", xy(x, y))).getJSONArray("coordinates"), expectedX, expectedY)
        }
        checks.check("transformInverse") {
            near(l.transform(pair("EPSG:3857", "EPSG:4326").put("coordinates", xy(expectedX, expectedY))).getJSONArray("coordinates"), x, y, 1e-5)
        }
        checks.check("transformBatch") {
            val records = JSONArray()
                .put(JSONObject().put("id", "a").put("coordinates", xy(x, y)))
                .put(JSONObject().put("id", "b").put("coordinates", xy(0.0, 0.0)))
            val results = l.transformBatch(pair("EPSG:4326", "EPSG:3857").put("records", records)).objects("results")
            results.size == 2 && results[0].getString("id") == "a" &&
                near(results[0].getJSONArray("coordinates"), expectedX, expectedY) &&
                near(results[1].getJSONArray("coordinates"), 0.0, 0.0)
        }
        checks.verify()
    }

    /** Samples a trace along a route so that map matching works in any covered area. */
    private fun trace(route: JSONObject): JSONArray {
        val line = route.getJSONObject("geojson").getJSONObject("geometry").getJSONArray("coordinates")
        val shape = JSONArray()
        var last: JSONArray? = null
        for (i in 0 until line.length()) {
            val p = line.getJSONArray(i)
            val previous = last
            if (previous != null && hypot(p.getDouble(0) - previous.getDouble(0), p.getDouble(1) - previous.getDouble(1)) < 0.0015) continue
            shape.put(point(p.getDouble(1), p.getDouble(0)))
            last = p
            if (shape.length() == 12) break
        }
        return shape
    }

    @Test
    fun locationApisRespond() = runBlocking {
        val l = client.location
        val checks = Checks(skipped, ::log)

        checks.check("geocode") { l.geocode(place, mapOf("limit" to 3)).filled("results") }
        checks.check("autocomplete") { l.autocomplete(place.take(max(3, min(5, place.length)))).filled("results") }
        checks.check("reverse") { l.reverse(lat, lon).filled("results") }
        checks.check("geocodeBatch") { l.geocodeBatch(JSONArray().put(JSONObject().put("q", place))).filled("results") }
        checks.check("directions") { l.directions(JSONObject().put("mode", "driving").put("locations", points(a, b))).getDouble("distance_km") > 0 }
        checks.check("match") {
            val route = l.directions(JSONObject().put("mode", "driving").put("locations", points(a, b)))
            l.match(JSONObject().put("mode", "driving").put("shape", trace(route))).getDouble("distance_km") > 0
        }
        checks.check("isochrones") { l.isochrones(JSONObject().put("location", a).put("contours", JSONArray(listOf(5, 10)))).filled("features") }
        checks.check("matrix") { l.matrix(JSONObject().put("origins", points(a)).put("destinations", points(b, c))).filled("matrix") }
        checks.check("optimize") { l.optimize(JSONObject().put("locations", points(a, b, d, c))).filled("order") }
        checks.check("elevationDatasets") { l.elevationDatasets().filled("datasets") }
        val area = runCatching { elevationArea(lat, lon) }.getOrNull()
        val dataset = area?.first?.getString("id")
        val eLat = area?.second ?: lat
        val eLon = area?.third ?: lon
        checks.check("elevation") {
            val value = l.elevation(eLat, eLon, dataset).getDouble("elevation")
            if (eLat == 49.6116 && eLon == 6.1319) abs(value - 318) < 50 else value in -500.0..9000.0
        }
        checks.check("elevationBatch") {
            l.elevationBatch(JSONObject().put("dataset", dataset).put("points", points(point(eLat, eLon), point(eLat + 0.01, eLon)))).filled("results")
        }
        checks.check("elevationProfile") {
            l.elevationProfile(JSONObject().put("dataset", dataset).put("interval_m", 100).put("coordinates",
                JSONArray().put(xy(eLon, eLat)).put(xy(eLon - 0.02, eLat - 0.02)))).filled("points")
        }
        checks.check("geolocate") { l.geolocate("1.1.1.1").optString("country").isNotEmpty() }
        checks.check("staticMap") {
            val png = l.staticMap(archive, "light", mapOf("lon" to mapLon, "lat" to mapLat, "zoom" to 12, "width" to 320, "height" to 240))
            BitmapFactory.decodeByteArray(png, 0, png.size)?.width == 320
        }
        checks.check("staticMapPost") {
            val png = l.staticMap(archive, "light", point(mapLat, mapLon).put("zoom", 12).put("width", 320).put("height", 240))
            assertNotNull(BitmapFactory.decodeByteArray(png, 0, png.size)); true
        }
        checks.check("renderedTileJson") { l.renderedTileJson(archive, "light").filled("tiles") }
        checks.verify()
    }
}
