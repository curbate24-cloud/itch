package io.itch.unofficial.app.downloads

import io.itch.unofficial.app.SafFileOperations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class AndroidDownloadManagerDirectoryExportTest {

    private class FakeStore(
        override val rootPath: String,
        private val files: LinkedHashMap<String, ByteArray>,
    ) : AndroidDownloadManager.StagingStore {
        override fun resolveStagedFile(relativePath: String): AndroidDownloadManager.StagedFileHandle? {
            val data = files[relativePath] ?: return null
            return AndroidDownloadManager.StagedFileHandle(
                relativePath = relativePath,
                sizeBytes = data.size.toLong(),
                openInputStream = { ByteArrayInputStream(data) },
            )
        }

        override fun cleanupOrphanedPartFiles() = AndroidDownloadManager.RecoveryReport(0, 0)

        override fun deleteStagedFile(relativePath: String): Boolean = files.remove(relativePath) != null

        override fun listFiles(
            relativeSubdir: String,
            maxEntries: Int,
        ): List<AndroidDownloadManager.InstalledFileEntry> {
            val prefix = relativeSubdir.trim('/').let { if (it.isEmpty()) "" else "$it/" }
            return files.entries
                .filter { prefix.isEmpty() || it.key.startsWith(prefix) }
                .take(maxEntries)
                .map {
                    AndroidDownloadManager.InstalledFileEntry(
                        relativePath = it.key,
                        sizeBytes = it.value.size.toLong(),
                    )
                }
        }
    }

    private class FakeExporter : AndroidDownloadManager.SafExporter {
        val ensuredDirs = mutableListOf<String>()
        val exported = linkedMapOf<String, ByteArray>()
        var failOnRelativePath: String? = null
        var failErrorCode: String = SafFileOperations.CODE_PERMISSION_DENIED
        var cancelOnRelativePath: String? = null
        var duplicatePaths = mutableSetOf<String>()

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
            AndroidDownloadManager.SafExportOutcome(ok = false, errorMessage = "unused")

        override fun ensureDirectory(
            treeUri: String,
            relativeDirPath: String,
        ): AndroidDownloadManager.SafDirectoryOutcome {
            ensuredDirs.add(relativeDirPath)
            return AndroidDownloadManager.SafDirectoryOutcome(
                ok = true,
                directoryUri = "$treeUri/document/$relativeDirPath",
            )
        }

        override fun exportFileToRelativePath(
            treeUri: String,
            rootFolderName: String,
            relativeFilePath: String,
            mimeType: String,
            expectedSizeBytes: Long,
            duplicatePolicy: String,
            input: InputStream,
            bufferSize: Int,
            isCancelled: () -> Boolean,
            onProgress: (bytesCopied: Long) -> Unit,
        ): AndroidDownloadManager.SafExportOutcome {
            if (isCancelled() || cancelOnRelativePath == relativeFilePath) {
                return AndroidDownloadManager.SafExportOutcome(
                    ok = false,
                    cancelled = true,
                    partialCleanedUp = true,
                )
            }
            if (failOnRelativePath == relativeFilePath) {
                return AndroidDownloadManager.SafExportOutcome(
                    ok = false,
                    partialCleanedUp = true,
                    errorCode = failErrorCode,
                    errorMessage = "Simulated failure on $relativeFilePath",
                )
            }
            val key = "$rootFolderName/$relativeFilePath"
            if (key in duplicatePaths) {
                when (duplicatePolicy) {
                    AndroidDownloadManager.DUPLICATE_POLICY_SKIP -> {
                        return AndroidDownloadManager.SafExportOutcome(
                            ok = true,
                            skipped = true,
                            destinationUri = "$treeUri/$key",
                        )
                    }
                    AndroidDownloadManager.DUPLICATE_POLICY_ERROR -> {
                        return AndroidDownloadManager.SafExportOutcome(
                            ok = false,
                            errorCode = SafFileOperations.CODE_FILE_EXISTS,
                            errorMessage = "File already exists",
                        )
                    }
                }
            }
            val bytes = input.readBytes()
            exported[key] = bytes
            onProgress(bytes.size.toLong())
            return AndroidDownloadManager.SafExportOutcome(
                ok = true,
                bytesCopied = bytes.size.toLong(),
                destinationUri = "$treeUri/$key",
            )
        }
    }

    private fun makeManager(
        files: LinkedHashMap<String, ByteArray>,
        exporter: FakeExporter,
        availableBytes: Long = 100L * 1024L * 1024L,
        events: MutableList<AndroidDownloadManager.DownloadSnapshot> = mutableListOf(),
    ): AndroidDownloadManager {
        val store = FakeStore("/app/files/butler/installs", files)
        return AndroidDownloadManager(
            stagingStore = FakeStore("/app/files/butler/staging", linkedMapOf()),
            safExporter = exporter,
            storageProbe = object : AndroidDownloadManager.StorageProbe {
                override fun query() = AndroidDownloadManager.StorageInfo(
                    availableBytes = availableBytes,
                    totalBytes = 500L * 1024L * 1024L,
                    stagingPath = "/app/files/butler/staging",
                    installsPath = "/app/files/butler/installs",
                )
            },
            eventSink = { events.add(it) },
            clock = { 1000L },
            installsStore = store,
        )
    }

    @Test
    fun exportDirectoryToSaf_preservesNestedStructureAndEmitsCompletedOnlyAtEnd() {
        val files = linkedMapOf(
            "demo-game/index.html" to "<html>ok</html>".toByteArray(),
            "demo-game/assets/sprite.png" to byteArrayOf(1, 2, 3, 4),
            "demo-game/assets/audio/jump.ogg" to byteArrayOf(5, 6, 7),
        )
        val exporter = FakeExporter()
        val events = mutableListOf<AndroidDownloadManager.DownloadSnapshot>()
        val manager = makeManager(files, exporter, events = events)

        val result = manager.exportDirectoryToSaf(
            AndroidDownloadManager.DirectoryExportRequest(
                downloadId = "exp-1",
                sourceSubdir = "demo-game",
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3AGames",
                folderName = "Demo Game",
            )
        )

        assertEquals(AndroidDownloadManager.DownloadPhase.COMPLETED, result.phase)
        assertEquals(3, result.filesCompleted)
        assertEquals(3, result.totalFiles)
        assertEquals(0, result.failedCount)
        assertEquals(3, exporter.exported.size)
        assertTrue(exporter.exported.containsKey("Demo Game/index.html"))
        assertTrue(exporter.exported.containsKey("Demo Game/assets/sprite.png"))
        assertTrue(exporter.exported.containsKey("Demo Game/assets/audio/jump.ogg"))
        assertEquals(1, events.count { it.phase == AndroidDownloadManager.DownloadPhase.COMPLETED })
    }

    @Test
    fun exportDirectoryToSaf_failureNeverMarksCompletedAndPreservesInternalCopyForRetry() {
        val files = linkedMapOf(
            "demo-game/index.html" to "<html>ok</html>".toByteArray(),
            "demo-game/data/big.bin" to byteArrayOf(9, 9, 9),
        )
        val exporter = FakeExporter().apply {
            failOnRelativePath = "data/big.bin"
        }
        val events = mutableListOf<AndroidDownloadManager.DownloadSnapshot>()
        val manager = makeManager(files, exporter, events = events)

        val first = manager.exportDirectoryToSaf(
            AndroidDownloadManager.DirectoryExportRequest(
                downloadId = "exp-fail-1",
                sourceSubdir = "demo-game",
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3AGames",
                folderName = "Demo Game",
            )
        )

        assertEquals(AndroidDownloadManager.DownloadPhase.FAILED, first.phase)
        assertEquals(1, first.filesCompleted)
        assertEquals(2, first.totalFiles)
        assertEquals(1, first.failedCount)
        assertEquals(SafFileOperations.CODE_PERMISSION_DENIED, first.errorCode)
        assertFalse(events.any { it.phase == AndroidDownloadManager.DownloadPhase.COMPLETED })
        assertTrue(files.containsKey("demo-game/index.html"))
        assertTrue(files.containsKey("demo-game/data/big.bin"))

        // Retry succeeds with all files intact
        exporter.failOnRelativePath = null
        val retry = manager.exportDirectoryToSaf(
            AndroidDownloadManager.DirectoryExportRequest(
                downloadId = "exp-fail-1",
                sourceSubdir = "demo-game",
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3AGames",
                folderName = "Demo Game",
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.COMPLETED, retry.phase)
        assertEquals(2, retry.filesCompleted)
    }

    @Test
    fun exportDirectoryToSaf_handlesDuplicatePoliciesAndCancellation() {
        val files = linkedMapOf(
            "demo-game/a.txt" to "a".toByteArray(),
            "demo-game/b.txt" to "b".toByteArray(),
        )
        val exporter = FakeExporter().apply {
            duplicatePaths.add("Demo Game/a.txt")
        }
        val manager = makeManager(files, exporter)

        val skipped = manager.exportDirectoryToSaf(
            AndroidDownloadManager.DirectoryExportRequest(
                downloadId = "exp-skip",
                sourceSubdir = "demo-game",
                treeUri = "content://provider/tree/abc",
                folderName = "Demo Game",
                duplicatePolicy = AndroidDownloadManager.DUPLICATE_POLICY_SKIP,
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.COMPLETED, skipped.phase)
        assertFalse(exporter.exported.containsKey("Demo Game/a.txt"))
        assertTrue(exporter.exported.containsKey("Demo Game/b.txt"))

        val errored = manager.exportDirectoryToSaf(
            AndroidDownloadManager.DirectoryExportRequest(
                downloadId = "exp-err",
                sourceSubdir = "demo-game",
                treeUri = "content://provider/tree/abc",
                folderName = "Demo Game",
                duplicatePolicy = AndroidDownloadManager.DUPLICATE_POLICY_ERROR,
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.FAILED, errored.phase)
        assertEquals(SafFileOperations.CODE_FILE_EXISTS, errored.errorCode)

        val replaced = manager.exportDirectoryToSaf(
            AndroidDownloadManager.DirectoryExportRequest(
                downloadId = "exp-rep",
                sourceSubdir = "demo-game",
                treeUri = "content://provider/tree/abc",
                folderName = "Demo Game",
                duplicatePolicy = AndroidDownloadManager.DUPLICATE_POLICY_REPLACE,
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.COMPLETED, replaced.phase)
        assertTrue(exporter.exported.containsKey("Demo Game/a.txt"))

        exporter.cancelOnRelativePath = "b.txt"
        val cancelled = manager.exportDirectoryToSaf(
            AndroidDownloadManager.DirectoryExportRequest(
                downloadId = "exp-cancel",
                sourceSubdir = "demo-game",
                treeUri = "content://provider/tree/abc",
                folderName = "Demo Game",
                duplicatePolicy = AndroidDownloadManager.DUPLICATE_POLICY_REPLACE,
            )
        )
        assertEquals(AndroidDownloadManager.DownloadPhase.CANCELLED, cancelled.phase)
        assertEquals(true, cancelled.partialCleanedUp)
    }

    @Test
    fun exportDirectoryToSaf_rejectsTraversalNonContentUriAndInsufficientSpace() {
        val files = linkedMapOf("demo-game/a.txt" to "hello".toByteArray())
        val exporter = FakeExporter()
        val manager = makeManager(files, exporter, availableBytes = 100L)

        val traversal = manager.exportDirectoryToSaf(
            AndroidDownloadManager.DirectoryExportRequest(
                downloadId = "exp-bad-1",
                sourceSubdir = "../secrets",
                treeUri = "content://provider/tree/abc",
                folderName = "Demo",
            )
        )
        assertEquals(AndroidDownloadManager.CODE_INVALID_PATH, traversal.errorCode)

        val posixUri = manager.exportDirectoryToSaf(
            AndroidDownloadManager.DirectoryExportRequest(
                downloadId = "exp-bad-2",
                sourceSubdir = "demo-game",
                treeUri = "/storage/emulated/0/Games",
                folderName = "Demo",
            )
        )
        assertEquals(SafFileOperations.CODE_INVALID_URI, posixUri.errorCode)

        val lowSpace = manager.exportDirectoryToSaf(
            AndroidDownloadManager.DirectoryExportRequest(
                downloadId = "exp-bad-3",
                sourceSubdir = "demo-game",
                treeUri = "content://provider/tree/abc",
                folderName = "Demo",
            )
        )
        assertEquals(AndroidDownloadManager.CODE_INSUFFICIENT_STORAGE, lowSpace.errorCode)
    }
}
