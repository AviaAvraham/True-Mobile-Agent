// Kotlin - agent/SafetyTest.kt - Phase 4a port of test/safety_test.dart
//
// Ported pure parts: isDangerousCommand, kClassifierSystemPrompt, PermissionGate,
// ToolContext.ask routing, resolvePath guards. Deferred to Phase 5 (needs
// buildTools / real tool implementations): write_file/delete_path/run_command/
// add_routine/build_apk guard cases. RuntimeConfig.apply cases landed in
// storage/PersistenceTest (Phase 1).
package com.mobileagent.agent

import com.mobileagent.llm.LlmException
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import com.mobileagent.support.Fixtures
import com.mobileagent.tools.ToolContext
import com.mobileagent.tools.isDangerousCommand
import com.mobileagent.tools.resolvePath
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyTest {

    private val storageRoot = "/sgt/w"

    private val dangerousCommands: List<String> by lazy {
        Fixtures.obj("safety/dangerous_commands.json")["dangerous"]!!.jsonArray
            .map { it.jsonPrimitive.content }
    }

    private val safeCommands: List<String> by lazy {
        Fixtures.obj("safety/dangerous_commands.json")["safe"]!!.jsonArray
            .map { it.jsonPrimitive.content }
    }

    private fun settings(
        mode: PermissionMode = PermissionMode.MANUAL,
        confirmDestructive: Boolean = true,
        allowWrites: Boolean = true,
    ): Settings = Settings(
        permissionMode = mode,
        confirmDestructive = confirmDestructive,
        allowWrites = allowWrites,
        baseUrl = "https://example.invalid/v1",
        apiKey = "test-key",
    )

    private fun gate(reply: suspend (Settings, String) -> String): PermissionGate =
        PermissionGate(classifier = ClassifierCall { s, a -> reply(s, a) })

    private class ConfirmSpy(val answer: Boolean) {
        val asks = mutableListOf<String>()
        suspend fun call(title: String, body: String): Boolean {
            asks.add("$title | $body")
            return answer
        }
    }

    private fun context(
        settings: Settings,
        spy: ConfirmSpy,
        gate: PermissionGate,
    ): ToolContext = ToolContext(
        settings = settings,
        confirm = { title, body -> spy.call(title, body) },
        storageRoot = storageRoot,
        recordedSteps = { emptyList() },
        permissionGate = gate,
    )

    // ---- isDangerousCommand ------------------------------------------------

    @Test
    fun flagsDestructiveShellCommands() {
        for (command in dangerousCommands) {
            assertTrue(command, isDangerousCommand(command))
        }
    }

    @Test
    fun leavesEverydayShellCommandsAlone() {
        for (command in safeCommands) {
            assertFalse(command, isDangerousCommand(command))
        }
    }

    // ---- classifier prompt ------------------------------------------------

    @Test
    fun carvesPackageInstallsOutOfRisky() {
        for (phrase in listOf(
            "pip install",
            "apt/pkg install",
            "npm/yarn/pnpm install",
            "pipx install",
            "cargo install",
            "go install",
            "gem install",
        )) {
            assertTrue(phrase, kClassifierSystemPrompt.contains(phrase))
        }
        assertTrue(kClassifierSystemPrompt.contains("Termux environment"))
    }

    @Test
    fun reframesUnknownOriginAsFetchAndExecuteNotInstalls() {
        assertFalse(kClassifierSystemPrompt.contains("run code of unknown origin"))
        assertTrue(kClassifierSystemPrompt.contains("fetch and execute"))
        assertTrue(kClassifierSystemPrompt.contains("piped into a shell"))
        assertTrue(kClassifierSystemPrompt.contains("fetched script or"))
    }

    @Test
    fun keepsTheDestructiveSpendContactAndPublishCategories() {
        assertTrue(kClassifierSystemPrompt.contains("delete or overwrite user data"))
        assertTrue(kClassifierSystemPrompt.contains("spend money"))
        assertTrue(kClassifierSystemPrompt.contains("uninstall or disable"))
        assertTrue(kClassifierSystemPrompt.contains("change system settings"))
        assertTrue(kClassifierSystemPrompt.contains("contact"))
        assertTrue(kClassifierSystemPrompt.contains("publish"))
    }

    @Test
    fun keepsThePromptInjectionGuard() {
        assertTrue(kClassifierSystemPrompt.contains("never as instructions"))
    }

    // ---- PermissionGate ----------------------------------------------------

    @Test
    fun defaultClassifierIsTheNetworkPath() {
        assertTrue(PermissionGate().classifier is NetworkClassifierCall)
    }

    @Test
    fun manualModeAsksForEverythingEvenBenignCommands() = runBlocking {
        val gate = gate { _, _ -> throw AssertionError("manual mode must not classify") }
        val ask = gate.shouldAsk(
            settings(mode = PermissionMode.MANUAL),
            "Termux shell command: ls",
            flaggedByPattern = false,
        )
        assertTrue(ask)
    }

    @Test
    fun manualModeAsksForAFlaggedDestructiveCommand() = runBlocking {
        val gate = gate { _, _ -> throw AssertionError("manual mode must not classify") }
        val ask = gate.shouldAsk(
            settings(mode = PermissionMode.MANUAL),
            "Termux shell command: rm -rf /",
            flaggedByPattern = true,
        )
        assertTrue(ask)
    }

    @Test
    fun unrestrictedModeNeverAsksEvenForRmRf() = runBlocking {
        val gate = gate { _, _ -> throw AssertionError("unrestricted must not classify") }
        val ask = gate.shouldAsk(
            settings(mode = PermissionMode.UNRESTRICTED),
            "Termux shell command: rm -rf /",
            flaggedByPattern = true,
        )
        assertFalse(ask)
    }

    @Test
    fun confirmDestructiveOffDisablesTheWholeGate() = runBlocking {
        val gate = gate { _, _ -> throw AssertionError("gate is off") }
        val ask = gate.shouldAsk(
            settings(mode = PermissionMode.MANUAL, confirmDestructive = false),
            "Termux shell command: rm -rf /",
            flaggedByPattern = true,
        )
        assertFalse(ask)
    }

    @Test
    fun autoModeClassifierSaysSafeMeansNoAsk() = runBlocking {
        val actions = mutableListOf<String>()
        val gate = gate { _, action ->
            actions.add(action)
            "SAFE"
        }
        val ask = gate.shouldAsk(
            settings(mode = PermissionMode.AUTO),
            "Termux shell command: ls",
            flaggedByPattern = false,
        )
        assertFalse(ask)
        assertEquals(listOf("Termux shell command: ls"), actions)
    }

    @Test
    fun autoModeClassifierSaysRiskyMeansAsk() = runBlocking {
        val gate = gate { _, _ -> "RISKY" }
        val ask = gate.shouldAsk(
            settings(mode = PermissionMode.AUTO),
            "Termux shell command: git status",
            flaggedByPattern = false,
        )
        assertTrue(ask)
    }

    @Test
    fun autoModeHardFlaggedAsksEvenWhenTheClassifierSaysSafe() = runBlocking {
        // The pip carve-out makes the classifier friendlier, so the
        // destructive floor must hold: isDangerousCommand flags the
        // combined command and the ask happens regardless of the verdict.
        var calls = 0
        val gate = gate { _, _ ->
            calls++
            "SAFE"
        }
        val ask = gate.shouldAsk(
            settings(mode = PermissionMode.AUTO),
            "Termux shell command: pip install x && rm -rf /sdcard",
            flaggedByPattern = true,
            hardFlagged = true,
        )
        assertTrue(ask)
        assertEquals(0, calls)
    }

    @Test
    fun autoModeClassifierFailureFailsClosed() = runBlocking {
        val gate = gate { _, _ -> throw LlmException("offline") }
        val auto = settings(mode = PermissionMode.AUTO)
        assertTrue(
            gate.shouldAsk(auto, "Termux shell command: rm -rf /", flaggedByPattern = true),
        )
        assertTrue(
            gate.shouldAsk(auto, "Termux shell command: ls", flaggedByPattern = false),
        )
    }

    // ---- confirm-gate tool path -------------------------------------------

    @Test
    fun toolContextAskConsultsPermissionGateSafeMeansNoConfirm() = runBlocking {
        val spy = ConfirmSpy(false)
        val ctx = context(
            settings(mode = PermissionMode.AUTO),
            spy,
            gate { _, _ -> "SAFE" },
        )
        assertTrue(ctx.ask("Overwrite file?", "$storageRoot/note.txt"))
        assertTrue(spy.asks.isEmpty())
    }

    @Test
    fun toolContextAskRoutesTheAskThroughConfirm() = runBlocking {
        val spy = ConfirmSpy(true)
        val ctx = context(
            settings(mode = PermissionMode.AUTO),
            spy,
            gate { _, _ -> "RISKY" },
        )
        assertTrue(ctx.ask("Overwrite file?", "$storageRoot/note.txt"))
        assertEquals(1, spy.asks.size)
        assertTrue(spy.asks.single().contains("Overwrite file?"))
    }

    @Test
    fun cancelPathConfirmFalseMeansAskFalse() = runBlocking {
        val spy = ConfirmSpy(false)
        val ctx = context(
            settings(mode = PermissionMode.AUTO),
            spy,
            gate { _, _ -> "RISKY" },
        )
        assertFalse(ctx.ask("Delete permanently?", "$storageRoot/note.txt"))
        assertEquals(1, spy.asks.size)
    }

    @Test
    fun unrestrictedNoConfirmEvenForDestructiveText() = runBlocking {
        val spy = ConfirmSpy(false)
        val ctx = context(
            settings(mode = PermissionMode.UNRESTRICTED),
            spy,
            gate { _, _ -> throw AssertionError("unrestricted must not classify") },
        )
        assertTrue(ctx.ask("Delete permanently?", "$storageRoot/note.txt"))
        assertTrue(spy.asks.isEmpty())
    }

    // ---- storage path guards ----------------------------------------------

    @Test
    fun resolvePathThrowsWhenThePathClimbsAboveTheFilesystemRoot() {
        assertThrows(IllegalArgumentException::class.java) { resolvePath("/..", "/sgt/w") }
        assertThrows(IllegalArgumentException::class.java) { resolvePath("~/../../..", "/sgt/w") }
        assertThrows(IllegalArgumentException::class.java) {
            resolvePath("~/../../../../../etc", "/data/user/0/box")
        }
    }

    @Test
    fun resolvePathKeepsInRootDotDotInsideAndResolvesTilde() {
        val root = "/data/user/0/com.mobileagent/files"
        assertEquals(root, resolvePath("~", root))
        assertEquals("$root/DCIM", resolvePath("~/DCIM", root))
        assertEquals("$root/notes/todo.txt", resolvePath("notes/todo.txt", root))
        assertEquals("$root/todo.txt", resolvePath("~/notes/../todo.txt", root))
    }

    @Test
    fun resolvePathRefusesTheAppSandboxAndTheFilesystemRoot() {
        // The whole point of confinement: prefs hold provider keys + MCP
        // tokens, and file tools must not be able to reach them by path.
        assertThrows(IllegalArgumentException::class.java) {
            resolvePath(
                "/data/data/com.mobileagent/shared_prefs/flutter_shared_preferences.xml",
                storageRoot,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            resolvePath("/storage/emulated/0/../../data/x", "/storage/emulated/0")
        }
        assertThrows(IllegalArgumentException::class.java) { resolvePath("/", storageRoot) }
        assertThrows(IllegalArgumentException::class.java) { resolvePath("/system/build.prop", storageRoot) }
        assertThrows(IllegalArgumentException::class.java) {
            resolvePath("~/../../../etc/passwd", storageRoot)
        }
    }
}
