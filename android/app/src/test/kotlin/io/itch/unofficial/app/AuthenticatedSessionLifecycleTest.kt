package io.itch.unofficial.app

import io.itch.unofficial.app.downloads.AndroidDownloadManager
import io.itch.unofficial.app.oauth.AndroidOAuthConfig
import io.itch.unofficial.app.oauth.ButlerOAuthRpcExchanger
import io.itch.unofficial.app.oauth.OAuthClock
import io.itch.unofficial.app.oauth.OAuthConfig
import io.itch.unofficial.app.oauth.OAuthPendingStore
import io.itch.unofficial.app.oauth.OAuthPhase
import io.itch.unofficial.app.oauth.OAuthSessionManager
import io.itch.unofficial.app.oauth.OAuthStoreLoadResult
import io.itch.unofficial.app.oauth.PendingOAuthRecord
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

/**
 * JVM unit tests for Phase 3H.1 authenticated session lifecycle invariants:
 * - Uses the real [AndroidOAuthConfig.defaultConfig] API (scope "itch", redirect "itch://oauth-callback")
 * - Verifies release builds unconditionally keep live OAuth disabled
 * - In-memory SUCCEEDED profile retained across simulated Activity recreate (same process host)
 * - Clean logout resets session, drops secrets, and allows a complete second login cycle
 * - Logout during an in-flight RPC rejects the stale completion (no stale SUCCEEDED restore)
 * - Cold-start restart with no pending record stays cleanly unauthenticated (no saved-login shortcut)
 * - Download validation & storage error classification helpers
 */
class AuthenticatedSessionLifecycleTest {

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
        private val onCall: () -> Map<String, Any?>,
        private val onCancel: (String) -> Boolean = { true },
    ) : ButlerOAuthRpcExchanger.RpcTransport {
        val cancelledCount = AtomicInteger(0)

        override fun call(
            method: String,
            params: Map<String, Any?>,
            clientRequestId: String,
            timeoutMs: Long,
        ): Map<String, Any?> = onCall()

        override fun cancel(clientRequestId: String): Boolean {
            cancelledCount.incrementAndGet()
            return onCancel(clientRequestId)
        }
    }

    private fun testConfig(): OAuthConfig = AndroidOAuthConfig.defaultConfig().oauthConfig

    private fun sampleSuccessPayload(
        id: Long = 77L,
        username: String = "creator_user",
        displayName: String = "Creator",
    ): Map<String, Any?> = mapOf(
        "profile" to mapOf(
            "id" to id,
            "lastConnected" to "2026-12-27T10:00:00Z",
            "apiKey" to "secret-api-key-must-drop",
            "user" to mapOf(
                "id" to id,
                "username" to username,
                "displayName" to displayName,
                "developer" to true,
                "pressUser" to false,
                "url" to "https://creator.itch.io",
                "coverUrl" to "https://img.itch.zone/cover.png",
                "stillCoverUrl" to "https://img.itch.zone/still.png",
            ),
        ),
        "cookie" to "itchio_token=must-never-leak",
    )

    private fun extractState(authorizationUrl: String): String =
        Regex("[?&]state=([^&]+)").find(authorizationUrl)!!.groupValues[1]

    @Test
    fun oauthConfig_preservesScopeRedirectAndReleaseLock() {
        val runtime = AndroidOAuthConfig.defaultConfig()
        assertFalse("Live OAuth must default to disabled", runtime.liveEnabled)
        assertFalse(
            "Release builds must never enable live OAuth even when optInFlag is true",
            AndroidOAuthConfig.resolveLiveEnabled(isDebugBuild = false, optInFlag = true),
        )
        assertTrue(
            "Debug builds may opt in explicitly",
            AndroidOAuthConfig.resolveLiveEnabled(isDebugBuild = true, optInFlag = true),
        )
        assertEquals(AndroidOAuthConfig.SCOPE, runtime.oauthConfig.scope)
        assertEquals(AndroidOAuthConfig.REDIRECT_URI, runtime.oauthConfig.redirectUri)
        assertEquals(AndroidOAuthConfig.DEV_CLIENT_ID, runtime.oauthConfig.clientId)
        assertEquals(AndroidOAuthConfig.DEVICE_INFO, runtime.oauthConfig.deviceInfo)
    }

    @Test
    fun authenticatedProfile_survivesActivityRecreate_resetsOnLogout_andAllowsRelogin() {
        val store = InMemoryPendingStore()
        val clock = MutableClock()
        val responseIndex = AtomicInteger(0)
        val responses = listOf(
            sampleSuccessPayload(id = 77L, username = "creator_user", displayName = "Creator"),
            sampleSuccessPayload(id = 88L, username = "second_user", displayName = "Second"),
        )
        val manager = OAuthSessionManager(
            config = testConfig(),
            store = store,
            rpcExchanger = ButlerOAuthRpcExchanger(
                FakeTransport(onCall = { responses[responseIndex.getAndIncrement()] }),
            ),
            clock = clock,
        )

        val firstStart = manager.startSession()
        val firstState = extractState(firstStart.authorizationUrl)
        val completed = manager.handleCallbackUri(
            "${AndroidOAuthConfig.REDIRECT_URI}?code=secret-auth-code&state=$firstState",
        )
        assertEquals(OAuthPhase.SUCCEEDED, completed.phase)
        assertNotNull(completed.profile)

        // Simulated Activity rotation/recreation reads status from the same host manager.
        val afterRecreate = manager.getStatus()
        assertEquals(OAuthPhase.SUCCEEDED, afterRecreate.phase)
        assertEquals(77L, afterRecreate.profile?.id)
        assertEquals("creator_user", afterRecreate.profile?.user?.username)
        assertFalse(afterRecreate.toString().contains("secret-api-key-must-drop"))
        assertFalse(afterRecreate.toString().contains("itchio_token"))
        assertFalse(afterRecreate.toString().contains("secret-auth-code"))

        // Logout clears session cleanly so a fresh sign-in can complete without stale profile state.
        val afterLogout = manager.resetSession()
        assertEquals(OAuthPhase.IDLE, afterLogout.phase)
        assertNull(afterLogout.profile)
        assertNull(store.record)

        val secondStart = manager.startSession()
        assertTrue(secondStart.sessionId.isNotBlank())
        val secondState = extractState(secondStart.authorizationUrl)
        val reloginCompleted = manager.handleCallbackUri(
            "${AndroidOAuthConfig.REDIRECT_URI}?code=second-auth-code&state=$secondState",
        )
        assertEquals(OAuthPhase.SUCCEEDED, reloginCompleted.phase)
        assertEquals(88L, reloginCompleted.profile?.id)
        assertEquals("second_user", reloginCompleted.profile?.user?.username)
    }

    @Test
    fun logoutDuringInFlightExchange_cancelsAndIgnoresStaleCompletion() {
        val store = InMemoryPendingStore()
        val rpcEntered = CountDownLatch(1)
        val releaseRpc = CountDownLatch(1)
        val transport = FakeTransport(
            onCall = {
                rpcEntered.countDown()
                releaseRpc.await(5, TimeUnit.SECONDS)
                sampleSuccessPayload(id = 99L, username = "stale_user", displayName = "Stale")
            },
        )
        val exchanger = ButlerOAuthRpcExchanger(transport)
        val manager = OAuthSessionManager(
            config = testConfig(),
            store = store,
            rpcExchanger = exchanger,
        )

        val start = manager.startSession()
        val state = extractState(start.authorizationUrl)

        val executor = Executors.newSingleThreadExecutor()
        try {
            val callbackFuture = executor.submit<Any> {
                manager.handleCallbackUri(
                    "${AndroidOAuthConfig.REDIRECT_URI}?code=inflight-code&state=$state",
                )
            }

            assertTrue("RPC exchange should start", rpcEntered.await(5, TimeUnit.SECONDS))
            assertTrue("Active exchange must be cancellable", exchanger.cancelActiveExchange())
            val resetStatus = manager.resetSession()
            assertEquals(OAuthPhase.IDLE, resetStatus.phase)
            assertNull(resetStatus.profile)
            assertNull(store.record)

            releaseRpc.countDown()
            callbackFuture.get(5, TimeUnit.SECONDS)

            val finalStatus = manager.getStatus()
            assertEquals(OAuthPhase.IDLE, finalStatus.phase)
            assertNull("Stale RPC result must not restore profile after logout", finalStatus.profile)
            assertEquals(1, transport.cancelledCount.get())
        } finally {
            releaseRpc.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun coldRestart_withoutPendingSession_staysUnauthenticated() {
        val freshStore = InMemoryPendingStore()
        val freshManager = OAuthSessionManager(
            config = testConfig(),
            store = freshStore,
            rpcExchanger = ButlerOAuthRpcExchanger(
                FakeTransport(onCall = { sampleSuccessPayload() }),
            ),
        )
        val status = freshManager.getStatus()
        assertEquals(OAuthPhase.IDLE, status.phase)
        assertNull(status.profile)
    }

    @Test
    fun downloadValidationHelpers_rejectUnsafeInputsAndClassifyStorageErrors() {
        assertNull(AndroidDownloadManager.validateDownloadId(""))
        assertNull(AndroidDownloadManager.validateDownloadId("a/b"))
        assertNull(AndroidDownloadManager.validateDownloadId("bad\nid"))
        assertEquals("dl-123", AndroidDownloadManager.validateDownloadId("  dl-123 "))

        assertFalse(AndroidDownloadManager.isSafeRelativePath("../x"))
        assertFalse(AndroidDownloadManager.isSafeRelativePath("/abs/path"))
        assertFalse(AndroidDownloadManager.isSafeRelativePath("sub\\win"))
        assertTrue(AndroidDownloadManager.isSafeRelativePath("game-1/build-2.zip"))

        assertEquals(
            AndroidDownloadManager.CODE_INSUFFICIENT_STORAGE,
            AndroidDownloadManager.classifyIoErrorCode("write failed: ENOSPC (No space left on device)"),
        )
        assertEquals(
            AndroidDownloadManager.CODE_INSUFFICIENT_STORAGE,
            AndroidDownloadManager.classifyIoErrorCode("Disk full"),
        )
        assertEquals(
            SafFileOperations.CODE_IO_ERROR,
            AndroidDownloadManager.classifyIoErrorCode("Broken pipe"),
        )
    }
}
