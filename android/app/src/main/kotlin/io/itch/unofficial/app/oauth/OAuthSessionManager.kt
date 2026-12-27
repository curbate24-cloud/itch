package io.itch.unofficial.app.oauth

import java.util.UUID

/**
 * Thread-safe native OAuth session state machine (Phase 3G.1A).
 *
 * Guarantees:
 * - Strict legal phase transitions enforced under a single lock.
 * - Network/RPC exchange runs outside the lock; state transitions are atomic.
 * - Authorization codes are single-use and NEVER automatically retried.
 * - `state` and `codeVerifier` are wiped from persisted storage as soon as a callback is consumed.
 * - Secret values (`code`, `codeVerifier`, `state`) are never included in [OAuthStatusSnapshot]
 *   and are redacted if echoed inside exchanger error messages.
 * - Production builds default to [UnavailableOAuthRpcExchanger] until Phase 3G.2+ is authorized.
 */
class OAuthSessionManager(
    private val config: OAuthConfig,
    private val store: OAuthPendingStore,
    private val rpcExchanger: OAuthRpcExchanger = UnavailableOAuthRpcExchanger,
    private val clock: OAuthClock = SystemOAuthClock,
    private val randomSource: OAuthRandomSource = SecureRandomSource(),
    private val sessionIdGenerator: () -> String = { UUID.randomUUID().toString() },
    private val maxDedupEntries: Int = DEFAULT_MAX_DEDUP_ENTRIES,
) {
    private val lock = Any()
    private var recovered = false
    private var currentStatus = OAuthStatusSnapshot(phase = OAuthPhase.IDLE)
    private var activeRecord: PendingOAuthRecord? = null
    private val handledCallbackDigests = LinkedHashSet<String>()

    init {
        require(maxDedupEntries > 0) { "maxDedupEntries must be positive." }
    }

    /**
     * Loads and reconciles persisted pending state after process restart.
     * Safe to call multiple times; calling it resets in-memory state strictly from durable storage.
     */
    fun recoverAfterProcessRestart(): OAuthStatusSnapshot {
        synchronized(lock) {
            recovered = true
            activeRecord = null
            currentStatus = OAuthStatusSnapshot(phase = OAuthPhase.IDLE)
            reconcileFromStoreLocked()
            return currentStatus
        }
    }

    /**
     * Idempotently reconciles persisted pending/interrupted state once without wiping
     * an already-recovered or already-completed in-memory session.
     *
     * Safe to run on startup concurrently with cold-start callback delivery.
     */
    fun recoverIfNeeded(): OAuthStatusSnapshot {
        synchronized(lock) {
            ensureRecoveredLocked()
            reconcileExpiryLocked()
            return currentStatus
        }
    }

    /**
     * Starts a new OAuth PKCE session and returns the native-only authorization URL.
     *
     * Rejects with [OAuthSessionException] carrying [OAuthErrorCode.ALREADY_IN_PROGRESS]
     * if a non-expired [OAuthPhase.PENDING] session is active and [forceReplace] is false,
     * or unconditionally while an exchange is in [OAuthPhase.EXCHANGING].
     */
    @Throws(OAuthConfigurationException::class, OAuthStorageException::class, OAuthSessionException::class)
    fun startSession(forceReplace: Boolean = false): OAuthStartResult {
        OAuthCallbackValidator.validateConfig(config)

        synchronized(lock) {
            ensureRecoveredLocked()
            reconcileExpiryLocked()

            val existing = activeRecord
            if (existing != null && currentStatus.phase == OAuthPhase.PENDING && !forceReplace) {
                throw OAuthSessionException(
                    OAuthErrorCode.ALREADY_IN_PROGRESS,
                    "An OAuth sign-in session is already in progress.",
                )
            }
            if (currentStatus.phase == OAuthPhase.EXCHANGING) {
                throw OAuthSessionException(
                    OAuthErrorCode.ALREADY_IN_PROGRESS,
                    "Cannot replace an OAuth sign-in session while an exchange is in progress.",
                )
            }

            val now = clock.nowEpochMs()
            val expiresAt = now + config.sessionTtlMs
            val sessionId = sessionIdGenerator()
            val state = OAuthPkce.generateState(randomSource)
            val codeVerifier = OAuthPkce.generateCodeVerifier(randomSource)
            val codeChallenge = OAuthPkce.computeCodeChallengeS256(codeVerifier)
            val authorizationUrl = OAuthPkce.buildAuthorizationUrl(config, state, codeChallenge)

            val record = PendingOAuthRecord(
                sessionId = sessionId,
                state = state,
                codeVerifier = codeVerifier,
                clientId = config.clientId,
                redirectUri = config.redirectUri,
                createdAtMs = now,
                expiresAtMs = expiresAt,
                phase = OAuthPhase.PENDING,
            )

            try {
                store.save(record)
            } catch (ex: OAuthStorageException) {
                store.clear()
                activeRecord = null
                transitionLocked(
                    to = OAuthPhase.FAILED,
                    errorCode = OAuthErrorCode.STORAGE_ERROR,
                    errorMessage = "Unable to securely persist sign-in session.",
                    retryAllowed = true,
                )
                throw ex
            }

            activeRecord = record
            transitionLocked(
                to = OAuthPhase.PENDING,
                sessionId = sessionId,
                expiresAtMs = expiresAt,
                profile = null,
                errorCode = null,
                errorMessage = null,
                retryAllowed = true,
            )

            return OAuthStartResult(
                sessionId = sessionId,
                authorizationUrl = authorizationUrl,
                expiresAtMs = expiresAt,
            )
        }
    }

    /**
     * Marks a [OAuthPhase.PENDING] session as failed if launching the external browser fails.
     */
    fun markBrowserLaunchFailed(sessionId: String): OAuthStatusSnapshot {
        synchronized(lock) {
            ensureRecoveredLocked()
            val record = activeRecord
            if (record == null || record.sessionId != sessionId || currentStatus.phase != OAuthPhase.PENDING) {
                return currentStatus
            }
            store.clear()
            activeRecord = null
            transitionLocked(
                to = OAuthPhase.FAILED,
                sessionId = sessionId,
                errorCode = OAuthErrorCode.BROWSER_LAUNCH_FAILED,
                errorMessage = "Could not open browser for sign-in.",
                retryAllowed = true,
            )
            return currentStatus
        }
    }

    /**
     * Single authoritative processor for an incoming OAuth redirect callback URI.
     *
     * Performs strict URI validation, deduplication, expiry check, constant-time `state`
     * verification, atomic consumption (wiping secrets from disk prior to RPC), and a single
     * exchange attempt outside the lock.
     */
    fun handleCallbackUri(rawUri: String): OAuthStatusSnapshot {
        val callbackDigest = OAuthPkce.sha256Hex(rawUri)

        val exchangeContext: ExchangeContext = synchronized(lock) {
            ensureRecoveredLocked()

            // Duplicate suppression: never re-process an already-handled callback URI.
            if (handledCallbackDigests.contains(callbackDigest)) {
                return currentStatus
            }

            // Preserve in-flight or already-completed sessions from unsolicited callbacks.
            if (currentStatus.phase == OAuthPhase.EXCHANGING || currentStatus.phase == OAuthPhase.SUCCEEDED) {
                return currentStatus
            }

            val record = activeRecord
            if (record == null || currentStatus.phase != OAuthPhase.PENDING) {
                // Do not perform an invalid transition (e.g. IDLE -> FAILED) on unsolicited intents.
                return currentStatus.copy(
                    errorCode = OAuthErrorCode.NO_PENDING_SESSION.wireCode,
                    errorMessage = "No pending sign-in session is active.",
                    retryAllowed = true,
                )
            }

            // Enforce expiry before validation.
            if (clock.nowEpochMs() >= record.expiresAtMs) {
                expireActiveSessionLocked(record.sessionId)
                return currentStatus
            }

            // Ensure persisted session matches the active configuration.
            if (record.clientId != config.clientId || record.redirectUri != config.redirectUri) {
                failActiveSessionLocked(
                    sessionId = record.sessionId,
                    errorCode = OAuthErrorCode.INVALID_CONFIG,
                    message = "Pending sign-in session configuration does not match.",
                    digestToRecord = callbackDigest,
                )
                return currentStatus
            }

            // Transition PENDING -> CALLBACK_RECEIVED -> VALIDATING.
            transitionLocked(
                to = OAuthPhase.CALLBACK_RECEIVED,
                sessionId = record.sessionId,
                expiresAtMs = record.expiresAtMs,
            )
            transitionLocked(
                to = OAuthPhase.VALIDATING,
                sessionId = record.sessionId,
                expiresAtMs = record.expiresAtMs,
            )

            val validation = OAuthCallbackValidator.validateCallbackUri(rawUri, config)
            when (validation) {
                is OAuthCallbackValidator.ValidationResult.Rejected -> {
                    // Reject unsolicited/malformed callbacks without consuming a valid PENDING session.
                    rejectWithoutConsumingLocked(
                        sessionId = record.sessionId,
                        expiresAtMs = record.expiresAtMs,
                        errorCode = validation.errorCode,
                        message = validation.safeMessage,
                        digestToRecord = callbackDigest,
                    )
                    return currentStatus
                }

                is OAuthCallbackValidator.ValidationResult.ProviderError -> {
                    if (!OAuthPkce.constantTimeEquals(record.state, validation.state)) {
                        rejectWithoutConsumingLocked(
                            sessionId = record.sessionId,
                            expiresAtMs = record.expiresAtMs,
                            errorCode = OAuthErrorCode.STATE_MISMATCH,
                            message = "Sign-in state validation failed.",
                            digestToRecord = callbackDigest,
                        )
                        return currentStatus
                    }
                    recordDigestLocked(callbackDigest)
                    store.clear()
                    activeRecord = null
                    if (validation.error == "access_denied") {
                        transitionLocked(
                            to = OAuthPhase.CANCELLED,
                            sessionId = record.sessionId,
                            errorCode = OAuthErrorCode.CANCELLED,
                            errorMessage = "Sign-in was cancelled.",
                            retryAllowed = true,
                        )
                    } else {
                        transitionLocked(
                            to = OAuthPhase.FAILED,
                            sessionId = record.sessionId,
                            errorCode = OAuthErrorCode.PROVIDER_ERROR,
                            errorMessage = describeProviderError(validation.error),
                            retryAllowed = true,
                        )
                    }
                    return currentStatus
                }

                is OAuthCallbackValidator.ValidationResult.ValidCode -> {
                    if (!OAuthPkce.constantTimeEquals(record.state, validation.state)) {
                        rejectWithoutConsumingLocked(
                            sessionId = record.sessionId,
                            expiresAtMs = record.expiresAtMs,
                            errorCode = OAuthErrorCode.STATE_MISMATCH,
                            message = "Sign-in state validation failed.",
                            digestToRecord = callbackDigest,
                        )
                        return currentStatus
                    }

                    // Atomically consume session: persist secret-free EXCHANGING marker before RPC.
                    val exchangeMarker = PendingOAuthRecord(
                        schemaVersion = record.schemaVersion,
                        sessionId = record.sessionId,
                        state = "",
                        codeVerifier = "",
                        clientId = record.clientId,
                        redirectUri = record.redirectUri,
                        createdAtMs = record.createdAtMs,
                        expiresAtMs = record.expiresAtMs,
                        phase = OAuthPhase.EXCHANGING,
                        consumedCallbackDigest = callbackDigest,
                    )
                    try {
                        store.save(exchangeMarker)
                    } catch (_: OAuthStorageException) {
                        failActiveSessionLocked(
                            sessionId = record.sessionId,
                            errorCode = OAuthErrorCode.STORAGE_ERROR,
                            message = "Failed to consume pending sign-in session securely.",
                            digestToRecord = callbackDigest,
                        )
                        return currentStatus
                    }

                    recordDigestLocked(callbackDigest)
                    activeRecord = exchangeMarker
                    transitionLocked(
                        to = OAuthPhase.EXCHANGING,
                        sessionId = record.sessionId,
                        expiresAtMs = record.expiresAtMs,
                        errorCode = null,
                        errorMessage = null,
                        retryAllowed = false,
                    )

                    ExchangeContext(
                        sessionId = record.sessionId,
                        originalState = record.state,
                        request = OAuthExchangeRequest(
                            code = validation.code,
                            codeVerifier = record.codeVerifier,
                            redirectUri = record.redirectUri,
                            clientId = record.clientId,
                            deviceInfo = config.deviceInfo,
                            timeoutMs = config.exchangeTimeoutMs,
                        ),
                    )
                }
            }
        }

        // Single exchange attempt outside lock. NEVER automatically retried.
        val exchangeResult = try {
            rpcExchanger.loginWithOAuthCode(exchangeContext.request)
        } catch (_: Throwable) {
            OAuthExchangeResult.Failure(
                errorCode = OAuthErrorCode.EXCHANGE_UNAVAILABLE,
                safeMessage = "Sign-in exchange failed unexpectedly.",
            )
        }

        synchronized(lock) {
            // If cancelled or superseded by a newer session during RPC, ignore late result.
            if (
                activeRecord?.sessionId != exchangeContext.sessionId ||
                currentStatus.phase != OAuthPhase.EXCHANGING
            ) {
                return currentStatus
            }

            store.clear()
            activeRecord = null

            when (exchangeResult) {
                is OAuthExchangeResult.Success -> {
                    transitionLocked(
                        to = OAuthPhase.SUCCEEDED,
                        sessionId = exchangeContext.sessionId,
                        expiresAtMs = null,
                        profile = exchangeResult.profile,
                        errorCode = null,
                        errorMessage = null,
                        retryAllowed = true,
                    )
                }

                is OAuthExchangeResult.Failure -> {
                    val sanitized = sanitizeErrorMessage(
                        message = exchangeResult.safeMessage,
                        secrets = listOf(
                            exchangeContext.request.code,
                            exchangeContext.request.codeVerifier,
                            exchangeContext.originalState,
                        ),
                    )
                    transitionLocked(
                        to = OAuthPhase.FAILED,
                        sessionId = exchangeContext.sessionId,
                        expiresAtMs = null,
                        profile = null,
                        errorCode = exchangeResult.errorCode,
                        errorMessage = sanitized,
                        retryAllowed = true,
                    )
                }
            }
            return currentStatus
        }
    }

    /**
     * Cancels an active session idempotently and deletes persisted secrets.
     */
    fun cancelSession(sessionId: String? = null): OAuthStatusSnapshot {
        synchronized(lock) {
            ensureRecoveredLocked()
            val record = activeRecord
            if (sessionId != null && record != null && record.sessionId != sessionId) {
                return currentStatus
            }
            when (currentStatus.phase) {
                OAuthPhase.PENDING,
                OAuthPhase.CALLBACK_RECEIVED,
                OAuthPhase.VALIDATING,
                OAuthPhase.EXCHANGING,
                -> {
                    val cancelledId = record?.sessionId
                    store.clear()
                    activeRecord = null
                    transitionLocked(
                        to = OAuthPhase.CANCELLED,
                        sessionId = cancelledId,
                        expiresAtMs = null,
                        profile = null,
                        errorCode = OAuthErrorCode.CANCELLED,
                        errorMessage = "Sign-in was cancelled.",
                        retryAllowed = true,
                    )
                }

                OAuthPhase.IDLE,
                OAuthPhase.SUCCEEDED,
                OAuthPhase.CANCELLED,
                OAuthPhase.FAILED,
                OAuthPhase.EXPIRED,
                -> Unit
            }
            return currentStatus
        }
    }

    /**
     * Resets session state to [OAuthPhase.IDLE] and removes any persisted pending record.
     *
     * Used on logout so re-entering the login screen never immediately re-dispatches a
     * previously succeeded profile snapshot. Active non-terminal sessions are first
     * transitioned through [OAuthPhase.CANCELLED].
     */
    fun resetSession(): OAuthStatusSnapshot {
        synchronized(lock) {
            ensureRecoveredLocked()
            when (currentStatus.phase) {
                OAuthPhase.PENDING,
                OAuthPhase.CALLBACK_RECEIVED,
                OAuthPhase.VALIDATING,
                OAuthPhase.EXCHANGING,
                -> {
                    val cancelledId = activeRecord?.sessionId
                    store.clear()
                    activeRecord = null
                    transitionLocked(
                        to = OAuthPhase.CANCELLED,
                        sessionId = cancelledId,
                        expiresAtMs = null,
                        profile = null,
                        errorCode = OAuthErrorCode.CANCELLED,
                        errorMessage = "Sign-in was cancelled.",
                        retryAllowed = true,
                    )
                }

                OAuthPhase.IDLE,
                OAuthPhase.SUCCEEDED,
                OAuthPhase.CANCELLED,
                OAuthPhase.FAILED,
                OAuthPhase.EXPIRED,
                -> Unit
            }
            store.clear()
            activeRecord = null
            if (currentStatus.phase != OAuthPhase.IDLE) {
                transitionLocked(
                    to = OAuthPhase.IDLE,
                    sessionId = null,
                    expiresAtMs = null,
                    profile = null,
                    errorCode = null,
                    errorMessage = null,
                    retryAllowed = true,
                )
            }
            return currentStatus
        }
    }

    /**
     * Returns the current secret-free session status snapshot, lazily reconciling expiry.
     */
    fun getStatus(): OAuthStatusSnapshot {
        synchronized(lock) {
            ensureRecoveredLocked()
            reconcileExpiryLocked()
            return currentStatus
        }
    }

    private fun ensureRecoveredLocked() {
        if (!recovered) {
            recovered = true
            reconcileFromStoreLocked()
        }
    }

    private fun reconcileFromStoreLocked() {
        when (val loaded = store.load()) {
            is OAuthStoreLoadResult.Empty -> Unit

            is OAuthStoreLoadResult.RecoveredCorrupt -> {
                activeRecord = null
                transitionLocked(
                    to = OAuthPhase.FAILED,
                    sessionId = null,
                    expiresAtMs = null,
                    profile = null,
                    errorCode = OAuthErrorCode.STORAGE_ERROR,
                    errorMessage = "Previous sign-in session could not be recovered.",
                    retryAllowed = true,
                )
            }

            is OAuthStoreLoadResult.Found -> {
                val record = loaded.record
                record.consumedCallbackDigest?.let { recordDigestLocked(it) }
                when (record.phase) {
                    OAuthPhase.EXCHANGING -> {
                        // Interrupted exchange: never retry single-use authorization codes.
                        store.clear()
                        activeRecord = null
                        transitionLocked(
                            to = OAuthPhase.FAILED,
                            sessionId = record.sessionId,
                            expiresAtMs = null,
                            profile = null,
                            errorCode = OAuthErrorCode.EXCHANGE_UNAVAILABLE,
                            errorMessage = "Sign-in was interrupted before completion. Please start a new sign-in.",
                            retryAllowed = true,
                        )
                    }

                    OAuthPhase.PENDING -> {
                        if (clock.nowEpochMs() >= record.expiresAtMs) {
                            store.clear()
                            activeRecord = null
                            transitionLocked(
                                to = OAuthPhase.EXPIRED,
                                sessionId = record.sessionId,
                                expiresAtMs = null,
                                profile = null,
                                errorCode = OAuthErrorCode.SESSION_EXPIRED,
                                errorMessage = "Sign-in session expired. Please try again.",
                                retryAllowed = true,
                            )
                        } else if (record.clientId != config.clientId || record.redirectUri != config.redirectUri) {
                            store.clear()
                            activeRecord = null
                            transitionLocked(
                                to = OAuthPhase.FAILED,
                                sessionId = record.sessionId,
                                expiresAtMs = null,
                                profile = null,
                                errorCode = OAuthErrorCode.INVALID_CONFIG,
                                errorMessage = "Pending sign-in session configuration does not match.",
                                retryAllowed = true,
                            )
                        } else if (record.state.isBlank() || record.codeVerifier.isBlank()) {
                            store.clear()
                            activeRecord = null
                            transitionLocked(
                                to = OAuthPhase.FAILED,
                                sessionId = record.sessionId,
                                expiresAtMs = null,
                                profile = null,
                                errorCode = OAuthErrorCode.STORAGE_ERROR,
                                errorMessage = "Pending sign-in session is incomplete.",
                                retryAllowed = true,
                            )
                        } else {
                            activeRecord = record
                            transitionLocked(
                                to = OAuthPhase.PENDING,
                                sessionId = record.sessionId,
                                expiresAtMs = record.expiresAtMs,
                                profile = null,
                                errorCode = null,
                                errorMessage = null,
                                retryAllowed = true,
                            )
                        }
                    }

                    else -> {
                        store.clear()
                        activeRecord = null
                        transitionLocked(
                            to = OAuthPhase.FAILED,
                            sessionId = record.sessionId,
                            expiresAtMs = null,
                            profile = null,
                            errorCode = OAuthErrorCode.STORAGE_ERROR,
                            errorMessage = "Pending sign-in session had an invalid state.",
                            retryAllowed = true,
                        )
                    }
                }
            }
        }
    }

    private fun reconcileExpiryLocked() {
        val record = activeRecord ?: return
        if (currentStatus.phase == OAuthPhase.PENDING && clock.nowEpochMs() >= record.expiresAtMs) {
            expireActiveSessionLocked(record.sessionId)
        }
    }

    private fun expireActiveSessionLocked(sessionId: String) {
        store.clear()
        activeRecord = null
        transitionLocked(
            to = OAuthPhase.EXPIRED,
            sessionId = sessionId,
            expiresAtMs = null,
            profile = null,
            errorCode = OAuthErrorCode.SESSION_EXPIRED,
            errorMessage = "Sign-in session expired. Please try again.",
            retryAllowed = true,
        )
    }

    private fun failActiveSessionLocked(
        sessionId: String,
        errorCode: OAuthErrorCode,
        message: String,
        digestToRecord: String?,
    ) {
        digestToRecord?.let { recordDigestLocked(it) }
        store.clear()
        activeRecord = null
        transitionLocked(
            to = OAuthPhase.FAILED,
            sessionId = sessionId,
            expiresAtMs = null,
            profile = null,
            errorCode = errorCode,
            errorMessage = message,
            retryAllowed = true,
        )
    }

    private fun rejectWithoutConsumingLocked(
        sessionId: String,
        expiresAtMs: Long,
        errorCode: OAuthErrorCode,
        message: String,
        digestToRecord: String,
    ) {
        recordDigestLocked(digestToRecord)
        transitionLocked(
            to = OAuthPhase.PENDING,
            sessionId = sessionId,
            expiresAtMs = expiresAtMs,
            profile = null,
            errorCode = errorCode,
            errorMessage = message,
            retryAllowed = true,
        )
    }

    private fun recordDigestLocked(digest: String) {
        if (handledCallbackDigests.contains(digest)) return
        while (handledCallbackDigests.size >= maxDedupEntries) {
            val oldest = handledCallbackDigests.iterator()
            if (oldest.hasNext()) {
                oldest.next()
                oldest.remove()
            } else {
                break
            }
        }
        handledCallbackDigests.add(digest)
    }

    private fun transitionLocked(
        to: OAuthPhase,
        sessionId: String? = currentStatus.sessionId,
        expiresAtMs: Long? = null,
        profile: SafeProfile? = null,
        errorCode: OAuthErrorCode? = null,
        errorMessage: String? = null,
        retryAllowed: Boolean = true,
    ) {
        val from = currentStatus.phase
        if (!isLegalTransition(from, to)) {
            throw IllegalStateException("Illegal OAuth state transition: $from -> $to")
        }
        currentStatus = OAuthStatusSnapshot(
            phase = to,
            sessionId = sessionId,
            expiresAtMs = expiresAtMs,
            profile = profile,
            errorCode = errorCode?.wireCode,
            errorMessage = errorMessage,
            retryAllowed = retryAllowed,
        )
    }

    private data class ExchangeContext(
        val sessionId: String,
        val originalState: String,
        val request: OAuthExchangeRequest,
    )

    companion object {
        const val DEFAULT_MAX_DEDUP_ENTRIES = 16

        private val ALLOWED_TRANSITIONS: Map<OAuthPhase, Set<OAuthPhase>> = mapOf(
            OAuthPhase.IDLE to setOf(
                OAuthPhase.PENDING,
                OAuthPhase.FAILED,
                OAuthPhase.EXPIRED,
            ),
            OAuthPhase.PENDING to setOf(
                OAuthPhase.PENDING,
                OAuthPhase.CALLBACK_RECEIVED,
                OAuthPhase.CANCELLED,
                OAuthPhase.FAILED,
                OAuthPhase.EXPIRED,
            ),
            OAuthPhase.CALLBACK_RECEIVED to setOf(
                OAuthPhase.VALIDATING,
                OAuthPhase.CANCELLED,
                OAuthPhase.FAILED,
                OAuthPhase.EXPIRED,
            ),
            OAuthPhase.VALIDATING to setOf(
                OAuthPhase.PENDING,
                OAuthPhase.EXCHANGING,
                OAuthPhase.CANCELLED,
                OAuthPhase.FAILED,
                OAuthPhase.EXPIRED,
            ),
            OAuthPhase.EXCHANGING to setOf(
                OAuthPhase.SUCCEEDED,
                OAuthPhase.CANCELLED,
                OAuthPhase.FAILED,
            ),
            OAuthPhase.SUCCEEDED to setOf(OAuthPhase.PENDING, OAuthPhase.IDLE),
            OAuthPhase.CANCELLED to setOf(OAuthPhase.PENDING, OAuthPhase.IDLE),
            OAuthPhase.FAILED to setOf(OAuthPhase.PENDING, OAuthPhase.IDLE),
            OAuthPhase.EXPIRED to setOf(OAuthPhase.PENDING, OAuthPhase.IDLE),
        )

        @JvmStatic
        fun isLegalTransition(from: OAuthPhase, to: OAuthPhase): Boolean {
            return ALLOWED_TRANSITIONS[from]?.contains(to) == true
        }

        /**
         * Maps allowlisted, already-sanitized OAuth error tokens to actionable user-facing
         * messages without echoing arbitrary provider text or secrets.
         */
        @JvmStatic
        internal fun describeProviderError(sanitizedError: String): String {
            return when (sanitizedError.lowercase()) {
                "invalid_client", "unauthorized_client" ->
                    "itch.io rejected this app's OAuth client ID."

                "redirect_uri_mismatch", "invalid_redirect_uri" ->
                    "itch.io rejected the Android redirect URI configuration."

                "invalid_scope" ->
                    "itch.io rejected the requested OAuth scope."

                "invalid_request" ->
                    "itch.io rejected the OAuth sign-in request."

                "server_error", "temporarily_unavailable" ->
                    "itch.io sign-in is temporarily unavailable. Please try again."

                else ->
                    "Authorization provider returned an error."
            }
        }

        internal fun sanitizeErrorMessage(message: String, secrets: List<String>): String {
            var clean = message.trim()
            for (secret in secrets) {
                if (secret.isNotEmpty()) {
                    clean = clean.replace(secret, "[REDACTED]")
                }
            }
            clean = buildString(clean.length.coerceAtMost(200)) {
                for (ch in clean) {
                    if (length >= 200) break
                    append(if (ch.code in 0x00..0x1F || ch.code == 0x7F) ' ' else ch)
                }
            }.trim()
            return clean.ifEmpty { "Sign-in exchange failed." }
        }
    }
}

class OAuthSessionException(
    val errorCode: OAuthErrorCode,
    message: String,
) : IllegalStateException(message)
