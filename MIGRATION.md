# Migration

## From 0.1.2 to 0.2.0

Existing code compiles and runs unchanged. Update the dependency to `com.tiledrive:tiledrive-android:0.2.0`.

### Private tilesets

If you used a custom `OkHttpClient` only to add the `X-Spatial-Token` header, switch to the default client and register each token. The default client also renews signed delivery URLs.

```kotlin
val client = TileDriveClient(TileDriveConfig(url = "https://app.tiledrive.com", apiKey = token))
client.setTilesetToken(42, accessToken)
```

If your custom client added that header to every request, rotate the access token, because other hosts may have received it.

`setTilesetToken` requires the default HTTP client and throws `IllegalStateException` on a client created with your own `OkHttpClient`. MapLibre keeps private tiles in its disk cache and checks with the server before reusing them. See [Cached private tiles](README.md#cached-private-tiles).

### Large tiles

The lower memory use applies automatically. `onTileError` can now receive an error with a `null` status for a tile that does not fit in memory, so read `message` before you treat every such error as a lost connection. MapLibre still needs memory outside the Java heap to draw large tiles. See [Large tiles](README.md#large-tiles).

## From 0.1.1 to 0.1.2

- `loadPublishedMap(id)` moves to the camera saved with the map. Call `loadPublishedMap(id, applySavedCamera = false)` to keep your own camera.
- Prefer `addRasterTileset(sourceId, tilesetId)` over `addRasterTiles(sourceId, tileUrl)` for TileDrive tilesets.
- For a terrain tileset, call `enableTerrain(tilesetId = id)`.

## From 0.1.0 to 0.1.1

- The API token goes only to the origin of `TileDriveConfig.url`. If your 0.1.0 app loaded styles that reference third-party hosts, revoke and replace its token.
- `enableTerrain()` draws flat shaded relief, loads asynchronously, and no longer tilts the camera.
