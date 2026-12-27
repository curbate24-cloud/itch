package io.itch.unofficial.app.oauth

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * Pure Kotlin strict OAuth configuration and callback URI validator.
 *
 * - Accepts no hardcoded redirect URI or client ID; validates solely against injected [OAuthConfig].
 * - Never logs raw callback URIs, authorization codes, or state values.
 */
object OAuthCallbackValidator {
    private const val MAX_QUERY_PARAM_COUNT = 32
    private const val MAX_PARAM_VALUE_LENGTH = 2_048

    private val SCHEME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*$")
    private val DISALLOWED_REDIRECT_SCHEMES = setOf(
        "http",
        "javascript",
        "data",
        "file",
        "content",
        "intent",
        "about",
        "blob",
    )
    private val AUTH_SENSITIVE_PARAM_KEYS = setOf("code", "state", "error", "error_description")

    sealed class ValidationResult {
        data class ValidCode(val code: String, val state: String) : ValidationResult() {
            override fun toString(): String = "ValidCode(code=[REDACTED], state=[REDACTED])"
        }

        data class ProviderError(val error: String, val state: String) : ValidationResult() {
            override fun toString(): String = "ProviderError(error=$error, state=[REDACTED])"
        }

        data class Rejected(
            val errorCode: OAuthErrorCode,
            val safeMessage: String,
        ) : ValidationResult()
    }

    /**
     * Validates an injected [OAuthConfig] before starting a session or validating a callback.
     * Throws [OAuthConfigurationException] with a secret-free message on invalid configuration.
     */
    @Throws(OAuthConfigurationException::class)
    fun validateConfig(config: OAuthConfig) {
        if (config.clientId.isBlank()) {
            throw OAuthConfigurationException("OAuth clientId must not be blank.")
        }
        if (hasControlCharsOrWhitespace(config.clientId)) {
            throw OAuthConfigurationException("OAuth clientId contains invalid characters.")
        }
        if (config.scope.isBlank()) {
            throw OAuthConfigurationException("OAuth scope must not be blank.")
        }
        if (hasControlChars(config.scope)) {
            throw OAuthConfigurationException("OAuth scope contains control characters.")
        }
        if (config.sessionTtlMs !in OAuthConfig.MIN_SESSION_TTL_MS..OAuthConfig.MAX_SESSION_TTL_MS) {
            throw OAuthConfigurationException("OAuth sessionTtlMs is outside supported bounds.")
        }
        if (config.exchangeTimeoutMs !in OAuthConfig.MIN_EXCHANGE_TIMEOUT_MS..OAuthConfig.MAX_EXCHANGE_TIMEOUT_MS) {
            throw OAuthConfigurationException("OAuth exchangeTimeoutMs is outside supported bounds.")
        }
        if (config.maxCallbackUriLength !in OAuthConfig.MIN_CALLBACK_URI_LENGTH..OAuthConfig.MAX_CALLBACK_URI_LENGTH) {
            throw OAuthConfigurationException("OAuth maxCallbackUriLength is outside supported bounds.")
        }

        val authUri = parseStrictUri(config.authorizationEndpoint)
            ?: throw OAuthConfigurationException("OAuth authorizationEndpoint must be a valid URI.")
        if (authUri.scheme.lowercase(Locale.ROOT) != "https") {
            throw OAuthConfigurationException("OAuth authorizationEndpoint must use https.")
        }
        if (authUri.host.isNullOrBlank()) {
            throw OAuthConfigurationException("OAuth authorizationEndpoint must include a host.")
        }
        if (authUri.rawUserInfo != null || hasAuthorityUserInfo(config.authorizationEndpoint)) {
            throw OAuthConfigurationException("OAuth authorizationEndpoint must not contain user info.")
        }
        if (authUri.rawFragment != null || config.authorizationEndpoint.contains('#')) {
            throw OAuthConfigurationException("OAuth authorizationEndpoint must not contain a fragment.")
        }

        val redirectUri = parseStrictUri(config.redirectUri)
            ?: throw OAuthConfigurationException("OAuth redirectUri must be a valid URI.")
        val redirectScheme = redirectUri.scheme.lowercase(Locale.ROOT)
        if (!SCHEME_REGEX.matches(redirectScheme) || redirectScheme in DISALLOWED_REDIRECT_SCHEMES) {
            throw OAuthConfigurationException("OAuth redirectUri scheme is not allowed.")
        }
        if (redirectScheme == "https" && redirectUri.host.isNullOrBlank()) {
            throw OAuthConfigurationException("HTTPS OAuth redirectUri must include a host.")
        }
        if (redirectUri.rawUserInfo != null || hasAuthorityUserInfo(config.redirectUri)) {
            throw OAuthConfigurationException("OAuth redirectUri must not contain user info.")
        }
        if (redirectUri.rawFragment != null || config.redirectUri.contains('#')) {
            throw OAuthConfigurationException("OAuth redirectUri must not contain a fragment.")
        }
        if (redirectUri.rawQuery != null || config.redirectUri.contains('?')) {
            throw OAuthConfigurationException("OAuth redirectUri must not contain query parameters.")
        }
        if (!isSafePath(redirectUri.rawPath)) {
            throw OAuthConfigurationException("OAuth redirectUri path is invalid.")
        }
    }

    /**
     * Validates an incoming OAuth callback URI against [config].
     *
     * Note: constant-time `state` comparison against the active session record is performed
     * by [OAuthSessionManager] after structural validation succeeds.
     */
    fun validateCallbackUri(rawUri: String, config: OAuthConfig): ValidationResult {
        try {
            validateConfig(config)
        } catch (ex: OAuthConfigurationException) {
            return ValidationResult.Rejected(OAuthErrorCode.INVALID_CONFIG, ex.message ?: "Invalid OAuth configuration.")
        }

        if (rawUri.isBlank()) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI is empty.")
        }
        if (rawUri.length > config.maxCallbackUriLength) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI exceeds maximum allowed length.")
        }
        if (rawUri != rawUri.trim() || hasControlCharsOrWhitespace(rawUri)) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI contains invalid characters.")
        }
        if (rawUri.contains('\\')) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI contains disallowed backslash.")
        }
        if (rawUri.contains('#')) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI must not contain a fragment.")
        }
        if (hasAuthorityUserInfo(rawUri)) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI must not contain user info.")
        }

        val expected = parseStrictUri(config.redirectUri)
            ?: return reject(OAuthErrorCode.INVALID_CONFIG, "Invalid redirect URI configuration.")
        val actual = parseStrictUri(rawUri)
            ?: return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI is malformed.")

        if (actual.rawUserInfo != null) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI must not contain user info.")
        }
        if (actual.rawFragment != null) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI must not contain a fragment.")
        }

        // Scheme check (case-insensitive per RFC 3986).
        val expectedScheme = expected.scheme.lowercase(Locale.ROOT)
        val actualScheme = actual.scheme.lowercase(Locale.ROOT)
        if (expectedScheme != actualScheme) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI scheme does not match redirect URI.")
        }

        // Authority presence & host/port check.
        val expectedHasAuthority = hasAuthorityDelimiter(config.redirectUri)
        val actualHasAuthority = hasAuthorityDelimiter(rawUri)
        if (expectedHasAuthority != actualHasAuthority) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI authority does not match redirect URI.")
        }
        val expectedHost = expected.host?.lowercase(Locale.ROOT)
        val actualHost = actual.host?.lowercase(Locale.ROOT)
        if (expectedHost != actualHost) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI host does not match redirect URI.")
        }
        if (expected.rawAuthority != null && actual.rawAuthority != null) {
            val expectedPort = normalizePort(expectedScheme, expected.port)
            val actualPort = normalizePort(actualScheme, actual.port)
            if (expectedPort != actualPort) {
                return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI port does not match redirect URI.")
            }
        }

        // Strict path check (exact match, no dot-segments or encoded slashes).
        val expectedPath = expected.rawPath.orEmpty()
        val actualPath = actual.rawPath.orEmpty()
        if (!isSafePath(actualPath) || expectedPath != actualPath) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI path does not match redirect URI.")
        }

        // Query parameter parsing & strict duplicate rejection.
        val rawQuery = actual.rawQuery
            ?: return reject(OAuthErrorCode.MISSING_STATE, "Callback URI is missing required query parameters.")
        if (rawQuery.isEmpty()) {
            return reject(OAuthErrorCode.MISSING_STATE, "Callback URI query string is empty.")
        }

        val params = parseStrictQuery(rawQuery)
            ?: return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI query parameters are malformed or duplicated.")

        val state = params["state"]
        val code = params["code"]
        val error = params["error"]

        if (state.isNullOrBlank()) {
            return reject(OAuthErrorCode.MISSING_STATE, "Callback URI is missing required state parameter.")
        }
        if (!error.isNullOrBlank() && !code.isNullOrBlank()) {
            return reject(OAuthErrorCode.INVALID_CALLBACK, "Callback URI contains both code and error parameters.")
        }
        if (!error.isNullOrBlank()) {
            val sanitizedError = sanitizeErrorToken(error)
            return ValidationResult.ProviderError(error = sanitizedError, state = state)
        }
        if (code.isNullOrBlank()) {
            return reject(OAuthErrorCode.MISSING_CODE, "Callback URI is missing required authorization code.")
        }

        return ValidationResult.ValidCode(code = code, state = state)
    }

    private fun parseStrictUri(raw: String): URI? {
        if (raw.isEmpty() || hasControlCharsOrWhitespace(raw) || raw.contains('\\')) {
            return null
        }
        val uri = try {
            URI(raw)
        } catch (_: URISyntaxException) {
            return null
        }
        if (uri.scheme.isNullOrBlank() || !SCHEME_REGEX.matches(uri.scheme)) {
            return null
        }
        return uri
    }

    private fun parseStrictQuery(rawQuery: String): Map<String, String>? {
        val parts = rawQuery.split('&')
        if (parts.isEmpty() || parts.size > MAX_QUERY_PARAM_COUNT) return null

        val result = LinkedHashMap<String, String>(parts.size)
        val seenSensitiveLower = HashSet<String>()

        for (part in parts) {
            if (part.isEmpty()) return null
            val eqIdx = part.indexOf('=')
            if (eqIdx <= 0) return null

            val rawKey = part.substring(0, eqIdx)
            val rawValue = part.substring(eqIdx + 1)

            val key = decodePercentStrict(rawKey) ?: return null
            val value = decodePercentStrict(rawValue) ?: return null
            if (key.isEmpty() || hasControlChars(key) || hasControlChars(value)) return null
            if (value.length > MAX_PARAM_VALUE_LENGTH) return null

            // Reject any duplicate exact key.
            if (result.containsKey(key)) return null

            // Reject case-variant collisions for OAuth-sensitive parameter names.
            val lowerKey = key.lowercase(Locale.ROOT)
            if (lowerKey in AUTH_SENSITIVE_PARAM_KEYS) {
                if (!seenSensitiveLower.add(lowerKey)) return null
            }

            result[key] = value
        }
        return result
    }

    /**
     * Strict RFC 3986 percent-decoder. Rejects malformed `%` sequences, lone UTF-16 surrogates,
     * and malformed or truncated UTF-8 byte sequences (using [CodingErrorAction.REPORT]).
     */
    private fun decodePercentStrict(input: String): String? {
        if (!input.contains('%')) {
            return if (hasLoneSurrogate(input)) null else input
        }
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%') {
                if (i + 2 >= input.length) return null
                val hi = hexValue(input[i + 1])
                val lo = hexValue(input[i + 2])
                if (hi < 0 || lo < 0) return null
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                val cp = Character.codePointAt(input, i)
                val charCount = Character.charCount(cp)
                if (Character.isSurrogate(ch) && charCount == 1) return null
                val utf8 = input.substring(i, i + charCount).toByteArray(Charsets.UTF_8)
                out.write(utf8, 0, utf8.size)
                i += charCount
            }
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(out.toByteArray())).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun hasLoneSurrogate(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            val cp = Character.codePointAt(value, i)
            val charCount = Character.charCount(cp)
            if (Character.isSurrogate(ch) && charCount == 1) return true
            i += charCount
        }
        return false
    }

    private fun hexValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun hasAuthorityDelimiter(raw: String): Boolean {
        val colonIdx = raw.indexOf(':')
        if (colonIdx <= 0) return false
        return raw.startsWith("://", startIndex = colonIdx)
    }

    private fun hasAuthorityUserInfo(raw: String): Boolean {
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd < 0) return false
        val authorityStart = schemeEnd + 3
        var authorityEnd = raw.length
        for (idx in authorityStart until raw.length) {
            val ch = raw[idx]
            if (ch == '/' || ch == '?' || ch == '#') {
                authorityEnd = idx
                break
            }
        }
        return raw.substring(authorityStart, authorityEnd).contains('@')
    }

    private fun normalizePort(scheme: String, port: Int): Int {
        if (port >= 0) return port
        return when (scheme) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
    }

    private fun isSafePath(rawPath: String?): Boolean {
        val path = rawPath.orEmpty()
        if (path.isEmpty()) return true
        if (hasControlCharsOrWhitespace(path) || path.contains('\\')) return false
        val lower = path.lowercase(Locale.ROOT)
        if (lower.contains("%2f") || lower.contains("%5c")) return false
        val segments = path.split('/')
        for (seg in segments) {
            if (seg == "." || seg == "..") return false
        }
        return true
    }

    private fun hasControlChars(value: String): Boolean {
        for (ch in value) {
            val code = ch.code
            if (code in 0x00..0x1F || code == 0x7F || code in 0x80..0x9F) {
                return true
            }
        }
        return false
    }

    private fun hasControlCharsOrWhitespace(value: String): Boolean {
        for (ch in value) {
            if (ch.isWhitespace() || ch.code in 0x00..0x1F || ch.code == 0x7F || ch.code in 0x80..0x9F) {
                return true
            }
            if (Character.getType(ch) == Character.FORMAT.toInt()) {
                return true
            }
        }
        return false
    }

    private fun sanitizeErrorToken(raw: String): String {
        val clean = buildString {
            for (ch in raw.take(64)) {
                if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-') {
                    append(ch)
                }
            }
        }
        return clean.ifEmpty { "unknown_error" }
    }

    private fun reject(code: OAuthErrorCode, message: String): ValidationResult.Rejected {
        return ValidationResult.Rejected(code, message)
    }
}
