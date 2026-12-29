# TileDrive Android SDK

Official Android SDK for TileDrive Cloud and self-hosted TileDrive installations. Version 0.1.0.

Map rendering uses [MapLibre Native for Android](https://github.com/maplibre/maplibre-native). This SDK does not include a proprietary renderer.

The SDK is licensed under the MIT License. See [LICENSE](LICENSE).

## Install

Maven Central publication of `com.tiledrive:tiledrive-android:0.1.0` is pending. After publication:

```kotlin
implementation("com.tiledrive:tiledrive-android:0.1.0")
```

Until that artifact is published, include this repository as a Gradle composite or Maven local build.

## Configure

```kotlin
val client = TileDriveClient(
    TileDriveConfig(
        url = "https://app.tiledrive.com",
        apiKey = BuildConfig.TILEDRIVE_API_TOKEN,
    )
)
```

Self-hosted:

```kotlin
TileDriveConfig(url = "https://maps.example.com", apiKey = token)
```

When Basemap Server is on a separate HTTPS origin, set `basemapUrl`.

The token needs `services:read` for Location APIs. Restrict tokens used in a mobile application. Prefer a backend proxy for privileged automation.

## Map

```kotlin
val map = TileDriveMap(client, mapView)
map.attach {
    map.loadBasemap("luxembourg", "light")
    map.moveCamera(49.6116, 6.1319, 12.0)
}
```

`loadPublishedMap(id)` loads `/maps/{id}/style.json`. `loadTileset(id)` loads the tileset Style JSON. Layer visibility, paint, 3D buildings, and terrain helpers call MapLibre Native.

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
client.location.staticMap("luxembourg", "light", query)
```

Unavailable optional services return HTTP 503. Geographic coverage is the dataset installed on that Basemap Server. See the TileDrive documentation for coverage requirements.

## Example

Open `example/` in Android Studio. The example loads a basemap, a published map, toggles a layer, requests 3D buildings and terrain, and calls the Location APIs. Pass `TILEDRIVE_URL`, `TILEDRIVE_API_TOKEN`, `TILEDRIVE_MAP_ID`, `TILEDRIVE_START=published`, `TILEDRIVE_LAT`, and `TILEDRIVE_LON` as intent extras when needed.
