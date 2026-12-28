package io.itch.unofficial.app.downloads

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.itch.unofficial.app.SafDirectoryManager
import io.itch.unofficial.app.SafFileOperations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Phase 3H.2 Android runtime instrumentation tests for [AndroidDownloadManager]:
 * - Verifies app-private POSIX `filesDir/butler/downloads-staging` and `installs` roots
 * - Verifies real StatFs storage probe returns positive values on Android runtime
 * - Verifies orphan `.part` recovery, traversal rejection, and confined file listing
 * - Verifies `sourceKind = "installs"` SHA-256-gated export preserves installed files
 * - Verifies cooperative cancellation does not report COMPLETED
 */
@RunWith(AndroidJUnit4::class)
class AndroidDownloadManagerInstrumentedTest {

    private lateinit var context: Context
    private lateinit var safManager: SafDirectoryManager
    private lateinit var safFileOps: SafFileOperations

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        safManager = SafDirectoryManager(context)
        safFileOps = SafFileOperations(context, safManager)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        SafFileOperations.toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    @Test
    fun storageProbe_createsPosixStagingAndInstallsDirsWithRealStats() {
        val manager = AndroidDownloadManager.createDefault(
            context = context,
            safManager = safManager,
            safFileOps = safFileOps,
            eventSink = {},
        )
        val info = manager.getStorageInfo()
        assertTrue("stagingPath must be absolute POSIX", info.stagingPath.startsWith("/"))
        assertTrue("installsPath must be absolute POSIX", info.installsPath.startsWith("/"))
        assertFalse("stagingPath must never be content URI", info.stagingPath.startsWith("content://"))
        assertFalse("installsPath must never be content URI", info.installsPath.startsWith("content://"))
        assertTrue("stagingDir must exist", File(info.stagingPath).isDirectory)
        assertTrue("installsDir must exist", File(info.installsPath).isDirectory)
        assertTrue("totalBytes must be > 0 on Android StatFs", info.totalBytes > 0L)
        assertTrue("availableBytes must be >= 0 on Android StatFs", info.availableBytes >= 0L)
    }

    @Test
    fun recoverInterruptedDownloads_removesOnlyPartFilesInsideStaging() {
        val stagingRoot = AndroidDownloadManager.stagingDir(context)
        val testDir = File(stagingRoot, "it-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val partFile = File(testDir, "chunk.bin.part").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val keepFile = File(testDir, "complete.zip").apply { writeBytes(byteArrayOf(4, 5, 6)) }

            val manager = AndroidDownloadManager.createDefault(context, safManager, safFileOps) {}
            val report = manager.recoverInterruptedDownloads()
            assertTrue("Expected at least 1 .part file removed", report.removedPartFiles >= 1)
            assertFalse(".part file should be cleaned up", partFile.exists())
            assertTrue("Completed file must be preserved", keepFile.isFile)
        } finally {
            testDir.deleteRecursively()
        }
    }

    @Test
    fun listInstalledFiles_andExportFromInstalls_enforcesConfinementAndPreservesFile() {
        val stagingRoot = AndroidDownloadManager.stagingDir(context)
        val installsRoot = AndroidDownloadManager.installsDir(context)
        val folderName = "it-game-${UUID.randomUUID()}"
        val gameDir = File(installsRoot, folderName).apply { mkdirs() }
        try {
            val payload = "android-runtime-install-payload".repeat(32).toByteArray()
            val expectedSha = sha256Hex(payload)
            val dataFile = File(gameDir, "game.dat").apply { writeBytes(payload) }

            val exporter = object : AndroidDownloadManager.SafExporter {
                override fun exportStream(
                    treeUri: String,
                    destinationName: String,
                    mimeType: String,
                    input: InputStream,
                    bufferSize: Int,
                    expectedSha256: String?,
                    isCancelled: () -> Boolean,
                    onProgress: (bytesCopied: Long) -> Unit,
                ): AndroidDownloadManager.SafExportOutcome {
                    val buf = ByteArray(bufferSize)
                    val digest = MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    while (true) {
                        if (isCancelled()) {
                            return AndroidDownloadManager.SafExportOutcome(
                                ok = false,
                                cancelled = true,
                                bytesCopied = total,
                                partialCleanedUp = true,
                                errorCode = SafFileOperations.CODE_CANCELLED,
                            )
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        digest.update(buf, 0, n)
                        total += n.toLong()
                        onProgress(total)
                    }
                    return AndroidDownloadManager.SafExportOutcome(
                        ok = true,
                        bytesCopied = total,
                        sha256 = SafFileOperations.toHex(digest.digest()),
                        destinationUri = "$treeUri/$destinationName",
                    )
                }
            }

            val manager = AndroidDownloadManager(
                stagingStore = AndroidDownloadManager.AndroidStagingStore(stagingRoot),
                safExporter = exporter,
                storageProbe = object : AndroidDownloadManager.StorageProbe {
                    override fun query(): AndroidDownloadManager.StorageInfo =
                        AndroidDownloadManager.StorageInfo(
                            availableBytes = 100L * 1024L * 1024L,
                            totalBytes = 1024L * 1024L * 1024L,
                            stagingPath = stagingRoot.absolutePath,
                            installsPath = installsRoot.absolutePath,
                        )
                },
                installsStore = AndroidDownloadManager.AndroidStagingStore(installsRoot),
            )

            val listed = manager.listInstalledFiles(folderName)
            assertEquals(1, listed.size)
            assertEquals("$folderName/game.dat", listed[0].relativePath)
            assertEquals(payload.size.toLong(), listed[0].sizeBytes)

            val rejectedTraversal = try {
                manager.listInstalledFiles("../downloads-staging")
                false
            } catch (_: IllegalArgumentException) {
                true
            }
            assertTrue("Path traversal must throw IllegalArgumentException", rejectedTraversal)

            val export = manager.exportStagedFileToSaf(
                AndroidDownloadManager.ExportRequest(
                    downloadId = "it-export-${UUID.randomUUID()}",
                    stagedRelativePath = "$folderName/game.dat",
                    treeUri = "content://example.documents/tree/games",
                    destinationName = "game.dat",
                    expectedSha256 = expectedSha,
                    deleteStagedOnSuccess = true,
                    sourceKind = AndroidDownloadManager.SOURCE_INSTALLS,
                )
            )
            assertEquals(AndroidDownloadManager.DownloadPhase.COMPLETED, export.phase)
            assertEquals(expectedSha, export.sha256)
            assertTrue("Installed file must stay intact after SAF export", dataFile.isFile)
        } finally {
            gameDir.deleteRecursively()
        }
    }

    @Test
    fun exportCancellation_neverReportsCompleted() {
        val stagingRoot = AndroidDownloadManager.stagingDir(context)
        val installsRoot = AndroidDownloadManager.installsDir(context)
        val testDir = File(stagingRoot, "it-cancel-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val payload = ByteArray(16 * 1024) { 7 }
            File(testDir, "big.bin").writeBytes(payload)

            lateinit var manager: AndroidDownloadManager
            val downloadId = "it-cancel-${UUID.randomUUID()}"
            val exporter = object : AndroidDownloadManager.SafExporter {
                override fun exportStream(
                    treeUri: String,
                    destinationName: String,
                    mimeType: String,
                    input: InputStream,
                    bufferSize: Int,
                    expectedSha256: String?,
                    isCancelled: () -> Boolean,
                    onProgress: (bytesCopied: Long) -> Unit,
                ): AndroidDownloadManager.SafExportOutcome {
                    val buf = ByteArray(bufferSize)
                    var total = 0L
                    while (true) {
                        if (isCancelled()) {
                            return AndroidDownloadManager.SafExportOutcome(
                                ok = false,
                                cancelled = true,
                                bytesCopied = total,
                                partialCleanedUp = true,
                                errorCode = SafFileOperations.CODE_CANCELLED,
                            )
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n.toLong()
                        onProgress(total)
                        if (total >= 1024L) {
                            manager.cancelDownload(downloadId)
                        }
                    }
                    return AndroidDownloadManager.SafExportOutcome(
                        ok = true,
                        bytesCopied = total,
                        sha256 = sha256Hex(payload),
                        destinationUri = "$treeUri/$destinationName",
                    )
                }
            }

            manager = AndroidDownloadManager(
                stagingStore = AndroidDownloadManager.AndroidStagingStore(stagingRoot),
                safExporter = exporter,
                storageProbe = object : AndroidDownloadManager.StorageProbe {
                    override fun query(): AndroidDownloadManager.StorageInfo =
                        AndroidDownloadManager.StorageInfo(
                            availableBytes = 100L * 1024L * 1024L,
                            totalBytes = 1024L * 1024L * 1024L,
                            stagingPath = stagingRoot.absolutePath,
                            installsPath = installsRoot.absolutePath,
                        )
                },
                bufferSizeBytes = 1024,
            )

            val result = manager.exportStagedFileToSaf(
                AndroidDownloadManager.ExportRequest(
                    downloadId = downloadId,
                    stagedRelativePath = "${testDir.name}/big.bin",
                    treeUri = "content://example.documents/tree/games",
                    destinationName = "big.bin",
                )
            )
            assertEquals(AndroidDownloadManager.DownloadPhase.CANCELLED, result.phase)
            assertEquals(true, result.partialCleanedUp)
        } finally {
            testDir.deleteRecursively()
        }
    }
}
