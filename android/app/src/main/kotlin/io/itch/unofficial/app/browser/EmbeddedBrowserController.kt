package io.itch.unofficial.app.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Isolated native Android `WebView` mounted inside the main Activity's content
 * frame so itch.io browsing and game pages stay inside the original desktop
 * `BrowserPage` layout (sidebar, topbar, URL bar, and bottom game action bar).
 *
 * Security invariants:
 * - Zero `@JavascriptInterface` objects and zero Capacitor bridge exposure.
 * - `allowFileAccess = false`, `allowContentAccess = false`,
 *   `MIXED_CONTENT_NEVER_ALLOW`, no popup windows, strict TLS error rejection.
 * - All top-level navigations pass through [ItchBrowserSecurity.classifyNavigation].
 * - Game detection uses a read-only DOM query returning only `<meta name="itch:path">`
 *   validated strictly against `^games/(\d+)$`.
 */
class EmbeddedBrowserController(
    val tabId: String,
    private val activity: Activity,
    private val onStateChanged: (StateSnapshot) -> Unit,
) {
    data class StateSnapshot(
        val tabId: String,
        val url: String,
        val title: String,
        val loading: Boolean,
        val canGoBack: Boolean,
        val canGoForward: Boolean,
        val error: String?,
        val gameId: Long?,
        val gameUrl: String?,
        val visible: Boolean,
    )

    private var container: FrameLayout? = null
    private var webView: WebView? = null
    private var errorOverlay: LinearLayout? = null
    private var errorTextView: TextView? = null

    private var isVisible = false
    private var isLoading = false
    private var currentUrl = ItchBrowserSecurity.DEFAULT_HOME_URL
    private var currentTitle = ""
    private var lastError: String? = null
    private var detectedGameId: Long? = null
    private var detectedGameUrl: String? = null
    private var lastBoundsCss: DoubleArray? = null
    private var lastScale: Double = 0.0

    fun isCurrentlyVisible(): Boolean = isVisible && container?.visibility == View.VISIBLE

    fun canNavigateBack(): Boolean = isCurrentlyVisible() && (webView?.canGoBack() == true)

    fun show(
        rawUrl: String?,
        xCss: Double,
        yCss: Double,
        widthCss: Double,
        heightCss: Double,
        scale: Double,
    ) {
        val targetUrl = if (rawUrl.isNullOrBlank()) {
            null
        } else {
            ItchBrowserSecurity.validateInitialUrl(rawUrl)
                ?: throw IllegalArgumentException("Only https:// itch.io URLs are allowed in the embedded browser.")
        }

        ensureCreated()
        lastBoundsCss = doubleArrayOf(xCss, yCss, widthCss, heightCss)
        lastScale = scale
        applyBounds(xCss, yCss, widthCss, heightCss, scale)
        isVisible = true
        container?.visibility = View.VISIBLE
        container?.isClickable = true
        container?.isFocusable = true
        container?.bringToFront()

        val wv = webView ?: return
        wv.onResume()
        val needsLoad = targetUrl != null && (
            !urlsEquivalent(wv.url, targetUrl) ||
                (isLoading && !urlsEquivalent(currentUrl, targetUrl))
            )
        if (needsLoad) {
            loadNormalizedUrl(targetUrl!!)
        } else if (wv.url.isNullOrBlank()) {
            loadNormalizedUrl(currentUrl)
        } else {
            emitState()
        }
    }

    fun updateBounds(
        xCss: Double,
        yCss: Double,
        widthCss: Double,
        heightCss: Double,
        scale: Double,
    ) {
        lastBoundsCss = doubleArrayOf(xCss, yCss, widthCss, heightCss)
        lastScale = scale
        if (container == null) {
            return
        }
        applyBounds(xCss, yCss, widthCss, heightCss, scale)
    }

    fun hide() {
        isVisible = false
        container?.apply {
            clearFocus()
            isClickable = false
            isFocusable = false
            visibility = View.GONE
        }
        webView?.clearFocus()
        flushCookies()
        emitState()
    }

    fun loadUrl(rawUrl: String?): Boolean {
        val normalized = ItchBrowserSecurity.validateInitialUrl(rawUrl) ?: return false
        ensureCreated()
        loadNormalizedUrl(normalized)
        return true
    }

    fun goBack(): Boolean {
        val wv = webView ?: return false
        if (!wv.canGoBack()) return false
        hideError()
        wv.goBack()
        return true
    }

    fun goForward(): Boolean {
        val wv = webView ?: return false
        if (!wv.canGoForward()) return false
        hideError()
        wv.goForward()
        return true
    }

    fun reload() {
        val wv = webView ?: return
        hideError()
        if (wv.url.isNullOrBlank()) {
            loadNormalizedUrl(currentUrl)
        } else {
            wv.reload()
        }
    }

    fun stop() {
        webView?.stopLoading()
        isLoading = false
        emitState()
    }

    fun onPause() {
        flushCookies()
        try {
            webView?.onPause()
        } catch (_: Throwable) {
            // Ignore lifecycle races during teardown.
        }
    }

    fun onResume() {
        if (!isVisible) return
        try {
            webView?.onResume()
        } catch (_: Throwable) {
            // Ignore lifecycle races during teardown.
        }
    }

    fun destroy() {
        isVisible = false
        isLoading = false
        val root = container?.parent as? ViewGroup
        val wv = webView
        webView = null
        errorOverlay = null
        errorTextView = null
        if (container != null) {
            root?.removeView(container)
            container = null
        }
        if (wv != null) {
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                wv.removeAllViews()
                wv.destroy()
            } catch (_: Throwable) {
                // Best-effort cleanup.
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureCreated() {
        if (container != null && webView != null) {
            return
        }
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return

        val wrapper = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#141414"))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
        }

        val wv = WebView(activity).apply {
            setBackgroundColor(Color.parseColor("#141414"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(true)
                mediaPlaybackRequiresUserGesture = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
                cacheMode = WebSettings.LOAD_DEFAULT
            }

            try {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(this, true)
            } catch (_: Throwable) {
                // Non-fatal if CookieManager is unavailable.
            }

            webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView?, title: String?) {
                    val clean = title?.trim().orEmpty()
                    if (clean.isNotEmpty() && clean != "about:blank") {
                        currentTitle = clean
                        emitState()
                    }
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?,
                ): Boolean {
                    // Safely route popup/target=_blank auth or itch.io links into the
                    // same isolated WebView (or open external URLs outside the app).
                    if (!isUserGesture && !isDialog) {
                        return false
                    }
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val temp = WebView(activity).apply {
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.javaScriptEnabled = false
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                popupView: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                val target = request?.url?.toString()
                                routePopupUrl(target)
                                destroyPopup(popupView)
                                return true
                            }

                            @Suppress("OVERRIDE_DEPRECATION")
                            override fun shouldOverrideUrlLoading(
                                popupView: WebView?,
                                url: String?,
                            ): Boolean {
                                routePopupUrl(url)
                                destroyPopup(popupView)
                                return true
                            }
                        }
                    }
                    transport.webView = temp
                    resultMsg.sendToTarget()
                    return true
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val urlStr = request?.url?.toString() ?: return true
                    val isMainFrame = request.isForMainFrame
                    return handleNavigation(urlStr, isMainFrame)
                }

                @Suppress("OVERRIDE_DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    return handleNavigation(url, true)
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    isLoading = true
                    if (!url.isNullOrBlank() && url != "about:blank") {
                        currentUrl = url
                        // Clear previous game metadata when moving to a different URL.
                        val gameInfo = ItchBrowserSecurity.extractGamePageInfo(url)
                        if (gameInfo == null) {
                            detectedGameId = null
                            detectedGameUrl = null
                        } else if (detectedGameUrl != gameInfo.canonicalUrl) {
                            detectedGameId = null
                            detectedGameUrl = gameInfo.canonicalUrl
                        }
                    }
                    hideError()
                    emitState()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    isLoading = false
                    flushCookies()
                    if (!url.isNullOrBlank() && url != "about:blank") {
                        currentUrl = url
                        val gameInfo = ItchBrowserSecurity.extractGamePageInfo(url)
                        detectedGameUrl = gameInfo?.canonicalUrl
                        probeItchGameMeta(view, gameInfo?.canonicalUrl)
                    }
                    emitState()
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        isLoading = false
                        val desc = error?.description?.toString()?.takeIf { it.isNotBlank() }
                            ?: "Could not load page."
                        showError(desc)
                    }
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?,
                ) {
                    handler?.cancel()
                    isLoading = false
                    showError("Secure connection could not be verified.")
                }
            }
        }

        val errPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#181818"))
            setPadding(48, 48, 48, 48)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        val errMsg = TextView(activity).apply {
            setTextColor(Color.parseColor("#f0f0f0"))
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 24)
        }

        val retryBtn = Button(activity).apply {
            text = "Retry"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#fa5c5c"))
            setOnClickListener { reload() }
        }

        errPanel.addView(errMsg)
        errPanel.addView(retryBtn)

        wrapper.addView(wv)
        wrapper.addView(errPanel)
        root.addView(wrapper)

        container = wrapper
        webView = wv
        errorOverlay = errPanel
        errorTextView = errMsg
    }

    private fun handleNavigation(rawUrl: String?, isMainFrame: Boolean): Boolean {
        return when (val decision = ItchBrowserSecurity.classifyNavigation(rawUrl)) {
            is ItchBrowserSecurity.NavigationDecision.LoadInBrowser -> false
            is ItchBrowserSecurity.NavigationDecision.OpenExternal -> {
                if (isMainFrame) {
                    openExternally(decision.normalizedUrl)
                }
                true
            }
            is ItchBrowserSecurity.NavigationDecision.Block -> true
        }
    }

    private fun routePopupUrl(rawUrl: String?) {
        when (val decision = ItchBrowserSecurity.classifyNavigation(rawUrl)) {
            is ItchBrowserSecurity.NavigationDecision.LoadInBrowser -> {
                loadNormalizedUrl(decision.normalizedUrl)
            }
            is ItchBrowserSecurity.NavigationDecision.OpenExternal -> {
                openExternally(decision.normalizedUrl)
            }
            is ItchBrowserSecurity.NavigationDecision.Block -> {
                // Ignore blocked popup targets.
            }
        }
    }

    private fun destroyPopup(popupView: WebView?) {
        if (popupView == null) return
        try {
            popupView.stopLoading()
            popupView.removeAllViews()
            popupView.destroy()
        } catch (_: Throwable) {
            // Best-effort cleanup.
        }
    }

    private fun flushCookies() {
        try {
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {
            // Non-fatal if CookieManager is unavailable.
        }
    }

    private fun openExternally(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // No external browser available.
        } catch (_: SecurityException) {
            // Android rejected external launch.
        }
    }

    private fun loadNormalizedUrl(normalized: String) {
        hideError()
        currentUrl = normalized
        isLoading = true
        val gameInfo = ItchBrowserSecurity.extractGamePageInfo(normalized)
        detectedGameId = null
        detectedGameUrl = gameInfo?.canonicalUrl
        webView?.loadUrl(normalized)
        emitState()
    }

    private fun probeItchGameMeta(view: WebView?, canonicalGameUrl: String?) {
        if (view == null) return
        val expectedUrl = currentUrl
        val js = "(function(){ var m = document.querySelector('meta[name=\"itch:path\"]'); return m ? m.getAttribute('content') : ''; })()"
        try {
            view.evaluateJavascript(js) { raw ->
                if (!urlsEquivalent(currentUrl, expectedUrl)) {
                    return@evaluateJavascript
                }
                val gameId = ItchBrowserSecurity.extractGameIdFromMeta(raw)
                if (gameId != detectedGameId || (gameId != null && detectedGameUrl != canonicalGameUrl)) {
                    detectedGameId = gameId
                    if (gameId != null) {
                        detectedGameUrl = canonicalGameUrl ?: currentUrl
                    }
                    emitState()
                }
            }
        } catch (_: Throwable) {
            // Ignore read-only meta probe failures.
        }
    }

    private fun applyBounds(
        xCss: Double,
        yCss: Double,
        widthCss: Double,
        heightCss: Double,
        scale: Double,
    ) {
        val wrapper = container ?: return
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val effectiveScale = if (scale.isFinite() && scale > 0.0) {
            scale
        } else {
            activity.resources.displayMetrics.density.toDouble()
        }
        val bounds = ItchBrowserSecurity.sanitizeViewportBounds(
            xCss = xCss,
            yCss = yCss,
            widthCss = widthCss,
            heightCss = heightCss,
            scale = effectiveScale,
            containerWidth = root.width,
            containerHeight = root.height,
        )
        if (bounds == null) {
            wrapper.visibility = View.GONE
            return
        }
        val lp = (wrapper.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(bounds.width, bounds.height)
        lp.width = bounds.width
        lp.height = bounds.height
        lp.leftMargin = bounds.left
        lp.topMargin = bounds.top
        lp.gravity = Gravity.TOP or Gravity.START
        wrapper.layoutParams = lp
        if (isVisible) {
            wrapper.visibility = View.VISIBLE
        }
    }

    private fun showError(message: String) {
        lastError = message
        errorTextView?.text = message
        errorOverlay?.visibility = View.VISIBLE
        emitState()
    }

    private fun hideError() {
        lastError = null
        errorOverlay?.visibility = View.GONE
    }

    private fun emitState() {
        val wv = webView
        onStateChanged(
            StateSnapshot(
                tabId = tabId,
                url = currentUrl,
                title = currentTitle,
                loading = isLoading,
                canGoBack = wv?.canGoBack() == true,
                canGoForward = wv?.canGoForward() == true,
                error = lastError,
                gameId = detectedGameId,
                gameUrl = detectedGameUrl,
                visible = isCurrentlyVisible(),
            )
        )
    }

    private fun urlsEquivalent(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        return a.trim().trimEnd('/') == b.trim().trimEnd('/')
    }
}
