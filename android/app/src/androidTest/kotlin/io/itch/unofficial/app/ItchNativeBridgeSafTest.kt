package io.itch.unofficial.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.getcapacitor.JSObject
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 3F.1 native Capacitor bridge integration tests.
 *
 * Verifies exposed @PluginMethod annotations, argument validators,
 * SafOperationRegistry cancellation lifecycle, and exact JSON schemas
 * produced for JavaScript callers without duplicating SafFileOperations logic.
 */
@RunWith(AndroidJUnit4::class)
class ItchNativeBridgeSafTest {

    @Test
    fun pluginExposesExpectedSafFileOperationMethods() {
        val annotation = ItchNativeBridgePlugin::class.java.getAnnotation(CapacitorPlugin::class.java)
        assertNotNull(annotation)
        assertEquals("ItchNativeBridge", annotation?.name)

        val expectedMethods = listOf(
            "listFiles",
            "createFile",
            "writeUtf8",
            "readUtf8",
            "copyFile",
            "deleteFile",
            "cancelSafOperation",
        )
        val annotated = ItchNativeBridgePlugin::class.java.declaredMethods
            .filter { it.isAnnotationPresent(PluginMethod::class.java) }
            .map { it.name }
            .toSet()

        for (name in expectedMethods) {
            assertTrue("Missing @PluginMethod: $name", annotated.contains(name))
        }
    }

    @Test
    fun validateOperationId_rejectsBlankOverlongAndControlChars() {
        val invalid = listOf(
            null,
            "",
            "   ",
            "op\n1",
            "op\r1",
            "op\u00001",
            "op\t1",
            "a".repeat(ItchNativeBridgePlugin.MAX_OPERATION_ID_LENGTH + 1),
        )
        for (raw in invalid) {
            assertNull("Expected null for invalid operationId: $raw", ItchNativeBridgePlugin.validateOperationId(raw))
        }
        assertEquals("copy-123", ItchNativeBridgePlugin.validateOperationId("  copy-123  "))
    }

    @Test
    fun validateBridgeMaxReadBytes_enforcesSafeBounds() {
        assertEquals(
            SafFileOperations.DEFAULT_MAX_READ_BYTES,
            ItchNativeBridgePlugin.validateBridgeMaxReadBytes(null)
        )
        assertEquals(1024, ItchNativeBridgePlugin.validateBridgeMaxReadBytes(1024))
        assertEquals(
            ItchNativeBridgePlugin.MAX_BRIDGE_READ_BYTES,
            ItchNativeBridgePlugin.validateBridgeMaxReadBytes(ItchNativeBridgePlugin.MAX_BRIDGE_READ_BYTES)
        )
        assertNull(ItchNativeBridgePlugin.validateBridgeMaxReadBytes(0))
        assertNull(ItchNativeBridgePlugin.validateBridgeMaxReadBytes(-1))
        assertNull(ItchNativeBridgePlugin.validateBridgeMaxReadBytes(ItchNativeBridgePlugin.MAX_BRIDGE_READ_BYTES + 1))
    }

    @Test
    fun safOperationRegistry_handlesRegisterDuplicateCancelUnregisterAndCancelAll() {
        val registry = ItchNativeBridgePlugin.SafOperationRegistry()

        // Unknown operationId returns false
        assertFalse(registry.cancel("missing"))

        // Register succeeds once; duplicate rejected
        val flag = registry.register("op-1")
        assertNotNull(flag)
        assertFalse(flag!!.get())
        assertNull(registry.register("op-1"))

        // Cancel signals the exact registered flag
        assertTrue(registry.cancel("op-1"))
        assertTrue(flag.get())

        // Unregister removes entry so subsequent cancel returns false and id can be reused
        registry.unregister("op-1", flag)
        assertFalse(registry.cancel("op-1"))

        val second = registry.register("op-2")
        val third = registry.register("op-3")
        assertNotNull(second)
        assertNotNull(third)
        registry.cancelAll()
        assertTrue(second!!.get())
        assertTrue(third!!.get())
        registry.unregister("op-2", second)
        registry.unregister("op-3", third)
    }

    @Test
    fun resultToJson_preservesStructuredSchemasForCapacitorJSObject() {
        val entry = SafFileOperations.FileEntry(
            uri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FItchio/document/primary%3ADocuments%2FItchio%2Ftest.txt",
            name = "test.txt",
            mimeType = "text/plain",
            isDirectory = false,
            sizeBytes = 42L,
            lastModifiedMs = 1735200000000L,
            canRead = true,
            canWrite = true,
        )

        val listJson = JSObject.fromJSONObject(SafFileOperations.ListFilesResult(ok = true, files = listOf(entry)).toJson())
        assertTrue(listJson.getBoolean("ok"))
        assertEquals(1, listJson.getJSONArray("files").length())
        assertTrue(listJson.isNull("errorCode"))

        val createJson = JSObject.fromJSONObject(SafFileOperations.CreateFileResult(ok = true, file = entry).toJson())
        assertTrue(createJson.getBoolean("ok"))
        assertEquals("test.txt", createJson.getJSONObject("file").getString("name"))

        val writeJson = JSObject.fromJSONObject(
            SafFileOperations.WriteFileResult(ok = true, uri = entry.uri, bytesWritten = 42L, sha256 = "abc").toJson()
        )
        assertTrue(writeJson.getBoolean("ok"))
        assertEquals(42L, writeJson.getLong("bytesWritten"))
        assertEquals("abc", writeJson.getString("sha256"))

        val readJson = JSObject.fromJSONObject(
            SafFileOperations.ReadFileResult(ok = true, uri = entry.uri, content = "hello", bytesRead = 5L, sha256 = "def").toJson()
        )
        assertTrue(readJson.getBoolean("ok"))
        assertEquals("hello", readJson.getString("content"))
        assertEquals(5L, readJson.getLong("bytesRead"))

        val copyErrJson = JSObject.fromJSONObject(
            SafFileOperations.CopyFileResult(
                ok = false,
                status = SafFileOperations.STATUS_CANCELLED,
                sourceUri = entry.uri,
                bytesCopied = 65536L,
                partialCleanedUp = true,
                errorCode = SafFileOperations.CODE_CANCELLED,
                errorMessage = "Streaming copy cancelled.",
            ).toJson()
        )
        assertFalse(copyErrJson.getBoolean("ok"))
        assertEquals("cancelled", copyErrJson.getString("status"))
        assertEquals(true, copyErrJson.getBoolean("partialCleanedUp"))
        assertEquals(SafFileOperations.CODE_CANCELLED, copyErrJson.getString("errorCode"))
        assertTrue(copyErrJson.isNull("destination"))

        val deleteJson = JSObject.fromJSONObject(
            SafFileOperations.DeleteFileResult(
                ok = false,
                uri = entry.uri,
                deleted = false,
                errorCode = SafFileOperations.CODE_PERMISSION_DENIED,
                errorMessage = "Permission denied",
            ).toJson()
        )
        assertFalse(deleteJson.getBoolean("ok"))
        assertFalse(deleteJson.getBoolean("deleted"))
        assertEquals(SafFileOperations.CODE_PERMISSION_DENIED, deleteJson.getString("errorCode"))
        assertEquals("Permission denied", deleteJson.getString("errorMessage"))
        assertNull(deleteJson.opt("missing"))
    }
}
