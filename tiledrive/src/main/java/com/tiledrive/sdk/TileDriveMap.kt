package com.tiledrive.sdk

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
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
import java.lang.ref.WeakReference

/**
 * MapLibre Native helpers for TileDrive styles, tilesets, published maps,
 * camera, layer visibility, 3D buildings, and shaded relief.
 *
 * Signed delivery URLs are renewed automatically while the map is in use.
 * Renewal changes only outgoing requests, so the camera and overlays stay in place.
 *
 * MapLibre Native shares one network client between all maps in the process.
 * Share one [TileDriveClient] between maps that are shown at the same time.
 */
class TileDriveMap(
    private val client: TileDriveClient,
    private val mapView: MapView,
) {
    var map: MapLibreMap? = null
        private set

    /**
     * Called on the main thread when a style fails to load, when signed delivery
     * URLs cannot be renewed, or when an overlay or shaded relief request made
     * without its own `onError` fails. [TileDriveError.status] holds the HTTP
     * status when one is known. Without a callback, failures are written to Logcat.
     */
    var onMapError: ((TileDriveError) -> Unit)? = null

    /**
     * Called on the main thread when a tile or a tile source description fails
     * to load. HTTP 404 is not reported, because MapLibre draws a missing tile
     * as empty. The exception is the description of a private tileset, which
     * answers 404 when its access token is wrong. A tile that does not fit in
     * memory is reported here too. MapLibre shares one network client between all maps, so an app
     * that shows several maps at once may see failures from another map.
     */
    @Volatile var onTileError: ((TileLoadError) -> Unit)? = null

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val resolver = TilesetResolver(client)
    private var terrainJob: Job? = null
    private var terrain: TerrainSource? = null
    private val overlayJobs = HashMap<String, Job>()
    private var watching = false
    @Volatile private var pendingStyle: HttpUrl? = null
    @Volatile private var styleFailure: MapFailure? = null

    /**
     * Prepares the map and calls [onReady] when it can load a style.
     *
     * Installs this map's client as the network client for every MapLibre map
     * in the process, replacing any client installed earlier. Other maps then
     * use this client's credentials and renewal. Replacing it afterward with
     * `HttpRequestUtil.setOkHttpClient` turns off authentication, renewal, tile
     * error reporting, and large tile handling.
     */
    fun attach(onReady: (MapLibreMap) -> Unit) {
        MapLibre.getInstance(mapView.context)
        SdkLog.install()
        MapNetwork.install(client)
        watch()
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

    private fun watch() {
        if (watching) return
        watching = true
        mapView.addOnDidFailLoadingMapListener { message -> styleFailed(message) }
        val observer = Observer(this, client)
        client.mapTraffic.add(observer.traffic)
        client.renewal?.addListener(observer.renewal)
        val activity = activityOf(mapView.context)
        if (activity != null) {
            observer.activity = WeakReference(activity)
            activity.application.registerActivityLifecycleCallbacks(observer)
        }
    }

    private fun activityOf(context: Context): Activity? {
        var current = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return null
    }

    /** Forwards process-wide events without keeping the map alive. */
    private class Observer(owner: TileDriveMap, private val client: TileDriveClient) :
        Application.ActivityLifecycleCallbacks {
        private val owner = WeakReference(owner)
        var activity: WeakReference<Activity>? = null

        val traffic: (MapFailure) -> Unit = { failure -> target()?.failed(failure) }
        val renewal: (TileDriveError) -> Unit = { error -> target()?.let { it.main.post { it.report(error) } } }

        private fun target(): TileDriveMap? {
            val map = owner.get()
            if (map == null || map.mapView.isDestroyed) {
                stop()
                return null
            }
            return map
        }

        private fun stop() {
            client.mapTraffic.remove(traffic)
            client.renewal?.removeListener(renewal)
            activity?.get()?.application?.unregisterActivityLifecycleCallbacks(this)
        }

        override fun onActivityResumed(resumed: Activity) {
            if (resumed !== activity?.get()) return
            val map = target() ?: return
            val renewal = client.renewal ?: return
            // Tokens may have expired while the app was in the background.
            if (renewal.hasGrants()) map.scope.launch(Dispatchers.IO) { renewal.refreshDue() }
        }

        override fun onActivityDestroyed(destroyed: Activity) {
            if (destroyed === activity?.get()) {
                destroyed.application.unregisterActivityLifecycleCallbacks(this)
                stop()
            }
        }

        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    }

    private fun failed(failure: MapFailure) {
        val style = pendingStyle
        if (style != null && failure.request == style) {
            styleFailure = failure
            // MapLibre keeps retrying network and server errors without reporting them.
            if (failure.status == null || failure.status >= 500 || failure.status == 429) {
                main.post { if (pendingStyle == style) report(errorFor(failure, "Map style")) }
            }
            return
        }
        if (onTileError == null) return
        // TileDrive answers 404 when a private tileset's access token is wrong.
        if (failure.status == 404 && (failure.tile != null || !client.isPrivate(failure.request))) return
        val path = failure.request.encodedPath
        if (failure.tile == null && (path.contains("/fonts/") || path.contains("/glyphs/") || path.contains("/sprites/"))) return
        val tile = failure.tile
        val what = if (tile != null) "Tile" else "Tile source"
        val error = TileLoadError(failure.message(what), failure.status, failure.url, tile?.z, tile?.x, tile?.y)
        main.post { if (!mapView.isDestroyed) onTileError?.invoke(error) }
    }

    private fun styleFailed(message: String?) {
        val failure = styleFailure
        styleFailure = null
        if (failure != null) {
            report(errorFor(failure, "Map style"))
        } else {
            report(TileDriveError(Redaction.redact(message?.takeIf { it.isNotBlank() } ?: "Map failed to load")))
        }
    }

    private fun errorFor(failure: MapFailure, what: String): TileDriveError {
        val message = failure.message(what)
        return when (val status = failure.status) {
            null -> TileDriveError(message)
            401 -> AuthenticationError(message, status)
            403 -> PermissionError(message, status)
            404 -> NotFoundError(message, status)
            429 -> RateLimitError(message, status)
            503 -> ServiceUnavailableError(message, status)
            else -> TileDriveError(message, status)
        }
    }

    private fun report(error: Exception, context: String? = null) {
        if (mapView.isDestroyed) return
        val text = Redaction.redact(error.message ?: error.javaClass.simpleName)
        val message = if (context == null) text else Redaction.redact("$context: $text")
        val callback = onMapError
        if (callback == null) {
            SdkLog.warn(TAG, message)
            return
        }
        callback(if (error is TileDriveError && text == error.message) error else TileDriveError(message, (error as? TileDriveError)?.status))
    }

    fun loadBasemap(archive: String, style: String, onLoaded: (Style) -> Unit = {}) {
        loadStyle(client.styleUrl(archive, style), onLoaded)
    }

    /**
     * Loads a published map and moves to the camera saved with it.
     * The camera is applied before [onLoaded] runs.
     */
    fun loadPublishedMap(mapId: Any, onLoaded: (Style) -> Unit = {}) {
        loadPublishedMap(mapId, true, onLoaded)
    }

    /**
     * Loads a published map. Pass `false` for [applySavedCamera] to keep the
     * current camera. Public maps load without an API token.
     */
    fun loadPublishedMap(mapId: Any, applySavedCamera: Boolean, onLoaded: (Style) -> Unit = {}) {
        open(client.publishedMapStyleUrl(mapId), applySavedCamera, onLoaded)
    }

    /**
     * Loads the style of a tileset. For a private tileset, call
     * [TileDriveClient.setTilesetToken] first.
     */
    fun loadTileset(tilesetId: Any, onLoaded: (Style) -> Unit = {}) {
        loadStyle(client.tilesetStyleUrl(tilesetId), onLoaded)
    }

    /** Loads a style by URL and keeps the current camera. */
    fun loadStyle(styleUrl: String, onLoaded: (Style) -> Unit = {}) {
        open(styleUrl, false, onLoaded)
    }

    private fun open(styleUrl: String, applySavedCamera: Boolean, onLoaded: (Style) -> Unit) {
        val target = map ?: return
        val url = client.withoutToken(styleUrl)
        overlayJobs.values.forEach { it.cancel() }
        overlayJobs.clear()
        styleFailure = null
        pendingStyle = url.toHttpUrlOrNull()
        target.setStyle(Style.Builder().fromUri(url)) { style ->
            pendingStyle = null
            styleFailure = null
            if (applySavedCamera) {
                StyleInfo.camera(StyleInfo.parse(style.json))?.let {
                    moveCamera(it.lat, it.lon, it.zoom, it.bearing, it.tilt)
                }
            }
            onLoaded(style)
        }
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

    /**
     * Adds 256-pixel raster tiles from a URL template. Prefer [addRasterTileset]
     * for TileDrive tilesets, which applies their advertised settings.
     */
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
     * Adds a raster overlay for the tileset [tilesetId].
     *
     * The overlay uses the tile URLs, tile size, zoom limits, bounds, and
     * attribution that TileDrive advertises. GeoTIFF, raster PMTiles, and
     * Community tilesets are supported. Community tilesets need an API token.
     *
     * @param onLoaded Called on the main thread after the layer is added.
     * @param onError Called on the main thread when the overlay cannot be added.
     *   By default the failure goes to [onMapError].
     */
    fun addRasterTileset(
        sourceId: String,
        tilesetId: Any,
        layerId: String = "$sourceId-raster",
        onLoaded: (Style) -> Unit = {},
        onError: ((Exception) -> Unit)? = null,
    ) {
        val fail: (Exception) -> Unit = onError ?: { report(it, "Could not add raster tileset $tilesetId") }
        val style = map?.style
        if (style == null || !style.isFullyLoaded) {
            fail(IllegalStateException("Load a map style before adding a raster tileset"))
            return
        }
        overlayJobs.remove(sourceId)?.cancel()
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val source = try {
                resolver.raster(tilesetId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                overlayJobs.remove(sourceId)
                fail(error)
                return@launch
            }
            overlayJobs.remove(sourceId)
            if (mapView.isDestroyed || map?.style !== style || !style.isFullyLoaded) return@launch
            try {
                if (style.getSource(sourceId) == null) {
                    val clean = source.copy(tiles = source.tiles.map(client::withoutToken))
                    style.addSource(RasterSource(sourceId, clean.toTileSet(), source.tileSize))
                }
                if (style.getLayer(layerId) == null) style.addLayer(RasterLayer(layerId, sourceId))
            } catch (error: RuntimeException) {
                fail(error)
                return@launch
            }
            onLoaded(style)
        }
        overlayJobs[sourceId] = job
        job.start()
    }

    /**
     * Adds a fill-extrusion layer for the buildings in the current style.
     *
     * With the default [sourceId], the SDK finds the source and source layer
     * itself. It recognizes `buildings` and `building` layers, including the
     * `scbm-` prefixed sources of published maps. Any other [sourceId] is used as given.
     * MapLibre Native draws the extrusion. This SDK does not rasterize buildings itself.
     */
    fun enable3dBuildings(
        sourceId: String = "protomaps",
        sourceLayer: String = "buildings",
        layerId: String = "tiledrive-3d-buildings",
    ) {
        val style = map?.style ?: return
        if (style.getLayer(layerId) != null) return
        val layers = style.layers.mapNotNull(::layerRef)
        val found = StyleInfo.buildings(layers, { style.getSource(it) != null }, sourceId, sourceLayer) ?: return
        val layer = FillExtrusionLayer(layerId, found.source)
        layer.sourceLayer = found.sourceLayer
        layer.setProperties(
            PropertyFactory.fillExtrusionColor("#d6d0c8"),
            PropertyFactory.fillExtrusionOpacity(0.85f),
            PropertyFactory.fillExtrusionHeight(12f),
            PropertyFactory.fillExtrusionBase(0f),
        )
        style.addLayer(layer)
        map?.animateCamera(CameraUpdateFactory.tiltTo(45.0))
    }

    private fun layerRef(layer: Layer): LayerRef? = when (layer) {
        is FillLayer -> LayerRef(layer.id, layer.sourceId.orEmpty(), layer.sourceLayer.orEmpty(), true)
        is FillExtrusionLayer -> LayerRef(layer.id, layer.sourceId.orEmpty(), layer.sourceLayer.orEmpty(), true)
        is LineLayer -> LayerRef(layer.id, layer.sourceId.orEmpty(), layer.sourceLayer.orEmpty(), false)
        else -> null
    }

    /**
     * Adds shaded relief (hillshade) from a TileDrive elevation dataset.
     * See the full [enableTerrain] overload. Failures go to [onMapError].
     */
    fun enableTerrain(dataset: String, exaggeration: Float = 0.5f) {
        enableTerrain(dataset, exaggeration, null, {}, { error ->
            report(error, "Could not add shaded relief for $dataset")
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
     * When [dataset] is a number and no elevation dataset has that name, the
     * terrain tileset with that ID is used.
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
        startTerrain(exaggeration, onLoaded, onError) { TerrainLoader.dataset(client, dataset, encoding) }
    }

    /**
     * Adds shaded relief (hillshade) from a terrain tileset, such as a Community
     * Terrain RGB tileset. The advertised encoding, tile size, zoom limits,
     * bounds, and attribution are applied.
     *
     * @param encoding Used only when the tileset declares no encoding.
     * @param onError Called on the main thread when the relief cannot be added.
     *   By default the failure goes to [onMapError].
     */
    fun enableTerrain(
        tilesetId: Int,
        exaggeration: Float = 0.5f,
        encoding: TerrainEncoding? = null,
        onLoaded: (TerrainEncoding) -> Unit = {},
        onError: ((Exception) -> Unit)? = null,
    ) {
        val fail: (Exception) -> Unit = onError ?: { report(it, "Could not add shaded relief for tileset $tilesetId") }
        startTerrain(exaggeration, onLoaded, fail) { resolver.terrain(tilesetId, encoding) }
    }

    /**
     * Adds shaded relief (hillshade) from the terrain that the current style
     * describes in its `tiledrive:terrain` metadata or its `raster-dem` sources.
     * The described encoding, tile size, zoom limits, bounds, and attribution are applied.
     *
     * @param onError Called on the main thread when the style describes no usable
     *   terrain. By default the failure goes to [onMapError].
     */
    fun enableStyleTerrain(
        exaggeration: Float = 0.5f,
        onLoaded: (TerrainEncoding) -> Unit = {},
        onError: ((Exception) -> Unit)? = null,
    ) {
        val fail: (Exception) -> Unit = onError ?: { report(it, "Could not add shaded relief from the style") }
        startTerrain(exaggeration, onLoaded, fail) { style -> TerrainLoader.style(client, StyleInfo.parse(style.json)) }
    }

    private fun startTerrain(
        exaggeration: Float,
        onLoaded: (TerrainEncoding) -> Unit,
        onError: (Exception) -> Unit,
        load: suspend (Style) -> TerrainSource,
    ) {
        val style = map?.style
        if (style == null || !style.isFullyLoaded) {
            onError(IllegalStateException("Load a map style before adding shaded relief"))
            return
        }
        terrainJob?.cancel()
        terrainJob = scope.launch {
            val source = try {
                load(style)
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

    /** Removes the shaded relief added by [enableTerrain] or [enableStyleTerrain] and cancels a pending request. */
    fun disableTerrain() {
        terrainJob?.cancel()
        terrainJob = null
        terrain = null
        val style = map?.style ?: return
        if (style.isFullyLoaded) removeTerrain(style)
    }

    private fun applyTerrain(style: Style, source: TerrainSource, exaggeration: Float) {
        val existing = style.getLayer(TERRAIN_LAYER) as? HillshadeLayer
        if (existing != null && source.sameAs(terrain) && style.getSource(TERRAIN_SOURCE) != null) {
            existing.setProperties(PropertyFactory.hillshadeExaggeration(exaggeration))
            return
        }
        removeTerrain(style)
        val clean = source.copy(tiles = source.tiles.map(client::withoutToken))
        style.addSource(RasterDemSource(TERRAIN_SOURCE, clean.toTileSet(), source.tileSize))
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

        /** Initializes MapLibre Native. Call before creating a `MapView`. */
        fun initialize(context: Context) {
            MapLibre.getInstance(context)
            SdkLog.install()
        }
    }
}

/** Loads terrain descriptions for [TileDriveMap]. */
internal object TerrainLoader {
    private val NUMERIC = Regex("[0-9]{1,18}")

    suspend fun dataset(client: TileDriveClient, dataset: String, encoding: TerrainEncoding?): TerrainSource {
        val path = TerrainSource.tileJsonPath(dataset)
        try {
            val query = if (encoding == null) emptyMap() else mapOf("encoding" to encoding.value)
            val tileJson = client.locationJson("GET", path, query)
            return TerrainSource.from(client.config.basemapOrigin, dataset, tileJson, encoding)
        } catch (error: NotFoundError) {
            if (!NUMERIC.matches(dataset)) throw error
            return try {
                TilesetResolver(client).terrain(dataset, encoding)
            } catch (missing: NotFoundError) {
                throw error
            }
        }
    }

    suspend fun style(client: TileDriveClient, style: JSONObject?): TerrainSource {
        var problem: TileDriveError? = null
        for ((key, candidate) in StyleInfo.terrainCandidates(style)) {
            try {
                var document: JSONObject? = null
                val link = Json.text(candidate, "url")?.let { TilesetSource.absolute(it, client.config.origin) }
                if (link != null && Json.strings(candidate.optJSONArray("tiles")).isEmpty()) {
                    document = client.document(link)
                }
                val source = TilesetSource.merge(client.config.origin, candidate, document) ?: continue
                return source.toTerrain("Style source $key")
            } catch (error: TileDriveError) {
                if (problem == null) problem = error
            }
        }
        throw problem ?: NotFoundError("The map style describes no terrain")
    }
}
