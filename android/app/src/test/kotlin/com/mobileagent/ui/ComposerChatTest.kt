// Kotlin - ui/ComposerChatTest.kt - ChatContent integration for Phase 7b:
// attach menu (camera/photos/files/location), dictation, drafts, queueing,
// queued chips, edit banner and the model sheet host.
package com.mobileagent.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import com.mobileagent.agent.ChatState
import com.mobileagent.agent.MemorySettingsStorage
import com.mobileagent.agent.QueuedMessage
import com.mobileagent.agent.buildAppHarness
import com.mobileagent.model.Attachment
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.Role
import com.mobileagent.model.Settings
import com.mobileagent.model.formatLocationSnippet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class ComposerChatTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun inputText(): String {
        composeRule.waitForIdle()
        val node = composeRule.onNodeWithTag("chat_input").fetchSemanticsNode()
        return node.config[SemanticsProperties.EditableText].text
    }

    private fun chatContent(
        state: ChatState,
        bridge: UiBridge = UiBridge(),
        settings: Settings = Settings(),
        onSend: (String, List<Attachment>) -> Unit = { _, _ -> },
        onStop: () -> Unit = {},
        onQueue: (String, List<Attachment>) -> Unit = { _, _ -> },
        onEditMessage: (String, String, List<Attachment>) -> Unit = { _, _, _ -> },
        onCancelQueued: (Int) -> Unit = {},
    ) {
        composeRule.setContent {
            CompositionLocalProvider(LocalUiBridge provides bridge) {
                TestHarness {
                    ChatContent(
                        state = state,
                        onSend = onSend,
                        onStop = onStop,
                        settings = settings,
                        onQueue = onQueue,
                        onEditMessage = onEditMessage,
                        onCancelQueued = onCancelQueued,
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun attachMenuShowsFourSourcesAndPickingSpinnerBlocksTaps() {
        val gate = CompletableDeferred<Map<String, Any?>?>()
        var calls = 0
        var lastSource = ""
        val bridge = UiBridge(
            pickImage = { source ->
                calls++
                lastSource = source
                gate.await()
            },
        )
        chatContent(ChatState(threadId = "t1"), bridge = bridge)

        composeRule.onNodeWithTag("attach_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Close attach menu").assertExists()
        composeRule.onNodeWithText("Camera").assertExists()
        composeRule.onNodeWithText("Photos").assertExists()
        composeRule.onNodeWithText("Files").assertExists()
        composeRule.onNodeWithText("Location").assertExists()

        composeRule.onNodeWithTag("attach_camera").performClick()
        composeRule.waitForIdle()

        assertEquals(1, calls)
        assertEquals("camera", lastSource)
        composeRule.onNodeWithTag("attach_spinner").assertExists()
        composeRule.onNodeWithTag("attach_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, calls)

        gate.complete(mapOf("base64" to "AQID", "name" to "cam.jpg", "mime" to "image/jpeg"))
        composeRule.runOnIdle { }
        composeRule.waitUntil(3_000) {
            composeRule.onAllNodesWithTag("pending_attachment_0")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithTag("attach_spinner").assertCountEquals(0)
    }

    @Test
    fun photosPickAddsPendingThumbAndRemoveClearsIt() {
        val bridge = UiBridge(
            pickImage = { mapOf("base64" to "AQID", "name" to "gal.jpg", "mime" to "image/jpeg") },
        )
        chatContent(ChatState(threadId = "t1"), bridge = bridge)

        composeRule.onNodeWithTag("attach_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("attach_photos").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("pending_attachment_0").assertExists()
        composeRule.onNodeWithContentDescription("Remove attachment").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("pending_attachment_0").assertCountEquals(0)
    }

    @Test
    fun filesSourceInsertsPathOrAddsImageAttachment() {
        var picked: Map<String, Any?>? = mapOf(
            "path" to "/sdcard/x.txt",
            "mime" to "text/plain",
            "name" to "x.txt",
        )
        var encoded: Map<String, Any?> = mapOf("base64" to "AQID")
        val bridge = UiBridge(
            pickFile = { picked },
            encodeImage = { _, _ -> encoded },
        )
        chatContent(ChatState(threadId = "t1"), bridge = bridge)

        composeRule.onNodeWithTag("attach_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("attach_files").performClick()
        composeRule.waitForIdle()
        assertEquals("/sdcard/x.txt ", inputText())

        // An image picked through Files becomes an attachment and leaves the
        // typed text alone.
        picked = mapOf("path" to "/cache/p.png", "mime" to "image/png", "name" to "p.png")
        encoded = mapOf("base64" to "AQID")
        composeRule.onNodeWithTag("attach_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("attach_files").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("pending_attachment_0").assertExists()
        assertEquals("/sdcard/x.txt ", inputText())
    }

    @Test
    fun locationSourceInsertsSnippetAtEndAndFocusesTheField() {
        val bridge = UiBridge(
            currentLocation = { mapOf("lat" to 32.0852999, "lon" to 34.7817676) },
        )
        chatContent(ChatState(threadId = "t1"), bridge = bridge)

        composeRule.onNodeWithTag("chat_input").performTextInput("where am i")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("attach_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("attach_location").performClick()
        composeRule.waitForIdle()

        val expected = "where am i\n" + formatLocationSnippet(32.0852999, 34.7817676)
        assertEquals(expected, inputText())
        composeRule.onNodeWithTag("chat_input").assertIsFocused()
    }

    @Test
    fun locationFailureShowsExactSnackbar() {
        val bridge = UiBridge(
            currentLocation = { throw SecurityException("Location permission was not granted.") },
        )
        chatContent(ChatState(threadId = "t1"), bridge = bridge)

        composeRule.onNodeWithTag("attach_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("attach_location").performClick()
        composeRule.waitUntil(3_000) {
            composeRule.onAllNodesWithText("Could not get the location: Location permission was not granted.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Could not get the location: Location permission was not granted.")
            .assertIsDisplayed()
    }

    @Test
    fun imageErrorUsesExactSnackbarCopy() {
        val bridge = UiBridge(
            pickImage = { throw IllegalStateException("picker exploded") },
        )
        chatContent(ChatState(threadId = "t1"), bridge = bridge)

        composeRule.onNodeWithTag("attach_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("attach_camera").performClick()
        composeRule.waitUntil(3_000) {
            composeRule.onAllNodesWithText("Could not attach image: picker exploded")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Could not attach image: picker exploded").assertIsDisplayed()
    }

    @Test
    fun fileErrorUsesExactSnackbarCopy() {
        val bridge = UiBridge(
            pickFile = { throw IllegalStateException("file boom") },
        )
        chatContent(ChatState(threadId = "t1"), bridge = bridge)

        composeRule.onNodeWithTag("attach_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("attach_files").performClick()
        composeRule.waitUntil(3_000) {
            composeRule.onAllNodesWithText("Could not attach file: file boom")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Could not attach file: file boom").assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun dictationShowsListeningSpinnerAndInsertsAtCursor() {
        val gate = CompletableDeferred<String>()
        var speechCalls = 0
        val bridge = UiBridge(speech = { speechCalls++; gate.await() })
        chatContent(ChatState(threadId = "t1"), bridge = bridge)

        composeRule.onNodeWithTag("chat_input").performTextInput("ab")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_input")
            .performTextInputSelection(TextRange(1))
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("mic_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("mic_spinner", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithContentDescription("Listening").assertExists()
        // Listening ignores a second tap.
        composeRule.onNodeWithTag("mic_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, speechCalls)

        gate.complete("X")
        composeRule.waitUntil(3_000) { inputText() == "aXb" }
        composeRule.onAllNodesWithTag("mic_spinner", useUnmergedTree = true).assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Dictate").assertExists()
        composeRule.onNodeWithTag("chat_input").assertIsFocused()
    }

    @Test
    fun dictationFailureShowsExactSnackbar() {
        val bridge = UiBridge(speech = { throw IllegalStateException("no mic") })
        chatContent(ChatState(threadId = "t1"), bridge = bridge)

        composeRule.onNodeWithTag("mic_button").performClick()
        composeRule.waitUntil(3_000) {
            composeRule.onAllNodesWithText("Could not dictate: no mic")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Could not dictate: no mic").assertIsDisplayed()
    }

    @Test
    fun perThreadDraftsKeepTextAndPendingAttachmentsAcrossSwitch() {
        val bridge = UiBridge(
            pickImage = { mapOf("base64" to "AQID", "name" to "a.jpg", "mime" to "image/jpeg") },
        )
        val first = ChatMessage(id = "u1", role = Role.USER, text = "first")
        val state = mutableStateOf(ChatState(threadId = "t1", messages = listOf(first)))
        composeRule.setContent {
            CompositionLocalProvider(LocalUiBridge provides bridge) {
                TestHarness {
                    ChatContent(
                        state = state.value,
                        onSend = { _, _ -> },
                        onStop = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("attach_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("attach_camera").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pending_attachment_0").assertExists()
        composeRule.onNodeWithTag("chat_input").performTextInput("draft one")
        composeRule.waitForIdle()

        // Switch chats: t1's text and pending attachment are stashed.
        composeRule.runOnUiThread {
            state.value = ChatState(
                threadId = "t2",
                messages = listOf(ChatMessage(id = "u2", role = Role.USER, text = "second")),
            )
        }
        composeRule.waitForIdle()
        assertEquals("", inputText())
        composeRule.onAllNodesWithTag("pending_attachment_0").assertCountEquals(0)
        composeRule.onNodeWithText("second").assertIsDisplayed()

        composeRule.onNodeWithTag("chat_input").performTextInput("draft two")
        composeRule.waitForIdle()

        // Back to t1: its draft and pending attachment return.
        composeRule.runOnUiThread {
            state.value = ChatState(threadId = "t1", messages = listOf(first))
        }
        composeRule.waitForIdle()
        assertEquals("draft one", inputText())
        composeRule.onNodeWithTag("pending_attachment_0").assertExists()
        composeRule.onNodeWithText("first").assertIsDisplayed()

        // And t2 kept its own draft.
        composeRule.runOnUiThread {
            state.value = ChatState(
                threadId = "t2",
                messages = listOf(ChatMessage(id = "u2", role = Role.USER, text = "second")),
            )
        }
        composeRule.waitForIdle()
        assertEquals("draft two", inputText())
        composeRule.onAllNodesWithTag("pending_attachment_0").assertCountEquals(0)
    }

    @Test
    fun typingDuringRunQueuesWithImagesAndEmptyFieldShowsStop() {
        val sends = mutableListOf<Pair<String, List<Attachment>>>()
        val queues = mutableListOf<Pair<String, List<Attachment>>>()
        var stops = 0
        val bridge = UiBridge(
            pickImage = { mapOf("base64" to "AQID", "name" to "a.jpg", "mime" to "image/jpeg") },
        )
        chatContent(
            ChatState(
                threadId = "t1",
                messages = listOf(ChatMessage(id = "u1", role = Role.USER, text = "go")),
                running = true,
                runThreadId = "t1",
                status = "thinking",
            ),
            bridge = bridge,
            onSend = { text, images -> sends.add(text to images) },
            onQueue = { text, images -> queues.add(text to images) },
            onStop = { stops++ },
        )

        // Live run with an empty field offers the stop square.
        composeRule.onNodeWithTag("stop_button").assertIsDisplayed()
        composeRule.onAllNodesWithTag("send_button").assertCountEquals(0)
        composeRule.onNodeWithTag("stop_button").performClick()
        assertEquals(1, stops)

        // Typing turns the primary control into an enabled Queue send.
        composeRule.onNodeWithTag("chat_input").performTextInput("follow up")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("send_button").assertExists()
        composeRule.onNodeWithContentDescription("Queue message").assertExists()
        composeRule.onNodeWithTag("send_button").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("follow up" to emptyList<Attachment>()), queues)
        assertEquals("", inputText())
        assertEquals(emptyList<Pair<String, List<Attachment>>>(), sends)

        // A pending attachment alone also enables queueing during a run.
        composeRule.onNodeWithTag("attach_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("attach_camera").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("send_button").performClick()
        composeRule.waitForIdle()
        assertEquals(2, queues.size)
        assertEquals("", queues[1].first)
        assertEquals(1, queues[1].second.size)
    }

    @Test
    fun queuedEntriesRenderWithCancelAndEditBannerCancels() {
        val cancels = mutableListOf<Int>()
        chatContent(
            ChatState(
                threadId = "t1",
                messages = listOf(ChatMessage(id = "u1", role = Role.USER, text = "old text")),
                running = true,
                runThreadId = "t1",
                queued = listOf(
                    QueuedMessage(text = "queued one"),
                    QueuedMessage(text = "", images = listOf(Attachment(base64 = "", label = "x"))),
                ),
            ),
            onCancelQueued = { cancels.add(it) },
        )

        composeRule.onNodeWithText("queued one").assertIsDisplayed()
        composeRule.onNodeWithText("image").assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription("Remove queued message")[0].performClick()
        assertEquals(listOf(0), cancels)
    }

    @Test
    fun editBannerPrefillsComposerAndCancelClearsIt() {
        chatContent(
            ChatState(
                threadId = "t1",
                messages = listOf(ChatMessage(id = "u1", role = Role.USER, text = "old text")),
            ),
        )

        // Edit banner prefills the composer from the user message.
        composeRule.onNodeWithContentDescription("Edit and resend").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("edit_banner").assertExists()
        assertEquals("old text", inputText())
        composeRule.onNodeWithContentDescription("Cancel edit").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("edit_banner").assertCountEquals(0)
        assertEquals("", inputText())
    }

    @Test
    fun modelChipOpensModelSheetAndSelectionUpdatesAppState() {
        val catalog = listOf(
            ModelInfo(id = "old", name = "Old Model"),
            ModelInfo(id = "plain", name = "Plain Model"),
        )
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = MemorySettingsStorage().apply {
                value = Settings(model = "old", onboarded = true, apiKey = "k").toJsonString()
            },
            modelsLoader = { catalog },
        )
        try {
            runBlocking {
                harness.controller.load()
                harness.app.loadCatalog(force = true)
            }
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness { ChatScreen(appState = harness.app) }
                }
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("model_chip").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("model_sheet").assertExists()
            composeRule.onNodeWithText("Select model").assertExists()

            composeRule.onNodeWithText("Plain Model").performClick()
            composeRule.waitForIdle()
            composeRule.waitUntil(3_000) {
                harness.app.settings.value.model == "plain" &&
                    composeRule.onAllNodesWithTag("model_sheet")
                        .fetchSemanticsNodes().isEmpty()
            }
            assertEquals("plain", harness.app.settings.value.model)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun composerFocusIsRetainedAndChipsStayVisibleInChatContent() {
        chatContent(ChatState(threadId = "t1"))
        composeRule.onNodeWithTag("permission_chip").assertExists()
        composeRule.onNodeWithTag("model_chip").assertExists()
        composeRule.onNodeWithTag("chat_input").performTextInput("hi")
        composeRule.waitForIdle()
        assertEquals("hi", inputText())
        composeRule.onNodeWithTag("chat_input").assertIsFocused()
        composeRule.onNodeWithTag("permission_chip").assertExists()
        composeRule.onNodeWithTag("model_chip").assertExists()
        composeRule.onNodeWithTag("send_button").assertExists()
    }
}
