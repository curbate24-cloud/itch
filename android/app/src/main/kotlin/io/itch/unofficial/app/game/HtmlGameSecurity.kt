package io.itch.unofficial.app.game

import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Pure JVM-testable security and asset-resolution policy for the isolated
 * Android HTML5 game runner ([HtmlGameActivity]).
 *
 * Security invariants:
 * - Game files are served exclusively under virtual origin `https://game.itch-local/`.
 * - Every requested path and the install root itself are canonicalized and verified
 *   to stay strictly inside the allowed base directory with a separator boundary.
 * - Directory traversal (`..`), backslashes, null bytes, percent-encoded traversal,
 *   and symlinks escaping the game folder are rejected.
 * - Dangerous schemes (`file:`, `content:`, `javascript:`, `itch:`, `intent:`) are blocked.
 */
object HtmlGameSecurity {
    const val VIRTUAL_SCHEME = "https"
    const val VIRTUAL_HOST = "game.itch-local"
    const val VIRTUAL_ORIGIN = "$VIRTUAL_SCHEME://$VIRTUAL_HOST"

    sealed class NavigationDecision {
        object AllowLocal : NavigationDecision()
        data class OpenExternal(val url: String) : NavigationDecision()
        data class Block(val reason: String) : NavigationDecision()
    }

    data class AssetResolution(
        val file: File,
        val mimeType: String,
        val contentEncoding: String? = null,
    )

    private val MIME_BY_EXTENSION = mapOf(
        "html" to "text/html",
        "htm" to "text/html",
        "js" to "application/javascript",
        "mjs" to "application/javascript",
        "css" to "text/css",
        "json" to "application/json",
        "wasm" to "application/wasm",
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "svg" to "image/svg+xml",
        "ico" to "image/x-icon",
        "mp3" to "audio/mpeg",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "wav" to "audio/wav",
        "m4a" to "audio/mp4",
        "flac" to "audio/flac",
        "mp4" to "video/mp4",
        "webm" to "video/webm",
        "ogv" to "video/ogg",
        "woff" to "font/woff",
        "woff2" to "font/woff2",
        "ttf" to "font/ttf",
        "otf" to "font/otf",
        "txt" to "text/plain",
        "xml" to "application/xml",
        "data" to "application/octet-stream",
        "bin" to "application/octet-stream",
        "mem" to "application/octet-stream",
        "pck" to "application/octet-stream",
        "unityweb" to "application/octet-stream",
    )

    fun isSafeRelativeSubpath(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        if (raw.any { it.code < 0x20 || it.code == 0x7F }) return false
        if (raw.contains('\\') || raw.contains(':')) return false
        val trimmed = raw.trim('/')
        if (trimmed.isEmpty()) return false
        val segments = trimmed.split('/')
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == "..") {
                return false
            }
        }
        return true
    }

    fun isHtmlEntryPath(raw: String?): Boolean {
        if (!isSafeRelativeSubpath(raw)) return false
        val lower = raw!!.trim().lowercase(Locale.ROOT)
        return lower.endsWith(".html") || lower.endsWith(".htm")
    }

    /**
     * Resolves [relativeSubpath] strictly inside [baseDir] using canonical paths
     * so `..` segments or symlinks escaping [baseDir] are always rejected.
     */
    fun resolveConfinedFile(baseDir: File, relativeSubpath: String?): File? {
        if (!isSafeRelativeSubpath(relativeSubpath)) return null
        return try {
            val canonicalBase = baseDir.canonicalFile
            val candidate = File(canonicalBase, relativeSubpath!!.trim('/')).canonicalFile
            val basePrefix = canonicalBase.path.let { path ->
                if (path.endsWith(File.separator)) path else path + File.separator
            }
            if (!candidate.path.startsWith(basePrefix)) {
                null
            } else {
                candidate
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /**
     * Validates that an install subdirectory exists, is a directory, and stays
     * strictly within `installsRoot`.
     */
    fun resolveGameInstallRoot(installsRoot: File, relativeSubdir: String?): File? {
        val dir = resolveConfinedFile(installsRoot, relativeSubdir) ?: return null
        return if (dir.isDirectory) dir else null
    }

    /**
     * Validates that an HTML entry file exists inside [gameRoot] and ends with
     * `.html` or `.htm`.
     */
    fun resolveEntryFile(gameRoot: File, entryPath: String?): File? {
        if (!isHtmlEntryPath(entryPath)) return null
        val file = resolveConfinedFile(gameRoot, entryPath) ?: return null
        return if (file.isFile) file else null
    }

    fun buildEntryUrl(entryPath: String): String {
        val normalized = entryPath.trim().trimStart('/')
        val encodedPath = normalized
            .split('/')
            .filter { it.isNotEmpty() }
            .joinToString("/") { segment ->
                java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
            }
        return "$VIRTUAL_ORIGIN/$encodedPath"
    }

    /**
     * Resolves a virtual-origin request URL into a confined local asset file
     * with appropriate MIME type and optional `gzip` content encoding.
     */
    fun resolveRequestAsset(gameRoot: File, rawUrl: String?): AssetResolution? {
        if (rawUrl.isNullOrBlank()) return null
        val uri = try {
            URI(rawUrl)
        } catch (_: Exception) {
            return null
        }
        if (!VIRTUAL_SCHEME.equals(uri.scheme, ignoreCase = true)) return null
        if (!VIRTUAL_HOST.equals(uri.host, ignoreCase = true)) return null
        if (uri.port != -1 && uri.port != 443) return null

        val rawPath = uri.rawPath ?: return null
        val decodedPath = try {
            URLDecoder.decode(rawPath, "UTF-8")
        } catch (_: Exception) {
            return null
        }
        val normalized = decodedPath.trimStart('/')
        if (normalized.isEmpty()) return null

        val file = resolveConfinedFile(gameRoot, normalized) ?: return null
        if (!file.isFile) return null

        val (mimeType, encoding) = guessMimeAndEncoding(file.name)
        return AssetResolution(file = file, mimeType = mimeType, contentEncoding = encoding)
    }

    data class SafAssetRequest(
        val relativePath: String,
        val mimeType: String,
        val contentEncoding: String? = null,
    )

    /**
     * Parses and validates a virtual-origin request URL into a safe relative path
     * plus MIME/encoding metadata for SAF-backed HTML5 game serving.
     */
    fun resolveSafAssetRequest(rawUrl: String?): SafAssetRequest? {
        if (rawUrl.isNullOrBlank()) return null
        val uri = try {
            URI(rawUrl)
        } catch (_: Exception) {
            return null
        }
        if (!VIRTUAL_SCHEME.equals(uri.scheme, ignoreCase = true)) return null
        if (!VIRTUAL_HOST.equals(uri.host, ignoreCase = true)) return null
        if (uri.port != -1 && uri.port != 443) return null

        val rawPath = uri.rawPath ?: return null
        val decodedPath = try {
            URLDecoder.decode(rawPath, "UTF-8")
        } catch (_: Exception) {
            return null
        }
        val normalized = decodedPath.trimStart('/')
        if (normalized.isEmpty() || !isSafeRelativeSubpath(normalized)) return null

        val filename = normalized.substringAfterLast('/')
        val (mimeType, encoding) = guessMimeAndEncoding(filename)
        return SafAssetRequest(
            relativePath = normalized,
            mimeType = mimeType,
            contentEncoding = encoding,
        )
    }

    fun guessMimeAndEncoding(filename: String): Pair<String, String?> {
        val lower = filename.lowercase(Locale.ROOT)
        if (lower.endsWith(".gz")) {
            val inner = lower.removeSuffix(".gz")
            val innerExt = inner.substringAfterLast('.', "")
            val mime = MIME_BY_EXTENSION[innerExt] ?: "application/octet-stream"
            return mime to "gzip"
        }
        val ext = lower.substringAfterLast('.', "")
        val mime = MIME_BY_EXTENSION[ext] ?: "application/octet-stream"
        return mime to null
    }

    /**
     * Enforces strict navigation isolation for [HtmlGameActivity]:
     * - Requests to `https://game.itch-local/...` load inside the sandboxed WebView.
     * - External `http://` and `https://` links are handed off to Android's external browser.
     * - All other schemes (`file:`, `content:`, `javascript:`, `itch:`, `intent:`, etc.) are blocked.
     */
    fun decideNavigation(rawUrl: String?): NavigationDecision {
        if (rawUrl.isNullOrBlank()) {
            return NavigationDecision.Block("Empty URL.")
        }
        if (rawUrl.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            return NavigationDecision.Block("Control characters are not allowed.")
        }
        val uri = try {
            URI(rawUrl.trim())
        } catch (_: Exception) {
            return NavigationDecision.Block("Malformed URL.")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return NavigationDecision.Block("Missing scheme.")
        val host = uri.host?.lowercase(Locale.ROOT)
        return when (scheme) {
            "https" -> {
                if (host == VIRTUAL_HOST && (uri.port == -1 || uri.port == 443)) {
                    NavigationDecision.AllowLocal
                } else if (!host.isNullOrBlank()) {
                    NavigationDecision.OpenExternal(rawUrl.trim())
                } else {
                    NavigationDecision.Block("Missing host.")
                }
            }
            "http" -> {
                if (!host.isNullOrBlank()) {
                    NavigationDecision.OpenExternal(rawUrl.trim())
                } else {
                    NavigationDecision.Block("Missing host.")
                }
            }
            "about" -> {
                if (rawUrl.trim().equals("about:blank", ignoreCase = true)) {
                    NavigationDecision.AllowLocal
                } else {
                    NavigationDecision.Block("Unsupported about: URL.")
                }
            }
            else -> NavigationDecision.Block("Blocked scheme: $scheme")
        }
    }
}
