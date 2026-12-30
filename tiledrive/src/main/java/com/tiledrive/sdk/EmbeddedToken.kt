package com.tiledrive.sdk

import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps the API token out of URLs that MapLibre and the application see.
 *
 * Some TileDrive servers copy the caller's token into the URLs of styles, TileJSON,
 * and tileset listings as a `key` query parameter. MapLibre writes such URLs to
 * Logcat and to its disk cache. The parameter is removed from documents, and
 * authentication travels with the request instead.
 */
internal class EmbeddedToken(token: String, basePath: String) {
    private val forms = listOf(token, URLEncoder.encode(token, "UTF-8")).distinct()
    private val byteForms = forms.map { String(it.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1) }.distinct()
    private val pattern = run {
        val pair = "[A-Za-z0-9_.~-]+=(?:${byteForms.joinToString("|") { Regex.escape(it) }})"
        Regex("\\?$pair(?:($AMP)|$END)|$AMP$pair(?:(?=$AMP)|$END)")
    }
    private val base = basePath.trimEnd('/')

    /** Tilesets whose delivery routes need the token in the query. */
    private val keyed = ConcurrentHashMap.newKeySet<String>()

    fun contains(text: String): Boolean = forms.any { text.contains(it) }

    fun redact(text: String): String = forms.fold(text) { out, form -> out.replace(form, "<redacted>") }

    /** Removes query parameters that carry the token from a URL or URL template. */
    fun strip(url: String): String {
        if (!contains(url)) return url
        val bytes = String(url.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
        val stripped = stripBytes(bytes) ?: return url
        return String(stripped.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
    }

    /** Removes query parameters that carry the token from a document. Returns null when unchanged. */
    fun strip(document: ByteArray): ByteArray? =
        stripBytes(String(document, Charsets.ISO_8859_1))?.toByteArray(Charsets.ISO_8859_1)

    private fun stripBytes(text: String): String? {
        if (byteForms.none { text.contains(it) }) return null
        var changed = false
        val out = pattern.replace(text) { match ->
            changed = true
            var start = match.range.first
            while (start > 0 && text[start - 1] !in URL_BOUNDARY) start--
            tilesetIn(text.substring(start, match.range.first))?.let { keyed.add(it) }
            if (match.groupValues[1].isNotEmpty()) "?" else ""
        }
        return if (changed) out else null
    }

    /**
     * The tileset served by [path] when that route may ignore the `Authorization`
     * header. TileDrive's web server drops the header on tile and raster routes.
     */
    fun tileset(path: String): String? {
        if (!path.startsWith(base)) return null
        return ROUTE.find(path.substring(base.length))?.groupValues?.get(1)
    }

    private fun tilesetIn(url: String): String? {
        val clean = url.replace("\\/", "/")
        val scheme = clean.indexOf("://")
        val path = if (scheme < 0) clean else clean.indexOf('/', scheme + 3).let { if (it < 0) "" else clean.substring(it) }
        return tileset(path.substringBefore('?'))
    }

    fun needsKey(tileset: String): Boolean = tileset in keyed

    fun remember(tileset: String) {
        keyed.add(tileset)
    }

    private companion object {
        const val AMP = "(?:&amp;|&|\\\\u0026)"
        const val END = "(?=\\z|[\"'#<>\\\\\\s])"
        const val URL_BOUNDARY = "\"'<> \t\r\n"
        val ROUTE = Regex("^/(?:tiles/services|raster/s|tiles/ogc/collections|view/tiles|api/public/view/tiles)/([0-9]+)(?:[/.]|$)")
    }
}
