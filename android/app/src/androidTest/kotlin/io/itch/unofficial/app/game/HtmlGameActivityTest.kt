package io.itch.unofficial.app.game

import android.webkit.WebSettings
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.itch.unofficial.app.downloads.AndroidDownloadManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class HtmlGameActivityTest {

    @Test
    fun webViewSettings_areHardenedAndIsolated() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val installsRoot = AndroidDownloadManager.installsDir(context)
        val subdir = "android-test-html-${System.currentTimeMillis()}"
        val gameDir = File(installsRoot, subdir).apply { mkdirs() }
        File(gameDir, "index.html").writeText("<!doctype html><html><body>ok</body></html>")

        try {
            val intent = HtmlGameActivity.createIntent(
                context = context,
                title = "Security Test Game",
                relativeSubdir = subdir,
                entryPath = "index.html",
                gameId = 999L,
            )
            ActivityScenario.launch<HtmlGameActivity>(intent).use { scenario ->
                scenario.onActivity { activity ->
                    val wv: WebView? = activity.webView
                    assertNotNull(wv)
                    val s = wv!!.settings
                    assertTrue(s.javaScriptEnabled)
                    assertFalse(s.allowFileAccess)
                    assertFalse(s.allowContentAccess)
                    @Suppress("DEPRECATION")
                    assertFalse(s.allowFileAccessFromFileURLs)
                    @Suppress("DEPRECATION")
                    assertFalse(s.allowUniversalAccessFromFileURLs)
                    assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, s.mixedContentMode)
                    assertFalse(s.javaScriptCanOpenWindowsAutomatically)
                }
            }
        } finally {
            gameDir.deleteRecursively()
        }
    }

    @Test
    fun invalidTraversalPath_doesNotCrashActivity() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val intent = HtmlGameActivity.createIntent(
            context = context,
            title = "Traversal Test",
            relativeSubdir = "../../etc",
            entryPath = "index.html",
            gameId = 0L,
        )
        ActivityScenario.launch<HtmlGameActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                assertFalse(activity.isFinishing)
                assertNotNull(activity.webView)
            }
        }
    }
}
