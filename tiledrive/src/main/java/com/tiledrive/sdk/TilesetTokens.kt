package com.tiledrive.sdk

import okhttp3.HttpUrl
import java.util.concurrent.ConcurrentHashMap

/**
 * Access tokens of private tilesets, one per tileset.
 *
 * A token belongs only to the delivery routes of its own tileset. The caller
 * decides whether the request is on the trusted origin.
 */
internal class TilesetTokens(basePath: String) {
    private val base = basePath.trimEnd('/')
    private val tokens = ConcurrentHashMap<String, String>()

    val isEmpty: Boolean get() = tokens.isEmpty()

    fun set(tilesetId: String, token: String) {
        require(ID.matches(tilesetId)) { "A private tileset ID must be a number" }
        // The message must not repeat the token.
        require(token.isNotEmpty() && token.all { it in '!'..'~' }) { "Tileset token is empty or contains invalid characters" }
        Redaction.register(token)
        tokens[tilesetId] = token
    }

    fun remove(tilesetId: String) {
        tokens.remove(tilesetId)
    }

    fun has(tilesetId: String): Boolean = tokens.containsKey(tilesetId)

    /** The token for [url], or null when the request must not carry one. */
    fun tokenFor(url: HttpUrl): String? {
        if (tokens.isEmpty()) return null
        // Signed delivery URLs, such as those of public maps, authorize themselves.
        if (url.queryParameter(DeliveryRenewal.PARAM) != null) return null
        return tileset(url.encodedPath)?.let { tokens[it] }
    }

    /** The tileset whose delivery route is [path]. */
    fun tileset(path: String): String? {
        if (!path.startsWith(base)) return null
        val relative = path.substring(base.length)
        // An encoded separator could lead outside the route on the server.
        if (relative.contains("%2f", ignoreCase = true) || relative.contains("%5c", ignoreCase = true) ||
            relative.contains("%2e", ignoreCase = true)
        ) {
            return null
        }
        return ROUTE.find(relative)?.groupValues?.get(1)
    }

    override fun toString(): String = "TilesetTokens(${tokens.size})"

    companion object {
        const val HEADER = "X-Spatial-Token"
        private val ID = Regex("[0-9]{1,18}")
        private val ROUTE = Regex("^/(?:tiles/services|raster/s|tiles/ogc/collections)/([0-9]{1,18})(?:[/.]|$)")
    }
}
