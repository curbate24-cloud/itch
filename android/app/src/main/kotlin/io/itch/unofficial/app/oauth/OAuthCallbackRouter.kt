package io.itch.unofficial.app.oauth

import java.net.URI
import java.util.Locale

/**
 * Pure Kotlin helper for routing incoming Android VIEW intents to [OAuthSessionManager].
 *
 * Responsibilities:
 * - Identify whether an intent action/URI targets this app's configured OAuth redirect endpoint
 *   without touching unrelated launcher or deep-link intents.
 * - Deduplicate repeated deliveries (e.g. configuration changes, rotation replay, or duplicate
 *   `onNewIntent` dispatches) using a bounded SHA-256 digest cache so raw callback URIs,
 *   authorization codes, and `state` values are never retained in memory.
 */
class OAuthCallbackRouter(
    private val config: OAuthConfig,
    private val maxRecentDigests: Int = DEFAULT_MAX_RECENT_DIGESTS,
) {
    init {
        require(maxRecentDigests > 0) { "maxRecentDigests must be positive." }
    }

    sealed class RouteDecision {
        /** Intent is unrelated to OAuth (e.g., `ACTION_MAIN` launcher start). */
        data object Ignore : RouteDecision()

        /** Exact duplicate of an already-dispatched callback URI digest. */
        data object Duplicate : RouteDecision()

        /** Valid redirect target candidate ready to pass to [OAuthSessionManager.handleCallbackUri]. */
        data class Dispatch(val rawUri: String) : RouteDecision() {
            override fun toString(): String = "Dispatch(rawUri=[REDACTED])"
        }
    }

    private val lock = Any()
    private val recentDigests = LinkedHashSet<String>()

    /**
     * Evaluates an incoming Android intent `(action, dataString, flags)`.
     *
     * Marks dispatched callback URIs as seen by SHA-256 digest atomically so duplicate
     * warm-start or rotation-replayed intents are safely suppressed. Intents launched from
     * Android's task history (`FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`) are always ignored.
     */
    fun evaluateIntent(action: String?, rawUri: String?, flags: Int = 0): RouteDecision {
        if ((flags and FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
            return RouteDecision.Ignore
        }
        if (action != ACTION_VIEW || rawUri.isNullOrBlank()) {
            return RouteDecision.Ignore
        }
        if (!matchesRedirectTarget(rawUri, config)) {
            return RouteDecision.Ignore
        }

        val digest = OAuthPkce.sha256Hex(rawUri)
        synchronized(lock) {
            if (recentDigests.contains(digest)) {
                return RouteDecision.Duplicate
            }
            while (recentDigests.size >= maxRecentDigests) {
                val oldest = recentDigests.iterator()
                if (oldest.hasNext()) {
                    oldest.next()
                    oldest.remove()
                } else {
                    break
                }
            }
            recentDigests.add(digest)
        }
        return RouteDecision.Dispatch(rawUri)
    }

    /**
     * Clears the in-memory digest cache (intended for deterministic tests or explicit teardown).
     */
    fun clear() {
        synchronized(lock) {
            recentDigests.clear()
        }
    }

    companion object {
        const val ACTION_VIEW = "android.intent.action.VIEW"
        const val FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY = 0x00100000
        const val DEFAULT_MAX_RECENT_DIGESTS = 32

        /**
         * Returns `true` only if [rawUri] targets the same scheme, host, and path prefix
         * as [config.redirectUri] (ignoring query parameters for routing so strict parameter
         * rejection happens inside [OAuthCallbackValidator]).
         */
        @JvmStatic
        fun matchesRedirectTarget(rawUri: String, config: OAuthConfig): Boolean {
            if (rawUri.any { it.code < 0x20 || it.code == 0x7F }) {
                return false
            }
            val expected = try {
                URI(config.redirectUri)
            } catch (_: Exception) {
                return false
            }
            val actual = try {
                URI(rawUri)
            } catch (_: Exception) {
                return false
            }

            val expectedScheme = expected.scheme?.lowercase(Locale.ROOT) ?: return false
            val actualScheme = actual.scheme?.lowercase(Locale.ROOT) ?: return false
            if (expectedScheme != actualScheme) {
                return false
            }

            val expectedHost = expected.host?.lowercase(Locale.ROOT).orEmpty()
            val actualHost = actual.host?.lowercase(Locale.ROOT).orEmpty()
            if (expectedHost != actualHost) {
                return false
            }

            val expectedPath = expected.rawPath.orEmpty()
            val actualPath = actual.rawPath.orEmpty()
            return expectedPath == actualPath
        }
    }
}
