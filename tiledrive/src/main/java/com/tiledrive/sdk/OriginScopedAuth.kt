package com.tiledrive.sdk

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Marks a request that must never carry the API token. */
internal object SkipAuth

/**
 * Attaches the API token only to requests for the configured TileDrive origin.
 *
 * The application interceptor opens a per-call scope when the original request
 * targets that origin. The network interceptor then decides on every hop. Once a
 * redirect leaves the origin, the scope is revoked for the rest of the chain,
 * even if a later hop returns to the original origin.
 */
internal class OriginScopedAuth(origin: String, apiKey: String?) {
    private val trusted: HttpUrl? = origin.toHttpUrlOrNull()
    private val token: String? = apiKey?.takeIf { it.isNotBlank() }
    private val header: String? = token?.let { "Bearer $it" }
    val embedded: EmbeddedToken? =
        if (token != null && trusted != null) EmbeddedToken(token, trusted.encodedPath) else null

    private class Scope(val forceKey: Boolean) {
        @Volatile var revoked = false
        @Volatile var keyed = false
    }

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
        val builder = original.newBuilder()
        // MapLibre Native sends validators. TileDrive replies 304 with an empty
        // body, and this client has no HTTP cache, so tiles would not draw.
        builder.removeHeader("If-None-Match")
        builder.removeHeader("If-Modified-Since")
        if (embedded == null || !isEligible(original)) {
            chain.proceed(builder.build())
        } else {
            val url = original.url.toString()
            val clean = embedded.strip(url)
            if (clean != url) builder.url(clean)
            var scope = Scope(forceKey = false)
            var response = chain.proceed(builder.tag(Scope::class.java, scope).build())

            val tileset = embedded.tileset(original.url.encodedPath)
            val retryable = original.method == "GET" || original.method == "HEAD"
            if (tileset != null && retryable && !scope.keyed && !scope.revoked &&
                (response.code == 401 || response.code == 404) && !hasCredential(original.url)
            ) {
                // Community tilesets on TileDrive Cloud accept the token only in the query.
                response.close()
                scope = Scope(forceKey = true)
                response = chain.proceed(builder.tag(Scope::class.java, scope).build())
                if (response.isSuccessful) embedded.remember(tileset)
            }
            if (scope.revoked) response else withoutEmbeddedToken(response, embedded)
        }
    }

    val networkInterceptor = Interceptor { chain ->
        val request = chain.request()
        val scope = request.tag(Scope::class.java)
        if (scope != null && !isTrusted(request.url)) scope.revoked = true
        if (scope != null && !scope.revoked && header != null && token != null) {
            val builder = request.newBuilder().header(AUTHORIZATION, header)
            val tileset = embedded?.tileset(request.url.encodedPath)
            if (tileset != null && (scope.forceKey || embedded.needsKey(tileset)) && !hasCredential(request.url)) {
                scope.keyed = true
                builder.url(request.url.newBuilder().addQueryParameter("key", token).build())
                // The keyed URL stays on the wire and is not exposed to callers.
                chain.proceed(builder.build()).newBuilder().request(request).build()
            } else {
                chain.proceed(builder.build())
            }
        } else {
            chain.proceed(request)
        }
    }

    private fun hasCredential(url: HttpUrl): Boolean =
        url.queryParameter("key") != null || url.queryParameter("delivery") != null

    private fun withoutEmbeddedToken(response: Response, embedded: EmbeddedToken): Response {
        val body = response.body ?: return response
        if (response.request.method == "HEAD" || response.code == 204 || response.code == 206) return response
        val type = body.contentType()
        val isJson = type?.subtype?.contains("json", ignoreCase = true) == true ||
            response.request.url.encodedPath.endsWith(".json")
        if (!isJson) return response
        val bytes = body.bytes()
        val clean = embedded.strip(bytes)
        val builder = response.newBuilder().body((clean ?: bytes).toResponseBody(type))
        if (clean != null) builder.header("Content-Length", clean.size.toString())
        return builder.build()
    }

    private fun isEligible(request: Request): Boolean =
        request.tag(SkipAuth::class.java) == null &&
            request.header(AUTHORIZATION) == null &&
            isTrusted(request.url)

    private companion object {
        const val AUTHORIZATION = "Authorization"
    }
}
