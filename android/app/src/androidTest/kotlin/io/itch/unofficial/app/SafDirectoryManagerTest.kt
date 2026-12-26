package io.itch.unofficial.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 3E Android instrumented tests for SafDirectoryManager.
 *
 * Automated tests cover URI validation, Intent construction, missing/non-tree
 * URI handling, missing provider resilience, safe release idempotency, and
 * persisted-list serialization without requiring user interaction.
 *
 * System SAF document picker interactions (user tap, cancel, reboot/restart
 * persistence, external deletion/revocation, and rotation while the picker is
 * open) are marked @Ignore so automated runs never report them as falsely passed.
 */
@RunWith(AndroidJUnit4::class)
class SafDirectoryManagerTest {

    private lateinit var context: Context
    private lateinit var manager: SafDirectoryManager

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        manager = SafDirectoryManager(context)
    }

    @Test
    fun buildOpenDocumentTreeIntent_usesExpectedActionAndFlags() {
        val intent = manager.buildOpenDocumentTreeIntent()

        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, intent.action)
        val expectedFlags =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        assertEquals(expectedFlags, intent.flags and expectedFlags)
    }

    @Test
    fun validateContentUriString_rejectsMalformedAndNonContentUris() {
        val invalidInputs = listOf(
            null,
            "",
            "   ",
            "/storage/emulated/0/Download",
            "file:///storage/emulated/0/Download",
            "http://example.com/tree/abc",
            "https://example.com/tree/abc",
            "content://",
            "content:///tree/abc",
            "content://com.example.provider/tree/abc\n",
            "content://com.example.provider/tree/abc\r",
            "content://com.example.provider/tree/abc\u0000",
            "content://com.example.provider/tree/" + "a".repeat(2100),
        )

        for (raw in invalidInputs) {
            assertNull("Expected null for invalid URI: $raw", SafDirectoryManager.validateContentUriString(raw))
        }
    }

    @Test
    fun validateContentUriString_acceptsValidContentUri() {
        val parsed = SafDirectoryManager.validateContentUriString(
            "  content://com.android.externalstorage.documents/tree/primary%3AGames  "
        )
        assertNotNull(parsed)
        assertEquals("content", parsed?.scheme)
        assertEquals("com.android.externalstorage.documents", parsed?.authority)
    }

    @Test
    fun persistSelection_nullUriReturnsProviderError() {
        val result = manager.persistSelection(null, 0)
        assertEquals(SafDirectoryManager.STATUS_PROVIDER_ERROR, result.status)
        assertEquals(SafDirectoryManager.CODE_PROVIDER_ERROR, result.code)
        assertNull(result.directory)
    }

    @Test
    fun persistSelection_rejectsNonContentUri() {
        val result = manager.persistSelection(Uri.parse("file:///storage/emulated/0/Games"), 0)
        assertEquals(SafDirectoryManager.STATUS_PROVIDER_ERROR, result.status)
        assertEquals(SafDirectoryManager.CODE_INVALID_URI, result.code)
        assertNull(result.directory)
    }

    @Test
    fun persistSelection_rejectsNonTreeContentUri() {
        val nonTreeUri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3AGames")
        val result = manager.persistSelection(
            nonTreeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        assertEquals(SafDirectoryManager.STATUS_PROVIDER_ERROR, result.status)
        assertEquals(SafDirectoryManager.CODE_NOT_A_DIRECTORY, result.code)
        assertNull(result.directory)
    }

    @Test
    fun validateDirectory_rejectsInvalidUriInputs() {
        val result = manager.validateDirectory("file:///tmp/not-saf")
        assertFalse(result.valid)
        assertEquals(SafDirectoryManager.VALIDATION_INVALID_URI, result.status)
        assertEquals(SafDirectoryManager.CODE_INVALID_URI, result.errorCode)
    }

    @Test
    fun validateDirectory_rejectsNonTreeContentUri() {
        val result = manager.validateDirectory(
            "content://com.android.externalstorage.documents/document/primary%3ADownload"
        )
        assertFalse(result.valid)
        assertEquals(SafDirectoryManager.VALIDATION_NOT_A_DIRECTORY, result.status)
        assertEquals(SafDirectoryManager.CODE_NOT_A_DIRECTORY, result.errorCode)
    }

    @Test
    fun validateDirectory_missingPermissionForUnpersistedOrMissingProviderTreeUri() {
        val unknownProviderTree = "content://io.itch.nonexistent.provider/tree/missing-root"
        val result = manager.validateDirectory(unknownProviderTree)
        assertFalse(result.valid)
        assertEquals(SafDirectoryManager.VALIDATION_PERMISSION_MISSING, result.status)
        assertEquals(SafDirectoryManager.CODE_PERMISSION_DENIED, result.errorCode)
        assertEquals("io.itch.nonexistent.provider", result.authority)
    }

    @Test
    fun releaseDirectoryPermission_isSafeForInvalidAndUnpersistedUris() {
        val invalid = manager.releaseDirectoryPermission("http://invalid")
        assertFalse(invalid.released)
        assertFalse(invalid.hadPermission)
        assertEquals(SafDirectoryManager.CODE_INVALID_URI, invalid.errorCode)

        val unpersisted = manager.releaseDirectoryPermission(
            "content://io.itch.nonexistent.provider/tree/unpersisted"
        )
        assertFalse(unpersisted.released)
        assertFalse(unpersisted.hadPermission)
        assertEquals(SafDirectoryManager.CODE_PERMISSION_DENIED, unpersisted.errorCode)
    }

    @Test
    fun getSelectedDirectories_returnsSafelyAndSerializesJson() {
        val list = manager.getSelectedDirectories()
        val json = manager.getSelectedDirectoriesJson()

        assertEquals(list.size, json.length())
        for (entry in list) {
            assertTrue("Returned URI must use content:// scheme", entry.uri.startsWith("content://"))
        }
    }

    @Ignore("Interactive: requires real user interaction with Android system document picker")
    @Test
    fun interactive_selectDirectoryAndPersistAcrossRestart() {
        // Run manually on a physical Android device:
        // 1. Trigger saf.selectDirectory() from the app.
        // 2. Grant access to a user-chosen folder in the system picker.
        // 3. Force-stop and relaunch the app; verify saf.getSelectedDirectories()
        //    and saf.validateDirectory(uri) report valid persisted access.
    }

    @Ignore("Interactive: requires real user interaction with Android system document picker")
    @Test
    fun interactive_cancelDirectoryPickerReturnsCancelled() {
        // Run manually on a physical Android device:
        // 1. Trigger saf.selectDirectory().
        // 2. Dismiss/back out of the system picker.
        // 3. Verify structured status == "cancelled" and no permission is persisted.
    }

    @Ignore("Interactive: requires deleting/revoking a previously persisted SAF directory")
    @Test
    fun interactive_revokedOrDeletedDirectoryReportsInvalidStatus() {
        // Run manually on a physical Android device:
        // 1. Select a test folder via saf.selectDirectory().
        // 2. Delete the folder externally or revoke permission in system settings.
        // 3. Verify saf.validateDirectory(uri) reports missing_document or permission_revoked.
    }

    @Ignore("Interactive: requires rotating device while system SAF picker is open")
    @Test
    fun interactive_activityRecreationWhilePickerOpenDeliversResult() {
        // Run manually on a physical Android device:
        // 1. Trigger saf.selectDirectory().
        // 2. Rotate the device while the system picker Activity is visible.
        // 3. Select or cancel; verify the callback resolves cleanly without duplicate pickers.
    }
}
