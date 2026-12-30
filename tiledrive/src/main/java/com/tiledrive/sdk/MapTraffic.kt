package com.tiledrive.sdk

import okhttp3.HttpUrl
import okhttp3.Interceptor
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** A map request that failed. [url] has credentials removed. */
internal class MapFailure(val request: HttpUrl, val status: Int?, val reason: String?) {
    val url: String get() = Redaction.redact(request.toString())
    val tile: TileCoordinates? = TileCoordinates.parse(request.encodedPath)

    fun message(what: String): String {
        val cause = if (status != null) "HTTP $status" else reason ?: "network error"
        return "$what failed to load ($cause): $url"
    }
}

internal data class TileCoordinates(val z: Int, val x: Int, val y: Int) {
    companion object {
        private val PATTERN = Regex("""/(\d{1,2})/(\d{1,8})/(\d{1,8})(?:@\d+x)?(?:\.[A-Za-z0-9]+)?$""")

        fun parse(path: String): TileCoordinates? {
            val match = PATTERN.find(path) ?: return null
            val (z, x, y) = match.destructured
            return TileCoordinates(z.toInt(), x.toInt(), y.toInt())
        }
    }
}

/** Observes the requests MapLibre makes through one client. */
internal class MapTraffic(private val isPrivate: (HttpUrl) -> Boolean = { false }) {
    private val listeners = CopyOnWriteArrayList<(MapFailure) -> Unit>()

    fun add(listener: (MapFailure) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun remove(listener: (MapFailure) -> Unit) {
        listeners.remove(listener)
    }

    val interceptor = Interceptor { chain ->
        val request = chain.request()
        val response = try {
            chain.proceed(request)
        } catch (error: IOException) {
            if (!chain.call().isCanceled()) publish(MapFailure(request.url, null, error.javaClass.simpleName))
            throw error
        }
        if (response.code >= 400 && !chain.call().isCanceled()) publish(MapFailure(request.url, response.code, null))
        if (response.isSuccessful && isPrivate(request.url)) {
            // MapLibre ignores no-store and keeps every response in its disk cache.
            // must-revalidate makes it ask the server again before reusing a copy.
            response.newBuilder().header("Cache-Control", "private, no-store, must-revalidate").removeHeader("Expires").build()
        } else {
            response
        }
    }

    fun publish(failure: MapFailure) {
        for (listener in listeners) runCatching { listener(failure) }
    }
}
