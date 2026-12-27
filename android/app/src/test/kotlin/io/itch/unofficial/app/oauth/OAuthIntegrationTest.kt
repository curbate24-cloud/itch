package io.itch.unofficial.app.oauth

import io.itch.unofficial.app.ButlerProcessManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * JVM unit tests for Phase 3G.2 native OAuth integration components:
 * - [AndroidOAuthConfig]
 * - [ButlerOAuthRpcExchanger]
 * - [OAuthCallbackRouter]
 * - Integrated [OAuthSessionManager] + exchanger + router lifecycle
 */
class OAuthIntegrationTest {

    private class InMemoryPendingStore : OAuthPendingStore {
        var record: PendingOAuthRecord? = null
        override fun save(record: PendingOAuthRecord) {
            this.record = record
        }

        override fun load(): OAuthStoreLoadResult {
            val current = record ?: return OAuthStoreLoadResult.Empty
            return OAuthStoreLoadResult.Found(current)
        }

        override fun clear() {
            record = null
        }
    }

    private class MutableClock(var nowMs: Long = 1_700_000_000_000L) : OAuthClock {
        override fun nowEpochMs(): Long = nowMs
    }

    private class FakeTransport(
        private val onCall: (String, Map<String, Any?>, String, Long) -> Map<String, Any?>,
        private val onCancel: (String) -> Boolean = { true },
    ) : ButlerOAuthRpcExchanger.RpcTransport {
        val callCount = AtomicInteger(0)
        val cancelledIds = mutableListOf<String>()

        override fun call(
            method: String,
            params: Map<String, Any?>,
            clientRequestId: String,
            timeoutMs: Long,
        ): Map<String, Any?> {
            callCount.incrementAndGet()
            return onCall(method, params, clientRequestId, timeoutMs)
        }

        override fun cancel(clientRequestId: String): Boolean {
            synchronized(cancelledIds) {
                cancelledIds.add(clientRequestId)
            }
            return onCancel(clientRequestId)
        }
    }

    private fun validRequest(): OAuthExchangeRequest = OAuthExchangeRequest(
        code = "super-secret-auth-code-123",
        codeVerifier = "super-secret-verifier-xyz-45678901234567890",
        redirectUri = AndroidOAuthConfig.REDIRECT_URI,
        clientId = AndroidOAuthConfig.DEV_CLIENT_ID,
        deviceInfo = AndroidOAuthConfig.DEVICE_INFO,
        timeoutMs = 15_000L,
    )

    private fun sampleButlerSuccessResponse(): Map<String, Any?> = mapOf(
        "profile" to mapOf(
            "id" to 42L,
            "lastConnected" to "2026-12-27T08:00:00Z",
            "unexpectedSecret" to "must-be-dropped",
            "user" to mapOf(
                "id" to 42L,
                "username" to "indie_dev",
                "displayName" to "Indie Dev",
                "developer" to true,
                "pressUser" to false,
                "url" to "https://indie-dev.itch.io",
                "coverUrl" to "https://img.itch.zone/avatar.png",
                "stillCoverUrl" to "javascript:alert(1)",
            ),
        ),
        "cookie" to mapOf(
            "itchio_token" to "NEVER_EXPOSE_THIS_COOKIE",
        ),
    )

    @Test
    fun defaultConfig_hasLiveDisabledAndExactDesktopRedirectUri() {
        val runtime = AndroidOAuthConfig.defaultConfig()
        assertFalse("Live OAuth MUST default to false", runtime.liveEnabled)
        assertEquals("itch", AndroidOAuthConfig.REDIRECT_SCHEME)
        assertEquals("oauth-callback", AndroidOAuthConfig.REDIRECT_HOST)
        assertEquals("itch://oauth-callback", runtime.oauthConfig.redirectUri)
        assertEquals("85252daf268d27fbefac93e1ac462bfd", runtime.oauthConfig.clientId)
        OAuthCallbackValidator.validateConfig(runtime.oauthConfig)
    }

    @Test
    fun authorizationUrlAndExchange_useIdenticalItchOauthCallbackRedirectUri() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val capturedParams = AtomicReference<Map<String, Any?>?>()
        val transport = FakeTransport(
            onCall = { _, params, _, _ ->
                capturedParams.set(params)
                sampleButlerSuccessResponse()
            },
        )
        val manager = OAuthSessionManager(
            config = config,
            store = store,
            rpcExchanger = ButlerOAuthRpcExchanger(transport),
        )

        val start = manager.startSession()
        assertTrue(
            "Authorization URL must contain RFC 3986 encoded itch://oauth-callback",
            start.authorizationUrl.contains("redirect_uri=itch%3A%2F%2Foauth-callback"),
        )
        assertTrue(
            "Authorization URL must enforce PKCE S256",
            start.authorizationUrl.contains("code_challenge_method=S256"),
        )
        assertTrue(
            "Authorization URL must contain client_id",
            start.authorizationUrl.contains("client_id=${AndroidOAuthConfig.DEV_CLIENT_ID}"),
        )

        val state = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)?.groupValues?.get(1)!!
        val status = manager.handleCallbackUri("itch://oauth-callback?code=parity-code&state=$state")
        assertEquals(OAuthPhase.SUCCEEDED, status.phase)
        assertEquals("itch://oauth-callback", capturedParams.get()?.get("redirectUri"))
        assertEquals(AndroidOAuthConfig.DEV_CLIENT_ID, capturedParams.get()?.get("clientId"))
        assertEquals("parity-code", capturedParams.get()?.get("code"))
        assertTrue((capturedParams.get()?.get("codeVerifier") as? String).orEmpty().isNotBlank())
    }

    @Test
    fun butlerExchanger_forwardsParamsAndStripsCookieAndUnsafeUrls() {
        val capturedMethod = AtomicReference<String?>()
        val capturedParams = AtomicReference<Map<String, Any?>?>()
        val capturedTimeout = AtomicReference<Long?>()
        val transport = FakeTransport(
            onCall = { method, params, _, timeout ->
                capturedMethod.set(method)
                capturedParams.set(params)
                capturedTimeout.set(timeout)
                sampleButlerSuccessResponse()
            },
        )
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val req = validRequest()

        val result = exchanger.loginWithOAuthCode(req)
        assertTrue(result is OAuthExchangeResult.Success)
        val profile = (result as OAuthExchangeResult.Success).profile

        assertEquals(ButlerOAuthRpcExchanger.RPC_METHOD, capturedMethod.get())
        assertEquals(req.code, capturedParams.get()?.get("code"))
        assertEquals(req.codeVerifier, capturedParams.get()?.get("codeVerifier"))
        assertEquals(req.redirectUri, capturedParams.get()?.get("redirectUri"))
        assertEquals(req.clientId, capturedParams.get()?.get("clientId"))
        assertEquals(req.deviceInfo, capturedParams.get()?.get("deviceInfo"))
        assertEquals(15_000L, capturedTimeout.get())

        assertEquals(42L, profile.id)
        assertEquals(42L, profile.user.id)
        assertEquals("indie_dev", profile.user.username)
        assertEquals("Indie Dev", profile.user.displayName)
        assertTrue(profile.user.developer)
        assertFalse(profile.user.pressUser)
        assertEquals("https://indie-dev.itch.io", profile.user.url)
        assertEquals("https://img.itch.zone/avatar.png", profile.user.coverUrl)
        assertEquals("", profile.user.stillCoverUrl)
        assertFalse(profile.toString().contains("NEVER_EXPOSE_THIS_COOKIE"))
        assertFalse(profile.toString().contains("must-be-dropped"))
    }

    @Test
    fun butlerExchanger_rejectsInvalidProfilesAndMissingSecretsWithoutCallingTransport() {
        val transport = FakeTransport(onCall = { _, _, _, _ -> emptyMap() })
        val exchanger = ButlerOAuthRpcExchanger(transport)

        val blankCodeResult = exchanger.loginWithOAuthCode(validRequest().copy(code = " "))
        assertTrue(blankCodeResult is OAuthExchangeResult.Failure)
        assertEquals(OAuthErrorCode.INVALID_CALLBACK, (blankCodeResult as OAuthExchangeResult.Failure).errorCode)
        assertEquals(0, transport.callCount.get())

        assertTrue(ButlerOAuthRpcExchanger.parseExchangeResponse(emptyMap()) is OAuthExchangeResult.Failure)
        assertTrue(
            ButlerOAuthRpcExchanger.parseExchangeResponse(
                mapOf("profile" to mapOf("id" to 0L, "user" to mapOf("id" to 1L, "username" to "ok"))),
            ) is OAuthExchangeResult.Failure,
        )
        assertTrue(
            ButlerOAuthRpcExchanger.parseExchangeResponse(
                mapOf("profile" to mapOf("id" to 1L, "user" to mapOf("id" to 1L, "username" to " "))),
            ) is OAuthExchangeResult.Failure,
        )
    }

    @Test
    fun butlerExchanger_mapsTimeoutCancelledUnavailableAndScrubsRpcSecrets() {
        val req = validRequest()

        val timeoutExchanger = ButlerOAuthRpcExchanger(
            FakeTransport(
                onCall = { _, _, _, _ ->
                    throw ButlerProcessManager.ButlerException(
                        code = ButlerProcessManager.CODE_TIMEOUT,
                        message = "timed out echoing ${req.code}",
                    )
                },
            ),
        )
        val timeoutResult = timeoutExchanger.loginWithOAuthCode(req) as OAuthExchangeResult.Failure
        assertEquals(OAuthErrorCode.EXCHANGE_TIMEOUT, timeoutResult.errorCode)
        assertFalse(timeoutResult.safeMessage.contains(req.code))

        val cancelledExchanger = ButlerOAuthRpcExchanger(
            FakeTransport(
                onCall = { _, _, _, _ ->
                    throw ButlerProcessManager.ButlerException(
                        code = ButlerProcessManager.CODE_CANCELLED,
                        message = "cancelled",
                    )
                },
            ),
        )
        val cancelledResult = cancelledExchanger.loginWithOAuthCode(req) as OAuthExchangeResult.Failure
        assertEquals(OAuthErrorCode.CANCELLED, cancelledResult.errorCode)

        val unavailableExchanger = ButlerOAuthRpcExchanger(
            FakeTransport(
                onCall = { _, _, _, _ ->
                    throw ButlerProcessManager.ButlerException(
                        code = ButlerProcessManager.CODE_UNAVAILABLE,
                        message = "daemon died",
                    )
                },
            ),
        )
        val unavailableResult = unavailableExchanger.loginWithOAuthCode(req) as OAuthExchangeResult.Failure
        assertEquals(OAuthErrorCode.EXCHANGE_UNAVAILABLE, unavailableResult.errorCode)

        val rpcLeakingCode = ButlerOAuthRpcExchanger(
            FakeTransport(
                onCall = { _, _, _, _ ->
                    throw ButlerProcessManager.ButlerException(
                        code = ButlerProcessManager.CODE_RPC_ERROR,
                        message = "invalid code=${req.code} verifier=${req.codeVerifier}",
                    )
                },
            ),
        )
        val rpcResult = rpcLeakingCode.loginWithOAuthCode(req) as OAuthExchangeResult.Failure
        assertEquals(OAuthErrorCode.EXCHANGE_RPC_ERROR, rpcResult.errorCode)
        assertFalse(rpcResult.safeMessage.contains(req.code))
        assertFalse(rpcResult.safeMessage.contains(req.codeVerifier))

        val rpcLeakingCookie = ButlerOAuthRpcExchanger(
            FakeTransport(
                onCall = { _, _, _, _ ->
                    throw ButlerProcessManager.ButlerException(
                        code = ButlerProcessManager.CODE_RPC_ERROR,
                        message = "bad cookie=secret_session_value",
                    )
                },
            ),
        )
        val cookieResult = rpcLeakingCookie.loginWithOAuthCode(req) as OAuthExchangeResult.Failure
        assertEquals("Sign-in was rejected by itch.io.", cookieResult.safeMessage)
    }

    @Test
    fun butlerExchanger_cancelActiveExchangeCancelsInFlightRequestId() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val transport = FakeTransport(
            onCall = { _, _, _, _ ->
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
                throw ButlerProcessManager.ButlerException(
                    code = ButlerProcessManager.CODE_CANCELLED,
                    message = "cancelled",
                )
            },
        )
        val exchanger = ButlerOAuthRpcExchanger(transport)
        assertFalse(exchanger.cancelActiveExchange())

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<OAuthExchangeResult> {
                exchanger.loginWithOAuthCode(validRequest())
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertTrue(exchanger.cancelActiveExchange())
            release.countDown()

            val result = future.get(2, TimeUnit.SECONDS) as OAuthExchangeResult.Failure
            assertEquals(OAuthErrorCode.CANCELLED, result.errorCode)
            assertEquals(1, transport.cancelledIds.size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun callbackRouter_matchesOnlyConfiguredRedirectAndDeduplicates() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val router = OAuthCallbackRouter(config, maxRecentDigests = 2)

        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent("android.intent.action.MAIN", null),
        )
        // Old rejected custom scheme must NOT be accepted or fallen back to.
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(
                OAuthCallbackRouter.ACTION_VIEW,
                "io.itch.unofficial.oauth://callback?code=abc&state=xyz",
            ),
        )
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(
                OAuthCallbackRouter.ACTION_VIEW,
                "other://oauth-callback?code=abc&state=xyz",
            ),
        )
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(
                OAuthCallbackRouter.ACTION_VIEW,
                "itch://other?code=abc&state=xyz",
            ),
        )
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(
                OAuthCallbackRouter.ACTION_VIEW,
                "itch://oauth-callback/extra?code=abc&state=xyz",
            ),
        )
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(
                OAuthCallbackRouter.ACTION_VIEW,
                "itch://oauth-callback/?code=abc&state=xyz",
            ),
        )

        val uri1 = "itch://oauth-callback?code=one&state=s1"
        val first = router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, uri1)
        assertTrue(first is OAuthCallbackRouter.RouteDecision.Dispatch)
        assertFalse(first.toString().contains("one"))
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Duplicate,
            router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, uri1),
        )

        val uri2 = "itch://oauth-callback?code=two&state=s2"
        val uri3 = "itch://oauth-callback?code=three&state=s3"
        assertTrue(router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, uri2) is OAuthCallbackRouter.RouteDecision.Dispatch)
        assertTrue(router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, uri3) is OAuthCallbackRouter.RouteDecision.Dispatch)
        // Bounded cache size 2 evicted uri1.
        assertTrue(router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, uri1) is OAuthCallbackRouter.RouteDecision.Dispatch)
    }

    @Test
    fun integratedFlow_succeedsOnceAndSuppressesDuplicateCallbackAndRestartRetry() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val clock = MutableClock()
        val transport = FakeTransport(onCall = { _, _, _, _ -> sampleButlerSuccessResponse() })
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val router = OAuthCallbackRouter(config)
        val manager = OAuthSessionManager(
            config = config,
            store = store,
            rpcExchanger = exchanger,
            clock = clock,
        )

        val start = manager.startSession()
        val state = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)?.groupValues?.get(1)
        assertNotNull(state)

        val callbackUri = "${AndroidOAuthConfig.REDIRECT_URI}?code=single-use-code&state=$state"
        val decision = router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, callbackUri)
            as OAuthCallbackRouter.RouteDecision.Dispatch
        val finalStatus = manager.handleCallbackUri(decision.rawUri)

        assertEquals(OAuthPhase.SUCCEEDED, finalStatus.phase)
        assertEquals("indie_dev", finalStatus.profile?.user?.username)
        assertNull(store.record)
        assertEquals(1, transport.callCount.get())

        // Duplicate intent delivery is suppressed by router AND session manager.
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Duplicate,
            router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, callbackUri),
        )
        val replayStatus = manager.handleCallbackUri(callbackUri)
        assertEquals(OAuthPhase.SUCCEEDED, replayStatus.phase)
        assertEquals(1, transport.callCount.get())

        // Simulate process death during EXCHANGING: recovery must NOT retry single-use code.
        store.save(
            PendingOAuthRecord(
                sessionId = "crashed-session",
                state = "",
                codeVerifier = "",
                clientId = config.clientId,
                redirectUri = config.redirectUri,
                createdAtMs = clock.nowMs,
                expiresAtMs = clock.nowMs + 60_000L,
                phase = OAuthPhase.EXCHANGING,
                consumedCallbackDigest = OAuthPkce.sha256Hex(callbackUri),
            ),
        )
        val recovered = manager.recoverAfterProcessRestart()
        assertEquals(OAuthPhase.FAILED, recovered.phase)
        assertEquals(OAuthErrorCode.EXCHANGE_UNAVAILABLE.wireCode, recovered.errorCode)
        assertNull(store.record)
        assertEquals(1, transport.callCount.get())
    }

    @Test
    fun callbackRouter_ignoresLaunchedFromHistoryIntentWithoutCachingDigest() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val router = OAuthCallbackRouter(config)
        val callbackUri = "${AndroidOAuthConfig.REDIRECT_URI}?code=history-code&state=history-state"
        val flagNewTask = 0x10000000

        // Intent launched from Recents/history must be ignored even when action/URI match.
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(
                action = OAuthCallbackRouter.ACTION_VIEW,
                rawUri = callbackUri,
                flags = OAuthCallbackRouter.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY or flagNewTask,
            ),
        )

        // A genuine non-history intent with the same URI is still evaluated (not poisoned in cache).
        val freshDecision = router.evaluateIntent(
            action = OAuthCallbackRouter.ACTION_VIEW,
            rawUri = callbackUri,
            flags = flagNewTask,
        )
        assertTrue(freshDecision is OAuthCallbackRouter.RouteDecision.Dispatch)
    }

    @Test
    fun coldStartRecovery_recoverIfNeededDoesNotWipeCompletedCallback() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val clock = MutableClock()
        val transport = FakeTransport(onCall = { _, _, _, _ -> sampleButlerSuccessResponse() })
        val exchanger = ButlerOAuthRpcExchanger(transport)

        val starter = OAuthSessionManager(config = config, store = store, clock = clock)
        val start = starter.startSession()
        val state = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)?.groupValues?.get(1)!!

        // Simulate cold-start manager where handleCallbackUri acquires lock before recoverIfNeeded.
        val coldStartManager = OAuthSessionManager(
            config = config,
            store = store,
            rpcExchanger = exchanger,
            clock = clock,
        )
        val callbackUri = "${AndroidOAuthConfig.REDIRECT_URI}?code=cold-start-code&state=$state"
        val completed = coldStartManager.handleCallbackUri(callbackUri)
        assertEquals(OAuthPhase.SUCCEEDED, completed.phase)

        // Subsequent recoverIfNeeded() must NOT wipe SUCCEEDED back to IDLE.
        val afterRecover = coldStartManager.recoverIfNeeded()
        assertEquals(OAuthPhase.SUCCEEDED, afterRecover.phase)
        assertEquals("indie_dev", afterRecover.profile?.user?.username)
        assertEquals(1, transport.callCount.get())
        assertNull(store.record)
    }

    @Test
    fun warmAndBackgroundCallback_resumesPersistedPendingSessionAndCompletesOnce() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val clock = MutableClock()
        val transport = FakeTransport(onCall = { _, _, _, _ -> sampleButlerSuccessResponse() })
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val router = OAuthCallbackRouter(config)

        // Session started before app moved to background / process killed.
        val preKillManager = OAuthSessionManager(config = config, store = store, clock = clock)
        val start = preKillManager.startSession()
        val state = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)?.groupValues?.get(1)!!
        assertNotNull(store.record)

        // App restarts from background, runs recoverIfNeeded(), then receives callback.
        val resumedManager = OAuthSessionManager(
            config = config,
            store = store,
            rpcExchanger = exchanger,
            clock = clock,
        )
        assertEquals(OAuthPhase.PENDING, resumedManager.recoverIfNeeded().phase)

        val callbackUri = "${AndroidOAuthConfig.REDIRECT_URI}?code=bg-code&state=$state"
        val first = router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, callbackUri)
            as OAuthCallbackRouter.RouteDecision.Dispatch
        val result = resumedManager.handleCallbackUri(first.rawUri)
        assertEquals(OAuthPhase.SUCCEEDED, result.phase)
        assertEquals(1, transport.callCount.get())
        assertNull(store.record)

        // Warm duplicate delivery is blocked by router.
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Duplicate,
            router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, callbackUri),
        )
        assertEquals(1, transport.callCount.get())
    }

    @Test
    fun malformedCallbackUri_returnsInvalidCallbackWithoutConsumingPendingSession() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val transport = FakeTransport(onCall = { _, _, _, _ -> sampleButlerSuccessResponse() })
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val router = OAuthCallbackRouter(config)
        val manager = OAuthSessionManager(config = config, store = store, rpcExchanger = exchanger)

        val start = manager.startSession()
        val validState = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)?.groupValues?.get(1)!!
        val originalRecord = store.record
        assertNotNull(originalRecord)

        // Old rejected custom scheme must be rejected by router before reaching session manager.
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, "io.itch.unofficial.oauth://callback?code=evil&state=$validState"),
        )
        assertEquals(OAuthPhase.PENDING, manager.getStatus().phase)
        assertEquals(originalRecord, store.record)

        val malformedUris = listOf(
            "${AndroidOAuthConfig.REDIRECT_URI}?code=%C3&state=$validState",              // truncated UTF-8
            "${AndroidOAuthConfig.REDIRECT_URI}?code=a&state=$validState#frag",          // disallowed fragment
            "${AndroidOAuthConfig.REDIRECT_URI}?code=a&code=b&state=$validState",        // duplicate code
            "${AndroidOAuthConfig.REDIRECT_URI}?code=a&error=access_denied&state=$validState", // code + error
        )
        for (uri in malformedUris) {
            val rejected = manager.handleCallbackUri(uri)
            assertEquals(OAuthPhase.PENDING, rejected.phase)
            assertEquals(OAuthErrorCode.INVALID_CALLBACK.wireCode, rejected.errorCode)
            assertEquals(originalRecord, store.record)
        }
        assertEquals(0, transport.callCount.get())

        // Legitimate callback still succeeds exactly once and clears storage.
        val completed = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=real-code&state=$validState")
        assertEquals(OAuthPhase.SUCCEEDED, completed.phase)
        assertNull(completed.errorCode)
        assertNull(completed.errorMessage)
        assertEquals(1, transport.callCount.get())
        assertNull(store.record)
    }

    @Test
    fun missingCodeAndMissingStateCallbacks_doNotConsumeValidPendingSession() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val transport = FakeTransport(onCall = { _, _, _, _ -> sampleButlerSuccessResponse() })
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val manager = OAuthSessionManager(config = config, store = store, rpcExchanger = exchanger)

        val start = manager.startSession()
        val validState = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)?.groupValues?.get(1)!!
        val originalRecord = store.record
        assertNotNull(originalRecord)

        // Structurally valid callback with valid state but missing code -> OAUTH_MISSING_CODE.
        val missingCode = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?state=$validState")
        assertEquals(OAuthPhase.PENDING, missingCode.phase)
        assertEquals(OAuthErrorCode.MISSING_CODE.wireCode, missingCode.errorCode)
        assertEquals(originalRecord, store.record)

        // Structurally valid callback with valid state and blank code -> OAUTH_MISSING_CODE.
        val blankCode = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=&state=$validState")
        assertEquals(OAuthPhase.PENDING, blankCode.phase)
        assertEquals(OAuthErrorCode.MISSING_CODE.wireCode, blankCode.errorCode)
        assertEquals(originalRecord, store.record)

        // Structurally valid callback missing state -> OAUTH_MISSING_STATE.
        val missingState = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=orphan-code")
        assertEquals(OAuthPhase.PENDING, missingState.phase)
        assertEquals(OAuthErrorCode.MISSING_STATE.wireCode, missingState.errorCode)
        assertEquals(originalRecord, store.record)
        assertEquals(0, transport.callCount.get())

        // Legitimate callback still succeeds exactly once and clears storage.
        val completed = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=real-code&state=$validState")
        assertEquals(OAuthPhase.SUCCEEDED, completed.phase)
        assertNull(completed.errorCode)
        assertNull(completed.errorMessage)
        assertEquals(1, transport.callCount.get())
        assertNull(store.record)
    }

    @Test
    fun stateMismatchedCallbacks_returnStateMismatchWithoutConsumingPendingSession() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val transport = FakeTransport(onCall = { _, _, _, _ -> sampleButlerSuccessResponse() })
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val manager = OAuthSessionManager(config = config, store = store, rpcExchanger = exchanger)

        val start = manager.startSession()
        val validState = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)?.groupValues?.get(1)!!
        val originalRecord = store.record
        assertNotNull(originalRecord)

        // Wrong state on code callback rejected without consuming PENDING session.
        val wrongState = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=evil&state=wrong-state")
        assertEquals(OAuthPhase.PENDING, wrongState.phase)
        assertEquals(OAuthErrorCode.STATE_MISMATCH.wireCode, wrongState.errorCode)
        assertEquals(originalRecord, store.record)

        // Spoofed access_denied with wrong state rejected without consuming PENDING session.
        val spoofedCancel = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?error=access_denied&state=wrong")
        assertEquals(OAuthPhase.PENDING, spoofedCancel.phase)
        assertEquals(OAuthErrorCode.STATE_MISMATCH.wireCode, spoofedCancel.errorCode)
        assertEquals(originalRecord, store.record)
        assertEquals(0, transport.callCount.get())

        // Legitimate callback still succeeds exactly once and clears storage.
        val completed = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=real-code&state=$validState")
        assertEquals(OAuthPhase.SUCCEEDED, completed.phase)
        assertNull(completed.errorCode)
        assertNull(completed.errorMessage)
        assertEquals(1, transport.callCount.get())
        assertNull(store.record)
    }

    @Test
    fun concurrentDuplicateCallbacks_throughRouterAndManagerExecuteExchangeExactlyOnce() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val transport = FakeTransport(
            onCall = { _, _, _, _ ->
                entered.countDown()
                allowFinish.await(5, TimeUnit.SECONDS)
                sampleButlerSuccessResponse()
            },
        )
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val router = OAuthCallbackRouter(config)
        val manager = OAuthSessionManager(config = config, store = store, rpcExchanger = exchanger)

        val start = manager.startSession()
        val state = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)?.groupValues?.get(1)!!
        val callbackUri = "${AndroidOAuthConfig.REDIRECT_URI}?code=race-code&state=$state"

        val startGate = CountDownLatch(1)
        val dispatchCount = AtomicInteger(0)
        val duplicateCount = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..4).map {
                pool.submit {
                    startGate.await(5, TimeUnit.SECONDS)
                    when (val decision = router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, callbackUri)) {
                        is OAuthCallbackRouter.RouteDecision.Dispatch -> {
                            dispatchCount.incrementAndGet()
                            manager.handleCallbackUri(decision.rawUri)
                        }

                        OAuthCallbackRouter.RouteDecision.Duplicate -> {
                            duplicateCount.incrementAndGet()
                        }

                        OAuthCallbackRouter.RouteDecision.Ignore -> Unit
                    }
                }
            }
            startGate.countDown()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            allowFinish.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }

            assertEquals(1, dispatchCount.get())
            assertEquals(3, duplicateCount.get())
            assertEquals(1, transport.callCount.get())
            assertEquals(OAuthPhase.SUCCEEDED, manager.getStatus().phase)
            assertNull(store.record)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun callbackDuringCancelAndAfterCancel_neverExchangesAndRedactsSecrets() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val transport = FakeTransport(onCall = { _, _, _, _ -> sampleButlerSuccessResponse() })
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val manager = OAuthSessionManager(config = config, store = store, rpcExchanger = exchanger)

        val start = manager.startSession()
        val state = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)?.groupValues?.get(1)!!
        val secretCode = "never-exchange-after-cancel-secret"

        assertEquals(OAuthPhase.CANCELLED, manager.cancelSession().phase)
        assertNull(store.record)

        val late = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=$secretCode&state=$state")
        assertEquals(OAuthPhase.CANCELLED, late.phase)
        assertEquals(0, transport.callCount.get())
        assertFalse(late.toString().contains(secretCode))
        assertFalse(late.toString().contains(state))
        assertFalse(late.toString().contains("NEVER_EXPOSE_THIS_COOKIE"))
    }

    @Test
    fun callbackDuringExchanging_preservesActiveExchangeAndExecutesOnce() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val transport = FakeTransport(
            onCall = { _, _, _, _ ->
                entered.countDown()
                allowFinish.await(5, TimeUnit.SECONDS)
                sampleButlerSuccessResponse()
            },
        )
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val manager = OAuthSessionManager(config = config, store = store, rpcExchanger = exchanger)

        val start = manager.startSession()
        val state = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)?.groupValues?.get(1)!!
        val pool = Executors.newSingleThreadExecutor()
        try {
            val firstFuture = pool.submit<OAuthStatusSnapshot> {
                manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=first-code&state=$state")
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            // Second distinct callback arriving mid-EXCHANGING must not interfere or start another exchange.
            val midFlight = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=second-code&state=$state")
            assertEquals(OAuthPhase.EXCHANGING, midFlight.phase)
            assertEquals(1, transport.callCount.get())

            allowFinish.countDown()
            val completed = firstFuture.get(5, TimeUnit.SECONDS)
            assertEquals(OAuthPhase.SUCCEEDED, completed.phase)
            assertEquals(1, transport.callCount.get())
            assertNull(store.record)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun activityRecreationReplay_withFreshRouterAfterCompletion_neverReplaysOrLeaksSecrets() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val transport = FakeTransport(onCall = { _, _, _, _ -> sampleButlerSuccessResponse() })
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val manager = OAuthSessionManager(config = config, store = store, rpcExchanger = exchanger)

        val start = manager.startSession()
        val state = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)?.groupValues?.get(1)!!
        val secretCode = "recreated-replay-secret-code"
        val callbackUri = "${AndroidOAuthConfig.REDIRECT_URI}?code=$secretCode&state=$state"

        val firstRouter = OAuthCallbackRouter(config)
        val firstDispatch = firstRouter.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, callbackUri)
            as OAuthCallbackRouter.RouteDecision.Dispatch
        assertEquals(OAuthPhase.SUCCEEDED, manager.handleCallbackUri(firstDispatch.rawUri).phase)
        assertEquals(1, transport.callCount.get())

        // Simulate Activity recreation (new router instance with empty digest cache, new manager reading empty store).
        val recreatedRouter = OAuthCallbackRouter(config)
        val replayedDispatch = recreatedRouter.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, callbackUri)
            as OAuthCallbackRouter.RouteDecision.Dispatch
        val recreatedManager = OAuthSessionManager(config = config, store = store, rpcExchanger = exchanger)
        val replayedStatus = recreatedManager.handleCallbackUri(replayedDispatch.rawUri)

        assertEquals(OAuthPhase.IDLE, replayedStatus.phase)
        assertEquals(OAuthErrorCode.NO_PENDING_SESSION.wireCode, replayedStatus.errorCode)
        assertEquals(1, transport.callCount.get())
        assertNull(store.record)
        assertFalse(replayedDispatch.toString().contains(secretCode))
        assertFalse(replayedStatus.toString().contains(secretCode))
        assertFalse(replayedStatus.toString().contains(state))
        assertFalse(replayedStatus.toString().contains("NEVER_EXPOSE_THIS_COOKIE"))
    }

    @Test
    fun forBuildConfig_defaultsDisabledAndOnlyEnablesWhenDebugAndOptIn() {
        assertFalse(AndroidOAuthConfig.defaultConfig().liveEnabled)
        assertFalse(AndroidOAuthConfig.resolveLiveEnabled(isDebugBuild = true, optInFlag = false))
        assertTrue(AndroidOAuthConfig.resolveLiveEnabled(isDebugBuild = true, optInFlag = true))
        assertFalse(AndroidOAuthConfig.resolveLiveEnabled(isDebugBuild = false, optInFlag = true))
        assertFalse(AndroidOAuthConfig.resolveLiveEnabled(isDebugBuild = false, optInFlag = false))

        val disabledDebug = AndroidOAuthConfig.forBuild(isDebugBuild = true, optInFlag = false)
        assertFalse(disabledDebug.liveEnabled)
        assertEquals(AndroidOAuthConfig.DEV_CLIENT_ID, disabledDebug.oauthConfig.clientId)
        assertEquals(AndroidOAuthConfig.REDIRECT_URI, disabledDebug.oauthConfig.redirectUri)

        val enabledDebug = AndroidOAuthConfig.forBuild(isDebugBuild = true, optInFlag = true)
        assertTrue(enabledDebug.liveEnabled)
        OAuthCallbackValidator.validateConfig(enabledDebug.oauthConfig)

        // Release builds must NEVER enable live OAuth even if opt-in flag is true.
        val releaseAttempt = AndroidOAuthConfig.forBuild(isDebugBuild = false, optInFlag = true)
        assertFalse(releaseAttempt.liveEnabled)
    }

    @Test
    fun providerErrors_mapClientAndRedirectRejectionToActionableMessagesWithoutEchoingSecrets() {
        assertEquals(
            "itch.io rejected this app's OAuth client ID.",
            OAuthSessionManager.describeProviderError("invalid_client"),
        )
        assertEquals(
            "itch.io rejected this app's OAuth client ID.",
            OAuthSessionManager.describeProviderError("unauthorized_client"),
        )
        assertEquals(
            "itch.io rejected the Android redirect URI configuration.",
            OAuthSessionManager.describeProviderError("redirect_uri_mismatch"),
        )
        assertEquals(
            "itch.io rejected the Android redirect URI configuration.",
            OAuthSessionManager.describeProviderError("invalid_redirect_uri"),
        )
        assertEquals(
            "itch.io rejected the requested OAuth scope.",
            OAuthSessionManager.describeProviderError("invalid_scope"),
        )
        assertEquals(
            "itch.io rejected the OAuth sign-in request.",
            OAuthSessionManager.describeProviderError("invalid_request"),
        )
        assertEquals(
            "itch.io sign-in is temporarily unavailable. Please try again.",
            OAuthSessionManager.describeProviderError("temporarily_unavailable"),
        )
        assertEquals(
            "Authorization provider returned an error.",
            OAuthSessionManager.describeProviderError("custom_secret_token_should_not_echo"),
        )

        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val manager = OAuthSessionManager(config = config, store = store)
        val started = manager.startSession()
        val validState = Regex("[?&]state=([^&]+)").find(started.authorizationUrl)?.groupValues?.get(1)!!

        val rejected = manager.handleCallbackUri(
            "${AndroidOAuthConfig.REDIRECT_URI}?error=redirect_uri_mismatch&state=$validState",
        )
        assertEquals(OAuthPhase.FAILED, rejected.phase)
        assertEquals(OAuthErrorCode.PROVIDER_ERROR.wireCode, rejected.errorCode)
        assertEquals("itch.io rejected the Android redirect URI configuration.", rejected.errorMessage)
        assertNull(store.record)
    }

    @Test
    fun resetSession_clearsSucceededStateAndStoreForCleanLogoutAndRelogin() {
        val config = AndroidOAuthConfig.defaultConfig().oauthConfig
        val store = InMemoryPendingStore()
        val transport = FakeTransport(onCall = { _, _, _, _ -> sampleButlerSuccessResponse() })
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val manager = OAuthSessionManager(config = config, store = store, rpcExchanger = exchanger)

        // First login succeeds.
        val firstStart = manager.startSession()
        val firstState = Regex("[?&]state=([^&]+)").find(firstStart.authorizationUrl)?.groupValues?.get(1)!!
        val succeeded = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=code-1&state=$firstState")
        assertEquals(OAuthPhase.SUCCEEDED, succeeded.phase)
        assertNotNull(succeeded.profile)

        // Logout resets native state back to IDLE with no profile retained.
        val afterLogout = manager.resetSession()
        assertEquals(OAuthPhase.IDLE, afterLogout.phase)
        assertNull(afterLogout.profile)
        assertNull(afterLogout.sessionId)
        assertNull(store.record)
        assertEquals(OAuthPhase.IDLE, manager.getStatus().phase)

        // Second login starts cleanly and completes once.
        val secondStart = manager.startSession()
        val secondState = Regex("[?&]state=([^&]+)").find(secondStart.authorizationUrl)?.groupValues?.get(1)!!
        val secondResult = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=code-2&state=$secondState")
        assertEquals(OAuthPhase.SUCCEEDED, secondResult.phase)
        assertEquals(2, transport.callCount.get())
        assertNull(store.record)
    }
}
