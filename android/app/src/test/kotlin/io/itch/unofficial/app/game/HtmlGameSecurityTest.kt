package io.itch.unofficial.app.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HtmlGameSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun isSafeRelativeSubpath_rejectsTraversalAndControlChars() {
        assertTrue(HtmlGameSecurity.isSafeRelativeSubpath("game-123/index.html"))
        assertTrue(HtmlGameSecurity.isSafeRelativeSubpath("assets/audio/jump.ogg"))

        assertFalse(HtmlGameSecurity.isSafeRelativeSubpath(""))
        assertFalse(HtmlGameSecurity.isSafeRelativeSubpath("../secret"))
        assertFalse(HtmlGameSecurity.isSafeRelativeSubpath("a/../../b"))
        assertFalse(HtmlGameSecurity.isSafeRelativeSubpath("a\\b"))
        assertFalse(HtmlGameSecurity.isSafeRelativeSubpath("file:///etc/passwd"))
        assertFalse(HtmlGameSecurity.isSafeRelativeSubpath("a\nb"))
    }

    @Test
    fun resolveConfinedFile_blocksEscapeAndAllowsValidChild() {
        val installs = tempFolder.newFolder("installs")
        val gameDir = File(installs, "game-1").apply { mkdirs() }
        val indexFile = File(gameDir, "index.html").apply { writeText("<html></html>") }
        val outside = tempFolder.newFile("secret.html").apply { writeText("nope") }

        assertEquals(
            indexFile.canonicalFile,
            HtmlGameSecurity.resolveEntryFile(gameDir, "index.html")?.canonicalFile
        )
        assertNull(HtmlGameSecurity.resolveEntryFile(gameDir, "../secret.html"))
        assertNull(HtmlGameSecurity.resolveEntryFile(gameDir, outside.absolutePath))
        assertNull(HtmlGameSecurity.resolveEntryFile(gameDir, "script.js"))
    }

    @Test
    fun resolveRequestAsset_servesVirtualOriginOnlyAndDecodesGzip() {
        val gameDir = tempFolder.newFolder("html-game")
        File(gameDir, "index.html").writeText("<h1>hi</h1>")
        val buildDir = File(gameDir, "Build").apply { mkdirs() }
        File(buildDir, "game.wasm.gz").writeBytes(byteArrayOf(0x1f, 0x8b.toByte()))

        val htmlAsset = HtmlGameSecurity.resolveRequestAsset(
            gameDir,
            "https://game.itch-local/index.html"
        )
        assertNotNull(htmlAsset)
        assertEquals("text/html", htmlAsset?.mimeType)
        assertNull(htmlAsset?.contentEncoding)

        val wasmGz = HtmlGameSecurity.resolveRequestAsset(
            gameDir,
            "https://game.itch-local/Build/game.wasm.gz"
        )
        assertNotNull(wasmGz)
        assertEquals("application/wasm", wasmGz?.mimeType)
        assertEquals("gzip", wasmGz?.contentEncoding)

        assertNull(
            HtmlGameSecurity.resolveRequestAsset(
                gameDir,
                "https://game.itch-local/%2e%2e/secret.html"
            )
        )
        assertNull(
            HtmlGameSecurity.resolveRequestAsset(
                gameDir,
                "https://evil.example/index.html"
            )
        )
    }

    @Test
    fun decideNavigation_allowsLocalOpensExternalBlocksDangerousSchemes() {
        assertEquals(
            HtmlGameSecurity.NavigationDecision.AllowLocal,
            HtmlGameSecurity.decideNavigation("https://game.itch-local/index.html")
        )
        assertEquals(
            HtmlGameSecurity.NavigationDecision.AllowLocal,
            HtmlGameSecurity.decideNavigation("about:blank")
        )
        assertEquals(
            HtmlGameSecurity.NavigationDecision.OpenExternal("https://itch.io/games"),
            HtmlGameSecurity.decideNavigation("https://itch.io/games")
        )
        assertEquals(
            HtmlGameSecurity.NavigationDecision.OpenExternal("http://example.com"),
            HtmlGameSecurity.decideNavigation("http://example.com")
        )
        assertTrue(
            HtmlGameSecurity.decideNavigation("file:///data/data/io.itch.unofficial.app/files")
                is HtmlGameSecurity.NavigationDecision.Block
        )
        assertTrue(
            HtmlGameSecurity.decideNavigation("content://com.android.externalstorage/tree/primary")
                is HtmlGameSecurity.NavigationDecision.Block
        )
        assertTrue(
            HtmlGameSecurity.decideNavigation("javascript:alert(1)")
                is HtmlGameSecurity.NavigationDecision.Block
        )
        assertTrue(
            HtmlGameSecurity.decideNavigation("itch://oauth-callback?code=abc")
                is HtmlGameSecurity.NavigationDecision.Block
        )
    }

    @Test
    fun buildEntryUrl_encodesSpacesAndPlusSafelyForRoundTrip() {
        val gameDir = tempFolder.newFolder("html-spaces")
        val subDir = File(gameDir, "My Game + v1").apply { mkdirs() }
        val entry = File(subDir, "Start Game.html").apply { writeText("<html>ok</html>") }

        val url = HtmlGameSecurity.buildEntryUrl("My Game + v1/Start Game.html")
        assertEquals(
            "https://game.itch-local/My%20Game%20%2B%20v1/Start%20Game.html",
            url
        )

        val resolved = HtmlGameSecurity.resolveRequestAsset(gameDir, url)
        assertNotNull(resolved)
        assertEquals(entry.canonicalFile, resolved?.file?.canonicalFile)
        assertEquals("text/html", resolved?.mimeType)
    }

    @Test
    fun resolveSafAssetRequest_validatesOriginTraversalAndMimeTypes() {
        val html = HtmlGameSecurity.resolveSafAssetRequest("https://game.itch-local/index.html")
        assertNotNull(html)
        assertEquals("index.html", html?.relativePath)
        assertEquals("text/html", html?.mimeType)
        assertNull(html?.contentEncoding)

        val wasmGz = HtmlGameSecurity.resolveSafAssetRequest(
            "https://game.itch-local/Build/My%20Game.wasm.gz"
        )
        assertNotNull(wasmGz)
        assertEquals("Build/My Game.wasm.gz", wasmGz?.relativePath)
        assertEquals("application/wasm", wasmGz?.mimeType)
        assertEquals("gzip", wasmGz?.contentEncoding)

        assertNull(HtmlGameSecurity.resolveSafAssetRequest("https://game.itch-local/%2e%2e/secret.txt"))
        assertNull(HtmlGameSecurity.resolveSafAssetRequest("https://game.itch-local/assets/../index.html"))
        assertNull(HtmlGameSecurity.resolveSafAssetRequest("https://game.itch-local/assets\\index.html"))
        assertNull(HtmlGameSecurity.resolveSafAssetRequest("https://game.itch-local/a:b.html"))
        assertNull(HtmlGameSecurity.resolveSafAssetRequest("http://game.itch-local/index.html"))
        assertNull(HtmlGameSecurity.resolveSafAssetRequest("https://evil.example/index.html"))
        assertNull(HtmlGameSecurity.resolveSafAssetRequest("https://game.itch-local:8443/index.html"))
        assertNull(HtmlGameSecurity.resolveSafAssetRequest("https://game.itch-local/"))
    }
}
