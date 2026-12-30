package com.tiledrive.sdk

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A signed, expiring delivery token issued by TileDrive Cloud. */
internal class DeliveryToken private constructor(
    val value: String,
    val kind: String,
    /** Map ID for public maps, tileset ID for Community tilesets, grant for basemaps. */
    val subject: String,
    val expires: Long,
    /** Everything the token grants. A replacement must have the same identity. */
    val identity: String,
) {
    override fun toString(): String = "DeliveryToken($kind, expires=$expires)"

    companion object {
        const val PUBLIC_MAP = "hmd1"
        const val BASEMAP = "hbd1"
        const val COMMUNITY = "hcd1"

        private val NUMBER = Regex("[0-9]{1,18}")
        private val SIGNATURE = Regex("[0-9a-fA-F]{64}")

        fun parse(value: String?): DeliveryToken? {
            if (value == null || value.length > 256 || value.length < 70) return null
            val parts = value.split('.')
            val kind = parts[0]
            val valid = when (kind) {
                PUBLIC_MAP -> parts.size == 5
                BASEMAP -> parts.size == 6
                COMMUNITY -> parts.size == 5 || parts.size == 6
                else -> false
            }
            if (!valid || !SIGNATURE.matches(parts.last())) return null
            for (i in 1 until parts.size - 1) {
                if (kind == BASEMAP && i == 2) {
                    if (parts[i] !in setOf("m", "s", "ms")) return null
                } else if (!NUMBER.matches(parts[i])) {
                    return null
                }
            }
            val identity = parts.subList(0, parts.size - 1).filterIndexed { i, _ -> i != 3 }.joinToString(".")
            return DeliveryToken(value, kind, parts[2], parts[3].toLong(), identity)
        }
    }
}

/**
 * Keeps signed delivery URLs usable for as long as a client lives.
 *
 * TileDrive Cloud signs the URLs inside styles and TileJSON for 12 hours. This
 * class remembers the newest token for each grant and swaps it into outgoing
 * requests. The map keeps its style, camera, and overlays, and usage stays
 * attributed to the account that the original token named.
 */
internal class DeliveryRenewal(
    origin: String,
    basemapOrigin: String,
    private val canAuthenticate: Boolean,
    private val fetch: (url: HttpUrl, authenticate: Boolean) -> Issued,
) {
    /** Response of a document that may issue delivery tokens. */
    class Issued(val status: Int, val body: String, val serverTime: Long?)

    private class Grant(@Volatile var current: DeliveryToken) {
        @Volatile var lead: Long = MAX_LEAD
        @Volatile var issuer: HttpUrl? = null
        @Volatile var pending: CompletableFuture<DeliveryToken?>? = null
        @Volatile var retryAt: Long = 0
        @Volatile var failures: Int = 0
        @Volatile var renewedAt: Long = 0
        @Volatile var lastUsed: Long = 0
    }

    private val origin: HttpUrl? = origin.toHttpUrlOrNull()
    private val basemap: HttpUrl? = basemapOrigin.toHttpUrlOrNull()
    private val grants = ConcurrentHashMap<String, Grant>()
    private val listeners = CopyOnWriteArrayList<(TileDriveError) -> Unit>()

    /** Wall clock in seconds. Tests replace it to simulate expiry. */
    @Volatile var clock: () -> Long = { System.currentTimeMillis() / 1000 }
    @Volatile var followServerClock = true
    @Volatile private var skew = 0L

    private fun now(): Long = clock() + skew

    fun addListener(listener: (TileDriveError) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (TileDriveError) -> Unit) {
        listeners.remove(listener)
    }

    /** The delivery token carried by [url], when [url] is on the TileDrive origin. */
    fun tokenIn(url: HttpUrl): DeliveryToken? {
        val query = url.encodedQuery ?: return null
        if (!query.contains(PARAM) || !isTrusted(url)) return null
        return DeliveryToken.parse(url.queryParameter(PARAM))
    }

    private fun isTrusted(url: HttpUrl): Boolean =
        origin != null && url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port

    private fun canRenew(token: DeliveryToken): Boolean = token.kind == DeliveryToken.PUBLIC_MAP || canAuthenticate

    /**
     * Records tokens found in a document. [issuer] is the URL that issued them
     * when that URL was requested without a delivery token of its own.
     */
    fun observe(document: String, issuer: HttpUrl?, serverTime: Long?) {
        if (!document.contains("$PARAM=")) return
        val tokens = IN_DOCUMENT.findAll(document).mapNotNull { DeliveryToken.parse(it.groupValues[1]) }
            .distinctBy { it.value }.toList()
        if (tokens.isEmpty()) return
        if (issuer != null) learnClock(serverTime)
        val now = now()
        for (token in tokens) {
            val grant = grantFor(token, now)
            synchronized(grant) {
                if (token.expires > grant.current.expires) adopt(grant, token, now)
                if (issuer != null && token.kind != DeliveryToken.PUBLIC_MAP && isUsefulIssuer(issuer, token)) {
                    grant.issuer = issuer
                }
            }
        }
    }

    private fun isUsefulIssuer(url: HttpUrl, token: DeliveryToken): Boolean {
        val path = url.encodedPath
        // A listing is an expensive way to renew one tileset.
        return token.kind != DeliveryToken.COMMUNITY || path.contains("/${token.subject}/") || path.endsWith("/${token.subject}")
    }

    private fun learnClock(serverTime: Long?) {
        if (serverTime == null || !followServerClock) return
        val difference = serverTime - clock()
        skew = if (abs(difference) > CLOCK_TOLERANCE) difference else 0
    }

    private fun grantFor(token: DeliveryToken, now: Long): Grant {
        grants[token.identity]?.let { return it }
        if (grants.size >= MAX_GRANTS) {
            grants.entries.minByOrNull { it.value.lastUsed }?.let { grants.remove(it.key, it.value) }
        }
        val created = Grant(token)
        created.lastUsed = now
        created.lead = leadFor(token, now)
        return grants.putIfAbsent(token.identity, created) ?: created
    }

    private fun adopt(grant: Grant, token: DeliveryToken, now: Long) {
        grant.current = token
        grant.lead = leadFor(token, now)
        grant.failures = 0
        grant.retryAt = 0
    }

    /** Renews ten minutes early, or a quarter of the lifetime early for short-lived tokens. */
    private fun leadFor(token: DeliveryToken, now: Long): Long {
        val lifetime = token.expires - now
        return if (lifetime <= 0) MAX_LEAD else min(MAX_LEAD, max(1, lifetime / 4))
    }

    private fun isDue(grant: Grant, now: Long): Boolean = grant.current.expires - now <= grant.lead

    /** The token to send for [url] in place of [presented]. May block while a renewal runs. */
    fun current(presented: DeliveryToken, url: HttpUrl): DeliveryToken {
        val now = now()
        val grant = grantFor(presented, now)
        grant.lastUsed = now
        synchronized(grant) {
            if (presented.expires > grant.current.expires) adopt(grant, presented, now)
        }
        if (!isDue(grant, now) || !canRenew(presented)) return grant.current
        return renew(grant, grant.current, url, forced = false) ?: grant.current
    }

    /** A replacement for [rejected] after HTTP 401, or null when there is none. */
    fun replacement(rejected: DeliveryToken, url: HttpUrl): DeliveryToken? {
        val grant = grantFor(rejected, now())
        val latest = grant.current
        if (latest.value != rejected.value && latest.expires >= rejected.expires) return latest
        if (!canRenew(rejected)) return null
        return renew(grant, rejected, url, forced = true)
    }

    /** Renews every recently used token that is due. Called when an app returns to the foreground. */
    fun refreshDue() {
        val now = now()
        for (grant in grants.values) {
            val token = grant.current
            if (now - grant.lastUsed > IDLE_LIMIT || !isDue(grant, now) || !canRenew(token)) continue
            renew(grant, token, null, forced = false)
        }
    }

    fun hasGrants(): Boolean = grants.isNotEmpty()

    /** Test hook: replaces known tokens with ones the server rejects. Returns them. */
    internal fun invalidateForTest(): List<String> = grants.values.map { grant ->
        val token = grant.current
        val broken = DeliveryToken.parse(token.value.substringBeforeLast('.') + "." + "0".repeat(64))!!
        synchronized(grant) {
            grant.current = broken
            grant.renewedAt = 0
        }
        broken.value
    }

    internal fun tokensForTest(): List<DeliveryToken> = grants.values.map { it.current }

    private fun renew(grant: Grant, stale: DeliveryToken, url: HttpUrl?, forced: Boolean): DeliveryToken? {
        val future: CompletableFuture<DeliveryToken?>
        var owner = false
        synchronized(grant) {
            val latest = grant.current
            if (latest.value != stale.value) return latest
            val running = grant.pending
            if (running != null) {
                future = running
            } else {
                val now = now()
                if (now < grant.retryAt) return null
                // A token issued moments ago will not be improved by asking again.
                if (forced && grant.renewedAt != 0L && now - grant.renewedAt < MIN_INTERVAL) return null
                future = CompletableFuture()
                grant.pending = future
                owner = true
            }
        }
        if (!owner) {
            return try {
                future.get()
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } catch (error: ExecutionException) {
                null
            }
        }
        var fresh: DeliveryToken? = null
        var failure: TileDriveError? = null
        try {
            val outcome = obtain(grant, stale, url)
            fresh = outcome.first
            failure = outcome.second
        } catch (error: RuntimeException) {
            failure = TileDriveError(FAILURE)
        } finally {
            synchronized(grant) {
                val now = now()
                if (fresh != null) {
                    adopt(grant, fresh, now)
                    grant.renewedAt = now
                } else {
                    grant.failures++
                    grant.retryAt = now + min(MAX_BACKOFF, MIN_BACKOFF shl min(grant.failures - 1, 5))
                }
                grant.pending = null
            }
            future.complete(fresh)
        }
        if (fresh == null) {
            val error = failure ?: TileDriveError(FAILURE)
            for (listener in listeners) runCatching { listener(error) }
        }
        return fresh
    }

    private fun obtain(grant: Grant, stale: DeliveryToken, url: HttpUrl?): Pair<DeliveryToken?, TileDriveError?> {
        var status: Int? = null
        for (issuer in issuers(grant, stale, url)) {
            val issued = try {
                fetch(issuer, stale.kind != DeliveryToken.PUBLIC_MAP)
            } catch (error: IOException) {
                return null to TileDriveError("$FAILURE: network error", null, error.javaClass.simpleName)
            }
            if (issued.status !in 200..299) {
                status = issued.status
                // Other documents will not help while the server is limiting or failing.
                if (issued.status == 429 || issued.status >= 500) break
                continue
            }
            learnClock(issued.serverTime)
            val now = now()
            val fresh = IN_DOCUMENT.findAll(issued.body)
                .mapNotNull { DeliveryToken.parse(it.groupValues[1]) }
                .filter { it.identity == stale.identity && it.value != stale.value && it.expires >= stale.expires && it.expires > now }
                .maxByOrNull { it.expires }
            if (fresh != null) {
                if (stale.kind != DeliveryToken.PUBLIC_MAP) grant.issuer = issuer
                return fresh to null
            }
        }
        val message = if (status != null) "$FAILURE (HTTP $status)" else "$FAILURE: no replacement was issued"
        return null to when (status) {
            401 -> AuthenticationError(message, status)
            403 -> PermissionError(message, status)
            404 -> NotFoundError(message, status)
            429 -> RateLimitError(message, status)
            503 -> ServiceUnavailableError(message, status)
            else -> TileDriveError(message, status)
        }
    }

    private fun issuers(grant: Grant, token: DeliveryToken, url: HttpUrl?): List<HttpUrl> {
        val candidates = LinkedHashSet<HttpUrl>()
        fun add(base: HttpUrl?, path: String) {
            val built = base?.let { (it.toString().trimEnd('/') + path).toHttpUrlOrNull() }
            if (built != null && isTrusted(built)) candidates.add(built)
        }
        when (token.kind) {
            DeliveryToken.PUBLIC_MAP -> {
                add(origin, "/maps/${token.subject}/style.json")
                add(origin, "/api/public/view/maps/${token.subject}")
            }
            DeliveryToken.COMMUNITY -> {
                grant.issuer?.let { candidates.add(it) }
                add(origin, "/api/v1/tilesets/${token.subject}/tilejson")
                add(origin, "/api/public/view/tiles/${token.subject}")
                add(origin, "/api/v1/tilesets/${token.subject}/style.json")
            }
            DeliveryToken.BASEMAP -> {
                grant.issuer?.let { candidates.add(it) }
                val prefix = basemap?.encodedPath?.trimEnd('/')
                if (url != null && prefix != null && url.encodedPath.startsWith("$prefix/")) {
                    val path = url.encodedPath.substring(prefix.length)
                    RENDERED.find(path)?.let { add(basemap, "/tiles/rendered/${it.groupValues[1]}.json") }
                        ?: ARCHIVE.find(path)?.let { add(basemap, "/tiles/${it.groupValues[1]}.json") }
                    ELEVATION.find(path)?.let { add(basemap, "/elevation/${it.groupValues[1]}/terrain.json") }
                }
                add(basemap, "/ogc")
                add(basemap, "/ogc/collections")
            }
        }
        return candidates.toList()
    }

    companion object {
        const val PARAM = "delivery"
        const val MAX_LEAD = 600L
        const val MIN_BACKOFF = 15L
        const val MAX_BACKOFF = 300L
        const val MIN_INTERVAL = 30L
        private const val CLOCK_TOLERANCE = 60L
        private const val IDLE_LIMIT = 7 * 24 * 3600L
        private const val MAX_GRANTS = 512
        private const val FAILURE = "Could not renew signed delivery URLs"

        private val IN_DOCUMENT = Regex("""delivery=(h[bmc]d1\.[0-9a-z.]{60,250})""")
        private val RENDERED = Regex("""^/tiles/rendered/([^/]+/[^/]+)/""")
        private val ARCHIVE = Regex("""^/tiles/([^/.]+)/""")
        private val ELEVATION = Regex("""^/elevation/([^/]+)/""")

        /** Replaces the delivery token in [url] and leaves the rest of the query untouched. */
        fun withToken(url: HttpUrl, token: DeliveryToken): HttpUrl {
            val query = url.encodedQuery ?: return url
            val replaced = query.split('&').joinToString("&") {
                if (it.startsWith("$PARAM=")) "$PARAM=${token.value}" else it
            }
            return url.newBuilder().encodedQuery(replaced).build()
        }
    }
}
