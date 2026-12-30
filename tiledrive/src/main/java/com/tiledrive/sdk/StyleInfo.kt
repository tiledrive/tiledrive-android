package com.tiledrive.sdk

import org.json.JSONObject

/** Camera saved with a published map. */
internal data class SavedCamera(val lat: Double, val lon: Double, val zoom: Double, val bearing: Double, val tilt: Double)

/** One layer of a style, as far as building discovery needs it. */
internal data class LayerRef(val id: String, val source: String, val sourceLayer: String, val area: Boolean)

internal data class BuildingSource(val source: String, val sourceLayer: String)

/** Reads TileDrive information from a MapLibre style document. */
internal object StyleInfo {
    const val TERRAIN_KEY = "tiledrive:terrain"
    const val DEFAULT_BUILDING_SOURCE = "protomaps"
    const val DEFAULT_BUILDING_LAYER = "buildings"

    private val BUILDING_LAYERS = setOf("buildings", "building", "building_footprints", "buildings_3d", "3d_buildings")

    fun parse(json: String?): JSONObject? =
        if (json.isNullOrBlank()) null else runCatching { JSONObject(json) }.getOrNull()

    fun camera(style: JSONObject?): SavedCamera? {
        val center = Json.numbers(style?.optJSONArray("center"), 2) ?: return null
        val (lon, lat) = center
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        return SavedCamera(
            lat = lat,
            lon = lon,
            zoom = (Json.number(style, "zoom") ?: 2.0).coerceIn(0.0, 24.0),
            bearing = Json.number(style, "bearing") ?: 0.0,
            tilt = (Json.number(style, "pitch") ?: 0.0).coerceIn(0.0, 60.0),
        )
    }

    fun terrainSources(style: JSONObject?): JSONObject? =
        style?.optJSONObject("metadata")?.optJSONObject(TERRAIN_KEY)

    /**
     * Terrain candidates in order: those described in `tiledrive:terrain`, then
     * the source named by the style's `terrain` property, then other raster-dem sources.
     */
    fun terrainCandidates(style: JSONObject?): List<Pair<String, JSONObject>> {
        val found = LinkedHashMap<String, JSONObject>()
        val described = terrainSources(style)
        for (key in Json.keys(described)) described?.optJSONObject(key)?.let { found[key] = it }
        val sources = style?.optJSONObject("sources")
        val named = Json.text(style?.optJSONObject("terrain"), "source")
        val keys = listOfNotNull(named) + Json.keys(sources)
        for (key in keys) {
            val source = sources?.optJSONObject(key) ?: continue
            if (key !in found && Json.text(source, "type") == "raster-dem") found[key] = source
        }
        return found.toList()
    }

    /**
     * Picks the source and source layer for 3D buildings.
     * Returns null when the style has no building data.
     */
    fun buildings(layers: List<LayerRef>, hasSource: (String) -> Boolean, sourceId: String, sourceLayer: String): BuildingSource? {
        val explicitSource = sourceId != DEFAULT_BUILDING_SOURCE
        val explicitLayer = sourceLayer != DEFAULT_BUILDING_LAYER
        if (explicitSource) return if (hasSource(sourceId)) BuildingSource(sourceId, sourceLayer) else null

        val usable = layers.filter { it.source.isNotEmpty() && it.sourceLayer.isNotEmpty() && hasSource(it.source) }
        fun matches(layer: LayerRef) =
            if (explicitLayer) layer.sourceLayer == sourceLayer else layer.sourceLayer.lowercase() in BUILDING_LAYERS
        val candidates = usable.filter(::matches)
        val chosen = candidates.sortedWith(
            compareBy<LayerRef>(
                { if (it.source == DEFAULT_BUILDING_SOURCE) 0 else 1 },
                { if (it.area) 0 else 1 },
                { if (it.sourceLayer == DEFAULT_BUILDING_LAYER) 0 else 1 },
            ),
        ).firstOrNull()
        if (chosen != null) return BuildingSource(chosen.source, chosen.sourceLayer)
        // Keep the 0.1.1 behavior for a Protomaps source whose layers draw no buildings.
        return if (hasSource(sourceId)) BuildingSource(sourceId, sourceLayer) else null
    }
}
