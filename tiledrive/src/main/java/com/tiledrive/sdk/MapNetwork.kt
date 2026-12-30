package com.tiledrive.sdk

import org.maplibre.android.MapLibre
import org.maplibre.android.ModuleProvider
import org.maplibre.android.ModuleProviderImpl
import org.maplibre.android.http.HttpRequest
import org.maplibre.android.http.HttpResponder
import org.maplibre.android.module.http.HttpRequestImpl
import org.maplibre.android.module.http.HttpRequestUtil

/**
 * Connects MapLibre to a [TileDriveClient].
 *
 * MapLibre's own request class still builds each request and handles failures.
 * This wrapper only remembers where the response goes, so that [TileLoader] can
 * hand over a tile without another copy. A client that the application installs
 * later with `HttpRequestUtil.setOkHttpClient` works as before.
 */
internal object MapNetwork {
    private val current = ThreadLocal<TileReceiver?>()

    val receiver: () -> TileReceiver? = { current.get() }

    @Synchronized
    fun install(client: TileDriveClient) {
        val provider = MapLibre.getModuleProvider()
        if (provider.javaClass == ModuleProviderImpl::class.java) MapLibre.setModuleProvider(Provider(provider))
        HttpRequestUtil.setOkHttpClient(client.tileLoader ?: client.mapHttp)
    }

    private class Provider(private val base: ModuleProvider) : ModuleProvider by base {
        override fun createHttpRequest(): HttpRequest {
            val request = base.createHttpRequest()
            return if (request.javaClass == HttpRequestImpl::class.java) Wrapped(request) else request
        }
    }

    private class Wrapped(private val base: HttpRequest) : HttpRequest by base {
        override fun executeRequest(
            httpRequest: HttpResponder,
            nativePtr: Long,
            resourceUrl: String,
            dataRange: String,
            etag: String,
            modified: String,
            offlineUsage: Boolean,
        ) {
            // MapLibre creates the call on this thread before returning.
            current.set(
                TileReceiver { response, body ->
                    httpRequest.onResponse(
                        response.code,
                        response.header("ETag"),
                        response.header("Last-Modified"),
                        response.header("Cache-Control"),
                        response.header("Expires"),
                        response.header("Retry-After"),
                        response.header("x-rate-limit-reset"),
                        body,
                    )
                },
            )
            try {
                base.executeRequest(httpRequest, nativePtr, resourceUrl, dataRange, etag, modified, offlineUsage)
            } finally {
                current.remove()
            }
        }
    }
}
