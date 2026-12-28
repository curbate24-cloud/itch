package io.itch.unofficial.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ButlerRpcTimeoutPolicyTest {

    @Test
    fun resolveTimeoutMs_usesLongTimeoutForDownloadsDriveAndCheckUpdate() {
        assertEquals(
            ButlerRpcTimeoutPolicy.DOWNLOADS_DRIVE_TIMEOUT_MS,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("Downloads.Drive", null)
        )
        assertTrue(ButlerRpcTimeoutPolicy.resolveTimeoutMs("Downloads.Drive", null) >= 3_600_000L)
        assertEquals(
            ButlerRpcTimeoutPolicy.CHECK_UPDATE_TIMEOUT_MS,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("CheckUpdate", null)
        )
        assertEquals(
            ButlerRpcTimeoutPolicy.INSTALL_PLAN_TIMEOUT_MS,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("Install.PlanUpload", null)
        )
        assertEquals(
            ButlerRpcTimeoutPolicy.DEFAULT_TIMEOUT_MS,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("Downloads.List", null)
        )
        assertEquals(
            ButlerRpcTimeoutPolicy.HEALTH_TIMEOUT_MS,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("Version.Get", null)
        )
        assertEquals(
            ButlerRpcTimeoutPolicy.SHUTDOWN_TIMEOUT_MS,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("Downloads.Drive.Cancel", null)
        )
        assertEquals(
            ButlerRpcTimeoutPolicy.HEALTH_TIMEOUT_MS,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("Downloads.Drive.Cancel", 99_999_999L)
        )
    }

    @Test
    fun resolveTimeoutMs_clampsExplicitBoundsPerMethod() {
        assertEquals(
            ButlerRpcTimeoutPolicy.MIN_TIMEOUT_MS,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("Downloads.List", 10L)
        )
        assertEquals(
            ButlerRpcTimeoutPolicy.DEFAULT_MAX_TIMEOUT_MS,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("Downloads.List", 99_999_999L)
        )
        assertEquals(
            ButlerRpcTimeoutPolicy.DOWNLOADS_DRIVE_MAX_TIMEOUT_MS,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("Downloads.Drive", 99_999_999L)
        )
        assertEquals(
            12_000L,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("Downloads.List", 12_000L)
        )
        assertEquals(
            ButlerRpcTimeoutPolicy.DEFAULT_TIMEOUT_MS,
            ButlerRpcTimeoutPolicy.resolveTimeoutMs("Downloads.List", 0L)
        )
    }

    @Test
    fun formatTimeoutMessage_neverIncludesRawStderrOrPid() {
        val msg = ButlerRpcTimeoutPolicy.formatTimeoutMessage("Downloads.Drive", 30_000L)
        assertFalse(msg.contains("stderrTail"))
        assertFalse(msg.contains("pid="))
        assertTrue(msg.contains("30s"))
        assertTrue(msg.contains("Butler is still running"))
    }

    @Test
    fun redactForLog_hidesSensitiveTokens() {
        val raw = "auth failed authorization=BearerSuperSecret access_token=abc123 api_key=xyz789"
        val redacted = ButlerRpcTimeoutPolicy.redactForLog(raw)
        assertFalse(redacted.contains("BearerSuperSecret"))
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("xyz789"))
        assertTrue(redacted.contains("[REDACTED]"))
    }
}
