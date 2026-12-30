package com.tiledrive.sdk

import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArraySet

/** Removes API tokens and signed delivery tokens from text that may be logged. */
internal object Redaction {
    const val MASK = "<redacted>"

    private val secrets = CopyOnWriteArraySet<String>()

    private val delivery = Regex("""\bh[bmc]d1\.[0-9A-Za-z_.-]*[0-9A-Za-z_-]""")
    private val apiToken = Regex("""\bsct_[0-9A-Za-z_-]+""")
    private val parameter = Regex(
        """((?:^|[?&;(\s"']|&amp;|\\u0026|%26|%3F)(?:delivery|key|token|access_token|api_key|apikey)(?:=|%3D))[^&\s"'<>\\)#]+""",
        RegexOption.IGNORE_CASE,
    )
    private val bearer = Regex("""(\bBearer\s+)[^\s"'<>]+""", RegexOption.IGNORE_CASE)
    private val spatial = Regex("""(\bX-Spatial-Token["']?\s*[:=]\s*["']?)[^\s"'<>,;]+""", RegexOption.IGNORE_CASE)

    /** Remembers a configured token, whatever its format. */
    fun register(secret: String?) {
        if (secret.isNullOrBlank() || secret.length < 4) return
        secrets.add(secret)
        secrets.add(URLEncoder.encode(secret, "UTF-8"))
    }

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        for (secret in secrets) if (out.contains(secret)) out = out.replace(secret, MASK)
        if (out.contains("d1.")) out = delivery.replace(out, MASK)
        if (out.contains("sct_")) out = apiToken.replace(out, MASK)
        if (out.contains('=') || out.contains("%3", ignoreCase = true)) {
            out = parameter.replace(out) { it.groupValues[1] + MASK }
        }
        if (out.contains("bearer", ignoreCase = true)) out = bearer.replace(out) { it.groupValues[1] + MASK }
        if (out.contains("spatial-token", ignoreCase = true)) out = spatial.replace(out) { it.groupValues[1] + MASK }
        return out
    }
}
