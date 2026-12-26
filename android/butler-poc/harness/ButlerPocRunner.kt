package io.itch.unofficial.butlerpoc

import android.content.Context
import android.os.Process as AndroidProcess
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated Phase 3C POC runner — NOT wired into android/app/, MainActivity, or React.
 *
 * Launches official itchio/butler packaged at:
 *   applicationInfo.nativeLibraryDir + "/libbutler.so"
 * via ProcessBuilder (NEVER System.loadLibrary()).
 *
 * Requires:
 *   - android:extractNativeLibs="true"
 *   - packaging { jniLibs { useLegacyPackaging = true } } (AGP 8.x)
 *   - arm64-v8a ABI packaging
 */
class ButlerPocRunner(private val context: Context) {

    companion object {
        const val EXPECTED_BINARY_NAME = "libbutler.so"
        const val EXPECTED_SHA256 =
            "a8b404080ea2991c691b761297805d9e0c357ba0af9152b9e7f64f970ad39396"
        const val DEFAULT_RPC_TIMEOUT_MS = 15_000L
        const val DEFAULT_SHUTDOWN_TIMEOUT_MS = 10_000L
        const val DEFAULT_HANG_TIMEOUT_MS = 1_500L
        private const val MAX_STDERR_LINES = 100
        private const val MAX_NOTIFICATIONS = 50
    }

    data class RpcOutcome(
        val id: Long,
        val method: String,
        val result: JSONObject?,
        val rawResult: Any?,
        val elapsedMs: Long,
    )

    data class CycleResult(
        val cycleName: String,
        val dbPath: String,
        val version: String,
        val versionString: String,
        val versionResultJson: String,
        val profileCount: Int,
        val profileListResultJson: String,
        val totalBytes: Long,
        val freeBytes: Long,
        val statfsResultJson: String,
        val shutdownResultJson: String,
        val exitCode: Int,
        val notifications: List<String>,
        val stderrTail: List<String>,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("cycleName", cycleName)
            .put("dbPath", dbPath)
            .put("version", version)
            .put("versionString", versionString)
            .put("versionResult", JSONObject(versionResultJson))
            .put("profileCount", profileCount)
            .put("profileListResult", JSONObject(profileListResultJson))
            .put("totalBytes", totalBytes)
            .put("freeBytes", freeBytes)
            .put("statfsResult", JSONObject(statfsResultJson))
            .put("shutdownResult", JSONObject(shutdownResultJson))
            .put("exitCode", exitCode)
            .put("notifications", JSONArray(notifications))
            .put("stderrTail", JSONArray(stderrTail))
    }

    data class KillDiagnostics(
        val pid: Int?,
        val wasAliveBeforeKill: Boolean,
        val killElapsedMs: Long,
        val exitCode: Int,
        val outcome: String,
        val stderrTail: List<String>,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("pid", pid ?: JSONObject.NULL)
            .put("wasAliveBeforeKill", wasAliveBeforeKill)
            .put("killElapsedMs", killElapsedMs)
            .put("exitCode", exitCode)
            .put("outcome", outcome)
            .put("stderrTail", JSONArray(stderrTail))
    }

    data class FaultToleranceResult(
        val unknownMethodCode: Long,
        val unknownMethodMessage: String,
        val timeoutTriggeredOnMetaFlow: Boolean,
        val timeoutElapsedMs: Long,
        val timeoutProcessExited: Boolean,
        val timeoutExitCode: Int?,
        val timeoutKillDiagnostics: KillDiagnostics,
        val forcedKillExitCode: Int,
        val forcedKillDiagnostics: KillDiagnostics,
        val postKillRpcFailedFast: Boolean,
        val postKillErrorSummary: String,
        val recoveryCycle: CycleResult,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("unknownMethodCode", unknownMethodCode)
            .put("unknownMethodMessage", unknownMethodMessage)
            .put("timeoutTriggeredOnMetaFlow", timeoutTriggeredOnMetaFlow)
            .put("timeoutElapsedMs", timeoutElapsedMs)
            .put("timeoutProcessExited", timeoutProcessExited)
            .put("timeoutExitCode", timeoutExitCode ?: JSONObject.NULL)
            .put("timeoutKillDiagnostics", timeoutKillDiagnostics.toJson())
            .put("forcedKillExitCode", forcedKillExitCode)
            .put("forcedKillDiagnostics", forcedKillDiagnostics.toJson())
            .put("postKillRpcFailedFast", postKillRpcFailedFast)
            .put("postKillErrorSummary", postKillErrorSummary)
            .put("recoveryCycle", recoveryCycle.toJson())
    }

    data class FullReport(
        val binaryPath: String,
        val binarySizeBytes: Long,
        val binarySha256: String,
        val binaryCanExecute: Boolean,
        val appPrivateRoot: String,
        val firstCycle: CycleResult,
        val restartCycle: CycleResult,
        val faultTolerance: FaultToleranceResult,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("binaryPath", binaryPath)
            .put("binarySizeBytes", binarySizeBytes)
            .put("binarySha256", binarySha256)
            .put("binaryCanExecute", binaryCanExecute)
            .put("appPrivateRoot", appPrivateRoot)
            .put("firstCycle", firstCycle.toJson())
            .put("restartCycle", restartCycle.toJson())
            .put("faultTolerance", faultTolerance.toJson())
    }

    open class ButlerPocException(
        message: String,
        val method: String? = null,
        val exitCode: Int? = null,
        val stderrTail: List<String> = emptyList(),
        val notifications: List<String> = emptyList(),
        cause: Throwable? = null,
    ) : RuntimeException(message, cause)

    class ButlerTimeoutException(
        method: String,
        timeoutMs: Long,
        exitCode: Int?,
        stderrTail: List<String>,
        notifications: List<String>,
    ) : ButlerPocException(
        message = "Timed out after ${timeoutMs}ms waiting for $method (exitCode=$exitCode, stderrTail=$stderrTail)",
        method = method,
        exitCode = exitCode,
        stderrTail = stderrTail,
        notifications = notifications,
    )

    class ButlerJsonRpcException(
        method: String,
        val code: Long,
        val rpcMessage: String,
        val dataJson: String?,
        stderrTail: List<String>,
        notifications: List<String>,
    ) : ButlerPocException(
        message = "JSON-RPC error from $method: code=$code message=$rpcMessage data=$dataJson",
        method = method,
        stderrTail = stderrTail,
        notifications = notifications,
    )

    private sealed class ReadEvent {
        data class Line(val text: String) : ReadEvent()
        object Eof : ReadEvent()
        data class ReadError(val error: Throwable) : ReadEvent()
    }

    private class ButlerSession(
        val process: Process,
        private val writer: BufferedWriter,
        private val reader: BufferedReader,
        private val nextId: AtomicLong,
    ) : Closeable {
        private val stderrLines = mutableListOf<String>()
        private val notifications = mutableListOf<String>()
        private val readQueue = LinkedBlockingQueue<ReadEvent>()
        private val readerExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "butler-poc-stdout").apply { isDaemon = true }
        }
        private val stderrThread: Thread
        @Volatile
        private var closed = false

        init {
            stderrThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).useLines { lines ->
                        lines.forEach { line ->
                            synchronized(stderrLines) {
                                if (stderrLines.size >= MAX_STDERR_LINES) stderrLines.removeAt(0)
                                stderrLines.add(line)
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Process destroyed or stream closed during shutdown.
                }
            }.apply {
                isDaemon = true
                name = "butler-poc-stderr"
                start()
            }

            readerExecutor.execute {
                try {
                    while (true) {
                        val line = reader.readLine()
                        if (line == null) {
                            readQueue.offer(ReadEvent.Eof)
                            break
                        }
                        readQueue.offer(ReadEvent.Line(line))
                    }
                } catch (t: Throwable) {
                    readQueue.offer(ReadEvent.ReadError(t))
                }
            }
        }

        fun stderrSnapshot(): List<String> = synchronized(stderrLines) { stderrLines.toList() }

        fun notificationsSnapshot(): List<String> = synchronized(notifications) { notifications.toList() }

        fun safeExitCode(): Int? = try {
            process.exitValue()
        } catch (_: IllegalThreadStateException) {
            null
        }

        fun call(
            method: String,
            params: JSONObject = JSONObject(),
            timeoutMs: Long = DEFAULT_RPC_TIMEOUT_MS,
        ): RpcOutcome {
            val id = nextId.getAndIncrement()
            val request = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("method", method)
                .put("params", params)

            val startNs = System.nanoTime()
            try {
                writer.write(request.toString())
                writer.write("\n")
                writer.flush()
            } catch (t: Throwable) {
                throw ButlerPocException(
                    message = "Failed writing request for $method (exitCode=${safeExitCode()}, stderrTail=${stderrSnapshot()})",
                    method = method,
                    exitCode = safeExitCode(),
                    stderrTail = stderrSnapshot(),
                    notifications = notificationsSnapshot(),
                    cause = t,
                )
            }

            val deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (true) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) {
                    throw ButlerTimeoutException(
                        method = method,
                        timeoutMs = timeoutMs,
                        exitCode = safeExitCode(),
                        stderrTail = stderrSnapshot(),
                        notifications = notificationsSnapshot(),
                    )
                }

                val event = readQueue.poll(remainingNs, TimeUnit.NANOSECONDS)
                    ?: throw ButlerTimeoutException(
                        method = method,
                        timeoutMs = timeoutMs,
                        exitCode = safeExitCode(),
                        stderrTail = stderrSnapshot(),
                        notifications = notificationsSnapshot(),
                    )

                when (event) {
                    ReadEvent.Eof -> {
                        val exit = safeExitCode()
                        throw ButlerPocException(
                            message = "Unexpected EOF from Butler stdout while waiting for $method " +
                                "(exitCode=$exit, stderrTail=${stderrSnapshot()})",
                            method = method,
                            exitCode = exit,
                            stderrTail = stderrSnapshot(),
                            notifications = notificationsSnapshot(),
                        )
                    }
                    is ReadEvent.ReadError -> {
                        val exit = safeExitCode()
                        throw ButlerPocException(
                            message = "Read error from Butler stdout while waiting for $method " +
                                "(exitCode=$exit, stderrTail=${stderrSnapshot()}): ${event.error.message}",
                            method = method,
                            exitCode = exit,
                            stderrTail = stderrSnapshot(),
                            notifications = notificationsSnapshot(),
                            cause = event.error,
                        )
                    }
                    is ReadEvent.Line -> {
                        val msg = try {
                            JSONObject(event.text)
                        } catch (t: Throwable) {
                            throw ButlerPocException(
                                message = "Invalid JSON from Butler stdout during $method: ${event.text}",
                                method = method,
                                exitCode = safeExitCode(),
                                stderrTail = stderrSnapshot(),
                                notifications = notificationsSnapshot(),
                                cause = t,
                            )
                        }

                        val hasMatchingId = msg.has("id") &&
                            !msg.isNull("id") &&
                            msg.optLong("id", Long.MIN_VALUE) == id

                        if (hasMatchingId && (msg.has("result") || msg.has("error"))) {
                            if (msg.has("error") && !msg.isNull("error")) {
                                val err = msg.getJSONObject("error")
                                throw ButlerJsonRpcException(
                                    method = method,
                                    code = err.optLong("code", -1L),
                                    rpcMessage = err.optString("message", "unknown error"),
                                    dataJson = if (err.has("data") && !err.isNull("data")) err.get("data").toString() else null,
                                    stderrTail = stderrSnapshot(),
                                    notifications = notificationsSnapshot(),
                                )
                            }
                            val rawResult: Any? = if (msg.has("result") && !msg.isNull("result")) {
                                msg.get("result")
                            } else {
                                null
                            }
                            val resultObj = rawResult as? JSONObject
                            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                            return RpcOutcome(
                                id = id,
                                method = method,
                                result = resultObj,
                                rawResult = rawResult,
                                elapsedMs = elapsedMs,
                            )
                        }

                        if (msg.has("method")) {
                            synchronized(notifications) {
                                if (notifications.size >= MAX_NOTIFICATIONS) notifications.removeAt(0)
                                notifications.add(event.text)
                            }
                        }
                    }
                }
            }
        }

        fun awaitExit(timeoutMs: Long = DEFAULT_SHUTDOWN_TIMEOUT_MS): Int? {
            return if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                try {
                    stderrThread.join(2_000L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                process.exitValue()
            } else {
                null
            }
        }

        fun extractPid(): Int? {
            return try {
                val method = process.javaClass.getMethod("pid")
                (method.invoke(process) as? Long)?.toInt()
            } catch (_: Throwable) {
                try {
                    val field = process.javaClass.getDeclaredField("pid")
                    field.isAccessible = true
                    (field.get(process) as? Number)?.toInt()
                } catch (_: Throwable) {
                    Regex("pid=(\\d+)").find(process.toString())?.groupValues?.get(1)?.toIntOrNull()
                }
            }
        }

        fun forceKillAndWait(timeoutMs: Long = 5_000L): KillDiagnostics {
            val pid = extractPid()
            val wasAliveBeforeKill = try {
                process.isAlive
            } catch (_: Throwable) {
                safeExitCode() == null
            }
            val startNs = System.nanoTime()
            if (wasAliveBeforeKill) {
                process.destroyForcibly()
            }
            val exited = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            try {
                stderrThread.join(2_000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            check(exited) { "Butler process did not terminate within ${timeoutMs}ms after destroyForcibly()" }
            val exitCode = process.exitValue()
            val outcome = when {
                !wasAliveBeforeKill -> "exited_before_kill"
                exitCode != 0 -> "killed_nonzero_exit"
                else -> "alive_killed_zero_exit_anomaly"
            }
            return KillDiagnostics(
                pid = pid,
                wasAliveBeforeKill = wasAliveBeforeKill,
                killElapsedMs = elapsedMs,
                exitCode = exitCode,
                outcome = outcome,
                stderrTail = stderrSnapshot(),
            )
        }

        override fun close() {
            if (closed) return
            closed = true
            closeQuietly(writer)
            closeQuietly(reader)
            closeQuietly(process.outputStream)
            closeQuietly(process.inputStream)
            closeQuietly(process.errorStream)
            readerExecutor.shutdownNow()
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(3_000L, TimeUnit.MILLISECONDS)
            }
            try {
                stderrThread.join(1_000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        private fun closeQuietly(closeable: Closeable?) {
            if (closeable == null) return
            try {
                closeable.close()
            } catch (_: Throwable) {
                // Best-effort cleanup.
            }
        }
    }

    private val nextId = AtomicLong(1L)

    fun binaryFile(): File = File(context.applicationInfo.nativeLibraryDir, EXPECTED_BINARY_NAME)

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun prepareAppPrivatePaths(useMemoryDb: Boolean): Triple<File, String, Map<String, String>> {
        val butlerRoot = File(context.filesDir, "butler-poc").apply { mkdirs() }
        val configHome = File(butlerRoot, ".config").apply { mkdirs() }
        val configDir = File(configHome, "itch").apply { mkdirs() }
        val tmpDir = File(context.cacheDir, "butler-poc-tmp").apply { mkdirs() }
        val dbDir = File(butlerRoot, "db").apply { mkdirs() }
        val dbPath = if (useMemoryDb) {
            "file::memory:?cache=shared"
        } else {
            File(dbDir, "butler.db").absolutePath
        }

        val env = mapOf(
            "HOME" to butlerRoot.absolutePath,
            "XDG_CONFIG_HOME" to configHome.absolutePath,
            "XDG_CONFIG_PATH" to configDir.absolutePath,
            "TMPDIR" to tmpDir.absolutePath,
        )
        return Triple(butlerRoot, dbPath, env)
    }

    private fun startSession(
        binary: File,
        butlerRoot: File,
        dbPath: String,
        envOverrides: Map<String, String>,
    ): ButlerSession {
        require(binary.isFile && binary.canExecute()) {
            "Expected executable $EXPECTED_BINARY_NAME at ${binary.absolutePath} " +
                "(verify extractNativeLibs=\"true\", useLegacyPackaging=true, and arm64-v8a ABI)."
        }

        val args = listOf(
            binary.absolutePath,
            "daemon",
            "--json",
            "--transport", "stdio",
            "--low-power",
            "--dbpath", dbPath,
            "--destiny-pid", AndroidProcess.myPid().toString(),
        )

        val pb = ProcessBuilder(args).apply {
            directory(butlerRoot)
            environment().putAll(envOverrides)
        }
        val process = pb.start()
        val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
        return ButlerSession(process, writer, reader, nextId)
    }

    fun runTwoCycles(
        useMemoryDb: Boolean = false,
        expectedSha256: String? = EXPECTED_SHA256,
    ): Pair<CycleResult, CycleResult> {
        val binary = binaryFile()
        if (expectedSha256 != null) {
            val actual = computeSha256(binary)
            check(actual == expectedSha256) {
                "libbutler.so SHA-256 mismatch: expected=$expectedSha256 actual=$actual"
            }
        }
        val first = runSingleCycle(cycleName = "first-boot", useMemoryDb = useMemoryDb)
        val second = runSingleCycle(cycleName = "restart", useMemoryDb = useMemoryDb)
        return first to second
    }

    fun runSingleCycle(
        cycleName: String = "single",
        useMemoryDb: Boolean = false,
        rpcTimeoutMs: Long = DEFAULT_RPC_TIMEOUT_MS,
    ): CycleResult {
        val binary = binaryFile()
        val (butlerRoot, dbPath, env) = prepareAppPrivatePaths(useMemoryDb)

        startSession(binary, butlerRoot, dbPath, env).use { session ->
            val versionOutcome = session.call("Version.Get", JSONObject(), rpcTimeoutMs)
            val versionObj = versionOutcome.result
                ?: throw ButlerPocException("Version.Get returned null result", method = "Version.Get")
            val version = versionObj.optString("version")
            val versionString = versionObj.optString("versionString")
            check(version.isNotEmpty()) { "Version.Get returned empty version: $versionObj" }

            val profileOutcome = session.call("Profile.List", JSONObject(), rpcTimeoutMs)
            val profileObj = profileOutcome.result
                ?: throw ButlerPocException("Profile.List returned null result", method = "Profile.List")
            val profiles = profileObj.optJSONArray("profiles")
            val profileCount = profiles?.length() ?: 0

            val statfsOutcome = session.call(
                "System.StatFS",
                JSONObject().put("path", butlerRoot.absolutePath),
                rpcTimeoutMs,
            )
            val statfsObj = statfsOutcome.result
                ?: throw ButlerPocException("System.StatFS returned null result", method = "System.StatFS")
            val totalBytes = statfsObj.optLong("totalSize", 0L)
            val freeBytes = statfsObj.optLong("freeSize", 0L)
            check(totalBytes > 0L) { "System.StatFS returned non-positive totalSize: $statfsObj" }

            val shutdownOutcome = session.call("Meta.Shutdown", JSONObject(), rpcTimeoutMs)
            val shutdownJson = shutdownOutcome.result?.toString() ?: "{}"
            val exitCode = session.awaitExit(DEFAULT_SHUTDOWN_TIMEOUT_MS)
                ?: run {
                    val killedCode = session.forceKillAndWait()
                    throw ButlerPocException(
                        message = "Timed out waiting for Butler exit after Meta.Shutdown; forced kill exitCode=$killedCode",
                        method = "Meta.Shutdown",
                        exitCode = killedCode,
                        stderrTail = session.stderrSnapshot(),
                        notifications = session.notificationsSnapshot(),
                    )
                }

            check(exitCode == 0) {
                "Butler exited with non-zero code $exitCode after Meta.Shutdown. stderr=${session.stderrSnapshot()}"
            }

            return CycleResult(
                cycleName = cycleName,
                dbPath = dbPath,
                version = version,
                versionString = versionString,
                versionResultJson = versionObj.toString(),
                profileCount = profileCount,
                profileListResultJson = profileObj.toString(),
                totalBytes = totalBytes,
                freeBytes = freeBytes,
                statfsResultJson = statfsObj.toString(),
                shutdownResultJson = shutdownJson,
                exitCode = exitCode,
                notifications = session.notificationsSnapshot(),
                stderrTail = session.stderrSnapshot(),
            )
        }
    }

    /**
     * Tests real fault-tolerance behavior without faking Butler responses:
     *   1. Unknown RPC method returns JSON-RPC -32601 without crashing daemon.
     *   2. Meta.Flow (which intentionally blocks forever upstream until cancelled)
     *      triggers ButlerTimeoutException within DEFAULT_HANG_TIMEOUT_MS and cleans up.
     *   3. Unexpected SIGKILL (destroyForcibly) terminates Butler; subsequent RPC fails fast
     *      with diagnostics.
     *   4. A fresh restart cycle completes all RPCs and exits cleanly with code 0.
     */
    fun runFaultToleranceChecks(useMemoryDb: Boolean = false): FaultToleranceResult {
        val binary = binaryFile()
        val (butlerRoot, dbPath, env) = prepareAppPrivatePaths(useMemoryDb)

        // 1 & 2: Unknown method error + bounded timeout on blocking Meta.Flow
        val unknownCode: Long
        val unknownMsg: String
        var timedOut = false
        var timeoutElapsedMs = 0L
        var timeoutKill: KillDiagnostics

        startSession(binary, butlerRoot, dbPath, env).use { session ->
            val rpcErr = try {
                session.call("Poc.NonExistentMethod", JSONObject(), DEFAULT_RPC_TIMEOUT_MS)
                error("Expected JSON-RPC method-not-found error for Poc.NonExistentMethod")
            } catch (e: ButlerJsonRpcException) {
                e
            }
            unknownCode = rpcErr.code
            unknownMsg = rpcErr.rpcMessage

            val timeoutStartNs = System.nanoTime()
            try {
                session.call("Meta.Flow", JSONObject(), DEFAULT_HANG_TIMEOUT_MS)
            } catch (_: ButlerTimeoutException) {
                timedOut = true
            }
            timeoutElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - timeoutStartNs)
            check(timedOut) { "Expected ButlerTimeoutException while calling blocking Meta.Flow" }

            timeoutKill = session.forceKillAndWait()
        }

        // 3: Unexpected termination (SIGKILL) + fast failure on subsequent RPC
        val killDiag: KillDiagnostics
        var postKillFailedFast = false
        var postKillSummary: String

        startSession(binary, butlerRoot, dbPath, env).use { session ->
            session.call("Version.Get", JSONObject(), DEFAULT_RPC_TIMEOUT_MS)
            killDiag = session.forceKillAndWait()

            postKillSummary = try {
                session.call("Version.Get", JSONObject(), 2_000L)
                "UNEXPECTED_SUCCESS"
            } catch (e: ButlerPocException) {
                postKillFailedFast = true
                e.message ?: e::class.java.simpleName
            }
            check(postKillFailedFast) { "Expected RPC after forced termination to fail with diagnostics" }
        }

        // 4: Clean restart recovery cycle
        val recovery = runSingleCycle(cycleName = "post-fault-recovery", useMemoryDb = useMemoryDb)

        return FaultToleranceResult(
            unknownMethodCode = unknownCode,
            unknownMethodMessage = unknownMsg,
            timeoutTriggeredOnMetaFlow = timedOut,
            timeoutElapsedMs = timeoutElapsedMs,
            timeoutProcessExited = true,
            timeoutExitCode = timeoutKill.exitCode,
            timeoutKillDiagnostics = timeoutKill,
            forcedKillExitCode = killDiag.exitCode,
            forcedKillDiagnostics = killDiag,
            postKillRpcFailedFast = postKillFailedFast,
            postKillErrorSummary = postKillSummary,
            recoveryCycle = recovery,
        )
    }

    fun runFullValidationSuite(
        useMemoryDb: Boolean = false,
        expectedSha256: String? = EXPECTED_SHA256,
    ): FullReport {
        val binary = binaryFile()
        val actualSha256 = computeSha256(binary)
        if (expectedSha256 != null) {
            check(actualSha256 == expectedSha256) {
                "libbutler.so SHA-256 mismatch: expected=$expectedSha256 actual=$actualSha256"
            }
        }
        val (butlerRoot, _, _) = prepareAppPrivatePaths(useMemoryDb)
        val (first, restart) = runTwoCycles(useMemoryDb = useMemoryDb, expectedSha256 = null)
        val faultTolerance = runFaultToleranceChecks(useMemoryDb = useMemoryDb)

        return FullReport(
            binaryPath = binary.absolutePath,
            binarySizeBytes = binary.length(),
            binarySha256 = actualSha256,
            binaryCanExecute = binary.canExecute(),
            appPrivateRoot = butlerRoot.absolutePath,
            firstCycle = first,
            restartCycle = restart,
            faultTolerance = faultTolerance,
        )
    }
}
