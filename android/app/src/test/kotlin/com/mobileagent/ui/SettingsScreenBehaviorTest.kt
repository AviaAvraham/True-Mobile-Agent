// Kotlin - ui/SettingsScreenBehaviorTest.kt - Phase 7c Settings behaviour:
// autosave debounce/flush, restore defaults, provider switching, connection
// test copy (FakeLlmServer), MCP add/edit/toggle/error/remove, Google
// connect/donor/client-id dialog, Termux/Shizuku sheets, memory editor,
// runtime overrides, screen-loop measurement, model picker search/error,
// grant errors and explain-sheet copy.
package com.mobileagent.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.mobileagent.agent.FakeAppStatePlatform
import com.mobileagent.llm.LlmException
import com.mobileagent.mcp.McpOAuthTokens
import com.mobileagent.mcp.baselineMcpServers
import com.mobileagent.mcp.baselineScopesFor
import com.mobileagent.mcp.kDefaultGoogleOAuthClientId
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.Settings
import com.mobileagent.support.FakeLlmServer
import com.mobileagent.tools.McpException
import com.mobileagent.tools.McpServerConfig
import com.mobileagent.tools.McpToolSchema
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h1600dp-mdpi")
class SettingsScreenBehaviorTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        appOrientation.setter = {}
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        scope.cancel()
        appOrientation.setter = null
        appOrientation.reset()
        AppRouteObserver.resetForTests()
    }

    // ---- autosave queue + flush --------------------------------------------

    @Test
    fun autosaveDebouncesBurstAndBackFlushesPending() {
        val storage = CountingSettingsStorage(
            Settings(provider = "opencode", model = "m", onboarded = true),
        )
        // load writes nothing; a single read hydrates the controller.
        assertEquals(0, storage.writes)
        val h = settingsHarness(scope, settingsStorage = storage, load = true)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_model")

            composeRule.replaceText("settings_api_key", "typed-key")
            composeRule.mainClock.advanceTimeBy(700)
            composeRule.waitForIdle()
            composeRule.waitUntil(3_000) { h.app.settings.value.apiKey == "typed-key" }
            assertEquals(1, storage.writes)
            assertTrue(storage.value!!.contains("typed-key"))

            // Typing then leaving the subpage flushes the pending debounce
            // immediately (no second save after the timer would have fired).
            composeRule.replaceText("settings_api_key", "flushed-key")
            composeRule.onNodeWithContentDescription("Back").performClick()
            composeRule.waitForIdle()
            composeRule.waitUntil(3_000) { h.app.settings.value.apiKey == "flushed-key" }
            assertEquals(2, storage.writes)
            assertTrue(storage.value!!.contains("flushed-key"))

            composeRule.mainClock.advanceTimeBy(700)
            composeRule.waitForIdle()
            assertEquals(2, storage.writes)
        } finally {
            h.cleanup()
        }
    }

    // ---- restore defaults ---------------------------------------------------

    @Test
    fun restoreDefaultsKeepsKeysMemoryMcpAndResetsFieldsAfterConfirm() {
        val original = Settings(
            provider = "openrouter",
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "typed-key",
            keys = mapOf("openrouter" to "saved-key"),
            model = "custom/model",
            temperature = 0.3,
            maxTokens = 900,
            maxSteps = 7,
            stream = false,
            allowWrites = false,
            confirmDestructive = false,
            permissionMode = PermissionMode.UNRESTRICTED,
            classifierModel = "cm",
            showToolDetails = true,
            onboarded = true,
            systemPrompt = "custom prompt",
            fallbackModels = listOf("f1", "f2"),
        )
        val servers = listOf(
            McpServerConfig(id = "s1", name = "One", endpoint = "https://mcp.example.com/mcp"),
        )
        val h = settingsHarness(
            scope,
            settings = original,
            memoryText = "remember this",
            mcpServers = servers,
        )
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_about")

            composeRule.onNodeWithTag("settings_restore_defaults").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Restore default settings?").assertExists()
            composeRule.onNodeWithText(
                "Provider, model, behaviour, permission mode, step limits and the " +
                    "extra system prompt go back to defaults.\n\n" +
                    "Kept: your API keys, memory, MCP servers, permissions and chats.",
            ).assertExists()
            composeRule.onNodeWithTag("restore_cancel").performClick()
            composeRule.waitForIdle()
            assertEquals("openrouter", h.app.settings.value.provider)

            composeRule.onNodeWithTag("settings_restore_defaults").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("restore_confirm").performClick()
            composeRule.waitUntil(4_000) {
                h.app.settings.value.provider == Settings().provider &&
                    h.app.settings.value.classifierModel == ""
            }
            composeRule.waitForText("Settings restored to defaults")

            val next = h.app.settings.value
            assertEquals(mapOf("openrouter" to "saved-key"), next.keys)
            assertEquals("remember this", h.app.memory.value)
            assertEquals(servers, h.app.mcpServers.value)
            assertEquals(Settings().provider, next.provider)
            assertEquals(Settings.defaultBaseUrl, next.baseUrl)
            assertEquals(Settings.defaultModel, next.model)
            assertNull(next.temperature)
            assertNull(next.maxTokens)
            assertEquals(0, next.maxSteps)
            assertTrue(next.stream)
            assertTrue(next.allowWrites)
            assertTrue(next.confirmDestructive)
            assertEquals(PermissionMode.MANUAL, next.permissionMode)
            assertEquals("", next.classifierModel)
            assertFalse(next.showToolDetails)
            assertEquals("", next.systemPrompt)
            assertEquals(emptyList<String>(), next.fallbackModels)

            // Controllers were reseeded: the Model page shows defaults and the
            // removed provider controls are gone.
            composeRule.tapBackArrow()
            composeRule.openCategory("category_model")
            assertEquals(Settings.defaultBaseUrl, composeRule.fieldText("settings_base_url"))
            composeRule.onAllNodesWithTag("settings_model").assertCountEquals(0)
            composeRule.onAllNodesWithTag("settings_fallback").assertCountEquals(0)
            composeRule.onAllNodesWithTag("settings_temperature").assertCountEquals(0)
            composeRule.onAllNodesWithTag("settings_max_tokens").assertCountEquals(0)
            composeRule.onNodeWithTag("settings_classifier_model").performScrollTo()
            assertEquals("", composeRule.fieldText("settings_classifier_model"))
        } finally {
            h.cleanup()
        }
    }

    // ---- provider switching -------------------------------------------------

    @Test
    fun providerSwitchSeedsFieldsAndStoresLeavingKeyAtomically() {
        val opencode = ProviderPreset.opencode
        val openrouter = ProviderPreset.openrouter
        val settings = Settings(
            provider = "opencode",
            baseUrl = opencode.baseUrl,
            model = opencode.model ?: "qwen3.8-flash",
            onboarded = true,
        )
        val h = settingsHarness(scope, settings = settings)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_model")

            composeRule.replaceText("settings_api_key", "secret-opencode")
            composeRule.onNodeWithTag("provider_openrouter").performClick()
            composeRule.waitUntil(3_000) { h.app.settings.value.provider == "openrouter" }
            var saved = h.app.settings.value
            assertEquals("secret-opencode", saved.keys["opencode"])
            assertEquals(openrouter.baseUrl, saved.baseUrl)
            assertEquals(openrouter.model, saved.model)
            assertEquals("", saved.apiKey)
            assertEquals("", composeRule.fieldText("settings_api_key"))
            assertEquals("", saved.classifierModel)

            composeRule.replaceText("settings_api_key", "secret-openrouter")
            composeRule.onNodeWithTag("provider_opencode").performClick()
            composeRule.waitUntil(3_000) { h.app.settings.value.provider == "opencode" }
            saved = h.app.settings.value
            assertEquals("secret-openrouter", saved.keys["openrouter"])
            assertEquals("secret-opencode", saved.keys["opencode"])
            assertEquals("secret-opencode", saved.apiKey)
            assertEquals(opencode.baseUrl, saved.baseUrl)
            assertEquals(opencode.model, saved.model)
            assertEquals(emptyList<String>(), saved.fallbackModels)

            // Custom keeps typed base URL and the current model because the
            // preset carries none.
            composeRule.replaceText("settings_base_url", "https://custom.example/v1")
            composeRule.onNodeWithTag("provider_custom").performClick()
            composeRule.waitUntil(3_000) { h.app.settings.value.provider == "custom" }
            saved = h.app.settings.value
            assertEquals("https://custom.example/v1", saved.baseUrl)
            assertEquals(opencode.model, saved.model)
            assertEquals(emptyList<String>(), saved.fallbackModels)
        } finally {
            h.cleanup()
        }
    }

    // ---- test connection (FakeLlmServer) -----------------------------------

    @Test
    fun testConnectionShowsSuccessAndErrorCopy() {
        val server = FakeLlmServer()
        val baseUrl = server.start()
        try {
            server.modelsBody = """{"data":[{"id":"m2","name":"Model Two"},{"id":"m1","name":"Model One"}]}"""
            val settings = Settings(
                provider = "custom",
                baseUrl = baseUrl,
                apiKey = "k",
                model = "m1",
                onboarded = true,
            )
            val h = settingsHarness(scope, settings = settings)
            try {
                composeRule.showSettings(h.app)
                composeRule.openCategory("category_model")

                composeRule.onNodeWithTag("settings_test_button").performClick()
                composeRule.waitForText("Connected. 2 models available, including Model One.")
                composeRule.onNodeWithText("Connected. 2 models available, including Model One.")
                    .assertIsDisplayed()

                server.modelsStatus = 500
                server.modelsBody = "upstream exploded"
                composeRule.onNodeWithTag("settings_test_button").performClick()
                composeRule.waitForText("HTTP 500 — upstream exploded")
                composeRule.onNodeWithText("HTTP 500 — upstream exploded").assertIsDisplayed()

                server.modelsStatus = 200
                server.modelsBody = """{"data":[]}"""
                composeRule.onNodeWithTag("settings_test_button").performClick()
                composeRule.waitForText("Reached the provider but it listed no models.")
                assertEquals(3, server.modelRequests.size)
            } finally {
                h.cleanup()
            }
        } finally {
            server.close()
        }
    }

    // ---- classifier picker: load error / retry / search / select ------------

    @Test
    fun classifierPickerLoadsErrorRetriesFiltersAndPicks() {
        var fail = true
        var calls = 0
        val loader: suspend (Settings) -> List<ModelInfo> = {
            calls++
            if (fail) throw LlmException("provider unreachable")
            listOf(
                ModelInfo(id = "model-a", name = "Alpha Model"),
                ModelInfo(id = "model-b", name = "Beta"),
                ModelInfo(id = "embed", name = "Embed", kind = "embedding"),
            )
        }
        val h = settingsHarness(
            scope,
            settings = Settings(provider = "opencode", model = "old-model", onboarded = true),
            modelsLoader = loader,
        )
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_model")
            composeRule.onNodeWithContentDescription("Pick classifier model from provider")
                .performScrollTo()
                .performClick()
            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithText("provider unreachable")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, calls)
            composeRule.onNodeWithText("provider unreachable").assertExists()

            fail = false
            composeRule.onNodeWithTag("model_sheet_reload").performClick()
            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithText("Alpha Model").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(2, calls)
            composeRule.onAllNodesWithText("Embed").assertCountEquals(0)

            composeRule.onNodeWithTag("model_sheet_search").performTextInput("beta")
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Beta").assertExists()
            composeRule.onAllNodesWithText("Alpha Model").assertCountEquals(0)

            composeRule.onNodeWithTag("model_row_model-b").performClick()
            composeRule.waitForIdle()
            composeRule.waitUntil(3_000) { h.app.settings.value.classifierModel == "model-b" }
            composeRule.onAllNodesWithTag("model_sheet").assertCountEquals(0)
            assertEquals("old-model", h.app.settings.value.model)
            composeRule.onNodeWithTag("settings_classifier_model").performScrollTo()
            assertEquals("model-b", composeRule.fieldText("settings_classifier_model"))
        } finally {
            h.cleanup()
        }
    }

    // ---- MCP custom servers --------------------------------------------------

    @Test
    fun mcpAddEditToggleErrorAndRemoveWithFakeDiscovery() {
        var discoverError: Throwable? = null
        var discoverCount = 0
        val discover: suspend (McpServerConfig) -> List<McpToolSchema> = {
            discoverCount++
            discoverError?.let { err -> throw err }
            listOf(McpToolSchema(name = "list_messages", description = "List messages"))
        }
        val h = settingsHarness(scope, mcpDiscover = discover)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_connections")
            composeRule.onNodeWithText("No servers connected yet.").assertExists()

            composeRule.onNodeWithTag("mcp_add_custom").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Add MCP server").assertExists()
            composeRule.replaceText("mcp_name", "My Server")
            composeRule.replaceText("mcp_endpoint", "https://mcp.example.com/mcp")
            composeRule.replaceText("mcp_token", "tok")
            composeRule.onNodeWithTag("mcp_dialog_save").performClick()
            composeRule.waitUntil(4_000) {
                h.app.mcpServers.value.singleOrNull()?.tools?.size == 1
            }
            composeRule.waitForText("My Server connected · 1 tools")
            val added = h.app.mcpServers.value.single()
            assertTrue(added.id.startsWith("custom-"))
            assertEquals("My Server", added.name)
            assertEquals("https://mcp.example.com/mcp", added.endpoint)
            assertEquals("tok", added.token)
            assertEquals(1, discoverCount)
            composeRule.onNodeWithText("mcp.example.com · 1 tools").assertExists()
            assertTrue(h.mcpStorage.value != null)
            assertEquals(added, runBlocking { h.mcpStore.load() }.single())

            // Edit: prefilled fields, save updates the stored config.
            composeRule.onNodeWithTag("mcp_edit_${added.id}").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Edit MCP server").assertExists()
            assertEquals("My Server", composeRule.fieldText("mcp_name"))
            assertEquals("https://mcp.example.com/mcp", composeRule.fieldText("mcp_endpoint"))
            composeRule.replaceText("mcp_name", "Renamed")
            composeRule.onNodeWithTag("mcp_dialog_save").performClick()
            composeRule.waitUntil(4_000) {
                h.app.mcpServers.value.singleOrNull()?.name == "Renamed" &&
                    discoverCount == 2
            }
            composeRule.waitForText("Renamed connected · 1 tools")
            assertEquals("Renamed", h.app.mcpServers.value.single().name)

            // Enable switch persists immediately.
            composeRule.onNodeWithTag("mcp_enabled_${added.id}").performScrollTo().performClick()
            composeRule.waitUntil(3_000) { h.app.mcpServers.value.single().enabled == false }
            composeRule.onNodeWithText("mcp.example.com · 1 tools · off").assertExists()

            // Discovery failure stores lastError and shows the snackbar copy.
            discoverError = McpException("handshake failed")
            composeRule.onNodeWithTag("mcp_connect_${added.id}").performScrollTo().performClick()
            composeRule.waitForText("Renamed: handshake failed")
            composeRule.waitUntil(3_000) {
                h.app.mcpServers.value.single().lastError == "handshake failed"
            }
            composeRule.onNodeWithTag("mcp_error_${added.id}")
                .assertTextEquals("handshake failed")
            assertEquals("handshake failed", runBlocking { h.mcpStore.load() }.single().lastError)

            // Remove deletes the server and persists the empty list.
            composeRule.onNodeWithTag("mcp_remove_${added.id}").performScrollTo().performClick()
            composeRule.waitUntil(3_000) { h.app.mcpServers.value.isEmpty() }
            composeRule.waitForText("Renamed removed")
            composeRule.onNodeWithText("No servers connected yet.").assertExists()
            assertTrue(runBlocking { h.mcpStore.load() }.isEmpty())
        } finally {
            h.cleanup()
        }
    }

    // ---- Google Workspace connect -------------------------------------------

    @Test
    fun googleConnectAppliesSharedTokenAndConnectsTools() {
        val signInCalls = mutableListOf<GoogleSignInCall>()
        val signIn: suspend (String, String, List<String>, Boolean) -> McpOAuthTokens =
            { clientId, clientSecret, scopes, androidRedirect ->
                signInCalls.add(GoogleSignInCall(clientId, clientSecret, scopes, androidRedirect))
                McpOAuthTokens(
                    accessToken = "tok",
                    refreshToken = "ref",
                    expiryMs = 777L,
                    scopes = listOf(
                        "https://www.googleapis.com/auth/gmail.modify",
                        "https://www.googleapis.com/auth/drive",
                    ),
                )
            }
        val discover: suspend (McpServerConfig) -> List<McpToolSchema> = { server ->
            listOf(McpToolSchema(name = "tool_${server.id}", description = "d"))
        }
        val h = settingsHarness(scope, mcpDiscover = discover, mcpSignIn = signIn)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_connections")
            composeRule.tapGoogleAction("Connect")
            composeRule.waitUntil(4_000) { h.app.mcpServers.value.size == 2 }
            composeRule.waitForText("Google connected · 2 services, 2 tools")

            assertEquals(1, signInCalls.size)
            val call = signInCalls.single()
            assertEquals(kDefaultGoogleOAuthClientId, call.clientId)
            assertEquals("", call.clientSecret)
            assertTrue(call.androidRedirect)
            assertEquals(
                baselineScopesFor(baselineMcpServers.map { it.endpoint }.toSet()),
                call.scopes,
            )

            val servers = h.app.mcpServers.value
            assertEquals(setOf("Gmail", "Drive"), servers.map { it.name }.toSet())
            for (server in servers) {
                assertEquals("tok", server.token)
                assertEquals("ref", server.refreshToken)
                assertEquals(kDefaultGoogleOAuthClientId, server.clientId)
                assertEquals("", server.clientSecret)
                assertEquals(777L, server.accessExpiryMs)
                assertEquals(
                    listOf(
                        "https://www.googleapis.com/auth/gmail.modify",
                        "https://www.googleapis.com/auth/drive",
                    ),
                    server.scopes,
                )
                assertEquals(1, server.tools.size)
                assertTrue(server.enabled)
            }
            composeRule.onNodeWithText("2 services · 2 tools").assertExists()
            composeRule.onNodeWithContentDescription("Google Workspace: granted").assertExists()
            composeRule.onNode(
                hasAnyAncestor(hasTestTag("mcp_google_row")) and hasText("Reconnect"),
            ).assertExists()

            // Expanding the group lists the individual server tiles.
            composeRule.onNodeWithTag("mcp_google_group").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Gmail").assertExists()
            composeRule.onNodeWithText("Drive").assertExists()
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun googleConnectShowsFailureNoUsableAccessAndPartialErrors() {
        var mode = "fail"
        val signIn: suspend (String, String, List<String>, Boolean) -> McpOAuthTokens =
            { _, _, _, _ ->
                when (mode) {
                    "fail" -> throw McpException("access_denied")
                    "none" -> McpOAuthTokens(
                        accessToken = "tok",
                        refreshToken = "ref",
                        expiryMs = 1L,
                        scopes = listOf("https://www.googleapis.com/auth/unknown"),
                    )
                    else -> McpOAuthTokens(
                        accessToken = "tok-partial",
                        refreshToken = "ref-partial",
                        expiryMs = 2L,
                        scopes = listOf("https://www.googleapis.com/auth/gmail.modify"),
                    )
                }
            }
        val discover: suspend (McpServerConfig) -> List<McpToolSchema> = { server ->
            if (server.name == "Gmail" && mode == "partial") {
                throw McpException("handshake failed")
            }
            listOf(McpToolSchema(name = "tool", description = "d"))
        }
        val h = settingsHarness(scope, mcpDiscover = discover, mcpSignIn = signIn)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_connections")

            composeRule.tapGoogleAction("Connect")
            composeRule.waitForText("Google sign-in failed: access_denied")
            assertTrue(h.app.mcpServers.value.isEmpty())

            mode = "none"
            composeRule.tapGoogleAction("Connect")
            composeRule.waitForText("Google granted no usable access — nothing connected")
            assertTrue(h.app.mcpServers.value.isEmpty())

            mode = "partial"
            composeRule.tapGoogleAction("Connect")
            composeRule.waitForText("Google connected with errors · 1 service(s) failed — see list")
            val servers = h.app.mcpServers.value
            assertEquals(1, servers.size)
            assertEquals("Gmail", servers.single().name)
            assertEquals("handshake failed", servers.single().lastError)
            assertEquals("tok-partial", servers.single().token)
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun manualGoogleSignInAsksClientIdDialogAndPersistsTokens() {
        val server = McpServerConfig(
            id = "g1",
            name = "Gmail custom",
            endpoint = "https://custommcp.googleapis.com/mcp/v1",
            clientId = "my-client.apps.googleusercontent.com",
            clientSecret = "",
            enabled = true,
        )
        val calls = mutableListOf<GoogleSignInCall>()
        val signIn: suspend (String, String, List<String>, Boolean) -> McpOAuthTokens =
            { clientId, clientSecret, scopes, androidRedirect ->
                calls.add(GoogleSignInCall(clientId, clientSecret, scopes, androidRedirect))
                McpOAuthTokens("tok2", "ref2", 999L, listOf("x"))
            }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val discover: suspend (McpServerConfig) -> List<McpToolSchema> = {
            gate.await()
            listOf(McpToolSchema(name = "tool", description = "d"))
        }
        val h = settingsHarness(
            scope,
            mcpServers = listOf(server),
            mcpDiscover = discover,
            mcpSignIn = signIn,
        )
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_connections")
            composeRule.onNodeWithTag("mcp_signin_g1").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Sign in to Gmail custom").assertExists()

            composeRule.onNodeWithTag("client_id").performScrollTo()
            composeRule.onNodeWithTag("client_id").performTextClearance()
            composeRule.onNodeWithTag("client_id_continue").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("client_id_error").assertTextEquals("Paste the Client ID first")
            composeRule.onNodeWithText("Sign in to Gmail custom").assertExists()

            composeRule.onNodeWithTag("client_id").performTextInput("my-client.apps.googleusercontent.com")
            composeRule.onNodeWithTag("client_secret").performTextInput("GOCSPX-secret")
            composeRule.onNodeWithTag("client_id_continue").performClick()
            composeRule.waitUntil(4_000) { calls.size == 1 }
            composeRule.waitForText("Gmail custom signed in")
            val call = calls.single()
            assertEquals("my-client.apps.googleusercontent.com", call.clientId)
            assertEquals("GOCSPX-secret", call.clientSecret)
            assertEquals(listOf("https://www.googleapis.com/auth/calendar"), call.scopes)
            assertFalse(call.androidRedirect)

            gate.complete(Unit)
            composeRule.waitUntil(4_000) {
                h.app.mcpServers.value.single().tools.size == 1
            }
            val stored = h.app.mcpServers.value.single()
            assertEquals("tok2", stored.token)
            assertEquals("ref2", stored.refreshToken)
            assertEquals(999L, stored.accessExpiryMs)
            assertEquals("GOCSPX-secret", stored.clientSecret)
            assertEquals(1, stored.tools.size)
            composeRule.waitForText("Gmail custom connected · 1 tools")
        } finally {
            h.cleanup()
        }
    }

    // ---- Termux / Shizuku sheets -------------------------------------------

    @Test
    fun termuxAndShizukuSheetsShowExactCopyAndOpenTermux() {
        val platform = settingsPlatform(
            device = mapOf("termux" to false, "shizuku" to false),
        )
        val opened = mutableListOf<String>()
        var failOpen = false
        val bridge = UiBridge(
            openApp = { pkg ->
                opened.add(pkg)
                if (failOpen) throw IllegalStateException("no termux")
                mapOf("ok" to true)
            },
        )
        val h = settingsHarness(scope, platform = platform)
        try {
            composeRule.showSettings(h.app, bridge)
            composeRule.openCategory("category_phone_access")
            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithText("recommended").fetchSemanticsNodes().isNotEmpty()
            }

            composeRule.tapRowAction("tools_row_termux", "recommended")
            composeRule.onNodeWithTag("termux_sheet").assertExists()
            composeRule.onNodeWithText("Not installed.").assertExists()
            composeRule.onNodeWithText("SETUP").assertExists()
            composeRule.onNodeWithText(
                "1. Install Termux from F-Droid and open it once.\n" +
                    "2. In Termux, allow external apps:",
            ).assertExists()
            composeRule.onNodeWithText(
                "echo \"allow-external-apps=true\" >> ~/.termux/termux.properties",
            ).assertExists()
            composeRule.onNodeWithText(
                "3. The first shell command asks Android for the Run commands permission.",
            ).assertExists()
            composeRule.onAllNodesWithTag("termux_open_app").assertCountEquals(0)
            composeRule.runOnUiThread {
                composeRule.activity.onBackPressedDispatcher.onBackPressed()
            }
            composeRule.waitForIdle()
            composeRule.onAllNodesWithTag("termux_sheet").assertCountEquals(0)

            composeRule.tapRowAction("tools_row_shizuku", "not installed")
            composeRule.onNodeWithTag("shizuku_sheet").assertExists()
            composeRule.onNodeWithText("Not installed.").assertExists()
            composeRule.onNodeWithText(
                "Apps that use Shizuku get adb-shell powers without root: " +
                    "silent installs, permission grants, appop and settings " +
                    "changes for other apps.",
            ).assertExists()
            composeRule.onNodeWithText(
                "Mobile Agent only detects it here; it does not use Shizuku itself.",
            ).assertExists()
            composeRule.runOnUiThread {
                composeRule.activity.onBackPressedDispatcher.onBackPressed()
            }
            composeRule.waitForIdle()
            composeRule.onAllNodesWithTag("shizuku_sheet").assertCountEquals(0)

            // Installed but not ready yet.
            platform.deviceInfoResult = mapOf(
                "media" to false,
                "notifications" to false,
                "termux" to true,
                "termuxReady" to false,
                "shizuku" to false,
            )
            runBlocking { h.app.refreshPermissions() }
            composeRule.waitForIdle()
            composeRule.tapRowAction("tools_row_termux", "set up")
            composeRule.onNodeWithTag("termux_sheet").assertExists()
            composeRule.onNodeWithText("Installed, but Mobile Agent cannot run commands yet.")
                .assertExists()
            composeRule.runOnUiThread {
                composeRule.activity.onBackPressedDispatcher.onBackPressed()
            }
            composeRule.waitForIdle()

            // Ready + Shizuku detected.
            platform.deviceInfoResult = mapOf(
                "media" to false,
                "notifications" to false,
                "termux" to true,
                "termuxReady" to true,
                "shizuku" to true,
            )
            runBlocking { h.app.refreshPermissions() }
            composeRule.waitForIdle()
            composeRule.tapRowAction("tools_row_shizuku", "detected")
            composeRule.onNodeWithTag("shizuku_sheet").assertExists()
            composeRule.onNodeWithText("Detected on this phone.").assertExists()
            composeRule.runOnUiThread {
                composeRule.activity.onBackPressedDispatcher.onBackPressed()
            }
            composeRule.waitForIdle()

            composeRule.tapRowAction("tools_row_termux", "ready")
            composeRule.onNodeWithTag("termux_sheet").assertExists()
            composeRule.onNodeWithText(
                "Ready: the agent can run shell commands, Python and git on this phone.",
            ).assertExists()
            composeRule.onAllNodesWithText("SETUP").assertCountEquals(0)
            composeRule.onNodeWithTag("termux_open_app").performClick()
            composeRule.waitForIdle()
            assertEquals(listOf("com.termux"), opened)
            composeRule.onAllNodesWithTag("termux_sheet").assertCountEquals(0)

            failOpen = true
            composeRule.tapRowAction("tools_row_termux", "ready")
            composeRule.onNodeWithTag("termux_open_app").performClick()
            composeRule.waitForText("Could not open Termux: no termux")
        } finally {
            h.cleanup()
        }
    }

    // ---- memory editor ------------------------------------------------------

    @Test
    fun memoryEditorSavesThroughSetMemoryAndTracksCounter() {
        val h = settingsHarness(scope, memoryText = "original note", load = true)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_behaviour")
            composeRule.onNodeWithTag("settings_memory").performScrollTo()
            assertEquals("original note", composeRule.fieldText("settings_memory"))
            composeRule.onNodeWithTag("settings_memory_counter").assertTextEquals(
                "13 of 12000 characters · loaded into every session",
            )

            composeRule.replaceText("settings_memory", "new memory note")
            composeRule.onNodeWithTag("settings_memory_counter").assertTextEquals(
                "15 of 12000 characters · loaded into every session",
            )
            composeRule.onNodeWithTag("settings_memory_save").performScrollTo().performClick()
            composeRule.waitUntil(3_000) { h.app.memory.value == "new memory note" }
            composeRule.waitForText("Memory saved")
            assertEquals("new memory note", h.memory.read())

            runBlocking { h.app.setMemory("external note") }
            composeRule.waitUntil(3_000) {
                composeRule.fieldText("settings_memory") == "external note"
            }
        } finally {
            h.cleanup()
        }
    }

    // ---- about: overrides, version, tools, screen loop ---------------------

    @Test
    fun aboutShowsVersionToolsAndRuntimeOverridesAndClearsThem() {
        val platform = settingsPlatform(
            device = mapOf("versionName" to "2.0.0"),
        ).apply {
            capabilitiesResult = mapOf(
                "screenControl" to true,
                "apps" to true,
                "browser" to false,
            )
        }
        val h = settingsHarness(
            scope,
            platform = platform,
            runtimeOverrides = mapOf("maxSteps" to JsonPrimitive(3)),
        )
        try {
            runBlocking { h.app.refresh() }
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_about")

            composeRule.onNodeWithText("Mobile Agent 2.0.0").assertExists()
            composeRule.onNodeWithTag("settings_tools_line")
                .assertTextEquals("Tools: screenControl, apps")
            composeRule.onNodeWithTag("settings_overrides_line")
                .assertTextEquals("Runtime overrides: maxSteps")
            composeRule.onNodeWithText(
                "Keys and chats stay on this device. Everything the model sees " +
                    "is what you or the tools send to the provider you configured.",
            ).assertExists()

            composeRule.onNodeWithTag("settings_clear_overrides")
                .performScrollTo()
                .performClick()
            composeRule.waitUntil(3_000) { h.app.runtimeOverrides.value.isEmpty() }
            composeRule.waitForText("Runtime overrides cleared")
            composeRule.onNodeWithTag("settings_overrides_line")
                .assertTextEquals("No runtime overrides.")
            composeRule.onAllNodesWithTag("settings_clear_overrides").assertCountEquals(0)
            assertTrue(h.runtimeConfig.read().isEmpty())
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun screenLoopMeasuresThroughBridgeAndShowsFailureCopy() {
        val runStepsCalls = mutableListOf<String>()
        var failing = false
        val bridge = UiBridge(
            runSteps = { steps ->
                runStepsCalls.add(steps)
                if (failing) throw IllegalStateException("bridge down")
                """{"steps":3,"totalMs":420}"""
            },
        )
        val h = settingsHarness(scope)
        try {
            composeRule.showSettings(h.app, bridge)
            composeRule.openCategory("category_about")
            composeRule.onNodeWithText("Not measured yet.").assertExists()

            composeRule.onNodeWithTag("settings_measure").performScrollTo().performClick()
            composeRule.waitUntil(3_000) {
                composeRule.nodeText("settings_loop_result").startsWith(
                    "3 steps · 420 ms in the bridge · ",
                )
            }
            val result = composeRule.nodeText("settings_loop_result")
            assertTrue(result.endsWith(" ms round trip"))
            assertEquals(
                "[{\"op\":\"find\",\"text\":\"a\",\"optional\":true}," +
                    "{\"op\":\"swipe\",\"x1\":540,\"y1\":1500,\"x2\":540,\"y2\":800," +
                    "\"durationMs\":220,\"optional\":true}," +
                    "{\"op\":\"sleep\",\"ms\":250}," +
                    "{\"op\":\"find\",\"text\":\"a\",\"optional\":true}]",
                runStepsCalls.single(),
            )

            failing = true
            composeRule.onNodeWithTag("settings_measure").performScrollTo().performClick()
            composeRule.waitUntil(3_000) {
                composeRule.nodeText("settings_loop_result") == "Failed: bridge down"
            }
            assertEquals(2, runStepsCalls.size)
        } finally {
            h.cleanup()
        }
    }

    // ---- grant errors + explain sheet copy ----------------------------------

    @Test
    fun alreadyGrantedShowsSnackbar() {
        val platform = settingsPlatform(allFiles = true)
        val h = settingsHarness(scope, platform = platform)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_phone_access")
            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithContentDescription("All files access: granted")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.tapRowAction("perm_row_all_files", "granted")
            composeRule.waitForText("All files access is already granted")
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun grantBridgeFailureShowsGrantFailedSnackbar() {
        val failingBridge = UiBridge(
            requestMedia = { throw IllegalStateException("denied") },
        )
        val h = settingsHarness(scope)
        try {
            composeRule.showSettings(h.app, failingBridge)
            composeRule.openCategory("category_phone_access")
            composeRule.onNode(hasAnyAncestor(hasTestTag("perm_row_media")) and hasText("grant"))
                .performScrollTo()
                .performClick()
            composeRule.waitForText("Grant failed: denied")
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun explainSheetCopyButtonCopiesAdbLineAndResets() {
        val platform = settingsPlatform()
        val calls = mutableListOf<String>()
        val bridge = UiBridge(requestNotifications = { calls.add("requestNotifications") })
        val clipboard = FakeClipboard()
        val h = settingsHarness(scope, platform = platform)
        try {
            composeRule.showSettings(h.app, bridge, clipboard = clipboard)
            composeRule.openCategory("category_phone_access")
            composeRule.tapRowAction("perm_row_notifications", "grant")
            composeRule.waitUntil(3_000) { calls.contains("requestNotifications") }
            h.app.permDialogAnswered(false)
            composeRule.waitForText("Notifications are still off")

            val adb = "adb shell pm grant com.mobileagent android.permission.POST_NOTIFICATIONS"
            composeRule.onNodeWithText(adb).assertExists()
            composeRule.onNodeWithText("BY HAND").assertExists()
            composeRule.onNodeWithText("FROM A COMPUTER").assertExists()
            composeRule.onNodeWithTag("adb_copy").performClick()
            composeRule.waitForIdle()
            assertEquals(adb, clipboard.written.last())
            composeRule.onNodeWithText("Copied").assertExists()

            composeRule.mainClock.advanceTimeBy(2100)
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Copy").assertExists()

            // Back closes the sheet.
            composeRule.runOnUiThread {
                composeRule.activity.onBackPressedDispatcher.onBackPressed()
            }
            composeRule.waitForIdle()
            composeRule.onAllNodesWithTag("permission_explain_sheet").assertCountEquals(0)
        } finally {
            h.cleanup()
        }
    }
}

private data class GoogleSignInCall(
    val clientId: String,
    val clientSecret: String,
    val scopes: List<String>,
    val androidRedirect: Boolean,
)

private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.tapGoogleAction(label: String) {
    onNode(hasAnyAncestor(hasTestTag("mcp_google_row")) and hasText(label))
        .performScrollTo()
        .performClick()
    waitForIdle()
}
