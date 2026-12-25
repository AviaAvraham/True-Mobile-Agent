// Kotlin - ui/SettingsTestSupport.kt - shared harness for Settings Screen tests
package com.mobileagent.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.mobileagent.agent.AppHarness
import com.mobileagent.agent.FakeAppStatePlatform
import com.mobileagent.agent.MemorySettingsStorage
import com.mobileagent.agent.buildAppHarness
import com.mobileagent.mcp.McpOAuthTokens
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.Settings
import com.mobileagent.storage.SettingsStorage
import com.mobileagent.tools.McpServerConfig
import com.mobileagent.tools.McpToolSchema
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement

internal fun settingsPlatform(
    allFiles: Boolean = false,
    accessibility: Map<String, Boolean> = mapOf("enabled" to false, "connected" to false),
    media: Boolean = false,
    notifications: Boolean = false,
    calendar: Boolean = false,
    device: Map<String, Any?> = emptyMap(),
): FakeAppStatePlatform = FakeAppStatePlatform().apply {
    allFilesResult = allFiles
    this.accessibility = accessibility
    deviceInfoResult = device +
        mapOf("media" to media, "notifications" to notifications)
    calendarAccessResult = calendar
}

internal fun settingsHarness(
    scope: CoroutineScope,
    settings: Settings = Settings(),
    platform: FakeAppStatePlatform = settingsPlatform(),
    settingsStorage: SettingsStorage? = null,
    load: Boolean = true,
    memoryText: String? = null,
    mcpServers: List<McpServerConfig> = emptyList(),
    runtimeOverrides: Map<String, JsonElement> = emptyMap(),
    mcpDiscover: (suspend (McpServerConfig) -> List<McpToolSchema>)? = null,
    mcpSignIn: (suspend (String, String, List<String>, Boolean) -> McpOAuthTokens)? = null,
    modelsLoader: (suspend (Settings) -> List<ModelInfo>)? = null,
): AppHarness {
    val storage = settingsStorage ?: MemorySettingsStorage().apply {
        value = settings.toJsonString()
    }
    val harness = buildAppHarness(
        scope = scope,
        settingsStorage = storage,
        platform = platform,
        modelsLoader = modelsLoader ?: { emptyList() },
        mcpDiscover = mcpDiscover,
        mcpSignIn = mcpSignIn,
    )
    if (memoryText != null) harness.memory.write(memoryText)
    if (runtimeOverrides.isNotEmpty()) harness.runtimeConfig.write(runtimeOverrides)
    if (mcpServers.isNotEmpty()) runBlocking { harness.mcpStore.save(mcpServers) }
    if (load) {
        runBlocking {
            harness.controller.load()
            if (mcpServers.isNotEmpty()) harness.app.loadMcpServers()
        }
    }
    return harness
}

internal fun ComposeContentTestRule.showSettings(
    appState: com.mobileagent.agent.AppState,
    bridge: UiBridge = UiBridge(),
    onBack: () -> Unit = {},
    onOpenUsage: () -> Unit = {},
    lifecycleOwner: LifecycleOwner? = null,
    clipboard: androidx.compose.ui.platform.ClipboardManager? = null,
) {
    setContent {
        val defaultClipboard = LocalClipboardManager.current
        val defaultLifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current
        CompositionLocalProvider(
            LocalUiBridge provides bridge,
            LocalClipboardManager provides (clipboard ?: defaultClipboard),
            androidx.compose.ui.platform.LocalLifecycleOwner provides (lifecycleOwner ?: defaultLifecycle),
        ) {
            TestHarness {
                SettingsScreen(
                    appState = appState,
                    onBack = onBack,
                    onOpenUsage = onOpenUsage,
                )
            }
        }
    }
    waitForIdle()
}

internal fun ComposeContentTestRule.nodeText(tag: String): String =
    onNodeWithTag(tag).fetchSemanticsNode()
        .config[SemanticsProperties.Text]
        .joinToString("") { it.text }

internal fun ComposeContentTestRule.openCategory(tag: String) {
    onNodeWithTag(tag).performClick()
    waitForIdle()
}

internal fun ComposeContentTestRule.waitForText(text: String, timeoutMs: Long = 4_000) {
    waitUntil(timeoutMs) {
        onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }
}

internal fun ComposeContentTestRule.fieldText(tag: String): String =
    onNodeWithTag(tag).fetchSemanticsNode()
        .config[SemanticsProperties.EditableText].text

internal fun ComposeContentTestRule.replaceText(tag: String, text: String) {
    onNodeWithTag(tag).performScrollTo()
    onNodeWithTag(tag).performTextClearance()
    if (text.isNotEmpty()) onNodeWithTag(tag).performTextInput(text)
    waitForIdle()
}

internal fun ComposeContentTestRule.clearText(tag: String) {
    onNodeWithTag(tag).performScrollTo()
    onNodeWithTag(tag).performTextClearance()
    waitForIdle()
}

internal fun ComposeContentTestRule.typeText(tag: String, text: String) {
    onNodeWithTag(tag).performScrollTo()
    onNodeWithTag(tag).performTextInput(text)
    waitForIdle()
}

internal fun ComposeContentTestRule.tapRowAction(rowTag: String, label: String) {
    onNode(hasAnyAncestor(hasTestTag(rowTag)) and hasText(label))
        .performScrollTo()
        .performClick()
    waitForIdle()
}

internal fun ComposeContentTestRule.tapBackArrow() {
    onNodeWithContentDescription("Back").performClick()
    waitForIdle()
}

internal class SettingsTestLifecycleOwner : LifecycleOwner {
    val registry: LifecycleRegistry = LifecycleRegistry(this).apply {
        currentState = Lifecycle.State.CREATED
    }
    override val lifecycle: Lifecycle get() = registry
}

/** Settings storage that records writes so autosave counts can be asserted. */
internal class CountingSettingsStorage(initial: Settings) : SettingsStorage {
    @Volatile
    var value: String? = initial.toJsonString()
    @Volatile
    var writes: Int = 0
    override suspend fun read(): String? = value
    override suspend fun write(value: String) {
        this.value = value
        writes++
    }
}
