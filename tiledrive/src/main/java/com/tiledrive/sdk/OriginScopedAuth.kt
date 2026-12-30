package com.tiledrive.sdk

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Marks a request that must never carry the API token. */
internal object SkipAuth

/** Marks a request made to obtain a new delivery token. */
internal object RenewalRequest

/**
 * Attaches the API token only to requests for the configured TileDrive origin.
 *
 * The application interceptor opens a per-call scope when the original request
 * targets that origin. The network interceptor then decides on every hop. Once a
 * redirect leaves the origin, the scope is revoked for the rest of the chain,
 * even if a later hop returns to the original origin.
 */
internal class OriginScopedAuth(origin: String, apiKey: String?, basemapOrigin: String = "$origin/basemap-svc") {
    private val trusted: HttpUrl? = origin.toHttpUrlOrNull()
    private val token: String? = apiKey?.takeIf { it.isNotBlank() }
    private val header: String? = token?.let { "Bearer $it" }
    val embedded: EmbeddedToken? =
        if (token != null && trusted != null) EmbeddedToken(token, trusted.encodedPath) else null

    /** Access tokens of private tilesets. They follow the same origin rules as the API token. */
    val tilesetTokens = TilesetTokens(trusted?.encodedPath.orEmpty())

    /** Client used for renewal. It runs requests on the calling thread, outside the dispatcher. */
    @Volatile var renewalClient: OkHttpClient? = null

    val renewal = DeliveryRenewal(origin, basemapOrigin, embedded != null, ::fetchIssuer)

    /** Test hook that sees each request as sent, after renewal. */
    @Volatile var observer: ((HttpUrl, Int) -> Unit)? = null

    init {
        Redaction.register(token)
    }

    private fun fetchIssuer(url: HttpUrl, authenticate: Boolean): DeliveryRenewal.Issued {
        val client = renewalClient ?: return DeliveryRenewal.Issued(0, "", null)
        val builder = Request.Builder().url(url).header("Accept", "application/json")
            .tag(RenewalRequest::class.java, RenewalRequest)
        if (!authenticate) builder.tag(SkipAuth::class.java, SkipAuth)
        return client.newCall(builder.build()).execute().use { response ->
            val body = if (response.isSuccessful && isTrusted(response.request.url)) response.body?.string().orEmpty() else ""
            DeliveryRenewal.Issued(response.code, body, response.headers.getDate("Date")?.let { it.time / 1000 })
        }
    }

    private class Scope(val forceKey: Boolean, val bearer: Boolean = true) {
        @Volatile var revoked = false
        @Volatile var keyed = false
        @Volatile var usedTilesetToken = false
    }

    /** True when [url] is a delivery route of a tileset that has an access token. */
    fun isPrivate(url: HttpUrl): Boolean = isTrusted(url) && tilesetTokens.tokenFor(url) != null

    fun isTrusted(url: HttpUrl): Boolean =
        trusted != null &&
            url.scheme == trusted.scheme &&
            url.host == trusted.host &&
            url.port == trusted.port

    /** Removes the token from a URL on the trusted origin before MapLibre sees it. */
    fun withoutToken(url: String): String {
        val embedded = embedded ?: return url
        if (!embedded.contains(url)) return url
        val parsed = url.toHttpUrlOrNull() ?: return url
        return if (isTrusted(parsed)) embedded.strip(url) else url
    }

    val applicationInterceptor = Interceptor { chain ->
        val original = chain.request()
        // MapLibre Native sends validators. TileDrive replies 304 with an empty
        // body, and this client has no HTTP cache, so tiles would not draw.
        val request = original.newBuilder().removeHeader("If-None-Match").removeHeader("If-Modified-Since").build()
        val delivery = if (request.header(AUTHORIZATION) == null && request.tag(RenewalRequest::class.java) == null) {
            renewal.tokenIn(request.url)
        } else {
            null
        }
        if (delivery == null) {
            proceed(chain, request)
        } else {
            proceedSigned(chain, request, delivery)
        }
    }

    /**
     * Sends a signed request with the newest delivery token for the same grant.
     * The parameter is never removed, so usage stays with the account it names.
     */
    private fun proceedSigned(chain: Interceptor.Chain, request: Request, presented: DeliveryToken): Response {
        fun signed(token: DeliveryToken): Request =
            if (token.value == presented.value) request
            else request.newBuilder().url(DeliveryRenewal.withToken(request.url, token)).build()

        val sent = renewal.current(presented, request.url)
        var response = proceed(chain, signed(sent))
        val retryable = request.method == "GET" || request.method == "HEAD"
        if (response.code == 401 && retryable && isTrusted(response.request.url) && !chain.call().isCanceled()) {
            val fresh = renewal.replacement(sent, request.url)
            if (fresh != null && fresh.value != sent.value) {
                response.close()
                response = proceed(chain, signed(fresh))
            }
        }
        // Callers keep seeing the URL they asked for.
        return if (response.request.url == request.url || !isTrusted(response.request.url)) response
        else response.newBuilder().request(response.request.newBuilder().url(request.url).build()).build()
    }

    private fun proceed(chain: Interceptor.Chain, original: Request): Response {
        val response = send(chain, original)
        observer?.invoke(original.url, response.code)
        return response
    }

    private fun send(chain: Interceptor.Chain, original: Request): Response {
        val builder = original.newBuilder()
        if (embedded == null || !isEligible(original)) {
            val eligible = isEligible(original) && !tilesetTokens.isEmpty
            val scope = if (eligible) Scope(forceKey = false, bearer = false) else null
            val response = chain.proceed(if (scope == null) original else builder.tag(Scope::class.java, scope).build())
            return if (isTrusted(original.url) && isTrusted(response.request.url) && original.header(AUTHORIZATION) == null) {
                inspect(response, original, null)
            } else {
                response
            }
        }
        val url = original.url.toString()
        val clean = embedded.strip(url)
        if (clean != url) builder.url(clean)
        var scope = Scope(forceKey = false)
        var response = chain.proceed(builder.tag(Scope::class.java, scope).build())

        val tileset = embedded.tileset(original.url.encodedPath)
        val retryable = original.method == "GET" || original.method == "HEAD"
        // A private tileset answers 404 to a wrong access token, and the API token would not help.
        // HTTP 401 comes from Community tilesets, which do accept the API token.
        val refused = response.code == 401 || (response.code == 404 && !scope.usedTilesetToken)
        if (tileset != null && retryable && !scope.keyed && !scope.revoked && refused && !hasCredential(original.url)) {
            // Community tilesets on TileDrive Cloud accept the token only in the query.
            response.close()
            scope = Scope(forceKey = true)
            response = chain.proceed(builder.tag(Scope::class.java, scope).build())
            if (response.isSuccessful) embedded.remember(tileset)
        }
        return if (scope.revoked) response else inspect(response, original, embedded)
    }

    val networkInterceptor = Interceptor { chain ->
        var request = chain.request()
        val scope = request.tag(Scope::class.java)
        if (scope != null && !isTrusted(request.url)) scope.revoked = true
        val supplied = request.header(TilesetTokens.HEADER) != null
        if (supplied && !isTrusted(request.url)) {
            // OkHttp forwards custom headers across redirects.
            request = request.newBuilder().removeHeader(TilesetTokens.HEADER).build()
        }
        val tilesetToken = if (scope != null && !scope.revoked && !supplied) tilesetTokens.tokenFor(request.url) else null
        if (tilesetToken == null) {
            authorize(chain, request, scope)
        } else {
            scope!!.usedTilesetToken = true
            val signed = request.newBuilder().header(TilesetTokens.HEADER, tilesetToken).build()
            val response = authorize(chain, signed, scope)
            // The access token stays on the wire and is not exposed to callers.
            response.newBuilder().request(response.request.newBuilder().removeHeader(TilesetTokens.HEADER).build()).build()
        }
    }

    private fun authorize(chain: Interceptor.Chain, request: Request, scope: Scope?): Response {
        if (scope != null && scope.bearer && !scope.revoked && header != null && token != null) {
            val builder = request.newBuilder().header(AUTHORIZATION, header)
            val tileset = embedded?.tileset(request.url.encodedPath)
            if (tileset != null && (scope.forceKey || embedded.needsKey(tileset)) && !hasCredential(request.url)) {
                scope.keyed = true
                builder.url(request.url.newBuilder().addQueryParameter("key", token).build())
                // The keyed URL stays on the wire and is not exposed to callers.
                return chain.proceed(builder.build()).newBuilder().request(request).build()
            }
            return chain.proceed(builder.build())
        }
        return chain.proceed(request)
    }

    private fun hasCredential(url: HttpUrl): Boolean =
        url.queryParameter("key") != null || url.queryParameter("delivery") != null

    /** Learns delivery tokens from a JSON document and removes the embedded API token. */
    private fun inspect(response: Response, original: Request, embedded: EmbeddedToken?): Response {
        val body = response.body ?: return response
        if (response.request.method == "HEAD" || response.code == 204 || response.code == 206) return response
        val type = body.contentType()
        val isJson = type?.subtype?.contains("json", ignoreCase = true) == true ||
            response.request.url.encodedPath.endsWith(".json")
        // TileLoader asks for compressed tiles and decompresses them itself.
        if (!isJson) return response
        if (original.header("Accept-Encoding") != null && "gzip".equals(response.header("Content-Encoding"), true)) return response
        val learn = response.isSuccessful && original.tag(RenewalRequest::class.java) == null
        if (embedded == null && !learn) return response
        val bytes = body.bytes()
        if (learn && containsMarker(bytes)) {
            val issuer = original.url.takeIf { original.method == "GET" && it.queryParameter(DeliveryRenewal.PARAM) == null }
                ?.let { (embedded?.strip(it.toString()) ?: it.toString()).toHttpUrlOrNull() }
            renewal.observe(String(bytes, Charsets.ISO_8859_1), issuer, response.headers.getDate("Date")?.let { it.time / 1000 })
        }
        val clean = embedded?.strip(bytes)
        val builder = response.newBuilder().body((clean ?: bytes).toResponseBody(type))
        if (clean != null) builder.header("Content-Length", clean.size.toString())
        return builder.build()
    }

    private fun isEligible(request: Request): Boolean =
        request.tag(SkipAuth::class.java) == null &&
            request.header(AUTHORIZATION) == null &&
            isTrusted(request.url)

    private fun containsMarker(bytes: ByteArray): Boolean {
        val last = bytes.size - MARKER.size
        outer@ for (i in 0..last) {
            if (bytes[i] != MARKER[0]) continue
            for (j in 1 until MARKER.size) if (bytes[i + j] != MARKER[j]) continue@outer
            return true
        }
        return false
    }

    private companion object {
        const val AUTHORIZATION = "Authorization"
        val MARKER = "delivery=h".toByteArray(Charsets.US_ASCII)
    }
}
