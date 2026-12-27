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

/**
 * JVM unit tests for Phase 3H authenticated session lifecycle invariants:
 * - In-memory SUCCEEDED profile retained across simulated Activity recreate (single process host)
 * - Clean logout resets session & enables immediate re-login without stale profile data
 * - Cold-start restart with no pending record stays cleanly unauthenticated (no fake login)
 * - Status and download snapshots never leak secrets or credentials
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
        private val response: Map<String, Any?>,
    ) : ButlerOAuthRpcExchanger.RpcTransport {
        override fun call(
            method: String,
            params: Map<String, Any?>,
            clientRequestId: String,
            timeoutMs: Long,
        ): Map<String, Any?> = response

        override fun cancel(clientRequestId: String): Boolean = true
    }

    private fun testConfig(): OAuthConfig = OAuthConfig(
        clientId = AndroidOAuthConfig.DEV_CLIENT_ID,
        redirectUri = AndroidOAuthConfig.REDIRECT_URI,
        authorizationEndpoint = AndroidOAuthConfig.AUTHORIZATION_ENDPOINT,
        scopes = AndroidOAuthConfig.DEFAULT_SCOPES,
        deviceInfo = AndroidOAuthConfig.DEVICE_INFO,
        liveEnabled = true,
    )

    private fun sampleSuccessPayload(): Map<String, Any?> = mapOf(
        "profile" to mapOf(
            "id" to 77L,
            "lastConnected" to "2026-12-27T10:00:00Z",
            "apiKey" to "secret-api-key-must-drop",
            "user" to mapOf(
                "id" to 77L,
                "username" to "creator_user",
                "displayName" to "Creator",
                "developer" to true,
                "pressUser" to false,
                "url" to "https://creator.itch.io",
                "coverUrl" to "https://img.itch.zone/cover.png",
                "stillCoverUrl" to "https://img.itch.zone/still.png",
            ),
        ),
        "cookie" to "itchio_token=must-never-leak",
    )

    @Test
    fun authenticatedProfile_survivesActivityRecreate_andResetsOnLogout() {
        val store = InMemoryPendingStore()
        val clock = MutableClock()
        val manager = OAuthSessionManager(
            config = testConfig(),
            store = store,
            rpcExchanger = ButlerOAuthRpcExchanger(FakeTransport(sampleSuccessPayload())),
            clock = clock,
        )

        val start = manager.startSession()
        val state = Regex("[?&]state=([^&]+)").find(start.authorizationUrl)!!.groupValues[1]
        val completed = manager.handleCallbackUri(
            "${AndroidOAuthConfig.REDIRECT_URI}?code=secret-auth-code&state=$state"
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

        // Logout clears session cleanly so a fresh sign-in can start immediately.
        val afterLogout = manager.resetSession()
        assertEquals(OAuthPhase.IDLE, afterLogout.phase)
        assertNull(afterLogout.profile)
        assertNull(store.record)

        val secondStart = manager.startSession()
        assertTrue(secondStart.sessionId.isNotBlank())
    }

    @Test
    fun coldRestart_withoutPendingSession_staysUnauthenticated() {
        val freshStore = InMemoryPendingStore()
        val freshManager = OAuthSessionManager(
            config = testConfig(),
            store = freshStore,
            rpcExchanger = ButlerOAuthRpcExchanger(FakeTransport(sampleSuccessPayload())),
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
            AndroidDownloadManager.classifyIoErrorCode("write failed: ENOSPC (No space left on device)")
        )
        assertEquals(
            AndroidDownloadManager.CODE_INSUFFICIENT_STORAGE,
            AndroidDownloadManager.classifyIoErrorCode("Disk full")
        )
        assertEquals(
            SafFileOperations.CODE_IO_ERROR,
            AndroidDownloadManager.classifyIoErrorCode("Broken pipe")
        )
    }
}
