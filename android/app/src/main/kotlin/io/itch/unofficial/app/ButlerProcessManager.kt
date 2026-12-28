package io.itch.unofficial.app

import android.content.Context
import android.os.Build
import android.os.Process as AndroidProcess
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Manages a single persistent official itchio/butler daemon process per Android
 * application process.
 *
 * Uses newline-delimited JSON-RPC 2.0 over stdio (--transport stdio --low-power),
 * matching Butler's upstream rwctransport framing and the verified Phase 3C POC.
 *
 * Locking discipline (deadlock-free):
 * - operationLock (ReentrantLock): serializes blocking lifecycle transitions
 *   (start, stop, restart) so concurrent start() calls can never kill or
 *   duplicate an in-flight STARTING instance.
 * - stateLock (Any): protects only fast in-memory reads/writes of state,
 *   current, cachedVersion*, lastExit*, and lastError.
 * - Event listeners are ALWAYS invoked outside both stateLock and operationLock.
 * - stdout/stderr threads NEVER acquire operationLock.
 * - cleanupProcessLocked() fails pending RPCs, kills/waits for the child process
 *   before closing streams (avoiding pipe-buffer deadlocks), then joins IO threads.
 */
class ButlerProcessManager private constructor(private val appContext: Context) {

    enum class State(val wireValue: String) {
        STOPPED("stopped"),
        STARTING("starting"),
        RUNNING("running"),
        STOPPING("stopping"),
        FAILED("failed"),
    }

    interface EventListener {
        fun onStateChanged(status: StatusSnapshot)
        fun onNotification(method: String, paramsJson: String?)
    }

    data class StatusSnapshot(
        val state: State,
        val running: Boolean,
        val pid: Int?,
        val instanceGeneration: Long,
        val startedAtMs: Long?,
        val version: String?,
        val versionString: String?,
        val dbPath: String,
        val binaryPath: String,
        val binaryPresent: Boolean,
        val binaryExecutable: Boolean,
        val binarySha256: String?,
        val lastExitCode: Int?,
        val lastExitReason: String?,
        val lastError: String?,
        val activeRequestCount: Int,
        val stderrTail: List<String>,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("state", state.wireValue)
            .put("running", running)
            .put("pid", pid ?: JSONObject.NULL)
            .put("instanceGeneration", instanceGeneration)
            .put("startedAtMs", startedAtMs ?: JSONObject.NULL)
            .put("version", version ?: JSONObject.NULL)
            .put("versionString", versionString ?: JSONObject.NULL)
            .put("dbPath", dbPath)
            .put("binaryPath", binaryPath)
            .put("binaryPresent", binaryPresent)
            .put("binaryExecutable", binaryExecutable)
            .put("binarySha256", binarySha256 ?: JSONObject.NULL)
            .put("lastExitCode", lastExitCode ?: JSONObject.NULL)
            .put("lastExitReason", lastExitReason ?: JSONObject.NULL)
            .put("lastError", lastError ?: JSONObject.NULL)
            .put("activeRequestCount", activeRequestCount)
            .put("stderrTail", JSONArray(stderrTail))
    }

    data class HealthCheckResult(
        val ok: Boolean,
        val latencyMs: Long,
        val version: String?,
        val versionString: String?,
        val status: StatusSnapshot,
    )

    data class RpcCallResult(
        val id: Long,
        val method: String,
        val result: Any?,
        val elapsedMs: Long,
    )

    open class ButlerException(
        val code: String,
        message: String,
        val rpcCode: Long? = null,
        val dataJson: String? = null,
        cause: Throwable? = null,
    ) : RuntimeException(message, cause)

    private class PendingRequest(
        val id: Long,
        val clientRequestId: String?,
        val method: String,
        val startedAtNs: Long,
        val future: CompletableFuture<Any?>,
    )

    private class ManagedProcess(
        val generation: Long,
        val process: Process,
        val pid: Int?,
        val writer: BufferedWriter,
        val reader: BufferedReader,
        val startedAtMs: Long,
    ) {
        val writeLock = Any()
        val pendingById = ConcurrentHashMap<Long, PendingRequest>()
        val pendingIdByClientId = ConcurrentHashMap<String, Long>()
        val stderrLines = mutableListOf<String>()
        @Volatile
        var stopRequested = false
        @Volatile
        var closed = false
        var stdoutThread: Thread? = null
        var stderrThread: Thread? = null

        fun safeExitCode(): Int? = ProcessCompat.safeExitCode(process)

        fun isProcessAlive(): Boolean = ProcessCompat.isAlive(process)

        fun recordStderr(line: String) {
            synchronized(stderrLines) {
                if (stderrLines.size >= MAX_STDERR_LINES) {
                    stderrLines.removeAt(0)
                }
                stderrLines.add(line)
            }
        }

        fun stderrSnapshot(): List<String> = synchronized(stderrLines) { stderrLines.toList() }

        fun closeStreams() {
            closeQuietly(writer)
            closeQuietly(reader)
            closeQuietly(process.outputStream)
            closeQuietly(process.inputStream)
            closeQuietly(process.errorStream)
        }
    }

    companion object {
        private const val TAG = "ButlerProcessManager"
        const val BINARY_NAME = "libbutler.so"
        const val EXPECTED_SHA256 =
            "a8b404080ea2991c691b761297805d9e0c357ba0af9152b9e7f64f970ad39396"

        const val CODE_UNAVAILABLE = "BUTLER_UNAVAILABLE"
        const val CODE_TIMEOUT = "BUTLER_TIMEOUT"
        const val CODE_CANCELLED = "BUTLER_CANCELLED"
        const val CODE_RPC_ERROR = "BUTLER_RPC_ERROR"
        const val CODE_INVALID_REQUEST = "IO_ERROR"

        const val DEFAULT_RPC_TIMEOUT_MS = ButlerRpcTimeoutPolicy.DEFAULT_TIMEOUT_MS
        const val DEFAULT_STARTUP_TIMEOUT_MS = 15_000L
        const val DEFAULT_SHUTDOWN_TIMEOUT_MS = 10_000L
        const val MIN_RPC_TIMEOUT_MS = ButlerRpcTimeoutPolicy.MIN_TIMEOUT_MS
        const val MAX_RPC_TIMEOUT_MS = ButlerRpcTimeoutPolicy.DEFAULT_MAX_TIMEOUT_MS
        private const val MAX_STDERR_LINES = 100

        @Volatile
        private var instance: ButlerProcessManager? = null

        fun getInstance(context: Context): ButlerProcessManager {
            return instance ?: synchronized(this) {
                instance ?: ButlerProcessManager(context.applicationContext).also {
                    instance = it
                }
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

        private fun extractProcessPid(process: Process): Int? {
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
    }

    private val operationLock = ReentrantLock()
    private val stateLock = Any()
    private val nextRpcId = AtomicLong(1L)
    private val nextGeneration = AtomicLong(1L)
    private val listenerCount = AtomicInteger(0)
    private val listeners = ConcurrentHashMap<Int, EventListener>()

    @Volatile
    private var current: ManagedProcess? = null

    @Volatile
    private var state: State = State.STOPPED

    @Volatile
    private var cachedBinarySha256: String? = null

    @Volatile
    private var cachedVersion: String? = null

    @Volatile
    private var cachedVersionString: String? = null

    @Volatile
    private var lastExitCode: Int? = null

    @Volatile
    private var lastExitReason: String? = null

    @Volatile
    private var lastError: String? = null

    fun addListener(listener: EventListener): Int {
        val token = listenerCount.incrementAndGet()
        listeners[token] = listener
        return token
    }

    fun removeListener(token: Int) {
        listeners.remove(token)
    }

    private fun binaryFile(): File = File(appContext.applicationInfo.nativeLibraryDir, BINARY_NAME)

    private fun butlerRootDir(): File = File(appContext.filesDir, "butler").apply { mkdirs() }

    private fun dbFile(): File {
        val dir = File(butlerRootDir(), "db").apply { mkdirs() }
        return File(dir, "butler.db")
    }

    private fun verifyOrHashBinary(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        if (sha != EXPECTED_SHA256) {
            throw ButlerException(
                CODE_UNAVAILABLE,
                "Packaged libbutler.so failed SHA-256 verification (expected $EXPECTED_SHA256, got $sha)."
            )
        }
        cachedBinarySha256 = sha
        return sha
    }

    fun status(): StatusSnapshot {
        val binary = binaryFile()
        return synchronized(stateLock) {
            val mp = current
            val alive = mp?.isProcessAlive() == true
            val effectiveState = if (state == State.RUNNING && !alive) {
                State.FAILED
            } else {
                state
            }
            StatusSnapshot(
                state = effectiveState,
                running = alive,
                pid = mp?.pid,
                instanceGeneration = mp?.generation ?: 0L,
                startedAtMs = mp?.startedAtMs,
                version = cachedVersion,
                versionString = cachedVersionString,
                dbPath = dbFile().absolutePath,
                binaryPath = binary.absolutePath,
                binaryPresent = binary.isFile,
                binaryExecutable = binary.isFile && binary.canExecute(),
                binarySha256 = cachedBinarySha256,
                lastExitCode = lastExitCode ?: mp?.safeExitCode(),
                lastExitReason = lastExitReason,
                lastError = lastError,
                activeRequestCount = mp?.pendingById?.size ?: 0,
                stderrTail = mp?.stderrSnapshot() ?: emptyList(),
            )
        }
    }

    private fun emitStateChanged() {
        val snapshot = status()
        listeners.values.forEach { listener ->
            try {
                listener.onStateChanged(snapshot)
            } catch (t: Throwable) {
                Log.w(TAG, "State listener threw", t)
            }
        }
    }

    private fun emitNotification(method: String, paramsJson: String?) {
        listeners.values.forEach { listener ->
            try {
                listener.onNotification(method, paramsJson)
            } catch (t: Throwable) {
                Log.w(TAG, "Notification listener threw for $method", t)
            }
        }
    }

    /**
     * Serialized via operationLock so concurrent start() or ensureRunning() calls
     * always reuse the single running/starting Butler process rather than killing
     * or duplicating it.
     */
    fun start(): StatusSnapshot {
        val result = operationLock.withLock {
            startLocked()
        }
        emitStateChanged()
        return result
    }

    private fun startLocked(): StatusSnapshot {
        val staleToCleanup: ManagedProcess?
        synchronized(stateLock) {
            val existing = current
            if (existing != null && existing.isProcessAlive() && state == State.RUNNING) {
                return status()
            }
            staleToCleanup = existing
            if (existing != null) {
                current = null
            }
            cachedVersion = null
            cachedVersionString = null
            state = State.STARTING
            lastError = null
        }

        if (staleToCleanup != null) {
            cleanupProcess(staleToCleanup, reason = "replaced_dead_instance")
        }
        emitStateChanged()

        val startedProcess: ManagedProcess
        try {
            val binary = binaryFile()
            if (!binary.isFile || !binary.canExecute()) {
                throw ButlerException(
                    CODE_UNAVAILABLE,
                    "Butler executable not available at ${binary.absolutePath} " +
                        "(build with arm64-v8a libbutler.so and useLegacyPackaging=true)."
                )
            }

            verifyOrHashBinary(binary)

            val root = butlerRootDir()
            val configHome = File(root, ".config").apply { mkdirs() }
            val configDir = File(configHome, "itch").apply { mkdirs() }
            val tmpDir = File(appContext.cacheDir, "butler-tmp").apply { mkdirs() }
            val dbPath = dbFile().absolutePath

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
                directory(root)
                environment()["HOME"] = root.absolutePath
                environment()["XDG_CONFIG_HOME"] = configHome.absolutePath
                environment()["XDG_CONFIG_PATH"] = configDir.absolutePath
                environment()["TMPDIR"] = tmpDir.absolutePath
            }

            val proc = pb.start()
            val generation = nextGeneration.getAndIncrement()
            val pid = extractProcessPid(proc)
            val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            val managed = ManagedProcess(
                generation = generation,
                process = proc,
                pid = pid,
                writer = writer,
                reader = reader,
                startedAtMs = System.currentTimeMillis(),
            )

            synchronized(stateLock) {
                current = managed
            }
            startIoThreads(managed)
            startedProcess = managed
        } catch (t: Throwable) {
            synchronized(stateLock) {
                state = State.FAILED
                lastError = t.message ?: t::class.java.simpleName
            }
            emitStateChanged()
            if (t is ButlerException) throw t
            throw ButlerException(CODE_UNAVAILABLE, "Failed to start Butler daemon: $lastError", cause = t)
        }

        // Probe real Version.Get while still holding operationLock (never stateLock)
        // so no concurrent start() or stop() can tear down the starting instance.
        try {
            val res = callInternal(
                managed = startedProcess,
                method = "Version.Get",
                params = JSONObject(),
                clientRequestId = null,
                timeoutMs = DEFAULT_STARTUP_TIMEOUT_MS,
            )
            val versionObj = res.result as? JSONObject
            val version = versionObj?.optString("version")?.takeIf { it.isNotEmpty() }
                ?: throw ButlerException(CODE_UNAVAILABLE, "Version.Get returned empty version.")
            val versionString = versionObj.optString("versionString").ifEmpty { version }

            synchronized(stateLock) {
                if (current === startedProcess && startedProcess.isProcessAlive()) {
                    cachedVersion = version
                    cachedVersionString = versionString
                    state = State.RUNNING
                    lastError = null
                    Log.i(
                        TAG,
                        "Butler started (gen=${startedProcess.generation}, pid=${startedProcess.pid}, version=$versionString)"
                    )
                } else {
                    throw ButlerException(
                        CODE_UNAVAILABLE,
                        "Butler exited during startup verification (exitCode=${startedProcess.safeExitCode()})."
                    )
                }
            }
            return status()
        } catch (t: Throwable) {
            synchronized(stateLock) {
                if (current === startedProcess) {
                    current = null
                    cachedVersion = null
                    cachedVersionString = null
                    state = State.FAILED
                    lastError = t.message ?: t::class.java.simpleName
                }
            }
            cleanupProcess(startedProcess, reason = "startup_probe_failed")
            emitStateChanged()
            if (t is ButlerException) throw t
            throw ButlerException(CODE_UNAVAILABLE, "Butler startup probe failed: ${t.message}", cause = t)
        }
    }

    fun stop(): StatusSnapshot {
        val result = operationLock.withLock {
            stopLocked()
        }
        emitStateChanged()
        return result
    }

    private fun stopLocked(): StatusSnapshot {
        val target: ManagedProcess = synchronized(stateLock) {
            val existing = current ?: run {
                cachedVersion = null
                cachedVersionString = null
                state = State.STOPPED
                return status()
            }
            state = State.STOPPING
            existing.stopRequested = true
            existing
        }
        emitStateChanged()

        if (target.isProcessAlive()) {
            try {
                callInternal(
                    managed = target,
                    method = "Meta.Shutdown",
                    params = JSONObject(),
                    clientRequestId = null,
                    timeoutMs = 5_000L,
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Meta.Shutdown RPC failed during stop(): ${t.message}")
            }

            val exitedGracefully = try {
                ProcessCompat.waitFor(target.process, DEFAULT_SHUTDOWN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (exitedGracefully) {
                val exit = target.safeExitCode()
                synchronized(stateLock) {
                    lastExitCode = exit
                    lastExitReason = if (exit == 0) "graceful_shutdown" else "shutdown_nonzero_exit"
                }
            } else {
                val wasAliveBeforeKill = target.isProcessAlive()
                val killStartNs = System.nanoTime()
                val terminationMethod = if (wasAliveBeforeKill) {
                    ProcessCompat.terminateForcibly(target.process)
                } else {
                    ProcessCompat.TerminationMethod.NOT_NEEDED
                }
                val exitedAfterKill = try {
                    ProcessCompat.waitFor(target.process, 5_000L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    !target.isProcessAlive()
                }
                val killElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - killStartNs)
                val exit = target.safeExitCode()
                val reason = when {
                    !wasAliveBeforeKill -> "exited_before_forced_kill"
                    !exitedAfterKill -> "termination_timeout"
                    exit != null && exit != 0 -> "forced_kill_after_shutdown_timeout"
                    else -> "forced_kill_zero_exit_anomaly"
                }
                synchronized(stateLock) {
                    lastExitCode = exit
                    lastExitReason = reason
                }
                Log.w(
                    TAG,
                    "Terminated Butler (gen=${target.generation}, pid=${target.pid}, " +
                        "method=${terminationMethod.wireValue}, wasAliveBeforeKill=$wasAliveBeforeKill, " +
                        "exitedAfterKill=$exitedAfterKill, elapsedMs=$killElapsedMs, exitCode=$exit, reason=$reason)"
                )
            }
        } else {
            val exit = target.safeExitCode()
            synchronized(stateLock) {
                if (lastExitCode == null && exit != null) {
                    lastExitCode = exit
                }
                if (lastExitReason == null) {
                    lastExitReason = "already_exited_before_stop"
                }
            }
        }

        val reasonSnapshot = synchronized(stateLock) {
            if (current === target) {
                current = null
            }
            cachedVersion = null
            cachedVersionString = null
            state = State.STOPPED
            lastExitReason ?: "stopped"
        }
        cleanupProcess(target, reason = reasonSnapshot)
        return status()
    }

    /**
     * Atomically stops and restarts Butler under operationLock so no concurrent
     * start()/ensureRunning() call can interleave between stop and start.
     */
    fun restart(): StatusSnapshot {
        val result = operationLock.withLock {
            stopLocked()
            startLocked()
        }
        emitStateChanged()
        return result
    }

    fun healthCheck(timeoutMs: Long = 5_000L): HealthCheckResult {
        val managed = ensureRunning()
        val startNs = System.nanoTime()
        val res = callInternal(
            managed = managed,
            method = "Version.Get",
            params = JSONObject(),
            clientRequestId = null,
            timeoutMs = timeoutMs.coerceIn(MIN_RPC_TIMEOUT_MS, MAX_RPC_TIMEOUT_MS),
        )
        val latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        val obj = res.result as? JSONObject
        val version = obj?.optString("version")?.takeIf { it.isNotEmpty() }
        val versionString = obj?.optString("versionString")?.ifEmpty { version }
        if (version != null) {
            synchronized(stateLock) {
                if (current === managed) {
                    cachedVersion = version
                    cachedVersionString = versionString
                }
            }
        }
        return HealthCheckResult(
            ok = version != null && managed.isProcessAlive(),
            latencyMs = latencyMs,
            version = version,
            versionString = versionString,
            status = status(),
        )
    }

    fun call(
        method: String,
        params: JSONObject = JSONObject(),
        clientRequestId: String? = null,
        timeoutMs: Long? = null,
    ): RpcCallResult {
        val trimmedMethod = method.trim()
        if (trimmedMethod.isEmpty()) {
            throw ButlerException(CODE_INVALID_REQUEST, "Butler RPC method name cannot be empty.")
        }
        val effectiveTimeout = ButlerRpcTimeoutPolicy.resolveTimeoutMs(trimmedMethod, timeoutMs)
        val managed = ensureRunning()
        return callInternal(managed, trimmedMethod, params, clientRequestId, effectiveTimeout)
    }

    private fun sendDownloadsDriveCancelBestEffort(managed: ManagedProcess) {
        if (!managed.isProcessAlive() || managed.closed) {
            return
        }
        val cancelId = nextRpcId.getAndIncrement()
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", cancelId)
            .put("method", "Downloads.Drive.Cancel")
            .put("params", JSONObject())
        // Run off the caller thread so synchronous cancelRequest/cancelAllRequests never block.
        Thread({
            if (!managed.isProcessAlive() || managed.closed) {
                return@Thread
            }
            try {
                synchronized(managed.writeLock) {
                    managed.writer.write(payload.toString())
                    managed.writer.write("\n")
                    managed.writer.flush()
                }
                Log.i(TAG, "Sent graceful Downloads.Drive.Cancel (id=$cancelId, gen=${managed.generation})")
            } catch (t: Throwable) {
                Log.w(TAG, "Failed sending Downloads.Drive.Cancel: ${t.message}")
            }
        }, "butler-drive-cancel-${managed.generation}").apply {
            isDaemon = true
            start()
        }
    }

    fun cancelRequest(clientRequestId: String): Boolean {
        val mp = current ?: return false
        val rpcId = mp.pendingIdByClientId.remove(clientRequestId) ?: return false
        val pending = mp.pendingById.remove(rpcId) ?: return false
        if (pending.method == "Downloads.Drive") {
            sendDownloadsDriveCancelBestEffort(mp)
        }
        pending.future.completeExceptionally(
            ButlerException(
                CODE_CANCELLED,
                "Butler RPC \"${pending.method}\" was cancelled by caller (daemon remains running)."
            )
        )
        return true
    }

    /**
     * Cancels all currently in-flight Butler JSON-RPC calls (e.g., on user logout)
     * without shutting down the shared Butler daemon so subsequent sign-in stays fast.
     * Sends a graceful `Downloads.Drive.Cancel` if a drive loop is active so the Go
     * daemon does not keep an orphaned driver loop running after logout.
     */
    fun cancelAllRequests(reason: String = "Cancelled on sign-out"): Int {
        val mp = current ?: return 0
        val entries = mp.pendingById.values.toList()
        if (entries.isEmpty()) {
            return 0
        }
        val hadActiveDrive = entries.any { it.method == "Downloads.Drive" }
        mp.pendingById.clear()
        mp.pendingIdByClientId.clear()
        if (hadActiveDrive) {
            sendDownloadsDriveCancelBestEffort(mp)
        }
        entries.forEach { pending ->
            pending.future.completeExceptionally(
                ButlerException(
                    CODE_CANCELLED,
                    "Butler RPC \"${pending.method}\" was cancelled ($reason)."
                )
            )
        }
        return entries.size
    }

    private fun ensureRunning(): ManagedProcess {
        synchronized(stateLock) {
            val existing = current
            if (existing != null && existing.isProcessAlive() && state == State.RUNNING) {
                return existing
            }
        }
        operationLock.withLock {
            synchronized(stateLock) {
                val existing = current
                if (existing != null && existing.isProcessAlive() && state == State.RUNNING) {
                    return existing
                }
            }
            startLocked()
            emitStateChanged()
            return synchronized(stateLock) {
                current?.takeIf { it.isProcessAlive() }
            } ?: throw ButlerException(CODE_UNAVAILABLE, lastError ?: "Butler daemon is not running.")
        }
    }

    private fun callInternal(
        managed: ManagedProcess,
        method: String,
        params: JSONObject,
        clientRequestId: String?,
        timeoutMs: Long,
    ): RpcCallResult {
        if (!managed.isProcessAlive()) {
            val exit = managed.safeExitCode()
            throw ButlerException(
                CODE_UNAVAILABLE,
                "Butler daemon is not alive (exitCode=$exit, stderrTail=${managed.stderrSnapshot()})."
            )
        }

        val id = nextRpcId.getAndIncrement()
        val future = CompletableFuture<Any?>()
        val pending = PendingRequest(
            id = id,
            clientRequestId = clientRequestId,
            method = method,
            startedAtNs = System.nanoTime(),
            future = future,
        )

        managed.pendingById[id] = pending
        if (clientRequestId != null) {
            managed.pendingIdByClientId[clientRequestId] = id
        }

        val request = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)

        try {
            synchronized(managed.writeLock) {
                managed.writer.write(request.toString())
                managed.writer.write("\n")
                managed.writer.flush()
            }
        } catch (t: Throwable) {
            removePending(managed, pending)
            val exit = managed.safeExitCode()
            val diag = ButlerRpcTimeoutPolicy.redactForLog(
                "Failed writing \"$method\" to Butler stdin (exitCode=$exit, stderrTail=${managed.stderrSnapshot()})."
            )
            Log.w(TAG, diag, t)
            throw ButlerException(
                CODE_UNAVAILABLE,
                "Failed sending \"$method\" to the background service (it may be restarting).",
                cause = t,
            )
        }

        return try {
            val result = future.get(timeoutMs, TimeUnit.MILLISECONDS)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pending.startedAtNs)
            RpcCallResult(id = id, method = method, result = result, elapsedMs = elapsedMs)
        } catch (_: TimeoutException) {
            if (method == "Downloads.Drive") {
                sendDownloadsDriveCancelBestEffort(managed)
            }
            val diag = ButlerRpcTimeoutPolicy.redactForLog(
                "Butler RPC \"$method\" timed out after ${timeoutMs}ms " +
                    "(pid=${managed.pid}, exitCode=${managed.safeExitCode()}, stderrTail=${managed.stderrSnapshot()})."
            )
            Log.w(TAG, diag)
            throw ButlerException(
                CODE_TIMEOUT,
                ButlerRpcTimeoutPolicy.formatTimeoutMessage(method, timeoutMs)
            )
        } catch (_: CancellationException) {
            throw ButlerException(
                CODE_CANCELLED,
                "Butler RPC \"$method\" was cancelled."
            )
        } catch (ex: ExecutionException) {
            val cause = ex.cause
            if (cause is ButlerException) throw cause
            throw ButlerException(
                CODE_UNAVAILABLE,
                cause?.message ?: "Butler RPC \"$method\" failed.",
                cause = cause,
            )
        } finally {
            removePending(managed, pending)
        }
    }

    private fun removePending(managed: ManagedProcess, pending: PendingRequest) {
        managed.pendingById.remove(pending.id)
        if (pending.clientRequestId != null) {
            managed.pendingIdByClientId.remove(pending.clientRequestId, pending.id)
        }
    }

    private fun startIoThreads(managed: ManagedProcess) {
        val stderrThread = Thread({
            try {
                BufferedReader(InputStreamReader(managed.process.errorStream, Charsets.UTF_8)).useLines { lines ->
                    lines.forEach { line ->
                        managed.recordStderr(line)
                        Log.d(TAG, "[butler stderr gen=${managed.generation}] $line")
                    }
                }
            } catch (_: Throwable) {
                // Stream closed during shutdown.
            }
        }, "butler-stderr-${managed.generation}").apply {
            isDaemon = true
            start()
        }

        val stdoutThread = Thread({
            var failureMessage = "Unexpected EOF from Butler stdout."
            try {
                while (true) {
                    val line = managed.reader.readLine() ?: break
                    handleIncomingLine(managed, line)
                }
            } catch (t: Throwable) {
                failureMessage = "Butler stdout read error: ${t.message ?: t::class.java.simpleName}"
            } finally {
                val exit = waitBriefExitCode(managed)
                val reason = if (managed.stopRequested) "graceful_shutdown" else "unexpected_eof"
                val detail = "$failureMessage (gen=${managed.generation}, pid=${managed.pid}, exitCode=$exit, stderrTail=${managed.stderrSnapshot()})"
                failAllPending(managed, CODE_UNAVAILABLE, detail)
                var notifyState = false
                synchronized(stateLock) {
                    if (current === managed) {
                        lastExitCode = exit
                        lastExitReason = reason
                        cachedVersion = null
                        cachedVersionString = null
                        if (!managed.stopRequested) {
                            state = State.FAILED
                            lastError = detail
                            Log.w(TAG, detail)
                        } else {
                            state = State.STOPPED
                        }
                        notifyState = true
                    }
                }
                if (notifyState) {
                    emitStateChanged()
                }
            }
        }, "butler-stdout-${managed.generation}").apply {
            isDaemon = true
            start()
        }

        managed.stderrThread = stderrThread
        managed.stdoutThread = stdoutThread
    }

    private fun waitBriefExitCode(managed: ManagedProcess): Int? {
        managed.safeExitCode()?.let { return it }
        return try {
            if (ProcessCompat.waitFor(managed.process, 500L, TimeUnit.MILLISECONDS)) {
                managed.safeExitCode()
            } else {
                null
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun handleIncomingLine(managed: ManagedProcess, line: String) {
        val msg = try {
            JSONObject(line)
        } catch (t: Throwable) {
            Log.w(TAG, "Ignoring non-JSON line on Butler stdout: $line", t)
            return
        }

        val hasId = msg.has("id") && !msg.isNull("id")
        val hasMethod = msg.has("method") && !msg.isNull("method")

        if (!hasId && hasMethod) {
            val method = msg.optString("method")
            val paramsJson = if (msg.has("params") && !msg.isNull("params")) {
                msg.get("params").toString()
            } else {
                null
            }
            emitNotification(method, paramsJson)
            return
        }

        if (hasId && hasMethod) {
            val reverseId = msg.optLong("id", Long.MIN_VALUE)
            val method = msg.optString("method")
            Log.w(TAG, "Rejecting unsupported reverse request from Butler: method=$method id=$reverseId")
            val reply = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", reverseId)
                .put(
                    "error",
                    JSONObject()
                        .put("code", -32601L)
                        .put("message", "Reverse request \"$method\" is not supported on Android yet.")
                )
            try {
                synchronized(managed.writeLock) {
                    managed.writer.write(reply.toString())
                    managed.writer.write("\n")
                    managed.writer.flush()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed sending reverse-request rejection", t)
            }
            return
        }

        if (hasId && (msg.has("result") || msg.has("error"))) {
            val id = msg.optLong("id", Long.MIN_VALUE)
            val pending = managed.pendingById.remove(id) ?: run {
                Log.d(TAG, "Ignoring late or unsolicited Butler RPC response (id=$id, gen=${managed.generation})")
                return
            }
            if (pending.clientRequestId != null) {
                managed.pendingIdByClientId.remove(pending.clientRequestId, id)
            }

            if (msg.has("error") && !msg.isNull("error")) {
                val errObj = msg.getJSONObject("error")
                val rpcCode = errObj.optLong("code", -1L)
                val rpcMsg = errObj.optString("message", "Butler RPC error")
                val dataJson = if (errObj.has("data") && !errObj.isNull("data")) {
                    errObj.get("data").toString()
                } else {
                    null
                }
                pending.future.completeExceptionally(
                    ButlerException(
                        code = CODE_RPC_ERROR,
                        message = rpcMsg,
                        rpcCode = rpcCode,
                        dataJson = dataJson,
                    )
                )
                return
            }

            val resultValue: Any? = if (msg.has("result") && !msg.isNull("result")) {
                msg.get("result")
            } else {
                null
            }
            pending.future.complete(resultValue)
        }
    }

    private fun failAllPending(managed: ManagedProcess, code: String, message: String) {
        val entries = managed.pendingById.values.toList()
        managed.pendingById.clear()
        managed.pendingIdByClientId.clear()
        entries.forEach { pending ->
            pending.future.completeExceptionally(ButlerException(code, message))
        }
    }

    /**
     * Safe teardown ordering: fail pending RPCs -> terminate & wait for child
     * process -> close streams (never blocks on a stalled pipe writer) -> join IO threads.
     * Never called while holding stateLock.
     */
    private fun cleanupProcess(managed: ManagedProcess, reason: String) {
        if (managed.closed) return
        managed.closed = true
        failAllPending(managed, CODE_UNAVAILABLE, "Butler daemon stopped ($reason).")
        if (managed.isProcessAlive()) {
            ProcessCompat.terminateForcibly(managed.process)
            try {
                ProcessCompat.waitFor(managed.process, 3_000L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        managed.closeStreams()
        try {
            managed.stderrThread?.join(1_000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            managed.stdoutThread?.join(1_000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}

/**
 * API-24-compatible helpers for [java.lang.Process] lifecycle operations.
 *
 * `minSdkVersion` is 24, while `Process.isAlive()`, timed `Process.waitFor(long, TimeUnit)`,
 * and `Process.destroyForcibly()` were introduced in Android API 26 (Android 8.0 / Oreo).
 *
 * Termination semantics:
 * - On API 26+: [terminateForcibly] calls [Process.destroyForcibly] (forced kill).
 * - On API 24–25: [Process.destroyForcibly] does not exist in the public Android SDK, so
 *   [terminateForcibly] falls back to [Process.destroy]. `destroy()` is NOT equivalent to
 *   `destroyForcibly()`: it requests termination via the OS process handle and may not stop a
 *   child process that ignores or blocks graceful termination signals. Callers therefore always
 *   follow termination with bounded [waitFor], stream closure, and bounded IO-thread joins.
 *   Reflection-based `Process.sendSignal(pid, SIGNAL_KILL)` is intentionally NOT used because
 *   of PID-reuse race risk and reliance on private `Process` fields.
 */
internal object ProcessCompat {
    const val INITIAL_POLL_INTERVAL_MS = 10L
    const val MAX_POLL_INTERVAL_MS = 50L

    enum class TerminationMethod(val wireValue: String) {
        NOT_NEEDED("not_needed"),
        DESTROY_FORCIBLY("destroyForcibly"),
        DESTROY_FALLBACK("destroy_api24_fallback"),
    }

    fun safeExitCode(process: Process): Int? = try {
        process.exitValue()
    } catch (_: IllegalThreadStateException) {
        null
    }

    fun isAlive(process: Process): Boolean = safeExitCode(process) == null

    @Throws(InterruptedException::class)
    fun waitFor(process: Process, timeout: Long, unit: TimeUnit): Boolean {
        val clampedTimeout = timeout.coerceAtLeast(0L)
        if (safeExitCode(process) != null) {
            return true
        }
        val timeoutNs = unit.toNanos(clampedTimeout)
        if (timeoutNs <= 0L) {
            return false
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            process.waitFor(timeoutNs, TimeUnit.NANOSECONDS)
        } else {
            waitForWithPolling(process, timeoutNs)
        }
    }

    /**
     * Bounded monotonic backoff polling fallback for API 24–25.
     *
     * Avoids leaking uninterruptible waiter threads and avoids busy loops by backing off from
     * [INITIAL_POLL_INTERVAL_MS] up to [MAX_POLL_INTERVAL_MS], clamped to the remaining deadline.
     * Preserves standard Java interruption semantics by throwing [InterruptedException].
     */
    @Throws(InterruptedException::class)
    internal fun waitForWithPolling(
        process: Process,
        timeoutNs: Long,
        nanoTime: () -> Long = System::nanoTime,
        sleeper: (Long) -> Unit = Thread::sleep,
    ): Boolean {
        if (safeExitCode(process) != null) {
            return true
        }
        if (timeoutNs <= 0L) {
            return false
        }
        val deadlineNs = nanoTime() + timeoutNs
        var sleepMs = INITIAL_POLL_INTERVAL_MS
        while (true) {
            if (Thread.interrupted()) {
                throw InterruptedException("Interrupted while waiting for process exit.")
            }
            val remainingNs = deadlineNs - nanoTime()
            if (remainingNs <= 0L) {
                return safeExitCode(process) != null
            }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(remainingNs).coerceAtLeast(1L)
            sleeper(sleepMs.coerceAtMost(remainingMs))
            if (safeExitCode(process) != null) {
                return true
            }
            sleepMs = (sleepMs * 2L).coerceAtMost(MAX_POLL_INTERVAL_MS)
        }
    }

    /**
     * Terminates [process] using [Process.destroyForcibly] on API 26+ and falls back to
     * [Process.destroy] on API 24–25 where `destroyForcibly()` is unavailable.
     */
    fun terminateForcibly(process: Process): TerminationMethod {
        if (!isAlive(process)) {
            return TerminationMethod.NOT_NEEDED
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            process.destroyForcibly()
            TerminationMethod.DESTROY_FORCIBLY
        } else {
            process.destroy()
            TerminationMethod.DESTROY_FALLBACK
        }
    }
}
