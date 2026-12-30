package com.tiledrive.sdk

import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.GzipSource
import okio.buffer
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Receives a complete response. The receiver copies [body] before returning. */
internal fun interface TileReceiver {
    fun receive(response: Response, body: ByteArray)
}

/** A tile that could not be held in memory. */
internal class TileMemoryException(message: String) : IOException(message)

/**
 * Loads tiles for MapLibre with one copy of each tile on the Java heap.
 *
 * MapLibre needs decompressed tiles. OkHttp decompresses gzip responses into a
 * buffer of unknown length and then copies that buffer into an array, so each
 * tile occupies the heap twice, and several tiles load at once. This loader
 * keeps the compressed bytes, measures the decompressed size, and decompresses
 * straight into the array that MapLibre receives. Large tiles take turns.
 *
 * Every tile is delivered complete. A tile that does not fit in memory fails
 * with an explicit error.
 */
internal class TileLoader(
    private val client: Call.Factory,
    private val handles: (HttpUrl) -> Boolean,
    private val report: (MapFailure) -> Unit,
    private val receiver: () -> TileReceiver?,
) : Call.Factory {
    /** Largest decompressed tile in bytes. Zero means no fixed limit. */
    @Volatile var limit: Long = 0

    /** Test hook that sees the compressed and decompressed size of each tile. */
    @Volatile var observer: ((HttpUrl, Long, Long) -> Unit)? = null

    override fun newCall(request: Request): Call {
        val target = receiver()
        if (target == null || !accepts(request)) return client.newCall(request)
        val compressed = request.newBuilder().header("Accept-Encoding", "gzip").build()
        return TileCall(client.newCall(compressed), target)
    }

    private fun accepts(request: Request): Boolean {
        if (request.method != "GET" || request.header("Range") != null || request.header("Accept-Encoding") != null) return false
        val path = request.url.encodedPath
        if (path.endsWith(".json") || path.endsWith(".geojson")) return false
        return TileCoordinates.parse(path) != null && handles(request.url)
    }

    private inner class TileCall(private val call: Call, private val target: TileReceiver) : Call by call {
        override fun clone(): Call = TileCall(call.clone(), target)

        override fun execute(): Response = decoded(call.execute())

        override fun enqueue(responseCallback: Callback) {
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = responseCallback.onFailure(call, e)

                override fun onResponse(call: Call, response: Response) {
                    val body = response.body
                    if (response.code != 200 || body == null) {
                        responseCallback.onResponse(call, decoded(response))
                        return
                    }
                    deliver(call, response, body, target, responseCallback)
                }
            })
        }
    }

    /** Restores transparent decompression for responses that MapLibre reads itself. */
    private fun decoded(response: Response): Response {
        val body = response.body ?: return response
        if (!isGzip(response)) return response
        return response.newBuilder()
            .removeHeader("Content-Encoding")
            .removeHeader("Content-Length")
            .body(GzipSource(body.source()).buffer().asResponseBody(body.contentType(), -1))
            .build()
    }

    private fun isGzip(response: Response) = "gzip".equals(response.header("Content-Encoding"), ignoreCase = true)

    private fun deliver(call: Call, response: Response, body: ResponseBody, target: TileReceiver, callback: Callback) {
        var held = false
        var size = -1L
        try {
            val wire = Buffer()
            val gzip = isGzip(response)
            val bytes: ByteArray
            var received = body.contentLength()
            try {
                val length = received
                if (!gzip && length >= 0) {
                    size = length
                    check(size)
                    held = enter(call, size)
                    bytes = readExactly(body.source(), size)
                } else {
                    val source = body.source()
                    while (source.read(wire, CHUNK) != -1L) check(wire.size)
                    received = wire.size
                    size = if (gzip) inflatedSize(wire) { check(it) } else wire.size
                    check(size)
                    held = enter(call, size)
                    bytes = if (gzip) inflate(wire, size) else readExactly(wire, size)
                }
            } finally {
                wire.clear()
                runCatching { response.close() }
            }
            observer?.invoke(call.request().url, received, size)
            if (!call.isCanceled()) target.receive(response, bytes)
        } catch (error: TileMemoryException) {
            fail(call, callback, error)
        } catch (error: OutOfMemoryError) {
            val what = if (size >= 0) "tile of ${megabytes(size)}" else "tile"
            fail(call, callback, TileMemoryException("not enough memory for $what"))
        } catch (error: IOException) {
            callback.onFailure(call, error)
        } finally {
            if (held) gate.release()
        }
    }

    private fun fail(call: Call, callback: Callback, error: TileMemoryException) {
        if (!call.isCanceled()) report(MapFailure(call.request().url, null, error.message))
        // A plain IOException is permanent for MapLibre, so it does not retry in a loop.
        callback.onFailure(call, IOException(error.message))
    }

    private fun check(size: Long) {
        val max = limit
        if (max > 0 && size > max) throw TileMemoryException("tile of ${megabytes(size)} exceeds the limit of ${megabytes(max)}")
        if (size > Int.MAX_VALUE - 64) throw TileMemoryException("tile of ${megabytes(size)} is too large")
    }

    /** Waits for a turn when the tile is large. Returns true when a turn was taken. */
    private fun enter(call: Call, size: Long): Boolean {
        if (size < LARGE) return false
        try {
            while (!gate.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                if (call.isCanceled()) throw IOException("Canceled")
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Canceled")
        }
        if (call.isCanceled()) {
            gate.release()
            throw IOException("Canceled")
        }
        return true
    }

    companion object {
        private const val CHUNK = 64L * 1024
        const val LARGE = 2L * 1024 * 1024

        /** Shared by every client, because they share one heap. */
        private val gate = Semaphore(1, true)

        fun megabytes(bytes: Long): String = String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1_000_000.0)

        /**
         * Decompresses every member of a gzip stream. Okio's GzipSource rejects
         * streams with more than one member.
         */
        private fun gunzip(wire: Buffer): InputStream {
            val input = object : InputStream() {
                override fun read(): Int = if (wire.exhausted()) -1 else wire.readByte().toInt() and 0xff
                override fun read(b: ByteArray, off: Int, len: Int): Int = if (len == 0) 0 else wire.read(b, off, len)
                // GZIPInputStream looks for another member only when bytes are available.
                override fun available(): Int = wire.size.toInt()
            }
            return GZIPInputStream(input, 16 * 1024)
        }

        /** Counts decompressed bytes without keeping them. The gzip trailer alone is not reliable. */
        fun inflatedSize(wire: Buffer, progress: (Long) -> Unit = {}): Long {
            val scratch = ByteArray(CHUNK.toInt())
            var total = 0L
            gunzip(wire.clone()).use { source ->
                while (true) {
                    val read = source.read(scratch)
                    if (read == -1) break
                    total += read
                    progress(total)
                }
            }
            return total
        }

        fun inflate(wire: Buffer, size: Long): ByteArray = gunzip(wire).use { source ->
            val bytes = ByteArray(size.toInt())
            var offset = 0
            while (offset < bytes.size) {
                val read = source.read(bytes, offset, bytes.size - offset)
                if (read == -1) throw IOException("Unexpected end of tile")
                offset += read
            }
            if (source.read() != -1) throw IOException("Tile is longer than declared")
            bytes
        }

        fun readExactly(source: BufferedSource, size: Long): ByteArray {
            val bytes = ByteArray(size.toInt())
            var offset = 0
            while (offset < bytes.size) {
                val read = source.read(bytes, offset, bytes.size - offset)
                if (read == -1) throw IOException("Unexpected end of tile")
                offset += read
            }
            if (!source.exhausted()) throw IOException("Tile is longer than declared")
            return bytes
        }
    }
}
