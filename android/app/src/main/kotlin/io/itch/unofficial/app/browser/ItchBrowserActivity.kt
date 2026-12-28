package io.itch.unofficial.app.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Isolated, non-exported native Android in-app browser for `itch.io` and
 * individual game pages (`*.itch.io`).
 *
 * Security invariants:
 * - ZERO `@JavascriptInterface` objects attached.
 * - ZERO Capacitor plugin bridges exposed to web content.
 * - Strict top-level URL & scheme allowlisting via [ItchBrowserSecurity].
 * - `file://`, `content://`, `javascript:`, `data:`, `intent:`, and `itch://`
 *   links are blocked inside the WebView (malicious pages cannot trigger OAuth
 *   callbacks or read app-private storage).
 * - External third-party `https://` links open outside the app in the system browser.
 * - Individual itch.io game pages surface an "Open / Install in App" action that
 *   returns only the validated canonical URL to `MainActivity`.
 */
class ItchBrowserActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_INITIAL_URL = "io.itch.unofficial.browser.INITIAL_URL"
        const val EXTRA_SELECTED_GAME_URL = "io.itch.unofficial.browser.SELECTED_GAME_URL"
        const val EXTRA_OPEN_INSTALL_HINT = "io.itch.unofficial.browser.OPEN_INSTALL_HINT"

        private val BG_COLOR = Color.parseColor("#141414")
        private val BAR_COLOR = Color.parseColor("#1E1E1E")
        private val SURFACE_COLOR = Color.parseColor("#262626")
        private val ACCENT_COLOR = Color.parseColor("#FA5C5C")
        private val TEXT_PRIMARY = Color.parseColor("#F4F4F4")
        private val TEXT_SECONDARY = Color.parseColor("#B8B8B8")
        private val BORDER_COLOR = Color.parseColor("#333333")

        fun createIntent(context: Context, url: String): Intent =
            Intent(context, ItchBrowserActivity::class.java).apply {
                putExtra(EXTRA_INITIAL_URL, url)
            }

        /**
         * Shared hardening helper so instrumentation tests can verify exact
         * WebSettings applied to the browser WebView.
         */
        @SuppressLint("SetJavaScriptEnabled")
        internal fun applyHardenedWebSettings(settings: WebSettings) {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            settings.saveFormData = false
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
        }
    }

    private var webView: WebView? = null
    private lateinit var backBtn: TextView
    private lateinit var forwardBtn: TextView
    private lateinit var reloadBtn: TextView
    private lateinit var urlLabel: TextView
    private lateinit var externalBtn: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var errorOverlay: LinearLayout
    private lateinit var errorTitle: TextView
    private lateinit var errorDetail: TextView
    private lateinit var gameBanner: LinearLayout
    private lateinit var gameBannerLabel: TextView
    private lateinit var openInAppBtn: Button

    private var currentUrl: String = ItchBrowserSecurity.DEFAULT_HOME_URL
    private var currentGamePage: ItchBrowserSecurity.GamePageInfo? = null
    private var isLoadingPage: Boolean = false
    private var bannerDismissedForUrl: String? = null
    private var webViewDestroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val requestedUrl = intent?.getStringExtra(EXTRA_INITIAL_URL)
        val initialUrl = ItchBrowserSecurity.validateInitialUrl(requestedUrl)
        if (initialUrl == null) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        currentUrl = initialUrl

        configureSystemBars()
        val root = buildContentView()
        setContentView(root)
        applySystemInsets(root)

        val wv = createIsolatedWebView()
        webView = wv
        val container = root.findViewWithTag<FrameLayout>("webview_container")
        container.addView(
            wv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        )

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val activeWv = webView
                if (activeWv != null && !webViewDestroyed && activeWv.canGoBack()) {
                    activeWv.goBack()
                } else {
                    finish()
                }
            }
        })

        updateToolbarState(currentUrl)
        loadSafeUrl(initialUrl)
    }

    private fun configureSystemBars() {
        val win = window ?: return
        win.decorView.setBackgroundColor(BG_COLOR)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            win.statusBarColor = BAR_COLOR
            @Suppress("DEPRECATION")
            win.navigationBarColor = BG_COLOR
        }
        WindowInsetsControllerCompat(win, win.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun applySystemInsets(root: View) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()

    private fun makeIconButton(label: String, desc: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            contentDescription = desc
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            minWidth = dp(44)
            minHeight = dp(44)
            setPadding(dp(8), 0, dp(8), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun buildContentView(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG_COLOR)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // Top navigation bar
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(BAR_COLOR)
            minimumHeight = dp(52)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        backBtn = makeIconButton("‹", "Back") {
            webView?.takeIf { !webViewDestroyed && it.canGoBack() }?.goBack()
        }
        forwardBtn = makeIconButton("›", "Forward") {
            webView?.takeIf { !webViewDestroyed && it.canGoForward() }?.goForward()
        }
        reloadBtn = makeIconButton("↻", "Reload") {
            val wv = webView ?: return@makeIconButton
            if (webViewDestroyed) return@makeIconButton
            if (isLoadingPage) {
                wv.stopLoading()
            } else {
                hideError()
                wv.reload()
            }
        }

        urlLabel = TextView(this).apply {
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(BG_COLOR)
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), BORDER_COLOR)
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(4), 0, dp(4), 0)
            }
        }

        externalBtn = makeIconButton("↗", "Open in external browser") {
            openExternally(currentUrl)
        }
        val closeBtn = makeIconButton("×", "Close browser") {
            finish()
        }

        toolbar.addView(backBtn)
        toolbar.addView(forwardBtn)
        toolbar.addView(reloadBtn)
        toolbar.addView(urlLabel)
        toolbar.addView(externalBtn)
        toolbar.addView(closeBtn)
        root.addView(toolbar)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            progressDrawable?.setTint(ACCENT_COLOR)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }
        root.addView(progressBar)

        // Frame container holding WebView + network error overlay
        val frame = FrameLayout(this).apply {
            tag = "webview_container"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        errorOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(BG_COLOR)
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        errorTitle = TextView(this).apply {
            text = "Could not load page"
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        errorDetail = TextView(this).apply {
            text = "Check your internet connection and try again."
            setTextColor(TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(16))
        }
        val retryBtn = Button(this).apply {
            text = "Retry"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(ACCENT_COLOR)
                cornerRadius = dp(4).toFloat()
            }
            setPadding(dp(20), dp(10), dp(20), dp(10))
            setOnClickListener {
                hideError()
                loadSafeUrl(currentUrl)
            }
        }
        errorOverlay.addView(errorTitle)
        errorOverlay.addView(errorDetail)
        errorOverlay.addView(retryBtn)
        frame.addView(errorOverlay)
        root.addView(frame)

        // Bottom contextual banner when viewing an itch.io game page
        gameBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SURFACE_COLOR)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        gameBannerLabel = TextView(this).apply {
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        }
        openInAppBtn = Button(this).apply {
            text = "Open in App"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(40)
            background = GradientDrawable().apply {
                setColor(ACCENT_COLOR)
                cornerRadius = dp(4).toFloat()
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                val info = currentGamePage ?: return@setOnClickListener
                returnSelectedGame(info.canonicalUrl, openInstallHint = false)
            }
        }
        val dismissBannerBtn = makeIconButton("×", "Hide game bar") {
            bannerDismissedForUrl = currentGamePage?.canonicalUrl
            gameBanner.visibility = View.GONE
        }
        gameBanner.addView(gameBannerLabel)
        gameBanner.addView(openInAppBtn)
        gameBanner.addView(dismissBannerBtn)
        root.addView(gameBanner)

        return root
    }

    private fun createIsolatedWebView(): WebView {
        return WebView(this).apply {
            setBackgroundColor(BG_COLOR)
            applyHardenedWebSettings(settings)
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)

            setDownloadListener { downloadUrl, _, _, _, _ ->
                // Keep installs inside the authenticated native Butler download flow.
                val info = currentGamePage
                if (info != null) {
                    returnSelectedGame(info.canonicalUrl, openInstallHint = true)
                } else {
                    when (val decision = ItchBrowserSecurity.classifyNavigation(downloadUrl)) {
                        is ItchBrowserSecurity.NavigationDecision.OpenExternal -> openExternally(decision.normalizedUrl)
                        is ItchBrowserSecurity.NavigationDecision.LoadInBrowser -> openExternally(decision.normalizedUrl)
                        is ItchBrowserSecurity.NavigationDecision.Block -> Unit
                    }
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (webViewDestroyed) return
                    if (newProgress in 1..99) {
                        progressBar.visibility = View.VISIBLE
                        progressBar.progress = newProgress
                    } else {
                        progressBar.visibility = View.GONE
                    }
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val raw = request?.url?.toString() ?: return true
                    // Never allow iframe subresources to hijack top-level navigation with bad schemes.
                    return when (val decision = ItchBrowserSecurity.classifyNavigation(raw)) {
                        is ItchBrowserSecurity.NavigationDecision.LoadInBrowser -> {
                            if (decision.normalizedUrl != raw) {
                                view?.loadUrl(decision.normalizedUrl)
                                true
                            } else {
                                false
                            }
                        }
                        is ItchBrowserSecurity.NavigationDecision.OpenExternal -> {
                            if (request.isForMainFrame) {
                                openExternally(decision.normalizedUrl)
                            }
                            true
                        }
                        is ItchBrowserSecurity.NavigationDecision.Block -> true
                    }
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (webViewDestroyed) return
                    isLoadingPage = true
                    reloadBtn.text = "×"
                    reloadBtn.contentDescription = "Stop loading"
                    if (!url.isNullOrBlank()) {
                        currentUrl = url
                        updateToolbarState(url)
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (webViewDestroyed) return
                    isLoadingPage = false
                    reloadBtn.text = "↻"
                    reloadBtn.contentDescription = "Reload"
                    progressBar.visibility = View.GONE
                    if (!url.isNullOrBlank()) {
                        currentUrl = url
                        updateToolbarState(url)
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    if (webViewDestroyed || request?.isForMainFrame != true) return
                    isLoadingPage = false
                    reloadBtn.text = "↻"
                    progressBar.visibility = View.GONE
                    val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        error?.description?.toString().orEmpty()
                    } else {
                        "Network error"
                    }
                    showError(
                        title = "Unable to load itch.io page",
                        detail = if (desc.isNotBlank()) desc else "Check your network connection and retry.",
                    )
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?,
                ): Boolean {
                    showError(
                        title = "Browser process stopped",
                        detail = "Tap Retry to reload this page safely.",
                    )
                    destroyWebViewSafely()
                    return true
                }
            }
        }
    }

    private fun loadSafeUrl(rawUrl: String) {
        val decision = ItchBrowserSecurity.classifyNavigation(rawUrl)
        if (decision is ItchBrowserSecurity.NavigationDecision.LoadInBrowser) {
            currentUrl = decision.normalizedUrl
            hideError()
            updateToolbarState(decision.normalizedUrl)
            webView?.takeIf { !webViewDestroyed }?.loadUrl(decision.normalizedUrl)
        } else {
            showError("Unsupported URL", "Only itch.io web pages can open in the in-app browser.")
        }
    }

    private fun updateToolbarState(url: String) {
        urlLabel.text = ItchBrowserSecurity.formatDisplayUrl(url)
        val wv = webView
        val canBack = wv != null && !webViewDestroyed && wv.canGoBack()
        val canForward = wv != null && !webViewDestroyed && wv.canGoForward()
        backBtn.alpha = if (canBack) 1f else 0.32f
        backBtn.isEnabled = canBack
        forwardBtn.alpha = if (canForward) 1f else 0.32f
        forwardBtn.isEnabled = canForward

        val gameInfo = ItchBrowserSecurity.extractGamePageInfo(url)
        currentGamePage = gameInfo
        if (gameInfo != null && bannerDismissedForUrl != gameInfo.canonicalUrl) {
            gameBannerLabel.text = "Game page detected: ${gameInfo.creator} / ${gameInfo.slug}"
            gameBanner.visibility = View.VISIBLE
        } else if (gameInfo == null) {
            gameBanner.visibility = View.GONE
        }
    }

    private fun showError(title: String, detail: String) {
        errorTitle.text = title
        errorDetail.text = detail
        errorOverlay.visibility = View.VISIBLE
    }

    private fun hideError() {
        errorOverlay.visibility = View.GONE
    }

    private fun returnSelectedGame(canonicalUrl: String, openInstallHint: Boolean) {
        val data = Intent().apply {
            putExtra(EXTRA_SELECTED_GAME_URL, canonicalUrl)
            putExtra(EXTRA_OPEN_INSTALL_HINT, openInstallHint)
        }
        setResult(Activity.RESULT_OK, data)
        finish()
    }

    private fun openExternally(rawUrl: String) {
        val uri = try {
            Uri.parse(rawUrl)
        } catch (_: Exception) {
            return
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") return
        try {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // No external browser available; stay cleanly in app.
        } catch (_: SecurityException) {
            // Denied by system policy.
        }
    }

    private fun destroyWebViewSafely() {
        if (webViewDestroyed) return
        webViewDestroyed = true
        val wv = webView
        webView = null
        if (wv != null) {
            try {
                wv.stopLoading()
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            } catch (_: Exception) {
                // Best-effort cleanup.
            }
        }
    }

    override fun onPause() {
        webView?.takeIf { !webViewDestroyed }?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView?.takeIf { !webViewDestroyed }?.onResume()
    }

    override fun onDestroy() {
        destroyWebViewSafely()
        super.onDestroy()
    }
}
