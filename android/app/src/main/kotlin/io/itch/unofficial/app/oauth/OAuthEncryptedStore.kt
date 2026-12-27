package io.itch.unofficial.app.oauth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Framed AES-GCM ciphertext envelope persisted to disk.
 */
data class EncryptedPayload(
    val formatVersion: Int,
    val iv: ByteArray,
    val ciphertext: ByteArray,
) {
    fun encodeToBytes(): ByteArray {
        require(formatVersion in 1..127) { "Invalid envelope format version." }
        require(iv.size in MIN_IV_BYTES..MAX_IV_BYTES) { "Invalid IV length." }
        require(ciphertext.isNotEmpty() && ciphertext.size <= MAX_CIPHERTEXT_BYTES) {
            "Invalid ciphertext length."
        }
        val out = ByteArrayOutputStream(6 + iv.size + ciphertext.size)
        DataOutputStream(out).use { dos ->
            dos.writeByte(formatVersion)
            dos.writeByte(iv.size)
            dos.write(iv)
            dos.writeInt(ciphertext.size)
            dos.write(ciphertext)
        }
        return out.toByteArray()
    }

    companion object {
        const val CURRENT_FORMAT_VERSION = 1
        const val MIN_IV_BYTES = 12
        const val MAX_IV_BYTES = 32
        const val MAX_CIPHERTEXT_BYTES = 64 * 1024

        @Throws(OAuthStorageException::class)
        fun decodeFromBytes(bytes: ByteArray): EncryptedPayload {
            if (bytes.size < 6 || bytes.size > MAX_CIPHERTEXT_BYTES + 64) {
                throw OAuthStorageException(
                    OAuthStorageFailureKind.CORRUPTED,
                    "Encrypted session envelope has invalid size.",
                )
            }
            try {
                DataInputStream(ByteArrayInputStream(bytes)).use { dis ->
                    val version = dis.readUnsignedByte()
                    if (version != CURRENT_FORMAT_VERSION) {
                        throw OAuthStorageException(
                            OAuthStorageFailureKind.CORRUPTED,
                            "Unsupported encrypted session envelope version.",
                        )
                    }
                    val ivLength = dis.readUnsignedByte()
                    if (ivLength !in MIN_IV_BYTES..MAX_IV_BYTES) {
                        throw OAuthStorageException(
                            OAuthStorageFailureKind.CORRUPTED,
                            "Encrypted session envelope has invalid IV length.",
                        )
                    }
                    val iv = ByteArray(ivLength)
                    dis.readFully(iv)

                    val cipherLen = dis.readInt()
                    if (cipherLen <= 0 || cipherLen > MAX_CIPHERTEXT_BYTES) {
                        throw OAuthStorageException(
                            OAuthStorageFailureKind.CORRUPTED,
                            "Encrypted session envelope has invalid ciphertext length.",
                        )
                    }
                    val ciphertext = ByteArray(cipherLen)
                    dis.readFully(ciphertext)

                    if (dis.read() != -1) {
                        throw OAuthStorageException(
                            OAuthStorageFailureKind.CORRUPTED,
                            "Encrypted session envelope has unexpected trailing bytes.",
                        )
                    }
                    return EncryptedPayload(version, iv, ciphertext)
                }
            } catch (ex: OAuthStorageException) {
                throw ex
            } catch (ex: EOFException) {
                throw OAuthStorageException(
                    OAuthStorageFailureKind.CORRUPTED,
                    "Encrypted session envelope is truncated.",
                    ex,
                )
            } catch (ex: IOException) {
                throw OAuthStorageException(
                    OAuthStorageFailureKind.CORRUPTED,
                    "Encrypted session envelope could not be decoded.",
                    ex,
                )
            }
        }
    }
}

/**
 * Pure Kotlin strict binary codec for [PendingOAuthRecord].
 *
 * Uses length-prefixed UTF-8 framing with magic bytes and strict bounds checks so it runs
 * identically on Android API 24+ and standard JVM unit tests without `org.json`.
 */
object OAuthRecordCodec {
    private val MAGIC = byteArrayOf('O'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte(), 'H'.code.toByte())
    private const val MAX_ENCODED_BYTES = 16 * 1024
    private const val MAX_STRING_BYTES = 4_096

    fun encode(record: PendingOAuthRecord): ByteArray {
        val out = ByteArrayOutputStream(512)
        DataOutputStream(out).use { dos ->
            dos.write(MAGIC)
            dos.writeInt(record.schemaVersion)
            writeString(dos, record.sessionId)
            writeString(dos, record.state)
            writeString(dos, record.codeVerifier)
            writeString(dos, record.clientId)
            writeString(dos, record.redirectUri)
            dos.writeLong(record.createdAtMs)
            dos.writeLong(record.expiresAtMs)
            writeString(dos, record.phase.name)
            writeOptionalString(dos, record.consumedCallbackDigest)
        }
        val bytes = out.toByteArray()
        if (bytes.size > MAX_ENCODED_BYTES) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.IO_FAILURE,
                "Serialized OAuth session record exceeds maximum size.",
            )
        }
        return bytes
    }

    @Throws(OAuthStorageException::class)
    fun decode(bytes: ByteArray): PendingOAuthRecord {
        if (bytes.size < MAGIC.size + 4 || bytes.size > MAX_ENCODED_BYTES) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.CORRUPTED,
                "OAuth session record has invalid size.",
            )
        }
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { dis ->
                val magic = ByteArray(MAGIC.size)
                dis.readFully(magic)
                if (!magic.contentEquals(MAGIC)) {
                    throw OAuthStorageException(
                        OAuthStorageFailureKind.CORRUPTED,
                        "OAuth session record magic header mismatch.",
                    )
                }
                val schemaVersion = dis.readInt()
                if (schemaVersion != PendingOAuthRecord.CURRENT_SCHEMA_VERSION) {
                    throw OAuthStorageException(
                        OAuthStorageFailureKind.CORRUPTED,
                        "Unsupported OAuth session record schema version.",
                    )
                }
                val sessionId = readString(dis)
                val state = readString(dis)
                val codeVerifier = readString(dis)
                val clientId = readString(dis)
                val redirectUri = readString(dis)
                val createdAtMs = dis.readLong()
                val expiresAtMs = dis.readLong()
                val phaseName = readString(dis)
                val phase = try {
                    OAuthPhase.valueOf(phaseName)
                } catch (ex: IllegalArgumentException) {
                    throw OAuthStorageException(
                        OAuthStorageFailureKind.CORRUPTED,
                        "Unknown OAuth session phase in persisted record.",
                        ex,
                    )
                }
                val consumedDigest = readOptionalString(dis)
                if (dis.read() != -1) {
                    throw OAuthStorageException(
                        OAuthStorageFailureKind.CORRUPTED,
                        "OAuth session record has unexpected trailing bytes.",
                    )
                }
                if (sessionId.isBlank() || clientId.isBlank() || redirectUri.isBlank()) {
                    throw OAuthStorageException(
                        OAuthStorageFailureKind.CORRUPTED,
                        "OAuth session record is missing required fields.",
                    )
                }
                return PendingOAuthRecord(
                    schemaVersion = schemaVersion,
                    sessionId = sessionId,
                    state = state,
                    codeVerifier = codeVerifier,
                    clientId = clientId,
                    redirectUri = redirectUri,
                    createdAtMs = createdAtMs,
                    expiresAtMs = expiresAtMs,
                    phase = phase,
                    consumedCallbackDigest = consumedDigest,
                )
            }
        } catch (ex: OAuthStorageException) {
            throw ex
        } catch (ex: EOFException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.CORRUPTED,
                "OAuth session record is truncated.",
                ex,
            )
        } catch (ex: IOException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.CORRUPTED,
                "OAuth session record could not be decoded.",
                ex,
            )
        }
    }

    private fun writeString(dos: DataOutputStream, value: String) {
        val utf8 = value.toByteArray(Charsets.UTF_8)
        if (utf8.size > MAX_STRING_BYTES) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.IO_FAILURE,
                "OAuth session string field exceeds maximum length.",
            )
        }
        dos.writeInt(utf8.size)
        dos.write(utf8)
    }

    private fun writeOptionalString(dos: DataOutputStream, value: String?) {
        if (value == null) {
            dos.writeByte(0)
        } else {
            dos.writeByte(1)
            writeString(dos, value)
        }
    }

    private fun readString(dis: DataInputStream): String {
        val length = dis.readInt()
        if (length < 0 || length > MAX_STRING_BYTES) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.CORRUPTED,
                "OAuth session string field has invalid length.",
            )
        }
        val bytes = ByteArray(length)
        dis.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun readOptionalString(dis: DataInputStream): String? {
        return when (dis.readUnsignedByte()) {
            0 -> null
            1 -> readString(dis)
            else -> throw OAuthStorageException(
                OAuthStorageFailureKind.CORRUPTED,
                "OAuth session optional field flag is invalid.",
            )
        }
    }
}

/**
 * Injectable authenticated encryption provider for [OAuthEncryptedStore].
 */
interface OAuthKeyProvider {
    @Throws(OAuthStorageException::class)
    fun encrypt(plaintext: ByteArray): EncryptedPayload

    @Throws(OAuthStorageException::class)
    fun decrypt(payload: EncryptedPayload): ByteArray

    fun deleteKeyIfExists()
}

/**
 * Android Keystore backed AES-256-GCM provider.
 *
 * Does not require user authentication so pending state remains decryptable immediately
 * after external browser redirect.
 */
class AndroidKeystoreOAuthKeyProvider(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : OAuthKeyProvider {

    override fun encrypt(plaintext: ByteArray): EncryptedPayload {
        return try {
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
                ?: throw OAuthStorageException(
                    OAuthStorageFailureKind.IO_FAILURE,
                    "Android Keystore cipher did not supply an IV.",
                )
            val ciphertext = cipher.doFinal(plaintext)
            EncryptedPayload(
                formatVersion = EncryptedPayload.CURRENT_FORMAT_VERSION,
                iv = iv,
                ciphertext = ciphertext,
            )
        } catch (ex: OAuthStorageException) {
            throw ex
        } catch (ex: KeyPermanentlyInvalidatedException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.KEY_INVALIDATED,
                "OAuth encryption key was permanently invalidated.",
                ex,
            )
        } catch (ex: UnrecoverableKeyException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.KEY_INVALIDATED,
                "OAuth encryption key could not be recovered.",
                ex,
            )
        } catch (ex: InvalidKeyException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.KEY_INVALIDATED,
                "OAuth encryption key is invalid.",
                ex,
            )
        } catch (ex: GeneralSecurityException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.IO_FAILURE,
                "Failed to encrypt OAuth session state.",
                ex,
            )
        }
    }

    override fun decrypt(payload: EncryptedPayload): ByteArray {
        return try {
            val keyStore = loadKeyStore()
            val key = keyStore.getKey(keyAlias, null) as? SecretKey
                ?: throw OAuthStorageException(
                    OAuthStorageFailureKind.KEY_INVALIDATED,
                    "OAuth encryption key is missing from Android Keystore.",
                )
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_BITS, payload.iv)
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            cipher.doFinal(payload.ciphertext)
        } catch (ex: OAuthStorageException) {
            throw ex
        } catch (ex: AEADBadTagException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.CORRUPTED,
                "OAuth session ciphertext failed authentication.",
                ex,
            )
        } catch (ex: KeyPermanentlyInvalidatedException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.KEY_INVALIDATED,
                "OAuth encryption key was permanently invalidated.",
                ex,
            )
        } catch (ex: UnrecoverableKeyException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.KEY_INVALIDATED,
                "OAuth encryption key could not be recovered.",
                ex,
            )
        } catch (ex: InvalidKeyException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.KEY_INVALIDATED,
                "OAuth encryption key is invalid.",
                ex,
            )
        } catch (ex: GeneralSecurityException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.CORRUPTED,
                "Failed to decrypt OAuth session state.",
                ex,
            )
        }
    }

    override fun deleteKeyIfExists() {
        try {
            val keyStore = loadKeyStore()
            if (keyStore.containsAlias(keyAlias)) {
                keyStore.deleteEntry(keyAlias)
            }
        } catch (_: Exception) {
            // Best-effort cleanup only.
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = loadKeyStore()
        val existing = try {
            keyStore.getKey(keyAlias, null) as? SecretKey
        } catch (ex: UnrecoverableKeyException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.KEY_INVALIDATED,
                "OAuth encryption key could not be recovered.",
                ex,
            )
        }
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(AES_KEY_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun loadKeyStore(): KeyStore {
        return KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    }

    companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "io.itch.unofficial.app.oauth.pending_session.v1"
        const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        const val AES_KEY_BITS = 256
        const val GCM_TAG_BITS = 128
    }
}

/**
 * Atomic, AES-GCM encrypted pending OAuth session store backed by `noBackupFilesDir`.
 *
 * - Never writes plaintext `state` or `codeVerifier` to disk.
 * - Uses sibling temp file + `fd.sync()` + POSIX `renameTo` for atomic replacement.
 * - Detects corruption and Keystore invalidation, removes invalid artifacts, and recovers safely.
 */
class OAuthEncryptedStore(
    val storageDir: File,
    private val keyProvider: OAuthKeyProvider,
    val fileName: String = DEFAULT_FILE_NAME,
    private val fileRenamer: (File, File) -> Boolean = { tmp, dst -> tmp.renameTo(dst) },
) : OAuthPendingStore {

    val sessionFile: File
        get() = File(storageDir, fileName)

    val tempFile: File
        get() = File(storageDir, "$fileName.tmp")

    override fun save(record: PendingOAuthRecord) {
        if (!storageDir.exists() && !storageDir.mkdirs()) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.IO_FAILURE,
                "Failed to create OAuth storage directory.",
            )
        }
        val plaintext = OAuthRecordCodec.encode(record)
        val encryptedPayload = try {
            try {
                keyProvider.encrypt(plaintext)
            } catch (ex: OAuthStorageException) {
                if (ex.kind == OAuthStorageFailureKind.KEY_INVALIDATED) {
                    // Self-heal invalidated key when writing a brand-new session.
                    keyProvider.deleteKeyIfExists()
                    keyProvider.encrypt(plaintext)
                } else {
                    throw ex
                }
            }
        } finally {
            plaintext.fill(0)
        }
        val encryptedBytes = encryptedPayload.encodeToBytes()

        val tmp = tempFile
        val dst = sessionFile
        var renamed = false
        try {
            FileOutputStream(tmp, false).use { fos ->
                fos.write(encryptedBytes)
                fos.flush()
                fos.fd.sync()
            }
            if (!fileRenamer(tmp, dst)) {
                throw OAuthStorageException(
                    OAuthStorageFailureKind.IO_FAILURE,
                    "Failed to atomically replace OAuth session file.",
                )
            }
            renamed = true
        } catch (ex: OAuthStorageException) {
            throw ex
        } catch (ex: IOException) {
            throw OAuthStorageException(
                OAuthStorageFailureKind.IO_FAILURE,
                "Failed to write encrypted OAuth session file.",
                ex,
            )
        } finally {
            if (!renamed && tmp.exists()) {
                tmp.delete()
            }
        }
    }

    override fun load(): OAuthStoreLoadResult {
        val dst = sessionFile
        if (!dst.exists()) {
            cleanupTempFile()
            return OAuthStoreLoadResult.Empty
        }

        val fileBytes = try {
            val size = dst.length()
            if (size <= 0L || size > EncryptedPayload.MAX_CIPHERTEXT_BYTES + 64L) {
                clear()
                return OAuthStoreLoadResult.RecoveredCorrupt("Persisted OAuth file has invalid size.")
            }
            dst.readBytes()
        } catch (_: IOException) {
            clear()
            return OAuthStoreLoadResult.RecoveredCorrupt("Persisted OAuth file could not be read.")
        }

        var plaintext: ByteArray? = null
        return try {
            val envelope = EncryptedPayload.decodeFromBytes(fileBytes)
            plaintext = keyProvider.decrypt(envelope)
            val record = OAuthRecordCodec.decode(plaintext)
            cleanupTempFile()
            OAuthStoreLoadResult.Found(record)
        } catch (ex: OAuthStorageException) {
            clear()
            if (ex.kind == OAuthStorageFailureKind.KEY_INVALIDATED) {
                keyProvider.deleteKeyIfExists()
                OAuthStoreLoadResult.RecoveredCorrupt("Persisted OAuth encryption key was invalidated.")
            } else {
                OAuthStoreLoadResult.RecoveredCorrupt(ex.message ?: "Persisted OAuth file is corrupted.")
            }
        } finally {
            plaintext?.fill(0)
        }
    }

    override fun clear() {
        val dst = sessionFile
        if (dst.exists()) {
            dst.delete()
        }
        cleanupTempFile()
    }

    private fun cleanupTempFile() {
        val tmp = tempFile
        if (tmp.exists()) {
            tmp.delete()
        }
    }

    companion object {
        const val SUBDIRECTORY_NAME = "oauth"
        const val DEFAULT_FILE_NAME = "pending_session.enc"

        fun forNoBackupDir(
            context: Context,
            keyAlias: String = AndroidKeystoreOAuthKeyProvider.DEFAULT_KEY_ALIAS,
            fileName: String = DEFAULT_FILE_NAME,
        ): OAuthEncryptedStore {
            val dir = File(context.noBackupFilesDir, SUBDIRECTORY_NAME)
            return OAuthEncryptedStore(
                storageDir = dir,
                keyProvider = AndroidKeystoreOAuthKeyProvider(keyAlias),
                fileName = fileName,
            )
        }
    }
}
