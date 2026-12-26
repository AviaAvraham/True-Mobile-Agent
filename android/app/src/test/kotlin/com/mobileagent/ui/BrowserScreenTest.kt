// Kotlin - ui/BrowserScreenTest.kt - Phase 7d browser: URL normalisation
// (Dart `_go`), engine seam state, cookie flush, back handling and the
// Hand-to-agent return path.
package com.mobileagent.ui

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.mobileagent.ui.theme.AppPalette
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class FakeBrowserEngine(private val callbacks: BrowserCallbacks) : BrowserEngine {
    val loaded = mutableListOf<String>()
    var reloads = 0
    var backs = 0
    var forwards = 0
    var flushes = 0
    var destroys = 0
    var backAvailable = false
    var forwardAvailable = false

    override val view: View? = null

    override fun loadUrl(url: String) {
        loaded.add(url)
    }

    override fun reload() {
        reloads++
    }

    override fun goBack() {
        backs++
    }

    override fun goForward() {
        forwards++
    }

    override fun canGoBack(): Boolean = backAvailable

    override fun canGoForward(): Boolean = forwardAvailable

    override fun flushCookies() {
        flushes++
    }

    override fun destroy() {
        destroys++
    }

    fun pageStarted(url: String) = callbacks.onPageStarted(url)

    fun progress(value: Int) = callbacks.onProgress(value)

    fun pageFinished(url: String) = callbacks.onPageFinished(url)

    fun resourceError() = callbacks.onError()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class BrowserScreenTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var engine: FakeBrowserEngine
    private val factory = BrowserEngineFactory { _, callbacks ->
        FakeBrowserEngine(callbacks).also { engine = it }
    }

    @Before
    fun setUp() {
        AppPalette.resetAccent()
        appOrientation.setter = {}
    }

    @After
    fun tearDown() {
        appOrientation.setter = null
        appOrientation.reset()
    }

    private fun render(
        initialUrl: String = "https://www.google.com",
        onClose: (String) -> Unit = {},
        clipboard: FakeClipboard? = null,
    ) {
        composeRule.setContent {
            val existing = LocalClipboardManager.current
            CompositionLocalProvider(LocalClipboardManager provides (clipboard ?: existing)) {
                TestHarness {
                    BrowserScreen(
                        initialUrl = initialUrl,
                        onClose = onClose,
                        engineFactory = factory,
                    )
                }
            }
        }
    }

    @Test
    fun urlNormalizationMatchesDartGo() {
        // Scheme kept as typed (case preserved), surrounding space trimmed.
        assertEquals("https://a.example/x", normalizeBrowserUrl("  https://a.example/x  "))
        assertEquals("http://x.com", normalizeBrowserUrl("http://x.com"))
        assertEquals("HTTP://x.com", normalizeBrowserUrl("HTTP://x.com"))
        assertEquals("http:foo", normalizeBrowserUrl("http:foo"))
        // Blank input is a no-op.
        assertNull(normalizeBrowserUrl(""))
        assertNull(normalizeBrowserUrl("   "))
        // localhost goes to plain http (Dart checks before the dot rule).
        assertEquals("http://localhost:3000", normalizeBrowserUrl("localhost:3000"))
        assertEquals("http://localhost/foo", normalizeBrowserUrl("localhost/foo"))
        // A dot with no space is a bare host.
        assertEquals("https://example.com/a?b=1", normalizeBrowserUrl("example.com/a?b=1"))
        assertEquals("https://192.168.1.1:8080", normalizeBrowserUrl("192.168.1.1:8080"))
        assertEquals("https://ftp://x.com", normalizeBrowserUrl("ftp://x.com"))
        // Everything else becomes a DuckDuckGo query with Dart query encoding.
        assertEquals("https://duckduckgo.com/?q=foo", normalizeBrowserUrl("foo"))
        assertEquals("https://duckduckgo.com/?q=hello+world", normalizeBrowserUrl("hello world"))
        assertEquals("https://duckduckgo.com/?q=cats+%26+dogs", normalizeBrowserUrl("cats & dogs"))
        assertEquals("https://duckduckgo.com/?q=example.com%2Fa+b", normalizeBrowserUrl("example.com/a b"))
        assertEquals("https://duckduckgo.com/?q=it%27s+~%2A%28%29%21-._", normalizeBrowserUrl("it's ~*()!-._"))
        assertEquals(
            "https://duckduckgo.com/?q=%C3%BCn%C3%AFcode+%E6%97%A5%E6%9C%AC%E8%AA%9E",
            normalizeBrowserUrl("ünïcode 日本語"),
        )
        assertEquals(
            "https://duckduckgo.com/?q=a%2Bb%3Fc%3Dd%2Fe%3Af",
            normalizeBrowserUrl("a+b?c=d/e:f"),
        )
    }

    @Test
    fun urlBarShowsInitialUrlAndLoadsIt() {
        render(initialUrl = "https://example.com/start")
        composeRule.waitForIdle()

        assertEquals(listOf("https://example.com/start"), engine.loaded)
        composeRule.onNodeWithTag("browser_screen").assertExists()
        composeRule.onNodeWithTag("browser_url").assertTextEquals("https://example.com/start")
        composeRule.onNodeWithTag("browser_webview").assertExists()
        composeRule.onNodeWithContentDescription("Reload").assertExists()
        composeRule.onNodeWithTag("browser_progress").assertDoesNotExist()
    }

    @Test
    fun goNormalizesInputReleasesUrlBarAndFlushesCookies() {
        render(initialUrl = "https://example.com")
        composeRule.waitForIdle()
        val flushesAfterMount = engine.flushes

        composeRule.onNodeWithTag("browser_url").performClick()
        composeRule.onNodeWithTag("browser_url").performTextClearance()
        composeRule.onNodeWithTag("browser_url").performTextInput("example.org/page")
        composeRule.onNodeWithTag("browser_url").performImeAction()
        composeRule.waitForIdle()

        assertEquals("https://example.org/page", engine.loaded.last())
        assertTrue(engine.flushes > flushesAfterMount)

        // Go unfocuses the field: a later navigation updates the URL bar
        // (Robolectric's focus semantics do not report clearFocus here, so
        // assert the observable behaviour instead).
        engine.pageStarted("https://example.org/next")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("browser_url").assertTextEquals("https://example.org/next")

        composeRule.onNodeWithTag("browser_url").performClick()
        composeRule.onNodeWithTag("browser_url").performTextClearance()
        composeRule.onNodeWithTag("browser_url").performTextInput("cats & dogs")
        composeRule.onNodeWithTag("browser_url").performImeAction()
        composeRule.waitForIdle()
        assertEquals("https://duckduckgo.com/?q=cats+%26+dogs", engine.loaded.last())

        // Blank input is a no-op: no new load.
        val loads = engine.loaded.size
        composeRule.onNodeWithTag("browser_url").performClick()
        composeRule.onNodeWithTag("browser_url").performTextClearance()
        composeRule.onNodeWithTag("browser_url").performImeAction()
        composeRule.waitForIdle()
        assertEquals(loads, engine.loaded.size)
    }

    @Test
    fun pageLifecycleDrivesProgressUrlAndBackForwardButtons() {
        render(initialUrl = "https://example.com")
        composeRule.waitForIdle()

        // Back/forward start disabled.
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.onNodeWithContentDescription("Forward").performClick()
        composeRule.waitForIdle()
        assertEquals(0, engine.backs)
        assertEquals(0, engine.forwards)

        engine.pageStarted("https://a.example/one")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("browser_url").assertTextEquals("https://a.example/one")
        composeRule.onNodeWithTag("browser_progress").assertExists()
        val startProgress = composeRule.onNodeWithTag("browser_progress")
            .fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        assertEquals(0.05f, startProgress, 1e-4f)

        engine.progress(50)
        composeRule.waitForIdle()
        val half = composeRule.onNodeWithTag("browser_progress")
            .fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        assertEquals(0.5f, half, 1e-4f)

        engine.backAvailable = true
        engine.forwardAvailable = true
        engine.pageFinished("https://b.example/two")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("browser_progress").assertDoesNotExist()
        composeRule.onNodeWithTag("browser_url").assertTextEquals("https://b.example/two")

        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.onNodeWithContentDescription("Forward").performClick()
        composeRule.waitForIdle()
        assertEquals(1, engine.backs)
        assertEquals(1, engine.forwards)

        // A main-frame error clears the progress bar too.
        engine.pageStarted("https://c.example")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("browser_progress").assertExists()
        engine.resourceError()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("browser_progress").assertDoesNotExist()

        // Reload hits the engine.
        composeRule.onNodeWithContentDescription("Reload").performClick()
        composeRule.waitForIdle()
        assertEquals(1, engine.reloads)
    }

    @Test
    fun pageNavigationDoesNotOverwriteFocusedUrlField() {
        render(initialUrl = "https://example.com")
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("browser_url").performClick()
        composeRule.waitForIdle()
        engine.pageStarted("https://typed-over.example")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("browser_url").assertTextEquals("https://example.com")

        // Finishing the page while focused still leaves the typed text alone.
        engine.pageFinished("https://typed-over.example")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("browser_url").assertTextEquals("https://example.com")
    }

    @Test
    fun systemBackGoesBackInWebViewThenLeavesScreen() {
        render(initialUrl = "https://example.com")
        composeRule.waitForIdle()

        // Cannot go back in the WebView: the browser handler is disabled.
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(0, engine.backs)

        engine.backAvailable = true
        engine.pageFinished("https://example.com/page")
        composeRule.waitForIdle()
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
        assertEquals(1, engine.backs)
    }

    @Test
    fun copyLinkWritesCurrentUrlAndShowsSnackbar() {
        val clipboard = FakeClipboard()
        render(initialUrl = "https://example.com", clipboard = clipboard)
        composeRule.waitForIdle()
        engine.pageFinished("https://example.com/article")
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Copy link").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("https://example.com/article"), clipboard.written)
        composeRule.onNodeWithText("Link copied").assertExists()
    }

    @Test
    fun handToAgentReturnsCurrentUrlFlushesCookiesAndDisposeCleansUp() {
        val show = mutableStateOf(true)
        var returned: String? = null
        composeRule.setContent {
            val body: @Composable () -> Unit = {
                TestHarness {
                    BrowserScreen(
                        initialUrl = "https://example.com",
                        onClose = { returned = it },
                        engineFactory = factory,
                    )
                }
            }
            if (show.value) body()
        }
        composeRule.waitForIdle()
        engine.pageFinished("https://news.example/story")
        composeRule.waitForIdle()
        assertTrue(appOrientation.isRotationAllowed)

        val flushesBeforeClose = engine.flushes
        composeRule.onNodeWithTag("browser_hand_to_agent").performClick()
        composeRule.waitForIdle()
        assertEquals("https://news.example/story", returned)
        assertTrue(engine.flushes > flushesBeforeClose)

        // Dispose flushes the cookie jar once more and destroys the engine.
        val flushesBeforeDispose = engine.flushes
        show.value = false
        composeRule.waitForIdle()
        assertTrue(engine.flushes > flushesBeforeDispose)
        assertEquals(1, engine.destroys)
        assertFalse(appOrientation.isRotationAllowed)
    }
}
