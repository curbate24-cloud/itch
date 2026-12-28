package io.itch.unofficial.app.browser

import android.webkit.WebSettings
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ItchBrowserActivityTest {

    @Test
    fun hardenedWebSettings_disableFileContentWindowsAndMixedContent() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val webView = WebView(context)
            try {
                ItchBrowserActivity.applyHardenedWebSettings(webView.settings)
                val s = webView.settings
                assertTrue(s.javaScriptEnabled)
                assertTrue(s.domStorageEnabled)
                assertFalse(s.databaseEnabled)
                assertFalse(s.allowFileAccess)
                assertFalse(s.allowContentAccess)
                @Suppress("DEPRECATION")
                assertFalse(s.allowFileAccessFromFileURLs)
                @Suppress("DEPRECATION")
                assertFalse(s.allowUniversalAccessFromFileURLs)
                @Suppress("DEPRECATION")
                assertFalse(s.saveFormData)
                assertFalse(s.supportMultipleWindows())
                assertFalse(s.javaScriptCanOpenWindowsAutomatically)
                assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, s.mixedContentMode)
            } finally {
                webView.destroy()
            }
        }
    }

    @Test
    fun browserSecurity_blocksOAuthCallbackAndLocalSchemes() {
        assertTrue(
            ItchBrowserSecurity.classifyNavigation("itch://oauth-callback?code=abc&state=123")
                is ItchBrowserSecurity.NavigationDecision.Block
        )
        assertTrue(
            ItchBrowserSecurity.classifyNavigation("file:///etc/hosts")
                is ItchBrowserSecurity.NavigationDecision.Block
        )
        assertTrue(
            ItchBrowserSecurity.classifyNavigation("content://com.android.externalstorage.documents/tree/primary%3AGames")
                is ItchBrowserSecurity.NavigationDecision.Block
        )
        assertTrue(
            ItchBrowserSecurity.classifyNavigation("https://itch.io/")
                is ItchBrowserSecurity.NavigationDecision.LoadInBrowser
        )
    }
}
