package io.itch.unofficial.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.result.ActivityResult
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import java.io.File
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phase 3A Native Android Bridge Foundation.
 *
 * Implements only low-risk, non-sensitive capabilities using standard Android
 * APIs (no extra permissions, no shell execution, no unrestricted filesystem
 * access, no fake Butler or OAuth responses). All deferred or desktop-only
 * capabilities reject with a consistent serialized error payload:
 *   { code, capability, message }
 */
@CapacitorPlugin(name = "ItchNativeBridge")
class ItchNativeBridgePlugin : Plugin() {

    private companion object {
        const val CODE_NOT_IMPLEMENTED = "NOT_IMPLEMENTED"
        const val CODE_UNSUPPORTED = "UNSUPPORTED_ON_PLATFORM"
        const val CODE_BUTLER_UNAVAILABLE = "BUTLER_UNAVAILABLE"
        const val CODE_INVALID_URL = "INVALID_URL"
        const val CODE_NO_HANDLER = "NO_ACTIVITY_HANDLER"
        const val CODE_IO_ERROR = "IO_ERROR"

        const val MAX_URL_LENGTH = 2048
    }

    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "itch-native-bridge").apply {
            isDaemon = true
        }
    }

    @Volatile
    private var destroyed = false

    private var butlerListenerToken: Int? = null
    private lateinit var butlerManager: ButlerProcessManager
    private lateinit var safManager: SafDirectoryManager
    private val directoryPickerActive = AtomicBoolean(false)

    override fun load() {
        super.load()
        butlerManager = ButlerProcessManager.getInstance(context)
        safManager = SafDirectoryManager(context.applicationContext)
        butlerListenerToken = butlerManager.addListener(object : ButlerProcessManager.EventListener {
            override fun onStateChanged(status: ButlerProcessManager.StatusSnapshot) {
                if (destroyed) return
                val payload = JSObject.fromJSONObject(status.toJson())
                notifyListeners("butlerStateChanged", payload)
            }

            override fun onNotification(method: String, paramsJson: String?) {
                if (destroyed) return
                val payload = JSObject().apply {
                    put("method", method)
                    if (paramsJson != null) {
                        try {
                            put("params", org.json.JSONObject(paramsJson))
                        } catch (_: Exception) {
                            put("params", paramsJson)
                        }
                    } else {
                        put("params", org.json.JSONObject.NULL)
                    }
                }
                notifyListeners("butlerNotification", payload)
            }
        })
    }

    override fun handleOnDestroy() {
        destroyed = true
        butlerListenerToken?.let { token ->
            if (::butlerManager.isInitialized) {
                butlerManager.removeListener(token)
            }
        }
        butlerListenerToken = null

        // Preserve the single shared Butler daemon across Activity recreation
        // (orientation/locale/config changes). Stop only when the Activity is
        // genuinely finishing.
        val changingConfig = activity?.isChangingConfigurations == true
        val finishing = activity?.isFinishing == true
        if (!changingConfig) {
            directoryPickerActive.set(false)
        }
        if (!changingConfig && finishing && ::butlerManager.isInitialized) {
            Thread({
                try {
                    butlerManager.stop()
                } catch (_: Throwable) {
                    // Best-effort cleanup on app exit.
                }
            }, "butler-shutdown").apply {
                isDaemon = true
                start()
            }
        }

        executor.shutdownNow()
        super.handleOnDestroy()
    }

    private fun rejectTyped(
        call: PluginCall,
        code: String,
        capability: String,
        message: String
    ) {
        val data = JSObject().apply {
            put("code", code)
            put("capability", capability)
            put("message", message)
        }
        call.reject(message, code, data)
    }

    private fun runInBackground(call: PluginCall, capability: String, block: () -> Unit) {
        if (destroyed) {
            rejectTyped(
                call,
                CODE_IO_ERROR,
                capability,
                "Bridge plugin is shutting down."
            )
            return
        }
        try {
            executor.execute {
                if (destroyed) {
                    return@execute
                }
                try {
                    block()
                } catch (ex: Exception) {
                    rejectTyped(
                        call,
                        CODE_IO_ERROR,
                        capability,
                        ex.message ?: "Unexpected native error in $capability."
                    )
                }
            }
        } catch (_: RejectedExecutionException) {
            rejectTyped(
                call,
                CODE_IO_ERROR,
                capability,
                "Bridge plugin executor is unavailable."
            )
        }
    }

    private fun readAppVersionInfo(): Pair<String, Long> {
        val pm = context.packageManager
        val pkgName = context.packageName
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkgName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkgName, 0)
        }
        val versionName = info.versionName ?: "0.0.0"
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        return versionName to versionCode
    }

    private fun primaryAbi(): String {
        val abis = Build.SUPPORTED_ABIS
        return if (abis != null && abis.isNotEmpty()) abis[0] else "unknown"
    }

    // -------------------------------------------------------------------------
    // IMPLEMENTED SAFE CAPABILITIES (No extra permissions, no PII)
    // -------------------------------------------------------------------------

    @PluginMethod
    fun getCapabilities(call: PluginCall) {
        val capabilities = JSObject().apply {
            put("getPlatformInfo", "implemented")
            put("sysinfoReport", "implemented")
            put("getUserCacheSize", "implemented")
            put("openExternalUrl", "implemented")
            put("readAppLog", "deferred")
            put("showOpenDialog", "implemented")
            put("pathKind", "deferred")
            put("butlerdCall", "implemented")
            put("butlerLifecycle", "implemented")
            put("safDirectory", "implemented")
            put("getPathForFile", "unsupported")
            put("getGPUFeatureStatus", "unsupported")
            put("legacyMarketPath", "unsupported")
        }
        call.resolve(JSObject().put("capabilities", capabilities))
    }

    @PluginMethod
    fun getPlatformInfo(call: PluginCall) {
        runInBackground(call, "platform.getInfo") {
            val (versionName, versionCode) = readAppVersionInfo()
            val result = JSObject().apply {
                put("platform", "android")
                put("appVersion", versionName)
                put("versionCode", versionCode)
                put("sdkInt", Build.VERSION.SDK_INT)
                put("release", Build.VERSION.RELEASE ?: "")
                put("primaryAbi", primaryAbi())
            }
            call.resolve(result)
        }
    }

    @PluginMethod
    fun sysinfoReport(call: PluginCall) {
        runInBackground(call, "sysinfo.report") {
            // Minimal, non-sensitive hardware/OS fields only.
            // Intentionally omits serial numbers, Android ID, IMEI, and build fingerprint.
            val cpu = JSObject().apply {
                put("manufacturer", Build.MANUFACTURER ?: "unknown")
                put("brand", Build.MODEL ?: "unknown")
                put("vendor", Build.HARDWARE ?: "unknown")
                put("speed", 0)
                put("cores", Runtime.getRuntime().availableProcessors())
            }

            val osInfo = JSObject().apply {
                put("platform", "android")
                put("arch", primaryAbi())
                put("distro", "Android")
                put("release", Build.VERSION.RELEASE ?: "unknown")
                put("codename", Build.VERSION.CODENAME ?: "")
                put("logofile", "android")
            }

            val report = JSObject().apply {
                put("cpu", cpu)
                put(
                    "graphics",
                    "Graphics controller probing is not supported in the Android shell yet."
                )
                put("osInfo", osInfo)
            }

            call.resolve(report)
        }
    }

    @PluginMethod
    fun getUserCacheSize(call: PluginCall) {
        runInBackground(call, "electron.getUserCacheSize") {
            val cacheDir = context.cacheDir
            if (cacheDir == null || !cacheDir.exists()) {
                call.resolve(JSObject().put("bytes", 0L))
                return@runInBackground
            }

            val rootCanonical = cacheDir.canonicalFile
            var totalBytes = 0L
            val stack = ArrayDeque<File>()
            stack.push(rootCanonical)

            while (stack.isNotEmpty()) {
                if (Thread.currentThread().isInterrupted || destroyed) {
                    return@runInBackground
                }
                val current = stack.pop()
                val children = current.listFiles() ?: continue
                for (child in children) {
                    // Never traverse symlinks outside app-private cacheDir.
                    val isSymlink = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        Files.isSymbolicLink(child.toPath())
                    } else {
                        val parentCanonical = child.parentFile?.canonicalFile
                        child.canonicalFile.parentFile != parentCanonical
                    }
                    if (isSymlink) {
                        continue
                    }

                    val canonicalChild = child.canonicalFile
                    if (!canonicalChild.path.startsWith(rootCanonical.path + File.separator)) {
                        continue
                    }

                    if (canonicalChild.isDirectory) {
                        stack.push(canonicalChild)
                    } else if (canonicalChild.isFile) {
                        totalBytes += canonicalChild.length().coerceAtLeast(0L)
                    }
                }
            }

            call.resolve(JSObject().put("bytes", totalBytes))
        }
    }

    @PluginMethod
    fun openExternalUrl(call: PluginCall) {
        val rawUrl = call.getString("url")?.trim() ?: ""
        if (rawUrl.isEmpty() || rawUrl.length > MAX_URL_LENGTH) {
            rejectTyped(
                call,
                CODE_INVALID_URL,
                "actions.openInExternalBrowser",
                "Invalid external URL: URL is empty or exceeds maximum length."
            )
            return
        }

        if (rawUrl.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            rejectTyped(
                call,
                CODE_INVALID_URL,
                "actions.openInExternalBrowser",
                "Invalid external URL: control characters are not allowed."
            )
            return
        }

        val uri = try {
            Uri.parse(rawUrl)
        } catch (_: Exception) {
            null
        }

        val scheme = uri?.scheme?.lowercase()
        val host = uri?.host
        if (uri == null || (scheme != "https" && scheme != "http") || host.isNullOrBlank()) {
            rejectTyped(
                call,
                CODE_INVALID_URL,
                "actions.openInExternalBrowser",
                "Rejected external URL: only absolute http:// and https:// URLs are allowed."
            )
            return
        }

        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            rejectTyped(
                call,
                CODE_NO_HANDLER,
                "actions.openInExternalBrowser",
                "No active Android activity available to open external URL."
            )
            return
        }

        val normalizedUrl = uri.toString()
        currentActivity.runOnUiThread {
            try {
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                currentActivity.startActivity(intent)
                call.resolve(
                    JSObject()
                        .put("opened", true)
                        .put("url", normalizedUrl)
                )
            } catch (_: ActivityNotFoundException) {
                rejectTyped(
                    call,
                    CODE_NO_HANDLER,
                    "actions.openInExternalBrowser",
                    "No browser application is installed to open this URL."
                )
            } catch (ex: SecurityException) {
                rejectTyped(
                    call,
                    CODE_NO_HANDLER,
                    "actions.openInExternalBrowser",
                    ex.message ?: "Android denied launching external URL."
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // DEFERRED CAPABILITIES (Explicit typed rejections; no fake data)
    // -------------------------------------------------------------------------

    @PluginMethod
    fun readAppLog(call: PluginCall) {
        rejectTyped(
            call,
            CODE_NOT_IMPLEMENTED,
            "files.readAppLog",
            "App log reading is not implemented yet; awaiting rotating app-private logger with redaction."
        )
    }

    @PluginMethod
    fun showOpenDialog(call: PluginCall) {
        selectDirectory(call)
    }

    @PluginMethod
    fun selectDirectory(call: PluginCall) {
        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            call.resolve(
                JSObject.fromJSONObject(
                    SafDirectoryManager.SelectResult(
                        status = SafDirectoryManager.STATUS_PROVIDER_ERROR,
                        code = CODE_NO_HANDLER,
                        message = "No active Android activity available to launch directory picker."
                    ).toJson()
                )
            )
            return
        }

        if (!directoryPickerActive.compareAndSet(false, true)) {
            call.resolve(
                JSObject.fromJSONObject(
                    SafDirectoryManager.SelectResult(
                        status = SafDirectoryManager.STATUS_PROVIDER_ERROR,
                        code = SafDirectoryManager.CODE_PICKER_BUSY,
                        message = "A directory picker request is already active."
                    ).toJson()
                )
            )
            return
        }

        val intent = safManager.buildOpenDocumentTreeIntent()
        // Rely on catching ActivityNotFoundException instead of resolveActivity(),
        // which can falsely return null on Android 11+ (targetSdk 36) without <queries>.
        currentActivity.runOnUiThread {
            if (destroyed || currentActivity.isFinishing || currentActivity.isDestroyed) {
                directoryPickerActive.set(false)
                call.resolve(
                    JSObject.fromJSONObject(
                        SafDirectoryManager.SelectResult(
                            status = SafDirectoryManager.STATUS_PROVIDER_ERROR,
                            code = CODE_NO_HANDLER,
                            message = "Activity is no longer available to launch directory picker."
                        ).toJson()
                    )
                )
                return@runOnUiThread
            }
            try {
                // Capacitor preserves the PluginCall across Activity recreation and delivers
                // the picker result to handleSelectDirectoryResult.
                startActivityForResult(call, intent, "handleSelectDirectoryResult")
            } catch (ex: ActivityNotFoundException) {
                directoryPickerActive.set(false)
                call.resolve(
                    JSObject.fromJSONObject(
                        SafDirectoryManager.SelectResult(
                            status = SafDirectoryManager.STATUS_PROVIDER_ERROR,
                            code = CODE_NO_HANDLER,
                            message = ex.message ?: "No document picker activity found."
                        ).toJson()
                    )
                )
            } catch (ex: SecurityException) {
                directoryPickerActive.set(false)
                call.resolve(
                    JSObject.fromJSONObject(
                        SafDirectoryManager.SelectResult(
                            status = SafDirectoryManager.STATUS_PERMISSION_DENIED,
                            code = SafDirectoryManager.CODE_PERMISSION_DENIED,
                            message = ex.message ?: "Android denied launching the document picker."
                        ).toJson()
                    )
                )
            } catch (ex: IllegalStateException) {
                directoryPickerActive.set(false)
                call.resolve(
                    JSObject.fromJSONObject(
                        SafDirectoryManager.SelectResult(
                            status = SafDirectoryManager.STATUS_PROVIDER_ERROR,
                            code = SafDirectoryManager.CODE_PROVIDER_ERROR,
                            message = ex.message ?: "Unable to launch document picker in current Activity state."
                        ).toJson()
                    )
                )
            }
        }
    }

    @ActivityCallback
    private fun handleSelectDirectoryResult(call: PluginCall?, result: ActivityResult) {
        directoryPickerActive.set(false)
        if (call == null) {
            return
        }

        if (result.resultCode != Activity.RESULT_OK) {
            call.resolve(
                JSObject.fromJSONObject(
                    SafDirectoryManager.SelectResult(
                        status = SafDirectoryManager.STATUS_CANCELLED,
                        message = "Directory selection cancelled by user."
                    ).toJson()
                )
            )
            return
        }

        val data = result.data
        val treeUri = data?.data
        val intentFlags = data?.flags ?: 0
        runInBackground(call, "saf.selectDirectory") {
            val outcome = safManager.persistSelection(treeUri, intentFlags)
            call.resolve(JSObject.fromJSONObject(outcome.toJson()))
        }
    }

    @PluginMethod
    fun getSelectedDirectories(call: PluginCall) {
        runInBackground(call, "saf.getSelectedDirectories") {
            val directories = safManager.getSelectedDirectoriesJson()
            call.resolve(JSObject().put("directories", directories))
        }
    }

    @PluginMethod
    fun validateDirectory(call: PluginCall) {
        val rawUri = call.getString("uri")
        runInBackground(call, "saf.validateDirectory") {
            val validation = safManager.validateDirectory(rawUri)
            call.resolve(JSObject.fromJSONObject(validation.toJson()))
        }
    }

    @PluginMethod
    fun releaseDirectoryPermission(call: PluginCall) {
        val rawUri = call.getString("uri")
        runInBackground(call, "saf.releaseDirectoryPermission") {
            val release = safManager.releaseDirectoryPermission(rawUri)
            call.resolve(JSObject.fromJSONObject(release.toJson()))
        }
    }

    @PluginMethod
    fun pathKind(call: PluginCall) {
        rejectTyped(
            call,
            CODE_NOT_IMPLEMENTED,
            "files.pathKind",
            "Filesystem path inspection is deferred; unrestricted filesystem access is not exposed."
        )
    }

    private fun rejectButlerException(
        call: PluginCall,
        capability: String,
        ex: ButlerProcessManager.ButlerException
    ) {
        val data = JSObject().apply {
            put("code", ex.code)
            put("capability", capability)
            put("message", ex.message ?: "Butler error in $capability.")
            if (ex.rpcCode != null) {
                put("rpcCode", ex.rpcCode)
            }
            if (ex.dataJson != null) {
                put("data", ex.dataJson)
            }
        }
        call.reject(ex.message ?: "Butler error in $capability.", ex.code, data)
    }

    @PluginMethod
    fun butlerStart(call: PluginCall) {
        runInBackground(call, "butler.start") {
            try {
                val status = butlerManager.start()
                call.resolve(JSObject.fromJSONObject(status.toJson()))
            } catch (ex: ButlerProcessManager.ButlerException) {
                rejectButlerException(call, "butler.start", ex)
            }
        }
    }

    @PluginMethod
    fun butlerStop(call: PluginCall) {
        runInBackground(call, "butler.stop") {
            val status = butlerManager.stop()
            call.resolve(JSObject.fromJSONObject(status.toJson()))
        }
    }

    @PluginMethod
    fun butlerRestart(call: PluginCall) {
        runInBackground(call, "butler.restart") {
            try {
                val status = butlerManager.restart()
                call.resolve(JSObject.fromJSONObject(status.toJson()))
            } catch (ex: ButlerProcessManager.ButlerException) {
                rejectButlerException(call, "butler.restart", ex)
            }
        }
    }

    @PluginMethod
    fun butlerStatus(call: PluginCall) {
        runInBackground(call, "butler.status") {
            call.resolve(JSObject.fromJSONObject(butlerManager.status().toJson()))
        }
    }

    @PluginMethod
    fun butlerHealthCheck(call: PluginCall) {
        val timeoutMs = call.getInt("timeoutMs")?.toLong() ?: 5_000L
        runInBackground(call, "butler.healthCheck") {
            try {
                val health = butlerManager.healthCheck(timeoutMs)
                val payload = JSObject().apply {
                    put("ok", health.ok)
                    put("latencyMs", health.latencyMs)
                    put("version", health.version ?: org.json.JSONObject.NULL)
                    put("versionString", health.versionString ?: org.json.JSONObject.NULL)
                    put("status", JSObject.fromJSONObject(health.status.toJson()))
                }
                call.resolve(payload)
            } catch (ex: ButlerProcessManager.ButlerException) {
                rejectButlerException(call, "butler.healthCheck", ex)
            }
        }
    }

    @PluginMethod
    fun butlerCancel(call: PluginCall) {
        val requestId = call.getString("requestId")?.trim().orEmpty()
        if (requestId.isEmpty()) {
            rejectTyped(
                call,
                CODE_IO_ERROR,
                "butler.cancel",
                "Missing requestId for butlerCancel."
            )
            return
        }
        val cancelled = butlerManager.cancelRequest(requestId)
        call.resolve(JSObject().put("cancelled", cancelled).put("requestId", requestId))
    }

    @PluginMethod
    fun butlerdCall(call: PluginCall) {
        val method = call.getString("method")?.trim().orEmpty()
        if (method.isEmpty()) {
            rejectTyped(
                call,
                CODE_IO_ERROR,
                "butlerd.unknown",
                "Missing RPC method name for butlerdCall."
            )
            return
        }
        val params = call.getObject("params") ?: JSObject()
        val requestId = call.getString("requestId")?.trim()?.takeIf { it.isNotEmpty() }
        val timeoutMs = call.getInt("timeoutMs")?.toLong()
            ?: ButlerProcessManager.DEFAULT_RPC_TIMEOUT_MS
        val capability = "butlerd.$method"

        runInBackground(call, capability) {
            try {
                val outcome = butlerManager.call(
                    method = method,
                    params = params,
                    clientRequestId = requestId,
                    timeoutMs = timeoutMs,
                )
                val payload = JSObject().apply {
                    put("id", outcome.id)
                    put("method", outcome.method)
                    put("elapsedMs", outcome.elapsedMs)
                    when (val raw = outcome.result) {
                        null -> put("result", org.json.JSONObject.NULL)
                        is org.json.JSONObject -> put("result", JSObject.fromJSONObject(raw))
                        else -> put("result", raw)
                    }
                }
                call.resolve(payload)
            } catch (ex: ButlerProcessManager.ButlerException) {
                rejectButlerException(call, capability, ex)
            }
        }
    }

    // -------------------------------------------------------------------------
    // DESKTOP / UNSUPPORTED PLATFORM CAPABILITIES
    // -------------------------------------------------------------------------

    @PluginMethod
    fun getPathForFile(call: PluginCall) {
        rejectTyped(
            call,
            CODE_UNSUPPORTED,
            "electron.getPathForFile",
            "Android WebView does not expose arbitrary filesystem paths for dropped files."
        )
    }

    @PluginMethod
    fun getGPUFeatureStatus(call: PluginCall) {
        rejectTyped(
            call,
            CODE_UNSUPPORTED,
            "electron.getGPUFeatureStatus",
            "Electron GPU feature probing is desktop-only and unavailable on Android."
        )
    }

    @PluginMethod
    fun legacyMarketPath(call: PluginCall) {
        rejectTyped(
            call,
            CODE_UNSUPPORTED,
            "paths.legacyMarketPath",
            "No desktop legacy market database exists on Android."
        )
    }
}
