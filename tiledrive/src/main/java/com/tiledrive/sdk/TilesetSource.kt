package com.tiledrive.sdk

import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.style.sources.TileSet

/** Reads optional JSON fields without turning JSON null into the text "null". */
internal object Json {
    fun text(json: JSONObject?, key: String): String? =
        (json?.opt(key) as? String)?.takeIf { it.isNotBlank() }

    fun number(json: JSONObject?, key: String): Double? =
        (json?.opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() }

    fun zoom(json: JSONObject?, key: String): Float? = number(json, key)?.takeIf { it in 0.0..30.0 }?.toFloat()

    fun numbers(array: JSONArray?, count: Int): List<Double>? {
        if (array == null || array.length() < count) return null
        return (0 until count).map { (array.opt(it) as? Number)?.toDouble()?.takeIf(Double::isFinite) ?: return null }
    }

    fun bounds(json: JSONObject?, key: String = "bounds"): List<Float>? {
        val array = json?.optJSONArray(key)?.takeIf { it.length() == 4 }
        val (w, s, e, n) = numbers(array, 4) ?: return null
        val west = w.coerceAtLeast(-180.0)
        val south = s.coerceAtLeast(-90.0)
        val east = e.coerceAtMost(180.0)
        val north = n.coerceAtMost(90.0)
        if (west >= east || south >= north) return null
        return listOf(west, south, east, north).map { it.toFloat() }
    }

    fun tileSize(json: JSONObject?): Int? {
        for (key in listOf("tileSize", "tile_size", "tilesize")) {
            val size = number(json, key)?.toInt() ?: continue
            if (size in 64..4096) return size
        }
        return null
    }

    fun strings(array: JSONArray?): List<String> =
        if (array == null) emptyList()
        else (0 until array.length()).mapNotNull { (array.opt(it) as? String)?.takeIf(String::isNotBlank) }

    fun keys(json: JSONObject?): List<String> = json?.keys()?.asSequence()?.toList()?.sorted().orEmpty()
}

/** Tile source metadata advertised for a tileset or described by a style. */
internal data class TilesetSource(
    val tiles: List<String>,
    val tileSize: Int,
    val minZoom: Float?,
    val maxZoom: Float?,
    val bounds: List<Float>?,
    val attribution: String?,
    val encoding: String?,
    val tms: Boolean = false,
) {
    fun toTileSet(): TileSet = tileSet(tiles, minZoom, maxZoom, bounds, attribution, tms)

    fun toTerrain(name: String, requested: TerrainEncoding? = null): TerrainSource {
        // Tileset tiles are stored in one encoding, so the advertised one wins.
        val chosen = if (encoding != null) {
            TerrainEncoding.parse(encoding)
                ?: throw TileDriveError("Unsupported terrain encoding: $encoding", null, encoding)
        } else {
            requested ?: throw TileDriveError("$name does not declare a supported terrain encoding")
        }
        return TerrainSource(name, chosen, tiles[0], minZoom, maxZoom, bounds, attribution, tileSize, tiles, tms)
    }

    companion object {
        const val DEFAULT_TILE_SIZE = 256

        fun tileSet(
            tiles: List<String>,
            minZoom: Float?,
            maxZoom: Float?,
            bounds: List<Float>?,
            attribution: String?,
            tms: Boolean,
        ): TileSet {
            val tileSet = TileSet("2.2.0", *tiles.toTypedArray())
            minZoom?.let { tileSet.minZoom = it }
            maxZoom?.let { tileSet.maxZoom = it }
            // In MapLibre 11.11 the four-argument and LatLngBounds overloads recurse
            // forever. Spreading an array selects the working vararg overload.
            bounds?.let { tileSet.setBounds(*it.toFloatArray()) }
            attribution?.let { tileSet.attribution = it }
            if (tms) tileSet.scheme = "tms"
            return tileSet
        }

        /** Makes a root-relative URL absolute and rejects anything that is not http or https. */
        fun absolute(url: String, origin: String): String? {
            val text = url.trim()
            val full = if (text.startsWith("/") && !text.startsWith("//")) {
                val base = origin.toHttpUrlOrNull() ?: return null
                val root = "${base.scheme}://${base.toString().substringAfter("://").substringBefore('/')}"
                root + text
            } else {
                text
            }
            val lower = full.lowercase()
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
            return if (full.toHttpUrlOrNull() == null) null else full
        }

        /** Builds a source. Earlier documents in [layers] take precedence for each field. */
        fun merge(origin: String, vararg layers: JSONObject?): TilesetSource? {
            val docs = layers.filterNotNull()
            val tiles = docs.asSequence()
                .map { doc -> Json.strings(doc.optJSONArray("tiles")).mapNotNull { absolute(it, origin) } }
                .firstOrNull { it.isNotEmpty() } ?: return null
            var minZoom = docs.firstNotNullOfOrNull { Json.zoom(it, "minzoom") }
            var maxZoom = docs.firstNotNullOfOrNull { Json.zoom(it, "maxzoom") }
            if (minZoom != null && maxZoom != null && minZoom > maxZoom) {
                minZoom = null
                maxZoom = null
            }
            return TilesetSource(
                tiles = tiles,
                tileSize = docs.firstNotNullOfOrNull { Json.tileSize(it) } ?: DEFAULT_TILE_SIZE,
                minZoom = minZoom,
                maxZoom = maxZoom,
                bounds = docs.firstNotNullOfOrNull { Json.bounds(it) },
                attribution = docs.firstNotNullOfOrNull { Json.text(it, "attribution") },
                encoding = docs.firstNotNullOfOrNull { Json.text(it, "encoding") },
                tms = docs.firstNotNullOfOrNull { Json.text(it, "scheme") }?.lowercase() == "tms",
            )
        }
    }
}

/** Finds the advertised tile source of a raster or terrain tileset. */
internal class TilesetResolver(private val client: TileDriveClient) {
    private val origin = client.config.origin

    suspend fun terrain(tilesetId: Any, requested: TerrainEncoding? = null): TerrainSource {
        val id = segment(tilesetId)
        return resolve(id, terrainOnly = true).toTerrain("Tileset $id", requested)
    }

    suspend fun raster(tilesetId: Any): TilesetSource = resolve(segment(tilesetId), terrainOnly = false)

    private fun segment(tilesetId: Any): String {
        val id = tilesetId.toString()
        require(id.isNotBlank() && id != "." && id != "..") { "Invalid tileset ID" }
        return "https://localhost/".toHttpUrl().newBuilder().addPathSegment(id).build().encodedPathSegments[0]
    }

    /** TileJSON of a private tileset, read from its delivery routes. */
    suspend fun privateTileJson(id: String): JSONObject = try {
        client.document(client.tilesetTileJsonUrl(id))
    } catch (error: TileDriveError) {
        if (error.status != 404) throw error
        // Cloud Optimized GeoTIFF tilesets serve TileJSON from the raster route only.
        try {
            client.document("$origin/raster/s/$id/WebMercatorQuad/tilejson.json")
        } catch (missing: TileDriveError) {
            throw if (missing.status in REFUSED) error else missing
        }
    }

    private suspend fun resolve(id: String, terrainOnly: Boolean): TilesetSource {
        if (client.hasTilesetToken(id)) return fromTileJson(id, privateTileJson(id))
        var refusal: TileDriveError? = null
        if (client.hasApiKey) {
            val tileJson = try {
                client.getJson("/api/v1/tilesets/$id/tilejson")
            } catch (error: TileDriveError) {
                if (error.status !in REFUSED) throw error
                refusal = error
                null
            }
            if (tileJson != null) {
                if (hasTiles(tileJson)) return fromTileJson(id, tileJson)
                if (terrainOnly) throw NotFoundError("Tileset $id has no terrain tiles")
                return fromIntegration(id, tileJson)
            }
        }
        return try {
            fromPublic(id)
        } catch (error: TileDriveError) {
            val first = refusal
            // Report the original refusal when the public route adds nothing.
            if (first != null && error.status in REFUSED && first.status != 404) throw first
            throw error
        }
    }

    private fun hasTiles(json: JSONObject?): Boolean = Json.strings(json?.optJSONArray("tiles")).isNotEmpty()

    private fun requireRaster(id: String, json: JSONObject) {
        val kind = Json.text(json, "kind") ?: Json.text(json, "service_kind") ?: Json.text(json, "type")
        val format = (Json.text(json, "format") ?: Json.text(json, "tile_type"))?.lowercase()
        val path = Json.strings(json.optJSONArray("tiles")).firstOrNull()?.substringBefore('?')?.lowercase().orEmpty()
        val vector = kind == "vector" || (json.optJSONArray("vector_layers")?.length() ?: 0) > 0 || format in VECTOR_FORMATS ||
            path.endsWith(".pbf") || path.endsWith(".mvt")
        if (vector) throw TileDriveError("Tileset $id is a vector tileset")
    }

    private fun fromTileJson(id: String, tileJson: JSONObject): TilesetSource {
        requireRaster(id, tileJson)
        return TilesetSource.merge(origin, tileJson) ?: throw NotFoundError("Tileset $id advertises no tile URL")
    }

    /** Cloud Optimized GeoTIFF tilesets describe their tiles in the integration resource. */
    private suspend fun fromIntegration(id: String, pointer: JSONObject): TilesetSource {
        val integration = optional("/api/v1/tilesets/$id/integration")
        integration?.let { requireRaster(id, it) }
        val urls = integration?.optJSONObject("urls")
        val declared = integration?.optBoolean("attribution_declared", true) == true
        val record = if (integration == null || !declared) optional("/api/v1/tilesets/$id") else null
        record?.let { requireRaster(id, it) }

        val advertised = Json.text(urls, "tiles") ?: Json.text(record, "xyz")
            ?: Json.text(pointer, "tilejson_url")?.takeIf(::isTemplate)
        val described = JSONObject()
        advertised?.let { described.put("tiles", JSONArray().put(it)) }

        var tileJson: JSONObject? = null
        if (integration == null || advertised == null) {
            val link = listOf(Json.text(urls, "tilejson"), Json.text(record, "tilejson_url"), Json.text(pointer, "tilejson_url"))
                .firstOrNull { it != null && !isTemplate(it) }
                ?: advertised?.let(::derivedTileJson)
                ?: "$origin/raster/s/$id/WebMercatorQuad/tilejson.json"
            tileJson = fetchLink(link)
            tileJson?.let { requireRaster(id, it) }
        }
        val credit = JSONObject()
        Json.text(record, "attribution")?.let { credit.put("attribution", it) }
        val fallback = JSONObject()
        Json.tileSize(record)?.let { fallback.put("tileSize", it) }
        return TilesetSource.merge(origin, described, credit, integration, tileJson, fallback)
            ?: throw NotFoundError("Tileset $id advertises no tile URL")
    }

    private suspend fun fromPublic(id: String): TilesetSource {
        val view = try {
            client.getJson("/api/public/view/tiles/$id")
        } catch (error: TileDriveError) {
            if (error.status != 404) throw error
            return fromTileJson(id, client.document(client.tilesetTileJsonUrl(id)))
        }
        requireRaster(id, view)
        val style = view.optJSONObject("style")
        val sources = style?.optJSONObject("sources")
        val key = if (sources?.has("service") == true) "service" else Json.keys(sources).firstOrNull()
        val source = key?.let { sources?.optJSONObject(it) }
        val dem = key?.let { StyleInfo.terrainSources(style)?.optJSONObject(it) }
        val link = Json.text(view, "tilejson_url") ?: Json.text(source, "url")
        val tileJson = link?.let { fetchLink(it) }
        tileJson?.let { requireRaster(id, it) }
        // The viewer's own zoom range is a placeholder for GeoTIFF tilesets, so it comes last.
        val credit = JSONObject()
        Json.text(view, "attribution")?.let { credit.put("attribution", it) }
        return TilesetSource.merge(origin, source, dem, tileJson, credit, view)
            ?: throw NotFoundError("Tileset $id advertises no tile URL")
    }

    private fun isTemplate(url: String): Boolean = url.contains("{z}") || url.contains("%7Bz%7D", ignoreCase = true)

    private fun derivedTileJson(template: String): String? {
        val match = COG.find(template) ?: return null
        val query = template.substringAfter('?', "")
        return match.groupValues[1] + "/WebMercatorQuad/tilejson.json" + if (query.isEmpty()) "" else "?$query"
    }

    private suspend fun optional(path: String): JSONObject? = try {
        client.getJson(path)
    } catch (error: TileDriveError) {
        if (error.status in REFUSED) null else throw error
    }

    /** Follows a TileJSON link on the TileDrive origin. */
    private suspend fun fetchLink(link: String): JSONObject? {
        val url = TilesetSource.absolute(link, origin) ?: return null
        if (isTemplate(url) || !sameOrigin(url, origin)) return null
        return try {
            client.document(url)
        } catch (error: CancellationException) {
            throw error
        } catch (error: TileDriveError) {
            if (error.status in REFUSED) null else throw error
        }
    }

    private companion object {
        val REFUSED = setOf(401, 403, 404)
        val VECTOR_FORMATS = setOf("pbf", "mvt")
        val COG = Regex("""^(.*?/raster/s/[0-9]+)/tiles/WebMercatorQuad/""")

        fun sameOrigin(a: String, b: String): Boolean {
            val x = a.toHttpUrlOrNull() ?: return false
            val y = b.toHttpUrlOrNull() ?: return false
            return x.scheme == y.scheme && x.host == y.host && x.port == y.port
        }
    }
}
