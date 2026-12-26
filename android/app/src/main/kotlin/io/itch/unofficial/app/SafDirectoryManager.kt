package io.itch.unofficial.app

import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException

/**
 * Phase 3E native Android Storage Access Framework (SAF) foundation.
 *
 * Manages ACTION_OPEN_DOCUMENT_TREE directory selection, persisted URI
 * permissions, and safe DocumentFile/ContentResolver access without broad
 * storage permissions (no MANAGE_EXTERNAL_STORAGE) and without converting
 * content:// URIs into fake filesystem paths.
 */
class SafDirectoryManager(private val appContext: Context) {

    companion object {
        private const val TAG = "SafDirectoryManager"
        private const val MAX_URI_LENGTH = 2048

        const val STATUS_SELECTED = "selected"
        const val STATUS_CANCELLED = "cancelled"
        const val STATUS_PERMISSION_DENIED = "permission_denied"
        const val STATUS_PROVIDER_ERROR = "provider_error"

        const val VALIDATION_VALID = "valid"
        const val VALIDATION_INVALID_URI = "invalid_uri"
        const val VALIDATION_PERMISSION_MISSING = "permission_missing"
        const val VALIDATION_PERMISSION_REVOKED = "permission_revoked"
        const val VALIDATION_MISSING_DOCUMENT = "missing_document"
        const val VALIDATION_NOT_A_DIRECTORY = "not_a_directory"
        const val VALIDATION_PROVIDER_ERROR = "provider_error"

        const val CODE_INVALID_URI = "INVALID_URI"
        const val CODE_PERMISSION_DENIED = "PERMISSION_DENIED"
        const val CODE_MISSING_DOCUMENT = "MISSING_DOCUMENT"
        const val CODE_NOT_A_DIRECTORY = "NOT_A_DIRECTORY"
        const val CODE_PROVIDER_ERROR = "PROVIDER_ERROR"
        const val CODE_PICKER_BUSY = "PICKER_ALREADY_ACTIVE"

        /**
         * Pure syntactic validation for SAF URIs. Never trusts JS input and
         * rejects control characters, non-content schemes, and blank authorities.
         */
        fun validateContentUriString(rawUri: String?): Uri? {
            if (rawUri == null) return null
            // Check control characters before trimming, since trim() strips
            // leading/trailing CR and LF characters.
            if (rawUri.any { it.code < 0x20 || it.code == 0x7F }) return null
            val trimmed = rawUri.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_URI_LENGTH) return null

            val parsed = try {
                Uri.parse(trimmed)
            } catch (_: Exception) {
                return null
            } ?: return null

            val scheme = parsed.scheme?.lowercase()
            val authority = parsed.authority
            if (scheme != "content" || authority.isNullOrBlank()) {
                return null
            }
            return parsed
        }
    }

    data class DirectoryInfo(
        val uri: String,
        val displayName: String?,
        val authority: String,
        val hasPersistedRead: Boolean,
        val hasPersistedWrite: Boolean,
        val persistedAtMs: Long,
        val exists: Boolean,
        val isDirectory: Boolean,
        val canRead: Boolean,
        val canWrite: Boolean,
        val accessible: Boolean,
        val status: String,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("uri", uri)
            .put("displayName", displayName ?: JSONObject.NULL)
            .put("authority", authority)
            .put("hasPersistedRead", hasPersistedRead)
            .put("hasPersistedWrite", hasPersistedWrite)
            .put("persistedAtMs", persistedAtMs)
            .put("exists", exists)
            .put("isDirectory", isDirectory)
            .put("canRead", canRead)
            .put("canWrite", canWrite)
            .put("accessible", accessible)
            .put("status", status)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("errorMessage", errorMessage ?: JSONObject.NULL)
    }

    data class SelectResult(
        val status: String,
        val directory: DirectoryInfo? = null,
        val code: String? = null,
        val message: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("status", status)
            .put("directory", directory?.toJson() ?: JSONObject.NULL)
            .put("code", code ?: JSONObject.NULL)
            .put("message", message ?: JSONObject.NULL)
    }

    data class ValidationResult(
        val valid: Boolean,
        val status: String,
        val uri: String,
        val displayName: String? = null,
        val authority: String? = null,
        val hasPersistedRead: Boolean = false,
        val hasPersistedWrite: Boolean = false,
        val persistedAtMs: Long? = null,
        val exists: Boolean = false,
        val isDirectory: Boolean = false,
        val canRead: Boolean = false,
        val canWrite: Boolean = false,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("valid", valid)
            .put("status", status)
            .put("uri", uri)
            .put("displayName", displayName ?: JSONObject.NULL)
            .put("authority", authority ?: JSONObject.NULL)
            .put("hasPersistedRead", hasPersistedRead)
            .put("hasPersistedWrite", hasPersistedWrite)
            .put("persistedAtMs", persistedAtMs ?: JSONObject.NULL)
            .put("exists", exists)
            .put("isDirectory", isDirectory)
            .put("canRead", canRead)
            .put("canWrite", canWrite)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("errorMessage", errorMessage ?: JSONObject.NULL)
    }

    data class ReleaseResult(
        val released: Boolean,
        val uri: String,
        val hadPermission: Boolean,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("released", released)
            .put("uri", uri)
            .put("hadPermission", hadPermission)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("errorMessage", errorMessage ?: JSONObject.NULL)
    }

    fun buildOpenDocumentTreeIntent(): Intent {
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
    }

    private fun isTreeUriSafe(uri: Uri): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                DocumentsContract.isTreeUri(uri)
            } else {
                val segments = uri.pathSegments
                segments.size >= 2 && segments[0] == "tree"
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun findPersistedPermission(uri: Uri): UriPermission? {
        val resolver = appContext.contentResolver
        return try {
            resolver.persistedUriPermissions.firstOrNull { it.uri == uri }
        } catch (ex: Exception) {
            Log.w(TAG, "Unable to query persistedUriPermissions: ${ex.javaClass.simpleName}")
            null
        }
    }

    fun persistSelection(uri: Uri?, intentFlags: Int): SelectResult {
        if (uri == null) {
            return SelectResult(
                status = STATUS_PROVIDER_ERROR,
                code = CODE_PROVIDER_ERROR,
                message = "Document provider did not return a directory URI."
            )
        }

        val validated = validateContentUriString(uri.toString())
            ?: return SelectResult(
                status = STATUS_PROVIDER_ERROR,
                code = CODE_INVALID_URI,
                message = "Document provider returned a non-content or malformed URI."
            )

        if (!isTreeUriSafe(validated)) {
            return SelectResult(
                status = STATUS_PROVIDER_ERROR,
                code = CODE_NOT_A_DIRECTORY,
                message = "Selected URI is not a SAF directory tree URI."
            )
        }

        val takeFlags = (
            intentFlags and (
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            ).let { masked ->
            if (masked != 0) masked else Intent.FLAG_GRANT_READ_URI_PERMISSION
        }

        val resolver = appContext.contentResolver
        var persistedFlags = takeFlags
        try {
            resolver.takePersistableUriPermission(validated, persistedFlags)
        } catch (secEx: SecurityException) {
            // Some providers grant read-only even when read+write was requested.
            val readOnlyFlag = Intent.FLAG_GRANT_READ_URI_PERMISSION
            if ((takeFlags and readOnlyFlag) != 0 && takeFlags != readOnlyFlag) {
                try {
                    persistedFlags = readOnlyFlag
                    resolver.takePersistableUriPermission(validated, persistedFlags)
                } catch (fallbackEx: SecurityException) {
                    Log.w(TAG, "Persistable permission denied for authority=${validated.authority}")
                    return SelectResult(
                        status = STATUS_PERMISSION_DENIED,
                        code = CODE_PERMISSION_DENIED,
                        message = fallbackEx.message ?: "Provider refused persistable directory permission."
                    )
                }
            } else {
                Log.w(TAG, "Persistable permission denied for authority=${validated.authority}")
                return SelectResult(
                    status = STATUS_PERMISSION_DENIED,
                    code = CODE_PERMISSION_DENIED,
                    message = secEx.message ?: "Provider refused persistable directory permission."
                )
            }
        } catch (ex: Exception) {
            Log.w(TAG, "Failed persisting directory permission for authority=${validated.authority}: ${ex.javaClass.simpleName}")
            return SelectResult(
                status = STATUS_PROVIDER_ERROR,
                code = CODE_PROVIDER_ERROR,
                message = ex.message ?: "Document provider failed while persisting permission."
            )
        }

        val validation = validateDirectory(validated.toString())
        if (!validation.valid) {
            val status = if (validation.status == VALIDATION_PERMISSION_REVOKED ||
                validation.status == VALIDATION_PERMISSION_MISSING
            ) {
                STATUS_PERMISSION_DENIED
            } else {
                STATUS_PROVIDER_ERROR
            }
            return SelectResult(
                status = status,
                code = validation.errorCode ?: CODE_PROVIDER_ERROR,
                message = validation.errorMessage ?: "Selected directory could not be validated."
            )
        }

        val info = DirectoryInfo(
            uri = validated.toString(),
            displayName = validation.displayName,
            authority = validated.authority.orEmpty(),
            hasPersistedRead = validation.hasPersistedRead,
            hasPersistedWrite = validation.hasPersistedWrite,
            persistedAtMs = validation.persistedAtMs ?: System.currentTimeMillis(),
            exists = validation.exists,
            isDirectory = validation.isDirectory,
            canRead = validation.canRead,
            canWrite = validation.canWrite,
            accessible = true,
            status = VALIDATION_VALID,
        )
        Log.i(
            TAG,
            "Selected SAF directory (authority=${info.authority}, read=${info.hasPersistedRead}, write=${info.hasPersistedWrite})"
        )
        return SelectResult(status = STATUS_SELECTED, directory = info)
    }

    fun getSelectedDirectories(): List<DirectoryInfo> {
        val permissions = try {
            appContext.contentResolver.persistedUriPermissions
        } catch (ex: Exception) {
            Log.w(TAG, "Failed listing persistedUriPermissions: ${ex.javaClass.simpleName}")
            return emptyList()
        }

        return permissions
            .filter { perm -> isTreeUriSafe(perm.uri) }
            .sortedBy { it.persistedTime }
            .map { perm ->
                val validation = validateDirectoryWithPermission(perm.uri, perm)
                DirectoryInfo(
                    uri = perm.uri.toString(),
                    displayName = validation.displayName,
                    authority = perm.uri.authority.orEmpty(),
                    hasPersistedRead = perm.isReadPermission,
                    hasPersistedWrite = perm.isWritePermission,
                    persistedAtMs = perm.persistedTime,
                    exists = validation.exists,
                    isDirectory = validation.isDirectory,
                    canRead = validation.canRead,
                    canWrite = validation.canWrite,
                    accessible = validation.valid,
                    status = validation.status,
                    errorCode = validation.errorCode,
                    errorMessage = validation.errorMessage,
                )
            }
    }

    fun getSelectedDirectoriesJson(): JSONArray {
        val arr = JSONArray()
        getSelectedDirectories().forEach { arr.put(it.toJson()) }
        return arr
    }

    fun validateDirectory(rawUri: String?): ValidationResult {
        val original = rawUri?.trim().orEmpty()
        val uri = validateContentUriString(rawUri)
            ?: return ValidationResult(
                valid = false,
                status = VALIDATION_INVALID_URI,
                uri = original,
                errorCode = CODE_INVALID_URI,
                errorMessage = "Invalid SAF URI: expected a well-formed content:// URI with a valid authority."
            )

        if (!isTreeUriSafe(uri)) {
            return ValidationResult(
                valid = false,
                status = VALIDATION_NOT_A_DIRECTORY,
                uri = uri.toString(),
                authority = uri.authority,
                errorCode = CODE_NOT_A_DIRECTORY,
                errorMessage = "URI is not a SAF document tree (directory) URI."
            )
        }

        val permission = findPersistedPermission(uri)
            ?: return ValidationResult(
                valid = false,
                status = VALIDATION_PERMISSION_MISSING,
                uri = uri.toString(),
                authority = uri.authority,
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = "No persisted SAF permission exists for this directory URI."
            )

        return validateDirectoryWithPermission(uri, permission)
    }

    private fun validateDirectoryWithPermission(
        uri: Uri,
        permission: UriPermission,
    ): ValidationResult {
        val authority = uri.authority
        if (!permission.isReadPermission && !permission.isWritePermission) {
            return ValidationResult(
                valid = false,
                status = VALIDATION_PERMISSION_REVOKED,
                uri = uri.toString(),
                authority = authority,
                hasPersistedRead = false,
                hasPersistedWrite = false,
                persistedAtMs = permission.persistedTime,
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = "Persisted permission for this directory has neither read nor write access."
            )
        }

        return try {
            val doc = DocumentFile.fromTreeUri(appContext, uri)
                ?: return ValidationResult(
                    valid = false,
                    status = VALIDATION_MISSING_DOCUMENT,
                    uri = uri.toString(),
                    authority = authority,
                    hasPersistedRead = permission.isReadPermission,
                    hasPersistedWrite = permission.isWritePermission,
                    persistedAtMs = permission.persistedTime,
                    errorCode = CODE_MISSING_DOCUMENT,
                    errorMessage = "Document provider returned no directory handle for URI."
                )

            val exists = doc.exists()
            if (!exists) {
                return ValidationResult(
                    valid = false,
                    status = VALIDATION_MISSING_DOCUMENT,
                    uri = uri.toString(),
                    authority = authority,
                    hasPersistedRead = permission.isReadPermission,
                    hasPersistedWrite = permission.isWritePermission,
                    persistedAtMs = permission.persistedTime,
                    exists = false,
                    errorCode = CODE_MISSING_DOCUMENT,
                    errorMessage = "Selected directory no longer exists or its provider is unavailable."
                )
            }

            val isDirectory = doc.isDirectory
            if (!isDirectory) {
                return ValidationResult(
                    valid = false,
                    status = VALIDATION_NOT_A_DIRECTORY,
                    uri = uri.toString(),
                    authority = authority,
                    hasPersistedRead = permission.isReadPermission,
                    hasPersistedWrite = permission.isWritePermission,
                    persistedAtMs = permission.persistedTime,
                    exists = true,
                    isDirectory = false,
                    errorCode = CODE_NOT_A_DIRECTORY,
                    errorMessage = "Selected SAF document is not a directory."
                )
            }

            val canRead = doc.canRead()
            val canWrite = doc.canWrite()
            val displayName = try {
                doc.name
            } catch (_: Exception) {
                null
            }

            if (!canRead && !canWrite) {
                return ValidationResult(
                    valid = false,
                    status = VALIDATION_PERMISSION_REVOKED,
                    uri = uri.toString(),
                    displayName = displayName,
                    authority = authority,
                    hasPersistedRead = permission.isReadPermission,
                    hasPersistedWrite = permission.isWritePermission,
                    persistedAtMs = permission.persistedTime,
                    exists = true,
                    isDirectory = true,
                    canRead = false,
                    canWrite = false,
                    errorCode = CODE_PERMISSION_DENIED,
                    errorMessage = "Directory exists but is neither readable nor writable."
                )
            }

            ValidationResult(
                valid = true,
                status = VALIDATION_VALID,
                uri = uri.toString(),
                displayName = displayName,
                authority = authority,
                hasPersistedRead = permission.isReadPermission,
                hasPersistedWrite = permission.isWritePermission,
                persistedAtMs = permission.persistedTime,
                exists = true,
                isDirectory = true,
                canRead = canRead,
                canWrite = canWrite,
            )
        } catch (ex: SecurityException) {
            ValidationResult(
                valid = false,
                status = VALIDATION_PERMISSION_REVOKED,
                uri = uri.toString(),
                authority = authority,
                hasPersistedRead = permission.isReadPermission,
                hasPersistedWrite = permission.isWritePermission,
                persistedAtMs = permission.persistedTime,
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = ex.message ?: "Access to the selected directory was revoked."
            )
        } catch (ex: FileNotFoundException) {
            ValidationResult(
                valid = false,
                status = VALIDATION_MISSING_DOCUMENT,
                uri = uri.toString(),
                authority = authority,
                hasPersistedRead = permission.isReadPermission,
                hasPersistedWrite = permission.isWritePermission,
                persistedAtMs = permission.persistedTime,
                errorCode = CODE_MISSING_DOCUMENT,
                errorMessage = ex.message ?: "Selected directory could not be found."
            )
        } catch (ex: IllegalArgumentException) {
            ValidationResult(
                valid = false,
                status = VALIDATION_PROVIDER_ERROR,
                uri = uri.toString(),
                authority = authority,
                hasPersistedRead = permission.isReadPermission,
                hasPersistedWrite = permission.isWritePermission,
                persistedAtMs = permission.persistedTime,
                errorCode = CODE_PROVIDER_ERROR,
                errorMessage = ex.message ?: "Document provider rejected directory query."
            )
        } catch (ex: Exception) {
            ValidationResult(
                valid = false,
                status = VALIDATION_PROVIDER_ERROR,
                uri = uri.toString(),
                authority = authority,
                hasPersistedRead = permission.isReadPermission,
                hasPersistedWrite = permission.isWritePermission,
                persistedAtMs = permission.persistedTime,
                errorCode = CODE_PROVIDER_ERROR,
                errorMessage = ex.message ?: "Document provider failed while checking directory."
            )
        }
    }

    fun releaseDirectoryPermission(rawUri: String?): ReleaseResult {
        val original = rawUri?.trim().orEmpty()
        val uri = validateContentUriString(rawUri)
            ?: return ReleaseResult(
                released = false,
                uri = original,
                hadPermission = false,
                errorCode = CODE_INVALID_URI,
                errorMessage = "Invalid SAF URI: expected a well-formed content:// URI with a valid authority."
            )

        val existing = findPersistedPermission(uri)
            ?: return ReleaseResult(
                released = false,
                uri = uri.toString(),
                hadPermission = false,
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = "No persisted SAF permission found for this directory URI."
            )

        var flagsToRelease = 0
        if (existing.isReadPermission) flagsToRelease = flagsToRelease or Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (existing.isWritePermission) flagsToRelease = flagsToRelease or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (flagsToRelease == 0) {
            flagsToRelease = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }

        return try {
            appContext.contentResolver.releasePersistableUriPermission(uri, flagsToRelease)
            Log.i(TAG, "Released SAF directory permission (authority=${uri.authority})")
            ReleaseResult(
                released = true,
                uri = uri.toString(),
                hadPermission = true,
            )
        } catch (ex: SecurityException) {
            ReleaseResult(
                released = false,
                uri = uri.toString(),
                hadPermission = true,
                errorCode = CODE_PERMISSION_DENIED,
                errorMessage = ex.message ?: "Permission was already revoked or could not be released."
            )
        } catch (ex: Exception) {
            ReleaseResult(
                released = false,
                uri = uri.toString(),
                hadPermission = true,
                errorCode = CODE_PROVIDER_ERROR,
                errorMessage = ex.message ?: "Failed to release persisted directory permission."
            )
        }
    }
}
