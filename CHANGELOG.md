# Changelog

## 0.2.0

### Added

- `TileDriveClient.setTilesetToken(tilesetId, token)` and `removeTilesetToken(tilesetId)` for private tilesets that require the `X-Spatial-Token` header. They work with styles, vector and raster overlays, and shaded relief, with or without an API token.
- `TileDriveClient.maxTileBytes` sets an optional limit on the decompressed size of a tile.

### Security

- Each private tileset token is sent only to the delivery routes of its own tileset on the configured origin. It is dropped when a redirect leaves that origin, is never sent with a signed delivery URL, and is removed from logs and error messages.
- An `X-Spatial-Token` header that the caller sets on a request through `client.http` is removed before the request leaves the configured origin.
- MapLibre asks the server again before it reuses a cached private tile.

### Fixed

- Large vector tiles use less Java heap. The SDK keeps one copy of each tile and decompresses large tiles one at a time.
- A tile that does not fit in memory is reported to `onTileError` and Logcat. Previously it could crash the app.
- Gzip responses made of several members are decompressed completely.

## 0.1.2

### Fixed

- Signed delivery URLs from TileDrive Cloud are renewed before they expire and after an HTTP 401, so maps keep loading in long-running and backgrounded apps. Renewal keeps the camera, overlays, authentication, and public map usage attribution.
- API tokens and signed delivery tokens are removed from SDK logs, MapLibre logs, and error messages.
- `loadPublishedMap()` applies the camera saved with the map. Pass `applySavedCamera = false` to keep the current camera.
- `enable3dBuildings()` finds the building source in the current style, so it works on published maps.

### Added

- `enableTerrain(tilesetId)` for terrain tilesets and `enableStyleTerrain()` for terrain described by a style. Both honor the advertised encoding and tile size.
- `addRasterTileset()` adds a raster overlay by tileset ID with its advertised URLs, tile size, zoom limits, bounds, and attribution.
- `onMapError`, `onTileError`, and `TileLoadError` report map and tile loading failures.

### Changed

- A numeric dataset ID passed to `enableTerrain()` falls back to the terrain tileset with that ID when Basemap Server does not know it.
- The SDK installs a MapLibre logger that removes credentials.

## 0.1.1

### Security

- The API token is sent only to the origin (scheme, host, and port) of `TileDriveConfig.url`. Version 0.1.0 sent it to every host the map contacted. If a 0.1.0 app loaded styles that reference third-party hosts, revoke and replace its token.
- The token is dropped when a redirect leaves that origin and is not restored later in the same redirect chain.
- `TileDriveConfig.toString()` no longer includes the token.
- TileDrive Cloud copies the API token into the URLs inside styles, TileJSON, and tileset listings. The SDK removes it from those URLs, so it does not reach MapLibre logs, the map cache, or API responses. These URLs work when requested through the SDK.
- Error messages from the client no longer include the token.

### Fixed

- Community tilesets on TileDrive Cloud load with an API token.
- `enableTerrain()` reads the dataset's terrain encoding and supports Terrarium and Mapbox. Terrarium is preferred and is used when a dataset advertises no encoding. `enableTerrain()` also applies the dataset's zoom range, bounds, and attribution.
- `addVectorTileset()` applies its `sourceLayer` argument to the layer.
- `kotlinx-coroutines-android` is published as a compile dependency, so consumers can call suspend functions without declaring it.
- A custom `OkHttpClient` no longer receives the internal `X-TileDrive-Skip-Auth` header.

### Changed

- Requests to a `basemapUrl` on a different origin from `url` no longer carry the token.
- `enableTerrain()` draws shaded relief only. It loads asynchronously, no longer tilts the camera, and replaces relief from a different dataset. `exaggeration` defaults to `0.5` and is clamped to the range 0 to 1.
- Added an `enableTerrain()` overload with `encoding`, `onLoaded`, and `onError`, and added `disableTerrain()`.
- `addVectorTileset()` throws `IllegalArgumentException` for a layer type that has no source layer.

## 0.1.0

Published to Maven Central on 30 December 2026 as `com.tiledrive:tiledrive-android:0.1.0`.

Initial official Android SDK for TileDrive Cloud and self-hosted installations. Map rendering uses MapLibre Native. Location APIs cover geocoding, reverse geocoding, routing, isochrones, distance matrix, route optimization, elevation, IP geolocation, coordinate transformation, and static maps. Tile, style, and glyph requests drop cache validators so MapLibre Native receives full tile bodies from TileDrive. The SDK is MIT licensed.
