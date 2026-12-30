package com.tiledrive.sdk

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.HeatmapLayer
import org.maplibre.android.style.layers.HillshadeLayer
import org.maplibre.android.style.layers.Layer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.RasterLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.RasterDemSource
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.sources.TileSet
import org.maplibre.android.style.sources.VectorSource

/**
 * MapLibre Native helpers for TileDrive styles, tilesets, published maps,
 * camera, layer visibility, 3D buildings, and shaded relief.
 */
class TileDriveMap(
    private val client: TileDriveClient,
    private val mapView: MapView,
) {
    var map: MapLibreMap? = null
        private set

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private var terrainJob: Job? = null
    private var terrain: TerrainSource? = null

    fun attach(onReady: (MapLibreMap) -> Unit) {
        MapLibre.getInstance(mapView.context)
        HttpRequestUtil.setOkHttpClient(client.http)
        mapView.getMapAsync { mapLibreMap ->
            map = mapLibreMap
            mapLibreMap.uiSettings.isAttributionEnabled = true
            mapLibreMap.uiSettings.isLogoEnabled = true
            mapLibreMap.uiSettings.isCompassEnabled = true
            mapLibreMap.uiSettings.isRotateGesturesEnabled = true
            mapLibreMap.uiSettings.isTiltGesturesEnabled = true
            mapLibreMap.uiSettings.isZoomGesturesEnabled = true
            onReady(mapLibreMap)
        }
    }

    fun loadBasemap(archive: String, style: String, onLoaded: (Style) -> Unit = {}) {
        loadStyle(client.styleUrl(archive, style), onLoaded)
    }

    fun loadPublishedMap(mapId: Any, onLoaded: (Style) -> Unit = {}) {
        loadStyle(client.publishedMapStyleUrl(mapId), onLoaded)
    }

    fun loadTileset(tilesetId: Any, onLoaded: (Style) -> Unit = {}) {
        loadStyle(client.tilesetStyleUrl(tilesetId), onLoaded)
    }

    fun loadStyle(styleUrl: String, onLoaded: (Style) -> Unit = {}) {
        map?.setStyle(Style.Builder().fromUri(client.withoutToken(styleUrl))) { style -> onLoaded(style) }
    }

    fun moveCamera(lat: Double, lon: Double, zoom: Double = 12.0, bearing: Double = 0.0, tilt: Double = 0.0) {
        val position = CameraPosition.Builder()
            .target(LatLng(lat, lon))
            .zoom(zoom)
            .bearing(bearing)
            .tilt(tilt)
            .build()
        map?.moveCamera(CameraUpdateFactory.newCameraPosition(position))
    }

    fun setLayerVisible(layerId: String, visible: Boolean) {
        map?.style?.getLayer(layerId)?.setProperties(
            PropertyFactory.visibility(if (visible) Property.VISIBLE else Property.NONE),
        )
    }

    fun setLayerPaint(layerId: String, property: org.maplibre.android.style.layers.PropertyValue<*>) {
        map?.style?.getLayer(layerId)?.setProperties(property)
    }

    /**
     * Adds a vector source for [tilesetId] and adds [layer] with its source layer
     * set to [sourceLayer]. Create [layer] with the same [sourceId].
     *
     * Supports fill, line, circle, symbol, heatmap, and fill-extrusion layers.
     * A blank [sourceLayer] keeps the source layer already set on [layer].
     *
     * @throws IllegalArgumentException if [layer] cannot use a source layer.
     */
    fun addVectorTileset(sourceId: String, tilesetId: Any, sourceLayer: String, layer: Layer) {
        val style = map?.style ?: return
        val addLayer = style.getLayer(layer.id) == null
        if (addLayer) applySourceLayer(layer, sourceLayer)
        if (style.getSource(sourceId) == null) {
            style.addSource(VectorSource(sourceId, client.tilesetTileJsonUrl(tilesetId)))
        }
        if (addLayer) {
            style.addLayer(layer)
        }
    }

    fun addRasterTiles(sourceId: String, tileUrl: String, layerId: String = "$sourceId-raster") {
        val style = map?.style ?: return
        if (style.getSource(sourceId) == null) {
            val tileSet = TileSet("2.2.0", client.withoutToken(tileUrl))
            style.addSource(RasterSource(sourceId, tileSet, 256))
        }
        if (style.getLayer(layerId) == null) {
            style.addLayer(RasterLayer(layerId, sourceId))
        }
    }

    /**
     * Adds a fill-extrusion layer when the style already contains a building source layer.
     * MapLibre Native draws the extrusion. This SDK does not rasterize buildings itself.
     */
    fun enable3dBuildings(
        sourceId: String = "protomaps",
        sourceLayer: String = "buildings",
        layerId: String = "tiledrive-3d-buildings",
    ) {
        val style = map?.style ?: return
        if (style.getSource(sourceId) == null || style.getLayer(layerId) != null) return
        val layer = FillExtrusionLayer(layerId, sourceId)
        layer.sourceLayer = sourceLayer
        layer.setProperties(
            PropertyFactory.fillExtrusionColor("#d6d0c8"),
            PropertyFactory.fillExtrusionOpacity(0.85f),
            PropertyFactory.fillExtrusionHeight(12f),
            PropertyFactory.fillExtrusionBase(0f),
        )
        style.addLayer(layer)
        map?.animateCamera(CameraUpdateFactory.tiltTo(45.0))
    }

    /**
     * Adds shaded relief (hillshade) from a TileDrive elevation dataset.
     * See the full [enableTerrain] overload. Failures are written to Logcat.
     */
    fun enableTerrain(dataset: String, exaggeration: Float = 0.5f) {
        enableTerrain(dataset, exaggeration, null, {}, { error ->
            Log.w(TAG, "Could not add shaded relief for $dataset: ${error.message}")
        })
    }

    /**
     * Adds shaded relief (hillshade) from a TileDrive elevation [dataset].
     *
     * The relief is drawn flat on the map. MapLibre Native for Android does not
     * render 3D terrain, and this method does not move the camera.
     *
     * The method reads the dataset's terrain TileJSON, then adds the
     * `tiledrive-terrain` source and the `tiledrive-hillshade` layer.
     *
     * @param exaggeration Hillshade strength from 0 to 1. Other values are clamped.
     * @param encoding Encoding to request. `null` uses the encoding the dataset advertises.
     * @param onLoaded Called on the main thread with the encoding in use.
     * @param onError Called on the main thread when the relief cannot be added.
     */
    fun enableTerrain(
        dataset: String,
        exaggeration: Float = 0.5f,
        encoding: TerrainEncoding?,
        onLoaded: (TerrainEncoding) -> Unit = {},
        onError: (Exception) -> Unit = {},
    ) {
        val style = map?.style
        if (style == null || !style.isFullyLoaded) {
            onError(IllegalStateException("Load a map style before adding shaded relief"))
            return
        }
        terrainJob?.cancel()
        terrainJob = scope.launch {
            val source = try {
                val query = if (encoding == null) emptyMap() else mapOf("encoding" to encoding.value)
                val tileJson = client.locationJson("GET", TerrainSource.tileJsonPath(dataset), query)
                TerrainSource.from(client.config.basemapOrigin, dataset, tileJson, encoding)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                onError(error)
                return@launch
            }
            if (mapView.isDestroyed || map?.style !== style || !style.isFullyLoaded) return@launch
            try {
                applyTerrain(style, source, TerrainSource.exaggeration(exaggeration))
            } catch (error: RuntimeException) {
                onError(error)
                return@launch
            }
            onLoaded(source.encoding)
        }
    }

    /** Removes the shaded relief added by [enableTerrain] and cancels a pending request. */
    fun disableTerrain() {
        terrainJob?.cancel()
        terrainJob = null
        terrain = null
        val style = map?.style ?: return
        if (style.isFullyLoaded) removeTerrain(style)
    }

    private fun applyTerrain(style: Style, source: TerrainSource, exaggeration: Float) {
        val existing = style.getLayer(TERRAIN_LAYER) as? HillshadeLayer
        if (existing != null && terrain == source && style.getSource(TERRAIN_SOURCE) != null) {
            existing.setProperties(PropertyFactory.hillshadeExaggeration(exaggeration))
            return
        }
        removeTerrain(style)
        style.addSource(RasterDemSource(TERRAIN_SOURCE, source.toTileSet(), TerrainSource.TILE_SIZE))
        val hillshade = HillshadeLayer(TERRAIN_LAYER, TERRAIN_SOURCE)
        hillshade.setProperties(PropertyFactory.hillshadeExaggeration(exaggeration))
        style.addLayer(hillshade)
        terrain = source
    }

    private fun removeTerrain(style: Style) {
        if (style.getLayer(TERRAIN_LAYER) != null) style.removeLayer(TERRAIN_LAYER)
        if (style.getSource(TERRAIN_SOURCE) != null) style.removeSource(TERRAIN_SOURCE)
    }

    private fun applySourceLayer(layer: Layer, sourceLayer: String) {
        val set: (String) -> Unit = when (layer) {
            is FillLayer -> layer::setSourceLayer
            is LineLayer -> layer::setSourceLayer
            is CircleLayer -> layer::setSourceLayer
            is SymbolLayer -> layer::setSourceLayer
            is HeatmapLayer -> layer::setSourceLayer
            is FillExtrusionLayer -> layer::setSourceLayer
            else -> throw IllegalArgumentException(
                "${layer.javaClass.simpleName} does not support a vector source layer",
            )
        }
        if (sourceLayer.isNotBlank()) set(sourceLayer)
    }

    companion object {
        private const val TAG = "TileDriveMap"
        private const val TERRAIN_SOURCE = "tiledrive-terrain"
        private const val TERRAIN_LAYER = "tiledrive-hillshade"

        fun initialize(context: Context) {
            MapLibre.getInstance(context)
        }
    }
}
