package com.tiledrive.sdk

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DeliveryRenewalTest {
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val now = AtomicLong(1_800_000_000)
    private val serial = AtomicInteger()
    private val revoked = CopyOnWriteArrayList<String>()
    private val errors = CopyOnWriteArrayList<TileDriveError>()
    private lateinit var origin: String
    @Volatile private var issuerStatus = 200
    @Volatile private var issuerDelay = 0L
    @Volatile private var ttl = 43_200L
    @Volatile private var customer = 30
    @Volatile private var dateHeader: String? = null

    private fun sign(body: String) = body + "." + "%064x".format(serial.incrementAndGet())
    private fun mapToken(exp: Long = now.get() + ttl) = sign("hmd1.$customer.19.$exp")
    private fun baseToken(exp: Long = now.get() + ttl) = sign("hbd1.$customer.ms.$exp.28")
    private fun communityToken(exp: Long = now.get() + ttl) = sign("hcd1.$customer.76.$exp.28")

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code)
        .setHeader("Content-Type", "application/json").setBody(body)
        .apply { dateHeader?.let { setHeader("Date", it) } }

    private fun issue(token: () -> String, path: String): MockResponse {
        if (issuerDelay > 0) Thread.sleep(issuerDelay)
        if (issuerStatus != 200) return json("""{"detail":"refused"}""", issuerStatus)
        return json("""{"tiles":["$origin$path/{z}/{x}/{y}.pbf?delivery=${token()}"]}""")
    }

    private fun handle(request: RecordedRequest): MockResponse {
        val url = request.requestUrl!!
        val path = url.encodedPath
        val delivery = url.queryParameter("delivery")
        val authed = request.getHeader("Authorization") == "Bearer $KEY"
        if (delivery != null) {
            val token = DeliveryToken.parse(delivery)
            val valid = token != null && token.expires >= now.get() && delivery !in revoked
            if (!valid) return json("""{"detail":"authentication required"}""", 401)
            if (path.endsWith(".json")) return json("""{"tiles":["$origin/basemap-svc/tiles/planet/{z}/{x}/{y}.mvt?delivery=$delivery"]}""")
            return MockResponse().setBody("tile")
        }
        return when (path) {
            "/maps/19/style.json", "/api/public/view/maps/19" -> issue({ mapToken() }, "/basemap-svc/tiles/planet")
            "/basemap-svc/styles/planet/light.json", "/basemap-svc/tiles/planet.json", "/basemap-svc/ogc" ->
                if (authed) issue({ baseToken() }, "/basemap-svc/tiles/planet") else json("{}", 401)
            "/api/v1/tilesets/76/tilejson", "/api/public/view/tiles/76" ->
                if (authed) issue({ communityToken() }, "/tiles/services/76") else json("{}", 401)
            "/api/v1/echo" -> json("""{"detail":"bad $origin/x?delivery=${mapToken()} and $KEY"}""", 400)
            else -> json("{}", 404)
        }
    }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request)
                return handle(request)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        origin = "http://127.0.0.1:${server.port}"
    }

    @After
    fun tearDown() = server.shutdown()

    private fun client(key: String? = KEY): TileDriveClient =
        TileDriveClient(TileDriveConfig(url = origin, apiKey = key)).also {
            it.renewal!!.clock = { now.get() }
            it.renewal!!.followServerClock = false
            it.renewal!!.addListener { error -> errors.add(error) }
        }

    private fun get(client: TileDriveClient, url: String): Int =
        client.http.newCall(Request.Builder().url(url).build()).execute().use {
            assertEquals(url, it.request.url.toString())
            it.code
        }

    private fun tile(token: String, x: Int = 1) = "$origin/basemap-svc/tiles/planet/5/$x/2.mvt?delivery=$token"
    private fun issued(path: String) = requests.filter { it.requestUrl!!.encodedPath == path && it.requestUrl!!.queryParameter("delivery") == null }
    private fun sent() = requests.mapNotNull { it.requestUrl!!.queryParameter("delivery") }

    private suspend fun signed(client: TileDriveClient): String =
        client.hostedStyle("planet", "light").getJSONArray("tiles").getString(0).substringAfter("delivery=")

    @Test
    fun parsesKnownTokenFormats() {
        val sig = "a".repeat(64)
        assertEquals("19", DeliveryToken.parse("hmd1.30.19.100.$sig")!!.subject)
        assertEquals("hbd1.30.ms.28", DeliveryToken.parse("hbd1.30.ms.100.28.$sig")!!.identity)
        assertEquals(100L, DeliveryToken.parse("hcd1.30.76.100.$sig")!!.expires)
        assertNotNull(DeliveryToken.parse("hcd1.30.76.100.28.$sig"))
        for (bad in listOf("hmd1.x", "hmd1.30.19.100.abc", "hbd1.30.zz.100.28.$sig", "hxx1.30.19.100.$sig", "hmd1.30.../1.100.$sig")) {
            assertNull(bad, DeliveryToken.parse(bad))
        }
        assertFalse(DeliveryToken.parse("hmd1.30.19.100.$sig").toString().contains(sig))
    }

    @Test
    fun replacingTokenKeepsOtherParameters() {
        val a = mapToken()
        val b = DeliveryToken.parse(mapToken())!!
        val url = "$origin/t.png?bidx=1,2,3&delivery=$a&x=%2F".toHttpUrl()
        assertEquals("bidx=1,2,3&delivery=${b.value}&x=%2F", DeliveryRenewal.withToken(url, b).encodedQuery)
    }

    @Test
    fun freshTokenIsSentUnchanged() = runBlocking {
        val client = client()
        val token = signed(client)
        now.addAndGet(3600)
        assertEquals(200, get(client, tile(token)))
        assertEquals(listOf(token), sent())
        assertEquals(1, issued("/basemap-svc/styles/planet/light.json").size)
    }

    @Test
    fun renewsBeforeExpiry() = runBlocking {
        val client = client()
        val token = signed(client)
        now.addAndGet(ttl - 300)
        assertEquals(200, get(client, tile(token)))
        assertEquals(200, get(client, tile(token, 2)))
        assertEquals(2, issued("/basemap-svc/styles/planet/light.json").size)
        val used = sent()
        assertEquals(2, used.size)
        assertFalse(token in used)
        assertEquals(used[0], used[1])
        assertTrue(requests.all { it.getHeader("Authorization") == "Bearer $KEY" })
    }

    @Test
    fun retriesOnceAfter401() = runBlocking {
        val client = client()
        val token = signed(client)
        revoked.add(token)
        assertEquals(200, get(client, tile(token)))
        assertEquals(token, sent()[0])
        assertEquals(2, sent().size)
        assertEquals(200, get(client, tile(token, 2)))
        assertEquals(1, sent().count { it == token })
    }

    @Test
    fun anonymousPublicMapRenews() = runBlocking {
        val client = client(null)
        val token = client.publishedMapStyle(19).getJSONArray("tiles").getString(0).substringAfter("delivery=")
        now.addAndGet(ttl + 10)
        assertEquals(200, get(client, tile(token)))
        assertEquals(2, issued("/maps/19/style.json").size)
        assertTrue(requests.all { it.getHeader("Authorization") == null })
    }

    @Test
    fun authenticatedPublicMapKeepsMapAttribution() = runBlocking {
        val client = client()
        val token = mapToken()
        now.addAndGet(ttl + 10)
        assertEquals(200, get(client, tile(token)))
        assertNull(issued("/maps/19/style.json").single().getHeader("Authorization"))
        val tiles = requests.filter { it.path!!.endsWith(sent().last()) }
        assertEquals("Bearer $KEY", tiles.single().getHeader("Authorization"))
        assertTrue(sent().single().startsWith("hmd1.30.19."))
    }

    @Test
    fun communityAndUnseenBasemapTokensFindAnIssuer() {
        val client = client()
        val community = communityToken(now.get() - 5)
        assertEquals(200, get(client, "$origin/tiles/services/76/5/1/2.webp?delivery=$community"))
        assertEquals(1, issued("/api/v1/tilesets/76/tilejson").size)
        assertEquals(200, get(client, tile(baseToken(now.get() - 5))))
        assertEquals(1, issued("/basemap-svc/tiles/planet.json").size)
        assertTrue(requests.none { it.path!!.contains(KEY) })
    }

    @Test
    fun concurrentRequestsShareOneRenewal() = runBlocking {
        val client = client()
        val token = signed(client)
        now.addAndGet(ttl + 10)
        issuerDelay = 300
        val pool = Executors.newFixedThreadPool(16)
        val codes = pool.invokeAll((0 until 16).map { i -> Callable { get(client, tile(token, i)) } }).map { it.get() }
        assertTrue(codes.all { it == 200 })
        assertEquals(2, issued("/basemap-svc/styles/planet/light.json").size)

        val second = sent().last()
        revoked.add(second)
        now.addAndGet(120)
        val again = pool.invokeAll((0 until 16).map { i -> Callable { get(client, tile(token, i)) } }).map { it.get() }
        pool.shutdown()
        assertTrue(again.all { it == 200 })
        assertEquals(3, issued("/basemap-svc/styles/planet/light.json").size)
    }

    @Test
    fun failedRenewalBacksOffAndRecovers() = runBlocking {
        val client = client()
        val token = signed(client)
        now.addAndGet(ttl + 10)
        issuerStatus = 503
        repeat(5) { assertEquals(401, get(client, tile(token, it))) }
        assertEquals(2, issued("/basemap-svc/styles/planet/light.json").size)
        assertEquals(1, errors.size)
        assertTrue(errors[0] is ServiceUnavailableError)
        // The delivery parameter is never dropped.
        assertTrue(requests.filter { it.path!!.contains(".mvt") }.all { it.path!!.contains("delivery=") })

        issuerStatus = 200
        now.addAndGet(DeliveryRenewal.MIN_BACKOFF + 1)
        assertEquals(200, get(client, tile(token)))
    }

    @Test
    fun failedEarlyRenewalKeepsUsingValidToken() = runBlocking {
        val client = client()
        val token = signed(client)
        now.addAndGet(ttl - 100)
        issuerStatus = 500
        assertEquals(200, get(client, tile(token)))
        assertEquals(listOf(token), sent())
    }

    @Test
    fun tokenForAnotherAccountIsRejected() {
        val client = client()
        val token = mapToken(now.get() - 5)
        customer = 31
        assertEquals(401, get(client, tile(token)))
        assertEquals(listOf(token), sent())
        assertEquals(1, errors.size)
    }

    @Test
    fun anonymousClientCannotRenewBoundTokens() {
        val client = client(null)
        val token = baseToken(now.get() - 5)
        assertEquals(401, get(client, tile(token)))
        assertEquals(1, requests.size)
    }

    @Test
    fun resumeRefreshesDueTokens() = runBlocking {
        val client = client()
        val token = signed(client)
        get(client, tile(token))
        client.renewal!!.refreshDue()
        assertEquals(1, issued("/basemap-svc/styles/planet/light.json").size)
        now.addAndGet(ttl * 2)
        client.renewal!!.refreshDue()
        assertEquals(2, issued("/basemap-svc/styles/planet/light.json").size)
        assertEquals(200, get(client, tile(token)))
        assertEquals(2, issued("/basemap-svc/styles/planet/light.json").size)
    }

    @Test
    fun shortLivedTokensDoNotLoop() = runBlocking {
        ttl = 120
        val client = client()
        val token = signed(client)
        repeat(5) { assertEquals(200, get(client, tile(token, it))) }
        assertEquals(1, issued("/basemap-svc/styles/planet/light.json").size)
    }

    @Test
    fun deviceClockSkewIsCorrected() = runBlocking {
        val client = client()
        client.renewal!!.followServerClock = true
        client.renewal!!.clock = { now.get() + 86_400 }
        dateHeader = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
            .format(java.time.Instant.ofEpochSecond(now.get()).atZone(java.time.ZoneOffset.UTC))
        val token = signed(client)
        assertEquals(200, get(client, tile(token)))
        assertEquals(1, issued("/basemap-svc/styles/planet/light.json").size)
    }

    @Test
    fun foreignOriginsAreLeftAlone() {
        MockWebServer().use { other ->
            other.start(InetAddress.getByName("127.0.0.1"), 0)
            other.enqueue(MockResponse().setResponseCode(401))
            val token = mapToken(now.get() - 5)
            assertEquals(401, get(client(), "http://127.0.0.1:${other.port}/a?delivery=$token"))
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun credentialsAreRedacted() = runBlocking {
        val token = baseToken()
        Redaction.register("custom-secret-1")
        for (text in listOf(
            "This request was cancelled (https://h/a?delivery=$token). done",
            "https://h/a?b=1&amp;delivery=$token",
            "token $token expired",
            "https://h/a?key=sct_abcdef",
            "Authorization: Bearer abc.def",
            "custom-secret-1 leaked",
            "next=%2Fa%3Fdelivery%3Dopaque",
        )) {
            val clean = Redaction.redact(text)
            assertTrue(clean, clean.contains(Redaction.MASK))
            for (secret in listOf(token, "sct_abcdef", "abc.def", "custom-secret-1", "opaque")) assertFalse(clean, clean.contains(secret))
        }
        assertEquals("https://h/a?zoom=3", Redaction.redact("https://h/a?zoom=3"))
        val error = runCatching { client().getJson("/api/v1/echo") }.exceptionOrNull() as TileDriveError
        assertFalse(error.message!!.contains("hmd1"))
        assertFalse(error.detail.toString().contains(KEY))
    }

    private companion object {
        const val KEY = "sct_renewal"
    }
}
