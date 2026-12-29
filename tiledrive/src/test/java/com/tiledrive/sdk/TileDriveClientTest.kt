package com.tiledrive.sdk

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TileDriveClientTest {
    @Test
    fun geocodingUsesBasemapOriginAndBearerToken() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"features":[]}""").addHeader("Content-Type", "application/json"))
            val origin = server.url("/").toString().trimEnd('/')
            val client = TileDriveClient(TileDriveConfig(url = origin, apiKey = "sct_example"))
            client.location.geocode("Luxembourg")
            val recorded = server.takeRequest()
            assertEquals("Bearer sct_example", recorded.getHeader("Authorization"))
            assertTrue(recorded.path!!.startsWith("/basemap-svc/api/geocoding/search?"))
            assertTrue(recorded.path!!.contains("q=Luxembourg"))
            assertFalse(recorded.path!!.contains("sct_example"))
        }
    }

    @Test
    fun publishedStyleOmitsToken() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"version":8}""").addHeader("Content-Type", "application/json"))
            val origin = server.url("/").toString().trimEnd('/')
            val client = TileDriveClient(TileDriveConfig(url = origin, apiKey = "sct_example"))
            val style = client.publishedMapStyle(7)
            val recorded = server.takeRequest()
            assertEquals(8, style.getInt("version"))
            assertEquals("/maps/7/style.json", recorded.path)
            assertTrue(recorded.getHeader("Authorization").isNullOrBlank())
        }
    }

    @Test
    fun tileRequestsDropCacheValidators() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("tile").setResponseCode(200))
            val origin = server.url("/").toString().trimEnd('/')
            val client = TileDriveClient(TileDriveConfig(url = origin))
            val request = okhttp3.Request.Builder()
                .url("$origin/basemap-svc/tiles/luxembourg/12/2117/1396.mvt")
                .header("If-None-Match", "\"abc\"")
                .header("If-Modified-Since", "Wed, 21 Oct 2015 07:28:00 GMT")
                .build()
            client.http.newCall(request).execute().close()
            val recorded = server.takeRequest()
            assertTrue(recorded.getHeader("If-None-Match").isNullOrBlank())
            assertTrue(recorded.getHeader("If-Modified-Since").isNullOrBlank())
        }
    }

    @Test
    fun locationErrorUsesBasemapErrorField() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(503)
                    .setBody("""{"error":"Isochrones is disabled","code":"disabled"}""")
                    .addHeader("Content-Type", "application/json"),
            )
            val origin = server.url("/").toString().trimEnd('/')
            val client = TileDriveClient(TileDriveConfig(url = origin, apiKey = "sct_example"))
            try {
                client.location.isochrones(JSONObject().put("mode", "driving"))
                throw AssertionError("expected unavailable")
            } catch (error: ServiceUnavailableError) {
                assertTrue(error.message!!.contains("Isochrones is disabled"))
            }
        }
    }
}
