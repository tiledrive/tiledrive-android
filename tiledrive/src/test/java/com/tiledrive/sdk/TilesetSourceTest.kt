package com.tiledrive.sdk

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

class TilesetSourceTest {
    private val server = MockWebServer()
    private val routes = ConcurrentHashMap<String, String>()
    private lateinit var o: String
    private lateinit var client: TileDriveClient
    private lateinit var anonymous: TileDriveClient

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                if (path.startsWith("/api/v1/") && request.getHeader("Authorization") == null) {
                    return MockResponse().setResponseCode(401)
                }
                val body = routes[path] ?: return MockResponse().setResponseCode(404)
                return MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        o = "http://127.0.0.1:${server.port}"
        client = TileDriveClient(TileDriveConfig(url = o, apiKey = "sct_tiles"))
        anonymous = TileDriveClient(TileDriveConfig(url = o))

        val dem = """{"tiles":["$o/tiles/services/76/{z}/{x}/{y}.webp"],"minzoom":0,"maxzoom":12,"attribution":"Mapterhorn",
            "scheme":"xyz","format":"webp","tileSize":512,"encoding":"terrarium","bounds":[-180,-85.05,180,85.05]}"""
        routes["/api/v1/tilesets/76/tilejson"] = dem
        routes["/basemap-svc/elevation/76/terrain.json"] = """{"error":"dataset not found"}"""
        routes["/basemap-svc/elevation/99/terrain.json"] = """{"error":"dataset not found"}"""
        routes["/api/v1/tilesets/53/tilejson"] = """{"tiles":["$o/tiles/services/53/{z}/{x}/{y}.pbf"],"vector_layers":[{"id":"a"}]}"""

        val cog = "$o/raster/s/80/tiles/WebMercatorQuad/{z}/{x}/{y}.png?bidx=1"
        routes["/api/v1/tilesets/80/tilejson"] = """{"tilejson_url":"$cog","kind":"raster"}"""
        routes["/api/v1/tilesets/80/integration"] = """{"kind":"raster","urls":{"tiles":"$cog","tilejson":"$o/raster/s/80/WebMercatorQuad/tilejson.json?bidx=1"},
            "bounds":[-75.72,45.41,-75.68,45.44],"minzoom":13,"maxzoom":18,"tile_type":"png","tile_size":256,
            "attribution":"Hill - TileDrive","attribution_declared":false}"""
        routes["/api/v1/tilesets/80"] = """{"kind":"raster","attribution":"NRCan","xyz":"$cog","tilejson_url":"$o/raster/s/80/WebMercatorQuad/tilejson.json"}"""
        routes["/raster/s/80/WebMercatorQuad/tilejson.json"] =
            """{"tiles":["$o/raster/s/80/tiles/WebMercatorQuad/{z}/{x}/{y}.png"],"minzoom":13,"maxzoom":18,"bounds":[-75.72,45.41,-75.68,45.44],"tileSize":256}"""
        routes["/api/public/view/tiles/80"] = """{"service_kind":"raster","minzoom":0,"maxzoom":14,"attribution":"Public credit",
            "bounds":[-75.72,45.41,-75.68,45.44],"tilejson_url":"$o/raster/s/80/WebMercatorQuad/tilejson.json",
            "style":{"sources":{"service":{"type":"raster","tiles":["$cog"],"tileSize":256}}}}"""
    }

    @After
    fun tearDown() = server.shutdown()

    private fun failure(block: suspend () -> Unit): Throwable = runCatching { runBlocking { block() } }.exceptionOrNull()!!

    @Test
    fun tilesetTerrainHonorsEncodingAndTileSize() = runBlocking {
        val source = TilesetResolver(client).terrain(76)
        assertEquals(TerrainEncoding.TERRARIUM, source.encoding)
        assertEquals(512, source.tileSize)
        assertEquals(12f, source.maxZoom)
        assertEquals("Mapterhorn", source.attribution)
        assertEquals("terrarium", source.toTileSet().encoding)
        // Stored tiles keep their own encoding.
        assertEquals(TerrainEncoding.TERRARIUM, TilesetResolver(client).terrain(76, TerrainEncoding.MAPBOX).encoding)
    }

    @Test
    fun numericDatasetFallsBackToTileset() = runBlocking {
        assertEquals(512, TerrainLoader.dataset(client, "76", null).tileSize)
        val error = failure { TerrainLoader.dataset(client, "99", null) }
        assertTrue(error is NotFoundError)
        assertEquals("dataset not found", error.message)
    }

    @Test
    fun geotiffOverlayUsesIntegrationMetadata() = runBlocking {
        val source = TilesetResolver(client).raster(80)
        assertEquals(listOf("$o/raster/s/80/tiles/WebMercatorQuad/{z}/{x}/{y}.png?bidx=1"), source.tiles)
        assertEquals(256, source.tileSize)
        assertEquals(13f, source.minZoom)
        assertEquals(18f, source.maxZoom)
        assertEquals(listOf(-75.72f, 45.41f, -75.68f, 45.44f), source.bounds)
        assertEquals("NRCan", source.attribution)
        val values = source.toTileSet().toValueObject()
        assertEquals("NRCan", values["attribution"])
        assertEquals(13f, values["minzoom"])
    }

    @Test
    fun geotiffOverlayWorksWithoutIntegrationResource() = runBlocking {
        routes.remove("/api/v1/tilesets/80/integration")
        val source = TilesetResolver(client).raster(80)
        assertTrue(source.tiles[0].endsWith("?bidx=1"))
        assertEquals(13f, source.minZoom)
        assertEquals("NRCan", source.attribution)
    }

    @Test
    fun anonymousOverlayUsesPublicDescription() = runBlocking {
        val source = TilesetResolver(anonymous).raster(80)
        assertTrue(source.tiles[0].endsWith("?bidx=1"))
        assertEquals(13f, source.minZoom)
        assertEquals(18f, source.maxZoom)
        assertEquals("Public credit", source.attribution)
    }

    @Test
    fun unsuitableTilesetsAreRejected() {
        assertTrue(failure { TilesetResolver(client).raster(53) } is TileDriveError)
        assertTrue(failure { TilesetResolver(client).terrain(80) } is NotFoundError)
        assertTrue(failure { TilesetResolver(client).terrain(53) } is TileDriveError)
        assertTrue(failure { TilesetResolver(client).raster(404) } is NotFoundError)
        assertTrue(failure { TilesetResolver(client).raster("..") } is IllegalArgumentException)
    }

    @Test
    fun styleTerrainIsDiscovered() = runBlocking {
        val style = JSONObject("""{"version":8,"sources":{},"layers":[],"metadata":{"tiledrive:terrain":{
            "a":{"type":"raster-dem","tiles":["$o/a/{z}/{x}/{y}.png"]},
            "b":{"type":"raster-dem","tiles":["/b/{z}/{x}/{y}.png"],"tileSize":512,"encoding":"mapbox","maxzoom":11}}}}""")
        val source = TerrainLoader.style(client, style)
        assertEquals(TerrainEncoding.MAPBOX, source.encoding)
        assertEquals(512, source.tileSize)
        assertEquals("$o/b/{z}/{x}/{y}.png", source.tileUrl)

        routes["/dem.json"] = """{"tiles":["$o/c/{z}/{x}/{y}.png"],"encoding":"terrarium","maxzoom":9}"""
        val linked = JSONObject("""{"terrain":{"source":"c"},"sources":{"c":{"type":"raster-dem","url":"$o/dem.json","tileSize":512}}}""")
        val resolved = TerrainLoader.style(client, linked)
        assertEquals(512, resolved.tileSize)
        assertEquals(9f, resolved.maxZoom)
        assertTrue(failure { TerrainLoader.style(client, JSONObject("""{"sources":{}}""")) } is NotFoundError)
    }

    @Test
    fun renewedTokenIsTheSameTerrain() {
        fun make(sig: String) = TilesetSource.merge(o, JSONObject("""{"tiles":["$o/t/{z}/{x}/{y}.png?delivery=$sig"],"encoding":"terrarium"}"""))!!.toTerrain("t")
        assertTrue(make("one").sameAs(make("two")))
        assertFalse(make("one").toString().contains("one"))
    }

    @Test
    fun savedCameraIsRead() {
        val camera = StyleInfo.camera(JSONObject("""{"center":[-75.7,45.4],"zoom":15,"bearing":30,"pitch":80}"""))!!
        assertEquals(SavedCamera(45.4, -75.7, 15.0, 30.0, 60.0), camera)
        assertNull(StyleInfo.camera(JSONObject("""{"zoom":3}""")))
        assertNull(StyleInfo.camera(JSONObject("""{"center":[0,120]}""")))
    }

    @Test
    fun buildingsAreDiscovered() {
        fun find(vararg layers: LayerRef, sources: Set<String>, id: String = "protomaps", layer: String = "buildings") =
            StyleInfo.buildings(layers.toList(), { it in sources }, id, layer)
        assertEquals(BuildingSource("protomaps", "buildings"), find(LayerRef("buildings", "protomaps", "buildings", true), sources = setOf("protomaps")))
        assertEquals(
            BuildingSource("scbm-openmaptiles", "building"),
            find(
                LayerRef("scbm-outline", "scbm-other", "buildings", false),
                LayerRef("scbm-building", "scbm-openmaptiles", "building", true),
                sources = setOf("scbm-other", "scbm-openmaptiles"),
            ),
        )
        assertEquals(BuildingSource("protomaps", "buildings"), find(sources = setOf("protomaps")))
        assertEquals(BuildingSource("mine", "houses"), find(sources = setOf("mine"), id = "mine", layer = "houses"))
        assertNull(find(LayerRef("b", "protomaps", "buildings", true), sources = setOf("protomaps"), id = "absent"))
        assertNull(find(LayerRef("roads", "s", "roads", false), sources = setOf("s")))
    }

    @Test
    fun tileCoordinatesAreParsed() {
        assertEquals(TileCoordinates(5, 1, 2), TileCoordinates.parse("/basemap-svc/tiles/planet/5/1/2.mvt"))
        assertEquals(TileCoordinates(5, 1, 2), TileCoordinates.parse("/r/5/1/2@2x.png"))
        assertNull(TileCoordinates.parse("/fonts/Noto/0-255.pbf"))
    }
}
