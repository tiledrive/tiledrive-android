package com.tiledrive.sdk

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

class TilesetTokenTest {
    private val home = MockWebServer()
    private val other = MockWebServer()
    private lateinit var origin: String
    private lateinit var foreign: String
    private lateinit var client: TileDriveClient

    @Before
    fun setUp() {
        val loopback = InetAddress.getByName("127.0.0.1")
        home.start(loopback, 0)
        other.start(loopback, 0)
        origin = "http://127.0.0.1:${home.port}"
        foreign = "http://127.0.0.1:${other.port}"
        client = client(null)
    }

    @After
    fun tearDown() {
        home.shutdown()
        other.shutdown()
    }

    private fun client(key: String?, base: String = origin) =
        TileDriveClient(TileDriveConfig(url = base, apiKey = key)).apply { setTilesetToken(7, SECRET) }

    private fun ok() = MockResponse().setBody("{}")
    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
    private fun redirect(to: String, code: Int = 302) = MockResponse().setResponseCode(code).addHeader("Location", to)

    private fun get(url: String, c: TileDriveClient = client): Int =
        c.http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            assertFalse(response.request.headers.toString().contains(SECRET))
            assertFalse(response.networkResponse?.request?.headers.toString().contains(SECRET))
            response.code
        }

    private fun MockWebServer.sent(): String? = takeRequest().getHeader("X-Spatial-Token")

    private fun MockWebServer.assertClean() {
        val request = takeRequest()
        assertFalse(request.headers.toString().contains(SECRET))
        assertFalse(request.path!!.contains(SECRET))
    }

    @Test
    fun mapsRevalidatePrivateResponses() {
        fun cache(path: String): String? {
            home.enqueue(ok().setHeader("Cache-Control", "public, max-age=60").setHeader("Expires", "Thu, 01 Jan 2099 00:00:00 GMT"))
            return client.mapHttp.newCall(Request.Builder().url(origin + path).build()).execute().use {
                if (path.contains("/7/")) assertNull(it.header("Expires"))
                it.header("Cache-Control")
            }
        }
        assertEquals("private, no-store, must-revalidate", cache("/tiles/services/7/style.json"))
        assertEquals("public, max-age=60", cache("/tiles/services/8/style.json"))
    }

    @Test
    fun deliveryRoutesOfTheTilesetCarryTheToken() {
        for (key in listOf(null, KEY)) {
            val c = client(key)
            for (path in listOf(
                "/tiles/services/7/tiles.json", "/tiles/services/7/1/0/0.pbf", "/tiles/services/7.pmtiles",
                "/raster/s/7/tiles/WebMercatorQuad/1/0/0.png?bidx=1", "/tiles/ogc/collections/7",
            )) {
                home.enqueue(ok())
                get(origin + path, c)
                val request = home.takeRequest()
                assertEquals(path, SECRET, request.getHeader("X-Spatial-Token"))
                assertEquals(key?.let { "Bearer $it" }, request.getHeader("Authorization"))
                assertFalse(request.path!!.contains(SECRET))
            }
        }
    }

    @Test
    fun otherRoutesCarryNoToken() {
        for (path in listOf(
            "/tiles/services/8/tiles.json", "/tiles/services/77/tiles.json", "/tiles/services/7x/a",
            "/api/v1/tilesets/7/tilejson", "/api/public/view/tiles/7", "/maps/7/style.json",
            "/fonts/a/0-255.pbf", "/basemap-svc/tiles/services/7/a", "/x?u=/tiles/services/7/",
            "/tiles/services/7/..%2F..%2Fother", "/tiles/services/7/../8/tiles.json",
        )) {
            home.enqueue(ok())
            get(origin + path)
            assertNull(path, home.sent())
        }
    }

    @Test
    fun eachTilesetHasItsOwnToken() {
        client.setTilesetToken("8", "second-secret")
        client.setTilesetToken(7, "rotated-secret")
        repeat(3) { home.enqueue(ok()) }
        get("$origin/tiles/services/7/a")
        get("$origin/tiles/services/8/a")
        client.removeTilesetToken(7)
        get("$origin/tiles/services/7/a")
        assertEquals("rotated-secret", home.sent())
        assertEquals("second-secret", home.sent())
        assertNull(home.sent())
    }

    @Test
    fun basePathIsRespected() {
        val tokens = TilesetTokens("/td/")
        tokens.set("7", SECRET)
        assertEquals(SECRET, tokens.tokenFor("https://h/td/tiles/services/7/a".toHttpUrl()))
        assertNull(tokens.tokenFor("https://h/tiles/services/7/a".toHttpUrl()))
        assertNull(tokens.tokenFor("https://h/tdx/tiles/services/7/a".toHttpUrl()))
    }

    @Test
    fun thirdPartyHostsGetNoToken() {
        for (key in listOf(null, KEY)) {
            val c = client(key)
            other.enqueue(ok())
            get("$foreign/tiles/services/7/tiles.json", c)
            other.assertClean()
            other.enqueue(redirect("$origin/tiles/services/7/landing"))
            home.enqueue(ok())
            get("$foreign/tiles/services/7/start", c)
            other.assertClean()
            home.assertClean()
        }
        val auth = OriginScopedAuth("https://maps.example.com", null)
        auth.tilesetTokens.set("7", SECRET)
        assertTrue(auth.isPrivate("https://maps.example.com/tiles/services/7/a".toHttpUrl()))
        for (host in listOf("http://maps.example.com", "https://maps.example.com:444", "https://maps.example.com.evil.test", "https://maps.example.com@evil.test")) {
            assertFalse(host, auth.isPrivate("$host/tiles/services/7/a".toHttpUrl()))
        }
    }

    @Test
    fun redirectsAreCheckedOnEveryHop() {
        for (key in listOf(null, KEY)) {
            val c = client(key)
            home.enqueue(redirect("/tiles/services/7/moved"))
            home.enqueue(redirect("/tiles/services/8/moved"))
            home.enqueue(ok())
            get("$origin/tiles/services/7/a", c)
            assertEquals(SECRET, home.sent())
            assertEquals(SECRET, home.sent())
            assertNull(home.sent())

            for (code in listOf(301, 302, 303, 307, 308)) {
                home.enqueue(redirect("$foreign/tiles/services/7/hop", code))
                other.enqueue(redirect("$origin/tiles/services/7/back"))
                home.enqueue(ok())
                get("$origin/tiles/services/7/a", c)
                assertEquals(SECRET, home.sent())
                other.assertClean()
                home.assertClean()
            }
        }
    }

    @Test
    fun callerSuppliedHeaderDoesNotLeaveTheOrigin() {
        home.enqueue(redirect("$foreign/landing"))
        other.enqueue(ok())
        client.http.newCall(Request.Builder().url("$origin/x").header("X-Spatial-Token", SECRET).build()).execute().close()
        assertEquals(SECRET, home.sent())
        other.assertClean()
    }

    @Test
    fun publicMapsAndSignedUrlsStayUntouched() = runBlocking {
        val now = System.currentTimeMillis() / 1000
        val old = "hmd1.30.19.${now - 10}." + "a".repeat(64)
        val fresh = "hmd1.30.19.${now + 43200}." + "b".repeat(64)
        home.enqueue(redirect("/tiles/services/7/style.json"))
        home.enqueue(json("""{"tiles":["$origin/tiles/services/7/{z}/{x}/{y}.pbf?delivery=$fresh"]}"""))
        client.publishedMapStyle(19)
        home.assertClean()
        home.assertClean()
        home.enqueue(ok())
        get("$origin/tiles/services/7/1/0/0.pbf?delivery=$old")
        val request = home.takeRequest()
        assertNull(request.getHeader("X-Spatial-Token"))
        assertTrue(request.path!!.endsWith(fresh))
    }

    @Test
    fun refusedTokenIsNotRetriedWithTheApiKey() {
        val c = client(KEY)
        home.enqueue(json("{}", 404))
        assertEquals(404, get("$origin/tiles/services/7/tiles.json", c))
        assertEquals(1, home.requestCount)
        home.takeRequest()
        home.enqueue(json("{}", 401))
        home.enqueue(ok())
        assertEquals(200, get("$origin/tiles/services/7/tiles.json", c))
        home.takeRequest()
        assertEquals("/tiles/services/7/tiles.json?key=$KEY", home.takeRequest().path)
    }

    @Test
    fun invalidInputIsRejectedWithoutEchoingTheToken() {
        for ((id, token) in listOf("abc" to SECRET, "7/.." to SECRET, "7" to "", "7" to "$SECRET\r\nX: y", "7" to "$SECRET x")) {
            val error = runCatching { client.setTilesetToken(id, token) }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertFalse(error!!.message!!.contains(SECRET))
        }
        val custom = TileDriveClient(TileDriveConfig(url = origin), OkHttpClient())
        assertTrue(runCatching { custom.setTilesetToken(7, SECRET) }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun tokenIsRedacted() = runBlocking {
        home.enqueue(json("""{"detail":"bad $SECRET"}""", 403))
        val error = runCatching { client.tilesetStyleJson(7) }.exceptionOrNull() as PermissionError
        assertFalse(error.message!!.contains(SECRET))
        assertEquals("X-Spatial-Token: <redacted>", Redaction.redact("X-Spatial-Token: unknown-value"))
        assertFalse(client.toString().contains(SECRET))
    }

    private fun serve(routes: Map<String, String>): List<RecordedRequest> {
        val seen = CopyOnWriteArrayList<RecordedRequest>()
        home.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen.add(request)
                val path = request.requestUrl!!.encodedPath
                val body = routes[path] ?: return json("{}", 404)
                val allowed = if (path.startsWith("/api/v1/")) request.getHeader("Authorization") != null
                else request.getHeader("X-Spatial-Token") == SECRET
                return if (allowed) json(body) else json("{}", 404)
            }
        }
        return seen
    }

    @Test
    fun privateTilesetsResolveWithoutAnApiKey() = runBlocking {
        val seen = serve(mapOf(
            "/tiles/services/7/tiles.json" to """{"tiles":["$origin/tiles/services/7/{z}/{x}/{y}.png"],"encoding":"terrarium","maxzoom":9}""",
            "/tiles/services/7/style.json" to """{"version":8}""",
        ))
        assertEquals(9, client.tilesetTileJson(7).getInt("maxzoom"))
        assertEquals(8, client.tilesetStyleJson(7).getInt("version"))
        assertEquals(TerrainEncoding.TERRARIUM, TilesetResolver(client).terrain(7).encoding)
        assertTrue(seen.none { it.path!!.startsWith("/api/") })
        // An API token that cannot see the tileset falls back to the access token.
        val c = client(KEY)
        assertEquals(8, c.tilesetStyleJson(7).getInt("version"))
        assertEquals(9f, TilesetResolver(c).raster(7).maxZoom)
    }

    @Test
    fun privateGeoTiffResolvesFromTheRasterRoute() = runBlocking {
        serve(mapOf(
            "/raster/s/7/WebMercatorQuad/tilejson.json" to """{"tiles":["$origin/raster/s/7/tiles/WebMercatorQuad/{z}/{x}/{y}.png"],"minzoom":7,"maxzoom":9}""",
        ))
        for (key in listOf(null, KEY)) assertEquals(7f, TilesetResolver(client(key)).raster(7).minZoom)
        client.setTilesetToken(7, "wrong-secret")
        val error = runCatching { TilesetResolver(client).raster(7) }.exceptionOrNull()
        assertTrue(error is NotFoundError)
    }

    private companion object {
        const val KEY = "sct_example"
        const val SECRET = "Zq3v_private-tileset-secret"
    }
}
