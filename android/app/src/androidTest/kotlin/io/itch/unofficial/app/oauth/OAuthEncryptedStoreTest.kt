package io.itch.unofficial.app.oauth

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Phase 3G.1A Android instrumentation tests for [OAuthEncryptedStore] and
 * [AndroidKeystoreOAuthKeyProvider].
 *
 * Uses isolated test Keystore aliases and test files inside `context.noBackupFilesDir`.
 * Performs zero live OAuth requests.
 */
@RunWith(AndroidJUnit4::class)
class OAuthEncryptedStoreTest {

    private lateinit var context: Context
    private lateinit var testAlias: String
    private lateinit var testFileName: String
    private lateinit var keyProvider: AndroidKeystoreOAuthKeyProvider
    private lateinit var store: OAuthEncryptedStore

    private val testConfig = OAuthConfig(
        authorizationEndpoint = "https://auth.example.invalid/oauth/authorize",
        clientId = "instrumented-test-client",
        redirectUri = "testapp://oauth/callback",
        scope = "read:profile",
        sessionTtlMs = 60_000L,
    )

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val suffix = UUID.randomUUID().toString()
        testAlias = "io.itch.unofficial.app.oauth.test.$suffix"
        testFileName = "pending_session_test_$suffix.enc"
        keyProvider = AndroidKeystoreOAuthKeyProvider(testAlias)
        store = OAuthEncryptedStore.forNoBackupDir(
            context = context,
            keyAlias = testAlias,
            fileName = testFileName,
        )
    }

    @After
    fun tearDown() {
        store.clear()
        keyProvider.deleteKeyIfExists()
    }

    private fun sampleRecord(
        sessionId: String = "sess-instrumented",
        state: String = "STATE_SECRET_0123456789abcdefghijklmnopqrstuvwxyz",
        verifier: String = "VERIFIER_SECRET_0123456789abcdefghijklmnopqrstuv",
        phase: OAuthPhase = OAuthPhase.PENDING,
        expiresAtMs: Long = 2_000_000_000_000L,
    ): PendingOAuthRecord {
        return PendingOAuthRecord(
            sessionId = sessionId,
            state = state,
            codeVerifier = verifier,
            clientId = testConfig.clientId,
            redirectUri = testConfig.redirectUri,
            createdAtMs = 1_700_000_000_000L,
            expiresAtMs = expiresAtMs,
            phase = phase,
        )
    }

    @Test
    fun keystoreEncryptDecryptRoundTripInNoBackupFilesDir() {
        val original = sampleRecord()
        store.save(original)

        val noBackupCanonical = context.noBackupFilesDir.canonicalPath
        val storedCanonical = store.sessionFile.canonicalPath
        assertTrue(
            "Expected file inside noBackupFilesDir: $storedCanonical",
            storedCanonical.startsWith(noBackupCanonical + File.separator),
        )
        assertTrue(store.sessionFile.exists())
        assertFalse(store.tempFile.exists())

        val loaded = store.load()
        assertTrue(loaded is OAuthStoreLoadResult.Found)
        assertEquals(original, (loaded as OAuthStoreLoadResult.Found).record)
    }

    @Test
    fun storedFileContainsNoPlaintextSecrets() {
        val secretState = "UNIQUE_PLAINTEXT_STATE_MARKER_987654321"
        val secretVerifier = "UNIQUE_PLAINTEXT_VERIFIER_MARKER_123456789"
        store.save(sampleRecord(state = secretState, verifier = secretVerifier))

        val rawBytes = store.sessionFile.readBytes()
        val rawLatin = String(rawBytes, Charsets.ISO_8859_1)
        assertFalse(rawLatin.contains(secretState))
        assertFalse(rawLatin.contains(secretVerifier))
        assertFalse(rawLatin.contains(testConfig.clientId))
    }

    @Test
    fun atomicReplacementOverwritesRecordAndLeavesNoTempFile() {
        val first = sampleRecord(sessionId = "sess-1")
        val second = sampleRecord(sessionId = "sess-2", phase = OAuthPhase.EXCHANGING, state = "", verifier = "")

        store.save(first)
        store.save(second)

        assertFalse(store.tempFile.exists())
        val loaded = store.load() as OAuthStoreLoadResult.Found
        assertEquals("sess-2", loaded.record.sessionId)
        assertEquals(OAuthPhase.EXCHANGING, loaded.record.phase)
    }

    @Test
    fun tamperedCiphertextTriggersRecoveryAndDeletesFile() {
        store.save(sampleRecord())
        val bytes = store.sessionFile.readBytes()
        // Flip the final GCM authentication tag byte.
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        store.sessionFile.writeBytes(bytes)

        val result = store.load()
        assertTrue(result is OAuthStoreLoadResult.RecoveredCorrupt)
        assertFalse("Corrupted session file must be deleted", store.sessionFile.exists())
    }

    @Test
    fun garbageFileTriggersRecoveryAndDeletesFile() {
        store.storageDir.mkdirs()
        store.sessionFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05))

        val result = store.load()
        assertTrue(result is OAuthStoreLoadResult.RecoveredCorrupt)
        assertFalse(store.sessionFile.exists())
    }

    @Test
    fun deletedKeystoreKeyRecoversCleanlyOnLoadAndSelfHealsOnSave() {
        store.save(sampleRecord(sessionId = "before-key-loss"))
        // Simulate Keystore entry loss / invalidation.
        keyProvider.deleteKeyIfExists()

        val recovered = store.load()
        assertTrue(recovered is OAuthStoreLoadResult.RecoveredCorrupt)
        assertFalse(store.sessionFile.exists())

        // Subsequent save creates a fresh key and succeeds cleanly.
        val replacement = sampleRecord(sessionId = "after-key-loss")
        store.save(replacement)
        val reloaded = store.load() as OAuthStoreLoadResult.Found
        assertEquals("after-key-loss", reloaded.record.sessionId)
    }

    @Test
    fun invalidatedKeyProviderTriggersKeyCleanupAndRecovery() {
        var deleteCalls = 0
        var encryptAttempts = 0
        val invalidatedProvider = object : OAuthKeyProvider {
            override fun encrypt(plaintext: ByteArray): EncryptedPayload {
                encryptAttempts += 1
                if (encryptAttempts == 1) {
                    throw OAuthStorageException(
                        OAuthStorageFailureKind.KEY_INVALIDATED,
                        "Simulated permanent key invalidation",
                    )
                }
                return keyProvider.encrypt(plaintext)
            }

            override fun decrypt(payload: EncryptedPayload): ByteArray {
                throw OAuthStorageException(
                    OAuthStorageFailureKind.KEY_INVALIDATED,
                    "Simulated permanent key invalidation",
                )
            }

            override fun deleteKeyIfExists() {
                deleteCalls += 1
                keyProvider.deleteKeyIfExists()
            }
        }
        val testStore = OAuthEncryptedStore(
            storageDir = store.storageDir,
            keyProvider = invalidatedProvider,
            fileName = "invalidated_$testFileName",
        )
        try {
            testStore.save(sampleRecord(sessionId = "healed"))
            assertEquals(1, deleteCalls)
            assertEquals(2, encryptAttempts)
            assertTrue(testStore.sessionFile.exists())

            val loaded = testStore.load()
            assertTrue(loaded is OAuthStoreLoadResult.RecoveredCorrupt)
            assertEquals(2, deleteCalls)
            assertFalse(testStore.sessionFile.exists())
        } finally {
            testStore.clear()
        }
    }

    @Test
    fun sessionManagerDeletesEncryptedFileAfterCancelAndExpiry() {
        var nowMs = 1_700_000_000_000L
        val clock = OAuthClock { nowMs }
        val manager = OAuthSessionManager(
            config = testConfig,
            store = store,
            clock = clock,
        )

        manager.startSession()
        assertTrue(store.sessionFile.exists())
        assertEquals(OAuthPhase.CANCELLED, manager.cancelSession().phase)
        assertFalse("File must be deleted after cancellation", store.sessionFile.exists())

        manager.startSession()
        assertTrue(store.sessionFile.exists())
        nowMs += testConfig.sessionTtlMs + 1L
        assertEquals(OAuthPhase.EXPIRED, manager.getStatus().phase)
        assertFalse("File must be deleted after expiry", store.sessionFile.exists())
    }
}
