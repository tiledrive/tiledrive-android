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
 * unless the application is a trusted internal tool. Leave it unset to load
 * public published maps anonymously.
 *
 * The token is sent only to the origin (scheme, host, and port) of [url]. It is
 * not sent to other hosts, including a [basemapUrl] on a different origin, and
 * it is not forwarded through cross-origin redirects.
 */
data class TileDriveConfig(
    val url: String,
    val apiKey: String? = null,
    val basemapUrl: String? = null,
    val timeoutMs: Long = 60_000,
) {
    val origin: String = url.trimEnd('/')
    val basemapOrigin: String = (basemapUrl ?: "$origin/basemap-svc").trimEnd('/')

    /** Keeps the API token out of logs. */
    override fun toString(): String {
        val key = if (apiKey.isNullOrBlank()) apiKey else "<redacted>"
        return "TileDriveConfig(url=$url, apiKey=$key, basemapUrl=$basemapUrl, timeoutMs=$timeoutMs)"
    }
}
