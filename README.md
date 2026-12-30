# TileDrive Android SDK

Official Android SDK for TileDrive Cloud and self-hosted TileDrive installations. Version 0.2.0.

Map rendering uses [MapLibre Native for Android](https://github.com/maplibre/maplibre-native). This SDK does not include a proprietary renderer.

The SDK is licensed under the MIT License. See [LICENSE](LICENSE). Changes are listed in [CHANGELOG.md](CHANGELOG.md). See [MIGRATION.md](MIGRATION.md) when upgrading.

## Install

The SDK has been published on [Maven Central](https://central.sonatype.com/artifact/com.tiledrive/tiledrive-android) since version 0.1.0 and requires Android API 24 or newer. Make sure your build includes the `google()` and `mavenCentral()` repositories, then add:

```kotlin
implementation("com.tiledrive:tiledrive-android:0.2.0")
```

Gradle also resolves MapLibre Native, OkHttp, and Kotlin coroutines.

## Configure

```kotlin
val client = TileDriveClient(
    TileDriveConfig(
        url = "https://app.tiledrive.com",
        apiKey = token,
    )
)
```

Self-hosted:

```kotlin
TileDriveConfig(url = "https://maps.example.com", apiKey = token)
```

When Basemap Server is on a separate HTTPS origin, set `basemapUrl`.

The token needs `services:read` for Location APIs. Restrict tokens used in a mobile application. Prefer a backend proxy for privileged automation.

The client sends the token only to the origin (scheme, host, and port) of `url`. Other hosts, including a `basemapUrl` on a different origin, do not receive it, and it is not forwarded through cross-origin redirects. Private tileset tokens, signed URL renewal, and large tile handling need the default HTTP client. See [Custom HTTP clients](#custom-http-clients).

### Private tilesets

A private tileset has its own access token, which TileDrive returns once as `access_token` when the tileset is published or its token is rotated. An API token alone does not open a private tileset. Give the access token to the client before you load the tileset:

```kotlin
client.setTilesetToken(42, accessToken)
map.loadTileset(42)

client.removeTilesetToken(42) // Stops sending it.
```

- Private tileset tokens need the default HTTP client. Create the client with `TileDriveClient(config)` and omit `httpClient`.
- The token works with `loadTileset`, `addVectorTileset`, `addRasterTileset`, `enableTerrain`, `enableStyleTerrain`, and requests made through `client.http`. `tilesetTileJson(id)` and `tilesetStyleJson(id)` also work without an API token.
- The SDK sends it in the `X-Spatial-Token` header, only to the tile, raster, and OGC routes of that tileset on the origin of `url`. Other hosts and cross-origin redirects never receive it.
- Signed delivery URLs, such as those in public maps, are sent without it and keep renewing as usual. You can add a private tileset on top of a public map.
- The SDK keeps the token in memory and removes it from logs and error messages. Store it with the Android Keystore if your app needs it again.
- Calling `setTilesetToken` again replaces the token. It throws `IllegalArgumentException` when the ID is not a number or the token is empty or invalid.
- TileDrive answers HTTP 404 when the token is missing or wrong, so a rejected token appears as a `NotFoundError`. `onTileError` reports this for the description of a private tileset.

### Cached private tiles

- MapLibre Native keeps the tiles it loads, including private tiles, in its disk cache inside the app's private storage. The cache holds tile content. It does not hold the access token.
- The SDK marks each response fetched with a private tileset token so that MapLibre asks the server again before it reuses the cached copy. Cached private tiles are therefore unavailable offline, and reopening them sends requests to the server.
- `removeTilesetToken` stops sending the token. Tiles already drawn stay on screen until the style reloads, and cached copies stay on disk.
- To delete cached copies, for example at sign-out, remove the token, load another style or close the map, and clear the cache. This also removes cached public tiles.

```kotlin
client.removeTilesetToken(42)
OfflineManager.getInstance(context).clearAmbientCache(object : OfflineManager.FileSourceCallback {
    override fun onSuccess() {}
    override fun onError(message: String) {}
})
```

### Signed delivery URLs

TileDrive Cloud signs the tile URLs inside styles and TileJSON with a `delivery` parameter that expires after 12 hours. The SDK renews these URLs automatically:

- A URL is renewed shortly before it expires, and once more when the server rejects it with HTTP 401.
- Concurrent requests share one renewal. When the app returns to the foreground, URLs that expired in the background are renewed.
- Renewal changes only outgoing requests. The style, camera, and overlays stay in place.
- The replacement always covers the same account and map or tileset. Usage on a public map stays attributed to the map's owner, and public maps renew without an API token.
- When renewal fails, `onMapError` is called and the SDK waits before trying again.

API responses still contain signed URLs, so request them through the SDK. If a server embeds the API token itself in a URL, the SDK removes it.

The SDK removes API tokens and signed delivery tokens from its log output, from MapLibre log output, and from error messages. It does this by installing its own MapLibre logger.

### Custom HTTP clients

Use the default client, `TileDriveClient(config)`, for private tilesets, automatic renewal, and lower memory use with large tiles. `TileDriveClient(config, httpClient)` sends requests through your `OkHttpClient` and adds no authentication or renewal to it. With a custom client:

- The SDK does not attach `apiKey` and does not remove an API token that a server embeds in URLs.
- Signed delivery URLs are not renewed before expiry, after an HTTP 401, or when the app resumes. On TileDrive Cloud, new tiles stop loading once the URLs expire after 12 hours.
- `setTilesetToken` throws `IllegalStateException`. The SDK does not mark private tiles for revalidation, so MapLibre may reuse cached copies.
- Tiles load through MapLibre's default path, which uses more memory for large tiles. `maxTileBytes` has no effect.
- Your client is responsible for keeping credentials on trusted origins and out of its own logs, including those of `HttpLoggingInterceptor`.

`onMapError` and `onTileError` still report failed requests made through a custom client.

## Map

Call `TileDriveMap.initialize(context)` before creating a `MapView`.

```kotlin
val map = TileDriveMap(client, mapView)
map.attach {
    map.loadBasemap("planet", "light")
    map.moveCamera(49.6116, 6.1319, 12.0)
}
```

`planet` is the archive on TileDrive Cloud. Use your own archive name on a self-hosted installation.

`loadPublishedMap(id)` loads `/maps/{id}/style.json` and moves to the camera saved with the map. Public maps load without an API token. To keep the current camera, call `loadPublishedMap(id, applySavedCamera = false)`.

`loadTileset(id)` loads the tileset Style JSON. `setLayerVisible` and `setLayerPaint` call MapLibre Native.

`enable3dBuildings()` finds the building source and source layer in the current style, including those of published maps. Pass `sourceId` and `sourceLayer` to choose them yourself.

### Several maps in one app

MapLibre Native uses one network client for every map in the process. `attach` installs the client of that `TileDriveMap`, which replaces the client installed earlier by another map or by your app.

- All maps then load through the client of the map attached last, with its API token, its private tileset tokens, and its renewed URLs. Share one `TileDriveClient` between maps shown at the same time.
- Maps that share a `TileDriveClient` each receive the same tile errors and renewal failures. When maps use different clients, only maps of the client attached last receive tile errors.
- Calling `HttpRequestUtil.setOkHttpClient` after `attach` turns off authentication, renewal, tile error reporting, and large tile handling for maps.
- The first `attach` replaces the MapLibre logger for the whole process. A logger installed afterward with `Logger.setLoggerDefinition` receives unfiltered MapLibre messages.
- Renewal on resume follows the `Activity` that created the `MapView`. If that context is not an `Activity`, expired URLs are renewed on the next request.

### Errors

```kotlin
map.onMapError = { error -> }   // Style, renewal, overlay, and relief failures.
map.onTileError = { error -> }  // error.status, error.url, error.z, error.x, error.y
```

Both callbacks run on the main thread. `status` is the HTTP status, or `null` for a network failure or a tile that does not fit in memory. Tiles that return HTTP 404 are treated as empty and are not reported. Without `onMapError`, failures are written to Logcat.

### Tilesets

`addVectorTileset(sourceId, tilesetId, sourceLayer, layer)` adds a vector tileset and sets `sourceLayer` on the layer.

`addRasterTileset` adds a GeoTIFF, raster PMTiles, or Community raster tileset. It uses the tile URLs, tile size, zoom limits, bounds, and attribution that TileDrive advertises.

```kotlin
map.addRasterTileset("imagery", 80, onLoaded = { }, onError = { error -> })
```

`addRasterTiles(sourceId, tileUrl)` adds 256-pixel tiles from a URL template.

### Large tiles

Some dense vector tiles are tens of megabytes once decompressed. The SDK loads tiles from the TileDrive origin with one copy of each tile on the Java heap, and it decompresses tiles of 2 MiB or more one at a time. Every feature and attribute is passed to MapLibre.

A tile that does not fit in memory is skipped and reported to `onTileError` and Logcat. To set your own ceiling, give `maxTileBytes` a limit in decompressed bytes. The default, `0`, sets no limit.

```kotlin
client.maxTileBytes = 64L * 1024 * 1024
```

These limits remain:

- Each tile still needs at least its full decompressed size on the Java heap while it loads. In testing, a 52 MB vector tile added about 62 MB to the heap.
- MapLibre needs further memory outside the Java heap to draw a tile. In testing, the same 52 MB tile added about 90 MB of native memory at its peak and kept about 58 MB. Several large tiles on screen together add up and can exhaust memory on a low-memory device.
- The SDK reports only memory failures that occur while it loads a tile. It cannot catch a failure inside MapLibre's native renderer.
- MapLibre does not retry a tile that failed for lack of memory or exceeded `maxTileBytes`. That area stays empty until the tile is requested again, for example after the style reloads.
- Loading large tiles one at a time can make a view with several of them take longer to fill.
- This handling applies only to tiles from the origin of `url`, loaded through the default client. If your app installs its own `ModuleProvider` with `MapLibre.setModuleProvider`, the SDK leaves it in place and tiles load through MapLibre's default path.

If your app shows very dense tilesets on low-memory devices, set `maxTileBytes` and handle `onTileError`.

### Shaded relief

The relief methods add flat shaded relief (hillshade). MapLibre Native for Android does not render 3D terrain. The SDK supports the Terrarium and Mapbox encodings. Terrarium is the preferred encoding and the Basemap Server default.

```kotlin
map.enableTerrain(tilesetId = 76) // A terrain tileset, such as a Community Terrain RGB tileset.
map.enableStyleTerrain()          // Terrain described by the current style.
```

Both apply the advertised encoding, tile size, zoom limits, bounds, and attribution, and accept `exaggeration`, `onLoaded`, and `onError`. `enableStyleTerrain()` reads the `tiledrive:terrain` metadata and `raster-dem` sources of the style.

`enableTerrain(dataset)` uses a Basemap Server elevation dataset. List dataset IDs with `client.location.elevationDatasets()`. A numeric dataset ID that Basemap Server does not know is tried as a terrain tileset.

```kotlin
map.enableTerrain(
    datasetId,
    exaggeration = 0.5f,
    encoding = null, // Use the encoding the dataset advertises.
    onLoaded = { encoding -> },
    onError = { error -> },
)
map.disableTerrain()
```

## Location APIs

```kotlin
client.location.geocode("Luxembourg")
client.location.reverse(49.6116, 6.1319)
client.location.directions(body)
client.location.isochrones(body)
client.location.matrix(body)
client.location.optimize(body)
client.location.elevation(49.6116, 6.1319)
client.location.geolocate("1.1.1.1")
client.location.transform(body)
client.location.staticMap("planet", "light", query)
```

Unavailable optional services return HTTP 503. Geographic coverage is the dataset installed on that Basemap Server. See the TileDrive documentation for coverage requirements.

## Example

Open `example/` in Android Studio. The example loads a basemap, a published map, toggles a layer, requests 3D buildings and shaded relief, and calls the Location APIs. Pass `TILEDRIVE_URL`, `TILEDRIVE_API_TOKEN`, `TILEDRIVE_ARCHIVE`, `TILEDRIVE_STYLE`, `TILEDRIVE_MAP_ID`, `TILEDRIVE_START=published`, `TILEDRIVE_LAT`, `TILEDRIVE_LON`, and `TILEDRIVE_TERRAIN` as intent extras when needed.

## Tests

```bash
./gradlew :tiledrive:testReleaseUnitTest :tiledrive:verifyPublishedDependencies
./gradlew :tiledrive:connectedDebugAndroidTest
```

The instrumented tests use local servers. To add live acceptance tests, install the test APK and pass instrumentation arguments. The installation must require a token. The token needs `services:read`, `account:read`, `maps:read`, and `tilesets:read`.

```bash
./gradlew :tiledrive:installDebugAndroidTest
adb shell am instrument -w \
  -e tiledriveUrl https://maps.example.com -e tiledriveToken sct_... \
  -e archive planet -e mapLat 49.6116 -e mapLon 6.1319 \
  -e tilesetId 1 -e sourceLayer parcels \
  com.tiledrive.sdk.test/androidx.test.runner.AndroidJUnitRunner
```

| Argument | Purpose |
| --- | --- |
| `tiledriveTokenFile` | Reads the token from a file in `/sdcard/Android/data/com.tiledrive.sdk.test/files/` instead of `tiledriveToken`. |
| `locationLat`, `locationLon`, `place` | Area and search text for the Location APIs. The default is Luxembourg. Use `_` for spaces in `place`. |
| `dataset`, `reliefLat`, `reliefLon` | Elevation dataset and area for shaded relief. The default is a dataset that covers the test area. |
| `tilesetId`, `sourceLayer`, `tilesetLat`, `tilesetLon`, `tilesetZoom` | Optional polygon tileset for the vector test. |
| `mapId` | Optional published map for the saved camera, 3D buildings, and renewal test. |
| `terrainTilesetId`, `terrainLat`, `terrainLon` | Optional terrain tileset and area for the relief test. |
| `rasterTilesetId`, `rasterLat`, `rasterLon`, `rasterZoom` | Optional raster tileset and area for the overlay test. |
| `largeTiles` | Optional directory in the test app's files directory with gzip-compressed tiles named `{tileset}_{z}_{x}_{y}_{layer}.gz`. Measures memory use and rendering. Add `-e legacy true` to measure MapLibre's default path only, or `-e legacy false` to measure the SDK's path only. Add `-e largeTilesLive true` with `tiledriveUrl` and `tiledriveTokenFile` to also load those tiles from the server. |
| `skip` | Comma-separated checks to skip, such as `rest`, `coordinates`, `labels`, `renewal`, or a single call like `geolocate`. |

Use a device or an emulator with hardware graphics. With the emulator's SwiftShader OpenGL ES renderer, MapLibre Native can omit labels and draw seams in Mapbox-encoded relief.
