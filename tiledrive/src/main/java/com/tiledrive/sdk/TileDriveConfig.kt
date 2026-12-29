package com.tiledrive.sdk

/**
 * Connection settings for TileDrive Cloud or a self-hosted installation.
 *
 * [url] is the TileDrive origin, for example `https://app.tiledrive.com`.
 * [basemapUrl] defaults to `{url}/basemap-svc`. Set it when Basemap Server is
 * published on a separate HTTPS origin.
 *
 * [apiKey] is a REST API token (`sct_...`) with the scopes the application needs.
 * Restrict the token. Do not ship administrator or write tokens in a store build
 * unless the application is a trusted internal tool.
 */
data class TileDriveConfig(
    val url: String,
    val apiKey: String? = null,
    val basemapUrl: String? = null,
    val timeoutMs: Long = 60_000,
) {
    val origin: String = url.trimEnd('/')
    val basemapOrigin: String = (basemapUrl ?: "$origin/basemap-svc").trimEnd('/')
}
