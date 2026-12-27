package io.itch.unofficial.app.oauth

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pure Kotlin PKCE (RFC 7636 S256), Base64URL (no padding), constant-time comparison,
 * and strict RFC 3986 authorization URL construction.
 *
 * Avoids `java.util.Base64` so it works identically on Android API 24+ and standard JVM tests.
 */
object OAuthPkce {
    const val STATE_BYTE_LENGTH = 32
    const val CODE_VERIFIER_BYTE_LENGTH = 32
    const val MIN_VERIFIER_LENGTH = 43
    const val MAX_VERIFIER_LENGTH = 128

    private val BASE64_URL_ALPHABET = charArrayOf(
        'A', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'I', 'J', 'K', 'L', 'M',
        'N', 'O', 'P', 'Q', 'R', 'S', 'T', 'U', 'V', 'W', 'X', 'Y', 'Z',
        'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm',
        'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z',
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', '-', '_',
    )

    private val HEX_DIGITS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9',
        'a', 'b', 'c', 'd', 'e', 'f',
    )

    /**
     * Generates a 32-byte cryptographically random `state` token encoded as unpadded Base64URL.
     */
    fun generateState(randomSource: OAuthRandomSource = SecureRandomSource()): String {
        return generateState(randomSource.nextBytes(STATE_BYTE_LENGTH))
    }

    /**
     * Encodes an exact 32-byte entropy buffer into an unpadded Base64URL `state` token.
     */
    fun generateState(entropy: ByteArray): String {
        require(entropy.size == STATE_BYTE_LENGTH) {
            "OAuth state requires exactly $STATE_BYTE_LENGTH random bytes."
        }
        return encodeBase64UrlNoPadding(entropy)
    }

    /**
     * Generates a 32-byte cryptographically random PKCE `code_verifier` encoded as unpadded Base64URL.
     */
    fun generateCodeVerifier(randomSource: OAuthRandomSource = SecureRandomSource()): String {
        return generateCodeVerifier(randomSource.nextBytes(CODE_VERIFIER_BYTE_LENGTH))
    }

    /**
     * Encodes an exact 32-byte entropy buffer into an unpadded Base64URL PKCE `code_verifier`.
     */
    fun generateCodeVerifier(entropy: ByteArray): String {
        require(entropy.size == CODE_VERIFIER_BYTE_LENGTH) {
            "PKCE code_verifier requires exactly $CODE_VERIFIER_BYTE_LENGTH random bytes."
        }
        return encodeBase64UrlNoPadding(entropy)
    }

    /**
     * Convenience overload using [SecureRandom] directly.
     */
    fun generateCodeVerifier(secureRandom: SecureRandom): String {
        return generateCodeVerifier(SecureRandomSource(secureRandom))
    }

    /**
     * Computes RFC 7636 S256 `code_challenge = BASE64URL-ENCODE(SHA256(ASCII(code_verifier)))`.
     */
    fun computeCodeChallengeS256(codeVerifier: String): String {
        require(isValidCodeVerifier(codeVerifier)) {
            "PKCE code_verifier must be $MIN_VERIFIER_LENGTH..$MAX_VERIFIER_LENGTH unreserved ASCII characters."
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(codeVerifier.toByteArray(Charsets.US_ASCII))
        return encodeBase64UrlNoPadding(digest)
    }

    /**
     * Checks RFC 7636 Section 4.1 syntax for `code_verifier`.
     */
    fun isValidCodeVerifier(value: String): Boolean {
        if (value.length !in MIN_VERIFIER_LENGTH..MAX_VERIFIER_LENGTH) return false
        for (ch in value) {
            val allowed = ch in 'A'..'Z' ||
                ch in 'a'..'z' ||
                ch in '0'..'9' ||
                ch == '-' ||
                ch == '.' ||
                ch == '_' ||
                ch == '~'
            if (!allowed) return false
        }
        return true
    }

    /**
     * RFC 4648 Section 5 Base64URL encoder without `=` padding.
     */
    fun encodeBase64UrlNoPadding(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0

            out.append(BASE64_URL_ALPHABET[b0 ushr 2])
            out.append(BASE64_URL_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (hasB1) {
                out.append(BASE64_URL_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            }
            if (hasB2) {
                out.append(BASE64_URL_ALPHABET[b2 and 0x3F])
            }
            i += 3
        }
        return out.toString()
    }

    /**
     * Constant-time string comparison using [MessageDigest.isEqual] over UTF-8 bytes.
     */
    fun constantTimeEquals(expected: String, actual: String): Boolean {
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            actual.toByteArray(Charsets.UTF_8),
        )
    }

    /**
     * Lowercase SHA-256 hex digest used for callback URI deduplication without storing raw codes.
     */
    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        val chars = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = HEX_DIGITS[v ushr 4]
            chars[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(chars)
    }

    /**
     * Builds an OAuth authorization URL with RFC 3986 percent-encoded query parameters.
     */
    fun buildAuthorizationUrl(
        config: OAuthConfig,
        state: String,
        codeChallenge: String,
    ): String {
        OAuthCallbackValidator.validateConfig(config)
        require(state.isNotBlank()) { "OAuth state cannot be blank." }
        require(codeChallenge.isNotBlank()) { "PKCE code_challenge cannot be blank." }

        val separator = if (config.authorizationEndpoint.contains('?')) '&' else '?'
        val params = listOf(
            "response_type" to "code",
            "client_id" to config.clientId,
            "redirect_uri" to config.redirectUri,
            "scope" to config.scope,
            "state" to state,
            "code_challenge" to codeChallenge,
            "code_challenge_method" to "S256",
        )
        return buildString {
            append(config.authorizationEndpoint)
            append(separator)
            params.forEachIndexed { idx, (k, v) ->
                if (idx > 0) append('&')
                append(percentEncodeRfc3986(k))
                append('=')
                append(percentEncodeRfc3986(v))
            }
        }
    }

    /**
     * Strict RFC 3986 unreserved-character encoder (encodes spaces as `%20`, never `+`).
     */
    fun percentEncodeRfc3986(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size)
        for (b in bytes) {
            val u = b.toInt() and 0xFF
            val unreserved = u in 'A'.code..'Z'.code ||
                u in 'a'.code..'z'.code ||
                u in '0'.code..'9'.code ||
                u == '-'.code ||
                u == '.'.code ||
                u == '_'.code ||
                u == '~'.code
            if (unreserved) {
                out.append(u.toChar())
            } else {
                out.append('%')
                out.append(HEX_DIGITS[u ushr 4].uppercaseChar())
                out.append(HEX_DIGITS[u and 0x0F].uppercaseChar())
            }
        }
        return out.toString()
    }
}
