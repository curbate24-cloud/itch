package io.itch.unofficial.app.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ItchBrowserSecurityTest {

    @Test
    fun classifyNavigation_allowsItchDomainsAndUpgradesHttp() {
        val home = ItchBrowserSecurity.classifyNavigation("https://itch.io/games/free")
        assertTrue(home is ItchBrowserSecurity.NavigationDecision.LoadInBrowser)
        assertEquals(
            "https://itch.io/games/free",
            (home as ItchBrowserSecurity.NavigationDecision.LoadInBrowser).normalizedUrl
        )

        val upgraded = ItchBrowserSecurity.classifyNavigation("http://garula.itch.io/the-freak-circus")
        assertTrue(upgraded is ItchBrowserSecurity.NavigationDecision.LoadInBrowser)
        assertEquals(
            "https://garula.itch.io/the-freak-circus",
            (upgraded as ItchBrowserSecurity.NavigationDecision.LoadInBrowser).normalizedUrl
        )

        assertTrue(
            ItchBrowserSecurity.classifyNavigation("https://img.itch.zone/aW1nLzEucG5n/original/x.png")
                is ItchBrowserSecurity.NavigationDecision.LoadInBrowser
        )
        assertTrue(
            ItchBrowserSecurity.classifyNavigation("https://v6p9d9t4.ssl.hwcdn.net/html/index.html")
                is ItchBrowserSecurity.NavigationDecision.LoadInBrowser
        )
    }

    @Test
    fun classifyNavigation_handsOffExternalHttpsUrls() {
        val ext = ItchBrowserSecurity.classifyNavigation("https://example.org/page")
        assertTrue(ext is ItchBrowserSecurity.NavigationDecision.OpenExternal)
        assertEquals(
            "https://example.org/page",
            (ext as ItchBrowserSecurity.NavigationDecision.OpenExternal).normalizedUrl
        )

        val lookalike = ItchBrowserSecurity.classifyNavigation("https://itch.io.evil.com/phish")
        assertTrue(lookalike is ItchBrowserSecurity.NavigationDecision.OpenExternal)
    }

    @Test
    fun classifyNavigation_blocksDangerousSchemesAndCredentials() {
        val blocked = listOf(
            "",
            "   ",
            "file:///data/data/io.itch.unofficial.app/files/secret",
            "content://com.android.externalstorage.documents/tree/primary%3AGames",
            "javascript:alert(1)",
            "data:text/html,<h1>hi</h1>",
            "blob:https://itch.io/1234",
            "intent://scan/#Intent;scheme=zxing;end",
            "itch://oauth-callback?code=stolen&state=xyz",
            "https://user:pass@itch.io/login",
            "https://itch.io/\r\ninjected",
        )
        for (url in blocked) {
            val decision = ItchBrowserSecurity.classifyNavigation(url)
            assertTrue("Expected Block for $url, got $decision", decision is ItchBrowserSecurity.NavigationDecision.Block)
        }
    }

    @Test
    fun validateInitialUrl_defaultsToHomeOrRejectsNonItch() {
        assertEquals(ItchBrowserSecurity.DEFAULT_HOME_URL, ItchBrowserSecurity.validateInitialUrl(null))
        assertEquals(ItchBrowserSecurity.DEFAULT_HOME_URL, ItchBrowserSecurity.validateInitialUrl("  "))
        assertEquals(
            "https://itch.io/jams",
            ItchBrowserSecurity.validateInitialUrl("https://itch.io/jams")
        )
        assertNull(ItchBrowserSecurity.validateInitialUrl("https://evil.example.com/"))
        assertNull(ItchBrowserSecurity.validateInitialUrl("itch://oauth-callback?code=abc"))
    }

    @Test
    fun extractGamePageInfo_detectsValidGamePagesAndSkipsReservedSubdomains() {
        val game = ItchBrowserSecurity.extractGamePageInfo("https://garula.itch.io/the-freak-circus/devlog")
        assertNotNull(game)
        assertEquals("garula", game!!.creator)
        assertEquals("the-freak-circus", game.slug)
        assertEquals("https://garula.itch.io/the-freak-circus", game.canonicalUrl)

        assertNull(ItchBrowserSecurity.extractGamePageInfo("https://itch.io/games"))
        assertNull(ItchBrowserSecurity.extractGamePageInfo("https://www.itch.io/something"))
        assertNull(ItchBrowserSecurity.extractGamePageInfo("https://api.itch.io/v1"))
        assertNull(ItchBrowserSecurity.extractGamePageInfo("https://creator.itch.io/"))
        assertNull(ItchBrowserSecurity.extractGamePageInfo("https://creator.itch.io/games"))
        assertNull(ItchBrowserSecurity.extractGamePageInfo("https://creator.itch.io/profile"))
        assertNull(ItchBrowserSecurity.extractGamePageInfo("https://example.com/game"))
    }

    @Test
    fun hostHelpers_andDisplayFormatting() {
        assertTrue(ItchBrowserSecurity.isAllowedItchHost("ITCH.IO."))
        assertFalse(ItchBrowserSecurity.isAllowedItchHost("notitch.io"))
        assertEquals("garula.itch.io/the-freak-circus", ItchBrowserSecurity.formatDisplayUrl("https://garula.itch.io/the-freak-circus"))
        assertEquals("itch.io", ItchBrowserSecurity.formatDisplayUrl(null))
    }

    @Test
    fun extractGameIdFromMeta_acceptsStrictGamesDigitsOnly() {
        assertEquals(123456L, ItchBrowserSecurity.extractGameIdFromMeta("\"games/123456\""))
        assertEquals(42L, ItchBrowserSecurity.extractGameIdFromMeta("games/42"))

        assertNull(ItchBrowserSecurity.extractGameIdFromMeta(null))
        assertNull(ItchBrowserSecurity.extractGameIdFromMeta(""))
        assertNull(ItchBrowserSecurity.extractGameIdFromMeta("\"null\""))
        assertNull(ItchBrowserSecurity.extractGameIdFromMeta("\"games/0\""))
        assertNull(ItchBrowserSecurity.extractGameIdFromMeta("\"games/123/extra\""))
        assertNull(ItchBrowserSecurity.extractGameIdFromMeta("\"users/99\""))
        assertNull(ItchBrowserSecurity.extractGameIdFromMeta("\"javascript:alert(1)\""))
        assertNull(ItchBrowserSecurity.extractGameIdFromMeta("\"games/12\n3\""))
    }

    @Test
    fun sanitizeViewportBounds_scalesAndClampsInsideContainer() {
        val valid = ItchBrowserSecurity.sanitizeViewportBounds(
            xCss = 10.0,
            yCss = 50.0,
            widthCss = 360.0,
            heightCss = 600.0,
            scale = 2.0,
            containerWidth = 1080,
            containerHeight = 2000,
        )
        assertNotNull(valid)
        assertEquals(20, valid!!.left)
        assertEquals(100, valid.top)
        assertEquals(720, valid.width)
        assertEquals(1200, valid.height)

        val clamped = ItchBrowserSecurity.sanitizeViewportBounds(
            xCss = -10.0,
            yCss = 0.0,
            widthCss = 9999.0,
            heightCss = 9999.0,
            scale = 1.0,
            containerWidth = 400,
            containerHeight = 800,
        )
        assertNotNull(clamped)
        assertEquals(0, clamped!!.left)
        assertEquals(0, clamped.top)
        assertEquals(400, clamped.width)
        assertEquals(800, clamped.height)

        assertNull(
            ItchBrowserSecurity.sanitizeViewportBounds(0.0, 0.0, 0.0, 100.0, 2.0, 1000, 1000)
        )
        assertNull(
            ItchBrowserSecurity.sanitizeViewportBounds(0.0, 0.0, 100.0, 100.0, Double.NaN, 1000, 1000)
        )
    }
}

