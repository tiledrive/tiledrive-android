# TileDrive Android SDK

Official Android SDK for TileDrive Cloud and self-hosted TileDrive installations. Version 0.1.1.

Map rendering uses [MapLibre Native for Android](https://github.com/maplibre/maplibre-native). This SDK does not include a proprietary renderer.

The SDK is licensed under the MIT License. See [LICENSE](LICENSE). Changes are listed in [CHANGELOG.md](CHANGELOG.md).

## Install

The SDK has been published on [Maven Central](https://central.sonatype.com/artifact/com.tiledrive/tiledrive-android) since version 0.1.0 and requires Android API 24 or newer. Make sure your build includes the `google()` and `mavenCentral()` repositories, then add:

```kotlin
implementation("com.tiledrive:tiledrive-android:0.1.1")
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

The client sends the token only to the origin (scheme, host, and port) of `url`. Other hosts, including a `basemapUrl` on a different origin, do not receive it, and it is not forwarded through cross-origin redirects. TileDrive Cloud copies the token into URLs inside styles and API responses. The SDK removes it there and authenticates those URLs when they are requested through the SDK. If you supply your own `OkHttpClient`, that client is responsible for authentication.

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

`loadPublishedMap(id)` loads `/maps/{id}/style.json`. `loadTileset(id)` loads the tileset Style JSON. Layer visibility, paint, and 3D buildings helpers call MapLibre Native.

`addVectorTileset(sourceId, tilesetId, sourceLayer, layer)` adds a vector tileset and sets `sourceLayer` on the layer.

### Shaded relief

`enableTerrain(dataset)` adds flat shaded relief (hillshade) from an elevation dataset. MapLibre Native for Android does not render 3D terrain. The SDK reads the dataset's encoding and supports Terrarium and Mapbox. Terrarium is the preferred encoding and the Basemap Server default. List dataset IDs with `client.location.elevationDatasets()`.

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
| `skip` | Comma-separated checks to skip, such as `rest`, `coordinates`, `labels`, or a single call like `geolocate`. |

Use a device or an emulator with hardware graphics. With the emulator's SwiftShader OpenGL ES renderer, MapLibre Native can omit labels and draw seams in Mapbox-encoded relief.
