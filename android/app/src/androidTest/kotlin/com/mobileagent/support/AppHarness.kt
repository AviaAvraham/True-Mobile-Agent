// Kotlin - androidTest/support/AppHarness.kt - shared instrumentation E2E harness
package com.mobileagent.support

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import com.mobileagent.MainActivity
import com.mobileagent.agent.AppState
import com.mobileagent.app.MobileAgentApp
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import com.mobileagent.model.ThreadMeta
import kotlinx.coroutines.runBlocking
import java.util.Collections
import java.util.concurrent.CountDownLatch

typealias MainComposeRule = AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity>

const val FAKE_MODEL = "fake-model"
const val FAKE_KEY = "fake-key"

/**
 * Shared wiring for the in-app instrumentation flows: launches wired by the
 * owning test's `createAndroidComposeRule<MainActivity>()`, an in-process
 * [FakeLlmServer] pointed at through the test-only endpoint seam, and explicit
 * Compose-semantics waits. No live network, no hard-coded sleeps.
 */
class AppHarness(val rule: MainComposeRule) {

    val server = FakeLlmServer()
    private var started = false
    private val turnHolds = Collections.synchronizedList(mutableListOf<CountDownLatch>())

    /** A gate a scripted turn can wait on, so a run stays live however slow the device is. */
    fun newHold(): CountDownLatch {
        val latch = CountDownLatch(1)
        turnHolds.add(latch)
        return latch
    }

    val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    val app: MobileAgentApp get() = ApplicationProvider.getApplicationContext()
    val appState: AppState get() = app.container.appState
    private var originalSettings: Settings? = null

    // ---- lifecycle -----------------------------------------------------------

    fun start() {
        if (!started) {
            server.start()
            started = true
        }
    }

    fun close() {
        // Release any turn holds left waiting so server workers exit promptly.
        for (hold in turnHolds) hold.countDown()
        turnHolds.clear()
        try {
            if (appState.running.value) appState.stop()
        } catch (_: Throwable) {
        }
        try {
            appState.clearLlmEndpointOverrideForTests()
        } catch (_: Throwable) {
        }
        // Tests seed a fake provider/key/model; put the device's real settings
        // back so a suite run never leaves the app pointing at the fake server.
        // Use the controller directly so restoring the real endpoint does not
        // clear the saved responsesModels routing ids.
        try {
            originalSettings?.let { saved ->
                runBlocking { appState.controller.updateSettings(saved) }
            }
        } catch (_: Throwable) {
        }
        if (started) {
            server.close()
            started = false
        }
    }

    fun awaitLoaded(timeoutMs: Long = 30_000) {
        rule.waitUntil(timeoutMs) { appState.loaded.value }
        rule.waitForIdle()
    }

    fun overrideEndpoint() {
        appState.overrideLlmEndpointForTests(server.baseUrl, FAKE_MODEL, FAKE_KEY)
    }

    fun seedSettings(transform: (Settings) -> Settings) {
        if (originalSettings == null) {
            if (!appState.loaded.value) {
                rule.waitUntil(30_000) { appState.loaded.value }
                rule.waitForIdle()
            }
            originalSettings = appState.settings.value
        }
        val next = transform(appState.settings.value)
        runBlocking { appState.updateSettings(next) }
        rule.waitForIdle()
    }

    /** Waits for the app to boot, points it at the fake server and lands on an
     * idle chat screen with a fresh empty thread. */
    fun prepareChat(
        provider: String = "opencode",
        model: String = FAKE_MODEL,
        permissionMode: PermissionMode = PermissionMode.MANUAL,
        recentModels: List<String> = emptyList(),
        effortByModel: Map<String, String> = emptyMap(),
    ) {
        awaitLoaded()
        if (originalSettings == null) originalSettings = appState.settings.value
        overrideEndpoint()
        if (appState.running.value) {
            appState.stop()
            rule.waitUntil(30_000) { !appState.running.value }
        }
        UiAutomatorHelpers.dismissSystemPermissionDialogIfPresent()
        seedSettings { current ->
            current.copyWith(
                provider = provider,
                baseUrl = server.baseUrl,
                apiKey = FAKE_KEY,
                model = model,
                permissionMode = permissionMode,
                onboarded = true,
                recentModels = recentModels,
                effortByModel = effortByModel,
            )
        }
        appState.newChat()
        rule.waitForIdle()
        // The onboarding-complete notification prompt can surface a beat
        // after the settings flip; answer it before looking for the chat.
        UiAutomatorHelpers.dismissSystemPermissionDialogIfPresent()
        try {
            waitForTag("chat_root")
        } catch (e: IllegalStateException) {
            // A system permission dialog paused the activity under us.
            UiAutomatorHelpers.dismissSystemPermissionDialogIfPresent()
            rule.waitForIdle()
            waitForTag("chat_root")
        }
    }

    fun pressBack() {
        UiAutomatorHelpers.pressBack()
        rule.waitForIdle()
    }

    fun pressActivityBack() {
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    // ---- waits ---------------------------------------------------------------

    fun waitForTag(tag: String, timeoutMs: Long = 30_000) {
        rule.waitUntil(timeoutMs) {
            rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    fun waitForTagGone(tag: String, timeoutMs: Long = 30_000) {
        rule.waitUntil(timeoutMs) {
            rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
        }
    }

    fun waitForText(text: String, substring: Boolean = false, timeoutMs: Long = 30_000) {
        rule.waitUntil(timeoutMs) {
            rule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    fun waitForTextGone(text: String, substring: Boolean = false, timeoutMs: Long = 30_000) {
        rule.waitUntil(timeoutMs) {
            rule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isEmpty()
        }
    }

    fun waitForContentDescription(description: String, substring: Boolean = false, timeoutMs: Long = 30_000) {
        rule.waitUntil(timeoutMs) {
            rule.onAllNodesWithContentDescription(description, substring = substring)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    fun waitForContentDescriptionGone(description: String, substring: Boolean = false, timeoutMs: Long = 30_000) {
        rule.waitUntil(timeoutMs) {
            rule.onAllNodesWithContentDescription(description, substring = substring)
                .fetchSemanticsNodes().isEmpty()
        }
    }

    fun waitForUserMessageText(text: String, substring: Boolean = false, timeoutMs: Long = 30_000) {
        rule.waitUntil(timeoutMs) {
            rule.onAllNodes(
                hasText(text, substring = substring) and hasAnyAncestor(hasTestTag("message_user")),
            ).fetchSemanticsNodes().isNotEmpty()
        }
    }

    fun waitForAssistantText(text: String, substring: Boolean = false, timeoutMs: Long = 30_000) {
        rule.waitUntil(timeoutMs) {
            rule.onAllNodes(
                hasText(text, substring = substring) and hasAnyAncestor(hasTestTag("message_assistant")),
            ).fetchSemanticsNodes().isNotEmpty()
        }
    }

    fun waitForThreads(timeoutMs: Long = 30_000, predicate: (List<ThreadMeta>) -> Boolean) {
        rule.waitUntil(timeoutMs) { predicate(appState.threads.value) }
        rule.waitForIdle()
    }

    fun waitUntilIdleRun(timeoutMs: Long = 30_000) {
        rule.waitUntil(timeoutMs) { !appState.running.value }
        rule.waitForIdle()
    }

    /** Waits for any in-flight catalog fetch (e.g. the boot warm load) to end,
     * then forces a fresh `/models` load against the fake server. */
    fun forceLoadCatalog(modelBody: String, timeoutMs: Long = 30_000) {
        server.modelsBody = modelBody
        rule.waitUntil(timeoutMs) { !appState.catalogLoading.value }
        runBlocking { appState.loadCatalog(force = true) }
        rule.waitForIdle()
        rule.waitUntil(timeoutMs) { appState.catalogLoading.value.not() }
    }

    /** Idle composer: Send control visible, Stop control gone. */
    fun waitForSendIdle(timeoutMs: Long = 30_000) {
        rule.waitUntil(timeoutMs) { !appState.state.value.running }
        waitForTag("send_button", timeoutMs)
        waitForTagGone("stop_button", timeoutMs)
        rule.waitForIdle()
    }

    // ---- queries -------------------------------------------------------------

    fun exists(matcher: SemanticsMatcher): Boolean =
        rule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

    fun countTag(tag: String, unmerged: Boolean = false): Int =
        rule.onAllNodesWithTag(tag, useUnmergedTree = unmerged).fetchSemanticsNodes().size

    fun hasTag(tag: String, unmerged: Boolean = false): Boolean = countTag(tag, unmerged) > 0

    fun hasAnyText(text: String, substring: Boolean = false): Boolean =
        rule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()

    fun textOfTag(tag: String): String =
        rule.onNodeWithTag(tag).fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.Text)
            ?.joinToString("\n") { it.text }
            ?: ""

    fun contentDescriptionOfTag(tag: String): String =
        rule.onNodeWithTag(tag).fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.ContentDescription)
            ?.joinToString(" ")
            ?: ""

    fun inputValue(): String =
        rule.onNodeWithTag("chat_input").fetchSemanticsNode()
            .config[SemanticsProperties.EditableText].text

    fun readClipboardText(): String? {
        var result: String? = null
        rule.runOnUiThread {
            val cm = rule.activity
                .getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            if (clip != null && clip.itemCount > 0) {
                result = clip.getItemAt(0).coerceToText(rule.activity)?.toString()
            }
        }
        return result
    }

    // ---- actions -------------------------------------------------------------

    /**
     * performClick is a real touch click on Android and hits the node's current
     * coordinates. Wait until those coordinates hold still across frames first
     * (the IME opening moves the composer), or the tap lands where the button
     * used to be.
     */
    private fun stableClick(node: SemanticsNodeInteraction) {
        var last: Rect? = null
        var stable = 0
        val deadline = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < deadline) {
            val rect = try {
                node.fetchSemanticsNode().boundsInRoot
            } catch (_: AssertionError) {
                null
            }
            if (rect != null && rect == last) {
                stable++
                if (stable >= 2) break
            } else {
                last = rect
                stable = 0
            }
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
            Thread.sleep(40)
        }
        node.performClick()
        rule.waitForIdle()
    }

    fun clickTag(tag: String, scroll: Boolean = false) {
        val node = rule.onNodeWithTag(tag)
        if (scroll) node.performScrollTo()
        stableClick(node)
    }

    fun clickText(text: String, scroll: Boolean = false) {
        val node = rule.onNodeWithText(text)
        if (scroll) node.performScrollTo()
        stableClick(node)
    }

    fun clickContentDescription(description: String) {
        stableClick(rule.onNodeWithContentDescription(description))
    }

    fun click(matcher: SemanticsMatcher, scroll: Boolean = false) {
        val node = rule.onNode(matcher)
        if (scroll) node.performScrollTo()
        stableClick(node)
    }

    fun inputText(text: String) {
        rule.onNodeWithTag("chat_input").performTextInput(text)
        rule.waitForIdle()
    }

    fun replaceInput(text: String) {
        rule.onNodeWithTag("chat_input").performTextReplacement(text)
        rule.waitForIdle()
    }

    fun sendCurrentInput() {
        stableClick(rule.onNodeWithContentDescription("Send message"))
    }

    fun sendPrompt(text: String) {
        inputText(text)
        sendCurrentInput()
    }

    fun queueTurn(
        text: String? = null,
        stream: Boolean = false,
        delayBeforeHeadersMs: Long = 0,
        delayPerChunkMs: Long = 0,
        toolCalls: List<kotlinx.serialization.json.JsonObject> = emptyList(),
        holdBeforeHeaders: CountDownLatch? = null,
        holdAfterFirstFrame: CountDownLatch? = null,
    ) {
        val latch = holdBeforeHeaders ?: holdAfterFirstFrame
        if (latch != null && turnHolds.none { it === latch }) turnHolds.add(latch)
        server.queue.add(
            ScriptedTurn(
                text = text,
                toolCalls = toolCalls,
                stream = stream,
                delayBeforeHeadersMs = delayBeforeHeadersMs,
                delayPerChunkMs = delayPerChunkMs,
                holdBeforeHeaders = holdBeforeHeaders,
                holdAfterFirstFrame = holdAfterFirstFrame,
            ),
        )
    }

    fun sendAndAwaitReply(
        prompt: String,
        reply: String,
        stream: Boolean = true,
        timeoutMs: Long = 30_000,
    ) {
        queueTurn(text = reply, stream = stream)
        sendPrompt(prompt)
        waitForText(reply, timeoutMs = timeoutMs)
        waitForSendIdle(timeoutMs)
    }

    /** Clicks Allow on the in-app confirmation dialog if it is showing. */
    fun approvePendingConfirmIfShown(): Boolean {
        if (!hasTag("dialog_allow")) return false
        clickTag("dialog_allow")
        return true
    }

    /** Stops the live run: clears the field (so the primary control is Stop
     * run) and waits for the idle Send control to come back. */
    fun stopRun(timeoutMs: Long = 30_000) {
        if (inputValue().isNotEmpty()) replaceInput("")
        waitForTag("stop_button", timeoutMs)
        clickTag("stop_button")
        waitForSendIdle(timeoutMs)
    }

    fun openMoreMenu() {
        clickContentDescription("More")
        rule.waitForIdle()
    }

    fun openSettingsFromChat() {
        openMoreMenu()
        clickText("Settings")
        waitForTag("settings_screen")
    }

    fun openDrawerFromMenu() {
        openMoreMenu()
        clickText("Chats")
        waitForTag("drawer")
    }

    fun closeDrawerIfOpen() {
        if (hasTag("drawer")) {
            pressBack()
            waitForTagGone("drawer")
        }
    }

    fun openPermissionSheetFromChip() {
        clickTag("permission_chip")
        waitForTag("permission_sheet")
    }

    fun openModelSheetFromChip() {
        clickTag("model_chip")
        waitForTag("model_sheet")
    }

    /** Closes an overlay (sheet/menu) with a real BACK key and waits for [tag] to vanish. */
    fun dismissWithBack(tag: String) {
        pressBack()
        waitForTagGone(tag)
    }
}
