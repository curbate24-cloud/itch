package io.itch.unofficial.app.browser

import java.net.URI
import java.util.Locale

/**
 * Pure JVM-testable security and URL routing policy for the isolated Android
 * in-app itch.io browser ([ItchBrowserActivity]).
 *
 * Guarantees:
 * - Only `https://` (or `http://` upgraded to `https://` for itch.io hosts) is loaded in-app.
 * - Dangerous schemes (`file:`, `content:`, `javascript:`, `data:`, `blob:`, `intent:`,
 *   `itch:`) are always blocked so arbitrary pages can never forge OAuth callbacks or
 *   read app-private storage.
 * - Top-level navigation stays scoped to itch.io domains and required CDNs; third-party
 *   external links are handed off to the system browser outside the app.
 */
object ItchBrowserSecurity {
    const val DEFAULT_HOME_URL = "https://itch.io/"
    const val MAX_URL_LENGTH = 2048

    private val RESERVED_SUBDOMAINS = setOf(
        "www",
        "static",
        "img",
        "api",
        "corp",
        "ssl",
        "auth",
        "payments",
        "assets",
        "hwcdn",
        "itch",
    )

    private val NON_GAME_CREATOR_PATHS = setOf(
        "about",
        "blog",
        "community",
        "developers",
        "docs",
        "download",
        "games",
        "jams",
        "login",
        "logout",
        "my-collections",
        "my-feed",
        "my-purchases",
        "profile",
        "register",
        "search",
        "store",
        "tags",
        "tools",
        "user",
    )

    private val ALLOWED_EXACT_OR_SUBDOMAIN_HOSTS = listOf(
        "itch.io",
        "itch.zone",
        "hwcdn.net",
    )

    sealed class NavigationDecision {
        data class LoadInBrowser(val normalizedUrl: String) : NavigationDecision()
        data class OpenExternal(val normalizedUrl: String) : NavigationDecision()
        data class Block(val reason: String) : NavigationDecision()
    }

    data class GamePageInfo(
        val creator: String,
        val slug: String,
        val canonicalUrl: String,
    )

    fun hasControlChars(value: String): Boolean =
        value.any { it.code < 0x20 || it.code == 0x7F }

    fun normalizeHost(host: String?): String? {
        if (host.isNullOrBlank()) return null
        val lower = host.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (lower.isEmpty() || lower.contains(' ') || lower.contains('@')) return null
        return lower
    }

    /**
     * Returns true for `itch.io`, `*.itch.io`, `itch.zone`, `*.itch.zone`,
     * `hwcdn.net`, and `*.hwcdn.net` (including `*.ssl.hwcdn.net`).
     */
    fun isAllowedItchHost(rawHost: String?): Boolean {
        val host = normalizeHost(rawHost) ?: return false
        return ALLOWED_EXACT_OR_SUBDOMAIN_HOSTS.any { domain ->
            host == domain || host.endsWith(".$domain")
        }
    }

    /**
     * Returns true strictly for `itch.io` or `*.itch.io` storefront/creator hosts.
     */
    fun isItchStoreHost(rawHost: String?): Boolean {
        val host = normalizeHost(rawHost) ?: return false
        return host == "itch.io" || host.endsWith(".itch.io")
    }

    fun isItchGameSubdomainHost(rawHost: String?): Boolean {
        val host = normalizeHost(rawHost) ?: return false
        if (!host.endsWith(".itch.io")) return false
        val sub = host.removeSuffix(".itch.io")
        if (sub.isEmpty() || sub.contains('.') || sub in RESERVED_SUBDOMAINS) {
            return false
        }
        return sub.matches(Regex("^[a-z0-9][a-z0-9-]*$"))
    }

    /**
     * Classifies a navigation target URL for the isolated in-app WebView.
     */
    fun classifyNavigation(rawUrl: String?): NavigationDecision {
        if (rawUrl.isNullOrBlank()) {
            return NavigationDecision.Block("Empty URL.")
        }
        val trimmed = rawUrl.trim()
        if (trimmed.length > MAX_URL_LENGTH) {
            return NavigationDecision.Block("URL exceeds maximum allowed length.")
        }
        if (hasControlChars(trimmed)) {
            return NavigationDecision.Block("URL contains control characters.")
        }

        val parsed = try {
            URI(trimmed)
        } catch (_: Exception) {
            return NavigationDecision.Block("Malformed URL.")
        }

        val scheme = parsed.scheme?.lowercase(Locale.ROOT)
            ?: return NavigationDecision.Block("Missing URL scheme.")
        if (scheme != "https" && scheme != "http") {
            return NavigationDecision.Block("Blocked unsupported scheme \"$scheme:\".")
        }
        if (!parsed.userInfo.isNullOrEmpty()) {
            return NavigationDecision.Block("Blocked URL containing embedded credentials.")
        }

        val host = normalizeHost(parsed.host)
            ?: return NavigationDecision.Block("Missing or invalid URL host.")

        val normalizedScheme = if (isAllowedItchHost(host) && scheme == "http") "https" else scheme
        val normalizedPort = if (
            (normalizedScheme == "https" && parsed.port == 443) ||
            (normalizedScheme == "http" && parsed.port == 80) ||
            parsed.port == -1
        ) {
            -1
        } else {
            parsed.port
        }

        val normalized = try {
            URI(
                normalizedScheme,
                null,
                host,
                normalizedPort,
                parsed.rawPath?.takeIf { it.isNotEmpty() } ?: "/",
                parsed.rawQuery,
                parsed.rawFragment,
            ).toASCIIString()
        } catch (_: Exception) {
            return NavigationDecision.Block("URL could not be normalized.")
        }

        return if (isAllowedItchHost(host)) {
            NavigationDecision.LoadInBrowser(normalized)
        } else if (scheme == "https" || scheme == "http") {
            NavigationDecision.OpenExternal(normalized)
        } else {
            NavigationDecision.Block("Unsupported URL.")
        }
    }

    /**
     * Validates an initial URL passed to [ItchBrowserActivity]. Always falls back
     * to [DEFAULT_HOME_URL] if blank, or returns null when the URL is disallowed
     * for the in-app itch.io browser.
     */
    fun validateInitialUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) {
            return DEFAULT_HOME_URL
        }
        return when (val decision = classifyNavigation(rawUrl)) {
            is NavigationDecision.LoadInBrowser -> decision.normalizedUrl
            else -> null
        }
    }

    /**
     * Detects individual itch.io game pages of the form
     * `https://<creator>.itch.io/<game-slug>[/...]`.
     */
    fun extractGamePageInfo(rawUrl: String?): GamePageInfo? {
        if (rawUrl.isNullOrBlank() || hasControlChars(rawUrl)) return null
        val parsed = try {
            URI(rawUrl.trim())
        } catch (_: Exception) {
            return null
        }
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "https" && scheme != "http") return null
        val host = normalizeHost(parsed.host) ?: return null
        if (!isItchGameSubdomainHost(host)) return null

        val path = parsed.rawPath.orEmpty().trim('/')
        if (path.isEmpty()) return null
        val firstSegment = path.substringBefore('/').lowercase(Locale.ROOT)
        if (firstSegment.isEmpty() || firstSegment in NON_GAME_CREATOR_PATHS) {
            return null
        }
        if (!firstSegment.matches(Regex("^[a-z0-9][a-z0-9._-]*$"))) {
            return null
        }

        val creator = host.removeSuffix(".itch.io")
        return GamePageInfo(
            creator = creator,
            slug = firstSegment,
            canonicalUrl = "https://$creator.itch.io/$firstSegment",
        )
    }

    /**
     * Strips scheme noise for compact display in the Android browser address bar.
     */
    fun formatDisplayUrl(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return "itch.io"
        val cleaned = rawUrl.trim().replace(Regex("[\\r\\n\\u0000]+"), "")
        return cleaned.removePrefix("https://").removePrefix("http://")
    }

    /**
     * Extracts a positive numeric itch.io game ID from a `<meta name="itch:path">`
     * value returned as a JSON string by `WebView.evaluateJavascript`.
     * Accepts only strict `games/<digits>` (with optional surrounding quotes).
     */
    fun extractGameIdFromMeta(rawValue: String?): Long? {
        if (rawValue.isNullOrBlank()) return null
        val cleaned = rawValue.trim()
            .removeSurrounding("\"")
            .trim()
        if (cleaned.isEmpty() || cleaned == "null" || hasControlChars(cleaned)) {
            return null
        }
        val match = Regex("^games/(\\d+)$").matchEntire(cleaned) ?: return null
        val id = match.groupValues[1].toLongOrNull() ?: return null
        return if (id > 0L) id else null
    }

    data class PixelBounds(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
    )

    /**
     * Converts CSS pixel viewport coordinates into safe Android pixel bounds
     * clamped to the host container dimensions. Returns null if the box is empty.
     */
    fun sanitizeViewportBounds(
        xCss: Double,
        yCss: Double,
        widthCss: Double,
        heightCss: Double,
        scale: Double,
        containerWidth: Int,
        containerHeight: Int,
    ): PixelBounds? {
        if (containerWidth <= 0 || containerHeight <= 0) return null
        if (!xCss.isFinite() || !yCss.isFinite() || !widthCss.isFinite() || !heightCss.isFinite()) {
            return null
        }
        if (!scale.isFinite() || scale <= 0.0 || scale > 10.0) return null
        if (widthCss < 1.0 || heightCss < 1.0) return null

        val rawLeft = Math.round(xCss * scale).toInt()
        val rawTop = Math.round(yCss * scale).toInt()
        val rawRight = Math.round((xCss + widthCss) * scale).toInt()
        val rawBottom = Math.round((yCss + heightCss) * scale).toInt()

        val clampedLeft = rawLeft.coerceIn(0, containerWidth)
        val clampedTop = rawTop.coerceIn(0, containerHeight)
        val clampedRight = rawRight.coerceIn(clampedLeft, containerWidth)
        val clampedBottom = rawBottom.coerceIn(clampedTop, containerHeight)

        val width = clampedRight - clampedLeft
        val height = clampedBottom - clampedTop
        if (width <= 0 || height <= 0) return null

        return PixelBounds(
            left = clampedLeft,
            top = clampedTop,
            width = width,
            height = height,
        )
    }
}

