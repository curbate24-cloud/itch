package io.itch.unofficial.app.game

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import io.itch.unofficial.app.SafFileOperations
import io.itch.unofficial.app.downloads.AndroidDownloadManager
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * Isolated full-screen Android Activity for playing installed HTML5 browser games.
 *
 * Security design:
 * - Completely separate Activity and WebView from Capacitor's `MainActivity`.
 * - Zero `@JavascriptInterface` / Capacitor bridges exposed to game scripts.
 * - `allowFileAccess = false`, `allowContentAccess = false`,
 *   `allowFileAccessFromFileURLs = false`, `allowUniversalAccessFromFileURLs = false`,
 *   and `MIXED_CONTENT_NEVER_ALLOW`.
 * - Serves ONLY canonical files strictly inside the game's verified subfolder of
 *   `filesDir/butler/installs/` via virtual origin `https://game.itch-local/`.
 * - External `http://`/`https://` links open outside in the user's browser.
 */
class HtmlGameActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TITLE = "io.itch.unofficial.app.game.EXTRA_TITLE"
        const val EXTRA_RELATIVE_SUBDIR = "io.itch.unofficial.app.game.EXTRA_RELATIVE_SUBDIR"
        const val EXTRA_ENTRY_PATH = "io.itch.unofficial.app.game.EXTRA_ENTRY_PATH"
        const val EXTRA_GAME_ID = "io.itch.unofficial.app.game.EXTRA_GAME_ID"
        const val EXTRA_SAF_TREE_URI = "io.itch.unofficial.app.game.EXTRA_SAF_TREE_URI"
        const val EXTRA_SAF_FOLDER_NAME = "io.itch.unofficial.app.game.EXTRA_SAF_FOLDER_NAME"

        fun createIntent(
            context: Context,
            title: String,
            relativeSubdir: String,
            entryPath: String,
            gameId: Long = 0L,
        ): Intent {
            return Intent(context, HtmlGameActivity::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_RELATIVE_SUBDIR, relativeSubdir)
                putExtra(EXTRA_ENTRY_PATH, entryPath)
                putExtra(EXTRA_GAME_ID, gameId)
            }
        }

        fun createSafIntent(
            context: Context,
            title: String,
            safTreeUri: String,
            safFolderName: String,
            entryPath: String,
            gameId: Long = 0L,
        ): Intent {
            return Intent(context, HtmlGameActivity::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_SAF_TREE_URI, safTreeUri)
                putExtra(EXTRA_SAF_FOLDER_NAME, safFolderName)
                putExtra(EXTRA_ENTRY_PATH, entryPath)
                putExtra(EXTRA_GAME_ID, gameId)
            }
        }

        internal fun applyHardenedSettings(settings: WebSettings) {
            @SuppressLint("SetJavaScriptEnabled")
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(true)
            settings.setGeolocationEnabled(false)
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
        }
    }

    internal var webView: WebView? = null
        private set
    private var gameRootDir: File? = null
    private var entryUrl: String? = null
    private var fullscreenContainer: FrameLayout? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var loadingBar: ProgressBar? = null
    private var errorPanel: LinearLayout? = null
    private var errorText: TextView? = null
    private var topBar: LinearLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val gameTitle = intent.getStringExtra(EXTRA_TITLE)?.trim().takeIf { !it.isNullOrEmpty() }
            ?: "HTML5 Game"
        val relativeSubdir = intent.getStringExtra(EXTRA_RELATIVE_SUBDIR)?.trim()
        val entryPath = intent.getStringExtra(EXTRA_ENTRY_PATH)?.trim()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#111111"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val bar = buildTopBar(gameTitle)
        topBar = bar
        contentColumn.addView(bar)

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(3)
            )
        }
        loadingBar = progress
        contentColumn.addView(progress)

        val webContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val errPanel = buildErrorPanel()
        errorPanel = errPanel

        val wv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#111111"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        applyHardenedSettings(wv.settings)
        webView = wv

        webContainer.addView(wv)
        webContainer.addView(errPanel)
        contentColumn.addView(webContainer)

        val fsContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        fullscreenContainer = fsContainer

        root.addView(contentColumn)
        root.addView(fsContainer)
        setContentView(root)

        val safTreeUri = intent.getStringExtra(EXTRA_SAF_TREE_URI)?.trim()
        val safFolderName = intent.getStringExtra(EXTRA_SAF_FOLDER_NAME)?.trim()

        if (!safTreeUri.isNullOrEmpty() && !safFolderName.isNullOrEmpty()) {
            if (entryPath.isNullOrEmpty() || !HtmlGameSecurity.isHtmlEntryPath(entryPath)) {
                showError("Could not safely locate the HTML5 entry file in the exported SAF folder.")
                setupBackHandler()
                return
            }
            val safOps = SafFileOperations(applicationContext)
            val probe = safOps.openExportedAssetStream(safTreeUri, safFolderName, entryPath)
            if (!probe.ok || probe.inputStream == null) {
                showError(probe.errorMessage ?: "Exported SAF game folder is missing or access was revoked.")
                setupBackHandler()
                return
            }
            try {
                probe.inputStream.close()
            } catch (_: Exception) {
                // Ignore close error on probe.
            }
            entryUrl = HtmlGameSecurity.buildEntryUrl(entryPath)
            configureWebViewForSaf(wv, safOps, safTreeUri, safFolderName)
            setupBackHandler()
            loadGame()
            return
        }

        val installsRoot = AndroidDownloadManager.installsDir(applicationContext)
        val resolvedRoot = HtmlGameSecurity.resolveGameInstallRoot(installsRoot, relativeSubdir)
        val resolvedEntry = if (resolvedRoot != null) {
            HtmlGameSecurity.resolveEntryFile(resolvedRoot, entryPath)
        } else {
            null
        }

        if (resolvedRoot == null || resolvedEntry == null || entryPath == null) {
            showError("Could not safely locate the HTML5 entry file for this game.")
            setupBackHandler()
            return
        }

        gameRootDir = resolvedRoot
        entryUrl = HtmlGameSecurity.buildEntryUrl(entryPath)
        configureWebView(wv, resolvedRoot)
        setupBackHandler()
        loadGame()
    }

    private fun buildTopBar(title: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#1a1a1a"))
            setPadding(dpToPx(12), dpToPx(6), dpToPx(8), dpToPx(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(48)
            )

            val titleView = TextView(this@HtmlGameActivity).apply {
                text = title
                setTextColor(Color.parseColor("#f4f4f4"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }
            addView(titleView)

            val retryBtn = Button(this@HtmlGameActivity).apply {
                text = "Reload"
                setTextColor(Color.parseColor("#e0e0e0"))
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { loadGame() }
            }
            addView(retryBtn)

            val closeBtn = Button(this@HtmlGameActivity).apply {
                text = "Close"
                setTextColor(Color.parseColor("#fa5c5c"))
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener { finish() }
            }
            addView(closeBtn)
        }
    }

    private fun buildErrorPanel(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#141414"))
            setPadding(dpToPx(24), dpToPx(24), dpToPx(24), dpToPx(24))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )

            val heading = TextView(this@HtmlGameActivity).apply {
                text = "Unable to launch game"
                setTextColor(Color.parseColor("#f4f4f4"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                gravity = Gravity.CENTER
            }
            addView(heading)

            val msg = TextView(this@HtmlGameActivity).apply {
                text = ""
                setTextColor(Color.parseColor("#c0c0c0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                setPadding(0, dpToPx(12), 0, dpToPx(20))
            }
            errorText = msg
            addView(msg)

            val btnRow = LinearLayout(this@HtmlGameActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }

            val retryBtn = Button(this@HtmlGameActivity).apply {
                text = "Retry"
                setOnClickListener { loadGame() }
            }
            btnRow.addView(retryBtn)

            val closeBtn = Button(this@HtmlGameActivity).apply {
                text = "Close"
                setOnClickListener { finish() }
            }
            btnRow.addView(closeBtn)

            addView(btnRow)
        }
    }

    private fun configureWebView(wv: WebView, rootDir: File) {
        configureWebViewWithResolver(wv) { url ->
            val asset = HtmlGameSecurity.resolveRequestAsset(rootDir, url) ?: return@configureWebViewWithResolver null
            ResolvedAsset(
                mimeType = asset.mimeType,
                contentEncoding = asset.contentEncoding,
                stream = FileInputStream(asset.file),
            )
        }
    }

    private fun configureWebViewForSaf(
        wv: WebView,
        safOps: SafFileOperations,
        safTreeUri: String,
        safFolderName: String,
    ) {
        configureWebViewWithResolver(wv) { url ->
            val req = HtmlGameSecurity.resolveSafAssetRequest(url) ?: return@configureWebViewWithResolver null
            val res = safOps.openExportedAssetStream(safTreeUri, safFolderName, req.relativePath)
            if (!res.ok || res.inputStream == null) {
                return@configureWebViewWithResolver null
            }
            ResolvedAsset(
                mimeType = req.mimeType,
                contentEncoding = req.contentEncoding,
                stream = res.inputStream,
            )
        }
    }

    private data class ResolvedAsset(
        val mimeType: String,
        val contentEncoding: String?,
        val stream: InputStream,
    )

    private fun configureWebViewWithResolver(
        wv: WebView,
        resolveAsset: (url: String) -> ResolvedAsset?,
    ) {
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                // Only intercept requests targeting the local game virtual origin.
                if (!url.startsWith(HtmlGameSecurity.VIRTUAL_ORIGIN, ignoreCase = true)) {
                    return null
                }
                return try {
                    val asset = resolveAsset(url)
                        ?: return WebResourceResponse(
                            "text/plain",
                            "UTF-8",
                            404,
                            "Not Found",
                            mapOf("X-Content-Type-Options" to "nosniff"),
                            ByteArrayInputStream("Asset not found".toByteArray(Charsets.UTF_8))
                        )
                    val headers = mutableMapOf(
                        "Cache-Control" to "no-store",
                        "X-Content-Type-Options" to "nosniff",
                    )
                    if (asset.contentEncoding != null) {
                        headers["Content-Encoding"] = asset.contentEncoding
                    }
                    WebResourceResponse(
                        asset.mimeType,
                        if (asset.mimeType.startsWith("text/") ||
                            asset.mimeType == "application/javascript" ||
                            asset.mimeType == "application/json"
                        ) {
                            "UTF-8"
                        } else {
                            null
                        },
                        200,
                        "OK",
                        headers,
                        asset.stream
                    )
                } catch (_: Exception) {
                    WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        500,
                        "Internal Error",
                        mapOf("X-Content-Type-Options" to "nosniff"),
                        ByteArrayInputStream("Failed reading asset".toByteArray(Charsets.UTF_8))
                    )
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val rawUrl = request?.url?.toString()
                return when (val decision = HtmlGameSecurity.decideNavigation(rawUrl)) {
                    HtmlGameSecurity.NavigationDecision.AllowLocal -> false
                    is HtmlGameSecurity.NavigationDecision.OpenExternal -> {
                        openExternalUrl(decision.url)
                        true
                    }
                    is HtmlGameSecurity.NavigationDecision.Block -> true
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    val desc = error?.description?.toString() ?: "Failed to load game page."
                    showError(desc)
                }
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                loadingBar?.let { bar ->
                    if (newProgress >= 100) {
                        bar.visibility = View.GONE
                    } else {
                        bar.visibility = View.VISIBLE
                        bar.progress = newProgress
                    }
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                topBar?.visibility = View.GONE
                fullscreenContainer?.apply {
                    removeAllViews()
                    addView(
                        view,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    )
                    visibility = View.VISIBLE
                }
            }

            override fun onHideCustomView() {
                exitCustomFullscreen()
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                if (!isUserGesture) return false
                val hitTest = view?.hitTestResult
                val url = hitTest?.extra
                val decision = HtmlGameSecurity.decideNavigation(url)
                if (decision is HtmlGameSecurity.NavigationDecision.OpenExternal) {
                    openExternalUrl(decision.url)
                }
                return false
            }
        }
    }

    private fun loadGame() {
        val url = entryUrl ?: return
        val wv = webView ?: return
        errorPanel?.visibility = View.GONE
        loadingBar?.visibility = View.VISIBLE
        loadingBar?.progress = 0
        wv.visibility = View.VISIBLE
        wv.loadUrl(url)
    }

    private fun showError(message: String) {
        loadingBar?.visibility = View.GONE
        webView?.visibility = View.GONE
        errorText?.text = message
        errorPanel?.visibility = View.VISIBLE
    }

    private fun exitCustomFullscreen(): Boolean {
        if (customView == null) return false
        fullscreenContainer?.apply {
            removeAllViews()
            visibility = View.GONE
        }
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        topBar?.visibility = View.VISIBLE
        return true
    }

    private fun openExternalUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // Ignore when no browser is available.
        } catch (_: SecurityException) {
            // Ignore when blocked by OS policy.
        }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (exitCustomFullscreen()) {
                    return
                }
                val wv = webView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                    return
                }
                finish()
            }
        })
    }

    override fun onPause() {
        webView?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView?.onResume()
    }

    override fun onDestroy() {
        exitCustomFullscreen()
        webView?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.webChromeClient = null
            wv.loadUrl("about:blank")
            wv.destroy()
        }
        webView = null
        super.onDestroy()
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()
    }
}
