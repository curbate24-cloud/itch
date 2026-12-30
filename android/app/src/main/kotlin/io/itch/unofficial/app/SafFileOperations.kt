package io.itch.unofficial.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

/**
 * Phase 3F isolated native Android SAF file-operations proof of concept.
 *
 * Uses ContentResolver and DocumentFile strictly within a persisted SAF tree
 * authorized by SafDirectoryManager. Never converts content:// URIs into POSIX
 * paths, never requests broad storage permissions, never silently overwrites
 * existing user files, and never deletes the tree root.
 */
class SafFileOperations(
    private val appContext: Context,
    private val safManager: SafDirectoryManager = SafDirectoryManager(appContext),
) {

    companion object {
        private const val TAG = "SafFileOperations"

        const val DEFAULT_COPY_BUFFER_BYTES = 64 * 1024
        const val MIN_BUFFER_BYTES = 1024
        const val MAX_BUFFER_BYTES = 1024 * 1024
        const val DEFAULT_MAX_READ_BYTES = 1 * 1024 * 1024
        private const val MAX_DISPLAY_NAME_LENGTH = 200

        const val STATUS_OK = "ok"
        const val STATUS_CANCELLED = "cancelled"
        const val STATUS_ERROR = "error"

        const val CODE_INVALID_URI = SafDirectoryManager.CODE_INVALID_URI
        const val CODE_INVALID_NAME = "INVALID_NAME"
        const val CODE_PERMISSION_DENIED = SafDirectoryManager.CODE_PERMISSION_DENIED
        const val CODE_MISSING_DOCUMENT = SafDirectoryManager.CODE_MISSING_DOCUMENT
        const val CODE_NOT_A_DIRECTORY = SafDirectoryManager.CODE_NOT_A_DIRECTORY
        const val CODE_NOT_A_FILE = "NOT_A_FILE"
        const val CODE_FILE_EXISTS = "FILE_EXISTS"
        const val CODE_FILE_TOO_LARGE = "FILE_TOO_LARGE"
        const val CODE_CANCELLED = "CANCELLED"
        const val CODE_IO_ERROR = "IO_ERROR"
        const val CODE_PROVIDER_ERROR = SafDirectoryManager.CODE_PROVIDER_ERROR

        /**
         * Validates a single document display name (not a path). Rejects blank
         * names, leading/trailing whitespace, dot segments, path separators,
         * ASCII control characters, and overly long names.
         */
        fun validateDisplayName(rawName: String?): String? {
            if (rawName == null || rawName.isEmpty()) return null
            if (rawName.length > MAX_DISPLAY_NAME_LENGTH) return null
            if (rawName.any { it.code < 0x20 || it.code == 0x7F }) return null
            if (rawName != rawName.trim()) return null
            if (rawName == "." || rawName == "..") return null
            if (rawName.contains('/') || rawName.contains('\\')) return null
            return rawName
        }

        fun generateTempFileName(prefix: String = "itch-saf-poc-", extension: String = ".tmp"): String {
            val safePrefix = prefix.replace(Regex("[^a-zA-Z0-9._-]"), "")
            val safeExt = extension.replace(Regex("[^a-zA-Z0-9._-]"), "")
            return "$safePrefix${UUID.randomUUID()}$safeExt"
        }

        fun toHex(bytes: ByteArray): String {
            val chars = CharArray(bytes.size * 2)
            val alphabet = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                chars[i * 2] = alphabet[v ushr 4]
                chars[i * 2 + 1] = alphabet[v and 0x0F]
            }
            return String(chars)
        }

        /**
         * Bounded-memory streaming copy with SHA-256 verification and
         * cancellation support. Always closes both streams on success,
         * cancellation, or exception.
         */
        fun streamCopyWithDigest(
            input: InputStream,
            output: OutputStream,
            bufferSize: Int = DEFAULT_COPY_BUFFER_BYTES,
            isCancelled: (() -> Boolean)? = null,
        ): StreamCopyOutcome {
            if (bufferSize < MIN_BUFFER_BYTES || bufferSize > MAX_BUFFER_BYTES) {
                // Ensure caller-passed streams are still closed on invalid bufferSize.
                input.use {
                    output.use { }
                }
                return StreamCopyOutcome(
                    status = STATUS_ERROR,
                    bytesCopied = 0L,
                    errorCode = CODE_IO_ERROR,
                    errorMessage = "Buffer size must be between $MIN_BUFFER_BYTES and $MAX_BUFFER_BYTES bytes."
                )
            }

            return input.use { inStream ->
                output.use { outStream ->
                    val buffer = ByteArray(bufferSize)
                    val digest = MessageDigest.getInstance("SHA-256")
                    var totalBytes = 0L
                    try {
                        while (true) {
                            if (isCancelled?.invoke() == true) {
                                return@use StreamCopyOutcome(
                                    status = STATUS_CANCELLED,
                                    bytesCopied = totalBytes,
                                    cancelled = true,
                                    errorCode = CODE_CANCELLED,
                                    errorMessage = "Streaming copy cancelled."
                                )
                            }
                            val read = inStream.read(buffer)
                            if (read < 0) {
                                break
                            }
                            if (read == 0) {
                                continue
                            }
                            if (isCancelled?.invoke() == true) {
                                return@use StreamCopyOutcome(
                                    status = STATUS_CANCELLED,
                                    bytesCopied = totalBytes,
                                    cancelled = true,
                                    errorCode = CODE_CANCELLED,
                                    errorMessage = "Streaming copy cancelled."
                                )
                            }
                            outStream.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            totalBytes += read.toLong()
                        }
                        outStream.flush()
                        StreamCopyOutcome(
                            status = STATUS_OK,
                            bytesCopied = totalBytes,
                            sha256 = toHex(digest.digest()),
                        )
                    } catch (ex: IOException) {
                        StreamCopyOutcome(
                            status = STATUS_ERROR,
                            bytesCopied = totalBytes,
                            errorCode = CODE_IO_ERROR,
                            errorMessage = ex.message ?: "I/O error during streaming copy."
                        )
                    } catch (ex: SecurityException) {
                        StreamCopyOutcome(
                            status = STATUS_ERROR,
                            bytesCopied = totalBytes,
                            errorCode = CODE_PERMISSION_DENIED,
                            errorMessage = ex.message ?: "Permission revoked during streaming copy."
                        )
                    } catch (ex: Exception) {
                        StreamCopyOutcome(
                            status = STATUS_ERROR,
                            bytesCopied = totalBytes,
                            errorCode = CODE_PROVIDER_ERROR,
                            errorMessage = ex.message ?: "Unexpected error during streaming copy."
                        )
                    }
                }
            }
        }

        /**
         * Bounded streaming UTF-8 reader that refuses inputs exceeding maxBytes
         * instead of loading arbitrary files into memory. Always closes input.
         */
        fun readStreamUtf8Bounded(
            input: InputStream,
            maxBytes: Int = DEFAULT_MAX_READ_BYTES,
            bufferSize: Int = 8192,
            isCancelled: (() -> Boolean)? = null,
        ): BoundedReadOutcome {
            return input.use { inStream ->
                if (maxBytes <= 0) {
                    return@use BoundedReadOutcome(
                        status = STATUS_ERROR,
                        errorCode = CODE_IO_ERROR,
                        errorMessage = "maxBytes must be positive."
                    )
                }
                val chunkSize = bufferSize.coerceIn(MIN_BUFFER_BYTES, DEFAULT_COPY_BUFFER_BYTES)
                val buffer = ByteArray(chunkSize)
                val out = ByteArrayOutputStream(minOf(maxBytes, chunkSize))
                val digest = MessageDigest.getInstance("SHA-256")
                var totalBytes = 0L

                try {
                    while (true) {
                        if (isCancelled?.invoke() == true) {
                            return@use BoundedReadOutcome(
                                status = STATUS_CANCELLED,
                                bytesRead = totalBytes,
                                errorCode = CODE_CANCELLED,
                                errorMessage = "Streaming read cancelled."
                            )
                        }
                        val read = inStream.read(buffer)
                        if (read < 0) {
                            break
                        }
                        if (read == 0) {
                            continue
                        }
                        totalBytes += read.toLong()
                        if (totalBytes > maxBytes.toLong()) {
                            return@use BoundedReadOutcome(
                                status = STATUS_ERROR,
                                bytesRead = totalBytes,
                                errorCode = CODE_FILE_TOO_LARGE,
                                errorMessage = "File exceeds maximum UTF-8 read limit of $maxBytes bytes."
                            )
                        }
                        out.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                    }
                    BoundedReadOutcome(
                        status = STATUS_OK,
                        content = out.toString(StandardCharsets.UTF_8.name()),
                        bytesRead = totalBytes,
                        sha256 = toHex(digest.digest()),
                    )
                } catch (ex: IOException) {
                    BoundedReadOutcome(
                        status = STATUS_ERROR,
                        bytesRead = totalBytes,
                        errorCode = CODE_IO_ERROR,
                        errorMessage = ex.message ?: "I/O error while reading file."
                    )
                } catch (ex: SecurityException) {
                    BoundedReadOutcome(
                        status = STATUS_ERROR,
                        bytesRead = totalBytes,
                        errorCode = CODE_PERMISSION_DENIED,
                        errorMessage = ex.message ?: "Permission revoked while reading file."
                    )
                } catch (ex: Exception) {
                    BoundedReadOutcome(
                        status = STATUS_ERROR,
                        bytesRead = totalBytes,
                        errorCode = CODE_PROVIDER_ERROR,
                        errorMessage = ex.message ?: "Unexpected error while reading file."
                    )
                }
            }
        }
    }

    data class StreamCopyOutcome(
        val status: String,
        val bytesCopied: Long,
        val sha256: String? = null,
        val cancelled: Boolean = false,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    )

    data class BoundedReadOutcome(
        val status: String,
        val content: String? = null,
        val bytesRead: Long = 0L,
        val sha256: String? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    )

    data class FileEntry(
        val uri: String,
        val name: String,
        val mimeType: String?,
        val isDirectory: Boolean,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
        val canRead: Boolean,
        val canWrite: Boolean,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("uri", uri)
            .put("name", name)
            .put("mimeType", mimeType ?: JSONObject.NULL)
            .put("isDirectory", isDirectory)
            .put("sizeBytes", sizeBytes)
            .put("lastModifiedMs", lastModifiedMs)
            .put("canRead", canRead)
            .put("canWrite", canWrite)
    }

    data class ListFilesResult(
        val ok: Boolean,
        val files: List<FileEntry> = emptyList(),
        val errorCode: String? = null,
        val errorMessage: String? = null,
    ) {
        fun toJson(): JSONObject {
            val arr = JSONArray()
            files.forEach { arr.put(it.toJson()) }
            return JSONObject()
                .put("ok", ok)
                .put("files", arr)
                .put("errorCode", errorCode ?: JSONObject.NULL)
                .put("errorMessage", errorMessage ?: JSONObject.NULL)
        }
    }

    data class CreateFileResult(
        val ok: Boolean,
        val file: FileEntry? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ok", ok)
            .put("file", file?.toJson() ?: JSONObject.NULL)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("errorMessage", errorMessage ?: JSONObject.NULL)
    }

    data class WriteFileResult(
        val ok: Boolean,
        val uri: String,
        val bytesWritten: Long = 0L,
        val sha256: String? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ok", ok)
            .put("uri", uri)
            .put("bytesWritten", bytesWritten)
            .put("sha256", sha256 ?: JSONObject.NULL)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("errorMessage", errorMessage ?: JSONObject.NULL)
    }

    data class ReadFileResult(
        val ok: Boolean,
        val uri: String,
        val content: String? = null,
        val bytesRead: Long = 0L,
        val sha256: String? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ok", ok)
            .put("uri", uri)
            .put("content", content ?: JSONObject.NULL)
            .put("bytesRead", bytesRead)
            .put("sha256", sha256 ?: JSONObject.NULL)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("errorMessage", errorMessage ?: JSONObject.NULL)
    }

    data class CopyFileResult(
        val ok: Boolean,
        val status: String,
        val sourceUri: String,
        val destination: FileEntry? = null,
        val bytesCopied: Long = 0L,
        val sha256: String? = null,
        val partialCleanedUp: Boolean? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ok", ok)
            .put("status", status)
            .put("sourceUri", sourceUri)
            .put("destination", destination?.toJson() ?: JSONObject.NULL)
            .put("bytesCopied", bytesCopied)
            .put("sha256", sha256 ?: JSONObject.NULL)
            .put("partialCleanedUp", partialCleanedUp ?: JSONObject.NULL)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("errorMessage", errorMessage ?: JSONObject.NULL)
    }

    data class DeleteFileResult(
        val ok: Boolean,
        val uri: String,
        val deleted: Boolean = false,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ok", ok)
            .put("uri", uri)
            .put("deleted", deleted)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("errorMessage", errorMessage ?: JSONObject.NULL)
    }

    private sealed class AuthorizedTree {
        data class Ready(
            val uri: Uri,
            val documentFile: DocumentFile,
            val validation: SafDirectoryManager.ValidationResult,
        ) : AuthorizedTree()

        data class Denied(
            val errorCode: String,
            val errorMessage: String,
        ) : AuthorizedTree()
    }

    private sealed class VerifiedChild {
        data class Ready(
            val uri: Uri,
            val documentFile: DocumentFile,
        ) : VerifiedChild()

        data class Denied(
            val errorCode: String,
            val errorMessage: String,
        ) : VerifiedChild()
    }

    private fun authorizeTree(
        rawTreeUri: String?,
        requireRead: Boolean,
        requireWrite: Boolean,
    ): AuthorizedTree {
        val validation = safManager.validateDirectory(rawTreeUri)
        if (!validation.valid) {
            return AuthorizedTree.Denied(
                errorCode = validation.errorCode ?: CODE_PROVIDER_ERROR,
                errorMessage = validation.errorMessage ?: "SAF directory is not accessible."
            )
        }
        if (requireRead && (!validation.hasPersistedRead || !validation.canRead)) {
            return AuthorizedTree.Denied(
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = "Directory does not have persisted read permission."
            )
        }
        if (requireWrite && (!validation.hasPersistedWrite || !validation.canWrite)) {
            return AuthorizedTree.Denied(
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = "Directory does not have persisted write permission."
            )
        }

        val parsedTree = SafDirectoryManager.validateContentUriString(validation.uri)
            ?: return AuthorizedTree.Denied(
                errorCode = CODE_INVALID_URI,
                errorMessage = "Validated tree URI could not be parsed."
            )

        val dir = try {
            DocumentFile.fromTreeUri(appContext, parsedTree)
        } catch (ex: SecurityException) {
            return AuthorizedTree.Denied(
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = ex.message ?: "Access to SAF tree was denied."
            )
        } catch (ex: Exception) {
            return AuthorizedTree.Denied(
                errorCode = CODE_PROVIDER_ERROR,
                errorMessage = ex.message ?: "Failed to open SAF tree handle."
            )
        } ?: return AuthorizedTree.Denied(
            errorCode = CODE_MISSING_DOCUMENT,
            errorMessage = "Document provider returned no handle for SAF tree."
        )

        return AuthorizedTree.Ready(parsedTree, dir, validation)
    }

    /**
     * Verifies a candidate child document URI belongs strictly inside the
     * authorized tree URI (same authority, same tree document ID, distinct
     * document ID so the tree root itself can never match).
     */
    fun verifyChildDocumentInTree(treeUri: Uri, rawChildUri: String?): Uri? {
        val childUri = SafDirectoryManager.validateContentUriString(rawChildUri) ?: return null
        if (childUri == treeUri) return null
        if (childUri.authority != treeUri.authority) return null
        if (childUri.fragment != null) return null

        return try {
            if (!DocumentsContract.isTreeUri(treeUri) || !DocumentsContract.isTreeUri(childUri)) {
                return null
            }
            val segments = childUri.pathSegments
            if (segments.size != 4 || segments[0] != "tree" || segments[2] != "document") {
                return null
            }
            val treeId = DocumentsContract.getTreeDocumentId(treeUri)
            val childTreeId = DocumentsContract.getTreeDocumentId(childUri)
            if (treeId.isNullOrBlank() || treeId != childTreeId) {
                return null
            }
            val childDocId = DocumentsContract.getDocumentId(childUri)
            if (childDocId.isNullOrBlank() || childDocId == treeId) {
                return null
            }
            if (childDocId.any { it.code < 0x20 || it.code == 0x7F }) {
                return null
            }
            if (childDocId.contains('\\')) {
                return null
            }
            if (childDocId.split('/').any { it == "." || it == ".." }) {
                return null
            }
            childUri
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveVerifiedChild(
        treeUri: Uri,
        rawChildUri: String?,
        mustBeFile: Boolean,
    ): VerifiedChild {
        val parsed = SafDirectoryManager.validateContentUriString(rawChildUri)
            ?: return VerifiedChild.Denied(
                errorCode = CODE_INVALID_URI,
                errorMessage = "Invalid child document URI."
            )

        if (parsed == treeUri) {
            return VerifiedChild.Denied(
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = "Refusing to operate directly on the SAF tree root."
            )
        }

        val childUri = verifyChildDocumentInTree(treeUri, rawChildUri)
            ?: return VerifiedChild.Denied(
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = "Document URI does not belong to the authorized SAF tree."
            )

        return try {
            val doc = DocumentFile.fromSingleUri(appContext, childUri)
                ?: return VerifiedChild.Denied(
                    errorCode = CODE_MISSING_DOCUMENT,
                    errorMessage = "Document provider returned no handle for child URI."
                )

            if (!doc.exists()) {
                return VerifiedChild.Denied(
                    errorCode = CODE_MISSING_DOCUMENT,
                    errorMessage = "Target document does not exist."
                )
            }

            if (mustBeFile && doc.isDirectory) {
                return VerifiedChild.Denied(
                    errorCode = CODE_NOT_A_FILE,
                    errorMessage = "Target document is a directory, not a file."
                )
            }

            VerifiedChild.Ready(childUri, doc)
        } catch (ex: SecurityException) {
            VerifiedChild.Denied(
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = ex.message ?: "Permission denied for child document."
            )
        } catch (ex: FileNotFoundException) {
            VerifiedChild.Denied(
                errorCode = CODE_MISSING_DOCUMENT,
                errorMessage = ex.message ?: "Target document could not be found."
            )
        } catch (ex: Exception) {
            VerifiedChild.Denied(
                errorCode = CODE_PROVIDER_ERROR,
                errorMessage = ex.message ?: "Document provider failed resolving child document."
            )
        }
    }

    private fun toFileEntry(doc: DocumentFile): FileEntry {
        return FileEntry(
            uri = doc.uri.toString(),
            name = try {
                doc.name ?: ""
            } catch (_: Exception) {
                ""
            },
            mimeType = try {
                doc.type
            } catch (_: Exception) {
                null
            },
            isDirectory = try {
                doc.isDirectory
            } catch (_: Exception) {
                false
            },
            sizeBytes = try {
                doc.length().coerceAtLeast(0L)
            } catch (_: Exception) {
                0L
            },
            lastModifiedMs = try {
                doc.lastModified().coerceAtLeast(0L)
            } catch (_: Exception) {
                0L
            },
            canRead = try {
                doc.canRead()
            } catch (_: Exception) {
                false
            },
            canWrite = try {
                doc.canWrite()
            } catch (_: Exception) {
                false
            },
        )
    }

    private fun openOutputStreamSafe(uri: Uri): OutputStream? {
        val resolver = appContext.contentResolver
        return try {
            resolver.openOutputStream(uri, "wt") ?: resolver.openOutputStream(uri, "w")
        } catch (_: IllegalArgumentException) {
            resolver.openOutputStream(uri, "w")
        } catch (_: UnsupportedOperationException) {
            resolver.openOutputStream(uri, "w")
        }
    }

    fun listFiles(rawTreeUri: String?): ListFilesResult {
        val auth = authorizeTree(rawTreeUri, requireRead = true, requireWrite = false)
        if (auth is AuthorizedTree.Denied) {
            return ListFilesResult(ok = false, errorCode = auth.errorCode, errorMessage = auth.errorMessage)
        }
        auth as AuthorizedTree.Ready

        return try {
            val entries = auth.documentFile.listFiles()
                .map { toFileEntry(it) }
                .sortedWith(compareBy<FileEntry>({ !it.isDirectory }, { it.name.lowercase() }))
            Log.i(TAG, "listFiles ok (authority=${auth.uri.authority}, count=${entries.size})")
            ListFilesResult(ok = true, files = entries)
        } catch (ex: SecurityException) {
            ListFilesResult(ok = false, errorCode = CODE_PERMISSION_DENIED, errorMessage = ex.message ?: "Permission denied listing directory.")
        } catch (ex: FileNotFoundException) {
            ListFilesResult(ok = false, errorCode = CODE_MISSING_DOCUMENT, errorMessage = ex.message ?: "Directory not found.")
        } catch (ex: Exception) {
            ListFilesResult(ok = false, errorCode = CODE_PROVIDER_ERROR, errorMessage = ex.message ?: "Failed listing directory.")
        }
    }

    fun createFile(
        rawTreeUri: String?,
        rawName: String?,
        mimeType: String = "text/plain",
    ): CreateFileResult {
        val validName = validateDisplayName(rawName)
            ?: return CreateFileResult(
                ok = false,
                errorCode = CODE_INVALID_NAME,
                errorMessage = "Invalid file name: path separators, dot segments, control characters, and blank names are rejected."
            )

        val auth = authorizeTree(rawTreeUri, requireRead = true, requireWrite = true)
        if (auth is AuthorizedTree.Denied) {
            return CreateFileResult(ok = false, errorCode = auth.errorCode, errorMessage = auth.errorMessage)
        }
        auth as AuthorizedTree.Ready

        return try {
            if (auth.documentFile.findFile(validName) != null) {
                return CreateFileResult(
                    ok = false,
                    errorCode = CODE_FILE_EXISTS,
                    errorMessage = "A file or directory with this name already exists; refusing to overwrite."
                )
            }

            val created = auth.documentFile.createFile(mimeType, validName)
                ?: return CreateFileResult(
                    ok = false,
                    errorCode = CODE_PROVIDER_ERROR,
                    errorMessage = "Document provider failed to create file."
                )

            val createdUri = created.uri
            if (verifyChildDocumentInTree(auth.uri, createdUri.toString()) == null) {
                // Never call delete() on a URI outside the authorized SAF tree.
                Log.w(TAG, "createFile rejected out-of-tree URI (authority=${auth.uri.authority})")
                return CreateFileResult(
                    ok = false,
                    errorCode = CODE_PROVIDER_ERROR,
                    errorMessage = "Provider returned a document URI outside the authorized SAF tree."
                )
            }

            val actualName = try {
                created.name
            } catch (_: Exception) {
                null
            }
            if (actualName != validName) {
                // Only remove the collision file if we can prove it is a brand-new,
                // empty file strictly inside the authorized tree (never an existing
                // non-empty user file or directory).
                val safeToDelete = try {
                    actualName != null && !created.isDirectory && created.length() == 0L
                } catch (_: Exception) {
                    false
                }
                if (safeToDelete) {
                    try {
                        created.delete()
                    } catch (_: Exception) {
                        // Best-effort cleanup of newly created empty collision file.
                    }
                }
                return CreateFileResult(
                    ok = false,
                    errorCode = CODE_FILE_EXISTS,
                    errorMessage = "Provider created a renamed file due to an existing collision; aborted."
                )
            }

            val entry = toFileEntry(created)
            Log.i(TAG, "createFile ok (authority=${auth.uri.authority})")
            CreateFileResult(ok = true, file = entry)
        } catch (ex: SecurityException) {
            CreateFileResult(ok = false, errorCode = CODE_PERMISSION_DENIED, errorMessage = ex.message ?: "Permission denied creating file.")
        } catch (ex: FileNotFoundException) {
            CreateFileResult(ok = false, errorCode = CODE_MISSING_DOCUMENT, errorMessage = ex.message ?: "Target directory no longer exists.")
        } catch (ex: Exception) {
            CreateFileResult(ok = false, errorCode = CODE_PROVIDER_ERROR, errorMessage = ex.message ?: "Failed creating file.")
        }
    }

    /**
     * Writes UTF-8 text into a newly created (empty) child file inside treeUri.
     * Refuses to overwrite non-empty existing files to protect user data.
     */
    fun writeUtf8(
        rawTreeUri: String?,
        rawFileUri: String?,
        content: String,
    ): WriteFileResult {
        val original = rawFileUri?.trim().orEmpty()
        val auth = authorizeTree(rawTreeUri, requireRead = true, requireWrite = true)
        if (auth is AuthorizedTree.Denied) {
            return WriteFileResult(ok = false, uri = original, errorCode = auth.errorCode, errorMessage = auth.errorMessage)
        }
        auth as AuthorizedTree.Ready

        val child = resolveVerifiedChild(auth.uri, rawFileUri, mustBeFile = true)
        if (child is VerifiedChild.Denied) {
            return WriteFileResult(ok = false, uri = original, errorCode = child.errorCode, errorMessage = child.errorMessage)
        }
        child as VerifiedChild.Ready

        val existingLength = try {
            child.documentFile.length()
        } catch (_: Exception) {
            -1L
        }
        // Fail closed on both non-empty (> 0) and unknown (-1 / query failure) sizes.
        if (existingLength != 0L) {
            return WriteFileResult(
                ok = false,
                uri = child.uri.toString(),
                errorCode = CODE_FILE_EXISTS,
                errorMessage = if (existingLength > 0L) {
                    "Refusing to overwrite non-empty existing file."
                } else {
                    "Refusing to write because existing file size could not be verified as empty."
                }
            )
        }

        // Verify via a 1-byte stream probe in case a provider reports length() == 0
        // for a virtual or unsized document that actually contains data.
        val isTrulyEmpty = try {
            val probeStream = appContext.contentResolver.openInputStream(child.uri)
                ?: return WriteFileResult(
                    ok = false,
                    uri = child.uri.toString(),
                    errorCode = CODE_IO_ERROR,
                    errorMessage = "Refusing to write: could not verify target file is empty (null InputStream)."
                )
            probeStream.use { it.read() == -1 }
        } catch (ex: SecurityException) {
            return WriteFileResult(
                ok = false,
                uri = child.uri.toString(),
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = ex.message ?: "Permission denied verifying target file is empty."
            )
        } catch (ex: Exception) {
            return WriteFileResult(
                ok = false,
                uri = child.uri.toString(),
                errorCode = CODE_IO_ERROR,
                errorMessage = ex.message ?: "Refusing to write: could not verify target file is empty."
            )
        }
        if (!isTrulyEmpty) {
            return WriteFileResult(
                ok = false,
                uri = child.uri.toString(),
                errorCode = CODE_FILE_EXISTS,
                errorMessage = "Refusing to overwrite non-empty existing file."
            )
        }

        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        return try {
            val outStream = openOutputStreamSafe(child.uri)
                ?: return WriteFileResult(
                    ok = false,
                    uri = child.uri.toString(),
                    errorCode = CODE_IO_ERROR,
                    errorMessage = "Document provider returned null OutputStream."
                )

            outStream.use { stream ->
                val digest = MessageDigest.getInstance("SHA-256")
                var offset = 0
                while (offset < bytes.size) {
                    val count = minOf(DEFAULT_COPY_BUFFER_BYTES, bytes.size - offset)
                    stream.write(bytes, offset, count)
                    digest.update(bytes, offset, count)
                    offset += count
                }
                stream.flush()
                val sha256 = toHex(digest.digest())
                Log.i(TAG, "writeUtf8 ok (authority=${auth.uri.authority}, bytes=${bytes.size})")
                WriteFileResult(
                    ok = true,
                    uri = child.uri.toString(),
                    bytesWritten = bytes.size.toLong(),
                    sha256 = sha256,
                )
            }
        } catch (ex: SecurityException) {
            WriteFileResult(ok = false, uri = child.uri.toString(), errorCode = CODE_PERMISSION_DENIED, errorMessage = ex.message ?: "Permission denied writing file.")
        } catch (ex: FileNotFoundException) {
            WriteFileResult(ok = false, uri = child.uri.toString(), errorCode = CODE_MISSING_DOCUMENT, errorMessage = ex.message ?: "Target file not found.")
        } catch (ex: IOException) {
            WriteFileResult(ok = false, uri = child.uri.toString(), errorCode = CODE_IO_ERROR, errorMessage = ex.message ?: "I/O error writing file.")
        } catch (ex: Exception) {
            WriteFileResult(ok = false, uri = child.uri.toString(), errorCode = CODE_PROVIDER_ERROR, errorMessage = ex.message ?: "Unexpected error writing file.")
        }
    }

    fun readUtf8(
        rawTreeUri: String?,
        rawFileUri: String?,
        maxBytes: Int = DEFAULT_MAX_READ_BYTES,
        isCancelled: (() -> Boolean)? = null,
    ): ReadFileResult {
        val original = rawFileUri?.trim().orEmpty()
        val auth = authorizeTree(rawTreeUri, requireRead = true, requireWrite = false)
        if (auth is AuthorizedTree.Denied) {
            return ReadFileResult(ok = false, uri = original, errorCode = auth.errorCode, errorMessage = auth.errorMessage)
        }
        auth as AuthorizedTree.Ready

        val child = resolveVerifiedChild(auth.uri, rawFileUri, mustBeFile = true)
        if (child is VerifiedChild.Denied) {
            return ReadFileResult(ok = false, uri = original, errorCode = child.errorCode, errorMessage = child.errorMessage)
        }
        child as VerifiedChild.Ready

        return try {
            val inStream = appContext.contentResolver.openInputStream(child.uri)
                ?: return ReadFileResult(
                    ok = false,
                    uri = child.uri.toString(),
                    errorCode = CODE_IO_ERROR,
                    errorMessage = "Document provider returned null InputStream."
                )

            val outcome = readStreamUtf8Bounded(inStream, maxBytes = maxBytes, isCancelled = isCancelled)
            if (outcome.status == STATUS_OK) {
                Log.i(TAG, "readUtf8 ok (authority=${auth.uri.authority}, bytes=${outcome.bytesRead})")
                ReadFileResult(
                    ok = true,
                    uri = child.uri.toString(),
                    content = outcome.content,
                    bytesRead = outcome.bytesRead,
                    sha256 = outcome.sha256,
                )
            } else {
                ReadFileResult(
                    ok = false,
                    uri = child.uri.toString(),
                    bytesRead = outcome.bytesRead,
                    errorCode = outcome.errorCode ?: CODE_IO_ERROR,
                    errorMessage = outcome.errorMessage ?: "Failed reading file."
                )
            }
        } catch (ex: SecurityException) {
            ReadFileResult(ok = false, uri = child.uri.toString(), errorCode = CODE_PERMISSION_DENIED, errorMessage = ex.message ?: "Permission denied reading file.")
        } catch (ex: FileNotFoundException) {
            ReadFileResult(ok = false, uri = child.uri.toString(), errorCode = CODE_MISSING_DOCUMENT, errorMessage = ex.message ?: "Source file not found.")
        } catch (ex: IOException) {
            ReadFileResult(ok = false, uri = child.uri.toString(), errorCode = CODE_IO_ERROR, errorMessage = ex.message ?: "I/O error reading file.")
        } catch (ex: Exception) {
            ReadFileResult(ok = false, uri = child.uri.toString(), errorCode = CODE_PROVIDER_ERROR, errorMessage = ex.message ?: "Unexpected error reading file.")
        }
    }

    /**
     * Streams sourceFileUri into a newly created destinationName inside treeUri
     * using a bounded buffer (64 KiB default). Never overwrites existing files.
     * On error or cancellation, cleans up ONLY the newly created destination file.
     */
    fun copyFile(
        rawTreeUri: String?,
        rawSourceFileUri: String?,
        rawDestinationName: String?,
        mimeType: String = "application/octet-stream",
        bufferSize: Int = DEFAULT_COPY_BUFFER_BYTES,
        expectedSha256: String? = null,
        isCancelled: (() -> Boolean)? = null,
    ): CopyFileResult {
        val originalSource = rawSourceFileUri?.trim().orEmpty()
        val auth = authorizeTree(rawTreeUri, requireRead = true, requireWrite = true)
        if (auth is AuthorizedTree.Denied) {
            return CopyFileResult(
                ok = false,
                status = STATUS_ERROR,
                sourceUri = originalSource,
                errorCode = auth.errorCode,
                errorMessage = auth.errorMessage,
            )
        }
        auth as AuthorizedTree.Ready

        val source = resolveVerifiedChild(auth.uri, rawSourceFileUri, mustBeFile = true)
        if (source is VerifiedChild.Denied) {
            return CopyFileResult(
                ok = false,
                status = STATUS_ERROR,
                sourceUri = originalSource,
                errorCode = source.errorCode,
                errorMessage = source.errorMessage,
            )
        }
        source as VerifiedChild.Ready

        val created = createFile(auth.uri.toString(), rawDestinationName, mimeType)
        if (!created.ok || created.file == null) {
            return CopyFileResult(
                ok = false,
                status = STATUS_ERROR,
                sourceUri = source.uri.toString(),
                errorCode = created.errorCode ?: CODE_PROVIDER_ERROR,
                errorMessage = created.errorMessage ?: "Failed to create destination file.",
            )
        }

        val destUri = Uri.parse(created.file.uri)
        val cleanupNewDest: () -> Boolean = cleanup@{
            if (destUri == source.uri || verifyChildDocumentInTree(auth.uri, destUri.toString()) == null) {
                return@cleanup false
            }
            try {
                val destDoc = DocumentFile.fromSingleUri(appContext, destUri)
                destDoc?.delete() == true
            } catch (_: Exception) {
                false
            }
        }

        val startedMs = System.currentTimeMillis()
        return try {
            val inStream = appContext.contentResolver.openInputStream(source.uri)
            if (inStream == null) {
                val cleaned = cleanupNewDest()
                return CopyFileResult(
                    ok = false,
                    status = STATUS_ERROR,
                    sourceUri = source.uri.toString(),
                    partialCleanedUp = cleaned,
                    errorCode = CODE_IO_ERROR,
                    errorMessage = "Document provider returned null InputStream for source file.",
                )
            }

            val outcome = inStream.use { safeInput ->
                val outStream = openOutputStreamSafe(destUri)
                    ?: return@use StreamCopyOutcome(
                        status = STATUS_ERROR,
                        bytesCopied = 0L,
                        errorCode = CODE_IO_ERROR,
                        errorMessage = "Document provider returned null OutputStream for destination file.",
                    )
                streamCopyWithDigest(safeInput, outStream, bufferSize = bufferSize, isCancelled = isCancelled)
            }

            if (outcome.status == STATUS_OK) {
                if (expectedSha256 != null && !expectedSha256.equals(outcome.sha256, ignoreCase = true)) {
                    val cleaned = cleanupNewDest()
                    Log.w(TAG, "copyFile sha256 mismatch (authority=${auth.uri.authority}, bytes=${outcome.bytesCopied}, cleaned=$cleaned)")
                    return CopyFileResult(
                        ok = false,
                        status = STATUS_ERROR,
                        sourceUri = source.uri.toString(),
                        bytesCopied = outcome.bytesCopied,
                        sha256 = outcome.sha256,
                        partialCleanedUp = cleaned,
                        errorCode = CODE_IO_ERROR,
                        errorMessage = "Copied file SHA-256 digest did not match expected value."
                    )
                }
                val refreshed = try {
                    DocumentFile.fromSingleUri(appContext, destUri)?.let { toFileEntry(it) } ?: created.file
                } catch (_: Exception) {
                    created.file
                }
                val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
                Log.i(TAG, "copyFile ok (authority=${auth.uri.authority}, bytes=${outcome.bytesCopied}, elapsedMs=$elapsedMs)")
                CopyFileResult(
                    ok = true,
                    status = STATUS_OK,
                    sourceUri = source.uri.toString(),
                    destination = refreshed,
                    bytesCopied = outcome.bytesCopied,
                    sha256 = outcome.sha256,
                )
            } else {
                val cleaned = cleanupNewDest()
                Log.w(TAG, "copyFile ${outcome.status} (authority=${auth.uri.authority}, bytes=${outcome.bytesCopied}, cleaned=$cleaned)")
                CopyFileResult(
                    ok = false,
                    status = outcome.status,
                    sourceUri = source.uri.toString(),
                    bytesCopied = outcome.bytesCopied,
                    partialCleanedUp = cleaned,
                    errorCode = outcome.errorCode ?: CODE_IO_ERROR,
                    errorMessage = outcome.errorMessage ?: "Streaming copy failed.",
                )
            }
        } catch (ex: SecurityException) {
            val cleaned = cleanupNewDest()
            CopyFileResult(
                ok = false,
                status = STATUS_ERROR,
                sourceUri = source.uri.toString(),
                partialCleanedUp = cleaned,
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = ex.message ?: "Permission denied during copy.",
            )
        } catch (ex: FileNotFoundException) {
            val cleaned = cleanupNewDest()
            CopyFileResult(
                ok = false,
                status = STATUS_ERROR,
                sourceUri = source.uri.toString(),
                partialCleanedUp = cleaned,
                errorCode = CODE_MISSING_DOCUMENT,
                errorMessage = ex.message ?: "Source or destination file disappeared during copy.",
            )
        } catch (ex: IOException) {
            val cleaned = cleanupNewDest()
            CopyFileResult(
                ok = false,
                status = STATUS_ERROR,
                sourceUri = source.uri.toString(),
                partialCleanedUp = cleaned,
                errorCode = CODE_IO_ERROR,
                errorMessage = ex.message ?: "I/O error during copy.",
            )
        } catch (ex: Exception) {
            val cleaned = cleanupNewDest()
            CopyFileResult(
                ok = false,
                status = STATUS_ERROR,
                sourceUri = source.uri.toString(),
                partialCleanedUp = cleaned,
                errorCode = CODE_PROVIDER_ERROR,
                errorMessage = ex.message ?: "Unexpected error during copy.",
            )
        }
    }

    /**
     * Deletes a single file strictly inside treeUri. Never deletes the tree root
     * or directories.
     */
    fun deleteFile(rawTreeUri: String?, rawFileUri: String?): DeleteFileResult {
        val original = rawFileUri?.trim().orEmpty()
        val auth = authorizeTree(rawTreeUri, requireRead = true, requireWrite = true)
        if (auth is AuthorizedTree.Denied) {
            return DeleteFileResult(ok = false, uri = original, errorCode = auth.errorCode, errorMessage = auth.errorMessage)
        }
        auth as AuthorizedTree.Ready

        val child = resolveVerifiedChild(auth.uri, rawFileUri, mustBeFile = true)
        if (child is VerifiedChild.Denied) {
            return DeleteFileResult(ok = false, uri = original, errorCode = child.errorCode, errorMessage = child.errorMessage)
        }
        child as VerifiedChild.Ready

        return try {
            val deleted = child.documentFile.delete()
            if (!deleted) {
                return DeleteFileResult(
                    ok = false,
                    uri = child.uri.toString(),
                    deleted = false,
                    errorCode = CODE_IO_ERROR,
                    errorMessage = "Document provider returned false when deleting file."
                )
            }
            Log.i(TAG, "deleteFile ok (authority=${auth.uri.authority})")
            DeleteFileResult(ok = true, uri = child.uri.toString(), deleted = true)
        } catch (ex: SecurityException) {
            DeleteFileResult(ok = false, uri = child.uri.toString(), errorCode = CODE_PERMISSION_DENIED, errorMessage = ex.message ?: "Permission denied deleting file.")
        } catch (ex: FileNotFoundException) {
            DeleteFileResult(ok = false, uri = child.uri.toString(), errorCode = CODE_MISSING_DOCUMENT, errorMessage = ex.message ?: "Target file not found.")
        } catch (ex: Exception) {
            DeleteFileResult(ok = false, uri = child.uri.toString(), errorCode = CODE_PROVIDER_ERROR, errorMessage = ex.message ?: "Failed deleting file.")
        }
    }

    // -------------------------------------------------------------------------
    // FULL-DIRECTORY SAF EXPORT HELPERS (Phase 3H+)
    // -------------------------------------------------------------------------

    data class EnsureDirectoryResult(
        val ok: Boolean,
        val directoryUri: Uri? = null,
        val directoryDocument: DocumentFile? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    )

    data class ScopedFileResult(
        val ok: Boolean,
        val fileUri: Uri? = null,
        val existed: Boolean = false,
        val existingSizeBytes: Long = 0L,
        val skipped: Boolean = false,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    )

    data class ExportedFileItem(
        val relativePath: String,
        val sizeBytes: Long,
        val mimeType: String?,
    )

    data class ListExportedFilesResult(
        val ok: Boolean,
        val files: List<ExportedFileItem> = emptyList(),
        val totalSizeBytes: Long = 0L,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    )

    data class ExportedAssetStreamResult(
        val ok: Boolean,
        val inputStream: java.io.InputStream? = null,
        val mimeType: String? = null,
        val sizeBytes: Long = -1L,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    )

    data class DeleteDirectoryResult(
        val ok: Boolean,
        val deleted: Boolean = false,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    )

    /**
     * Walks a validated relative directory path segment-by-segment strictly inside
     * the authorized SAF tree. Returns the actual [DocumentFile] instance (never
     * relying on `DocumentFile.fromTreeUri(childUri)`, which ignores child IDs and
     * returns the tree root on AndroidX).
     */
    private fun resolveSubdirectory(
        rawTreeUri: String?,
        relativeDirPath: String,
        requireWrite: Boolean,
        createMissing: Boolean,
    ): EnsureDirectoryResult {
        val auth = authorizeTree(rawTreeUri, requireRead = true, requireWrite = requireWrite)
        if (auth is AuthorizedTree.Denied) {
            return EnsureDirectoryResult(ok = false, errorCode = auth.errorCode, errorMessage = auth.errorMessage)
        }
        auth as AuthorizedTree.Ready

        val cleaned = relativeDirPath.trim().trim('/')
        if (cleaned.isEmpty()) {
            return EnsureDirectoryResult(
                ok = true,
                directoryUri = auth.uri,
                directoryDocument = auth.documentFile,
            )
        }
        if (cleaned.contains('\\') || cleaned.contains(':')) {
            return EnsureDirectoryResult(
                ok = false,
                errorCode = CODE_INVALID_NAME,
                errorMessage = "Invalid directory path separators."
            )
        }

        val segments = cleaned.split('/')
        var currentDir: DocumentFile = auth.documentFile
        return try {
            for (seg in segments) {
                val validSeg = validateDisplayName(seg)
                    ?: return EnsureDirectoryResult(
                        ok = false,
                        errorCode = CODE_INVALID_NAME,
                        errorMessage = "Invalid directory segment \"$seg\"."
                    )
                val existing = currentDir.findFile(validSeg)
                val nextDir = if (existing != null) {
                    if (!existing.isDirectory) {
                        return EnsureDirectoryResult(
                            ok = false,
                            errorCode = CODE_FILE_EXISTS,
                            errorMessage = "A file already exists where directory \"$validSeg\" is required."
                        )
                    }
                    if (verifyChildDocumentInTree(auth.uri, existing.uri.toString()) == null) {
                        return EnsureDirectoryResult(
                            ok = false,
                            errorCode = CODE_PERMISSION_DENIED,
                            errorMessage = "Subdirectory URI escaped the authorized SAF tree."
                        )
                    }
                    existing
                } else {
                    if (!createMissing) {
                        return EnsureDirectoryResult(
                            ok = false,
                            errorCode = CODE_MISSING_DOCUMENT,
                            errorMessage = "Export folder segment \"$validSeg\" was not found."
                        )
                    }
                    val created = currentDir.createDirectory(validSeg)
                        ?: return EnsureDirectoryResult(
                            ok = false,
                            errorCode = CODE_PROVIDER_ERROR,
                            errorMessage = "Document provider failed creating directory \"$validSeg\"."
                        )
                    if (verifyChildDocumentInTree(auth.uri, created.uri.toString()) == null) {
                        return EnsureDirectoryResult(
                            ok = false,
                            errorCode = CODE_PROVIDER_ERROR,
                            errorMessage = "Created directory URI escaped the authorized SAF tree."
                        )
                    }
                    created
                }
                currentDir = nextDir
            }
            EnsureDirectoryResult(
                ok = true,
                directoryUri = currentDir.uri,
                directoryDocument = currentDir,
            )
        } catch (ex: SecurityException) {
            EnsureDirectoryResult(ok = false, errorCode = CODE_PERMISSION_DENIED, errorMessage = ex.message ?: "SAF permission revoked accessing folder.")
        } catch (ex: FileNotFoundException) {
            EnsureDirectoryResult(ok = false, errorCode = CODE_MISSING_DOCUMENT, errorMessage = ex.message ?: "SAF parent directory missing.")
        } catch (ex: Exception) {
            EnsureDirectoryResult(ok = false, errorCode = CODE_PROVIDER_ERROR, errorMessage = ex.message ?: "Failed accessing SAF folder structure.")
        }
    }

    /**
     * Ensures nested subdirectories exist strictly inside the authorized SAF tree.
     * Validates every path segment and refuses to replace a regular file with a folder.
     */
    fun ensureSubdirectory(
        rawTreeUri: String?,
        relativeDirPath: String,
    ): EnsureDirectoryResult {
        return resolveSubdirectory(
            rawTreeUri = rawTreeUri,
            relativeDirPath = relativeDirPath,
            requireWrite = true,
            createMissing = true,
        )
    }

    /**
     * Prepares a destination file strictly inside [parentDocOverride] (or the resolved
     * tree root when [parentDirUri] equals the authorized tree URI).
     * Never calls `DocumentFile.fromTreeUri(childUri)` because AndroidX ignores child
     * document IDs there and writes into the root directory instead.
     */
    fun prepareExportFileInDirectory(
        rawTreeUri: String?,
        parentDirUri: Uri,
        rawFileName: String,
        mimeType: String,
        duplicatePolicy: String,
        expectedSizeBytes: Long,
        parentDocOverride: DocumentFile? = null,
    ): ScopedFileResult {
        val validName = validateDisplayName(rawFileName)
            ?: return ScopedFileResult(
                ok = false,
                errorCode = CODE_INVALID_NAME,
                errorMessage = "Invalid file name \"$rawFileName\"."
            )

        val auth = authorizeTree(rawTreeUri, requireRead = true, requireWrite = true)
        if (auth is AuthorizedTree.Denied) {
            return ScopedFileResult(ok = false, errorCode = auth.errorCode, errorMessage = auth.errorMessage)
        }
        auth as AuthorizedTree.Ready

        if (parentDirUri != auth.uri && verifyChildDocumentInTree(auth.uri, parentDirUri.toString()) == null) {
            return ScopedFileResult(
                ok = false,
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = "Export subdirectory does not belong to the authorized SAF tree."
            )
        }

        val parentDoc: DocumentFile = when {
            parentDocOverride != null -> {
                if (parentDocOverride.uri != auth.uri &&
                    verifyChildDocumentInTree(auth.uri, parentDocOverride.uri.toString()) == null
                ) {
                    return ScopedFileResult(
                        ok = false,
                        errorCode = CODE_PERMISSION_DENIED,
                        errorMessage = "Export subdirectory document does not belong to the authorized SAF tree."
                    )
                }
                parentDocOverride
            }
            parentDirUri == auth.uri -> auth.documentFile
            else -> return ScopedFileResult(
                ok = false,
                errorCode = CODE_PROVIDER_ERROR,
                errorMessage = "Export subdirectory handle was missing; refusing to fall back to root folder."
            )
        }

        return try {
            val existing = parentDoc.findFile(validName)
            if (existing != null) {
                if (existing.isDirectory) {
                    return ScopedFileResult(
                        ok = false,
                        errorCode = CODE_FILE_EXISTS,
                        errorMessage = "A directory with name \"$validName\" already exists."
                    )
                }
                if (verifyChildDocumentInTree(auth.uri, existing.uri.toString()) == null) {
                    return ScopedFileResult(
                        ok = false,
                        errorCode = CODE_PERMISSION_DENIED,
                        errorMessage = "Existing file URI escaped the authorized SAF tree."
                    )
                }
                val existingSize = try {
                    existing.length().coerceAtLeast(0L)
                } catch (_: Exception) {
                    -1L
                }
                when (duplicatePolicy) {
                    "skip" -> {
                        if (existingSize == expectedSizeBytes && expectedSizeBytes >= 0L) {
                            return ScopedFileResult(
                                ok = true,
                                fileUri = existing.uri,
                                existed = true,
                                existingSizeBytes = existingSize,
                                skipped = true,
                            )
                        }
                        // Size mismatch means prior copy was incomplete: overwrite safely inside game folder.
                        return ScopedFileResult(
                            ok = true,
                            fileUri = existing.uri,
                            existed = true,
                            existingSizeBytes = existingSize,
                            skipped = false,
                        )
                    }
                    "replace" -> {
                        return ScopedFileResult(
                            ok = true,
                            fileUri = existing.uri,
                            existed = true,
                            existingSizeBytes = existingSize,
                            skipped = false,
                        )
                    }
                    else -> {
                        return ScopedFileResult(
                            ok = false,
                            errorCode = CODE_FILE_EXISTS,
                            errorMessage = "File \"$validName\" already exists in the destination folder."
                        )
                    }
                }
            }

            val created = parentDoc.createFile(mimeType, validName)
                ?: return ScopedFileResult(
                    ok = false,
                    errorCode = CODE_PROVIDER_ERROR,
                    errorMessage = "Document provider failed creating \"$validName\"."
                )
            if (verifyChildDocumentInTree(auth.uri, created.uri.toString()) == null) {
                return ScopedFileResult(
                    ok = false,
                    errorCode = CODE_PROVIDER_ERROR,
                    errorMessage = "Created file URI escaped the authorized SAF tree."
                )
            }
            ScopedFileResult(ok = true, fileUri = created.uri, existed = false)
        } catch (ex: SecurityException) {
            ScopedFileResult(ok = false, errorCode = CODE_PERMISSION_DENIED, errorMessage = ex.message ?: "SAF permission revoked preparing file.")
        } catch (ex: FileNotFoundException) {
            ScopedFileResult(ok = false, errorCode = CODE_MISSING_DOCUMENT, errorMessage = ex.message ?: "SAF directory disappeared.")
        } catch (ex: Exception) {
            ScopedFileResult(ok = false, errorCode = CODE_PROVIDER_ERROR, errorMessage = ex.message ?: "Failed preparing SAF destination file.")
        }
    }

    /**
     * Lists files recursively inside a single exported game folder strictly under
     * [rawTreeUri]. Refuses empty/root folder names and traversal segments.
     */
    fun listExportedFiles(
        rawTreeUri: String?,
        rawFolderName: String?,
        maxFiles: Int = 5_000,
        maxDepth: Int = 16,
    ): ListExportedFilesResult {
        val validFolder = validateDisplayName(rawFolderName)
            ?: return ListExportedFilesResult(
                ok = false,
                errorCode = CODE_INVALID_NAME,
                errorMessage = "Invalid exported game folder name."
            )
        val dirRes = resolveSubdirectory(
            rawTreeUri = rawTreeUri,
            relativeDirPath = validFolder,
            requireWrite = false,
            createMissing = false,
        )
        if (!dirRes.ok || dirRes.directoryDocument == null) {
            return ListExportedFilesResult(
                ok = false,
                errorCode = dirRes.errorCode ?: CODE_MISSING_DOCUMENT,
                errorMessage = dirRes.errorMessage ?: "Exported game folder was not found."
            )
        }
        val auth = authorizeTree(rawTreeUri, requireRead = true, requireWrite = false)
        if (auth is AuthorizedTree.Denied) {
            return ListExportedFilesResult(
                ok = false,
                errorCode = auth.errorCode,
                errorMessage = auth.errorMessage
            )
        }
        auth as AuthorizedTree.Ready

        val collected = ArrayList<ExportedFileItem>()
        var totalSize = 0L

        fun walk(dir: DocumentFile, prefix: String, depth: Int) {
            if (depth > maxDepth || collected.size >= maxFiles) {
                return
            }
            val children = try {
                dir.listFiles()
            } catch (_: Exception) {
                return
            }
            for (child in children) {
                if (collected.size >= maxFiles) break
                val name = child.name ?: continue
                if (validateDisplayName(name) == null) continue
                if (verifyChildDocumentInTree(auth.uri, child.uri.toString()) == null) continue
                val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                if (child.isDirectory) {
                    walk(child, rel, depth + 1)
                } else if (child.isFile) {
                    val sz = try {
                        child.length().coerceAtLeast(0L)
                    } catch (_: Exception) {
                        0L
                    }
                    totalSize += sz
                    collected.add(
                        ExportedFileItem(
                            relativePath = rel,
                            sizeBytes = sz,
                            mimeType = child.type,
                        )
                    )
                }
            }
        }

        return try {
            walk(dirRes.directoryDocument, "", 0)
            ListExportedFilesResult(
                ok = true,
                files = collected,
                totalSizeBytes = totalSize,
            )
        } catch (ex: SecurityException) {
            ListExportedFilesResult(
                ok = false,
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = ex.message ?: "SAF permission revoked reading exported game folder."
            )
        } catch (ex: Exception) {
            ListExportedFilesResult(
                ok = false,
                errorCode = CODE_PROVIDER_ERROR,
                errorMessage = ex.message ?: "Failed reading exported game folder."
            )
        }
    }

    /**
     * Opens a read-only [java.io.InputStream] for a single asset strictly confined
     * inside `(rawTreeUri, rawFolderName)`. Rejects traversal, backslashes, colons,
     * absolute paths, and any document URI escaping the authorized SAF tree.
     */
    fun openExportedAssetStream(
        rawTreeUri: String?,
        rawFolderName: String?,
        rawRelativeAssetPath: String?,
    ): ExportedAssetStreamResult {
        val validFolder = validateDisplayName(rawFolderName)
            ?: return ExportedAssetStreamResult(
                ok = false,
                errorCode = CODE_INVALID_NAME,
                errorMessage = "Invalid exported game folder name."
            )
        val rawPath = rawRelativeAssetPath?.trim()?.trimStart('/') ?: ""
        if (rawPath.isEmpty() || rawPath.contains('\\') || rawPath.contains(':') || rawPath.contains('\u0000')) {
            return ExportedAssetStreamResult(
                ok = false,
                errorCode = CODE_INVALID_NAME,
                errorMessage = "Invalid asset path."
            )
        }
        val segments = rawPath.split('/')
        for (seg in segments) {
            if (validateDisplayName(seg) == null) {
                return ExportedAssetStreamResult(
                    ok = false,
                    errorCode = CODE_INVALID_NAME,
                    errorMessage = "Invalid asset path segment."
                )
            }
        }

        val auth = authorizeTree(rawTreeUri, requireRead = true, requireWrite = false)
        if (auth is AuthorizedTree.Denied) {
            return ExportedAssetStreamResult(
                ok = false,
                errorCode = auth.errorCode,
                errorMessage = auth.errorMessage
            )
        }
        auth as AuthorizedTree.Ready

        val folderRes = resolveSubdirectory(
            rawTreeUri = rawTreeUri,
            relativeDirPath = validFolder,
            requireWrite = false,
            createMissing = false,
        )
        if (!folderRes.ok || folderRes.directoryDocument == null) {
            return ExportedAssetStreamResult(
                ok = false,
                errorCode = folderRes.errorCode ?: CODE_MISSING_DOCUMENT,
                errorMessage = folderRes.errorMessage ?: "Exported game folder not found."
            )
        }

        return try {
            var current: DocumentFile = folderRes.directoryDocument
            for (i in segments.indices) {
                val seg = segments[i]
                val next = current.findFile(seg)
                    ?: return ExportedAssetStreamResult(
                        ok = false,
                        errorCode = CODE_MISSING_DOCUMENT,
                        errorMessage = "Asset not found in exported folder."
                    )
                if (verifyChildDocumentInTree(auth.uri, next.uri.toString()) == null) {
                    return ExportedAssetStreamResult(
                        ok = false,
                        errorCode = CODE_PERMISSION_DENIED,
                        errorMessage = "Asset URI escaped the authorized SAF tree."
                    )
                }
                val isLast = i == segments.lastIndex
                if (isLast) {
                    if (!next.isFile) {
                        return ExportedAssetStreamResult(
                            ok = false,
                            errorCode = CODE_MISSING_DOCUMENT,
                            errorMessage = "Asset path is not a file."
                        )
                    }
                    val stream = appContext.contentResolver.openInputStream(next.uri)
                        ?: return ExportedAssetStreamResult(
                            ok = false,
                            errorCode = CODE_IO_ERROR,
                            errorMessage = "Could not open stream for exported asset."
                        )
                    val sz = try {
                        next.length()
                    } catch (_: Exception) {
                        -1L
                    }
                    return ExportedAssetStreamResult(
                        ok = true,
                        inputStream = stream,
                        mimeType = next.type,
                        sizeBytes = sz,
                    )
                } else {
                    if (!next.isDirectory) {
                        return ExportedAssetStreamResult(
                            ok = false,
                            errorCode = CODE_MISSING_DOCUMENT,
                            errorMessage = "Parent asset path is not a directory."
                        )
                    }
                    current = next
                }
            }
            ExportedAssetStreamResult(
                ok = false,
                errorCode = CODE_MISSING_DOCUMENT,
                errorMessage = "Asset not found."
            )
        } catch (ex: SecurityException) {
            ExportedAssetStreamResult(
                ok = false,
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = ex.message ?: "SAF permission revoked opening asset."
            )
        } catch (ex: FileNotFoundException) {
            ExportedAssetStreamResult(
                ok = false,
                errorCode = CODE_MISSING_DOCUMENT,
                errorMessage = ex.message ?: "Exported asset missing."
            )
        } catch (ex: Exception) {
            ExportedAssetStreamResult(
                ok = false,
                errorCode = CODE_PROVIDER_ERROR,
                errorMessage = ex.message ?: "Failed opening exported asset."
            )
        }
    }

    /**
     * Deletes ONLY the single named exported game subdirectory strictly inside
     * [rawTreeUri]. Never deletes the tree root, sibling folders, or unrelated files.
     */
    fun deleteExportedDirectory(
        rawTreeUri: String?,
        rawFolderName: String?,
    ): DeleteDirectoryResult {
        val validFolder = validateDisplayName(rawFolderName)
            ?: return DeleteDirectoryResult(
                ok = false,
                errorCode = CODE_INVALID_NAME,
                errorMessage = "Refusing to delete invalid or root folder name."
            )

        val auth = authorizeTree(rawTreeUri, requireRead = true, requireWrite = true)
        if (auth is AuthorizedTree.Denied) {
            return DeleteDirectoryResult(
                ok = false,
                errorCode = auth.errorCode,
                errorMessage = auth.errorMessage
            )
        }
        auth as AuthorizedTree.Ready

        val targetRes = resolveSubdirectory(
            rawTreeUri = rawTreeUri,
            relativeDirPath = validFolder,
            requireWrite = true,
            createMissing = false,
        )
        if (!targetRes.ok || targetRes.directoryDocument == null) {
            if (targetRes.errorCode == CODE_MISSING_DOCUMENT) {
                return DeleteDirectoryResult(ok = true, deleted = false)
            }
            return DeleteDirectoryResult(
                ok = false,
                errorCode = targetRes.errorCode ?: CODE_PROVIDER_ERROR,
                errorMessage = targetRes.errorMessage ?: "Could not locate exported folder."
            )
        }
        val targetDoc = targetRes.directoryDocument
        if (targetDoc.uri == auth.uri || verifyChildDocumentInTree(auth.uri, targetDoc.uri.toString()) == null) {
            return DeleteDirectoryResult(
                ok = false,
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = "Refusing to delete SAF root or out-of-tree directory."
            )
        }
        if (!targetDoc.isDirectory) {
            return DeleteDirectoryResult(
                ok = false,
                errorCode = CODE_INVALID_NAME,
                errorMessage = "Target is not a directory."
            )
        }

        return try {
            val deleted = targetDoc.delete()
            if (!deleted) {
                return DeleteDirectoryResult(
                    ok = false,
                    deleted = false,
                    errorCode = CODE_IO_ERROR,
                    errorMessage = "Document provider refused to delete the exported folder."
                )
            }
            Log.i(TAG, "deleteExportedDirectory ok (authority=${auth.uri.authority})")
            DeleteDirectoryResult(ok = true, deleted = true)
        } catch (ex: SecurityException) {
            DeleteDirectoryResult(
                ok = false,
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = ex.message ?: "SAF permission revoked deleting exported folder."
            )
        } catch (ex: Exception) {
            DeleteDirectoryResult(
                ok = false,
                errorCode = CODE_PROVIDER_ERROR,
                errorMessage = ex.message ?: "Failed deleting exported folder."
            )
        }
    }

    fun openChildOutputStream(uri: Uri): OutputStream? = openOutputStreamSafe(uri)
}
