// Kotlin - ui/BrowserScreen.kt - a visible browser over the same cookie jar
// as the agent WebView, so a login done here is reused by the agent later
// (port of lib/ui/browser_screen.dart).
package com.mobileagent.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.mobileagent.ui.theme.AppPalette
import kotlinx.coroutines.launch

private val schemePattern = Regex("^([A-Za-z][A-Za-z0-9+.\\-]*):")

private fun hasWebScheme(text: String): Boolean {
    val scheme = schemePattern.find(text)?.groupValues?.get(1)?.lowercase() ?: return false
    return scheme == "http" || scheme == "https"
}

/** Dart `Uri.encodeQueryComponent`: unreserved `A-Za-z0-9-._~` stay as is,
 * space becomes `+`, everything else is percent-encoded UTF-8 (uppercase). */
fun encodeQueryComponent(text: String): String {
    val hex = "0123456789ABCDEF"
    val out = StringBuilder()
    for (byte in text.toByteArray(Charsets.UTF_8)) {
        val value = byte.toInt() and 0xFF
        val ch = value.toChar()
        when {
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '.' || ch == '_' || ch == '~' -> out.append(ch)
            value == ' '.code -> out.append('+')
            else -> {
                out.append('%')
                out.append(hex[value shr 4])
                out.append(hex[value and 0x0F])
            }
        }
    }
    return out.toString()
}

/** Dart `_go` normalisation: trim, keep http/https, `localhost…` -> http,
 * contains `.` and no space -> https, else a DuckDuckGo query. Blank input
 * is a no-op (null). */
fun normalizeBrowserUrl(raw: String): String? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    if (hasWebScheme(text)) return text
    return when {
        text.startsWith("localhost") -> "http://$text"
        text.contains('.') && !text.contains(' ') -> "https://$text"
        else -> "https://duckduckgo.com/?q=${encodeQueryComponent(text)}"
    }
}

/** Navigation callbacks from a [BrowserEngine] to the screen. */
class BrowserCallbacks(
    val onPageStarted: (String) -> Unit = {},
    val onProgress: (Int) -> Unit = {},
    val onPageFinished: (String) -> Unit = {},
    val onError: () -> Unit = {},
)

/** Seam over the WebView so JVM tests can drive navigation state without
 * pixels; the real engine wraps `android.webkit.WebView`. */
interface BrowserEngine {
    /** The platform view to host; null for a headless fake. */
    val view: View?
    fun loadUrl(url: String)
    fun reload()
    fun goBack()
    fun goForward()
    fun canGoBack(): Boolean
    fun canGoForward(): Boolean

    /** Flush WebView cookies to disk so the agent's WebView sees the login. */
    fun flushCookies()
    fun destroy()
}

fun interface BrowserEngineFactory {
    fun create(context: Context, callbacks: BrowserCallbacks): BrowserEngine
}

object WebViewEngineFactory : BrowserEngineFactory {
    override fun create(context: Context, callbacks: BrowserCallbacks): BrowserEngine =
        WebViewEngine(context, callbacks)
}

@SuppressLint("SetJavaScriptEnabled")
class WebViewEngine(
    context: Context,
    private val callbacks: BrowserCallbacks,
) : BrowserEngine {

    val webView: WebView = WebView(context)

    init {
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.setBackgroundColor(AppPalette.ink.toArgb())
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                callbacks.onProgress(newProgress)
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                callbacks.onPageStarted(url.orEmpty())
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                callbacks.onPageFinished(url.orEmpty())
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                // Only the main frame clears progress (Dart: isForMainFrame == false).
                if (request != null && !request.isForMainFrame) return
                callbacks.onError()
            }
        }
    }

    override val view: View get() = webView

    // CookieManager flush per navigation/close/dispose: WebAgent's WebView
    // reads the shared cookie jar from disk.
    override fun loadUrl(url: String) {
        flushCookies()
        webView.loadUrl(url)
    }

    override fun reload() {
        flushCookies()
        webView.reload()
    }

    override fun goBack() {
        flushCookies()
        webView.goBack()
    }

    override fun goForward() {
        flushCookies()
        webView.goForward()
    }

    override fun canGoBack(): Boolean = webView.canGoBack()

    override fun canGoForward(): Boolean = webView.canGoForward()

    override fun flushCookies() {
        try {
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {
        }
    }

    override fun destroy() {
        flushCookies()
        try {
            webView.stopLoading()
            webView.destroy()
        } catch (_: Throwable) {
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(
    modifier: Modifier = Modifier,
    initialUrl: String = "https://www.google.com",
    onClose: (String) -> Unit = {},
    engineFactory: BrowserEngineFactory = WebViewEngineFactory,
) {
    AllowRotation {
        val context = LocalContext.current
        val clipboard = LocalClipboardManager.current
        val focusManager = LocalFocusManager.current
        val scope = rememberCoroutineScope()
        val snackbarHostState = remember { SnackbarHostState() }

        var current by remember { mutableStateOf(initialUrl) }
        var urlText by remember { mutableStateOf(initialUrl) }
        var progress by remember { mutableFloatStateOf(0f) }
        var canBack by remember { mutableStateOf(false) }
        var canForward by remember { mutableStateOf(false) }
        var urlFocused by remember { mutableStateOf(false) }

        val engineRef = remember { arrayOfNulls<BrowserEngine>(1) }
        val callbacks = remember {
            BrowserCallbacks(
                onPageStarted = { url ->
                    current = url
                    if (!urlFocused) urlText = url
                    progress = 0.05f
                },
                onProgress = { value -> progress = value / 100f },
                onPageFinished = { url ->
                    val engine = engineRef[0]
                    val back = engine?.canGoBack() ?: false
                    val forward = engine?.canGoForward() ?: false
                    current = url
                    if (!urlFocused) urlText = url
                    canBack = back
                    canForward = forward
                    progress = 0f
                },
                onError = { progress = 0f },
            )
        }
        val engine = remember {
            engineFactory.create(context, callbacks).also {
                engineRef[0] = it
                it.loadUrl(initialUrl)
            }
        }

        DisposableEffect(engine) {
            onDispose {
                try {
                    engine.flushCookies()
                } catch (_: Throwable) {
                }
                try {
                    engine.destroy()
                } catch (_: Throwable) {
                }
            }
        }

        fun go(raw: String) {
            val url = normalizeBrowserUrl(raw) ?: return
            focusManager.clearFocus()
            urlFocused = false
            engine.flushCookies()
            engine.loadUrl(url)
        }

        // Dart PopScope: back goes back in the WebView while it can, else
        // leaves the screen (the root BackHandler pops the route).
        BackHandler(enabled = canBack) { engine.goBack() }

        Scaffold(
            modifier = modifier
                .fillMaxSize()
                .testTag("browser_screen"),
            containerColor = AppPalette.ink,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .background(AppPalette.ink),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(AppPalette.ink)
                        .statusBarsPadding(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .padding(start = 12.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(AppPalette.panel)
                                .border(1.dp, AppPalette.line, RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppIcon(
                                icon = AppIcons.Lock,
                                contentDescription = null,
                                size = 13.dp,
                                tint = AppPalette.dim,
                            )
                            Spacer(Modifier.width(6.dp))
                            BasicTextField(
                                value = urlText,
                                onValueChange = { urlText = it },
                                modifier = Modifier
                                    .weight(1f)
                                    .onFocusChanged { urlFocused = it.isFocused }
                                    .testTag("browser_url"),
                                textStyle = TextStyle(fontSize = 13.sp, color = AppPalette.text),
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    imeAction = ImeAction.Go,
                                ),
                                keyboardActions = KeyboardActions(onGo = { go(urlText) }),
                                decorationBox = { innerTextField ->
                                    Box(contentAlignment = Alignment.CenterStart) {
                                        if (urlText.isEmpty()) {
                                            Text(
                                                text = "Search or enter address",
                                                style = TextStyle(fontSize = 13.sp, color = AppPalette.dim),
                                            )
                                        }
                                        innerTextField()
                                    }
                                },
                            )
                        }
                        IconAction(
                            icon = AppIcons.Refresh,
                            tooltip = "Reload",
                            onClick = { engine.reload() },
                            size = 19.dp,
                            padding = 9.dp,
                            modifier = Modifier.testTag("browser_reload"),
                        )
                    }
                    if (progress > 0f) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(2.dp)
                                .testTag("browser_progress"),
                            color = AppPalette.accent,
                            trackColor = AppPalette.line,
                        )
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(AppPalette.line))
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(AppPalette.ink),
                ) {
                    val view = engine.view
                    if (view != null) {
                        AndroidView(
                            factory = { view },
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("browser_webview"),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("browser_webview"),
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(AppPalette.panel)
                        .navigationBarsPadding(),
                ) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(AppPalette.line))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconAction(
                            icon = AppIcons.ChevronLeft,
                            tooltip = "Back",
                            onClick = { engine.goBack() },
                            enabled = canBack,
                            size = 22.dp,
                            padding = 10.dp,
                            tint = AppPalette.text,
                        )
                        IconAction(
                            icon = AppIcons.ChevronRight,
                            tooltip = "Forward",
                            onClick = { engine.goForward() },
                            enabled = canForward,
                            size = 22.dp,
                            padding = 10.dp,
                            tint = AppPalette.text,
                        )
                        IconAction(
                            icon = AppIcons.Link,
                            tooltip = "Copy link",
                            onClick = {
                                clipboard.setText(AnnotatedString(current))
                                scope.launch {
                                    snackbarHostState.currentSnackbarData?.dismiss()
                                    snackbarHostState.showSnackbar("Link copied")
                                }
                            },
                            size = 20.dp,
                            padding = 10.dp,
                        )
                        Spacer(Modifier.weight(1f))
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    engine.flushCookies()
                                    onClose(current)
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                                .testTag("browser_hand_to_agent"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppIcon(
                                icon = AppIcons.Sparkles,
                                contentDescription = null,
                                size = 15.dp,
                                tint = AppPalette.accent,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Hand to agent",
                                style = TextStyle(fontSize = 13.sp, color = AppPalette.accent),
                            )
                        }
                    }
                }
            }
        }
    }
}
