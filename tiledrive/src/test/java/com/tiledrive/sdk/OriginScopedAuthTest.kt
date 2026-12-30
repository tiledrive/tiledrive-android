package com.tiledrive.sdk

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class OriginScopedAuthTest {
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
        client = TileDriveClient(TileDriveConfig(url = origin, apiKey = TOKEN))
    }

    @After
    fun tearDown() {
        home.shutdown()
        other.shutdown()
    }

    private fun ok() = MockResponse().setBody("{}")
    private fun redirect(to: String, code: Int = 302) =
        MockResponse().setResponseCode(code).addHeader("Location", to)

    private fun get(url: String, tag: Any? = null) {
        client.http.newCall(Request.Builder().url(url).tag(tag).build()).execute().close()
    }

    private fun MockWebServer.auth(): String? = takeRequest().getHeader("Authorization")

    @Test
    fun originMatchRequiresSameSchemeHostAndPort() {
        val auth = OriginScopedAuth("https://maps.example.com/base", TOKEN)
        assertTrue(auth.isTrusted("https://maps.example.com/tiles/1".toHttpUrl()))
        assertTrue(auth.isTrusted("https://MAPS.example.com:443/".toHttpUrl()))
        for (url in listOf(
            "http://maps.example.com/",
            "https://maps.example.com:8443/",
            "https://cdn.maps.example.com/",
            "https://maps.example.com.evil.test/",
            "https://evilmaps.example.com/",
            "https://maps.example.com@evil.test/",
            "https://evil.test/?next=https://maps.example.com/",
        )) {
            assertFalse(url, auth.isTrusted(url.toHttpUrl()))
        }
        assertFalse(OriginScopedAuth("not a url", TOKEN).isTrusted("https://maps.example.com/".toHttpUrl()))
    }

    @Test
    fun sameOriginRequestCarriesToken() {
        home.enqueue(ok())
        get("$origin/tiles/1", tag = "maplibre")
        assertEquals(BEARER, home.auth())
    }

    @Test
    fun thirdPartyRequestHasNoToken() {
        other.enqueue(ok())
        other.enqueue(ok())
        get("$foreign/style.json")
        get("http://localhost:${other.port}/style.json")
        assertNull(other.auth())
        assertNull(other.auth())
    }

    @Test
    fun sameOriginRedirectKeepsToken() {
        home.enqueue(redirect("/moved"))
        home.enqueue(ok())
        get("$origin/start")
        assertEquals(BEARER, home.auth())
        assertEquals(BEARER, home.auth())
    }

    @Test
    fun crossOriginRedirectDropsToken() {
        for (code in listOf(301, 302, 303, 307, 308)) {
            home.enqueue(redirect("$foreign/landing", code))
            other.enqueue(ok())
            get("$origin/start")
            assertEquals(BEARER, home.auth())
            val landed = other.takeRequest()
            assertNull("HTTP $code", landed.getHeader("Authorization"))
            assertFalse(landed.headers.toString().contains(TOKEN))
        }
    }

    @Test
    fun tokenStaysRemovedAfterLeavingOrigin() {
        home.enqueue(redirect("$foreign/hop"))
        other.enqueue(redirect("$origin/back"))
        home.enqueue(ok())
        get("$origin/start")
        assertEquals(BEARER, home.auth())
        assertNull(other.auth())
        assertNull(home.auth())
    }

    @Test
    fun redirectIntoOriginDoesNotAddToken() {
        other.enqueue(redirect("$origin/landing"))
        home.enqueue(ok())
        get("$foreign/start")
        assertNull(other.auth())
        assertNull(home.auth())
    }

    @Test
    fun apiCallsDropTokenOnCrossOriginRedirect() = runBlocking {
        home.enqueue(redirect("$foreign/account"))
        other.enqueue(ok())
        client.account()
        assertEquals(BEARER, home.auth())
        assertNull(other.auth())
    }

    @Test
    fun pathCannotMoveTokenToAnotherHost() = runBlocking {
        other.enqueue(ok())
        client.getJson("@127.0.0.1:${other.port}/steal")
        assertNull(other.auth())
    }

    @Test
    fun separateBasemapOriginHasNoToken() = runBlocking {
        val split = TileDriveClient(TileDriveConfig(url = origin, apiKey = TOKEN, basemapUrl = foreign))
        other.enqueue(ok())
        split.location.geocode("Luxembourg")
        assertNull(other.auth())
    }

    @Test
    fun publicReadStaysAnonymousAcrossRedirects() = runBlocking {
        home.enqueue(redirect("/moved.json"))
        home.enqueue(ok())
        client.publishedMapStyle(7)
        assertNull(home.auth())
        assertNull(home.auth())
    }

    @Test
    fun customClientReceivesNoInternalHeader() = runBlocking {
        val custom = TileDriveClient(TileDriveConfig(url = origin, apiKey = TOKEN), OkHttpClient())
        home.enqueue(ok())
        custom.publishedMap(7)
        val request = home.takeRequest()
        assertNull(request.getHeader("X-TileDrive-Skip-Auth"))
        assertNull(request.getHeader("Authorization"))
    }

    @Test
    fun callerAuthorizationIsPreserved() {
        home.enqueue(ok())
        client.http.newCall(Request.Builder().url(origin).header("Authorization", "Basic abc").build()).execute().close()
        assertEquals("Basic abc", home.auth())
    }

    @Test
    fun configDescriptionHidesToken() {
        assertFalse(client.config.toString().contains(TOKEN))
        assertTrue(client.config.toString().contains(origin))
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun fetch(url: String): String =
        client.http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            assertFalse(response.request.url.toString().contains(TOKEN))
            response.body!!.string()
        }

    @Test
    fun embeddedTokenIsRemovedFromDocuments() {
        val embedded = EmbeddedToken(TOKEN, "/")
        val cases = mapOf(
            "https://h/a?key=$TOKEN" to "https://h/a",
            "https://h/a?key=$TOKEN&b=1" to "https://h/a?b=1",
            "https://h/a?b=1&key=$TOKEN" to "https://h/a?b=1",
            "https://h/a?b=1&key=$TOKEN&c=2" to "https://h/a?b=1&c=2",
            "https://h/a?key=$TOKEN#f" to "https://h/a#f",
            "https://h/é?key=$TOKEN" to "https://h/é",
            "https://h/a?key=other&delivery=hmd1.x" to "https://h/a?key=other&delivery=hmd1.x",
            "https://h/a?key=${TOKEN}2" to "https://h/a?key=${TOKEN}2",
        )
        for ((input, expected) in cases) assertEquals(expected, embedded.strip(input))
        val escaped = """{"a":"https:\/\/h\/a?b=1\u0026key=$TOKEN","c":"<a href=\"https://h/?key=$TOKEN&amp;d=1\">"}"""
        assertEquals(
            """{"a":"https:\/\/h\/a?b=1","c":"<a href=\"https://h/?d=1\">"}""",
            String(embedded.strip(escaped.toByteArray())!!),
        )
        assertNull(embedded.strip("""{"a":"https://h/a"}""".toByteArray()))
    }

    @Test
    fun basemapDocumentsLoseEmbeddedToken() = runBlocking {
        val style = """{"sources":{"s":{"url":"$origin/basemap-svc/tiles/planet.json?key=$TOKEN"}}}"""
        home.enqueue(json(style))
        home.enqueue(json(style))
        assertFalse(fetch("$origin/basemap-svc/styles/planet/light.json").contains(TOKEN))
        assertFalse(client.hostedStyle("planet", "light").toString().contains(TOKEN))
        home.enqueue(ok())
        fetch("$origin/basemap-svc/tiles/planet.json?key=$TOKEN")
        repeat(3) {
            val request = home.takeRequest()
            assertEquals(BEARER, request.getHeader("Authorization"))
            assertFalse(request.path!!.contains(TOKEN))
        }
    }

    @Test
    fun tilesetDeliveryKeepsKeyOnTheWireOnly() = runBlocking {
        home.enqueue(json("""{"tiles":["$origin/tiles/services/70/{z}/{x}/{y}.pbf?key=$TOKEN"]}"""))
        val tiles = client.tilesetTileJson(70).getJSONArray("tiles")
        assertEquals("$origin/tiles/services/70/{z}/{x}/{y}.pbf", tiles.getString(0))
        assertFalse(home.takeRequest().path!!.contains(TOKEN))

        home.enqueue(ok())
        fetch("$origin/tiles/services/70/1/2/3.pbf")
        assertEquals("/tiles/services/70/1/2/3.pbf?key=$TOKEN", home.takeRequest().path)

        home.enqueue(ok())
        fetch("$origin/tiles/services/79/1/2/3.pbf")
        assertEquals("/tiles/services/79/1/2/3.pbf", home.takeRequest().path)

        home.enqueue(redirect("$foreign/tiles/services/70/landing"))
        other.enqueue(ok())
        fetch("$origin/tiles/services/70/hop")
        val landed = other.takeRequest()
        assertEquals("/tiles/services/70/landing", landed.path)
        assertNull(landed.getHeader("Authorization"))
    }

    @Test
    fun refusedTilesetIsRetriedWithKey() {
        home.enqueue(MockResponse().setResponseCode(401))
        home.enqueue(ok())
        home.enqueue(ok())
        fetch("$origin/tiles/services/53/tiles.json")
        fetch("$origin/tiles/services/53/8/1/2.pbf")
        assertEquals("/tiles/services/53/tiles.json", home.takeRequest().path)
        assertEquals("/tiles/services/53/tiles.json?key=$TOKEN", home.takeRequest().path)
        assertEquals("/tiles/services/53/8/1/2.pbf?key=$TOKEN", home.takeRequest().path)

        home.enqueue(MockResponse().setResponseCode(401))
        fetch("$origin/basemap-svc/tiles/planet.json")
        assertEquals(4, home.requestCount)
    }

    @Test
    fun errorsHideToken() = runBlocking {
        home.enqueue(json("""{"detail":"bad token $TOKEN"}""").setResponseCode(401))
        val error = runCatching { client.account() }.exceptionOrNull() as AuthenticationError
        assertFalse(error.message!!.contains(TOKEN))
        assertFalse(error.detail.toString().contains(TOKEN))
    }

    private companion object {
        const val TOKEN = "sct_example"
        const val BEARER = "Bearer $TOKEN"
    }
}
