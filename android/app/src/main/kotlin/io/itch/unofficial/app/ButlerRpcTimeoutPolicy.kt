package io.itch.unofficial.app

/**
 * Pure JVM-testable per-method timeout and error-sanitization policy for
 * Butler JSON-RPC calls on Android.
 *
 * Root cause addressed (Phase 3H):
 * 1. `Downloads.Drive` is a long-running queue driver RPC that stays open until
 *    all queued downloads, extractions, and verifications finish. Previously it
 *    inherited the global 30,000 ms default timeout and threw raw `stderrTail`
 *    arrays into the UI when it exceeded 30 seconds.
 * 2. Client-side cancellation previously dropped the pending future without
 *    sending `Downloads.Drive.Cancel`, leaving an orphaned driver loop inside
 *    Butler. `Downloads.Drive.Cancel` uses a short 5,000 ms control timeout so
 *    graceful cancellation never stalls shutdown or logout.
 */
object ButlerRpcTimeoutPolicy {
    const val MIN_TIMEOUT_MS = 100L
    const val DEFAULT_TIMEOUT_MS = 30_000L
    const val DEFAULT_MAX_TIMEOUT_MS = 300_000L

    // Short lifecycle / health probes
    const val HEALTH_TIMEOUT_MS = 10_000L
    const val SHUTDOWN_TIMEOUT_MS = 5_000L

    // Network planning & install mutation RPCs
    const val INSTALL_PLAN_TIMEOUT_MS = 60_000L

    // Full library update scan across many games
    const val CHECK_UPDATE_TIMEOUT_MS = 180_000L

    // Long-running download queue driver (60 minutes ceiling; still fully cancellable)
    const val DOWNLOADS_DRIVE_TIMEOUT_MS = 3_600_000L
    const val DOWNLOADS_DRIVE_MAX_TIMEOUT_MS = 3_600_000L

    private val REDACT_REGEX = Regex(
        """(?i)(api[_-]?key|access[_-]?token|refresh[_-]?token|authorization|bearer|secret|password|code_verifier)\s*[:=]\s*[^\s,;}"']+"""
    )

    fun defaultTimeoutMsFor(method: String): Long {
        return when (method.trim()) {
            "Meta.Shutdown",
            "Downloads.Drive.Cancel" -> SHUTDOWN_TIMEOUT_MS
            "Version.Get" -> HEALTH_TIMEOUT_MS
            "Downloads.Drive" -> DOWNLOADS_DRIVE_TIMEOUT_MS
            "CheckUpdate" -> CHECK_UPDATE_TIMEOUT_MS
            "Install.GetUploads",
            "Install.PlanUpload",
            "Install.Queue",
            "Install.Perform",
            "Uninstall.Perform",
            "Fetch.Sale",
            "Fetch.Game" -> INSTALL_PLAN_TIMEOUT_MS
            else -> DEFAULT_TIMEOUT_MS
        }
    }

    fun maxTimeoutMsFor(method: String): Long {
        return when (method.trim()) {
            "Downloads.Drive" -> DOWNLOADS_DRIVE_MAX_TIMEOUT_MS
            "Downloads.Drive.Cancel",
            "Meta.Shutdown" -> HEALTH_TIMEOUT_MS
            "CheckUpdate" -> 600_000L
            "Install.PlanUpload",
            "Install.Queue",
            "Install.Perform",
            "Uninstall.Perform" -> DEFAULT_MAX_TIMEOUT_MS
            else -> DEFAULT_MAX_TIMEOUT_MS
        }
    }

    /**
     * Resolves the effective timeout for [method]. When [requestedTimeoutMs] is
     * null or non-positive, the method's policy default is used. Explicit values
     * are clamped to `[MIN_TIMEOUT_MS, maxTimeoutMsFor(method)]`.
     */
    fun resolveTimeoutMs(method: String, requestedTimeoutMs: Long?): Long {
        val maxMs = maxTimeoutMsFor(method)
        val base = if (requestedTimeoutMs != null && requestedTimeoutMs > 0L) {
            requestedTimeoutMs
        } else {
            defaultTimeoutMsFor(method)
        }
        return base.coerceIn(MIN_TIMEOUT_MS, maxMs)
    }

    /**
     * User-facing timeout message that never dumps raw process stderr tails,
     * PIDs, or secrets into the WebView UI.
     */
    fun formatTimeoutMessage(method: String, timeoutMs: Long): String {
        val seconds = ((timeoutMs + 999L) / 1000L).coerceAtLeast(1L)
        return when (method.trim()) {
            "Downloads.Drive" ->
                "The download queue took longer than ${seconds}s and timed out. " +
                    "Butler is still running; retry or check your network connection."
            "CheckUpdate" ->
                "Checking for game updates timed out after ${seconds}s. " +
                    "Please try again on a stable connection."
            "Install.PlanUpload",
            "Install.GetUploads",
            "Install.Queue" ->
                "Preparing the game install timed out after ${seconds}s. " +
                    "Please retry."
            else ->
                "Operation \"$method\" timed out after ${seconds}s. " +
                    "Please retry."
        }
    }

    /**
     * Redacts common credential/token patterns before writing diagnostic lines
     * to Android Logcat.
     */
    fun redactForLog(input: String): String {
        return REDACT_REGEX.replace(input) { match ->
            "${match.groupValues[1]}=[REDACTED]"
        }
    }
}
