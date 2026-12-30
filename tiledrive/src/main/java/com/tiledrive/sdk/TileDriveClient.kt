package com.tiledrive.sdk

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Client for the TileDrive REST and Location APIs.
 *
 * The default HTTP client sends [TileDriveConfig.apiKey] only to the origin
 * (scheme, host, and port) of [TileDriveConfig.url] and renews signed delivery
 * URLs before they expire.
 *
 * A supplied [httpClient] is used unchanged and is responsible for its own
 * authentication and renewal. The SDK then neither attaches the API token nor
 * renews signed delivery URLs, so tiles on TileDrive Cloud stop loading when
 * those URLs expire. Omit [httpClient] to use automatic renewal.
 */
class TileDriveClient(
    val config: TileDriveConfig,
    httpClient: OkHttpClient? = null,
) {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val auth: OriginScopedAuth? =
        if (httpClient == null) OriginScopedAuth(config.origin, config.apiKey, config.basemapOrigin) else null

    val http: OkHttpClient = httpClient ?: defaultHttpClient(config, auth!!)

    init {
        auth?.renewalClient = http
        Redaction.register(config.apiKey)
    }

    internal val renewal: DeliveryRenewal? get() = auth?.renewal

    internal fun observeTraffic(observer: (okhttp3.HttpUrl, Int) -> Unit) {
        auth?.observer = observer
    }

    /** HTTP client for MapLibre. It reports failed requests and marks private responses. */
    internal val mapHttp: OkHttpClient by lazy {
        http.newBuilder().apply { interceptors().add(0, mapTraffic.interceptor) }.build()
    }

    internal val mapTraffic = MapTraffic(::isPrivate)

    /** Loads tiles on the TileDrive origin for MapLibre. A supplied client is left alone. */
    internal val tileLoader: TileLoader? = auth?.let { scoped ->
        TileLoader(
            mapHttp,
            scoped::isTrusted,
            { failure ->
                SdkLog.warn("TileDriveMap", failure.message("Tile"))
                mapTraffic.publish(failure)
            },
            { MapNetwork.receiver() },
        )
    }

    /**
     * Largest tile, in decompressed bytes, that maps using this client accept
     * from the TileDrive origin. The default, 0, sets no fixed limit.
     *
     * Without a limit, the SDK loads every tile completely. It keeps one copy of
     * each tile in memory and decompresses large tiles one at a time. A tile
     * over this limit, or one that does not fit in memory, is not drawn and is
     * reported to [TileDriveMap.onTileError] and to Logcat. The SDK never
     * removes features or attributes from a tile.
     *
     * @throws IllegalArgumentException if the value is negative.
     */
    var maxTileBytes: Long
        get() = tileLoader?.limit ?: 0
        set(value) {
            require(value >= 0) { "maxTileBytes cannot be negative" }
            tileLoader?.limit = value
        }

    internal val hasApiKey: Boolean get() = !config.apiKey.isNullOrBlank()

    /**
     * Sets the access token of the private tileset [tilesetId]. TileDrive shows
     * this token once, as `access_token`, when a private tileset is published or
     * its token is rotated. It is separate from [TileDriveConfig.apiKey] and
     * works without one.
     *
     * The token is sent in the `X-Spatial-Token` header, only to the tile,
     * raster, and OGC routes of this tileset on the origin (scheme, host, and
     * port) of [TileDriveConfig.url]. It is never sent to another host, through
     * a cross-origin redirect, or with a signed delivery URL. The SDK holds the
     * token in memory only. MapLibre may keep private tiles in its disk cache,
     * and the SDK makes it check with the server before it reuses them.
     *
     * Call this before loading the tileset. Calling it again replaces the token
     * for later requests.
     *
     * @throws IllegalArgumentException if [tilesetId] is not a number or [token]
     *   is empty or contains characters that a header cannot carry.
     * @throws IllegalStateException if this client uses a supplied `httpClient`.
     */
    fun setTilesetToken(tilesetId: Any, token: String) {
        val scoped = checkNotNull(auth) { "Tileset tokens need the default HTTP client. Omit httpClient." }
        scoped.tilesetTokens.set(tilesetId.toString(), token)
    }

    /** Stops sending the access token of [tilesetId]. Tiles already drawn stay until the style reloads. */
    fun removeTilesetToken(tilesetId: Any) {
        auth?.tilesetTokens?.remove(tilesetId.toString())
    }

    internal fun hasTilesetToken(tilesetId: Any): Boolean = auth?.tilesetTokens?.has(tilesetId.toString()) == true

    internal fun isPrivate(url: okhttp3.HttpUrl): Boolean = auth?.isPrivate(url) == true

    internal fun isTrusted(url: okhttp3.HttpUrl): Boolean = auth?.isTrusted(url) == true

    /** Reads a JSON document by absolute URL. */
    internal suspend fun document(url: String): JSONObject = requestJson("GET", url)

    /** Removes the API token from a URL before it is given to MapLibre. */
    internal fun withoutToken(url: String): String = auth?.withoutToken(url) ?: url

    private fun failure(status: Int, text: String): TileDriveError =
        errorFor(status, Redaction.redact(auth?.embedded?.redact(text) ?: text))

    val location = LocationApi(this)

    fun styleUrl(archive: String, style: String): String =
        "${config.basemapOrigin}/styles/$archive/$style.json"

    fun tileJsonUrl(archive: String): String =
        "${config.basemapOrigin}/tiles/$archive.json"

    fun publishedMapStyleUrl(mapId: Any): String =
        "${config.origin}/maps/$mapId/style.json"

    fun tilesetStyleUrl(tilesetId: Any): String =
        "${config.origin}/tiles/services/$tilesetId/style.json"

    fun tilesetTileJsonUrl(tilesetId: Any): String =
        "${config.origin}/tiles/services/$tilesetId/tiles.json"

    fun renderedTileUrl(archive: String, style: String, format: String = "png"): String =
        "${config.basemapOrigin}/tiles/rendered/$archive/$style/{z}/{x}/{y}.$format"

    suspend fun account(): JSONObject = getJson("/api/v1/account")

    suspend fun maps(): JSONObject = getJson("/api/v1/maps")

    suspend fun map(id: Int): JSONObject = getJson("/api/v1/maps/$id")

    suspend fun publishedMap(id: Any): JSONObject =
        requestJson("GET", "${config.origin}/api/public/view/maps/$id", auth = false)

    suspend fun publishedMapStyle(id: Any): JSONObject =
        requestJson("GET", publishedMapStyleUrl(id), auth = false)

    suspend fun tilesets(): JSONObject = getJson("/api/v1/tilesets")

    suspend fun tileset(id: Int): JSONObject = getJson("/api/v1/tilesets/$id")

    /**
     * TileJSON of a tileset. For a private tileset with an access token from
     * [setTilesetToken], this also works without an API token.
     */
    suspend fun tilesetTileJson(id: Int): JSONObject =
        tilesetDocument(id, "tilejson") { TilesetResolver(this).privateTileJson(id.toString()) }

    /**
     * MapLibre style of a tileset. For a private tileset with an access token
     * from [setTilesetToken], this also works without an API token.
     */
    suspend fun tilesetStyleJson(id: Int): JSONObject =
        tilesetDocument(id, "style.json") { document(tilesetStyleUrl(id)) }

    private suspend fun tilesetDocument(id: Int, name: String, fallback: suspend () -> JSONObject): JSONObject {
        val path = "/api/v1/tilesets/$id/$name"
        if (!hasTilesetToken(id)) return getJson(path)
        if (!hasApiKey) return fallback()
        return try {
            getJson(path)
        } catch (error: TileDriveError) {
            if (error.status !in setOf(401, 403, 404)) throw error
            fallback()
        }
    }

    suspend fun hostedStyle(archive: String, style: String): JSONObject =
        requestJson("GET", styleUrl(archive, style))

    suspend fun getJson(path: String, query: Map<String, Any?> = emptyMap()): JSONObject =
        requestJson("GET", config.origin + path, query)

    suspend fun postJson(path: String, body: JSONObject): JSONObject =
        requestJson("POST", config.origin + path, body = body)

    suspend fun locationJson(
        method: String,
        path: String,
        query: Map<String, Any?> = emptyMap(),
        body: JSONObject? = null,
    ): JSONObject = requestJson(method, config.basemapOrigin + path, query, body)

    suspend fun locationBytes(
        method: String,
        path: String,
        query: Map<String, Any?> = emptyMap(),
        body: JSONObject? = null,
    ): ByteArray = requestBytes(method, config.basemapOrigin + path, query, body)

    private suspend fun requestJson(
        method: String,
        url: String,
        query: Map<String, Any?> = emptyMap(),
        body: JSONObject? = null,
        auth: Boolean = true,
    ): JSONObject {
        val text = requestText(method, url, query, body, auth)
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    private suspend fun requestBytes(
        method: String,
        url: String,
        query: Map<String, Any?> = emptyMap(),
        body: JSONObject? = null,
    ): ByteArray = withContext(Dispatchers.IO) {
        val response = execute(method, url, query, body, auth = true)
        response.use {
            val bytes = it.body?.bytes() ?: ByteArray(0)
            if (!it.isSuccessful) {
                throw failure(it.code, bytes.decodeToString())
            }
            bytes
        }
    }

    private suspend fun requestText(
        method: String,
        url: String,
        query: Map<String, Any?>,
        body: JSONObject?,
        auth: Boolean,
    ): String = withContext(Dispatchers.IO) {
        val response = execute(method, url, query, body, auth)
        response.use {
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) throw failure(it.code, text)
            text
        }
    }

    private fun execute(
        method: String,
        url: String,
        query: Map<String, Any?>,
        body: JSONObject?,
        auth: Boolean,
    ): okhttp3.Response {
        val httpUrl = url.toHttpUrl().newBuilder().apply {
            query.forEach { (key, value) ->
                if (value != null) addQueryParameter(key, value.toString())
            }
        }.build()
        val builder = Request.Builder().url(httpUrl).header("Accept", "application/json")
        if (!auth) {
            // Public published-map reads must not send the management token.
            builder.tag(SkipAuth::class.java, SkipAuth)
        }
        val requestBody = body?.toString()?.toRequestBody(jsonType)
        when (method) {
            "GET" -> builder.get()
            "POST" -> builder.post(requestBody ?: ByteArray(0).toRequestBody(jsonType))
            else -> builder.method(method, requestBody)
        }
        return http.newCall(builder.build()).execute()
    }

    companion object {
        private fun defaultHttpClient(config: TileDriveConfig, auth: OriginScopedAuth): OkHttpClient {
            return OkHttpClient.Builder()
                .callTimeout(config.timeoutMs, TimeUnit.MILLISECONDS)
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(config.timeoutMs, TimeUnit.MILLISECONDS)
                .addInterceptor(auth.applicationInterceptor)
                .addNetworkInterceptor(auth.networkInterceptor)
                .build()
        }

        fun errorFor(status: Int, text: String): TileDriveError {
            val parsed = runCatching { JSONObject(text) }.getOrNull()
            val detail = parsed?.optString("detail")?.takeIf { it.isNotBlank() }
                ?: parsed?.optString("error")?.takeIf { it.isNotBlank() }
                ?: parsed?.optString("message")?.takeIf { it.isNotBlank() }
            val message = detail ?: "HTTP $status"
            return when (status) {
                401 -> AuthenticationError(message, status, detail)
                403 -> PermissionError(message, status, detail)
                404 -> NotFoundError(message, status, detail)
                429 -> RateLimitError(message, status, detail)
                503 -> ServiceUnavailableError(message, status, detail)
                else -> TileDriveError(message, status, detail)
            }
        }
    }
}

class LocationApi(private val client: TileDriveClient) {
    suspend fun status(): JSONObject = client.locationJson("GET", "/api/location/status")

    suspend fun geocode(q: String, options: Map<String, Any?> = emptyMap()): JSONObject =
        client.locationJson("GET", "/api/geocoding/search", options + ("q" to q))

    suspend fun autocomplete(q: String, options: Map<String, Any?> = emptyMap()): JSONObject =
        client.locationJson("GET", "/api/geocoding/autocomplete", options + ("q" to q))

    suspend fun reverse(lat: Double, lon: Double, options: Map<String, Any?> = emptyMap()): JSONObject =
        client.locationJson("GET", "/api/geocoding/reverse", options + mapOf("lat" to lat, "lon" to lon))

    suspend fun geocodeBatch(queries: JSONArray): JSONObject =
        client.locationJson("POST", "/api/geocoding/batch", body = JSONObject().put("queries", queries))

    suspend fun directions(body: JSONObject): JSONObject =
        client.locationJson("POST", "/api/routing/directions", body = body)

    suspend fun match(body: JSONObject): JSONObject =
        client.locationJson("POST", "/api/routing/match", body = body)

    suspend fun isochrones(body: JSONObject): JSONObject =
        client.locationJson("POST", "/api/isochrones", body = body)

    suspend fun matrix(body: JSONObject): JSONObject =
        client.locationJson("POST", "/api/matrix", body = body)

    suspend fun optimize(body: JSONObject): JSONObject =
        client.locationJson("POST", "/api/optimize", body = body)

    suspend fun elevation(lat: Double, lon: Double, dataset: String? = null): JSONObject =
        client.locationJson("GET", "/api/elevation/point", mapOf("lat" to lat, "lon" to lon, "dataset" to dataset))

    suspend fun elevationBatch(body: JSONObject): JSONObject =
        client.locationJson("POST", "/api/elevation/batch", body = body)

    suspend fun elevationProfile(body: JSONObject): JSONObject =
        client.locationJson("POST", "/api/elevation/profile", body = body)

    suspend fun elevationDatasets(): JSONObject =
        client.locationJson("GET", "/api/elevation/datasets")

    suspend fun geolocate(address: String? = null): JSONObject {
        val path = if (address.isNullOrBlank()) "/api/geolocation/ip" else "/api/geolocation/ip/$address"
        return client.locationJson("GET", path)
    }

    suspend fun searchCrs(q: String): JSONObject =
        client.locationJson("GET", "/api/coordinates/search", mapOf("q" to q))

    suspend fun crs(code: String): JSONObject =
        client.locationJson("GET", "/api/coordinates/crs/$code")

    suspend fun coordinateOperations(sourceCrs: String, targetCrs: String): JSONObject =
        client.locationJson(
            "GET",
            "/api/coordinates/operations",
            mapOf("source_crs" to sourceCrs, "target_crs" to targetCrs),
        )

    suspend fun transform(body: JSONObject): JSONObject =
        client.locationJson("POST", "/api/coordinates/transform", body = body)

    suspend fun transformBatch(body: JSONObject): JSONObject =
        client.locationJson("POST", "/api/coordinates/batch", body = body)

    suspend fun staticMap(archive: String, style: String, query: Map<String, Any?>): ByteArray =
        client.locationBytes("GET", "/api/static-maps/$archive/$style", query)

    suspend fun staticMap(archive: String, style: String, body: JSONObject): ByteArray =
        client.locationBytes("POST", "/api/static-maps/$archive/$style", body = body)

    suspend fun renderedTileJson(archive: String, style: String): JSONObject =
        client.locationJson("GET", "/tiles/rendered/$archive/$style.json")
}
