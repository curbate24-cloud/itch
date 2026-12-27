package io.itch.unofficial.app.oauth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3G.1A pure JVM unit tests for the isolated native OAuth foundation.
 *
 * Uses strictly fake/test configuration and fake exchangers — no production client ID,
 * no production redirect URI, and no live itch.io requests.
 */
class OAuthFoundationTest {

    private class FakeClock(var nowMs: Long = 1_700_000_000_000L) : OAuthClock {
        override fun nowEpochMs(): Long = nowMs
    }

    private class DeterministicRandomSource(
        private val sequences: List<ByteArray>,
    ) : OAuthRandomSource {
        private var index = 0
        override fun nextBytes(size: Int): ByteArray {
            val next = sequences[index % sequences.size]
            index += 1
            require(next.size == size) { "Expected $size bytes, got ${next.size}." }
            return next.copyOf()
        }
    }

    private class InMemoryPendingStore : OAuthPendingStore {
        var record: PendingOAuthRecord? = null
        var nextLoadResult: OAuthStoreLoadResult? = null
        var throwOnSave: OAuthStorageException? = null
        val savedRecords = mutableListOf<PendingOAuthRecord>()
        var clearCalls = 0

        override fun save(record: PendingOAuthRecord) {
            throwOnSave?.let { throw it }
            this.record = record
            savedRecords.add(record)
        }

        override fun load(): OAuthStoreLoadResult {
            nextLoadResult?.let {
                nextLoadResult = null
                return it
            }
            return record?.let { OAuthStoreLoadResult.Found(it) } ?: OAuthStoreLoadResult.Empty
        }

        override fun clear() {
            clearCalls += 1
            record = null
        }
    }

    private class FakeExchanger(
        private val handler: (OAuthExchangeRequest) -> OAuthExchangeResult,
    ) : OAuthRpcExchanger {
        val calls = AtomicInteger(0)
        val receivedRequests = mutableListOf<OAuthExchangeRequest>()

        override fun loginWithOAuthCode(request: OAuthExchangeRequest): OAuthExchangeResult {
            calls.incrementAndGet()
            synchronized(receivedRequests) {
                receivedRequests.add(request)
            }
            return handler(request)
        }
    }

    private val testConfig = OAuthConfig(
        authorizationEndpoint = "https://auth.example.invalid/oauth/authorize",
        clientId = "test-client-id-0001",
        redirectUri = "testapp://oauth/callback",
        scope = "read:profile",
        sessionTtlMs = 60_000L,
        exchangeTimeoutMs = 5_000L,
        maxCallbackUriLength = 4_096,
        deviceInfo = "unit-test",
    )

    private val sampleProfile = SafeProfile(
        id = 42L,
        lastConnected = "2026-01-01T00:00:00Z",
        user = SafeUser(
            id = 99L,
            username = "test_user",
            displayName = "Test User",
            developer = false,
            pressUser = false,
            url = "https://example.invalid/test_user",
            coverUrl = "https://example.invalid/avatar.png",
            stillCoverUrl = "https://example.invalid/avatar-still.png",
        ),
    )

    private fun extractQueryParam(url: String, key: String): String? {
        val query = url.substringAfter('?', "")
        if (query.isEmpty()) return null
        return query.split('&')
            .map { it.split('=', limit = 2) }
            .firstOrNull { it.size == 2 && it[0] == key }
            ?.get(1)
    }

    @Test
    fun pkce_rfc7636AppendixBTestVectorMatches() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expectedChallenge, OAuthPkce.computeCodeChallengeS256(verifier))
    }

    @Test
    fun pkce_generatorProduces32ByteUnpaddedBase64Url() {
        val state = OAuthPkce.generateState()
        val verifier = OAuthPkce.generateCodeVerifier()
        assertEquals(43, state.length)
        assertEquals(43, verifier.length)
        assertFalse(state.contains('='))
        assertFalse(state.contains('+'))
        assertFalse(state.contains('/'))
        assertFalse(verifier.contains('='))
        assertFalse(verifier.contains('+'))
        assertFalse(verifier.contains('/'))
        assertTrue(OAuthPkce.isValidCodeVerifier(verifier))
    }

    @Test
    fun pkce_rejectsWrongEntropyLengthAndInvalidVerifier() {
        try {
            OAuthPkce.generateState(ByteArray(16))
            fail("Expected IllegalArgumentException for short state entropy.")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            OAuthPkce.generateCodeVerifier(ByteArray(31))
            fail("Expected IllegalArgumentException for short verifier entropy.")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            OAuthPkce.computeCodeChallengeS256("too-short")
            fail("Expected IllegalArgumentException for short verifier.")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun pkce_stateEntropyGeneratesUniqueValues() {
        val generated = (1..200).map { OAuthPkce.generateState() }.toSet()
        assertEquals(200, generated.size)
    }

    @Test
    fun pkce_authorizationUrlContainsExactEncodedParameters() {
        val random = DeterministicRandomSource(
            listOf(ByteArray(32) { 0x11 }, ByteArray(32) { 0x22 }),
        )
        val manager = OAuthSessionManager(
            config = testConfig,
            store = InMemoryPendingStore(),
            randomSource = random,
            sessionIdGenerator = { "sess-1" },
        )

        val started = manager.startSession()
        val url = started.authorizationUrl
        assertTrue(url.startsWith("${testConfig.authorizationEndpoint}?"))
        assertEquals("code", extractQueryParam(url, "response_type"))
        assertEquals(testConfig.clientId, extractQueryParam(url, "client_id"))
        assertEquals(OAuthPkce.percentEncodeRfc3986(testConfig.redirectUri), extractQueryParam(url, "redirect_uri"))
        assertEquals(OAuthPkce.percentEncodeRfc3986(testConfig.scope), extractQueryParam(url, "scope"))
        assertEquals("S256", extractQueryParam(url, "code_challenge_method"))
        assertEquals(43, extractQueryParam(url, "state")?.length)
        assertEquals(43, extractQueryParam(url, "code_challenge")?.length)
    }

    @Test
    fun validator_acceptsMatchingCustomSchemeAndHttpsRedirectUris() {
        val customResult = OAuthCallbackValidator.validateCallbackUri(
            "testapp://oauth/callback?code=abc123&state=xyz789",
            testConfig,
        )
        assertTrue(customResult is OAuthCallbackValidator.ValidationResult.ValidCode)
        val valid = customResult as OAuthCallbackValidator.ValidationResult.ValidCode
        assertEquals("abc123", valid.code)
        assertEquals("xyz789", valid.state)

        val httpsConfig = testConfig.copy(redirectUri = "https://app.example.invalid/oauth/return")
        val httpsResult = OAuthCallbackValidator.validateCallbackUri(
            "https://app.example.invalid/oauth/return?state=s1&code=c1",
            httpsConfig,
        )
        assertTrue(httpsResult is OAuthCallbackValidator.ValidationResult.ValidCode)
    }

    @Test
    fun validator_rejectsAllInvalidCallbackCases() {
        val oversized = "testapp://oauth/callback?code=" + "a".repeat(testConfig.maxCallbackUriLength) + "&state=ok"
        val invalidUris = listOf(
            "",
            "   ",
            "otherapp://oauth/callback?code=a&state=b",            // wrong scheme
            "testapp://evil/callback?code=a&state=b",              // wrong host
            "testapp://oauth/wrong?code=a&state=b",                // wrong path
            "testapp://oauth/callback/?code=a&state=b",            // trailing slash mismatch
            "testapp://oauth/callback?code=a&state=b#frag",        // fragment
            "testapp://oauth/callback?code=a&state=b#",            // empty fragment
            "testapp://user:pass@oauth/callback?code=a&state=b",   // user info
            "testapp://user@oauth/callback?code=a&state=b",        // user info without password
            "testapp://oauth/callback?code=a\n&state=b",           // control char LF
            "testapp://oauth/callback?code=a\r&state=b",           // control char CR
            "testapp://oauth/callback?code=a\u0000&state=b",       // control char NUL
            "testapp://oauth/callback?code=a&state=b\u202E",       // unicode format control
            "testapp://oauth/callback?code=a\\b&state=b",          // backslash
            "testapp://oauth/callback?state=b",                    // missing code
            "testapp://oauth/callback?code=a",                     // missing state
            "testapp://oauth/callback",                            // missing query
            "testapp://oauth/callback?code=a&code=b&state=s",      // duplicate code
            "testapp://oauth/callback?code=a&state=s1&state=s2",   // duplicate state
            "testapp://oauth/callback?code=a&CODE=b&state=s",      // case-variant duplicate
            "testapp://oauth/callback?code=a&state=s&error=x",     // both code and error
            "testapp://oauth/callback?code=%ZZ&state=s",           // bad percent escape
            "testapp://oauth/callback?code=a&&state=s",            // empty query segment
            "testapp://oauth/callback?code=a&state=s&flag",        // missing '='
            "testapp://oauth/callback?error=access_denied",        // provider error missing state
            oversized,                                             // oversized URI
        )

        for (uri in invalidUris) {
            val result = OAuthCallbackValidator.validateCallbackUri(uri, testConfig)
            assertTrue("Expected rejection for URI", result is OAuthCallbackValidator.ValidationResult.Rejected)
        }
    }

    @Test
    fun validator_rejectsInsecureOrInvalidConfigs() {
        val badConfigs = listOf(
            testConfig.copy(authorizationEndpoint = "http://auth.example.invalid/authorize"),
            testConfig.copy(authorizationEndpoint = "https://user@auth.example.invalid/authorize"),
            testConfig.copy(clientId = ""),
            testConfig.copy(scope = ""),
            testConfig.copy(redirectUri = "http://example.invalid/cb"),
            testConfig.copy(redirectUri = "javascript:alert(1)"),
            testConfig.copy(redirectUri = "testapp://oauth/cb?existing=1"),
            testConfig.copy(redirectUri = "testapp://oauth/cb#frag"),
            testConfig.copy(redirectUri = "testapp://user@oauth/cb"),
            testConfig.copy(sessionTtlMs = 100L),
            testConfig.copy(exchangeTimeoutMs = 10L),
        )
        for (bad in badConfigs) {
            try {
                OAuthCallbackValidator.validateConfig(bad)
                fail("Expected OAuthConfigurationException for invalid config.")
            } catch (_: OAuthConfigurationException) {
                // expected
            }
        }
    }

    @Test
    fun sessionManager_stateMismatchPreservesPendingSessionWithoutCallingExchanger() {
        val store = InMemoryPendingStore()
        val exchanger = FakeExchanger { OAuthExchangeResult.Success(sampleProfile) }
        val manager = OAuthSessionManager(
            config = testConfig,
            store = store,
            rpcExchanger = exchanger,
        )

        val started = manager.startSession()
        val validState = extractQueryParam(started.authorizationUrl, "state")!!
        val status = manager.handleCallbackUri("testapp://oauth/callback?code=test-code&state=wrong-state")

        assertEquals(OAuthPhase.PENDING, status.phase)
        assertEquals(OAuthErrorCode.STATE_MISMATCH.wireCode, status.errorCode)
        assertEquals(0, exchanger.calls.get())
        assertNotNull(store.record)

        // Legitimate callback with matching state still succeeds once.
        val completed = manager.handleCallbackUri("testapp://oauth/callback?code=real-code&state=$validState")
        assertEquals(OAuthPhase.SUCCEEDED, completed.phase)
        assertEquals(1, exchanger.calls.get())
        assertNull(store.record)
    }

    @Test
    fun sessionManager_providerAccessDeniedWithValidStateCancelsSession() {
        val store = InMemoryPendingStore()
        val manager = OAuthSessionManager(config = testConfig, store = store)

        val started = manager.startSession()
        val state = extractQueryParam(started.authorizationUrl, "state")!!
        val status = manager.handleCallbackUri("testapp://oauth/callback?error=access_denied&state=$state")

        assertEquals(OAuthPhase.CANCELLED, status.phase)
        assertEquals(OAuthErrorCode.CANCELLED.wireCode, status.errorCode)
        assertNull(store.record)
    }

    @Test
    fun sessionManager_expiredSessionRejectsCallbackAndClearsStore() {
        val clock = FakeClock(1_000_000L)
        val store = InMemoryPendingStore()
        val exchanger = FakeExchanger { OAuthExchangeResult.Success(sampleProfile) }
        val manager = OAuthSessionManager(
            config = testConfig,
            store = store,
            rpcExchanger = exchanger,
            clock = clock,
        )

        val started = manager.startSession()
        val state = extractQueryParam(started.authorizationUrl, "state")!!
        clock.nowMs += testConfig.sessionTtlMs + 1L

        val status = manager.handleCallbackUri("testapp://oauth/callback?code=late&state=$state")
        assertEquals(OAuthPhase.EXPIRED, status.phase)
        assertEquals(OAuthErrorCode.SESSION_EXPIRED.wireCode, status.errorCode)
        assertEquals(0, exchanger.calls.get())
        assertNull(store.record)
    }

    @Test
    fun sessionManager_cancellationIsIdempotentAndClearsStore() {
        val store = InMemoryPendingStore()
        val manager = OAuthSessionManager(config = testConfig, store = store)

        assertEquals(OAuthPhase.IDLE, manager.cancelSession().phase)
        manager.startSession()
        val first = manager.cancelSession()
        val second = manager.cancelSession()

        assertEquals(OAuthPhase.CANCELLED, first.phase)
        assertEquals(OAuthPhase.CANCELLED, second.phase)
        assertNull(store.record)
    }

    @Test
    fun sessionManager_atomicSingleUseConsumptionWipesSecretsBeforeExchange() {
        val store = InMemoryPendingStore()
        var persistedDuringExchange: PendingOAuthRecord? = null
        val exchanger = FakeExchanger {
            persistedDuringExchange = store.record
            OAuthExchangeResult.Success(sampleProfile)
        }
        val manager = OAuthSessionManager(
            config = testConfig,
            store = store,
            rpcExchanger = exchanger,
        )

        val started = manager.startSession()
        val state = extractQueryParam(started.authorizationUrl, "state")!!
        val callbackUri = "testapp://oauth/callback?code=single-use-code&state=$state"

        val first = manager.handleCallbackUri(callbackUri)
        val duplicate = manager.handleCallbackUri(callbackUri)

        assertEquals(OAuthPhase.SUCCEEDED, first.phase)
        assertEquals(sampleProfile, first.profile)
        assertEquals(OAuthPhase.SUCCEEDED, duplicate.phase)
        assertEquals(1, exchanger.calls.get())

        // Verify persisted EXCHANGING marker had state/verifier wiped prior to RPC.
        assertNotNull(persistedDuringExchange)
        assertEquals(OAuthPhase.EXCHANGING, persistedDuringExchange?.phase)
        assertEquals("", persistedDuringExchange?.state)
        assertEquals("", persistedDuringExchange?.codeVerifier)
        assertNotNull(persistedDuringExchange?.consumedCallbackDigest)

        // Verify store is completely empty after terminal transition.
        assertNull(store.record)
    }

    @Test
    fun sessionManager_concurrentDuplicateCallbacksInvokeExchangeExactlyOnce() {
        val store = InMemoryPendingStore()
        val startGate = CountDownLatch(1)
        val inExchange = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val exchanger = FakeExchanger {
            inExchange.countDown()
            allowFinish.await(5, TimeUnit.SECONDS)
            OAuthExchangeResult.Success(sampleProfile)
        }
        val manager = OAuthSessionManager(
            config = testConfig,
            store = store,
            rpcExchanger = exchanger,
        )

        val started = manager.startSession()
        val state = extractQueryParam(started.authorizationUrl, "state")!!
        val uri = "testapp://oauth/callback?code=concurrent-code&state=$state"

        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..4).map {
                pool.submit<OAuthStatusSnapshot> {
                    startGate.await(5, TimeUnit.SECONDS)
                    manager.handleCallbackUri(uri)
                }
            }
            startGate.countDown()
            assertTrue(inExchange.await(5, TimeUnit.SECONDS))
            assertEquals(OAuthPhase.EXCHANGING, manager.getStatus().phase)
            allowFinish.countDown()

            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, exchanger.calls.get())
            assertTrue(results.any { it.phase == OAuthPhase.SUCCEEDED })
            assertEquals(OAuthPhase.SUCCEEDED, manager.getStatus().phase)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun sessionManager_neverAutoRetriesFailedExchangeAcrossFailureCodes() {
        val failureCodes = listOf(
            OAuthErrorCode.EXCHANGE_TIMEOUT,
            OAuthErrorCode.EXCHANGE_UNAVAILABLE,
            OAuthErrorCode.EXCHANGE_RPC_ERROR,
            OAuthErrorCode.EXCHANGE_INVALID_RESPONSE,
        )

        for (code in failureCodes) {
            val store = InMemoryPendingStore()
            val exchanger = FakeExchanger {
                OAuthExchangeResult.Failure(code, "Simulated exchange failure")
            }
            val manager = OAuthSessionManager(
                config = testConfig,
                store = store,
                rpcExchanger = exchanger,
            )

            val started = manager.startSession()
            val state = extractQueryParam(started.authorizationUrl, "state")!!
            val uri = "testapp://oauth/callback?code=one-shot-$code&state=$state"

            val first = manager.handleCallbackUri(uri)
            val replay = manager.handleCallbackUri(uri)

            assertEquals(OAuthPhase.FAILED, first.phase)
            assertEquals(code.wireCode, first.errorCode)
            assertEquals(OAuthPhase.FAILED, replay.phase)
            assertEquals("Exchange must never be auto-retried for $code", 1, exchanger.calls.get())
            assertNull(store.record)
        }
    }

    @Test
    fun sessionManager_defaultExchangerLeavesProductionAuthUnavailable() {
        val store = InMemoryPendingStore()
        val manager = OAuthSessionManager(config = testConfig, store = store)

        val started = manager.startSession()
        val state = extractQueryParam(started.authorizationUrl, "state")!!
        val status = manager.handleCallbackUri("testapp://oauth/callback?code=abc&state=$state")

        assertEquals(OAuthPhase.FAILED, status.phase)
        assertEquals(OAuthErrorCode.EXCHANGE_UNAVAILABLE.wireCode, status.errorCode)
    }

    @Test
    fun sessionManager_cancelDuringExchangeIgnoresLateRpcSuccess() {
        val store = InMemoryPendingStore()
        val enteredRpc = CountDownLatch(1)
        val finishRpc = CountDownLatch(1)
        val exchanger = FakeExchanger {
            enteredRpc.countDown()
            finishRpc.await(5, TimeUnit.SECONDS)
            OAuthExchangeResult.Success(sampleProfile)
        }
        val manager = OAuthSessionManager(
            config = testConfig,
            store = store,
            rpcExchanger = exchanger,
        )

        val started = manager.startSession()
        val state = extractQueryParam(started.authorizationUrl, "state")!!
        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit<OAuthStatusSnapshot> {
                manager.handleCallbackUri("testapp://oauth/callback?code=slow&state=$state")
            }
            assertTrue(enteredRpc.await(5, TimeUnit.SECONDS))
            assertEquals(OAuthPhase.CANCELLED, manager.cancelSession().phase)
            finishRpc.countDown()

            val returned = future.get(5, TimeUnit.SECONDS)
            assertEquals(OAuthPhase.CANCELLED, returned.phase)
            assertNull(returned.profile)
            assertEquals(OAuthPhase.CANCELLED, manager.getStatus().phase)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun sessionManager_recoversInterruptedExchangeAsFailedWithoutRetry() {
        val store = InMemoryPendingStore()
        store.record = PendingOAuthRecord(
            sessionId = "crashed-sess",
            state = "",
            codeVerifier = "",
            clientId = testConfig.clientId,
            redirectUri = testConfig.redirectUri,
            createdAtMs = 1_000L,
            expiresAtMs = 60_000L,
            phase = OAuthPhase.EXCHANGING,
            consumedCallbackDigest = OAuthPkce.sha256Hex("testapp://oauth/callback?code=c&state=s"),
        )
        val exchanger = FakeExchanger { OAuthExchangeResult.Success(sampleProfile) }
        val manager = OAuthSessionManager(
            config = testConfig,
            store = store,
            rpcExchanger = exchanger,
            clock = FakeClock(2_000L),
        )

        val recovered = manager.recoverAfterProcessRestart()
        assertEquals(OAuthPhase.FAILED, recovered.phase)
        assertEquals(OAuthErrorCode.EXCHANGE_UNAVAILABLE.wireCode, recovered.errorCode)
        assertTrue(recovered.retryAllowed)
        assertEquals(0, exchanger.calls.get())
        assertNull(store.record)
    }

    @Test
    fun sessionManager_recoversValidPendingRecordAndCompletesExchange() {
        val clock = FakeClock(1_000L)
        val store = InMemoryPendingStore()
        val firstManager = OAuthSessionManager(
            config = testConfig,
            store = store,
            clock = clock,
            sessionIdGenerator = { "persisted-sess" },
        )
        val started = firstManager.startSession()
        val state = extractQueryParam(started.authorizationUrl, "state")!!

        // Simulate new process instance reading the same store.
        val exchanger = FakeExchanger { OAuthExchangeResult.Success(sampleProfile) }
        val restartedManager = OAuthSessionManager(
            config = testConfig,
            store = store,
            rpcExchanger = exchanger,
            clock = clock,
        )
        assertEquals(OAuthPhase.PENDING, restartedManager.recoverAfterProcessRestart().phase)

        val completed = restartedManager.handleCallbackUri("testapp://oauth/callback?code=ok&state=$state")
        assertEquals(OAuthPhase.SUCCEEDED, completed.phase)
        assertEquals(1, exchanger.calls.get())
    }

    @Test
    fun sessionManager_stateTransitionMatrixMatchesSpecification() {
        val expected = mapOf(
            OAuthPhase.IDLE to setOf(OAuthPhase.PENDING, OAuthPhase.FAILED, OAuthPhase.EXPIRED),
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
            OAuthPhase.EXCHANGING to setOf(OAuthPhase.SUCCEEDED, OAuthPhase.CANCELLED, OAuthPhase.FAILED),
            OAuthPhase.SUCCEEDED to setOf(OAuthPhase.PENDING, OAuthPhase.IDLE),
            OAuthPhase.CANCELLED to setOf(OAuthPhase.PENDING, OAuthPhase.IDLE),
            OAuthPhase.FAILED to setOf(OAuthPhase.PENDING, OAuthPhase.IDLE),
            OAuthPhase.EXPIRED to setOf(OAuthPhase.PENDING, OAuthPhase.IDLE),
        )

        for (from in OAuthPhase.entries) {
            for (to in OAuthPhase.entries) {
                val allowed = expected[from]?.contains(to) == true
                assertEquals(
                    "Transition $from -> $to mismatch",
                    allowed,
                    OAuthSessionManager.isLegalTransition(from, to),
                )
            }
        }
    }

    @Test
    fun validator_rejectsMalformedAndTruncatedUtf8Sequences() {
        val malformedUris = listOf(
            "testapp://oauth/callback?code=%FF&state=ok",            // invalid single byte
            "testapp://oauth/callback?code=abc%FFdef&state=ok",      // embedded invalid byte
            "testapp://oauth/callback?code=a&state=%FF",             // invalid byte in state
            "testapp://oauth/callback?code=%C3&state=ok",            // truncated 2-byte UTF-8
            "testapp://oauth/callback?code=%E0%A0&state=ok",         // truncated 3-byte UTF-8
            "testapp://oauth/callback?code=%F0%90%80&state=ok",      // truncated 4-byte UTF-8
            "testapp://oauth/callback?code=%C0%AF&state=ok",         // overlong 2-byte sequence
            "testapp://oauth/callback?code=%E0%80%AF&state=ok",      // overlong 3-byte sequence
            "testapp://oauth/callback?code=%ED%A0%80&state=ok",      // UTF-16 surrogate in UTF-8
            "testapp://oauth/callback?code=%80&state=ok",            // unexpected continuation byte
            "testapp://oauth/callback?%FF=val&code=a&state=ok",      // invalid UTF-8 in key
        )

        for (uri in malformedUris) {
            val result = OAuthCallbackValidator.validateCallbackUri(uri, testConfig)
            assertTrue("Expected rejection for malformed UTF-8 URI", result is OAuthCallbackValidator.ValidationResult.Rejected)
            assertEquals(
                OAuthErrorCode.INVALID_CALLBACK,
                (result as OAuthCallbackValidator.ValidationResult.Rejected).errorCode,
            )
        }

        // Also ensure malformed callback rejects without consuming a valid PENDING session.
        val store = InMemoryPendingStore()
        val exchanger = FakeExchanger { OAuthExchangeResult.Success(sampleProfile) }
        val manager = OAuthSessionManager(config = testConfig, store = store, rpcExchanger = exchanger)
        val started = manager.startSession()
        val validState = extractQueryParam(started.authorizationUrl, "state")!!
        val status = manager.handleCallbackUri("testapp://oauth/callback?code=%C3&state=ok")
        assertEquals(OAuthPhase.PENDING, status.phase)
        assertEquals(OAuthErrorCode.INVALID_CALLBACK.wireCode, status.errorCode)
        assertEquals(0, exchanger.calls.get())
        assertNotNull(store.record)

        // Legitimate callback arriving afterwards still completes once.
        val completed = manager.handleCallbackUri("testapp://oauth/callback?code=valid&state=$validState")
        assertEquals(OAuthPhase.SUCCEEDED, completed.phase)
        assertEquals(1, exchanger.calls.get())
        assertNull(store.record)
    }

    @Test
    fun validator_acceptsValidUtf8AndPercentEncodedUnicode() {
        val literalUtf8 = OAuthCallbackValidator.validateCallbackUri(
            "testapp://oauth/callback?code=caf\u00E9&state=st\u00FCte",
            testConfig,
        )
        assertTrue(literalUtf8 is OAuthCallbackValidator.ValidationResult.ValidCode)
        assertEquals("caf\u00E9", (literalUtf8 as OAuthCallbackValidator.ValidationResult.ValidCode).code)
        assertEquals("st\u00FCte", literalUtf8.state)

        val encoded2Byte = OAuthCallbackValidator.validateCallbackUri(
            "testapp://oauth/callback?code=caf%C3%A9&state=ok",
            testConfig,
        )
        assertTrue(encoded2Byte is OAuthCallbackValidator.ValidationResult.ValidCode)
        assertEquals("caf\u00E9", (encoded2Byte as OAuthCallbackValidator.ValidationResult.ValidCode).code)

        val encoded4Byte = OAuthCallbackValidator.validateCallbackUri(
            "testapp://oauth/callback?code=hi%F0%9F%9A%80&state=ok",
            testConfig,
        )
        assertTrue(encoded4Byte is OAuthCallbackValidator.ValidationResult.ValidCode)
        assertEquals("hi\uD83D\uDE80", (encoded4Byte as OAuthCallbackValidator.ValidationResult.ValidCode).code)

        val literalEmojiWithPercent = OAuthCallbackValidator.validateCallbackUri(
            "testapp://oauth/callback?code=\uD83D\uDE80%C3%A9&state=ok",
            testConfig,
        )
        assertTrue(literalEmojiWithPercent is OAuthCallbackValidator.ValidationResult.ValidCode)
        assertEquals(
            "\uD83D\uDE80\u00E9",
            (literalEmojiWithPercent as OAuthCallbackValidator.ValidationResult.ValidCode).code,
        )
    }

    @Test
    fun sessionManager_forceReplaceDuringExchangeIsRejectedWithoutCorruptingState() {
        val store = InMemoryPendingStore()
        val enteredRpc = CountDownLatch(1)
        val releaseRpc = CountDownLatch(1)
        val exchanger = FakeExchanger {
            enteredRpc.countDown()
            releaseRpc.await(5, TimeUnit.SECONDS)
            OAuthExchangeResult.Success(sampleProfile)
        }
        val manager = OAuthSessionManager(
            config = testConfig,
            store = store,
            rpcExchanger = exchanger,
        )

        val started = manager.startSession()
        val state = extractQueryParam(started.authorizationUrl, "state")!!
        val pool = Executors.newSingleThreadExecutor()
        try {
            val callbackFuture = pool.submit<OAuthStatusSnapshot> {
                manager.handleCallbackUri("testapp://oauth/callback?code=inflight-code&state=$state")
            }
            assertTrue(enteredRpc.await(5, TimeUnit.SECONDS))

            val markerBefore = store.record
            val statusBefore = manager.getStatus()
            assertEquals(OAuthPhase.EXCHANGING, statusBefore.phase)
            assertEquals(started.sessionId, statusBefore.sessionId)
            assertNotNull(markerBefore)
            assertEquals(OAuthPhase.EXCHANGING, markerBefore?.phase)

            // Attempt forceReplace = true while exchange is in flight.
            try {
                manager.startSession(forceReplace = true)
                fail("Expected OAuthSessionException when calling startSession(forceReplace = true) during EXCHANGING.")
            } catch (ex: OAuthSessionException) {
                assertEquals(OAuthErrorCode.ALREADY_IN_PROGRESS, ex.errorCode)
            }

            // Durable marker and active status must remain completely unchanged.
            assertEquals(markerBefore, store.record)
            assertEquals(statusBefore, manager.getStatus())
            assertEquals(1, exchanger.calls.get())

            // Original RPC exchange finishes cleanly with no duplicate exchange.
            releaseRpc.countDown()
            val completed = callbackFuture.get(5, TimeUnit.SECONDS)
            assertEquals(OAuthPhase.SUCCEEDED, completed.phase)
            assertEquals(started.sessionId, completed.sessionId)
            assertEquals(sampleProfile, completed.profile)
            assertEquals(1, exchanger.calls.get())
            assertNull(store.record)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun sessionManager_startRejectsDuplicateSessionUnlessForceReplace() {
        val manager = OAuthSessionManager(config = testConfig, store = InMemoryPendingStore())
        val first = manager.startSession()
        try {
            manager.startSession(forceReplace = false)
            fail("Expected OAuthSessionException for duplicate active session.")
        } catch (ex: OAuthSessionException) {
            assertEquals(OAuthErrorCode.ALREADY_IN_PROGRESS, ex.errorCode)
        }
        val second = manager.startSession(forceReplace = true)
        assertNotEquals(first.sessionId, second.sessionId)
        assertEquals(OAuthPhase.PENDING, manager.getStatus().phase)
    }

    @Test
    fun models_secretRedactionInToStringAndStatusMessages() {
        val secretCode = "super-secret-auth-code"
        val secretVerifier = "super-secret-code-verifier-0123456789abcdef"
        val secretState = "super-secret-oauth-state-0123456789abcdef"

        val record = PendingOAuthRecord(
            sessionId = "s1",
            state = secretState,
            codeVerifier = secretVerifier,
            clientId = testConfig.clientId,
            redirectUri = testConfig.redirectUri,
            createdAtMs = 1L,
            expiresAtMs = 2L,
            phase = OAuthPhase.PENDING,
        )
        assertFalse(record.toString().contains(secretState))
        assertFalse(record.toString().contains(secretVerifier))

        val req = OAuthExchangeRequest(
            code = secretCode,
            codeVerifier = secretVerifier,
            redirectUri = testConfig.redirectUri,
            clientId = testConfig.clientId,
            deviceInfo = null,
            timeoutMs = 1_000L,
        )
        assertFalse(req.toString().contains(secretCode))
        assertFalse(req.toString().contains(secretVerifier))

        val store = InMemoryPendingStore()
        val exchanger = FakeExchanger { r ->
            OAuthExchangeResult.Failure(
                OAuthErrorCode.EXCHANGE_RPC_ERROR,
                "RPC echoed ${r.code} and ${r.codeVerifier}",
            )
        }
        val manager = OAuthSessionManager(
            config = testConfig,
            store = store,
            rpcExchanger = exchanger,
        )
        val started = manager.startSession()
        val state = extractQueryParam(started.authorizationUrl, "state")!!
        val status = manager.handleCallbackUri("testapp://oauth/callback?code=$secretCode&state=$state")

        val statusStr = status.toString()
        assertFalse(statusStr.contains(secretCode))
        assertFalse(statusStr.contains(state))
        assertFalse(statusStr.contains("super-secret-"))
        assertTrue(status.errorMessage?.contains("[REDACTED]") == true)
        assertFalse(started.toString().contains(state))
    }

    @Test
    fun codec_roundTripAndCorruptPayloadsHandledSafely() {
        val original = PendingOAuthRecord(
            sessionId = "sess-codec",
            state = "state-value",
            codeVerifier = "verifier-value",
            clientId = testConfig.clientId,
            redirectUri = testConfig.redirectUri,
            createdAtMs = 100L,
            expiresAtMs = 200L,
            phase = OAuthPhase.PENDING,
            consumedCallbackDigest = "abcd1234",
        )
        val encoded = OAuthRecordCodec.encode(original)
        assertEquals(original, OAuthRecordCodec.decode(encoded))

        val badMagic = encoded.copyOf().also { it[0] = 'X'.code.toByte() }
        val truncated = encoded.copyOf(encoded.size / 2)
        val trailing = encoded + byteArrayOf(0x01)
        for (bad in listOf(ByteArray(0), badMagic, truncated, trailing)) {
            try {
                OAuthRecordCodec.decode(bad)
                fail("Expected OAuthStorageException for corrupt record bytes.")
            } catch (ex: OAuthStorageException) {
                assertEquals(OAuthStorageFailureKind.CORRUPTED, ex.kind)
            }
        }
    }

    @Test
    fun encryptedStore_atomicRenameFailurePreservesPreviousFileAndCleansTemp() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "oauth-store-jvm-${System.nanoTime()}")
        try {
            val fakeKeyProvider = object : OAuthKeyProvider {
                override fun encrypt(plaintext: ByteArray): EncryptedPayload {
                    return EncryptedPayload(1, ByteArray(12) { 1 }, plaintext.copyOf())
                }

                override fun decrypt(payload: EncryptedPayload): ByteArray = payload.ciphertext.copyOf()
                override fun deleteKeyIfExists() = Unit
            }
            val firstRecord = PendingOAuthRecord(
                sessionId = "first",
                state = "s1",
                codeVerifier = "v1",
                clientId = testConfig.clientId,
                redirectUri = testConfig.redirectUri,
                createdAtMs = 1L,
                expiresAtMs = 2L,
                phase = OAuthPhase.PENDING,
            )
            val storeOk = OAuthEncryptedStore(tempDir, fakeKeyProvider)
            storeOk.save(firstRecord)

            val storeFailRename = OAuthEncryptedStore(
                storageDir = tempDir,
                keyProvider = fakeKeyProvider,
                fileRenamer = { _, _ -> false },
            )
            val replacement = firstRecord.copy(sessionId = "second")
            try {
                storeFailRename.save(replacement)
                fail("Expected OAuthStorageException when atomic rename fails.")
            } catch (ex: OAuthStorageException) {
                assertEquals(OAuthStorageFailureKind.IO_FAILURE, ex.kind)
            }

            assertFalse("Temp file must be deleted on failure", storeFailRename.tempFile.exists())
            val loaded = storeOk.load() as OAuthStoreLoadResult.Found
            assertEquals("first", loaded.record.sessionId)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
