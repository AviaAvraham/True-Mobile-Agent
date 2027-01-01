// Kotlin - ui/ComposerTest.kt - ported from test/composer_test.dart (22
// testWidgets; the 5 pure `test(` cases are already covered in ComposerPureTest
// and CoreWireTest).
package com.mobileagent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.modelDisplayName
import com.mobileagent.ui.theme.AppPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class ComposerTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val effortModel = ModelInfo(
        id = "reasoning-model",
        name = "Reasoner",
        efforts = listOf("max", "high", "low"),
    )

    private fun bounds(tag: String): Rect =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    @Composable
    private fun CardContent(
        value: TextFieldValue,
        onValueChange: (TextFieldValue) -> Unit,
        focusRequester: FocusRequester,
        running: Boolean = false,
        hasAttachments: Boolean = false,
        chipModel: String = "vendor/model-x",
        onSend: () -> Unit = {},
        onStop: () -> Unit = {},
        onFocusManager: (FocusManager) -> Unit = {},
    ) {
        onFocusManager(LocalFocusManager.current)
        TestHarness {
            ComposerCard(
                value = value,
                onValueChange = onValueChange,
                focusRequester = focusRequester,
                attach = {
                    AttachButton(open = false, busy = false, onTap = {})
                },
                chips = {
                    PermissionChip(mode = PermissionMode.MANUAL, onTap = {})
                    Spacer(Modifier.width(6.dp))
                    ModelChip(model = chipModel, onTap = {})
                },
                running = running,
                hasAttachments = hasAttachments,
                onMic = {},
                onSend = onSend,
                onStop = onStop,
            )
        }
    }

    // ---- attach button --------------------------------------------------------

    @Test
    fun attachButtonReadsPlusClosedAndCloseWhileMenuOpen() {
        var taps = 0
        val open = mutableStateOf(false)
        composeRule.setContent {
            TestHarness {
                AttachButton(open = open.value, busy = false, onTap = { taps++ })
            }
        }

        composeRule.onNodeWithTag("attach_icon_add", useUnmergedTree = true).assertExists()
        composeRule.onAllNodesWithTag("attach_icon_close", useUnmergedTree = true)
            .assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Attach").assertIsDisplayed()

        composeRule.onNodeWithTag("attach_button").performClick()
        assertEquals(1, taps)

        composeRule.runOnUiThread { open.value = true }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("attach_icon_close", useUnmergedTree = true).assertExists()
        composeRule.onAllNodesWithTag("attach_icon_add", useUnmergedTree = true)
            .assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Close attach menu").assertIsDisplayed()
    }

    @Test
    fun attachButtonShowsASpinnerAndIgnoresTapsWhilePicking() {
        var taps = 0
        composeRule.setContent {
            TestHarness {
                AttachButton(open = false, busy = true, onTap = { taps++ })
            }
        }

        composeRule.onNodeWithTag("attach_spinner").assertExists()
        composeRule.onNodeWithTag("attach_button").performClick()
        assertEquals(0, taps)
    }

    // ---- permission chip ------------------------------------------------------

    @Test
    fun permissionChipNamesTheCurrentModeAndOpensItsSheet() {
        val tapped = mutableListOf<PermissionMode>()
        val modes = mutableStateOf(PermissionMode.entries.toList())
        composeRule.setContent {
            TestHarness {
                Column {
                    for (mode in modes.value) {
                        PermissionChip(mode = mode, onTap = { tapped.add(mode) })
                    }
                }
            }
        }

        composeRule.onNodeWithText("Manual").assertIsDisplayed()
        composeRule.onNodeWithText("Auto").assertIsDisplayed()
        composeRule.onNodeWithText("Unrestricted").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Permission mode: Auto").assertExists()

        composeRule.onNodeWithText("Auto").performClick()
        assertEquals(listOf(PermissionMode.AUTO), tapped)

        // Re-rendering with another mode follows the saved setting.
        composeRule.runOnUiThread { modes.value = listOf(PermissionMode.UNRESTRICTED) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Unrestricted").assertIsDisplayed()
        composeRule.onAllNodesWithText("Manual").assertCountEquals(0)
    }

    // ---- model rows -----------------------------------------------------------

    @Test
    fun noTrailingEffortTextOnAModelWithoutEffortLevels() {
        val picks = mutableListOf<String?>()
        composeRule.setContent {
            TestHarness {
                ModelRow(
                    model = ModelInfo(id = "step-5", name = "Step 5"),
                    selected = false,
                    effort = "high",
                    onTap = {},
                    onEffortPick = { picks.add(it) },
                )
            }
        }

        composeRule.onAllNodesWithText("Default").assertCountEquals(0)
        composeRule.onAllNodesWithText("High").assertCountEquals(0)
        composeRule.onAllNodesWithText("step-5").assertCountEquals(0)
        composeRule.onAllNodesWithTag("model_effort_step-5").assertCountEquals(0)
        assertTrue(picks.isEmpty())
    }

    @Test
    fun effortCapableRowPrintsDefaultUntilALevelIsStored() {
        val effort = mutableStateOf<String?>(null)
        composeRule.setContent {
            TestHarness {
                ModelRow(
                    model = effortModel,
                    selected = false,
                    effort = effort.value,
                    onTap = {},
                    onEffortPick = {},
                )
            }
        }
        composeRule.onNodeWithText("Default").assertIsDisplayed()

        composeRule.runOnUiThread { effort.value = "high" }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("High").assertIsDisplayed()
        composeRule.onAllNodesWithText("Default").assertCountEquals(0)
    }

    @Test
    fun tappingTheTrailingEffortTextOpensTheAnchoredPopup() {
        composeRule.setContent {
            TestHarness {
                ModelRow(
                    model = effortModel,
                    selected = false,
                    effort = "max",
                    onTap = {},
                    onEffortPick = {},
                )
            }
        }
        composeRule.onNodeWithText("Max").assertIsDisplayed()
        composeRule.onNodeWithTag("model_effort_reasoning-model").performClick()
        composeRule.waitForIdle()

        // The anchored popover renders the effort options next to the row.
        composeRule.onNodeWithTag("effort_menu").assertExists()
        composeRule.onNodeWithText("High").assertExists()
        composeRule.onNodeWithText("Low").assertExists()
        composeRule.onNodeWithText("Default").assertExists()
    }

    @Test
    fun onlyTheSelectedRowCarriesTheProviderSubtitle() {
        composeRule.setContent {
            TestHarness {
                Column {
                    ModelRow(
                        model = ModelInfo(id = "chosen-model", name = "Chosen"),
                        selected = true,
                        provider = "OpenCode Go",
                        onTap = {},
                    )
                    ModelRow(
                        model = ModelInfo(id = "other-model", name = "Other"),
                        selected = false,
                        provider = "OpenCode Go",
                        onTap = {},
                    )
                }
            }
        }

        composeRule.onAllNodesWithText("OpenCode Go").assertCountEquals(1)
        // Raw ids are lookup-only: neither row prints one.
        composeRule.onAllNodesWithText("chosen-model").assertCountEquals(0)
        composeRule.onAllNodesWithText("other-model").assertCountEquals(0)
        composeRule.onNodeWithText("Chosen").assertIsDisplayed()
        composeRule.onNodeWithText("Other").assertIsDisplayed()
    }

    @Test
    fun trainingRowWarnsThroughTheProviderNotTheId() {
        composeRule.setContent {
            TestHarness {
                ModelRow(
                    model = ModelInfo(id = "beam-contributor", name = "Beam", training = true),
                    selected = true,
                    provider = "OpenCode Go",
                    onTap = {},
                )
            }
        }

        composeRule.onAllNodesWithText("OpenCode Go", substring = true).assertCountEquals(1)
        composeRule.onAllNodesWithText("needs \"allow training\"", substring = true)
            .assertCountEquals(1)
        composeRule.onAllNodesWithText("beam-contributor").assertCountEquals(0)
    }

    @Test
    fun effortPopoverChecksTheSavedLevelAndReportsThePick() {
        val picks = mutableListOf<String?>()
        val open = mutableStateOf(false)
        val current = mutableStateOf<String?>("high")
        composeRule.setContent {
            TestHarness {
                Box {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clickable { open.value = true }
                            .testTag("open_trigger"),
                    ) {
                        Text("open")
                    }
                    EffortMenu(
                        expanded = open.value,
                        onDismiss = { open.value = false },
                        levels = effortModel.efforts,
                        current = current.value,
                        onPick = { level ->
                            picks.add(level)
                            current.value = level
                            open.value = false
                        },
                    )
                }
            }
        }

        composeRule.onNodeWithText("open").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Max").assertIsDisplayed()
        composeRule.onNodeWithText("High").assertIsDisplayed()
        composeRule.onNodeWithText("Low").assertIsDisplayed()
        composeRule.onNodeWithText("Default").assertIsDisplayed()
        // Exactly one row is ticked: the saved level.
        composeRule.onAllNodesWithContentDescription("selected effort").assertCountEquals(1)

        composeRule.onNodeWithText("Max").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("max"), picks)

        composeRule.onNodeWithText("open").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Default").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("max", null), picks)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun dismissingTheEffortPopoverChangesNothing() {
        val picks = mutableListOf<String?>()
        val open = mutableStateOf(true)
        composeRule.setContent {
            TestHarness {
                Box {
                    EffortMenu(
                        expanded = open.value,
                        onDismiss = { open.value = false },
                        levels = effortModel.efforts,
                        current = null,
                        onPick = { picks.add(it) },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithContentDescription("selected effort").assertCountEquals(1) // Default

        composeRule.onNodeWithTag("effort_menu").performKeyInput { pressKey(Key.Back) }
        composeRule.waitForIdle()
        assertTrue(picks.isEmpty())
    }

    @Test
    fun thePopoverListsMaxAboveLow() {
        composeRule.setContent {
            TestHarness {
                Box {
                    EffortMenu(
                        expanded = true,
                        onDismiss = {},
                        levels = listOf("low", "high", "max"),
                        current = null,
                        onPick = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val maxY = composeRule.onNodeWithText("Max").fetchSemanticsNode().boundsInRoot.top
        val lowY = composeRule.onNodeWithText("Low").fetchSemanticsNode().boundsInRoot.top
        assertTrue("max=$maxY low=$lowY", maxY < lowY)
    }

    // ---- composer card --------------------------------------------------------

    private fun setCard(
        value: androidx.compose.runtime.MutableState<TextFieldValue>,
        focusRequester: FocusRequester,
        running: Boolean = false,
        hasAttachments: Boolean = false,
        chipModel: String = "vendor/model-x",
        onSend: () -> Unit = {},
        onStop: () -> Unit = {},
        onFocusManager: (FocusManager) -> Unit = {},
    ) {
        composeRule.setContent {
            CardContent(
                value = value.value,
                onValueChange = { value.value = it },
                focusRequester = focusRequester,
                running = running,
                hasAttachments = hasAttachments,
                chipModel = chipModel,
                onSend = onSend,
                onStop = onStop,
                onFocusManager = onFocusManager,
            )
        }
        composeRule.waitForIdle()
    }

    @Test
    fun emptyUnfocusedCardShowsPlusChipsMicAndAudioMode() {
        val value = mutableStateOf(TextFieldValue(""))
        val focusRequester = FocusRequester()
        var audioToggles = 0
        composeRule.setContent {
            TestHarness {
                ComposerCard(
                    value = value.value,
                    onValueChange = { value.value = it },
                    focusRequester = focusRequester,
                    attach = { AttachButton(open = false, busy = false, onTap = {}) },
                    chips = {
                        PermissionChip(mode = PermissionMode.MANUAL, onTap = {})
                        ModelChip(model = "Model", onTap = {})
                    },
                    running = false,
                    hasAttachments = false,
                    onMic = {},
                    onSend = {},
                    onStop = {},
                    onToggleAudioMode = { audioToggles++ },
                )
            }
        }

        composeRule.onNodeWithTag("attach_button").assertExists()
        composeRule.onNodeWithTag("mic_button").assertExists()
        composeRule.onNodeWithTag("audio_mode_button").assertExists()
        composeRule.onAllNodesWithTag("send_button").assertCountEquals(0)
        composeRule.onNodeWithTag("chat_input").assertExists()
        // Chips are permanent residents: present at rest, no focus, no text.
        composeRule.onNodeWithTag("permission_chip").assertExists()
        composeRule.onNodeWithTag("model_chip").assertExists()
        composeRule.onNodeWithTag("chat_input_hint", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("Message", useUnmergedTree = true).assertExists()

        // The compact one-line field sits above one centred controls row.
        val fieldY = bounds("chat_input").center.y
        val primary = bounds("audio_mode_button")
        assertTrue(fieldY < primary.center.y)
        assertTrue(abs(bounds("mic_button").center.y - primary.center.y) <= 2f)
        assertTrue(abs(bounds("attach_button").center.y - primary.center.y) <= 2f)
        assertTrue(abs(bounds("permission_chip").center.y - primary.center.y) <= 2f)
        assertTrue(abs(bounds("model_chip").center.y - primary.center.y) <= 2f)

        // Empty composer offers enabled Audio Mode button next to Mic, disabled while dictating.
        composeRule.onNodeWithTag("audio_mode_button").assertIsEnabled()
        composeRule.onNodeWithContentDescription("Audio mode").assertExists()
        composeRule.onNodeWithTag("audio_mode_button").performClick()
        assertEquals(1, audioToggles)
    }

    @Test
    fun dictatingDisablesAudioModeButtonToPreventRecogniserCollision() {
        val value = mutableStateOf(TextFieldValue(""))
        val focusRequester = FocusRequester()
        composeRule.setContent {
            TestHarness {
                ComposerCard(
                    value = value.value,
                    onValueChange = { value.value = it },
                    focusRequester = focusRequester,
                    attach = { AttachButton(open = false, busy = false, onTap = {}) },
                    chips = {
                        PermissionChip(mode = PermissionMode.MANUAL, onTap = {})
                        ModelChip(model = "Model", onTap = {})
                    },
                    running = false,
                    hasAttachments = false,
                    listening = true,
                    onMic = {},
                    onSend = {},
                    onStop = {},
                )
            }
        }
        composeRule.onNodeWithTag("audio_mode_button").assertIsNotEnabled()
    }

    @Test
    fun chipsPresentWhenEmptyAndUnfocusedAfterFocusAndTyping() {
        val value = mutableStateOf(TextFieldValue(""))
        val focusRequester = FocusRequester()
        var focusManager: FocusManager? = null
        setCard(value, focusRequester, onFocusManager = { focusManager = it })

        fun chipsThere(): Boolean =
            composeRule.onAllNodesWithTag("permission_chip").fetchSemanticsNodes().size == 1 &&
                composeRule.onAllNodesWithTag("model_chip").fetchSemanticsNodes().size == 1

        // Empty and unfocused.
        assertTrue(chipsThere())

        // Focused, still empty.
        composeRule.runOnUiThread { focusRequester.requestFocus() }
        composeRule.waitForIdle()
        assertTrue(chipsThere())
        composeRule.onNodeWithTag("chat_input").assertIsFocused()

        // Typing.
        composeRule.onNodeWithTag("chat_input").performTextInput("hello phone")
        composeRule.waitForIdle()
        assertTrue(chipsThere())
        assertEquals("hello phone", value.value.text)

        // Keyboard down with text.
        composeRule.runOnUiThread { focusManager?.clearFocus() }
        composeRule.waitForIdle()
        assertTrue(chipsThere())
        composeRule.onNodeWithTag("chat_input").assertIsNotFocused()

        // Cleared again.
        composeRule.runOnUiThread { value.value = TextFieldValue("") }
        composeRule.waitForIdle()
        assertTrue(chipsThere())

        // The field survived every state change.
        composeRule.onNodeWithTag("chat_input").assertExists()
        composeRule.onNodeWithTag("chat_input").assertIsNotFocused()
        assertEquals("", value.value.text)
    }

    @Test
    fun firstCharacterKeepsTheFieldElementAndFocusAlive() {
        val value = mutableStateOf(TextFieldValue(""))
        val focusRequester = FocusRequester()
        setCard(value, focusRequester)

        composeRule.runOnUiThread { focusRequester.requestFocus() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_input").assertIsFocused()
        val fieldId = composeRule.onNodeWithTag("chat_input").fetchSemanticsNode().id

        composeRule.onNodeWithTag("chat_input").performTextInput("h")
        composeRule.waitForIdle()

        // Same semantics node/element, focus retained, text landed.
        assertEquals(fieldId, composeRule.onNodeWithTag("chat_input").fetchSemanticsNode().id)
        composeRule.onNodeWithTag("chat_input").assertIsFocused()
        assertEquals("h", value.value.text)
    }

    @Test
    fun typingKeepsTheChipsAndEnablesSend() {
        val value = mutableStateOf(TextFieldValue(""))
        val focusRequester = FocusRequester()
        var sends = 0
        setCard(value, focusRequester, onSend = { sends++ })

        composeRule.onNodeWithTag("chat_input").performTextInput("hello phone")
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("permission_chip").assertExists()
        composeRule.onNodeWithTag("model_chip").assertExists()
        composeRule.onNodeWithTag("send_button").assertIsEnabled()

        composeRule.onNodeWithTag("send_button").performClick()
        assertEquals(1, sends)
    }

    @Test
    fun clearingTheFieldKeepsTheChipsAndDisablesSend() {
        val value = mutableStateOf(TextFieldValue("draft"))
        val focusRequester = FocusRequester()
        setCard(value, focusRequester)

        composeRule.onNodeWithTag("permission_chip").assertExists()
        composeRule.onNodeWithTag("model_chip").assertExists()
        composeRule.onNodeWithTag("send_button").assertIsEnabled()

        composeRule.runOnUiThread { value.value = TextFieldValue("") }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("permission_chip").assertExists()
        composeRule.onNodeWithTag("model_chip").assertExists()
        composeRule.onNodeWithTag("audio_mode_button").assertIsEnabled()
        composeRule.onAllNodesWithTag("send_button").assertCountEquals(0)
    }

    @Test
    fun aLiveRunWithAnEmptyFieldOffersTheStopSquare() {
        val value = mutableStateOf(TextFieldValue(""))
        val focusRequester = FocusRequester()
        var stops = 0
        setCard(value, focusRequester, running = true, onStop = { stops++ })

        composeRule.onNodeWithTag("stop_button").assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription("Send message").assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Stop run").assertExists()
        composeRule.onNodeWithTag("stop_button").performClick()
        assertEquals(1, stops)
    }

    @Test
    fun focusAndUnfocusNeverChangeTheControlsRow() {
        val value = mutableStateOf(TextFieldValue(""))
        val focusRequester = FocusRequester()
        var focusManager: FocusManager? = null
        setCard(value, focusRequester, onFocusManager = { focusManager = it })

        composeRule.onNodeWithTag("permission_chip").assertExists()
        composeRule.onNodeWithTag("model_chip").assertExists()
        val fieldId = composeRule.onNodeWithTag("chat_input").fetchSemanticsNode().id

        composeRule.runOnUiThread { focusRequester.requestFocus() }
        composeRule.waitForIdle()

        // Focus reveals nothing new and the field element is untouched.
        composeRule.onNodeWithTag("permission_chip").assertExists()
        composeRule.onNodeWithTag("model_chip").assertExists()
        assertEquals(fieldId, composeRule.onNodeWithTag("chat_input").fetchSemanticsNode().id)
        val fieldY = bounds("chat_input").center.y
        val primary = bounds("audio_mode_button")
        assertTrue(fieldY < primary.center.y)
        assertTrue(abs(bounds("mic_button").center.y - primary.center.y) <= 2f)
        assertTrue(abs(bounds("attach_button").center.y - primary.center.y) <= 2f)
        assertTrue(abs(bounds("permission_chip").center.y - primary.center.y) <= 2f)
        assertTrue(abs(bounds("model_chip").center.y - primary.center.y) <= 2f)

        // Keyboard down with nothing typed: the row is exactly as it was.
        composeRule.runOnUiThread { focusManager?.clearFocus() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("permission_chip").assertExists()
        composeRule.onNodeWithTag("model_chip").assertExists()
        assertEquals(fieldId, composeRule.onNodeWithTag("chat_input").fetchSemanticsNode().id)
    }

    @Test
    fun enabledSendFillsWithAccentEmptyStaysNeutral() {
        // Empty: the dimmed light neutral fill with the dim arrow.
        val idle = sendButtonStyle(stopping = false, enabled = false)
        assertEquals(AppPalette.sendFill.copy(alpha = 0.34f), idle.background)
        assertEquals(AppPalette.ink.copy(alpha = 0.55f), idle.foreground)

        val active = sendButtonStyle(stopping = false, enabled = true)
        assertEquals(AppPalette.accent, active.background)
        assertEquals(AppPalette.onAccent, active.foreground)

        val stop = sendButtonStyle(stopping = true, enabled = true)
        assertEquals(AppPalette.dangerSoft, stop.background)
        assertEquals(AppPalette.danger, stop.foreground)

        val value = mutableStateOf(TextFieldValue(""))
        val focusRequester = FocusRequester()
        setCard(value, focusRequester)
        composeRule.onNodeWithTag("audio_mode_button").assertIsEnabled()
        val size = composeRule.onNodeWithTag("audio_mode_button").fetchSemanticsNode().size
        assertEquals(46f, size.width.toFloat(), 0.5f)
        assertEquals(46f, size.height.toFloat(), 0.5f)
        assertEquals(16, SEND_BUTTON_RADIUS_DP)

        composeRule.onNodeWithTag("chat_input").performTextInput("hello phone")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("send_button").assertIsEnabled()
    }

    @Test
    fun plusBothChipsMicAndSendShareOneRowBelowTheField() {
        val value = mutableStateOf(TextFieldValue(""))
        val focusRequester = FocusRequester()
        setCard(value, focusRequester)

        composeRule.onNodeWithTag("chat_input").performTextInput("hello phone")
        composeRule.waitForIdle()

        val field = bounds("chat_input")
        val attach = bounds("attach_button")
        val permission = bounds("permission_chip")
        val model = bounds("model_chip")
        val mic = bounds("mic_button")
        val send = bounds("send_button")
        val controls = listOf(attach, permission, model, mic, send)

        for (control in controls) {
            assertTrue("field=$field control=$control", field.center.y < control.center.y)
            assertTrue("control=$control send=$send", abs(control.center.y - send.center.y) <= 2f)
        }
        assertTrue(attach.center.x < permission.center.x)
        assertTrue(permission.center.x < model.center.x)
        assertTrue(model.center.x < mic.center.x)
        assertTrue(mic.center.x < send.center.x)

        // The field retains its full-width slot; only the controls share a row.
        val cardWidth = bounds("composer_card").width
        assertTrue("field=${field.width} card=$cardWidth", field.width > cardWidth * 0.8f)
    }

    @Test
    fun theChipShowsThePrettyNameNeverTheRawId() {
        val catalog = listOf(ModelInfo(id = "deepseek-v4.1-flash", name = "DeepSeek V4.1 Flash 1017"))
        val value = mutableStateOf(TextFieldValue(""))
        val focusRequester = FocusRequester()
        setCard(
            value,
            focusRequester,
            chipModel = modelDisplayName(catalog, "deepseek-v4.1-flash"),
        )
        composeRule.onNodeWithTag("chat_input").performTextInput("hi")
        composeRule.waitForIdle()

        composeRule.onAllNodesWithText("DeepSeek V4.1 Flash", substring = true).assertCountEquals(1)
        composeRule.onAllNodesWithText("deepseek-v4.1-flash", substring = true).assertCountEquals(0)
    }

    @Test
    fun modelRowsCarryNeitherAStarNorATick() {
        composeRule.setContent {
            TestHarness {
                Column {
                    ModelRow(
                        model = effortModel,
                        selected = true,
                        effort = "high",
                        onTap = {},
                        onEffortPick = {},
                    )
                    ModelRow(
                        model = ModelInfo(id = "plain-model", name = "Plain"),
                        selected = false,
                        onTap = {},
                    )
                }
            }
        }

        // No menu is open, so no tick icon exists; no star icon is ever built.
        composeRule.onAllNodesWithContentDescription("selected effort").assertCountEquals(0)
        composeRule.onAllNodesWithTag("effort_menu").assertCountEquals(0)
        composeRule.onNodeWithText("High").assertIsDisplayed()
        assertFalse(
            composeRule.onAllNodesWithText("*")
                .fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test
    fun selectionTextRangeIsVisibleThroughTheCard() {
        // Compose adaptation: entering text updates the hoisted TextFieldValue,
        // keeping the selection collapsed at the typed length.
        val value = mutableStateOf(TextFieldValue(""))
        val focusRequester = FocusRequester()
        setCard(value, focusRequester)
        composeRule.onNodeWithTag("chat_input").performTextInput("hello phone")
        composeRule.waitForIdle()
        assertEquals("hello phone", value.value.text)
        assertEquals(TextRange(11), value.value.selection)
    }
}
