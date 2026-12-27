package io.itch.unofficial.app.oauth

import java.security.SecureRandom

/**
 * Isolated native OAuth session state machine phases (Phase 3G.1A).
 *
 * No live authentication, redirect URI, or production client ID is defined in this phase.
 */
enum class OAuthPhase {
    IDLE,
    PENDING,
    CALLBACK_RECEIVED,
    VALIDATING,
    EXCHANGING,
    SUCCEEDED,
    CANCELLED,
    FAILED,
    EXPIRED,
}

/**
 * Stable wire error codes returned in [OAuthStatusSnapshot].
 */
enum class OAuthErrorCode(val wireCode: String) {
    INVALID_CONFIG("OAUTH_INVALID_CONFIG"),
    ALREADY_IN_PROGRESS("OAUTH_ALREADY_IN_PROGRESS"),
    NO_PENDING_SESSION("OAUTH_NO_PENDING_SESSION"),
    SESSION_EXPIRED("OAUTH_SESSION_EXPIRED"),
    CANCELLED("OAUTH_CANCELLED"),
    PROVIDER_ERROR("OAUTH_PROVIDER_ERROR"),
    INVALID_CALLBACK("OAUTH_INVALID_CALLBACK"),
    STATE_MISMATCH("OAUTH_STATE_MISMATCH"),
    MISSING_CODE("OAUTH_MISSING_CODE"),
    MISSING_STATE("OAUTH_MISSING_STATE"),
    STORAGE_ERROR("OAUTH_STORAGE_ERROR"),
    EXCHANGE_UNAVAILABLE("BUTLER_UNAVAILABLE"),
    EXCHANGE_TIMEOUT("BUTLER_TIMEOUT"),
    EXCHANGE_RPC_ERROR("BUTLER_RPC_ERROR"),
    EXCHANGE_INVALID_RESPONSE("OAUTH_INVALID_RESPONSE"),
    BROWSER_LAUNCH_FAILED("OAUTH_BROWSER_LAUNCH_FAILED"),
}

/**
 * Injected OAuth configuration.
 *
 * External decisions E1 (client ID) and E2 (redirect URI) remain unresolved; callers must
 * supply test/injected values explicitly. This class intentionally has no production defaults.
 */
data class OAuthConfig(
    val authorizationEndpoint: String,
    val clientId: String,
    val redirectUri: String,
    val scope: String,
    val sessionTtlMs: Long = DEFAULT_SESSION_TTL_MS,
    val exchangeTimeoutMs: Long = DEFAULT_EXCHANGE_TIMEOUT_MS,
    val maxCallbackUriLength: Int = DEFAULT_MAX_CALLBACK_URI_LENGTH,
    val deviceInfo: String? = null,
) {
    companion object {
        const val DEFAULT_SESSION_TTL_MS = 600_000L
        const val MIN_SESSION_TTL_MS = 1_000L
        const val MAX_SESSION_TTL_MS = 3_600_000L
        const val DEFAULT_EXCHANGE_TIMEOUT_MS = 30_000L
        const val MIN_EXCHANGE_TIMEOUT_MS = 100L
        const val MAX_EXCHANGE_TIMEOUT_MS = 300_000L
        const val DEFAULT_MAX_CALLBACK_URI_LENGTH = 4_096
        const val MIN_CALLBACK_URI_LENGTH = 64
        const val MAX_CALLBACK_URI_LENGTH = 16_384
    }
}

/**
 * Persisted pending OAuth record.
 *
 * Authorization codes are NEVER stored here. When transitioning to [OAuthPhase.EXCHANGING],
 * [state] and [codeVerifier] are wiped to empty strings before persisting the crash marker.
 */
data class PendingOAuthRecord(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val sessionId: String,
    val state: String,
    val codeVerifier: String,
    val clientId: String,
    val redirectUri: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val phase: OAuthPhase,
    val consumedCallbackDigest: String? = null,
) {
    override fun toString(): String {
        return "PendingOAuthRecord(" +
            "schemaVersion=$schemaVersion, " +
            "sessionId=$sessionId, " +
            "state=[REDACTED], " +
            "codeVerifier=[REDACTED], " +
            "clientId=$clientId, " +
            "redirectUri=$redirectUri, " +
            "createdAtMs=$createdAtMs, " +
            "expiresAtMs=$expiresAtMs, " +
            "phase=$phase, " +
            "hasConsumedDigest=${consumedCallbackDigest != null}" +
            ")"
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

/**
 * Secret-free allowlisted user model aligned with itch.io butler `User` schema.
 */
data class SafeUser(
    val id: Long,
    val username: String,
    val displayName: String,
    val developer: Boolean,
    val pressUser: Boolean,
    val url: String,
    val coverUrl: String,
    val stillCoverUrl: String,
)

/**
 * Secret-free allowlisted profile model aligned with itch.io butler `Profile` schema.
 *
 * Session cookies, tokens, and authorization secrets are strictly excluded.
 */
data class SafeProfile(
    val id: Long,
    val lastConnected: String,
    val user: SafeUser,
)

/**
 * Result returned by [OAuthSessionManager.startSession].
 *
 * [authorizationUrl] is intended strictly for the native browser/Custom Tabs launcher and
 * must never be exposed to JavaScript or logged.
 */
data class OAuthStartResult(
    val sessionId: String,
    val authorizationUrl: String,
    val expiresAtMs: Long,
) {
    override fun toString(): String {
        return "OAuthStartResult(sessionId=$sessionId, authorizationUrl=[REDACTED], expiresAtMs=$expiresAtMs)"
    }
}

/**
 * Secret-free public status snapshot safe to expose across native/JS boundaries and logs.
 */
data class OAuthStatusSnapshot(
    val phase: OAuthPhase,
    val sessionId: String? = null,
    val expiresAtMs: Long? = null,
    val profile: SafeProfile? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val retryAllowed: Boolean = true,
)

/**
 * Internal single-use exchange request handed to an injected [OAuthRpcExchanger].
 */
data class OAuthExchangeRequest(
    val code: String,
    val codeVerifier: String,
    val redirectUri: String,
    val clientId: String,
    val deviceInfo: String?,
    val timeoutMs: Long,
) {
    override fun toString(): String {
        return "OAuthExchangeRequest(" +
            "code=[REDACTED], " +
            "codeVerifier=[REDACTED], " +
            "redirectUri=$redirectUri, " +
            "clientId=$clientId, " +
            "hasDeviceInfo=${deviceInfo != null}, " +
            "timeoutMs=$timeoutMs" +
            ")"
    }
}

/**
 * Outcome returned by an [OAuthRpcExchanger].
 */
sealed class OAuthExchangeResult {
    data class Success(val profile: SafeProfile) : OAuthExchangeResult()
    data class Failure(
        val errorCode: OAuthErrorCode,
        val safeMessage: String,
    ) : OAuthExchangeResult()
}

/**
 * Abstraction for the native Butler OAuth exchange RPC.
 *
 * Phase 3G.1A intentionally provides no live implementation.
 */
fun interface OAuthRpcExchanger {
    fun loginWithOAuthCode(request: OAuthExchangeRequest): OAuthExchangeResult
}

/**
 * Default exchanger used in Phase 3G.1A so production authentication remains unavailable.
 */
object UnavailableOAuthRpcExchanger : OAuthRpcExchanger {
    override fun loginWithOAuthCode(request: OAuthExchangeRequest): OAuthExchangeResult {
        return OAuthExchangeResult.Failure(
            errorCode = OAuthErrorCode.EXCHANGE_UNAVAILABLE,
            safeMessage = "Native OAuth exchange is not enabled in this build.",
        )
    }
}

/**
 * Injectable clock for deterministic expiry tests.
 */
fun interface OAuthClock {
    fun nowEpochMs(): Long
}

object SystemOAuthClock : OAuthClock {
    override fun nowEpochMs(): Long = System.currentTimeMillis()
}

/**
 * Injectable random byte generator (defaults to [SecureRandom]).
 */
fun interface OAuthRandomSource {
    fun nextBytes(size: Int): ByteArray
}

class SecureRandomSource(
    private val secureRandom: SecureRandom = SecureRandom(),
) : OAuthRandomSource {
    override fun nextBytes(size: Int): ByteArray {
        require(size > 0) { "Random byte length must be positive." }
        return ByteArray(size).also(secureRandom::nextBytes)
    }
}

/**
 * Result of reading persisted pending OAuth session state.
 */
sealed class OAuthStoreLoadResult {
    data object Empty : OAuthStoreLoadResult()
    data class Found(val record: PendingOAuthRecord) : OAuthStoreLoadResult()
    data class RecoveredCorrupt(val reason: String) : OAuthStoreLoadResult()
}

/**
 * Injectable encrypted persistence contract for [PendingOAuthRecord].
 */
interface OAuthPendingStore {
    @Throws(OAuthStorageException::class)
    fun save(record: PendingOAuthRecord)

    fun load(): OAuthStoreLoadResult

    fun clear()
}

enum class OAuthStorageFailureKind {
    KEY_INVALIDATED,
    CORRUPTED,
    IO_FAILURE,
}

class OAuthStorageException(
    val kind: OAuthStorageFailureKind,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Typed validation failure for invalid [OAuthConfig] inputs.
 */
class OAuthConfigurationException(message: String) : IllegalArgumentException(message)
