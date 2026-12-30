package com.tiledrive.sdk

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.maplibre.android.style.sources.TileSet

/** Encoding of the elevation values stored in raster DEM tiles. */
enum class TerrainEncoding(val value: String) {
    /** Terrarium encoding. This is the TileDrive Basemap Server default and the preferred encoding. */
    TERRARIUM("terrarium"),

    /** Mapbox Terrain-RGB encoding. */
    MAPBOX("mapbox");

    companion object {
        /** Returns the encoding named [value], or `null` when it is not recognized. */
        fun parse(value: String?): TerrainEncoding? = when (value?.trim()?.lowercase()) {
            "terrarium", "mapzen", "mapzen-terrarium" -> TERRARIUM
            "mapbox", "terrain-rgb", "mapbox-rgb", "mapbox-terrain-rgb", "terrainrgb" -> MAPBOX
            else -> null
        }
    }
}

internal data class TerrainSource(
    val dataset: String,
    val encoding: TerrainEncoding,
    val tileUrl: String,
    val minZoom: Float?,
    val maxZoom: Float?,
    val bounds: List<Float>?,
    val attribution: String?,
    val tileSize: Int = TILE_SIZE,
    val tiles: List<String> = listOf(tileUrl),
    val tms: Boolean = false,
) {
    fun toTileSet(): TileSet {
        val tileSet = TilesetSource.tileSet(tiles, minZoom, maxZoom, bounds, attribution, tms)
        tileSet.encoding = encoding.value
        return tileSet
    }

    /** True when both describe the same tiles, ignoring a renewed delivery token. */
    fun sameAs(other: TerrainSource?): Boolean = other != null && unsigned() == other.unsigned()

    private fun unsigned(): TerrainSource =
        copy(tileUrl = tileUrl.replace(DELIVERY, ""), tiles = tiles.map { it.replace(DELIVERY, "") })

    override fun toString(): String = "TerrainSource(dataset=$dataset, encoding=$encoding, tileSize=$tileSize)"

    companion object {
        private val DELIVERY = Regex("[?&]delivery=[^&]*")
        const val TILE_SIZE = 256
        const val DEFAULT_EXAGGERATION = 0.5f

        fun tileJsonPath(dataset: String): String = "/elevation/${segment(dataset)}/terrain.json"

        /** MapLibre accepts hillshade exaggeration between 0 and 1. */
        fun exaggeration(value: Float): Float =
            if (value.isNaN()) DEFAULT_EXAGGERATION else value.coerceIn(0f, 1f)

        fun from(basemapOrigin: String, dataset: String, tileJson: JSONObject, requested: TerrainEncoding?): TerrainSource {
            val tiles = tileJson.optJSONArray("tiles")
            if (tiles == null || tiles.length() == 0) {
                val detail = tileJson.optString("error").ifBlank { "No terrain tiles for dataset $dataset" }
                throw NotFoundError(detail, null, detail)
            }
            val advertised = tileJson.optString("encoding")
            val encoding = requested ?: if (advertised.isBlank()) {
                TerrainEncoding.TERRARIUM
            } else {
                TerrainEncoding.parse(advertised)
                    ?: throw TileDriveError("Unsupported terrain encoding: $advertised", null, advertised)
            }
            val bounds = tileJson.optJSONArray("bounds")
                ?.takeIf { it.length() == 4 }
                ?.let { array -> (0 until 4).map { array.optDouble(it) } }
                ?.takeIf { (w, s, e, n) -> w >= -180 && e <= 180 && s >= -90 && n <= 90 && w < e && s < n }
                ?.map { it.toFloat() }
            return TerrainSource(
                dataset = dataset,
                encoding = encoding,
                // Tiles are always requested from the configured Basemap Server, with the
                // encoding pinned so that the tiles match how MapLibre decodes them.
                tileUrl = "$basemapOrigin/elevation/${segment(dataset)}/terrain/{z}/{x}/{y}.png" +
                    "?encoding=${encoding.value}",
                minZoom = zoom(tileJson, "minzoom"),
                maxZoom = zoom(tileJson, "maxzoom"),
                bounds = bounds,
                attribution = tileJson.optString("attribution").ifBlank { null },
                tileSize = Json.tileSize(tileJson) ?: TILE_SIZE,
            )
        }

        private fun zoom(json: JSONObject, key: String): Float? =
            json.optDouble(key).takeIf { !it.isNaN() && it in 0.0..30.0 }?.toFloat()

        private fun segment(dataset: String): String {
            require(dataset.isNotBlank() && dataset != "." && dataset != "..") { "Invalid terrain dataset: $dataset" }
            return "https://localhost/".toHttpUrl().newBuilder().addPathSegment(dataset).build().encodedPathSegments[0]
        }
    }
}
