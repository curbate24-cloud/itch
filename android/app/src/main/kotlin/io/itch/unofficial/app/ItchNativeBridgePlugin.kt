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
import io.itch.unofficial.app.browser.EmbeddedBrowserController
import io.itch.unofficial.app.browser.ItchBrowserActivity
import io.itch.unofficial.app.browser.ItchBrowserSecurity
import io.itch.unofficial.app.downloads.AndroidDownloadManager
import io.itch.unofficial.app.game.HtmlGameActivity
import io.itch.unofficial.app.game.HtmlGameSecurity
import io.itch.unofficial.app.oauth.ButlerOAuthRpcExchanger
import io.itch.unofficial.app.oauth.OAuthCallbackRouter
import io.itch.unofficial.app.oauth.OAuthConfigurationException
import io.itch.unofficial.app.oauth.OAuthErrorCode
import io.itch.unofficial.app.oauth.OAuthPhase
import io.itch.unofficial.app.oauth.OAuthRuntimeErrorCodes
import io.itch.unofficial.app.oauth.OAuthSessionException
import io.itch.unofficial.app.oauth.OAuthSessionManager
import io.itch.unofficial.app.oauth.OAuthStatusSnapshot
import io.itch.unofficial.app.oauth.OAuthStorageException
import io.itch.unofficial.app.oauth.RuntimeOAuthConfig
import io.itch.unofficial.app.oauth.SafeProfile
import java.io.File
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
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

    companion object {
        private const val CODE_NOT_IMPLEMENTED = "NOT_IMPLEMENTED"
        private const val CODE_UNSUPPORTED = "UNSUPPORTED_ON_PLATFORM"
        private const val CODE_BUTLER_UNAVAILABLE = "BUTLER_UNAVAILABLE"
        private const val CODE_INVALID_URL = "INVALID_URL"
        private const val CODE_NO_HANDLER = "NO_ACTIVITY_HANDLER"
        private const val CODE_IO_ERROR = "IO_ERROR"
        const val CODE_OPERATION_BUSY = "OPERATION_ALREADY_ACTIVE"
        const val CODE_INVALID_OPERATION_ID = "INVALID_OPERATION_ID"
        const val CODE_INVALID_ARGUMENT = "INVALID_ARGUMENT"

        private const val MAX_URL_LENGTH = 2048
        const val MAX_OPERATION_ID_LENGTH = 128
        const val MAX_BRIDGE_READ_BYTES = 4 * 1024 * 1024

        fun validateOperationId(rawId: String?): String? {
            if (rawId == null) return null
            if (rawId.any { it.code < 0x20 || it.code == 0x7F }) return null
            val trimmed = rawId.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_OPERATION_ID_LENGTH) return null
            return trimmed
        }

        fun validateBridgeMaxReadBytes(requested: Int?): Int? {
            val value = requested ?: SafFileOperations.DEFAULT_MAX_READ_BYTES
            return if (value in 1..MAX_BRIDGE_READ_BYTES) value else null
        }
    }

    /**
     * Tracks active cancellable SAF operations (readUtf8, copyFile) by caller-
     * supplied operationId. Non-cancellable operations (listFiles, createFile,
     * writeUtf8, deleteFile) do not register here.
     */
    class SafOperationRegistry {
        private val active = ConcurrentHashMap<String, AtomicBoolean>()

        fun register(operationId: String): AtomicBoolean? {
            val flag = AtomicBoolean(false)
            return if (active.putIfAbsent(operationId, flag) == null) flag else null
        }

        fun cancel(operationId: String): Boolean {
            val flag = active[operationId] ?: return false
            flag.set(true)
            return true
        }

        fun unregister(operationId: String, flag: AtomicBoolean) {
            active.remove(operationId, flag)
        }

        fun cancelAll() {
            for (flag in active.values) {
                flag.set(true)
            }
        }
    }

    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "itch-native-bridge").apply {
            isDaemon = true
        }
    }

    // Dedicated FIFO executor for OAuth recovery, start, status, and callback processing so
    // cold-start recovery always precedes queued callbacks and events stay strictly ordered.
    // Note: cancelOAuthLogin intentionally runs on `executor` so it can cancel an active RPC
    // blocking `oauthExecutor` without deadlocking.
    private val oauthExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "itch-oauth-serial").apply {
            isDaemon = true
        }
    }

    @Volatile
    private var destroyed = false

    private var butlerListenerToken: Int? = null
    private var downloadListener: AndroidDownloadManager.EventSink? = null
    private lateinit var sessionHost: AuthenticatedSessionHost
    private lateinit var butlerManager: ButlerProcessManager
    private lateinit var safManager: SafDirectoryManager
    private lateinit var safFileOps: SafFileOperations
    private lateinit var runtimeOAuthConfig: RuntimeOAuthConfig
    private lateinit var oauthCallbackRouter: OAuthCallbackRouter
    private lateinit var oauthExchanger: ButlerOAuthRpcExchanger
    private lateinit var oauthSessionManager: OAuthSessionManager
    private lateinit var downloadManager: AndroidDownloadManager
    private val safOperationRegistry = SafOperationRegistry()
    private val directoryPickerActive = AtomicBoolean(false)
    private val embeddedBrowsers = LinkedHashMap<String, EmbeddedBrowserController>(8, 0.75f, true)
    private var activeBrowserTabId: String? = null
    private val maxEmbeddedBrowsers = 8

    override fun load() {
        super.load()
        sessionHost = AuthenticatedSessionHost.getInstance(context.applicationContext)
        butlerManager = sessionHost.butlerManager
        safManager = sessionHost.safManager
        safFileOps = sessionHost.safFileOps
        runtimeOAuthConfig = sessionHost.runtimeOAuthConfig
        oauthCallbackRouter = sessionHost.oauthCallbackRouter
        oauthExchanger = sessionHost.oauthExchanger
        oauthSessionManager = sessionHost.oauthSessionManager
        downloadManager = sessionHost.downloadManager
        val listener = AndroidDownloadManager.EventSink { snapshot ->
            if (destroyed) return@EventSink
            notifyListeners("downloadProgress", JSObject.fromJSONObject(snapshot.toJson()))
        }
        downloadListener = listener
        sessionHost.addDownloadListener(listener)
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

        // Reconcile any persisted pending/interrupted OAuth session off the main thread.
        // Queued on oauthExecutor so it executes strictly before any cold-start callback intent.
        try {
            oauthExecutor.execute {
                if (destroyed) return@execute
                try {
                    val snapshot = oauthSessionManager.recoverIfNeeded()
                    if (snapshot.phase != OAuthPhase.IDLE) {
                        emitOAuthState(snapshot)
                    }
                } catch (_: Exception) {
                    // Fail closed without crashing startup; getOAuthStatus reports state safely.
                }
            }
        } catch (_: RejectedExecutionException) {
            // Ignore during teardown.
        }
    }

    /**
     * Single authoritative native entry point for OAuth redirect callbacks.
     *
     * Capacitor invokes this for both cold-start (via `BridgeActivity.load()`) and warm-start
     * (`singleTask`) `ACTION_VIEW` intents. Raw callback URIs, authorization codes, and `state`
     * values are consumed strictly inside Kotlin and are never forwarded to JavaScript.
     */
    override fun handleOnNewIntent(intent: Intent) {
        super.handleOnNewIntent(intent)
        if (!::oauthCallbackRouter.isInitialized || !::oauthSessionManager.isInitialized) {
            return
        }
        val decision = oauthCallbackRouter.evaluateIntent(
            action = intent.action,
            rawUri = intent.dataString,
            flags = intent.flags,
        )
        when (decision) {
            OAuthCallbackRouter.RouteDecision.Ignore -> return

            OAuthCallbackRouter.RouteDecision.Duplicate -> {
                clearOAuthIntentData(intent)
                return
            }

            is OAuthCallbackRouter.RouteDecision.Dispatch -> {
                clearOAuthIntentData(intent)
                if (destroyed) return
                try {
                    oauthExecutor.execute {
                        if (destroyed) return@execute
                        try {
                            val snapshot = oauthSessionManager.handleCallbackUri(decision.rawUri)
                            emitOAuthState(snapshot)
                        } catch (_: Exception) {
                            emitOAuthState(
                                OAuthStatusSnapshot(
                                    phase = OAuthPhase.FAILED,
                                    errorCode = OAuthErrorCode.INVALID_CALLBACK.wireCode,
                                    errorMessage = "Could not process sign-in callback.",
                                    retryAllowed = true,
                                )
                            )
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    // Ignore during teardown.
                }
            }
        }
    }

    private fun clearOAuthIntentData(intent: Intent) {
        try {
            intent.data = null
            intent.action = Intent.ACTION_MAIN
            intent.replaceExtras(android.os.Bundle())
        } catch (_: Exception) {
            // Best-effort clearing.
        }
        val currentActivity = activity ?: return
        try {
            currentActivity.intent = Intent(Intent.ACTION_MAIN)
        } catch (_: Exception) {
            // Best-effort clearing to prevent rotation/activity recreation replay.
        }
    }

    private fun serializeSafeProfile(profile: SafeProfile?): Any {
        if (profile == null) {
            return org.json.JSONObject.NULL
        }
        val user = JSObject().apply {
            put("id", profile.user.id)
            put("username", profile.user.username)
            put("displayName", profile.user.displayName)
            put("developer", profile.user.developer)
            put("pressUser", profile.user.pressUser)
            put("url", profile.user.url)
            put("coverUrl", profile.user.coverUrl)
            put("stillCoverUrl", profile.user.stillCoverUrl)
        }
        return JSObject().apply {
            put("id", profile.id)
            put("lastConnected", profile.lastConnected)
            put("user", user)
        }
    }

    private fun serializeOAuthStatus(snapshot: OAuthStatusSnapshot): JSObject {
        return JSObject().apply {
            put("phase", snapshot.phase.name)
            put("sessionId", snapshot.sessionId ?: org.json.JSONObject.NULL)
            put("expiresAtMs", snapshot.expiresAtMs ?: org.json.JSONObject.NULL)
            put("profile", serializeSafeProfile(snapshot.profile))
            put("errorCode", snapshot.errorCode ?: org.json.JSONObject.NULL)
            put("errorMessage", snapshot.errorMessage ?: org.json.JSONObject.NULL)
            put("retryAllowed", snapshot.retryAllowed)
            put("liveEnabled", ::runtimeOAuthConfig.isInitialized && runtimeOAuthConfig.liveEnabled)
        }
    }

    private fun emitOAuthState(snapshot: OAuthStatusSnapshot) {
        if (destroyed) return
        notifyListeners("oauthStateChanged", serializeOAuthStatus(snapshot))
    }

    override fun handleOnPause() {
        super.handleOnPause()
        activity?.runOnUiThread {
            for (controller in embeddedBrowsers.values) {
                controller.onPause()
            }
        }
    }

    override fun handleOnResume() {
        super.handleOnResume()
        activity?.runOnUiThread {
            val activeId = activeBrowserTabId ?: return@runOnUiThread
            embeddedBrowsers[activeId]?.onResume()
        }
    }

    override fun handleOnDestroy() {
        destroyed = true
        val browsersToDestroy = embeddedBrowsers.values.toList()
        embeddedBrowsers.clear()
        activeBrowserTabId = null
        if (browsersToDestroy.isNotEmpty()) {
            activity?.runOnUiThread {
                for (controller in browsersToDestroy) {
                    controller.destroy()
                }
            }
        }
        downloadListener?.let { listener ->
            if (::sessionHost.isInitialized) {
                sessionHost.removeDownloadListener(listener)
            }
        }
        downloadListener = null
        butlerListenerToken?.let { token ->
            if (::butlerManager.isInitialized) {
                butlerManager.removeListener(token)
            }
        }
        butlerListenerToken = null

        // Preserve the single shared Butler daemon, authenticated OAuth session snapshot,
        // and active downloads across Activity recreation (orientation/locale/config changes).
        // Stop and clean up only when the Activity is genuinely finishing.
        val changingConfig = activity?.isChangingConfigurations == true
        val finishing = activity?.isFinishing == true
        if (!changingConfig) {
            directoryPickerActive.set(false)
        }
        if (!changingConfig && finishing) {
            if (::downloadManager.isInitialized) {
                downloadManager.cancelAllForLogout()
            }
            if (::butlerManager.isInitialized) {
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
        }

        safOperationRegistry.cancelAll()
        oauthExecutor.shutdownNow()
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

    private fun runInBackground(
        call: PluginCall,
        capability: String,
        targetExecutor: ExecutorService = executor,
        onRejected: (() -> Unit)? = null,
        block: () -> Unit,
    ) {
        if (destroyed) {
            onRejected?.invoke()
            rejectTyped(
                call,
                CODE_IO_ERROR,
                capability,
                "Bridge plugin is shutting down."
            )
            return
        }
        try {
            targetExecutor.execute {
                if (destroyed) {
                    onRejected?.invoke()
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
            onRejected?.invoke()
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
            put("butlerCancelAll", "implemented")
            put("safDirectory", "implemented")
            put("safFileOperations", "implemented")
            put("androidDownloads", "implemented")
            put("htmlGameRunner", "implemented")
            put("inAppBrowser", "implemented")
            put("oauthLogin", "implemented")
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

    private fun normalizeBrowserTabId(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        return if (trimmed.isEmpty()) "default" else trimmed.take(128)
    }

    private fun getOrCreateEmbeddedBrowser(tabId: String): EmbeddedBrowserController? {
        val currentActivity = activity ?: return null
        if (currentActivity.isFinishing || currentActivity.isDestroyed) return null
        val existing = embeddedBrowsers[tabId]
        if (existing != null) return existing
        if (embeddedBrowsers.size >= maxEmbeddedBrowsers) {
            val evictKey = embeddedBrowsers.keys.firstOrNull { it != activeBrowserTabId && it != tabId }
            if (evictKey != null) {
                embeddedBrowsers.remove(evictKey)?.destroy()
            }
        }
        val created = EmbeddedBrowserController(tabId, currentActivity) { snapshot ->
            if (destroyed) return@EmbeddedBrowserController
            val payload = JSObject().apply {
                put("tabId", snapshot.tabId)
                put("url", snapshot.url)
                put("title", snapshot.title)
                put("loading", snapshot.loading)
                put("canGoBack", snapshot.canGoBack)
                put("canGoForward", snapshot.canGoForward)
                put("error", snapshot.error ?: org.json.JSONObject.NULL)
                put("gameId", snapshot.gameId ?: org.json.JSONObject.NULL)
                put("gameUrl", snapshot.gameUrl ?: org.json.JSONObject.NULL)
                put("visible", snapshot.visible)
            }
            notifyListeners("embeddedBrowserState", payload)
        }
        embeddedBrowsers[tabId] = created
        return created
    }

    @PluginMethod
    fun embeddedBrowserShow(call: PluginCall) {
        val tabId = normalizeBrowserTabId(call.getString("tabId"))
        val rawUrl = call.getString("url")?.trim()
        val x = call.getDouble("x") ?: 0.0
        val y = call.getDouble("y") ?: 0.0
        val width = call.getDouble("width") ?: 0.0
        val height = call.getDouble("height") ?: 0.0
        val scale = call.getDouble("scale") ?: 0.0
        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            rejectTyped(
                call,
                CODE_NO_HANDLER,
                "browser.embedded",
                "No active Android activity available for embedded browser."
            )
            return
        }
        if (!rawUrl.isNullOrBlank() && ItchBrowserSecurity.validateInitialUrl(rawUrl) == null) {
            rejectTyped(
                call,
                CODE_INVALID_URL,
                "browser.embedded",
                "Only https:// itch.io URLs may open in the embedded browser."
            )
            return
        }
        currentActivity.runOnUiThread {
            if (destroyed || currentActivity.isFinishing || currentActivity.isDestroyed) {
                rejectTyped(call, CODE_NO_HANDLER, "browser.embedded", "Activity is unavailable.")
                return@runOnUiThread
            }
            try {
                for ((id, other) in embeddedBrowsers) {
                    if (id != tabId && other.isCurrentlyVisible()) {
                        other.onPause()
                        other.hide()
                    }
                }
                val controller = getOrCreateEmbeddedBrowser(tabId)
                if (controller == null) {
                    rejectTyped(call, CODE_NO_HANDLER, "browser.embedded", "Activity is unavailable.")
                    return@runOnUiThread
                }
                activeBrowserTabId = tabId
                controller.show(rawUrl, x, y, width, height, scale)
                call.resolve(JSObject().put("visible", true))
            } catch (ex: IllegalArgumentException) {
                rejectTyped(call, CODE_INVALID_URL, "browser.embedded", ex.message ?: "Invalid URL.")
            } catch (ex: Exception) {
                rejectTyped(call, CODE_NO_HANDLER, "browser.embedded", ex.message ?: "Failed to show embedded browser.")
            }
        }
    }

    @PluginMethod
    fun embeddedBrowserUpdateBounds(call: PluginCall) {
        val tabId = normalizeBrowserTabId(call.getString("tabId"))
        val x = call.getDouble("x") ?: 0.0
        val y = call.getDouble("y") ?: 0.0
        val width = call.getDouble("width") ?: 0.0
        val height = call.getDouble("height") ?: 0.0
        val scale = call.getDouble("scale") ?: 0.0
        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            call.resolve(JSObject().put("updated", false))
            return
        }
        currentActivity.runOnUiThread {
            embeddedBrowsers[tabId]?.updateBounds(x, y, width, height, scale)
            call.resolve(JSObject().put("updated", true))
        }
    }

    @PluginMethod
    fun embeddedBrowserHide(call: PluginCall) {
        val rawTabId = call.getString("tabId")?.trim()
        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            call.resolve(JSObject().put("visible", false))
            return
        }
        currentActivity.runOnUiThread {
            if (rawTabId.isNullOrEmpty()) {
                for (controller in embeddedBrowsers.values) {
                    controller.onPause()
                    controller.hide()
                }
                activeBrowserTabId = null
            } else {
                val tabId = normalizeBrowserTabId(rawTabId)
                embeddedBrowsers[tabId]?.let {
                    it.onPause()
                    it.hide()
                }
                if (activeBrowserTabId == tabId) {
                    activeBrowserTabId = null
                }
            }
            call.resolve(JSObject().put("visible", false))
        }
    }

    @PluginMethod
    fun embeddedBrowserLoadUrl(call: PluginCall) {
        val tabId = normalizeBrowserTabId(call.getString("tabId"))
        val rawUrl = call.getString("url")?.trim()
        if (ItchBrowserSecurity.validateInitialUrl(rawUrl) == null) {
            rejectTyped(
                call,
                CODE_INVALID_URL,
                "browser.embedded",
                "Only https:// itch.io URLs may load in the embedded browser."
            )
            return
        }
        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            rejectTyped(call, CODE_NO_HANDLER, "browser.embedded", "Activity is unavailable.")
            return
        }
        currentActivity.runOnUiThread {
            val loaded = getOrCreateEmbeddedBrowser(tabId)?.loadUrl(rawUrl) == true
            if (loaded) {
                call.resolve(JSObject().put("loaded", true))
            } else {
                rejectTyped(call, CODE_INVALID_URL, "browser.embedded", "Invalid itch.io URL.")
            }
        }
    }

    @PluginMethod
    fun embeddedBrowserGoBack(call: PluginCall) {
        val tabId = normalizeBrowserTabId(call.getString("tabId"))
        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            call.resolve(JSObject().put("handled", false))
            return
        }
        currentActivity.runOnUiThread {
            val handled = embeddedBrowsers[tabId]?.goBack() == true
            call.resolve(JSObject().put("handled", handled))
        }
    }

    @PluginMethod
    fun embeddedBrowserGoForward(call: PluginCall) {
        val tabId = normalizeBrowserTabId(call.getString("tabId"))
        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            call.resolve(JSObject().put("handled", false))
            return
        }
        currentActivity.runOnUiThread {
            val handled = embeddedBrowsers[tabId]?.goForward() == true
            call.resolve(JSObject().put("handled", handled))
        }
    }

    @PluginMethod
    fun embeddedBrowserReload(call: PluginCall) {
        val tabId = normalizeBrowserTabId(call.getString("tabId"))
        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            call.resolve(JSObject().put("reloaded", false))
            return
        }
        currentActivity.runOnUiThread {
            embeddedBrowsers[tabId]?.reload()
            call.resolve(JSObject().put("reloaded", true))
        }
    }

    @PluginMethod
    fun embeddedBrowserStop(call: PluginCall) {
        val tabId = normalizeBrowserTabId(call.getString("tabId"))
        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            call.resolve(JSObject().put("stopped", false))
            return
        }
        currentActivity.runOnUiThread {
            embeddedBrowsers[tabId]?.stop()
            call.resolve(JSObject().put("stopped", true))
        }
    }

    @PluginMethod
    fun embeddedBrowserDestroy(call: PluginCall) {
        val rawTabId = call.getString("tabId")?.trim()
        val currentActivity = activity
        if (currentActivity == null) {
            if (rawTabId.isNullOrEmpty()) {
                embeddedBrowsers.clear()
                activeBrowserTabId = null
            } else {
                val tabId = normalizeBrowserTabId(rawTabId)
                embeddedBrowsers.remove(tabId)
                if (activeBrowserTabId == tabId) {
                    activeBrowserTabId = null
                }
            }
            call.resolve(JSObject().put("destroyed", true))
            return
        }
        currentActivity.runOnUiThread {
            if (rawTabId.isNullOrEmpty()) {
                val all = embeddedBrowsers.values.toList()
                embeddedBrowsers.clear()
                activeBrowserTabId = null
                for (controller in all) {
                    controller.destroy()
                }
            } else {
                val tabId = normalizeBrowserTabId(rawTabId)
                embeddedBrowsers.remove(tabId)?.destroy()
                if (activeBrowserTabId == tabId) {
                    activeBrowserTabId = null
                }
            }
            call.resolve(JSObject().put("destroyed", true))
        }
    }

    @PluginMethod
    fun openInAppBrowser(call: PluginCall) {
        val rawUrl = call.getString("url")?.trim()
        val validatedUrl = ItchBrowserSecurity.validateInitialUrl(rawUrl)
        if (validatedUrl == null) {
            rejectTyped(
                call,
                CODE_INVALID_URL,
                "browser.openInApp",
                "Only https:// itch.io URLs may open in the in-app browser."
            )
            return
        }

        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            rejectTyped(
                call,
                CODE_NO_HANDLER,
                "browser.openInApp",
                "No active Android activity available to open the in-app browser."
            )
            return
        }

        val intent = ItchBrowserActivity.createIntent(currentActivity, validatedUrl)
        currentActivity.runOnUiThread {
            if (destroyed || currentActivity.isFinishing || currentActivity.isDestroyed) {
                rejectTyped(
                    call,
                    CODE_NO_HANDLER,
                    "browser.openInApp",
                    "Activity is no longer available to open the in-app browser."
                )
                return@runOnUiThread
            }
            try {
                startActivityForResult(call, intent, "handleInAppBrowserResult")
            } catch (ex: ActivityNotFoundException) {
                rejectTyped(
                    call,
                    CODE_NO_HANDLER,
                    "browser.openInApp",
                    ex.message ?: "In-app browser activity is not available."
                )
            } catch (ex: SecurityException) {
                rejectTyped(
                    call,
                    CODE_NO_HANDLER,
                    "browser.openInApp",
                    ex.message ?: "Android denied opening the in-app browser."
                )
            } catch (ex: IllegalStateException) {
                rejectTyped(
                    call,
                    CODE_NO_HANDLER,
                    "browser.openInApp",
                    ex.message ?: "Unable to open the in-app browser in the current state."
                )
            }
        }
    }

    @ActivityCallback
    private fun handleInAppBrowserResult(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        val data = result.data
        val selectedGameUrl = if (result.resultCode == Activity.RESULT_OK) {
            data?.getStringExtra(ItchBrowserActivity.EXTRA_SELECTED_GAME_URL)
                ?.trim()
                ?.takeIf { ItchBrowserSecurity.extractGamePageInfo(it) != null }
        } else {
            null
        }
        val openInstallHint = if (selectedGameUrl != null) {
            data?.getBooleanExtra(ItchBrowserActivity.EXTRA_OPEN_INSTALL_HINT, false) ?: false
        } else {
            false
        }
        call.resolve(
            JSObject()
                .put("closed", true)
                .put("selectedGameUrl", selectedGameUrl ?: org.json.JSONObject.NULL)
                .put("openInstallHint", openInstallHint)
        )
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

    // -------------------------------------------------------------------------
    // PHASE 3F.1: NATIVE SAF FILE OPERATIONS (delegating to SafFileOperations)
    // -------------------------------------------------------------------------

    @PluginMethod
    fun listFiles(call: PluginCall) {
        val treeUri = call.getString("treeUri")
        runInBackground(call, "saf.listFiles") {
            val result = safFileOps.listFiles(treeUri)
            call.resolve(JSObject.fromJSONObject(result.toJson()))
        }
    }

    @PluginMethod
    fun createFile(call: PluginCall) {
        val treeUri = call.getString("treeUri")
        val name = call.getString("name")
        val mimeType = call.getString("mimeType")?.trim()?.takeIf { it.isNotEmpty() } ?: "text/plain"
        runInBackground(call, "saf.createFile") {
            val result = safFileOps.createFile(treeUri, name, mimeType)
            call.resolve(JSObject.fromJSONObject(result.toJson()))
        }
    }

    @PluginMethod
    fun writeUtf8(call: PluginCall) {
        val treeUri = call.getString("treeUri")
        val fileUri = call.getString("fileUri")
        val content = call.getString("content")
        if (content == null) {
            val result = SafFileOperations.WriteFileResult(
                ok = false,
                uri = fileUri?.trim().orEmpty(),
                errorCode = CODE_INVALID_ARGUMENT,
                errorMessage = "Missing required UTF-8 string argument 'content'."
            )
            call.resolve(JSObject.fromJSONObject(result.toJson()))
            return
        }
        runInBackground(call, "saf.writeUtf8") {
            val result = safFileOps.writeUtf8(treeUri, fileUri, content)
            call.resolve(JSObject.fromJSONObject(result.toJson()))
        }
    }

    @PluginMethod
    fun readUtf8(call: PluginCall) {
        val treeUri = call.getString("treeUri")
        val fileUri = call.getString("fileUri")
        val maxBytes = validateBridgeMaxReadBytes(call.getInt("maxBytes"))
        if (maxBytes == null) {
            val result = SafFileOperations.ReadFileResult(
                ok = false,
                uri = fileUri?.trim().orEmpty(),
                errorCode = CODE_INVALID_ARGUMENT,
                errorMessage = "maxBytes must be between 1 and $MAX_BRIDGE_READ_BYTES."
            )
            call.resolve(JSObject.fromJSONObject(result.toJson()))
            return
        }

        val rawOpId = call.getString("operationId")
        val operationId = if (rawOpId != null) {
            validateOperationId(rawOpId) ?: run {
                val result = SafFileOperations.ReadFileResult(
                    ok = false,
                    uri = fileUri?.trim().orEmpty(),
                    errorCode = CODE_INVALID_OPERATION_ID,
                    errorMessage = "Invalid operationId: must be non-empty, <= $MAX_OPERATION_ID_LENGTH chars, with no control characters."
                )
                call.resolve(JSObject.fromJSONObject(result.toJson()))
                return
            }
        } else {
            null
        }

        val cancelFlag = if (operationId != null) {
            safOperationRegistry.register(operationId) ?: run {
                val result = SafFileOperations.ReadFileResult(
                    ok = false,
                    uri = fileUri?.trim().orEmpty(),
                    errorCode = CODE_OPERATION_BUSY,
                    errorMessage = "A SAF operation with this operationId is already active."
                )
                call.resolve(JSObject.fromJSONObject(result.toJson()))
                return
            }
        } else {
            null
        }

        val unregisterIfNeeded: () -> Unit = {
            if (operationId != null && cancelFlag != null) {
                safOperationRegistry.unregister(operationId, cancelFlag)
            }
        }
        runInBackground(call, "saf.readUtf8", onRejected = unregisterIfNeeded) {
            try {
                val result = safFileOps.readUtf8(
                    rawTreeUri = treeUri,
                    rawFileUri = fileUri,
                    maxBytes = maxBytes,
                    isCancelled = { destroyed || cancelFlag?.get() == true },
                )
                call.resolve(JSObject.fromJSONObject(result.toJson()))
            } finally {
                unregisterIfNeeded()
            }
        }
    }

    @PluginMethod
    fun copyFile(call: PluginCall) {
        val treeUri = call.getString("treeUri")
        val sourceFileUri = call.getString("sourceFileUri")
        val destinationName = call.getString("destinationName")
        val mimeType = call.getString("mimeType")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "application/octet-stream"
        val bufferSize = call.getInt("bufferSize") ?: SafFileOperations.DEFAULT_COPY_BUFFER_BYTES
        val expectedSha256 = call.getString("expectedSha256")?.trim()?.takeIf { it.isNotEmpty() }

        val rawOpId = call.getString("operationId")
        val operationId = if (rawOpId != null) {
            validateOperationId(rawOpId) ?: run {
                val result = SafFileOperations.CopyFileResult(
                    ok = false,
                    status = SafFileOperations.STATUS_ERROR,
                    sourceUri = sourceFileUri?.trim().orEmpty(),
                    errorCode = CODE_INVALID_OPERATION_ID,
                    errorMessage = "Invalid operationId: must be non-empty, <= $MAX_OPERATION_ID_LENGTH chars, with no control characters."
                )
                call.resolve(JSObject.fromJSONObject(result.toJson()))
                return
            }
        } else {
            null
        }

        val cancelFlag = if (operationId != null) {
            safOperationRegistry.register(operationId) ?: run {
                val result = SafFileOperations.CopyFileResult(
                    ok = false,
                    status = SafFileOperations.STATUS_ERROR,
                    sourceUri = sourceFileUri?.trim().orEmpty(),
                    errorCode = CODE_OPERATION_BUSY,
                    errorMessage = "A SAF operation with this operationId is already active."
                )
                call.resolve(JSObject.fromJSONObject(result.toJson()))
                return
            }
        } else {
            null
        }

        val unregisterIfNeeded: () -> Unit = {
            if (operationId != null && cancelFlag != null) {
                safOperationRegistry.unregister(operationId, cancelFlag)
            }
        }
        runInBackground(call, "saf.copyFile", onRejected = unregisterIfNeeded) {
            try {
                val result = safFileOps.copyFile(
                    rawTreeUri = treeUri,
                    rawSourceFileUri = sourceFileUri,
                    rawDestinationName = destinationName,
                    mimeType = mimeType,
                    bufferSize = bufferSize,
                    expectedSha256 = expectedSha256,
                    isCancelled = { destroyed || cancelFlag?.get() == true },
                )
                call.resolve(JSObject.fromJSONObject(result.toJson()))
            } finally {
                unregisterIfNeeded()
            }
        }
    }

    @PluginMethod
    fun deleteFile(call: PluginCall) {
        val treeUri = call.getString("treeUri")
        val fileUri = call.getString("fileUri")
        runInBackground(call, "saf.deleteFile") {
            val result = safFileOps.deleteFile(treeUri, fileUri)
            call.resolve(JSObject.fromJSONObject(result.toJson()))
        }
    }

    @PluginMethod
    fun cancelSafOperation(call: PluginCall) {
        val operationId = validateOperationId(call.getString("operationId"))
        if (operationId == null) {
            rejectTyped(
                call,
                CODE_INVALID_OPERATION_ID,
                "saf.cancelOperation",
                "Missing or invalid operationId for cancelSafOperation."
            )
            return
        }
        val cancelled = safOperationRegistry.cancel(operationId)
        call.resolve(JSObject().put("cancelled", cancelled).put("operationId", operationId))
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
    fun butlerCancelAll(call: PluginCall) {
        val reason = call.getString("reason")?.trim()?.takeIf { it.isNotEmpty() } ?: "Cancelled by caller"
        val cancelledCount = butlerManager.cancelAllRequests(reason)
        call.resolve(JSObject().put("cancelledCount", cancelledCount))
    }

    // -------------------------------------------------------------------------
    // PHASE 3H: ANDROID TWO-STAGE DOWNLOAD FOUNDATION (POSIX staging -> SAF)
    // -------------------------------------------------------------------------

    @PluginMethod
    fun downloadExportToSaf(call: PluginCall) {
        val downloadId = call.getString("downloadId").orEmpty()
        val stagedRelativePath = call.getString("stagedRelativePath").orEmpty()
        val treeUri = call.getString("treeUri").orEmpty()
        val destinationName = call.getString("destinationName").orEmpty()
        val mimeType = call.getString("mimeType")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "application/octet-stream"
        val expectedSha256 = call.getString("expectedSha256")?.trim()?.takeIf { it.isNotEmpty() }
        val deleteStagedOnSuccess = call.getBoolean("deleteStagedOnSuccess") ?: false
        val sourceKind = call.getString("sourceKind")?.trim()?.takeIf { it.isNotEmpty() }
            ?: AndroidDownloadManager.SOURCE_STAGING

        runInBackground(call, "downloads.exportToSaf") {
            val snapshot = downloadManager.exportStagedFileToSaf(
                AndroidDownloadManager.ExportRequest(
                    downloadId = downloadId,
                    stagedRelativePath = stagedRelativePath,
                    treeUri = treeUri,
                    destinationName = destinationName,
                    mimeType = mimeType,
                    expectedSha256 = expectedSha256,
                    deleteStagedOnSuccess = deleteStagedOnSuccess,
                    sourceKind = sourceKind,
                )
            )
            call.resolve(JSObject.fromJSONObject(snapshot.toJson()))
        }
    }

    @PluginMethod
    fun downloadExportDirectoryToSaf(call: PluginCall) {
        val downloadId = call.getString("downloadId").orEmpty()
        val sourceSubdir = call.getString("sourceSubdir").orEmpty()
        val treeUri = call.getString("treeUri").orEmpty()
        val folderName = call.getString("folderName").orEmpty()
        val duplicatePolicy = call.getString("duplicatePolicy")?.trim()?.takeIf { it.isNotEmpty() }
            ?: AndroidDownloadManager.DUPLICATE_POLICY_SKIP
        val sourceKind = call.getString("sourceKind")?.trim()?.takeIf { it.isNotEmpty() }
            ?: AndroidDownloadManager.SOURCE_INSTALLS

        runInBackground(call, "downloads.exportDirectoryToSaf") {
            val snapshot = downloadManager.exportDirectoryToSaf(
                AndroidDownloadManager.DirectoryExportRequest(
                    downloadId = downloadId,
                    sourceSubdir = sourceSubdir,
                    treeUri = treeUri,
                    folderName = folderName,
                    duplicatePolicy = duplicatePolicy,
                    sourceKind = sourceKind,
                )
            )
            call.resolve(JSObject.fromJSONObject(snapshot.toJson()))
        }
    }

    @PluginMethod
    fun downloadListInstalledFiles(call: PluginCall) {
        val relativeSubdir = call.getString("relativeSubdir")?.trim().orEmpty()
        runInBackground(call, "downloads.listInstalledFiles") {
            try {
                val files = downloadManager.listInstalledFilesJson(relativeSubdir)
                call.resolve(JSObject().put("ok", true).put("files", files))
            } catch (ex: IllegalArgumentException) {
                call.resolve(
                    JSObject()
                        .put("ok", false)
                        .put("files", org.json.JSONArray())
                        .put("errorCode", AndroidDownloadManager.CODE_INVALID_PATH)
                        .put("errorMessage", ex.message ?: "Invalid installed files subdirectory.")
                )
            }
        }
    }

    @PluginMethod
    fun downloadCancel(call: PluginCall) {
        val downloadId = call.getString("downloadId").orEmpty()
        val cancelled = downloadManager.cancelDownload(downloadId)
        call.resolve(JSObject().put("cancelled", cancelled).put("downloadId", downloadId))
    }

    @PluginMethod
    fun downloadList(call: PluginCall) {
        runInBackground(call, "downloads.list") {
            call.resolve(JSObject().put("downloads", downloadManager.listDownloadsJson()))
        }
    }

    @PluginMethod
    fun downloadClearFinished(call: PluginCall) {
        val removed = downloadManager.clearFinished()
        call.resolve(JSObject().put("removedCount", removed))
    }

    @PluginMethod
    fun downloadStorageInfo(call: PluginCall) {
        runInBackground(call, "downloads.storageInfo") {
            call.resolve(JSObject.fromJSONObject(downloadManager.getStorageInfo().toJson()))
        }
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
        val requestedTimeoutMs: Long? = call.getDouble("timeoutMs")?.toLong()
            ?: call.getInt("timeoutMs")?.toLong()
        val capability = "butlerd.$method"

        runInBackground(call, capability) {
            try {
                val outcome = butlerManager.call(
                    method = method,
                    params = params,
                    clientRequestId = requestId,
                    timeoutMs = requestedTimeoutMs,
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

    @PluginMethod
    fun safListExportedFiles(call: PluginCall) {
        val treeUri = call.getString("treeUri")?.trim().orEmpty()
        val folderName = call.getString("folderName")?.trim().orEmpty()
        runInBackground(call, "saf.listExportedFiles") {
            val res = safFileOps.listExportedFiles(treeUri, folderName)
            val filesArr = org.json.JSONArray()
            for (item in res.files) {
                val obj = org.json.JSONObject()
                obj.put("relativePath", item.relativePath)
                obj.put("sizeBytes", item.sizeBytes)
                obj.put("mimeType", item.mimeType ?: org.json.JSONObject.NULL)
                filesArr.put(obj)
            }
            val payload = JSObject()
                .put("ok", res.ok)
                .put("files", filesArr)
                .put("totalSizeBytes", res.totalSizeBytes)
                .put("errorCode", res.errorCode ?: org.json.JSONObject.NULL)
                .put("errorMessage", res.errorMessage ?: org.json.JSONObject.NULL)
            call.resolve(payload)
        }
    }

    @PluginMethod
    fun safDeleteExportedDirectory(call: PluginCall) {
        val treeUri = call.getString("treeUri")?.trim().orEmpty()
        val folderName = call.getString("folderName")?.trim().orEmpty()
        runInBackground(call, "saf.deleteExportedDirectory") {
            val res = safFileOps.deleteExportedDirectory(treeUri, folderName)
            val payload = JSObject()
                .put("ok", res.ok)
                .put("deleted", res.deleted)
                .put("errorCode", res.errorCode ?: org.json.JSONObject.NULL)
                .put("errorMessage", res.errorMessage ?: org.json.JSONObject.NULL)
            call.resolve(payload)
        }
    }

    @PluginMethod
    fun launchHtmlGame(call: PluginCall) {
        val title = call.getString("title")?.trim().takeIf { !it.isNullOrEmpty() } ?: "HTML5 Game"
        val relativeSubdir = call.getString("relativeSubdir")?.trim().orEmpty()
        val safTreeUri = call.getString("safTreeUri")?.trim().orEmpty()
        val safFolderName = call.getString("safFolderName")?.trim().orEmpty()
        val entryPath = call.getString("entryPath")?.trim().orEmpty()
        val gameId = call.getDouble("gameId")?.toLong() ?: call.getInt("gameId")?.toLong() ?: 0L

        val currentActivity = activity
        if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
            rejectTyped(
                call,
                CODE_NO_HANDLER,
                "htmlGame.launch",
                "No active Android activity available to launch HTML5 game."
            )
            return
        }

        val useSaf = safTreeUri.isNotEmpty() && safFolderName.isNotEmpty()
        if (useSaf) {
            if (!HtmlGameSecurity.isHtmlEntryPath(entryPath)) {
                rejectTyped(
                    call,
                    CODE_INVALID_ARGUMENT,
                    "htmlGame.launch",
                    "No valid HTML entry file found for this exported game."
                )
                return
            }
            val launchIntent = HtmlGameActivity.createSafIntent(
                context = currentActivity,
                title = title,
                safTreeUri = safTreeUri,
                safFolderName = safFolderName,
                entryPath = entryPath,
                gameId = gameId,
            )
            currentActivity.runOnUiThread {
                try {
                    currentActivity.startActivity(launchIntent)
                    call.resolve(
                        JSObject()
                            .put("launched", true)
                            .put("entryPath", entryPath)
                            .put("source", "saf")
                    )
                } catch (ex: Exception) {
                    rejectTyped(
                        call,
                        CODE_NO_HANDLER,
                        "htmlGame.launch",
                        ex.message ?: "Failed to launch exported HTML5 game viewer."
                    )
                }
            }
            return
        }

        val installsRoot = AndroidDownloadManager.installsDir(context.applicationContext)
        val resolvedRoot = HtmlGameSecurity.resolveGameInstallRoot(installsRoot, relativeSubdir)
        if (resolvedRoot == null) {
            rejectTyped(
                call,
                CODE_INVALID_ARGUMENT,
                "htmlGame.launch",
                "Invalid or missing installed game folder."
            )
            return
        }
        val resolvedEntry = HtmlGameSecurity.resolveEntryFile(resolvedRoot, entryPath)
        if (resolvedEntry == null) {
            rejectTyped(
                call,
                CODE_INVALID_ARGUMENT,
                "htmlGame.launch",
                "No valid HTML entry file found for this installed game."
            )
            return
        }

        val launchIntent = HtmlGameActivity.createIntent(
            context = currentActivity,
            title = title,
            relativeSubdir = relativeSubdir,
            entryPath = entryPath,
            gameId = gameId,
        )
        currentActivity.runOnUiThread {
            try {
                currentActivity.startActivity(launchIntent)
                call.resolve(
                    JSObject()
                        .put("launched", true)
                        .put("entryPath", entryPath)
                        .put("source", "internal")
                )
            } catch (ex: Exception) {
                rejectTyped(
                    call,
                    CODE_NO_HANDLER,
                    "htmlGame.launch",
                    ex.message ?: "Failed to launch HTML5 game viewer."
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // PHASE 3G.2: NATIVE OAUTH PKCE BRIDGE (zero secrets exposed to JS)
    //
    // Intentionally omits any JS `submitOAuthCallback({ uri })` method so raw
    // callback URIs carrying authorization codes and `state` never enter JS.
    // Callbacks enter exclusively via `handleOnNewIntent(intent)`.
    // -------------------------------------------------------------------------

    @PluginMethod
    fun startOAuthLogin(call: PluginCall) {
        if (!runtimeOAuthConfig.liveEnabled) {
            rejectTyped(
                call,
                OAuthRuntimeErrorCodes.LIVE_DISABLED,
                "oauth.startLogin",
                "Live itch.io sign-in is disabled pending client ID and redirect URI confirmation."
            )
            return
        }

        val forceReplace = call.getBoolean("forceReplace") ?: false
        runInBackground(call, "oauth.startLogin", targetExecutor = oauthExecutor) {
            val startResult = try {
                oauthSessionManager.startSession(forceReplace = forceReplace)
            } catch (ex: OAuthSessionException) {
                rejectTyped(
                    call,
                    ex.errorCode.wireCode,
                    "oauth.startLogin",
                    ex.message ?: "Cannot start a new sign-in session."
                )
                return@runInBackground
            } catch (ex: OAuthConfigurationException) {
                rejectTyped(
                    call,
                    OAuthErrorCode.INVALID_CONFIG.wireCode,
                    "oauth.startLogin",
                    ex.message ?: "OAuth configuration is invalid."
                )
                return@runInBackground
            } catch (_: OAuthStorageException) {
                rejectTyped(
                    call,
                    OAuthErrorCode.STORAGE_ERROR.wireCode,
                    "oauth.startLogin",
                    "Unable to securely persist sign-in session."
                )
                return@runInBackground
            }

            val currentActivity = activity
            if (currentActivity == null || currentActivity.isFinishing || currentActivity.isDestroyed) {
                val failed = oauthSessionManager.markBrowserLaunchFailed(startResult.sessionId)
                emitOAuthState(failed)
                rejectTyped(
                    call,
                    OAuthErrorCode.BROWSER_LAUNCH_FAILED.wireCode,
                    "oauth.startLogin",
                    "No active Android activity available to open browser for sign-in."
                )
                return@runInBackground
            }

            val authUri = Uri.parse(startResult.authorizationUrl)
            currentActivity.runOnUiThread {
                if (destroyed || currentActivity.isFinishing || currentActivity.isDestroyed) {
                    val failed = oauthSessionManager.markBrowserLaunchFailed(startResult.sessionId)
                    emitOAuthState(failed)
                    rejectTyped(
                        call,
                        OAuthErrorCode.BROWSER_LAUNCH_FAILED.wireCode,
                        "oauth.startLogin",
                        "Activity is no longer available to open browser for sign-in."
                    )
                    return@runOnUiThread
                }
                try {
                    val intent = Intent(Intent.ACTION_VIEW, authUri).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    currentActivity.startActivity(intent)
                    emitOAuthState(
                        OAuthStatusSnapshot(
                            phase = OAuthPhase.PENDING,
                            sessionId = startResult.sessionId,
                            expiresAtMs = startResult.expiresAtMs,
                            retryAllowed = true,
                        )
                    )
                    // Return strictly secret-free session metadata (never authorizationUrl/state/verifier).
                    call.resolve(
                        JSObject()
                            .put("phase", OAuthPhase.PENDING.name)
                            .put("sessionId", startResult.sessionId)
                            .put("expiresAtMs", startResult.expiresAtMs)
                            .put("liveEnabled", true)
                    )
                } catch (_: ActivityNotFoundException) {
                    val failed = oauthSessionManager.markBrowserLaunchFailed(startResult.sessionId)
                    emitOAuthState(failed)
                    rejectTyped(
                        call,
                        OAuthErrorCode.BROWSER_LAUNCH_FAILED.wireCode,
                        "oauth.startLogin",
                        "No browser application is installed to complete sign-in."
                    )
                } catch (_: SecurityException) {
                    val failed = oauthSessionManager.markBrowserLaunchFailed(startResult.sessionId)
                    emitOAuthState(failed)
                    rejectTyped(
                        call,
                        OAuthErrorCode.BROWSER_LAUNCH_FAILED.wireCode,
                        "oauth.startLogin",
                        "Android denied launching the browser for sign-in."
                    )
                }
            }
        }
    }

    @PluginMethod
    fun cancelOAuthLogin(call: PluginCall) {
        val sessionId = call.getString("sessionId")?.trim()?.takeIf { it.isNotEmpty() }
        runInBackground(call, "oauth.cancelLogin") {
            oauthExchanger.cancelActiveExchange()
            val snapshot = oauthSessionManager.cancelSession(sessionId)
            emitOAuthState(snapshot)
            call.resolve(serializeOAuthStatus(snapshot))
        }
    }

    @PluginMethod
    fun resetOAuthSession(call: PluginCall) {
        runInBackground(call, "oauth.resetSession") {
            val snapshot = sessionHost.performLogout()
            emitOAuthState(snapshot)
            val payload = serializeOAuthStatus(snapshot)
            payload.put("authEpoch", sessionHost.currentAuthEpoch())
            call.resolve(payload)
        }
    }

    @PluginMethod
    fun getOAuthStatus(call: PluginCall) {
        runInBackground(call, "oauth.getStatus", targetExecutor = oauthExecutor) {
            val snapshot = oauthSessionManager.getStatus()
            call.resolve(serializeOAuthStatus(snapshot))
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
