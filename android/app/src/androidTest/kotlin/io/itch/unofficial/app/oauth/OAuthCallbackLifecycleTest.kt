package io.itch.unofficial.app.oauth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3G.3 Android instrumentation tests covering OAuth callback routing, Intent flags/clearing,
 * and [OAuthSessionManager] lifecycle recovery backed by [OAuthEncryptedStore] in `noBackupFilesDir`.
 *
 * Uses isolated test Keystore aliases, fake exchangers, and zero live network calls.
 */
@RunWith(AndroidJUnit4::class)
class OAuthCallbackLifecycleTest {

    private lateinit var context: Context
    private lateinit var testAlias: String
    private lateinit var testFileName: String
    private lateinit var keyProvider: AndroidKeystoreOAuthKeyProvider
    private lateinit var store: OAuthEncryptedStore
    private lateinit var config: OAuthConfig

    private val sampleProfile = SafeProfile(
        id = 77L,
        lastConnected = "2026-12-27T09:00:00Z",
        user = SafeUser(
            id = 77L,
            username = "lifecycle_tester",
            displayName = "Lifecycle Tester",
            developer = false,
            pressUser = false,
            url = "https://example.invalid/lifecycle_tester",
            coverUrl = "",
            stillCoverUrl = "",
        ),
    )

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val suffix = UUID.randomUUID().toString()
        testAlias = "io.itch.unofficial.app.oauth.lifecycle.$suffix"
        testFileName = "lifecycle_session_$suffix.enc"
        keyProvider = AndroidKeystoreOAuthKeyProvider(testAlias)
        store = OAuthEncryptedStore.forNoBackupDir(
            context = context,
            keyAlias = testAlias,
            fileName = testFileName,
        )
        config = AndroidOAuthConfig.defaultConfig().oauthConfig
    }

    @After
    fun tearDown() {
        store.clear()
        keyProvider.deleteKeyIfExists()
    }

    private fun extractState(authUrl: String): String {
        val uri = Uri.parse(authUrl)
        return requireNotNull(uri.getQueryParameter("state")) { "Missing state query parameter" }
    }

    @Test
    fun intentWithLaunchedFromHistoryFlagIsIgnoredByRouter() {
        assertEquals(
            Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY,
            OAuthCallbackRouter.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY,
        )
        val router = OAuthCallbackRouter(config)
        val callbackUri = Uri.parse("${AndroidOAuthConfig.REDIRECT_URI}?code=test-code&state=test-state")
        val historyIntent = Intent(Intent.ACTION_VIEW, callbackUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(historyIntent.action, historyIntent.dataString, historyIntent.flags),
        )
    }

    @Test
    fun intentClearingContractRemovesDataActionAndExtras() {
        val router = OAuthCallbackRouter(config)
        val callbackUri = Uri.parse("${AndroidOAuthConfig.REDIRECT_URI}?code=clear-me&state=state-1")
        val intent = Intent(Intent.ACTION_VIEW, callbackUri).apply {
            putExtra("extra_token", "should-be-cleared")
        }

        intent.data = null
        intent.action = Intent.ACTION_MAIN
        intent.replaceExtras(Bundle())

        assertNull(intent.data)
        assertEquals(Intent.ACTION_MAIN, intent.action)
        assertTrue(intent.extras == null || intent.extras!!.isEmpty)
        assertEquals(
            OAuthCallbackRouter.RouteDecision.Ignore,
            router.evaluateIntent(intent.action, intent.dataString, intent.flags),
        )
    }

    @Test
    fun redirectUriMatchesConfiguredSchemeHostAndPath() {
        val uri = Uri.parse(AndroidOAuthConfig.REDIRECT_URI)
        assertEquals("itch", uri.scheme)
        assertEquals("oauth-callback", uri.host)
        assertTrue(OAuthCallbackRouter.matchesRedirectTarget("itch://oauth-callback?code=a&state=b", config))
        assertFalse(OAuthCallbackRouter.matchesRedirectTarget("io.itch.unofficial.oauth://callback?code=a&state=b", config))
        assertFalse(OAuthCallbackRouter.matchesRedirectTarget("itch://other?code=a&state=b", config))
        assertFalse(OAuthCallbackRouter.matchesRedirectTarget("itch://oauth-callback/extra?code=a&state=b", config))
    }

    @Test
    fun coldStartCallbackRecoversEncryptedPendingSessionAndClearsFile() {
        val calls = AtomicInteger(0)
        val fakeExchanger = object : OAuthRpcExchanger {
            override fun loginWithOAuthCode(request: OAuthExchangeRequest): OAuthExchangeResult {
                calls.incrementAndGet()
                return OAuthExchangeResult.Success(sampleProfile)
            }
        }

        val originalManager = OAuthSessionManager(config = config, store = store, rpcExchanger = fakeExchanger)
        val start = originalManager.startSession()
        val state = extractState(start.authorizationUrl)
        assertTrue(store.sessionFile.exists())

        // Simulate fresh process instance on cold-start callback.
        val restartedManager = OAuthSessionManager(config = config, store = store, rpcExchanger = fakeExchanger)
        val router = OAuthCallbackRouter(config)
        val callbackUri = "${AndroidOAuthConfig.REDIRECT_URI}?code=cold-code&state=$state"
        val decision = router.evaluateIntent(Intent.ACTION_VIEW, callbackUri, 0)
            as OAuthCallbackRouter.RouteDecision.Dispatch

        val status = restartedManager.handleCallbackUri(decision.rawUri)
        assertEquals(OAuthPhase.SUCCEEDED, status.phase)
        assertEquals(1, calls.get())
        assertFalse(store.sessionFile.exists())

        // recoverIfNeeded() afterwards must preserve SUCCEEDED.
        assertEquals(OAuthPhase.SUCCEEDED, restartedManager.recoverIfNeeded().phase)
    }

    @Test
    fun interruptedExchangingRecordRecoversAsFailedWithoutReplay() {
        val calls = AtomicInteger(0)
        val fakeExchanger = object : OAuthRpcExchanger {
            override fun loginWithOAuthCode(request: OAuthExchangeRequest): OAuthExchangeResult {
                calls.incrementAndGet()
                return OAuthExchangeResult.Success(sampleProfile)
            }
        }
        store.save(
            PendingOAuthRecord(
                sessionId = "crashed-exchange",
                state = "",
                codeVerifier = "",
                clientId = config.clientId,
                redirectUri = config.redirectUri,
                createdAtMs = 1_700_000_000_000L,
                expiresAtMs = 2_000_000_000_000L,
                phase = OAuthPhase.EXCHANGING,
                consumedCallbackDigest = OAuthPkce.sha256Hex("${AndroidOAuthConfig.REDIRECT_URI}?code=old&state=old"),
            ),
        )
        assertTrue(store.sessionFile.exists())

        val manager = OAuthSessionManager(config = config, store = store, rpcExchanger = fakeExchanger)
        val recovered = manager.recoverIfNeeded()
        assertEquals(OAuthPhase.FAILED, recovered.phase)
        assertEquals(OAuthErrorCode.EXCHANGE_UNAVAILABLE.wireCode, recovered.errorCode)
        assertEquals(0, calls.get())
        assertFalse(store.sessionFile.exists())
    }

    @Test
    fun invalidCallbackPreservesEncryptedPendingSessionUntilValidCallbackArrives() {
        val calls = AtomicInteger(0)
        val fakeExchanger = object : OAuthRpcExchanger {
            override fun loginWithOAuthCode(request: OAuthExchangeRequest): OAuthExchangeResult {
                calls.incrementAndGet()
                return OAuthExchangeResult.Success(sampleProfile)
            }
        }
        val manager = OAuthSessionManager(config = config, store = store, rpcExchanger = fakeExchanger)
        val start = manager.startSession()
        val validState = extractState(start.authorizationUrl)
        assertTrue(store.sessionFile.exists())

        val malformed = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=%C3&state=$validState")
        assertEquals(OAuthPhase.PENDING, malformed.phase)
        assertEquals(OAuthErrorCode.INVALID_CALLBACK.wireCode, malformed.errorCode)
        assertTrue(store.sessionFile.exists())

        val wrongState = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=evil&state=wrong-state")
        assertEquals(OAuthPhase.PENDING, wrongState.phase)
        assertEquals(OAuthErrorCode.STATE_MISMATCH.wireCode, wrongState.errorCode)
        assertTrue(store.sessionFile.exists())
        assertEquals(0, calls.get())

        val valid = manager.handleCallbackUri("${AndroidOAuthConfig.REDIRECT_URI}?code=ok&state=$validState")
        assertEquals(OAuthPhase.SUCCEEDED, valid.phase)
        assertEquals(1, calls.get())
        assertFalse(store.sessionFile.exists())
    }
}
