// Kotlin - platform/FakeBackends.kt - test doubles for PlatformFacade tests
package com.mobileagent.platform

import android.content.Context

class FakeUiBackend : UiBackend {
    val calls = mutableListOf<String>()
    val stopBringToFrontCalls = mutableListOf<Boolean>()
    var connected = false
    var dumpHandler: (Int) -> String = { "tree" }
    var tapResult = true
    var screenshotResult: Map<String, Any?> = mapOf("base64" to "img")

    override fun isConnected(): Boolean = connected

    override fun dumpUi(maxNodes: Int): String {
        calls.add("dumpUi:$maxNodes")
        return dumpHandler(maxNodes)
    }

    override fun findUi(query: String, max: Int): String {
        calls.add("findUi:$query:$max")
        return "[]"
    }

    override fun scrollTo(query: String, maxSwipes: Int, forward: Boolean): String {
        calls.add("scrollTo:$query:$maxSwipes:$forward")
        return "{\"found\":false}"
    }

    override fun waitFor(query: String, timeoutMs: Int): String {
        calls.add("waitFor:$query:$timeoutMs")
        return "{\"found\":false}"
    }

    override fun screenHash(): String {
        calls.add("screenHash")
        return "none"
    }

    override fun runSteps(steps: String): String {
        calls.add("runSteps:$steps")
        return "{\"ok\":true}"
    }

    override fun captureUi(maxNodes: Int, changedFrom: String): Map<String, Any?> {
        calls.add("captureUi:$maxNodes:$changedFrom")
        return mapOf("captureId" to 1)
    }

    override fun actOnUi(
        action: String,
        captureId: Long,
        ref: Int,
        path: String,
        expected: String,
        text: String,
        clear: Boolean,
        forward: Boolean,
    ): Map<String, Any?> {
        calls.add("actOnUi:$action:$captureId:$ref:$path:$expected:$text:$clear:$forward")
        return mapOf("ok" to true)
    }

    override fun tapUiText(text: String, index: Int): Map<String, Any?> {
        calls.add("tapUiText:$text:$index")
        return mapOf("ok" to true)
    }

    override fun typeText(text: String, submit: Boolean): Map<String, Any?> {
        calls.add("typeText:$text:$submit")
        return mapOf("ok" to true, "submitted" to submit)
    }

    override fun pressKey(key: String): Boolean {
        calls.add("pressKey:$key")
        return true
    }

    override fun tap(x: Float, y: Float): Boolean {
        calls.add("tap:$x:$y")
        return tapResult
    }

    override fun longPress(x: Float, y: Float): Boolean {
        calls.add("longPress:$x:$y")
        return tapResult
    }

    override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        calls.add("swipe:$x1:$y1:$x2:$y2:$durationMs")
        return tapResult
    }

    override fun screenshot(maxPx: Int, quality: Int): Map<String, Any?> {
        calls.add("screenshot:$maxPx:$quality")
        return screenshotResult
    }

    override fun setRunActive(active: Boolean) {
        calls.add("setRunActive:$active")
    }

    override fun showIndicator(text: String): Boolean {
        calls.add("showIndicator:$text")
        return true
    }

    override fun startControlSession(): Boolean {
        calls.add("startControlSession")
        return true
    }

    override fun stopControlSession(bringToFront: Boolean): Boolean {
        calls.add("stopControlSession")
        stopBringToFrontCalls.add(bringToFront)
        return true
    }

    override fun bringToFront() {
        calls.add("bringToFront")
    }
}

class FakeWebBackend : WebBackend {
    val calls = mutableListOf<String>()
    override fun open(url: String): Map<String, Any?> {
        calls.add("open:$url")
        return mapOf("ok" to true, "url" to url)
    }

    override fun snapshot(): Map<String, Any?> {
        calls.add("snapshot")
        return mapOf("ok" to true, "url" to "https://x", "title" to "t", "text" to "body", "items" to "[]")
    }

    override fun click(index: Int): Map<String, Any?> {
        calls.add("click:$index")
        return mapOf("ok" to true)
    }

    override fun typeText(index: Int, text: String, submit: Boolean): Map<String, Any?> {
        calls.add("type:$index:$text:$submit")
        return mapOf("ok" to true)
    }

    override fun eval(script: String): Map<String, Any?> {
        calls.add("eval:$script")
        return mapOf("ok" to true, "value" to "1")
    }

    override fun close() {
        calls.add("close")
    }
}

class FakeCommandBackend : CommandBackend {
    data class RunCall(
        val command: String,
        val workdir: String?,
        val timeoutSec: Int,
        val stream: Boolean,
        val title: String,
    )

    val calls = mutableListOf<String>()
    var lastRun: RunCall? = null
    var hasDetached = false
    var detachResult = true
    var runResult: Map<String, Any?> = mapOf("ok" to true, "stdout" to "done")

    override fun run(
        ctx: Context,
        command: String,
        workdir: String?,
        timeoutSec: Int,
        stream: Boolean,
        title: String,
    ): Map<String, Any?> {
        lastRun = RunCall(command, workdir, timeoutSec, stream, title)
        calls.add("run:$command")
        return runResult
    }

    override fun detach(jobId: Int): Boolean {
        calls.add("detach:$jobId")
        return detachResult
    }

    override fun hasDetachedJobs(): Boolean = hasDetached
}

class FakeRunServiceBackend : RunServiceBackend {
    var failStart = false
    var startedTitle: String? = null
    var stopCalls = 0
    var active = false
    val calls = mutableListOf<String>()

    override fun start(ctx: Context, title: String) {
        calls.add("start:$title")
        if (failStart) throw IllegalStateException("foreground service refused")
        startedTitle = title
    }

    override fun stop(ctx: Context) {
        calls.add("stop")
        stopCalls++
    }

    override fun setRunActive(active: Boolean) {
        calls.add("setRunActive:$active")
        this.active = active
    }

    override fun isRunActive(): Boolean = active
}

class FakePlatformCipher : PlatformCipher {
    var failDecrypt = false
    override fun encrypt(text: String): String = "enc:$text"
    override fun decrypt(cipherBase64: String): String {
        if (failDecrypt) throw IllegalArgumentException("bad ciphertext")
        require(cipherBase64.startsWith("enc:")) { "bad prefix" }
        return cipherBase64.removePrefix("enc:")
    }
}

class FakeClipboardBackend : ClipboardBackend {
    var value: String? = null
    val calls = mutableListOf<String>()
    override fun setText(text: String) {
        calls.add("set:$text")
        this.value = text
    }

    override fun getText(): String? {
        calls.add("get")
        return value
    }
}

class FakePickedFileStore : PickedFileStore {
    var imported: String? = null
    var result: Map<String, Any?>? = mapOf(
        "path" to "/cache/picked/file.txt",
        "mime" to "text/plain",
        "size" to 4L,
        "name" to "file.txt",
    )

    override fun import(uri: String): Map<String, Any?>? {
        imported = uri
        return result
    }
}

class FakeTtsBackend : TtsBackend {
    data class SpokenUtterance(
        val text: String,
        val utteranceId: String,
        val flush: Boolean,
    )

    var failEnsureReady: Throwable? = null
    var acceptSpeak: Boolean = true
    var autoComplete: Boolean = false
    var ensureReadyCalls: Int = 0
    var stopCalls: Int = 0
    var releaseFocusCalls: Int = 0
    var shutdownCalls: Int = 0
    val spoken = mutableListOf<SpokenUtterance>()
    private val inFlight = ArrayDeque<String>()
    private var listener: TtsListener? = null

    override fun setListener(listener: TtsListener?) {
        this.listener = listener
    }

    override suspend fun ensureReady() {
        ensureReadyCalls++
        failEnsureReady?.let { throw it }
    }

    override fun speak(text: String, utteranceId: String, flush: Boolean): Boolean {
        if (flush) inFlight.clear()
        spoken.add(SpokenUtterance(text, utteranceId, flush))
        if (!acceptSpeak) return false
        if (autoComplete) {
            listener?.onUtteranceDone(utteranceId)
        } else {
            inFlight.addLast(utteranceId)
        }
        return true
    }

    override fun stop() {
        stopCalls++
        inFlight.clear()
    }

    override fun releaseFocus() {
        releaseFocusCalls++
    }

    override fun shutdown() {
        shutdownCalls++
        inFlight.clear()
    }

    fun completeNext(): Boolean {
        val next = inFlight.removeFirstOrNull() ?: return false
        listener?.onUtteranceDone(next)
        return true
    }

    fun completeAll() {
        while (completeNext()) {
            // drain all
        }
    }

    fun failNext(): Boolean {
        val next = inFlight.removeFirstOrNull() ?: return false
        listener?.onUtteranceError(next)
        return true
    }

    fun simulateAudioFocusLost() {
        listener?.onAudioFocusLost()
    }
}
