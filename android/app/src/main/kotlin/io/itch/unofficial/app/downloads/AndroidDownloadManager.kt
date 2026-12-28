package io.itch.unofficial.app.downloads

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import io.itch.unofficial.app.SafDirectoryManager
import io.itch.unofficial.app.SafFileOperations
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phase 3H Android download foundation: two-stage POSIX staging -> verified SAF export.
 *
 * Why two stages?
 * `libbutler.so` is a Go/POSIX binary and cannot accept Android `content://` SAF tree URIs
 * as filesystem paths. Butler therefore stages/downloads into app-private POSIX storage
 * (`filesDir/butler/downloads-staging/`, excluded from Android backup & device transfer),
 * and this manager streams verified artifacts out to user-selected SAF directories using
 * bounded memory (64 KiB chunks), SHA-256 verification, strict overwrite protection,
 * cooperative cancellation, and automatic partial-file cleanup.
 *
 * Zero OAuth tokens, cookies, or credentials are accepted, stored, or logged here.
 */
class AndroidDownloadManager(
    private val stagingStore: StagingStore,
    private val safExporter: SafExporter,
    private val storageProbe: StorageProbe,
    private val eventSink: EventSink = EventSink { },
    private val clock: () -> Long = System::currentTimeMillis,
    private val bufferSizeBytes: Int = DEFAULT_BUFFER_BYTES,
    private val progressEmitIntervalMs: Long = DEFAULT_PROGRESS_EMIT_INTERVAL_MS,
    private val installsStore: StagingStore? = null,
) {

    init {
        require(bufferSizeBytes in MIN_BUFFER_BYTES..MAX_BUFFER_BYTES) {
            "bufferSizeBytes must be between $MIN_BUFFER_BYTES and $MAX_BUFFER_BYTES"
        }
    }

    enum class DownloadPhase(val wireValue: String) {
        PREPARING("preparing"),
        STAGING("staging"),
        VERIFYING("verifying"),
        EXPORTING("exporting"),
        COMPLETED("completed"),
        CANCELLED("cancelled"),
        FAILED("failed");

        fun isTerminal(): Boolean = this == COMPLETED || this == CANCELLED || this == FAILED
    }

    data class StorageInfo(
        val availableBytes: Long,
        val totalBytes: Long,
        val stagingPath: String,
        val installsPath: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("availableBytes", availableBytes)
            .put("totalBytes", totalBytes)
            .put("stagingPath", stagingPath)
            .put("installsPath", installsPath)
    }

    data class InstalledFileEntry(
        val relativePath: String,
        val sizeBytes: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("relativePath", relativePath)
            .put("sizeBytes", sizeBytes)
    }

    data class DownloadSnapshot(
        val downloadId: String,
        val displayName: String,
        val phase: DownloadPhase,
        val bytesTransferred: Long = 0L,
        val totalBytes: Long = 0L,
        val progress: Double = 0.0,
        val bps: Double = 0.0,
        val sha256: String? = null,
        val destinationUri: String? = null,
        val partialCleanedUp: Boolean? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null,
        val updatedAtMs: Long = 0L,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("downloadId", downloadId)
            .put("displayName", displayName)
            .put("phase", phase.wireValue)
            .put("bytesTransferred", bytesTransferred)
            .put("totalBytes", totalBytes)
            .put("progress", progress)
            .put("bps", bps)
            .put("sha256", sha256 ?: JSONObject.NULL)
            .put("destinationUri", destinationUri ?: JSONObject.NULL)
            .put("partialCleanedUp", partialCleanedUp ?: JSONObject.NULL)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("errorMessage", errorMessage ?: JSONObject.NULL)
            .put("updatedAtMs", updatedAtMs)
    }

    data class ExportRequest(
        val downloadId: String,
        val stagedRelativePath: String,
        val treeUri: String,
        val destinationName: String,
        val mimeType: String = "application/octet-stream",
        val expectedSha256: String? = null,
        val deleteStagedOnSuccess: Boolean = false,
        val sourceKind: String = SOURCE_STAGING,
    )

    data class RecoveryReport(
        val removedPartFiles: Int,
        val failedRemovals: Int,
    )

    interface StagingStore {
        val rootPath: String
        fun resolveStagedFile(relativePath: String): StagedFileHandle?
        fun cleanupOrphanedPartFiles(): RecoveryReport
        fun deleteStagedFile(relativePath: String): Boolean
        fun listFiles(relativeSubdir: String = "", maxEntries: Int = MAX_LISTED_FILES): List<InstalledFileEntry> =
            emptyList()
    }

    data class StagedFileHandle(
        val relativePath: String,
        val sizeBytes: Long,
        val openInputStream: () -> InputStream,
    )

    interface SafExporter {
        fun exportStream(
            treeUri: String,
            destinationName: String,
            mimeType: String,
            input: InputStream,
            bufferSize: Int,
            expectedSha256: String?,
            isCancelled: () -> Boolean,
            onProgress: (bytesCopied: Long) -> Unit,
        ): SafExportOutcome
    }

    data class SafExportOutcome(
        val ok: Boolean,
        val cancelled: Boolean = false,
        val bytesCopied: Long = 0L,
        val sha256: String? = null,
        val destinationUri: String? = null,
        val partialCleanedUp: Boolean? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    )

    interface StorageProbe {
        fun query(): StorageInfo
    }

    fun interface EventSink {
        fun onProgress(snapshot: DownloadSnapshot)
    }

    private data class ActiveEntry(
        val cancelFlag: AtomicBoolean,
        @Volatile var snapshot: DownloadSnapshot,
    )

    private val entries = ConcurrentHashMap<String, ActiveEntry>()

    fun listDownloads(): List<DownloadSnapshot> =
        entries.values.map { it.snapshot }.sortedByDescending { it.updatedAtMs }

    fun listDownloadsJson(): JSONArray {
        val arr = JSONArray()
        listDownloads().forEach { arr.put(it.toJson()) }
        return arr
    }

    fun getStorageInfo(): StorageInfo = storageProbe.query()

    fun listInstalledFiles(relativeSubdir: String = ""): List<InstalledFileEntry> {
        val trimmed = relativeSubdir.trim().trim('/')
        if (trimmed.isNotEmpty() && !isSafeRelativePath(trimmed)) {
            throw IllegalArgumentException("Subdirectory path must stay inside app-private installs directory.")
        }
        return installsStore?.listFiles(trimmed, MAX_LISTED_FILES) ?: emptyList()
    }

    fun listInstalledFilesJson(relativeSubdir: String = ""): JSONArray {
        val arr = JSONArray()
        listInstalledFiles(relativeSubdir).forEach { arr.put(it.toJson()) }
        return arr
    }

    fun recoverInterruptedDownloads(): RecoveryReport {
        return try {
            stagingStore.cleanupOrphanedPartFiles()
        } catch (ex: Exception) {
            Log.w(TAG, "Failed recovering orphaned staging files: ${ex.javaClass.simpleName}")
            RecoveryReport(removedPartFiles = 0, failedRemovals = 1)
        }
    }

    fun cancelDownload(downloadId: String): Boolean {
        val trimmed = validateDownloadId(downloadId) ?: return false
        val entry = entries[trimmed] ?: return false
        if (entry.snapshot.phase.isTerminal()) {
            return false
        }
        entry.cancelFlag.set(true)
        return true
    }

    fun cancelAllForLogout(): Int {
        var count = 0
        for (entry in entries.values) {
            if (!entry.snapshot.phase.isTerminal()) {
                entry.cancelFlag.set(true)
                count++
            }
        }
        return count
    }

    fun clearFinished(): Int {
        val toRemove = entries.entries
            .filter { it.value.snapshot.phase.isTerminal() }
            .map { it.key }
        var removed = 0
        for (key in toRemove) {
            if (entries.remove(key) != null) {
                removed++
            }
        }
        return removed
    }

    /**
     * Verifies and streams a staged file inside `downloads-staging/` to a user-selected
     * SAF directory. Never loads the full file into memory, never overwrites existing SAF
     * files, and never emits [DownloadPhase.COMPLETED] until SHA-256 verification succeeds.
     */
    fun exportStagedFileToSaf(request: ExportRequest): DownloadSnapshot {
        val downloadId = validateDownloadId(request.downloadId)
            ?: return terminalError(
                downloadId = request.downloadId.take(64),
                displayName = request.destinationName.take(128),
                errorCode = CODE_INVALID_ARGUMENT,
                errorMessage = "Invalid download identifier.",
            )

        val validName = SafFileOperations.validateDisplayName(request.destinationName)
            ?: return terminalError(
                downloadId = downloadId,
                displayName = request.destinationName.take(128),
                errorCode = SafFileOperations.CODE_INVALID_NAME,
                errorMessage = "Invalid destination file name.",
            )

        val normalizedExpectedSha = request.expectedSha256
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.lowercase(Locale.ROOT)
        if (normalizedExpectedSha != null && !SHA256_HEX_REGEX.matches(normalizedExpectedSha)) {
            return terminalError(
                downloadId = downloadId,
                displayName = validName,
                errorCode = CODE_INVALID_ARGUMENT,
                errorMessage = "Expected SHA-256 digest must be a 64-character hex string.",
            )
        }

        val sourceKind = request.sourceKind.trim().ifEmpty { SOURCE_STAGING }
        if (sourceKind != SOURCE_STAGING && sourceKind != SOURCE_INSTALLS) {
            return terminalError(
                downloadId = downloadId,
                displayName = validName,
                errorCode = CODE_INVALID_ARGUMENT,
                errorMessage = "Unsupported export source kind.",
            )
        }

        if (!isSafeRelativePath(request.stagedRelativePath)) {
            return terminalError(
                downloadId = downloadId,
                displayName = validName,
                errorCode = CODE_INVALID_PATH,
                errorMessage = "Source path must stay inside app-private Butler storage.",
            )
        }

        val sourceStore = if (sourceKind == SOURCE_INSTALLS) installsStore else stagingStore

        val cancelFlag = AtomicBoolean(false)
        val initial = DownloadSnapshot(
            downloadId = downloadId,
            displayName = validName,
            phase = DownloadPhase.PREPARING,
            updatedAtMs = clock(),
        )
        val entry = ActiveEntry(cancelFlag = cancelFlag, snapshot = initial)
        val existing = entries.putIfAbsent(downloadId, entry)
        if (existing != null) {
            if (!existing.snapshot.phase.isTerminal()) {
                return terminalError(
                    downloadId = downloadId,
                    displayName = validName,
                    errorCode = CODE_ALREADY_ACTIVE,
                    errorMessage = "A download with this ID is already active.",
                )
            }
            entries[downloadId] = entry
        }
        publish(entry, initial)

        if (sourceStore == null) {
            return fail(
                entry = entry,
                errorCode = CODE_STAGED_FILE_MISSING,
                errorMessage = "Requested app-private storage root is not configured.",
            )
        }

        val staged = try {
            sourceStore.resolveStagedFile(request.stagedRelativePath)
        } catch (ex: Exception) {
            return fail(
                entry = entry,
                errorCode = CODE_INVALID_PATH,
                errorMessage = ex.message ?: "Could not access source file.",
            )
        } ?: return fail(
            entry = entry,
            errorCode = CODE_STAGED_FILE_MISSING,
            errorMessage = "Source download file was not found.",
        )

        if (cancelFlag.get()) {
            return cancel(entry, partialCleanedUp = true)
        }

        val totalBytes = staged.sizeBytes.coerceAtLeast(0L)
        val storage = storageProbe.query()
        if (storage.availableBytes > 0L && totalBytes > 0L) {
            val required = totalBytes + MIN_FREE_HEADROOM_BYTES
            if (storage.availableBytes < required) {
                return fail(
                    entry = entry,
                    totalBytes = totalBytes,
                    errorCode = CODE_INSUFFICIENT_STORAGE,
                    errorMessage = "Insufficient free storage to export this download.",
                )
            }
        }

        // Pre-verify staged file SHA-256 BEFORE exporting when expectedSha256 is supplied,
        // ensuring corrupt staged data is never copied into user-selected SAF folders.
        if (normalizedExpectedSha != null) {
            publish(
                entry,
                entry.snapshot.copy(
                    phase = DownloadPhase.VERIFYING,
                    bytesTransferred = 0L,
                    totalBytes = totalBytes,
                    progress = 0.0,
                    bps = 0.0,
                    updatedAtMs = clock(),
                ),
            )
            val preCheck = verifyStreamSha256(
                handle = staged,
                expectedSha256 = normalizedExpectedSha,
                isCancelled = cancelFlag::get,
            )
            if (preCheck.cancelled) {
                return cancel(entry, totalBytes = totalBytes, partialCleanedUp = true)
            }
            if (!preCheck.ok) {
                return fail(
                    entry = entry,
                    totalBytes = totalBytes,
                    errorCode = preCheck.errorCode ?: CODE_VERIFICATION_FAILED,
                    errorMessage = preCheck.errorMessage ?: "Downloaded file failed SHA-256 verification.",
                )
            }
        }

        val startMs = clock()
        var lastEmitMs = 0L
        publish(
            entry,
            entry.snapshot.copy(
                phase = DownloadPhase.EXPORTING,
                bytesTransferred = 0L,
                totalBytes = totalBytes,
                progress = 0.0,
                bps = 0.0,
                updatedAtMs = startMs,
            ),
        )

        val outcome = try {
            staged.openInputStream().use { inputStream ->
                safExporter.exportStream(
                    treeUri = request.treeUri,
                    destinationName = validName,
                    mimeType = request.mimeType.trim().ifEmpty { "application/octet-stream" },
                    input = inputStream,
                    bufferSize = bufferSizeBytes,
                    expectedSha256 = normalizedExpectedSha,
                    isCancelled = cancelFlag::get,
                    onProgress = { copied ->
                        val now = clock()
                        if (now - lastEmitMs >= progressEmitIntervalMs || (totalBytes > 0L && copied >= totalBytes)) {
                            lastEmitMs = now
                            val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                            val bps = copied.toDouble() / elapsedSec
                            val fraction = if (totalBytes > 0L) {
                                (copied.toDouble() / totalBytes.toDouble()).coerceIn(0.0, 0.99)
                            } else {
                                0.0
                            }
                            publish(
                                entry,
                                entry.snapshot.copy(
                                    phase = DownloadPhase.EXPORTING,
                                    bytesTransferred = copied,
                                    totalBytes = totalBytes,
                                    progress = fraction,
                                    bps = bps,
                                    updatedAtMs = now,
                                ),
                            )
                        }
                    },
                )
            }
        } catch (ex: IOException) {
            val code = classifyIoErrorCode(ex.message)
            return fail(
                entry = entry,
                totalBytes = totalBytes,
                errorCode = code,
                errorMessage = if (code == CODE_INSUFFICIENT_STORAGE) {
                    "Insufficient storage while exporting download."
                } else {
                    ex.message ?: "I/O error while exporting download."
                },
            )
        } catch (ex: SecurityException) {
            return fail(
                entry = entry,
                totalBytes = totalBytes,
                errorCode = SafFileOperations.CODE_PERMISSION_DENIED,
                errorMessage = ex.message ?: "SAF directory permission was revoked.",
            )
        } catch (ex: Exception) {
            return fail(
                entry = entry,
                totalBytes = totalBytes,
                errorCode = SafFileOperations.CODE_PROVIDER_ERROR,
                errorMessage = ex.message ?: "Unexpected error while exporting download.",
            )
        }

        if (outcome.cancelled) {
            return cancel(
                entry = entry,
                bytesTransferred = outcome.bytesCopied,
                totalBytes = totalBytes,
                partialCleanedUp = outcome.partialCleanedUp,
            )
        }

        if (!outcome.ok) {
            val rawCode = outcome.errorCode ?: SafFileOperations.CODE_IO_ERROR
            val code = if (rawCode == SafFileOperations.CODE_IO_ERROR && isOutOfSpaceMessage(outcome.errorMessage)) {
                CODE_INSUFFICIENT_STORAGE
            } else {
                rawCode
            }
            return fail(
                entry = entry,
                bytesTransferred = outcome.bytesCopied,
                totalBytes = totalBytes,
                partialCleanedUp = outcome.partialCleanedUp,
                errorCode = code,
                errorMessage = outcome.errorMessage ?: "Download export failed.",
            )
        }

        // Strict completion gate: never report COMPLETED without a computed SHA-256
        // and exact match when expectedSha256 was provided.
        val computedSha = outcome.sha256?.lowercase(Locale.ROOT)
        if (computedSha.isNullOrBlank()) {
            return fail(
                entry = entry,
                bytesTransferred = outcome.bytesCopied,
                totalBytes = totalBytes,
                partialCleanedUp = outcome.partialCleanedUp,
                errorCode = CODE_VERIFICATION_FAILED,
                errorMessage = "Export completed without a verification digest.",
            )
        }
        if (normalizedExpectedSha != null && computedSha != normalizedExpectedSha) {
            return fail(
                entry = entry,
                bytesTransferred = outcome.bytesCopied,
                totalBytes = totalBytes,
                partialCleanedUp = outcome.partialCleanedUp,
                errorCode = CODE_VERIFICATION_FAILED,
                errorMessage = "Exported file SHA-256 digest did not match expected value.",
            )
        }

        if (request.deleteStagedOnSuccess && sourceKind == SOURCE_STAGING) {
            try {
                stagingStore.deleteStagedFile(request.stagedRelativePath)
            } catch (_: Exception) {
                // Non-fatal: SAF copy is already verified and complete.
            }
        }

        val now = clock()
        val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
        val completed = DownloadSnapshot(
            downloadId = downloadId,
            displayName = validName,
            phase = DownloadPhase.COMPLETED,
            bytesTransferred = outcome.bytesCopied,
            totalBytes = maxOf(totalBytes, outcome.bytesCopied),
            progress = 1.0,
            bps = outcome.bytesCopied.toDouble() / elapsedSec,
            sha256 = computedSha,
            destinationUri = outcome.destinationUri,
            updatedAtMs = now,
        )
        publish(entry, completed)
        return completed
    }

    private data class PreCheckResult(
        val ok: Boolean,
        val cancelled: Boolean = false,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    )

    private fun verifyStreamSha256(
        handle: StagedFileHandle,
        expectedSha256: String,
        isCancelled: () -> Boolean,
    ): PreCheckResult {
        return try {
            handle.openInputStream().use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(bufferSizeBytes)
                while (true) {
                    if (isCancelled()) {
                        return PreCheckResult(ok = false, cancelled = true)
                    }
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    digest.update(buf, 0, n)
                }
                val actual = SafFileOperations.toHex(digest.digest())
                if (actual.equals(expectedSha256, ignoreCase = true)) {
                    PreCheckResult(ok = true)
                } else {
                    PreCheckResult(
                        ok = false,
                        errorCode = CODE_VERIFICATION_FAILED,
                        errorMessage = "Staged download file failed SHA-256 verification.",
                    )
                }
            }
        } catch (ex: IOException) {
            PreCheckResult(
                ok = false,
                errorCode = classifyIoErrorCode(ex.message),
                errorMessage = ex.message ?: "I/O error verifying staged file.",
            )
        } catch (ex: Exception) {
            PreCheckResult(
                ok = false,
                errorCode = CODE_VERIFICATION_FAILED,
                errorMessage = ex.message ?: "Failed verifying staged file integrity.",
            )
        }
    }

    private fun publish(entry: ActiveEntry, snapshot: DownloadSnapshot) {
        entry.snapshot = snapshot
        try {
            eventSink.onProgress(snapshot)
        } catch (_: Throwable) {
            // Never let UI listener errors corrupt download state.
        }
    }

    private fun fail(
        entry: ActiveEntry,
        bytesTransferred: Long = entry.snapshot.bytesTransferred,
        totalBytes: Long = entry.snapshot.totalBytes,
        partialCleanedUp: Boolean? = null,
        errorCode: String,
        errorMessage: String,
    ): DownloadSnapshot {
        val snapshot = entry.snapshot.copy(
            phase = DownloadPhase.FAILED,
            bytesTransferred = bytesTransferred,
            totalBytes = totalBytes,
            bps = 0.0,
            partialCleanedUp = partialCleanedUp,
            errorCode = errorCode,
            errorMessage = errorMessage,
            updatedAtMs = clock(),
        )
        publish(entry, snapshot)
        return snapshot
    }

    private fun cancel(
        entry: ActiveEntry,
        bytesTransferred: Long = entry.snapshot.bytesTransferred,
        totalBytes: Long = entry.snapshot.totalBytes,
        partialCleanedUp: Boolean? = null,
    ): DownloadSnapshot {
        val snapshot = entry.snapshot.copy(
            phase = DownloadPhase.CANCELLED,
            bytesTransferred = bytesTransferred,
            totalBytes = totalBytes,
            bps = 0.0,
            partialCleanedUp = partialCleanedUp,
            errorCode = SafFileOperations.CODE_CANCELLED,
            errorMessage = "Download was cancelled.",
            updatedAtMs = clock(),
        )
        publish(entry, snapshot)
        return snapshot
    }

    private fun terminalError(
        downloadId: String,
        displayName: String,
        errorCode: String,
        errorMessage: String,
    ): DownloadSnapshot = DownloadSnapshot(
        downloadId = downloadId,
        displayName = displayName,
        phase = DownloadPhase.FAILED,
        errorCode = errorCode,
        errorMessage = errorMessage,
        updatedAtMs = clock(),
    )

    companion object {
        private const val TAG = "AndroidDownloadManager"

        const val DEFAULT_BUFFER_BYTES = 64 * 1024
        const val MIN_BUFFER_BYTES = 1024
        const val MAX_BUFFER_BYTES = 1024 * 1024
        const val DEFAULT_PROGRESS_EMIT_INTERVAL_MS = 120L
        const val MIN_FREE_HEADROOM_BYTES = 1024L * 1024L // 1 MiB safety buffer
        const val MAX_DOWNLOAD_ID_LENGTH = 128
        const val MAX_LISTED_FILES = 200

        const val SOURCE_STAGING = "staging"
        const val SOURCE_INSTALLS = "installs"

        const val CODE_INVALID_ARGUMENT = "INVALID_ARGUMENT"
        const val CODE_INVALID_PATH = "INVALID_PATH"
        const val CODE_ALREADY_ACTIVE = "DOWNLOAD_ALREADY_ACTIVE"
        const val CODE_STAGED_FILE_MISSING = "STAGED_FILE_MISSING"
        const val CODE_INSUFFICIENT_STORAGE = "INSUFFICIENT_STORAGE"
        const val CODE_VERIFICATION_FAILED = "VERIFICATION_FAILED"

        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

        fun stagingDir(context: Context): File =
            File(File(context.applicationContext.filesDir, "butler"), "downloads-staging")
                .apply { mkdirs() }

        fun installsDir(context: Context): File =
            File(File(context.applicationContext.filesDir, "butler"), "installs")
                .apply { mkdirs() }

        fun validateDownloadId(rawId: String?): String? {
            if (rawId == null) return null
            if (rawId.any { it.code < 0x20 || it.code == 0x7F }) return null
            val trimmed = rawId.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_DOWNLOAD_ID_LENGTH) return null
            if (trimmed.contains('/') || trimmed.contains('\\')) return null
            return trimmed
        }

        fun isSafeRelativePath(rawPath: String?): Boolean {
            if (rawPath.isNullOrBlank()) return false
            if (rawPath.any { it.code < 0x20 || it.code == 0x7F }) return false
            if (rawPath.startsWith("/") || rawPath.startsWith("\\") || rawPath.contains('\\')) return false
            if (rawPath.contains(':')) return false
            val segments = rawPath.split('/')
            return segments.all { it.isNotEmpty() && it != "." && it != ".." }
        }

        internal fun isOutOfSpaceMessage(message: String?): Boolean {
            if (message.isNullOrBlank()) return false
            val lower = message.lowercase(Locale.ROOT)
            return lower.contains("enospc") ||
                lower.contains("no space left") ||
                lower.contains("disk full") ||
                lower.contains("storage full")
        }

        internal fun classifyIoErrorCode(message: String?): String =
            if (isOutOfSpaceMessage(message)) CODE_INSUFFICIENT_STORAGE else SafFileOperations.CODE_IO_ERROR

        fun createDefault(
            context: Context,
            safManager: SafDirectoryManager,
            safFileOps: SafFileOperations,
            eventSink: EventSink,
        ): AndroidDownloadManager {
            val appContext = context.applicationContext
            val stagingRoot = stagingDir(appContext)
            val installsRoot = installsDir(appContext)
            return AndroidDownloadManager(
                stagingStore = AndroidStagingStore(stagingRoot),
                safExporter = AndroidSafExporter(appContext, safManager, safFileOps),
                storageProbe = AndroidStorageProbe(stagingRoot, installsRoot),
                eventSink = eventSink,
                installsStore = AndroidStagingStore(installsRoot),
            )
        }
    }

    /**
     * App-private POSIX staging directory confinement (`filesDir/butler/downloads-staging/`).
     * Rejects path traversal, symlinks, and any canonical path escaping `rootDir`.
     */
    class AndroidStagingStore(private val rootDir: File) : StagingStore {
        override val rootPath: String
            get() = rootDir.canonicalPath

        private fun isSymlink(file: File): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Files.isSymbolicLink(file.toPath())
            } else {
                val parentCanonical = file.parentFile?.canonicalFile
                file.canonicalFile.parentFile != parentCanonical
            }
        }

        private fun resolveConfined(relativePath: String): File? {
            if (!isSafeRelativePath(relativePath)) {
                return null
            }
            val rootCanonical = rootDir.canonicalFile
            val candidate = File(rootCanonical, relativePath)
            if (candidate.exists() && isSymlink(candidate)) {
                return null
            }
            val canonical = candidate.canonicalFile
            val prefix = rootCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
            if (!canonical.path.startsWith(prefix)) {
                return null
            }
            return canonical
        }

        override fun resolveStagedFile(relativePath: String): StagedFileHandle? {
            val file = resolveConfined(relativePath) ?: return null
            if (!file.isFile || !file.canRead()) {
                return null
            }
            return StagedFileHandle(
                relativePath = relativePath,
                sizeBytes = file.length().coerceAtLeast(0L),
                openInputStream = { FileInputStream(file) },
            )
        }

        override fun deleteStagedFile(relativePath: String): Boolean {
            val file = resolveConfined(relativePath) ?: return false
            if (!file.isFile) return false
            return file.delete()
        }

        override fun cleanupOrphanedPartFiles(): RecoveryReport {
            if (!rootDir.exists()) {
                return RecoveryReport(removedPartFiles = 0, failedRemovals = 0)
            }
            val rootCanonical = rootDir.canonicalFile
            val prefix = rootCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
            var removed = 0
            var failed = 0
            val stack = ArrayDeque<File>()
            stack.add(rootCanonical)
            while (stack.isNotEmpty()) {
                val dir = stack.removeFirst()
                val children = dir.listFiles() ?: continue
                for (child in children) {
                    if (isSymlink(child)) continue
                    val canonical = try {
                        child.canonicalFile
                    } catch (_: IOException) {
                        continue
                    }
                    if (!canonical.path.startsWith(prefix)) continue
                    if (canonical.isDirectory) {
                        stack.add(canonical)
                    } else if (canonical.isFile && canonical.name.endsWith(".part")) {
                        if (canonical.delete()) removed++ else failed++
                    }
                }
            }
            return RecoveryReport(removedPartFiles = removed, failedRemovals = failed)
        }
        override fun listFiles(relativeSubdir: String, maxEntries: Int): List<InstalledFileEntry> {
            if (!rootDir.exists() || maxEntries <= 0) {
                return emptyList()
            }
            val rootCanonical = rootDir.canonicalFile
            val prefix = rootCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
            val startDir = if (relativeSubdir.isBlank()) {
                rootCanonical
            } else {
                val resolved = resolveConfined(relativeSubdir) ?: return emptyList()
                if (!resolved.isDirectory) return emptyList()
                resolved
            }
            val results = mutableListOf<InstalledFileEntry>()
            val stack = ArrayDeque<File>()
            stack.add(startDir)
            while (stack.isNotEmpty() && results.size < maxEntries) {
                val dir = stack.removeFirst()
                val children = dir.listFiles() ?: continue
                for (child in children) {
                    if (results.size >= maxEntries) break
                    if (isSymlink(child)) continue
                    val canonical = try {
                        child.canonicalFile
                    } catch (_: IOException) {
                        continue
                    }
                    if (!canonical.path.startsWith(prefix)) continue
                    if (canonical.isDirectory) {
                        stack.add(canonical)
                    } else if (canonical.isFile && canonical.canRead()) {
                        val rel = canonical.path.removePrefix(prefix).replace(File.separatorChar, '/')
                        if (isSafeRelativePath(rel)) {
                            results.add(
                                InstalledFileEntry(
                                    relativePath = rel,
                                    sizeBytes = canonical.length().coerceAtLeast(0L),
                                )
                            )
                        }
                    }
                }
            }
            return results.sortedBy { it.relativePath }
        }
    }

    private class AndroidStorageProbe(
        private val stagingDir: File,
        private val installsDir: File,
    ) : StorageProbe {
        override fun query(): StorageInfo {
            return try {
                stagingDir.mkdirs()
                installsDir.mkdirs()
                val stat = StatFs(stagingDir.absolutePath)
                StorageInfo(
                    availableBytes = stat.availableBytes.coerceAtLeast(0L),
                    totalBytes = stat.totalBytes.coerceAtLeast(0L),
                    stagingPath = stagingDir.absolutePath,
                    installsPath = installsDir.absolutePath,
                )
            } catch (_: Exception) {
                StorageInfo(
                    availableBytes = 0L,
                    totalBytes = 0L,
                    stagingPath = stagingDir.absolutePath,
                    installsPath = installsDir.absolutePath,
                )
            }
        }
    }

    private class AndroidSafExporter(
        private val appContext: Context,
        private val safManager: SafDirectoryManager,
        private val safFileOps: SafFileOperations,
    ) : SafExporter {
        override fun exportStream(
            treeUri: String,
            destinationName: String,
            mimeType: String,
            input: InputStream,
            bufferSize: Int,
            expectedSha256: String?,
            isCancelled: () -> Boolean,
            onProgress: (bytesCopied: Long) -> Unit,
        ): SafExportOutcome {
            val validation = safManager.validateDirectory(treeUri)
            if (!validation.valid || !validation.hasPersistedWrite || !validation.canWrite) {
                return SafExportOutcome(
                    ok = false,
                    errorCode = validation.errorCode ?: SafFileOperations.CODE_PERMISSION_DENIED,
                    errorMessage = validation.errorMessage ?: "Selected SAF directory is not writable.",
                )
            }
            val parsedTree = SafDirectoryManager.validateContentUriString(validation.uri)
                ?: return SafExportOutcome(
                    ok = false,
                    errorCode = SafFileOperations.CODE_INVALID_URI,
                    errorMessage = "Validated SAF tree URI could not be parsed.",
                )

            val created = safFileOps.createFile(validation.uri, destinationName, mimeType)
            if (!created.ok || created.file == null) {
                return SafExportOutcome(
                    ok = false,
                    errorCode = created.errorCode ?: SafFileOperations.CODE_PROVIDER_ERROR,
                    errorMessage = created.errorMessage ?: "Could not create destination file in SAF directory.",
                )
            }

            val destUri = Uri.parse(created.file.uri)
            val cleanupNewDest: () -> Boolean = cleanup@{
                if (safFileOps.verifyChildDocumentInTree(parsedTree, destUri.toString()) == null) {
                    return@cleanup false
                }
                try {
                    DocumentFile.fromSingleUri(appContext, destUri)?.delete() == true
                } catch (_: Exception) {
                    false
                }
            }

            val outStream = try {
                appContext.contentResolver.openOutputStream(destUri, "wt")
                    ?: appContext.contentResolver.openOutputStream(destUri, "w")
            } catch (ex: SecurityException) {
                val cleaned = cleanupNewDest()
                return SafExportOutcome(
                    ok = false,
                    partialCleanedUp = cleaned,
                    errorCode = SafFileOperations.CODE_PERMISSION_DENIED,
                    errorMessage = ex.message ?: "Permission revoked opening destination file.",
                )
            } catch (ex: Exception) {
                val cleaned = cleanupNewDest()
                return SafExportOutcome(
                    ok = false,
                    partialCleanedUp = cleaned,
                    errorCode = SafFileOperations.CODE_IO_ERROR,
                    errorMessage = ex.message ?: "Failed opening destination output stream.",
                )
            } ?: run {
                val cleaned = cleanupNewDest()
                return SafExportOutcome(
                    ok = false,
                    partialCleanedUp = cleaned,
                    errorCode = SafFileOperations.CODE_IO_ERROR,
                    errorMessage = "Document provider returned null OutputStream.",
                )
            }

            val buffer = ByteArray(bufferSize)
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            return try {
                outStream.use { stream ->
                    while (true) {
                        if (isCancelled()) {
                            val cleaned = cleanupNewDest()
                            return@use SafExportOutcome(
                                ok = false,
                                cancelled = true,
                                bytesCopied = totalBytes,
                                partialCleanedUp = cleaned,
                                errorCode = SafFileOperations.CODE_CANCELLED,
                                errorMessage = "Download export cancelled.",
                            )
                        }
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        stream.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        totalBytes += read.toLong()
                        onProgress(totalBytes)
                    }
                    stream.flush()
                    val sha = SafFileOperations.toHex(digest.digest())
                    if (expectedSha256 != null && !expectedSha256.equals(sha, ignoreCase = true)) {
                        val cleaned = cleanupNewDest()
                        return@use SafExportOutcome(
                            ok = false,
                            bytesCopied = totalBytes,
                            sha256 = sha,
                            partialCleanedUp = cleaned,
                            errorCode = CODE_VERIFICATION_FAILED,
                            errorMessage = "Exported file SHA-256 digest did not match expected value.",
                        )
                    }
                    SafExportOutcome(
                        ok = true,
                        bytesCopied = totalBytes,
                        sha256 = sha,
                        destinationUri = destUri.toString(),
                    )
                }
            } catch (ex: SecurityException) {
                val cleaned = cleanupNewDest()
                SafExportOutcome(
                    ok = false,
                    bytesCopied = totalBytes,
                    partialCleanedUp = cleaned,
                    errorCode = SafFileOperations.CODE_PERMISSION_DENIED,
                    errorMessage = ex.message ?: "SAF permission revoked during export.",
                )
            } catch (ex: IOException) {
                val cleaned = cleanupNewDest()
                val code = classifyIoErrorCode(ex.message)
                SafExportOutcome(
                    ok = false,
                    bytesCopied = totalBytes,
                    partialCleanedUp = cleaned,
                    errorCode = code,
                    errorMessage = if (code == CODE_INSUFFICIENT_STORAGE) {
                        "Insufficient storage while writing to SAF directory."
                    } else {
                        ex.message ?: "I/O error writing to SAF directory."
                    },
                )
            } catch (ex: Exception) {
                val cleaned = cleanupNewDest()
                SafExportOutcome(
                    ok = false,
                    bytesCopied = totalBytes,
                    partialCleanedUp = cleaned,
                    errorCode = SafFileOperations.CODE_PROVIDER_ERROR,
                    errorMessage = ex.message ?: "Unexpected error writing to SAF directory.",
                )
            }
        }
    }
}
