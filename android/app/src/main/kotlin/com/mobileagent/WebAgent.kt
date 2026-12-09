// Kotlin - WebAgent.kt - an agent-controlled WebView, separate from the user's browser
//
// One hidden WebView owned by the app. The agent opens pages, reads a compact
// DOM snapshot, clicks and types by element id. Cookies live in this app's
// WebView profile, so nothing touches the user's Chrome session.
package com.mobileagent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

object WebAgent {

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var lastError: String? = null

    /** Completed by onPageFinished; snapshot waits on it so it never reads the old page. */
    @Volatile
    private var pageLoad: java.util.concurrent.CompletableFuture<Boolean>? = null

    private const val SNAPSHOT_JS = """
(function(){
  try {
    var sel = 'a,button,input,textarea,select,summary,[role=button],[role=link],[onclick]';
    var old = document.querySelectorAll('[data-ma]');
    for (var j = 0; j < old.length; j++) old[j].removeAttribute('data-ma');
    var nodes = Array.prototype.slice.call(document.querySelectorAll(sel));
    var items = [];
    for (var i = 0; i < nodes.length && items.length < 160; i++) {
      var el = nodes[i];
      var r = el.getBoundingClientRect();
      if (!r || (r.width === 0 && r.height === 0)) continue;
      if (el.type === 'hidden') continue;
      el.setAttribute('data-ma', items.length);
      var label = (el.innerText || el.value || el.getAttribute('aria-label') ||
                   el.getAttribute('placeholder') || el.title || '').replace(/\s+/g, ' ').trim();
      items.push({
        i: items.length,
        tag: el.tagName.toLowerCase(),
        type: el.type || '',
        text: label.slice(0, 120),
        id: el.id || '',
        name: el.getAttribute('name') || '',
        href: (el.href || '').slice(0, 200),
        checked: el.checked === true
      });
    }
    var body = (document.body ? document.body.innerText : '') || '';
    return JSON.stringify({
      url: location.href,
      title: document.title || '',
      text: body.replace(/\n{3,}/g, '\n\n').slice(0, 6000),
      items: items
    });
  } catch (e) { return JSON.stringify({error: String(e)}); }
})()
"""

    private fun webView(context: Context): WebView {
        webView?.let { return it }
        return synchronized(this) {
            webView ?: create(context.applicationContext).also { webView = it }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(context: Context): WebView {
        val view = WebView(context)
        // 1x1 and out of the way: this is a browser, not a widget.
        view.layoutParams = android.view.ViewGroup.LayoutParams(1, 1)
        view.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = "$userAgentString MobileAgent/1.0"
        }
        view.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                lastError = null
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                pageLoad?.complete(true)
            }

            override fun onReceivedError(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
                error: android.webkit.WebResourceError?,
            ) {
                if (request?.isForMainFrame == true) lastError = error?.description?.toString()
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            // An agent-driven page must never block on a modal dialog.
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean {
                result?.confirm()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: android.webkit.JsResult?): Boolean {
                result?.confirm()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: android.webkit.JsPromptResult?,
            ): Boolean {
                result?.confirm(defaultValue ?: "")
                return true
            }
        }
        return view
    }

    // ---- operations --------------------------------------------------------

    /** WebView may only be created on a Looper thread; tools call us from a worker. */
    private fun ensure(context: Context): WebView {
        var created: WebView? = null
        runOnMain { created = webView(context) }
        return created
            ?: throw IllegalStateException("WebView creation timed out.")
    }

    fun open(context: Context, url: String): Map<String, Any?> {
        val target = normalize(url)
        runOnMain {
            val view = webView(context)
            pageLoad = java.util.concurrent.CompletableFuture<Boolean>()
            view.loadUrl(target)
        }
        return mapOf("ok" to true, "url" to target)
    }

    fun close(context: Context): Map<String, Any?> {
        runOnMain {
            // Release anyone waiting on the load (snapshot waits up to 12s)
            // instead of leaving them parked on a destroyed view.
            pageLoad?.complete(false)
            pageLoad = null
            webView?.let {
                it.stopLoading()
                it.loadUrl("about:blank")
                it.destroy()
            }
            webView = null
        }
        return mapOf("ok" to true)
    }

    fun snapshot(context: Context, timeoutMs: Long = 12000): Map<String, Any?> {
        val view = ensure(context)
        try {
            pageLoad?.get(12, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        }
        waitForPage(view, timeoutMs)
        val raw = evaluate(view, SNAPSHOT_JS, timeoutMs)
            ?: return mapOf("ok" to false, "error" to (lastError ?: "Page did not respond"))
        val json = try {
            JSONObject(unquote(raw))
        } catch (e: Throwable) {
            return mapOf("ok" to false, "error" to "Could not read the page: ${e.message}")
        }
        if (json.has("error")) {
            return mapOf("ok" to false, "error" to json.optString("error"))
        }
        return mapOf(
            "ok" to true,
            "url" to json.optString("url"),
            "title" to json.optString("title"),
            "text" to json.optString("text"),
            "items" to json.optString("items", "[]"),
        )
    }

    fun click(context: Context, index: Int): Map<String, Any?> {
        val view = ensure(context)
        val js = """
(function(){
  var el = document.querySelector('[data-ma="${index}"]');
  if (!el) return 'missing';
  el.scrollIntoView({block:'center'});
  el.click();
  return 'clicked';
})()
"""
        val result = evaluate(view, js) ?: return mapOf("ok" to false, "error" to (lastError ?: "no response"))
        val value = unquote(result)
        return if (value == "clicked") {
            mapOf("ok" to true)
        } else {
            mapOf("ok" to false, "error" to "Element $index is not on the page any more", "stale" to true)
        }
    }

    fun typeText(context: Context, index: Int, text: String, submit: Boolean): Map<String, Any?> {
        val view = ensure(context)
        val safe = JSONObject.quote(text)
        val js = """
(function(){
  var el = document.querySelector('[data-ma="${index}"]');
  if (!el) return 'missing';
  el.focus();
  var proto = el.constructor && el.constructor.prototype;
  var setter = proto ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
  if (setter && setter.set) { setter.set.call(el, $safe); } else { el.value = $safe; }
  el.dispatchEvent(new Event('input', {bubbles: true}));
  el.dispatchEvent(new Event('change', {bubbles: true}));
  if (${if (submit) "true" else "false"}) {
    var form = el.form;
    if (form && form.requestSubmit) form.requestSubmit();
    else if (el.form) el.form.submit();
    else el.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', keyCode: 13, bubbles: true}));
  }
  return 'typed';
})()
"""
        val result = evaluate(view, js) ?: return mapOf("ok" to false, "error" to (lastError ?: "no response"))
        val value = unquote(result)
        return if (value == "typed") {
            mapOf("ok" to true)
        } else {
            mapOf("ok" to false, "error" to "Element $index is not on the page any more", "stale" to true)
        }
    }

    fun eval(context: Context, script: String): Map<String, Any?> {
        val view = ensure(context)
        // Evaluate the script as an expression: `"x"` must return "x", not undefined.
        val quoted = JSONObject.quote(script)
        val wrapper = "(function(){ try { var __v = eval($quoted);" +
            " if (__v === undefined) return 'undefined';" +
            " if (typeof __v === 'string') return __v;" +
            " try { return JSON.stringify(__v); } catch (e) { return String(__v); }" +
            " } catch (e) { return 'ERR: ' + e; } })()"
        val result = evaluate(view, wrapper)
            ?: return mapOf("ok" to false, "error" to (lastError ?: "no response"))
        val value = unquote(result)
        return if (value.startsWith("ERR: ")) {
            mapOf("ok" to false, "error" to value.removePrefix("ERR: "))
        } else {
            mapOf("ok" to true, "value" to value)
        }
    }

    // ---- plumbing ----------------------------------------------------------

    private fun normalize(url: String): String {
        val trimmed = url.trim()
        return if (trimmed.contains("://")) trimmed else "https://$trimmed"
    }

    private fun evaluate(view: WebView, js: String, timeoutMs: Long = 10000): String? {
        val holder = AtomicReference<String?>()
        val latch = CountDownLatch(1)
        main.post {
            try {
                view.evaluateJavascript(js) { value ->
                    holder.set(value)
                    latch.countDown()
                }
            } catch (t: Throwable) {
                lastError = t.message
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return holder.get()
    }

    private fun waitForPage(view: WebView, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val ready = AtomicReference(false)
            val latch = CountDownLatch(1)
            main.post {
                try {
                    view.evaluateJavascript("document.readyState") { value ->
                        ready.set(value == "\"complete\"" || value == "\"interactive\"")
                        latch.countDown()
                    }
                } catch (_: Throwable) {
                    latch.countDown()
                }
            }
            latch.await(1500, TimeUnit.MILLISECONDS)
            if (ready.get()) return
            Thread.sleep(150)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            val latch = CountDownLatch(1)
            main.post {
                try {
                    block()
                } finally {
                    latch.countDown()
                }
            }
            latch.await(10, TimeUnit.SECONDS)
        }
    }

    /** evaluateJavascript returns a JSON-encoded string; unwrap it. */
    private fun unquote(value: String): String {
        if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return try {
                JSONObject("{\"v\":$value}").getString("v")
            } catch (_: Throwable) {
                value.substring(1, value.length - 1)
            }
        }
        return value
    }
}
