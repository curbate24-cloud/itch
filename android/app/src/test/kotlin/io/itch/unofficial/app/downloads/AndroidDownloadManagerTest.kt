package io.itch.unofficial.app.downloads

import io.itch.unofficial.app.SafFileOperations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * JVM unit tests for Phase 3H [AndroidDownloadManager]:
 * - Verified bounded-memory streaming export to SAF with real progress
 * - SHA-256 pre-verification and completion gate (never COMPLETED on mismatch/missing digest)
 * - Cooperative cancellation & partial cleanup reporting
 * - Orphaned `.part` interruption recovery
 * - Storage exhaustion pre-check & mid-stream ENOSPC classification
 * - SAF permission loss & overwrite protection
 * - Path traversal / invalid ID rejection and staging confinement
 * - Logout bulk cancellation & terminal-entry cleanup
 */
class AndroidDownloadManagerTest {

    private fun sha256Hex(bytes: ByteArray): String =
        SafFileOperations.toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private class InMemoryStagingStore(
        private val files: MutableMap<String, ByteArray> = mutableMapOf(),
        override val rootPath: String = "/app/files/butler/downloads-staging",
    ) : AndroidDownloadManager.StagingStore {
        val deletedPaths = mutableListOf<String>()
        var orphanRemovedCount = 0

        override fun resolveStagedFile(relativePath: String): AndroidDownloadManager.StagedFileHandle? {
            val content = files[relativePath] ?: return null
            return AndroidDownloadManager.StagedFileHandle(
                relativePath = relativePath,
                sizeBytes = content.size.toLong(),
                openInputStream = { ByteArrayInputStream(content) },
            )
        }

        override fun cleanupOrphanedPartFiles(): AndroidDownloadManager.RecoveryReport =
            AndroidDownloadManager.RecoveryReport(removedPartFiles = orphanRemovedCount, failedRemovals = 0)

        override fun deleteStagedFile(relativePath: String): Boolean {
            deletedPaths.add(relativePath)
            return files.remove(relativePath) != null
        }
    }

    private class FakeStorageProbe(
        var availableBytes: Long = 100L * 1024L * 1024L,
        var totalBytes: Long = 1024L * 1024L * 1024L,
    ) : AndroidDownloadManager.StorageProbe {
        override fun query(): AndroidDownloadManager.StorageInfo =
            AndroidDownloadManager.StorageInfo(
                availableBytes = availableBytes,
                totalBytes = totalBytes,
                stagingPath = "/app/files/butler/downloads-staging",
            )
    }

    private fun copyStreamWithDigest(
        input: InputStream,
        bufferSize: Int,
        isCancelled: () -> Boolean,
        onProgress: (Long) -> Unit,
    ): Triple<Boolean, Long, String> {
        val buf = ByteArray(bufferSize)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        while (true) {
            if (isCancelled()) {
                return Triple(true, total, "")
            }
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            digest.update(buf, 0, n)
            total += n.toLong()
            onProgress(total)
        }
        return Triple(false, total, SafFileOperations.toHex(digest.digest()))
    }

    @Test
    fun exportStagedFile_emitsProgressVerifiesSha256AndCompletes() {
        val payload = ByteArray(4096) { (it % 251).toByte() }
        val expectedSha = sha256Hex(payload)
        val staging = InMemoryStagingStore(mutableMapOf("game-1/build.zip" to payload))
        val events = mutableListOf<AndroidDownloadManager.DownloadSnapshot>()
        val clockMs = AtomicLong(1_000L)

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
                val (cancelled, copied, sha) = copyStreamWithDigest(
                    input = input,
                    bufferSize = bufferSize,
                    isCancelled = isCancelled,
                    onProgress = {
                        clockMs.addAndGet(200L)
                        onProgress(it)
                    },
                )
                return if (cancelled) {
                    AndroidDownloadManager.SafExportOutcome(ok = false, cancelled = true, bytesCopied = copied, partialCleanedUp = true)
                } else {
                    AndroidDownloadManager.SafExportOutcome(
                        ok = true,
                        bytesCopied = copied,
                        sha256 = sha,
                        destinationUri = "$treeUri/document/build.zip",
                    )
                }
            }
        }

        val manager = AndroidDownloadManager(
            stagingStore = staging,
            safExporter = exporter,
            storageProbe = FakeStorageProbe(),
            eventSink = { events.add(it) },
            clock = clockMs::get,
            bufferSizeBytes = 1024,
            progressEmitIntervalMs = 50L,
        )

        val result = manager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "dl-1",
                stagedRelativePath = "game-1/build.zip",
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3AGames",
                destinationName = "build.zip",
                expectedSha256 = expectedSha,
                deleteStagedOnSuccess = true,
            )
        )

        assertEquals(AndroidDownloadManager.DownloadPhase.COMPLETED, result.phase)
        assertEquals(payload.size.toLong(), result.bytesTransferred)
        assertEquals(1.0, result.progress, 0.0001)
        assertEquals(expectedSha, result.sha256)
        assertNotNull(result.destinationUri)
        assertTrue(staging.deletedPaths.contains("game-1/build.zip"))
        assertTrue(events.any { it.phase == AndroidDownloadManager.DownloadPhase.VERIFYING })
        assertTrue(events.any { it.phase == AndroidDownloadManager.DownloadPhase.EXPORTING })
        assertEquals(AndroidDownloadManager.DownloadPhase.COMPLETED, events.last().phase)
    }

    @Test
    fun exportStagedFile_rejectsSha256MismatchBeforeSafExport() {
        val payload = "corrupted-bytes".toByteArray()
        val wrongSha = "0".repeat(64)
        val staging = InMemoryStagingStore(mutableMapOf("game-2/bad.zip" to payload))
        val exportCalled = AtomicBoolean(false)
        val events = mutableListOf<AndroidDownloadManager.DownloadSnapshot>()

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
                exportCalled.set(true)
                return AndroidDownloadManager.SafExportOutcome(ok = true, sha256 = wrongSha)
            }
        }

        val manager = AndroidDownloadManager(
            stagingStore = staging,
            safExporter = exporter,
            storageProbe = FakeStorageProbe(),
            eventSink = { events.add(it) },
        )

        val result = manager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "dl-bad-sha",
                stagedRelativePath = "game-2/bad.zip",
                treeUri = "content://example/tree/games",
                destinationName = "bad.zip",
                expectedSha256 = wrongSha,
            )
        )

        assertEquals(AndroidDownloadManager.DownloadPhase.FAILED, result.phase)
        assertEquals(AndroidDownloadManager.CODE_VERIFICATION_FAILED, result.errorCode)
        assertFalse("Corrupt staged file must never be exported to SAF", exportCalled.get())
        assertTrue(events.none { it.phase == AndroidDownloadManager.DownloadPhase.COMPLETED })
    }

    @Test
    fun exportStagedFile_neverCompletesWithoutVerificationDigest() {
        val payload = "some-bytes".toByteArray()
        val staging = InMemoryStagingStore(mutableMapOf("game-3/file.bin" to payload))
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
            ): AndroidDownloadManager.SafExportOutcome =
                AndroidDownloadManager.SafExportOutcome(
                    ok = true,
                    bytesCopied = payload.size.toLong(),
                    sha256 = null,
                    partialCleanedUp = true,
                )
        }

        val manager = AndroidDownloadManager(
            stagingStore = staging,
            safExporter = exporter,
            storageProbe = FakeStorageProbe(),
        )

        val result = manager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "dl-no-digest",
                stagedRelativePath = "game-3/file.bin",
                treeUri = "content://example/tree/games",
                destinationName = "file.bin",
            )
        )

        assertEquals(AndroidDownloadManager.DownloadPhase.FAILED, result.phase)
        assertEquals(AndroidDownloadManager.CODE_VERIFICATION_FAILED, result.errorCode)
        assertNull(result.destinationUri)
    }

    @Test
    fun exportStagedFile_midStreamCancellationCleansPartialFile() {
        val payload = ByteArray(8192) { 7 }
        val staging = InMemoryStagingStore(mutableMapOf("game-4/big.zip" to payload))
        lateinit var manager: AndroidDownloadManager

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
                val (cancelled, copied, sha) = copyStreamWithDigest(
                    input = input,
                    bufferSize = bufferSize,
                    isCancelled = isCancelled,
                    onProgress = { bytes ->
                        if (bytes >= 1024L) {
                            manager.cancelDownload("dl-cancel")
                        }
                        onProgress(bytes)
                    },
                )
                return if (cancelled) {
                    AndroidDownloadManager.SafExportOutcome(
                        ok = false,
                        cancelled = true,
                        bytesCopied = copied,
                        partialCleanedUp = true,
                        errorCode = SafFileOperations.CODE_CANCELLED,
                    )
                } else {
                    AndroidDownloadManager.SafExportOutcome(ok = true, bytesCopied = copied, sha256 = sha)
                }
            }
        }

        manager = AndroidDownloadManager(
            stagingStore = staging,
            safExporter = exporter,
            storageProbe = FakeStorageProbe(),
            bufferSizeBytes = 1024,
        )

        val result = manager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "dl-cancel",
                stagedRelativePath = "game-4/big.zip",
                treeUri = "content://example/tree/games",
                destinationName = "big.zip",
            )
        )

        assertEquals(AndroidDownloadManager.DownloadPhase.CANCELLED, result.phase)
        assertEquals(SafFileOperations.CODE_CANCELLED, result.errorCode)
        assertEquals(true, result.partialCleanedUp)
    }

    @Test
    fun exportStagedFile_insufficientStoragePreCheckAndEnospc() {
        val payload = ByteArray(2048) { 1 }
        val staging = InMemoryStagingStore(mutableMapOf("game-5/large.zip" to payload))
        val noopExporter = object : AndroidDownloadManager.SafExporter {
            override fun exportStream(
                treeUri: String,
                destinationName: String,
                mimeType: String,
                input: InputStream,
                bufferSize: Int,
                expectedSha256: String?,
                isCancelled: () -> Boolean,
                onProgress: (bytesCopied: Long) -> Unit,
            ): AndroidDownloadManager.SafExportOutcome =
                throw IOException("write failed: ENOSPC (No space left on device)")
        }

        val lowSpace = FakeStorageProbe(availableBytes = 100L)
        val preCheckManager = AndroidDownloadManager(staging, noopExporter, lowSpace)
        val preCheckResult = preCheckManager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "dl-low-space",
                stagedRelativePath = "game-5/large.zip",
                treeUri = "content://example/tree/games",
                destinationName = "large.zip",
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.FAILED, preCheckResult.phase)
        assertEquals(AndroidDownloadManager.CODE_INSUFFICIENT_STORAGE, preCheckResult.errorCode)

        val enospcManager = AndroidDownloadManager(staging, noopExporter, FakeStorageProbe())
        val enospcResult = enospcManager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "dl-enospc",
                stagedRelativePath = "game-5/large.zip",
                treeUri = "content://example/tree/games",
                destinationName = "large.zip",
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.FAILED, enospcResult.phase)
        assertEquals(AndroidDownloadManager.CODE_INSUFFICIENT_STORAGE, enospcResult.errorCode)
    }

    @Test
    fun exportStagedFile_handlesPermissionRevokedAndOverwriteRefused() {
        val payload = "hello".toByteArray()
        val staging = InMemoryStagingStore(mutableMapOf("game-6/hello.txt" to payload))

        val permissionExporter = object : AndroidDownloadManager.SafExporter {
            override fun exportStream(
                treeUri: String,
                destinationName: String,
                mimeType: String,
                input: InputStream,
                bufferSize: Int,
                expectedSha256: String?,
                isCancelled: () -> Boolean,
                onProgress: (bytesCopied: Long) -> Unit,
            ): AndroidDownloadManager.SafExportOutcome =
                throw SecurityException("Permission revoked")
        }

        val permManager = AndroidDownloadManager(staging, permissionExporter, FakeStorageProbe())
        val permResult = permManager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "dl-perm",
                stagedRelativePath = "game-6/hello.txt",
                treeUri = "content://example/tree/games",
                destinationName = "hello.txt",
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.FAILED, permResult.phase)
        assertEquals(SafFileOperations.CODE_PERMISSION_DENIED, permResult.errorCode)

        val existsExporter = object : AndroidDownloadManager.SafExporter {
            override fun exportStream(
                treeUri: String,
                destinationName: String,
                mimeType: String,
                input: InputStream,
                bufferSize: Int,
                expectedSha256: String?,
                isCancelled: () -> Boolean,
                onProgress: (bytesCopied: Long) -> Unit,
            ): AndroidDownloadManager.SafExportOutcome =
                AndroidDownloadManager.SafExportOutcome(
                    ok = false,
                    errorCode = SafFileOperations.CODE_FILE_EXISTS,
                    errorMessage = "Destination file already exists.",
                )
        }

        val existsManager = AndroidDownloadManager(staging, existsExporter, FakeStorageProbe())
        val existsResult = existsManager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "dl-exists",
                stagedRelativePath = "game-6/hello.txt",
                treeUri = "content://example/tree/games",
                destinationName = "hello.txt",
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.FAILED, existsResult.phase)
        assertEquals(SafFileOperations.CODE_FILE_EXISTS, existsResult.errorCode)
    }

    @Test
    fun exportStagedFile_rejectsTraversalPathsAndInvalidIds() {
        val staging = InMemoryStagingStore()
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
            ): AndroidDownloadManager.SafExportOutcome =
                AndroidDownloadManager.SafExportOutcome(ok = false)
        }
        val manager = AndroidDownloadManager(staging, exporter, FakeStorageProbe())

        val badId = manager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "../escape",
                stagedRelativePath = "game/file.zip",
                treeUri = "content://example/tree/games",
                destinationName = "file.zip",
            )
        )
        assertEquals(AndroidDownloadManager.CODE_INVALID_ARGUMENT, badId.errorCode)

        for (path in listOf("../secret", "/etc/passwd", "a\\b", "dir:file", "a/./b", "")) {
            val res = manager.exportStagedFileToSaf(
                AndroidDownloadManager.ExportRequest(
                    downloadId = "dl-path",
                    stagedRelativePath = path,
                    treeUri = "content://example/tree/games",
                    destinationName = "file.zip",
                )
            )
            assertEquals("Expected INVALID_PATH for '$path'", AndroidDownloadManager.CODE_INVALID_PATH, res.errorCode)
        }
    }

    @Test
    fun androidStagingStore_recoversOrphanedPartFilesAndBlocksTraversal() {
        val tempRoot = Files.createTempDirectory("itch-staging-test").toFile()
        try {
            val nested = File(tempRoot, "game-42").apply { mkdirs() }
            val orphan = File(nested, "archive.zip.part").apply { writeText("partial") }
            val complete = File(nested, "archive.zip").apply { writeText("complete") }
            val outside = File(tempRoot.parentFile, "outside-${System.nanoTime()}.txt").apply {
                writeText("outside")
            }

            try {
                val store = AndroidDownloadManager.AndroidStagingStore(tempRoot)
                assertNull(store.resolveStagedFile("../${outside.name}"))
                assertNotNull(store.resolveStagedFile("game-42/archive.zip"))

                val report = store.cleanupOrphanedPartFiles()
                assertEquals(1, report.removedPartFiles)
                assertEquals(0, report.failedRemovals)
                assertFalse("Orphaned .part file must be removed", orphan.exists())
                assertTrue("Completed staged file must remain untouched", complete.exists())
                assertTrue("Outside file must remain untouched", outside.exists())
            } finally {
                outside.delete()
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun cancelAllForLogout_andClearFinished_workCleanly() {
        val payload = ByteArray(4096) { 5 }
        val staging = InMemoryStagingStore(
            mutableMapOf(
                "g/a.zip" to payload,
                "g/b.zip" to payload,
            )
        )
        lateinit var manager: AndroidDownloadManager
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
                if (destinationName == "b.zip") {
                    val (cancelled, copied, sha) = copyStreamWithDigest(
                        input = input,
                        bufferSize = bufferSize,
                        isCancelled = isCancelled,
                        onProgress = { bytes ->
                            if (bytes >= 1024L) {
                                assertEquals(1, manager.cancelAllForLogout())
                            }
                            onProgress(bytes)
                        },
                    )
                    return if (cancelled) {
                        AndroidDownloadManager.SafExportOutcome(
                            ok = false,
                            cancelled = true,
                            bytesCopied = copied,
                            partialCleanedUp = true,
                            errorCode = SafFileOperations.CODE_CANCELLED,
                        )
                    } else {
                        AndroidDownloadManager.SafExportOutcome(
                            ok = true,
                            bytesCopied = copied,
                            sha256 = sha,
                            destinationUri = "$treeUri/b",
                        )
                    }
                }
                return AndroidDownloadManager.SafExportOutcome(
                    ok = true,
                    bytesCopied = payload.size.toLong(),
                    sha256 = sha256Hex(payload),
                    destinationUri = "$treeUri/doc",
                )
            }
        }
        manager = AndroidDownloadManager(staging, exporter, FakeStorageProbe(), bufferSizeBytes = 1024)

        val done = manager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "dl-done",
                stagedRelativePath = "g/a.zip",
                treeUri = "content://example/tree/games",
                destinationName = "a.zip",
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.COMPLETED, done.phase)
        assertEquals(0, manager.cancelAllForLogout())

        val cancelledOnLogout = manager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "dl-logout",
                stagedRelativePath = "g/b.zip",
                treeUri = "content://example/tree/games",
                destinationName = "b.zip",
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.CANCELLED, cancelledOnLogout.phase)
        assertEquals(true, cancelledOnLogout.partialCleanedUp)

        assertEquals(2, manager.listDownloads().size)
        assertEquals(2, manager.clearFinished())
        assertEquals(0, manager.listDownloads().size)
    }

    @Test
    fun exportFromInstalls_verifiesSha256AndNeverDeletesInstalledFile() {
        val tempRoot = Files.createTempDirectory("itch-installs-test").toFile()
        try {
            val stagingDir = File(tempRoot, "downloads-staging").apply { mkdirs() }
            val installsDir = File(tempRoot, "installs").apply { mkdirs() }
            val gameDir = File(installsDir, "game-42").apply { mkdirs() }
            val payload = "verified-installed-game-bytes".repeat(64).toByteArray()
            val expectedSha = sha256Hex(payload)
            File(gameDir, "data.bin").writeBytes(payload)

            val stagingStore = AndroidDownloadManager.AndroidStagingStore(stagingDir)
            val installsStore = AndroidDownloadManager.AndroidStagingStore(installsDir)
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
                    val (cancelled, copied, sha) = copyStreamWithDigest(input, bufferSize, isCancelled, onProgress)
                    assertFalse(cancelled)
                    return AndroidDownloadManager.SafExportOutcome(
                        ok = true,
                        bytesCopied = copied,
                        sha256 = sha,
                        destinationUri = "$treeUri/data.bin",
                    )
                }
            }

            val manager = AndroidDownloadManager(
                stagingStore = stagingStore,
                safExporter = exporter,
                storageProbe = FakeStorageProbe(),
                installsStore = installsStore,
            )

            val result = manager.exportStagedFileToSaf(
                AndroidDownloadManager.ExportRequest(
                    downloadId = "exp-install-1",
                    stagedRelativePath = "game-42/data.bin",
                    treeUri = "content://example/tree/games",
                    destinationName = "data.bin",
                    expectedSha256 = expectedSha,
                    deleteStagedOnSuccess = true,
                    sourceKind = AndroidDownloadManager.SOURCE_INSTALLS,
                )
            )
            assertEquals(AndroidDownloadManager.DownloadPhase.COMPLETED, result.phase)
            assertEquals(expectedSha, result.sha256)
            assertTrue("Installed file must never be deleted on SAF export", File(gameDir, "data.bin").isFile)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun exportWithUnknownSourceKind_failsWithInvalidArgument() {
        val staging = InMemoryStagingStore(mutableMapOf("g/a.zip" to byteArrayOf(1, 2, 3)))
        val unusedExporter = object : AndroidDownloadManager.SafExporter {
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
                throw AssertionError("Exporter must not run for invalid sourceKind")
            }
        }
        val manager = AndroidDownloadManager(staging, unusedExporter, FakeStorageProbe())

        val result = manager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "exp-bad-kind",
                stagedRelativePath = "g/a.zip",
                treeUri = "content://example/tree/games",
                destinationName = "a.zip",
                sourceKind = "sdcard",
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.FAILED, result.phase)
        assertEquals(AndroidDownloadManager.CODE_INVALID_ARGUMENT, result.errorCode)
    }

    @Test
    fun listInstalledFiles_confinesToSubdirAndRejectsTraversal() {
        val tempRoot = Files.createTempDirectory("itch-list-test").toFile()
        try {
            val stagingDir = File(tempRoot, "downloads-staging").apply { mkdirs() }
            val installsDir = File(tempRoot, "installs").apply { mkdirs() }
            val gameA = File(installsDir, "game-a").apply { mkdirs() }
            val gameB = File(installsDir, "game-b").apply { mkdirs() }
            File(gameA, "readme.txt").writeText("hello")
            File(File(gameA, "assets").apply { mkdirs() }, "icon.png").writeBytes(byteArrayOf(1, 2, 3, 4))
            File(gameB, "other.bin").writeBytes(byteArrayOf(9))

            val outsideFile = File(tempRoot, "secret.txt").apply { writeText("nope") }
            val linkTarget = File(gameA, "escape.txt")
            try {
                Files.createSymbolicLink(linkTarget.toPath(), outsideFile.toPath())
            } catch (_: UnsupportedOperationException) {
                // Skip symlink creation only on filesystems without symlink support.
            }

            val manager = AndroidDownloadManager(
                stagingStore = AndroidDownloadManager.AndroidStagingStore(stagingDir),
                safExporter = object : AndroidDownloadManager.SafExporter {
                    override fun exportStream(
                        treeUri: String,
                        destinationName: String,
                        mimeType: String,
                        input: InputStream,
                        bufferSize: Int,
                        expectedSha256: String?,
                        isCancelled: () -> Boolean,
                        onProgress: (bytesCopied: Long) -> Unit,
                    ): AndroidDownloadManager.SafExportOutcome =
                        throw AssertionError("Exporter not used")
                },
                storageProbe = FakeStorageProbe(),
                installsStore = AndroidDownloadManager.AndroidStagingStore(installsDir),
            )

            val listed = manager.listInstalledFiles("game-a")
            val paths = listed.map { it.relativePath }
            assertEquals(listOf("game-a/assets/icon.png", "game-a/readme.txt"), paths)
            assertFalse(paths.any { it.contains("escape") || it.contains("secret") || it.contains("game-b") })

            val rejected = try {
                manager.listInstalledFiles("../downloads-staging")
                false
            } catch (_: IllegalArgumentException) {
                true
            }
            assertTrue("Traversal subdir must be rejected", rejected)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun exportToSaf_whenFileExists_preservesExistingErrorCode() {
        val payload = byteArrayOf(1, 2, 3, 4)
        val staging = InMemoryStagingStore(mutableMapOf("g/dup.zip" to payload))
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
            ): AndroidDownloadManager.SafExportOutcome =
                AndroidDownloadManager.SafExportOutcome(
                    ok = false,
                    errorCode = SafFileOperations.CODE_FILE_EXISTS,
                    errorMessage = "Destination file already exists.",
                )
        }
        val manager = AndroidDownloadManager(staging, exporter, FakeStorageProbe())

        val result = manager.exportStagedFileToSaf(
            AndroidDownloadManager.ExportRequest(
                downloadId = "exp-exists",
                stagedRelativePath = "g/dup.zip",
                treeUri = "content://example/tree/games",
                destinationName = "dup.zip",
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.FAILED, result.phase)
        assertEquals(SafFileOperations.CODE_FILE_EXISTS, result.errorCode)
    }
}
