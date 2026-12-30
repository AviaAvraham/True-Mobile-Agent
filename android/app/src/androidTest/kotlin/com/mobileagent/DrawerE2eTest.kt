// Kotlin - DrawerE2eTest.kt - instrumentation E2E: SessionsDrawer (port of
// tools/ui-cases/drawer.case.ps1; the Dart drawerEdgeDragWidth is the full
// surface, so a mid-surface rightward drag also opens it).
package com.mobileagent

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class DrawerE2eTest {

    @get:Rule(order = 0)
    val screenshotRule = ScreenshotOnFailureRule()

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var harness: AppHarness

    @Before
    fun setUp() {
        harness = AppHarness(composeRule)
        harness.start()
        harness.prepareChat()
    }

    @After
    fun tearDown() {
        harness.close()
    }

    private fun unique(prefix: String): String =
        "$prefix ${(System.currentTimeMillis() % 1_000_000)}"

    private fun createThread(prompt: String, reply: String) {
        // Each saved chat starts from a fresh thread; sending on the same open
        // thread would append to it and never produce a second drawer row.
        harness.appState.newChat()
        composeRule.waitForIdle()
        harness.queueTurn(text = reply, stream = false)
        harness.sendPrompt(prompt)
        harness.waitForAssistantText(reply, timeoutMs = 30_000)
        harness.waitForSendIdle()
        harness.waitForThreads { metas -> metas.any { it.title == prompt } }
    }

    private fun openDrawerByEdgeDrag() {
        composeRule.onNodeWithTag("chat_root").performTouchInput {
            swipe(
                start = Offset(6f, height * 0.4f),
                end = Offset(width * 0.75f, height * 0.4f),
                durationMillis = 420,
            )
        }
        composeRule.waitForIdle()
        harness.waitForTag("drawer")
    }

    @Test
    fun edgeDragOpensDrawerListsThreadsWithCountsAndSelectingLoadsTranscript() {
        val promptA = unique("Drawer alpha")
        val replyA = unique("alpha reply")
        val promptB = unique("Drawer bravo")
        val replyB = unique("bravo reply")
        createThread(promptA, replyA)
        createThread(promptB, replyB)

        val metaA = harness.appState.threads.value.first { it.title == promptA }
        val metaB = harness.appState.threads.value.first { it.title == promptB }
        assertTrue("saved threads should carry a positive message count", metaA.count > 0 && metaB.count > 0)

        openDrawerByEdgeDrag()
        harness.waitForText(promptA)
        harness.waitForText(promptB)
        // Dart subtitle is "<count> messages · <age>"; match the count prefix.
        harness.waitForText("${metaA.count} messages", substring = true)
        assertTrue(harness.hasAnyText("messages", substring = true))

        // Choosing a saved chat closes the drawer and loads its transcript.
        harness.clickText(promptA)
        harness.waitForTagGone("drawer")
        harness.waitForAssistantText(replyA)
        harness.waitForUserMessageText(promptA)
        assertTrue(harness.appState.state.value.threadId == metaA.id)
        assertFalse(harness.hasAnyText("What should I do on your phone?"))
    }

    @Test
    fun midSurfaceDragOpensDrawerAndBackClosesIt() {
        assertFalse(harness.hasTag("drawer"))
        composeRule.onNodeWithTag("chat_root").performTouchInput {
            swipe(
                start = Offset(width * 0.30f, height * 0.45f),
                end = Offset(width * 0.92f, height * 0.45f),
                durationMillis = 420,
            )
        }
        composeRule.waitForIdle()
        harness.waitForTag("drawer")
        assertTrue(harness.hasAnyText("Chats"))

        harness.pressBack()
        harness.waitForTagGone("drawer")
        assertTrue(harness.hasTag("chat_input"))

        // The top-bar hamburger opens the drawer too (Flutter's AppBar
        // leading button), no swipe required.
        composeRule.onNodeWithContentDescription("Open navigation menu").performClick()
        composeRule.waitForIdle()
        harness.waitForTag("drawer")
        harness.pressBack()
        harness.waitForTagGone("drawer")
    }

    @Test
    fun drawerHeaderNewChatShowsEmptyHeroAndDeleteRemovesThread() {
        val prompt = unique("Drawer delete")
        val reply = unique("delete reply")
        createThread(prompt, reply)
        val target = harness.appState.threads.value.first { it.title == prompt }

        harness.openDrawer()
        harness.waitForText(prompt)

        // Header "New chat" action sits inside the drawer.
        val newChatInDrawer = hasContentDescription("New chat") and
            hasAnyAncestor(hasTestTag("drawer"))
        assertTrue(harness.exists(newChatInDrawer))
        composeRule.onNode(newChatInDrawer).performClick()
        harness.waitForTagGone("drawer")
        harness.waitForText("What should I do on your phone?")
        assertTrue(harness.appState.state.value.messages.isEmpty())
        assertNotEquals(target.id, harness.appState.state.value.threadId)

        // Delete the saved thread from the drawer with confirmation.
        harness.openDrawer()
        harness.waitForText(prompt)
        val titleNode = composeRule.onNode(hasText(prompt) and hasAnyAncestor(hasTestTag("drawer")))
            .fetchSemanticsNode()
        val deletes = composeRule.onAllNodesWithContentDescription("Delete chat").fetchSemanticsNodes()
        assertTrue("drawer should expose a Delete chat action", deletes.isNotEmpty())
        val index = deletes.withIndex().minByOrNull { (_, node) ->
            abs(node.boundsInRoot.center.y - titleNode.boundsInRoot.center.y)
        }!!.index
        composeRule.onAllNodesWithContentDescription("Delete chat")[index].performClick()
        harness.waitForText("Delete this chat?")
        harness.clickText("Delete")
        harness.waitForThreads { metas -> metas.none { it.id == target.id } }
        harness.waitForTextGone(prompt)
        assertFalse(harness.appState.threads.value.any { it.id == target.id })
    }
}
