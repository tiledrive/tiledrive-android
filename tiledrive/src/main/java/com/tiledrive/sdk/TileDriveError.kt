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

class ServiceUnavailableError(message: String, status: Int? = null, detail: Any? = null) :
    TileDriveError(message, status, detail)
