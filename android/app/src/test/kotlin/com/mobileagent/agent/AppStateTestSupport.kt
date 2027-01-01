// Kotlin - agent/AppStateTestSupport.kt - shared harness for Phase 6 state tests
package com.mobileagent.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mobileagent.app.AppEvents
import com.mobileagent.mcp.McpOAuthTokens
import com.mobileagent.mcp.McpStore
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.Settings
import com.mobileagent.platform.ActivityGateway
import com.mobileagent.platform.ActivityLaunchers
import com.mobileagent.platform.FakeClipboardBackend
import com.mobileagent.platform.FakeCommandBackend
import com.mobileagent.platform.FakePickedFileStore
import com.mobileagent.platform.FakePlatformCipher
import com.mobileagent.platform.FakeRunServiceBackend
import com.mobileagent.platform.FakeTtsBackend
import com.mobileagent.platform.FakeUiBackend
import com.mobileagent.platform.FakeWebBackend
import com.mobileagent.platform.PlatformFacade
import com.mobileagent.storage.AtRestCipher
import com.mobileagent.storage.MemoryStore
import com.mobileagent.storage.RuntimeConfigStore
import com.mobileagent.storage.SettingsStorage
import com.mobileagent.storage.SettingsStore
import com.mobileagent.storage.ThreadStore
import com.mobileagent.tools.McpServerConfig
import com.mobileagent.tools.McpToolSchema
import com.mobileagent.tools.ToolProvider
import com.mobileagent.tools.ToolRegistry
import com.mobileagent.tools.minimalTools
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.nio.file.Files

class FakeAppStatePlatform : AppStatePlatform {
    var capabilitiesResult: Map<String, Any?> = mapOf(
        "platform" to "android",
        "screenControl" to true,
        "apps" to true,
        "browser" to true,
    )
    var allFilesResult: Boolean = true
    var accessibility: Map<String, Boolean> =
        mapOf("enabled" to true, "connected" to true)
    /** Optional queue consumed before [accessibility]. */
    val accessibilitySequence = ArrayDeque<Map<String, Boolean>>()
    var fixAccessibilityResult: Boolean = true
    var fixCalls: Int = 0
    var deviceInfoResult: Map<String, Any?> =
        mapOf("media" to true, "notifications" to true, "model" to "test")
    var calendarAccessResult: Boolean = true
    var promptResult: String? = null
    var throwAll: Boolean = false
    val calls = mutableListOf<String>()
    val sleepCalls = mutableListOf<Long>()

    override suspend fun capabilities(): Map<String, Any?> {
        calls.add("capabilities")
        if (throwAll) throw IllegalStateException("native bridge unavailable")
        return capabilitiesResult
    }

    override suspend fun allFiles(): Boolean {
        calls.add("allFiles")
        if (throwAll) throw IllegalStateException("native bridge unavailable")
        return allFilesResult
    }

    override suspend fun accessibilityStatus(): Map<String, Boolean> {
        calls.add("accessibilityStatus")
        if (throwAll) throw IllegalStateException("native bridge unavailable")
        return if (accessibilitySequence.isNotEmpty()) {
            accessibilitySequence.removeFirst()
        } else {
            accessibility
        }
    }

    override suspend fun fixAccessibility(): Boolean {
        calls.add("fixAccessibility")
        if (throwAll) throw IllegalStateException("native bridge unavailable")
        fixCalls++
        return fixAccessibilityResult
    }

    override suspend fun deviceInfo(): Map<String, Any?> {
        calls.add("deviceInfo")
        if (throwAll) throw IllegalStateException("native bridge unavailable")
        return deviceInfoResult
    }

    override suspend fun calendarAccess(): Boolean {
        calls.add("calendarAccess")
        if (throwAll) throw IllegalStateException("native bridge unavailable")
        return calendarAccessResult
    }

    override suspend fun takePrompt(): String? {
        calls.add("takePrompt")
        if (throwAll) throw IllegalStateException("native bridge unavailable")
        val value = promptResult
        promptResult = null
        return value
    }

    val speechQueue = ArrayDeque<Result<String>>()
    var speechHandler: (suspend (Int) -> String)? = null
    var cancelSpeechCalls: Int = 0

    override suspend fun listenForSpeech(timeoutMs: Int): String {
        calls.add("listenForSpeech")
        if (throwAll) throw IllegalStateException("native bridge unavailable")
        speechHandler?.let { return it(timeoutMs) }
        if (speechQueue.isNotEmpty()) {
            return speechQueue.removeFirst().getOrThrow()
        }
        throw IllegalStateException("Nothing was recognised.")
    }

    override fun cancelSpeech() {
        cancelSpeechCalls++
        calls.add("cancelSpeech")
    }
}

class MemorySettingsStorage : SettingsStorage {
    var value: String? = null
    override suspend fun read(): String? = value
    override suspend fun write(value: String) {
        this.value = value
    }
}

class MemoryMcpStorage : com.mobileagent.mcp.McpStorage {
    var value: String? = null
    override suspend fun read(): String? = value
    override suspend fun write(value: String) {
        this.value = value
    }
}

class IdentityAtRestCipher : AtRestCipher {
    var failDecrypt = false
    override fun encrypt(plain: String): String = plain
    override fun decrypt(stored: String): String? =
        if (failDecrypt) null else stored
}

object NoopActivityLaunchers : ActivityLaunchers {
    override fun launchPickFile() {}
    override fun launchPickImage(source: String) {}
    override fun launchPermissions(permissions: Array<String>, requestCode: Int) {}
}

class AppHarness(
    val root: File,
    val files: File,
    val events: AppEvents,
    val gateway: ActivityGateway,
    val ui: FakeUiBackend,
    val facade: PlatformFacade,
    val runService: FakeRunServiceBackend,
    val tts: FakeTtsBackend,
    val commands: FakeCommandBackend,
    val threads: ThreadStore,
    val memory: MemoryStore,
    val runtimeConfig: RuntimeConfigStore,
    val settingsStorage: SettingsStorage,
    val settingsStore: SettingsStore,
    val controller: RunController,
    val platform: FakeAppStatePlatform,
    val mcpStore: McpStore,
    val mcpStorage: MemoryMcpStorage,
    val app: AppState,
    val scope: CoroutineScope,
) {
    fun cleanup() {
        root.deleteRecursively()
    }
}

fun buildAppHarness(
    scope: CoroutineScope,
    engine: RunEngine? = null,
    settingsStorage: SettingsStorage = MemorySettingsStorage(),
    modelsLoader: (suspend (Settings) -> List<ModelInfo>)? = null,
    permissionGate: PermissionGate = PermissionGate.shared,
    platform: FakeAppStatePlatform = FakeAppStatePlatform(),
    tools: ToolProvider? = null,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    nowMs: () -> Long = { System.currentTimeMillis() },
    mcpDiscover: (suspend (McpServerConfig) -> List<McpToolSchema>)? = null,
    mcpSignIn: (suspend (String, String, List<String>, Boolean) -> McpOAuthTokens)? = null,
): AppHarness {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val root = Files.createTempDirectory("app_state_test").toFile()
    val files = File(root, "files").apply { mkdirs() }
    val events = AppEvents()
    val gateway = ActivityGateway(events, mainDispatcher = Dispatchers.Unconfined)
    val ui = FakeUiBackend()
    val web = FakeWebBackend()
    val commands = FakeCommandBackend()
    val runService = FakeRunServiceBackend()
    val tts = FakeTtsBackend()
    val facade = PlatformFacade(
        appContext = context,
        events = events,
        gateway = gateway,
        ui = ui,
        web = web,
        commands = commands,
        runService = runService,
        cipher = FakePlatformCipher(),
        clipboard = FakeClipboardBackend(),
        pickedFiles = FakePickedFileStore(),
        tts = tts,
        ioDispatcher = Dispatchers.Unconfined,
        mainDispatcher = mainDispatcher,
    )
    val threads = ThreadStore.open(files)
    val memory = MemoryStore(files)
    val runtimeConfig = RuntimeConfigStore(files)
    val settingsStore = SettingsStore(settingsStorage, IdentityAtRestCipher())
    val controller = RunController(
        events = events,
        facade = facade,
        threads = threads,
        settingsStore = settingsStore,
        runtimeConfig = runtimeConfig,
        memoryStore = memory,
        tools = tools ?: ToolRegistry(minimalTools(memory)),
        capabilities = { mapOf("screenControl" to true) },
        deviceInfo = { mapOf("storageRoot" to root.absolutePath) },
        permissionGate = permissionGate,
        engine = engine,
        scope = scope,
        ioDispatcher = Dispatchers.Unconfined,
    )
    val mcpStorage = MemoryMcpStorage()
    val mcpStore = McpStore(mcpStorage, IdentityAtRestCipher())
    val app = AppState(
        controller = controller,
        platform = platform,
        scope = scope,
        mcpStore = mcpStore,
        events = events,
        modelsLoader = modelsLoader ?: { settings ->
            com.mobileagent.llm.LlmClient(settings).modelsDetailed()
        },
        nowMs = nowMs,
        sleep = { ms -> platform.sleepCalls.add(ms) },
        mcpDiscover = mcpDiscover,
        mcpSignIn = mcpSignIn,
    )
    return AppHarness(
        root = root,
        files = files,
        events = events,
        gateway = gateway,
        ui = ui,
        facade = facade,
        runService = runService,
        tts = tts,
        commands = commands,
        threads = threads,
        memory = memory,
        runtimeConfig = runtimeConfig,
        settingsStorage = settingsStorage,
        settingsStore = settingsStore,
        controller = controller,
        platform = platform,
        mcpStore = mcpStore,
        mcpStorage = mcpStorage,
        app = app,
        scope = scope,
    )
}
