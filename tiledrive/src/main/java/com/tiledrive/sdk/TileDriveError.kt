package com.tiledrive.sdk

open class TileDriveError(
    message: String,
    val status: Int? = null,
    val detail: Any? = null,
) : Exception(message)

class AuthenticationError(message: String, status: Int? = null, detail: Any? = null) :
    TileDriveError(message, status, detail)

class PermissionError(message: String, status: Int? = null, detail: Any? = null) :
    TileDriveError(message, status, detail)

class NotFoundError(message: String, status: Int? = null, detail: Any? = null) :
    TileDriveError(message, status, detail)

class RateLimitError(message: String, status: Int? = null, detail: Any? = null) :
    TileDriveError(message, status, detail)

/**
 * A tile, or the TileJSON of a tile source, that failed to load.
 *
 * [url] has API tokens and signed delivery tokens removed. [z], [x], and [y]
 * are null when the failed request was for a source description.
 * [status] is null for network failures and for tiles that do not fit in memory.
 */
class TileLoadError(
    message: String,
    status: Int?,
    val url: String,
    val z: Int?,
    val x: Int?,
    val y: Int?,
) : TileDriveError(message, status)

class ServiceUnavailableError(message: String, status: Int? = null, detail: Any? = null) :
    TileDriveError(message, status, detail)
