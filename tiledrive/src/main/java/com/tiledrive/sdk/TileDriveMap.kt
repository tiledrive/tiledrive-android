package com.tiledrive.sdk

import android.content.Context
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.HillshadeLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.RasterLayer
import org.maplibre.android.style.sources.RasterDemSource
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.sources.TileSet
import org.maplibre.android.style.sources.VectorSource

/**
 * MapLibre Native helpers for TileDrive styles, tilesets, published maps,
 * camera, layer visibility, 3D buildings, and terrain.
 */
class TileDriveMap(
    private val client: TileDriveClient,
    private val mapView: MapView,
) {
    var map: MapLibreMap? = null
        private set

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
        map?.setStyle(Style.Builder().fromUri(styleUrl)) { style -> onLoaded(style) }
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

    fun addVectorTileset(sourceId: String, tilesetId: Any, sourceLayer: String, layer: org.maplibre.android.style.layers.Layer) {
        val style = map?.style ?: return
        if (style.getSource(sourceId) == null) {
            style.addSource(VectorSource(sourceId, client.tilesetTileJsonUrl(tilesetId)))
        }
        if (style.getLayer(layer.id) == null) {
            style.addLayer(layer)
        }
    }

    fun addRasterTiles(sourceId: String, tileUrl: String, layerId: String = "$sourceId-raster") {
        val style = map?.style ?: return
        if (style.getSource(sourceId) == null) {
            val tileSet = TileSet("2.2.0", tileUrl)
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
     * Adds a raster-dem terrain source and hillshade when the elevation service
     * publishes terrain tiles. Requires MapLibre Native terrain support.
     */
    fun enableTerrain(dataset: String, exaggeration: Float = 1.2f) {
        val style = map?.style ?: return
        val sourceId = "tiledrive-terrain"
        if (style.getSource(sourceId) == null) {
            val tiles = "${client.config.basemapOrigin}/elevation/$dataset/terrain/{z}/{x}/{y}.png"
            style.addSource(RasterDemSource(sourceId, TileSet("2.2.0", tiles), 256))
        }
        if (style.getLayer("tiledrive-hillshade") == null) {
            val hillshade = HillshadeLayer("tiledrive-hillshade", sourceId)
            hillshade.setProperties(PropertyFactory.hillshadeExaggeration(exaggeration))
            style.addLayer(hillshade)
        }
        map?.animateCamera(CameraUpdateFactory.tiltTo(50.0))
    }

    companion object {
        fun initialize(context: Context) {
            MapLibre.getInstance(context)
        }
    }
}
