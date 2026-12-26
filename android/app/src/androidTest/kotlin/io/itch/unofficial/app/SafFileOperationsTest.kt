package io.itch.unofficial.app

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3F isolated Android instrumentation tests for SafFileOperations.
 *
 * Automated tests verify URI/name/tree-scoping guards, missing-permission
 * handling, deterministic stream closure (success, I/O errors, cancellation,
 * read limit overflow), and bounded-memory 16 MiB streaming copy + SHA-256.
 *
 * Real-device SAF tests execute automatically when a persisted writable SAF
 * directory (e.g. Documents/Itchio from Phase 3E) is already granted on the
 * device, and are skipped cleanly via Assume otherwise.
 */
@RunWith(AndroidJUnit4::class)
class SafFileOperationsTest {

    private lateinit var context: Context
    private lateinit var safManager: SafDirectoryManager
    private lateinit var fileOps: SafFileOperations

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        safManager = SafDirectoryManager(context)
        fileOps = SafFileOperations(context, safManager)
    }

    private class CloseTrackingInputStream(delegate: InputStream) : FilterInputStream(delegate) {
        val closeCount = AtomicInteger(0)
        override fun close() {
            closeCount.incrementAndGet()
            super.close()
        }
    }

    private class CloseTrackingOutputStream(delegate: OutputStream) : FilterOutputStream(delegate) {
        val closeCount = AtomicInteger(0)
        override fun close() {
            closeCount.incrementAndGet()
            super.close()
        }
    }

    private class ThrowingInputStream(
        private val failAfterBytes: Int,
        private val message: String = "Simulated read I/O failure",
    ) : InputStream() {
        val closeCount = AtomicInteger(0)
        private var emitted = 0

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n < 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (emitted >= failAfterBytes) {
                throw IOException(message)
            }
            val count = minOf(len, failAfterBytes - emitted, 4096)
            for (i in 0 until count) {
                b[off + i] = ((emitted + i) % 251).toByte()
            }
            emitted += count
            return count
        }

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class ThrowingOutputStream(
        private val failAfterBytes: Int,
        private val message: String = "Simulated write I/O failure",
    ) : OutputStream() {
        val closeCount = AtomicInteger(0)
        private var written = 0

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (written + len > failAfterBytes) {
                throw IOException(message)
            }
            written += len
        }

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class DeterministicInputStream(
        private val totalBytes: Long,
    ) : InputStream() {
        val closeCount = AtomicInteger(0)
        private var position = 0L

        override fun read(): Int {
            if (position >= totalBytes) return -1
            val v = ((position * 31L) + 17L) and 0xFFL
            position++
            return v.toInt()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= totalBytes) return -1
            val toRead = minOf(len.toLong(), totalBytes - position).toInt()
            for (i in 0 until toRead) {
                b[off + i] = (((position + i) * 31L) + 17L).toByte()
            }
            position += toRead.toLong()
            return toRead
        }

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class DigestSinkOutputStream : OutputStream() {
        val closeCount = AtomicInteger(0)
        var bytesWritten = 0L
        private val digest = MessageDigest.getInstance("SHA-256")

        override fun write(b: Int) {
            digest.update(b.toByte())
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            digest.update(b, off, len)
            bytesWritten += len.toLong()
        }

        override fun close() {
            closeCount.incrementAndGet()
        }

        fun sha256Hex(): String = SafFileOperations.toHex(digest.digest())
    }

    private fun computeDeterministicSha256(totalBytes: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(64 * 1024)
        var pos = 0L
        while (pos < totalBytes) {
            val n = minOf(chunk.size.toLong(), totalBytes - pos).toInt()
            for (i in 0 until n) {
                chunk[i] = (((pos + i) * 31L) + 17L).toByte()
            }
            digest.update(chunk, 0, n)
            pos += n.toLong()
        }
        return SafFileOperations.toHex(digest.digest())
    }

    private fun findPersistedWritableTree(): SafDirectoryManager.DirectoryInfo? {
        return safManager.getSelectedDirectories().firstOrNull {
            it.accessible && it.exists && it.isDirectory && it.hasPersistedRead && it.hasPersistedWrite && it.canRead && it.canWrite
        }
    }

    // -------------------------------------------------------------------------
    // AUTOMATED TESTS (no persisted SAF directory required)
    // -------------------------------------------------------------------------

    @Test
    fun validateDisplayName_rejectsUnsafeNames() {
        val invalid = listOf(
            null,
            "",
            "   ",
            ".",
            "..",
            " leading.txt",
            "trailing.txt ",
            "sub/file.txt",
            "sub\\file.txt",
            "bad\nname.txt",
            "bad\rname.txt",
            "bad\u0000name.txt",
            "bad\tname.txt",
            "a".repeat(201),
        )
        for (name in invalid) {
            assertNull("Expected null for unsafe filename: $name", SafFileOperations.validateDisplayName(name))
        }
        assertEquals("itch-saf-test_01.txt", SafFileOperations.validateDisplayName("itch-saf-test_01.txt"))
    }

    @Test
    fun verifyChildDocumentInTree_enforcesAuthorityTreeAndNonRoot() {
        val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FItchio")
        val validChild = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FItchio/document/primary%3ADocuments%2FItchio%2Ftest.txt"
        val otherTreeChild = "content://com.android.externalstorage.documents/tree/primary%3ADownload/document/primary%3ADownload%2Ftest.txt"
        val otherAuthorityChild = "content://com.example.other/tree/primary%3ADocuments%2FItchio/document/primary%3ADocuments%2FItchio%2Ftest.txt"
        val nonTreeDoc = "content://com.android.externalstorage.documents/document/primary%3ADocuments%2FItchio%2Ftest.txt"

        assertNotNull(fileOps.verifyChildDocumentInTree(tree, validChild))
        assertNull("Tree root must be rejected as child", fileOps.verifyChildDocumentInTree(tree, tree.toString()))
        assertNull("Different tree must be rejected", fileOps.verifyChildDocumentInTree(tree, otherTreeChild))
        assertNull("Different authority must be rejected", fileOps.verifyChildDocumentInTree(tree, otherAuthorityChild))
        assertNull("Non-tree document URI must be rejected", fileOps.verifyChildDocumentInTree(tree, nonTreeDoc))
        assertNull("file:// URI must be rejected", fileOps.verifyChildDocumentInTree(tree, "file:///sdcard/test.txt"))
        assertNull("Control char must be rejected", fileOps.verifyChildDocumentInTree(tree, "$validChild\n"))
        assertNull("Extra path segments must be rejected", fileOps.verifyChildDocumentInTree(tree, "$validChild/extra"))
        assertNull("Fragment must be rejected", fileOps.verifyChildDocumentInTree(tree, "$validChild#frag"))
        assertNull("Dot-dot traversal in docId must be rejected", fileOps.verifyChildDocumentInTree(
            tree,
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FItchio/document/primary%3ADocuments%2FItchio%2F..%2Fsecret.txt"
        ))
        assertNull("Encoded control char in docId must be rejected", fileOps.verifyChildDocumentInTree(
            tree,
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FItchio/document/primary%3ADocuments%2FItchio%2Fbad%00.txt"
        ))
        assertNull("Backslash in docId must be rejected", fileOps.verifyChildDocumentInTree(
            tree,
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FItchio/document/primary%3ADocuments%2FItchio%5Cevil.txt"
        ))
    }

    @Test
    fun operations_rejectInvalidAndUnpersistedTreeUris() {
        val unpersistedTree = "content://io.itch.nonexistent.provider/tree/unpersisted"
        val unpersistedChild = "$unpersistedTree/document/unpersisted%2Ftest.txt"

        val invalidList = fileOps.listFiles("file:///sdcard/Games")
        assertFalse(invalidList.ok)
        assertEquals(SafFileOperations.CODE_INVALID_URI, invalidList.errorCode)

        val missingList = fileOps.listFiles(unpersistedTree)
        assertFalse(missingList.ok)
        assertEquals(SafFileOperations.CODE_PERMISSION_DENIED, missingList.errorCode)

        val badName = fileOps.createFile(unpersistedTree, "../evil.txt")
        assertFalse(badName.ok)
        assertEquals(SafFileOperations.CODE_INVALID_NAME, badName.errorCode)

        val missingCreate = fileOps.createFile(unpersistedTree, "poc.txt")
        assertFalse(missingCreate.ok)
        assertEquals(SafFileOperations.CODE_PERMISSION_DENIED, missingCreate.errorCode)

        val missingWrite = fileOps.writeUtf8(unpersistedTree, unpersistedChild, "hello")
        assertFalse(missingWrite.ok)
        assertEquals(SafFileOperations.CODE_PERMISSION_DENIED, missingWrite.errorCode)

        val missingRead = fileOps.readUtf8(unpersistedTree, unpersistedChild)
        assertFalse(missingRead.ok)
        assertEquals(SafFileOperations.CODE_PERMISSION_DENIED, missingRead.errorCode)

        val missingCopy = fileOps.copyFile(unpersistedTree, unpersistedChild, "copy.bin")
        assertFalse(missingCopy.ok)
        assertEquals(SafFileOperations.CODE_PERMISSION_DENIED, missingCopy.errorCode)

        val missingDelete = fileOps.deleteFile(unpersistedTree, unpersistedChild)
        assertFalse(missingDelete.ok)
        assertEquals(SafFileOperations.CODE_PERMISSION_DENIED, missingDelete.errorCode)
    }

    @Test
    fun streamCopyWithDigest_closesStreamsOnSuccessErrorAndCancellation() {
        // 1. Success
        val payload = "itch.io SAF streaming test — UTF-8 🚀".toByteArray(StandardCharsets.UTF_8)
        val okIn = CloseTrackingInputStream(ByteArrayInputStream(payload))
        val okOutBytes = ByteArrayOutputStream()
        val okOut = CloseTrackingOutputStream(okOutBytes)
        val okResult = SafFileOperations.streamCopyWithDigest(okIn, okOut)
        assertEquals(SafFileOperations.STATUS_OK, okResult.status)
        assertEquals(payload.size.toLong(), okResult.bytesCopied)
        assertEquals(1, okIn.closeCount.get())
        assertEquals(1, okOut.closeCount.get())
        assertTrue(payload.contentEquals(okOutBytes.toByteArray()))

        // 2. Read IOException
        val errIn = ThrowingInputStream(failAfterBytes = 8192)
        val errOut = CloseTrackingOutputStream(ByteArrayOutputStream())
        val readErrResult = SafFileOperations.streamCopyWithDigest(errIn, errOut, bufferSize = 4096)
        assertEquals(SafFileOperations.STATUS_ERROR, readErrResult.status)
        assertEquals(SafFileOperations.CODE_IO_ERROR, readErrResult.errorCode)
        assertEquals(1, errIn.closeCount.get())
        assertEquals(1, errOut.closeCount.get())

        // 3. Write IOException
        val okInForWriteErr = CloseTrackingInputStream(ByteArrayInputStream(ByteArray(16 * 1024)))
        val errWriteOut = ThrowingOutputStream(failAfterBytes = 6 * 1024)
        val writeErrResult = SafFileOperations.streamCopyWithDigest(okInForWriteErr, errWriteOut, bufferSize = 4096)
        assertEquals(SafFileOperations.STATUS_ERROR, writeErrResult.status)
        assertEquals(SafFileOperations.CODE_IO_ERROR, writeErrResult.errorCode)
        assertEquals(1, okInForWriteErr.closeCount.get())
        assertEquals(1, errWriteOut.closeCount.get())

        // 4. Mid-stream cancellation
        val cancelIn = DeterministicInputStream(totalBytes = 1024 * 1024)
        val cancelOut = DigestSinkOutputStream()
        var checks = 0
        val cancelResult = SafFileOperations.streamCopyWithDigest(
            cancelIn,
            cancelOut,
            bufferSize = 16 * 1024,
            isCancelled = {
                checks++
                checks >= 3
            },
        )
        assertEquals(SafFileOperations.STATUS_CANCELLED, cancelResult.status)
        assertTrue(cancelResult.cancelled)
        assertEquals(SafFileOperations.CODE_CANCELLED, cancelResult.errorCode)
        assertEquals(1, cancelIn.closeCount.get())
        assertEquals(1, cancelOut.closeCount.get())
    }

    @Test
    fun readStreamUtf8Bounded_closesStreamOnSuccessOverflowAndCancellation() {
        val text = "Hello SAF UTF-8 🎮"
        val okIn = CloseTrackingInputStream(ByteArrayInputStream(text.toByteArray(StandardCharsets.UTF_8)))
        val okRead = SafFileOperations.readStreamUtf8Bounded(okIn, maxBytes = 1024)
        assertEquals(SafFileOperations.STATUS_OK, okRead.status)
        assertEquals(text, okRead.content)
        assertEquals(1, okIn.closeCount.get())

        val bigIn = CloseTrackingInputStream(ByteArrayInputStream(ByteArray(2048) { 'A'.code.toByte() }))
        val bigRead = SafFileOperations.readStreamUtf8Bounded(bigIn, maxBytes = 512, bufferSize = 1024)
        assertEquals(SafFileOperations.STATUS_ERROR, bigRead.status)
        assertEquals(SafFileOperations.CODE_FILE_TOO_LARGE, bigRead.errorCode)
        assertEquals(1, bigIn.closeCount.get())

        val cancelIn = DeterministicInputStream(totalBytes = 256 * 1024)
        var calls = 0
        val cancelRead = SafFileOperations.readStreamUtf8Bounded(
            cancelIn,
            maxBytes = 512 * 1024,
            bufferSize = 4096,
            isCancelled = {
                calls++
                calls >= 2
            },
        )
        assertEquals(SafFileOperations.STATUS_CANCELLED, cancelRead.status)
        assertEquals(SafFileOperations.CODE_CANCELLED, cancelRead.errorCode)
        assertEquals(1, cancelIn.closeCount.get())
    }

    @Test
    fun streamCopyWithDigest_copies16MiBBoundedMemoryWithExactSha256() {
        val totalBytes = 16L * 1024L * 1024L
        val expectedSha256 = computeDeterministicSha256(totalBytes)
        val input = DeterministicInputStream(totalBytes)
        val output = DigestSinkOutputStream()

        val result = SafFileOperations.streamCopyWithDigest(
            input,
            output,
            bufferSize = SafFileOperations.DEFAULT_COPY_BUFFER_BYTES,
        )

        assertEquals(SafFileOperations.STATUS_OK, result.status)
        assertEquals(totalBytes, result.bytesCopied)
        assertEquals(totalBytes, output.bytesWritten)
        assertEquals(expectedSha256, result.sha256)
        assertEquals(expectedSha256, output.sha256Hex())
        assertEquals(1, input.closeCount.get())
        assertEquals(1, output.closeCount.get())
    }

    // -------------------------------------------------------------------------
    // REAL-DEVICE PERSISTED SAF DIRECTORY TESTS
    // Requires a writable persisted tree (e.g. Documents/Itchio from Phase 3E).
    // -------------------------------------------------------------------------

    @Test
    fun realSafDirectory_crudCopyOverwriteGuardAndCleanup() {
        val tree = findPersistedWritableTree()
        assumeTrue(
            "No persisted writable SAF directory found on device; grant access first to run real SAF file-ops test.",
            tree != null
        )
        val treeUri = tree!!.uri

        val sourceName = SafFileOperations.generateTempFileName(prefix = "itch-saf-src-", extension = ".txt")
        val copyName = SafFileOperations.generateTempFileName(prefix = "itch-saf-copy-", extension = ".txt")
        val createdUris = mutableListOf<String>()

        try {
            // Tree root deletion must always be refused
            val deleteRoot = fileOps.deleteFile(treeUri, treeUri)
            assertFalse("Deleting tree root must fail", deleteRoot.ok)
            assertFalse(deleteRoot.deleted)

            // Create uniquely named source file
            val created = fileOps.createFile(treeUri, sourceName, "text/plain")
            assertTrue("createFile failed: ${created.errorCode} ${created.errorMessage}", created.ok)
            val sourceUri = created.file!!.uri
            createdUris.add(sourceUri)

            // Duplicate creation must fail without overwriting
            val duplicate = fileOps.createFile(treeUri, sourceName, "text/plain")
            assertFalse("Duplicate createFile must be rejected", duplicate.ok)
            assertEquals(SafFileOperations.CODE_FILE_EXISTS, duplicate.errorCode)

            // Write UTF-8 (including multi-byte Unicode)
            val utf8Content = "Phase 3F SAF verification — line 1\nUnicode: 🎮 日本語 éàü\nEnd."
            val writeRes = fileOps.writeUtf8(treeUri, sourceUri, utf8Content)
            assertTrue("writeUtf8 failed: ${writeRes.errorCode} ${writeRes.errorMessage}", writeRes.ok)
            assertNotNull(writeRes.sha256)

            // Refusing to overwrite non-empty file
            val overwrite = fileOps.writeUtf8(treeUri, sourceUri, "overwrite attempt")
            assertFalse("writeUtf8 must refuse overwriting non-empty file", overwrite.ok)
            assertEquals(SafFileOperations.CODE_FILE_EXISTS, overwrite.errorCode)

            // Read back and verify exact content + SHA-256
            val readRes = fileOps.readUtf8(treeUri, sourceUri)
            assertTrue("readUtf8 failed: ${readRes.errorCode} ${readRes.errorMessage}", readRes.ok)
            assertEquals(utf8Content, readRes.content)
            assertEquals(writeRes.sha256, readRes.sha256)

            // List directory and verify created file appears
            val listed = fileOps.listFiles(treeUri)
            assertTrue("listFiles failed: ${listed.errorCode} ${listed.errorMessage}", listed.ok)
            assertTrue("Created file must appear in listFiles", listed.files.any { it.name == sourceName })

            // Streaming copy and SHA-256 match
            val copyRes = fileOps.copyFile(treeUri, sourceUri, copyName, mimeType = "text/plain")
            assertTrue("copyFile failed: ${copyRes.errorCode} ${copyRes.errorMessage}", copyRes.ok)
            val copyUri = copyRes.destination!!.uri
            createdUris.add(copyUri)
            assertEquals(writeRes.bytesWritten, copyRes.bytesCopied)
            assertEquals(writeRes.sha256, copyRes.sha256)

            val readCopy = fileOps.readUtf8(treeUri, copyUri)
            assertTrue(readCopy.ok)
            assertEquals(utf8Content, readCopy.content)
            assertEquals(writeRes.sha256, readCopy.sha256)

            // Copying onto an existing destination name must fail cleanly
            val copyCollide = fileOps.copyFile(treeUri, sourceUri, copyName, mimeType = "text/plain")
            assertFalse(copyCollide.ok)
            assertEquals(SafFileOperations.CODE_FILE_EXISTS, copyCollide.errorCode)

            // Delete both temp files explicitly and verify removal
            val delCopy = fileOps.deleteFile(treeUri, copyUri)
            assertTrue("deleteFile copy failed: ${delCopy.errorMessage}", delCopy.ok && delCopy.deleted)
            createdUris.remove(copyUri)

            val delSource = fileOps.deleteFile(treeUri, sourceUri)
            assertTrue("deleteFile source failed: ${delSource.errorMessage}", delSource.ok && delSource.deleted)
            createdUris.remove(sourceUri)

            val afterDelete = fileOps.listFiles(treeUri)
            assertTrue(afterDelete.ok)
            assertFalse(afterDelete.files.any { it.name == sourceName || it.name == copyName })
        } finally {
            for (uri in createdUris.toList()) {
                fileOps.deleteFile(treeUri, uri)
            }
        }
    }

    @Test
    fun realSafDirectory_largeFile8MiBStreamingCopyCancellationAndCleanup() {
        val tree = findPersistedWritableTree()
        assumeTrue(
            "No persisted writable SAF directory found on device; grant access first to run real 8 MiB SAF test.",
            tree != null
        )
        val treeUri = tree!!.uri
        val totalBytes = 8L * 1024L * 1024L

        val sourceName = SafFileOperations.generateTempFileName(prefix = "itch-saf-8m-src-", extension = ".bin")
        val copyName = SafFileOperations.generateTempFileName(prefix = "itch-saf-8m-copy-", extension = ".bin")
        val cancelCopyName = SafFileOperations.generateTempFileName(prefix = "itch-saf-8m-cancel-", extension = ".bin")
        val createdUris = mutableListOf<String>()

        try {
            val srcCreated = fileOps.createFile(treeUri, sourceName, "application/octet-stream")
            assertTrue("createFile 8 MiB source failed: ${srcCreated.errorMessage}", srcCreated.ok)
            val srcUriStr = srcCreated.file!!.uri
            createdUris.add(srcUriStr)
            val srcUri = Uri.parse(srcUriStr)

            // Populate 8 MiB deterministically via bounded 64 KiB streaming
            val outStream = context.contentResolver.openOutputStream(srcUri, "wt")
                ?: context.contentResolver.openOutputStream(srcUri, "w")
            assertNotNull("Provider returned null OutputStream for 8 MiB source", outStream)
            val writeOutcome = SafFileOperations.streamCopyWithDigest(
                input = DeterministicInputStream(totalBytes),
                output = outStream!!,
                bufferSize = SafFileOperations.DEFAULT_COPY_BUFFER_BYTES,
            )
            assertEquals(SafFileOperations.STATUS_OK, writeOutcome.status)
            assertEquals(totalBytes, writeOutcome.bytesCopied)
            val expectedSha256 = writeOutcome.sha256
            assertNotNull(expectedSha256)

            // Full 8 MiB streaming copy via SafFileOperations.copyFile
            val copyRes = fileOps.copyFile(treeUri, srcUriStr, copyName, mimeType = "application/octet-stream")
            assertTrue("copyFile 8 MiB failed: ${copyRes.errorCode} ${copyRes.errorMessage}", copyRes.ok)
            val copyUriStr = copyRes.destination!!.uri
            createdUris.add(copyUriStr)
            assertEquals(totalBytes, copyRes.bytesCopied)
            assertEquals(expectedSha256, copyRes.sha256)

            // Independently re-read copied file in bounded memory to verify SHA-256
            val verifyIn = context.contentResolver.openInputStream(Uri.parse(copyUriStr))
            assertNotNull(verifyIn)
            val verifySink = DigestSinkOutputStream()
            val verifyOutcome = SafFileOperations.streamCopyWithDigest(verifyIn!!, verifySink)
            assertEquals(SafFileOperations.STATUS_OK, verifyOutcome.status)
            assertEquals(totalBytes, verifyOutcome.bytesCopied)
            assertEquals(expectedSha256, verifyOutcome.sha256)

            // Mid-stream cancellation must remove ONLY the partial destination file
            var chunks = 0
            val cancelRes = fileOps.copyFile(
                treeUri,
                srcUriStr,
                cancelCopyName,
                mimeType = "application/octet-stream",
                isCancelled = {
                    chunks++
                    chunks >= 4
                },
            )
            assertFalse(cancelRes.ok)
            assertEquals(SafFileOperations.STATUS_CANCELLED, cancelRes.status)
            assertEquals(true, cancelRes.partialCleanedUp)
            val sourceDoc = DocumentFile.fromSingleUri(context, srcUri)
            assertTrue("Source file must remain intact after cancelled copy", sourceDoc?.exists() == true)
            val afterCancel = fileOps.listFiles(treeUri)
            assertTrue(afterCancel.ok)
            assertFalse("Partial cancelled destination must be deleted", afterCancel.files.any { it.name == cancelCopyName })

            // SHA-256 mismatch must delete ONLY the newly created destination file
            val badHashCopyName = SafFileOperations.generateTempFileName(prefix = "itch-saf-8m-badhash-", extension = ".bin")
            val badHashRes = fileOps.copyFile(
                treeUri,
                srcUriStr,
                badHashCopyName,
                mimeType = "application/octet-stream",
                expectedSha256 = "0".repeat(64),
            )
            assertFalse(badHashRes.ok)
            assertEquals(SafFileOperations.CODE_IO_ERROR, badHashRes.errorCode)
            assertEquals(true, badHashRes.partialCleanedUp)
            assertTrue("Source file must remain intact after SHA-256 mismatch", sourceDoc?.exists() == true)
            val afterBadHash = fileOps.listFiles(treeUri)
            assertTrue(afterBadHash.ok)
            assertFalse("Mismatched destination must be deleted", afterBadHash.files.any { it.name == badHashCopyName })
        } finally {
            for (uri in createdUris.toList()) {
                fileOps.deleteFile(treeUri, uri)
            }
        }
    }
}
