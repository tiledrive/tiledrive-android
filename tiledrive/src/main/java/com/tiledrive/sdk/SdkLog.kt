package com.tiledrive.sdk

import android.util.Log
import org.maplibre.android.log.Logger
import org.maplibre.android.log.LoggerDefinition

/** Writes SDK and MapLibre log messages to Logcat without credentials. */
internal object SdkLog : LoggerDefinition {
    @Volatile private var installed = false

    fun install() {
        if (installed) return
        installed = true
        Logger.setLoggerDefinition(this)
    }

    fun warn(tag: String, message: String) = w(tag, message)

    private fun write(priority: Int, tag: String?, message: String?, error: Throwable? = null) {
        var text = Redaction.redact(message.orEmpty())
        if (error != null) text += "\n" + Redaction.redact(Log.getStackTraceString(error))
        Log.println(priority, tag ?: "TileDrive", text)
    }

    override fun v(tag: String?, msg: String?) = write(Log.VERBOSE, tag, msg)
    override fun v(tag: String?, msg: String?, tr: Throwable?) = write(Log.VERBOSE, tag, msg, tr)
    override fun d(tag: String?, msg: String?) = write(Log.DEBUG, tag, msg)
    override fun d(tag: String?, msg: String?, tr: Throwable?) = write(Log.DEBUG, tag, msg, tr)
    override fun i(tag: String?, msg: String?) = write(Log.INFO, tag, msg)
    override fun i(tag: String?, msg: String?, tr: Throwable?) = write(Log.INFO, tag, msg, tr)
    override fun w(tag: String?, msg: String?) = write(Log.WARN, tag, msg)
    override fun w(tag: String?, msg: String?, tr: Throwable?) = write(Log.WARN, tag, msg, tr)
    override fun e(tag: String?, msg: String?) = write(Log.ERROR, tag, msg)
    override fun e(tag: String?, msg: String?, tr: Throwable?) = write(Log.ERROR, tag, msg, tr)
}
