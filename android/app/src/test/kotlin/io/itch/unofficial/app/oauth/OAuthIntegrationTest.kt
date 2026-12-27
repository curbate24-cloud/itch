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
    fun defaultConfig_hasLiveDisabledAndAppSpecificRedirectScheme() {
        val runtime = AndroidOAuthConfig.defaultConfig()
        assertFalse("Live OAuth MUST default to false", runtime.liveEnabled)
        assertFalse(
            "Android redirect URI must NOT collide with shared itch:// scheme",
            runtime.oauthConfig.redirectUri.startsWith("itch://"),
        )
        assertEquals("io.itch.unofficial.oauth://callback", runtime.oauthConfig.redirectUri)
        OAuthCallbackValidator.validateConfig(runtime.oauthConfig)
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
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(
                OAuthCallbackRouter.ACTION_VIEW,
                "itch://oauth-callback?code=abc&state=xyz",
            ),
        )
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(
                OAuthCallbackRouter.ACTION_VIEW,
                "io.itch.unofficial.oauth://other?code=abc&state=xyz",
            ),
        )
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(
                OAuthCallbackRouter.ACTION_VIEW,
                "io.itch.unofficial.oauth://callback/extra?code=abc&state=xyz",
            ),
        )

        val uri1 = "io.itch.unofficial.oauth://callback?code=one&state=s1"
        val first = router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, uri1)
        assertTrue(first is OAuthCallbackRouter.RouteDecision.Dispatch)
        assertFalse(first.toString().contains("one"))
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Duplicate,
            router.evaluateIntent(OAuthCallbackRouter.ACTION_VIEW, uri1),
        )

        val uri2 = "io.itch.unofficial.oauth://callback?code=two&state=s2"
        val uri3 = "io.itch.unofficial.oauth://callback?code=three&state=s3"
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
}
