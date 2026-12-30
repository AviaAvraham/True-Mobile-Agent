// Kotlin - tools/ShellToolsTest.kt - Phase 5a port of tools_test.dart run_command
// group + deferred safety_test write guards + build_apk/install_apk coverage
package com.mobileagent.tools

import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ShellToolsTest {

    private lateinit var tempRoot: File
    private lateinit var root: String
    private lateinit var platform: FakeToolPlatform
    private val confirms = mutableListOf<Pair<String, String>>()
    private var confirmAnswer = true
    private var cancelled = false

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("shell_tools_test").toFile()
        root = tempRoot.absolutePath.replace('\\', '/')
        platform = FakeToolPlatform()
        confirms.clear()
        confirmAnswer = true
        cancelled = false
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun ctx(
        settings: Settings = Settings(),
        platformOverride: ToolPlatform? = platform,
        detach: CompletableDeferred<Int?>? = null,
    ): ToolContext = testCtx(
        storageRoot = root,
        settings = settings,
        platform = platformOverride,
        confirm = { title, body ->
            confirms.add(title to body)
            confirmAnswer
        },
        isCancelled = { cancelled },
    ).also { it.commandDetach = detach }

    private suspend fun run(
        name: String,
        args: kotlinx.serialization.json.JsonObject,
        settings: Settings = Settings(),
        detach: CompletableDeferred<Int?>? = null,
    ): ToolResult = tool(name).run(args, ctx(settings, detach = detach))

    // ---- run_command (tools_test.dart group 'run_command') -----------------

    @Test
    fun runCommandRejectsAnEmptyCommand() = runBlocking {
        val result = run("run_command", argsOf("command" to "   "))
        assertTrue(result.isError)
        assertTrue(result.content.contains("command is required"))
        assertTrue(platform.calls.none { it.method == "runCommand" })
    }

    @Test
    fun runCommandDangerousCommandGoesThroughThePermissionGate() = runBlocking {
        val result = run(
            "run_command",
            argsOf("command" to "rm -rf /data/x", "title" to "Wipe data folder"),
        )
        assertEquals(1, confirms.size)
        assertTrue(confirms.single().first.contains("destructive"))
        assertTrue(confirms.single().second.contains("rm -rf /data/x"))
        assertFalse(result.isError)
        assertTrue(result.content.contains("exit: 0"))
        assertTrue(result.content.contains("stdout:"))
        val sent = platform.calls.single { it.method == "runCommand" }
        assertEquals("rm -rf /data/x", sent.args["command"])
    }

    @Test
    fun runCommandCancellingAtTheGateKeepsTheShellSilent() = runBlocking {
        confirmAnswer = false
        val result = run(
            "run_command",
            argsOf("command" to "reboot", "title" to "Reboot phone"),
        )
        assertTrue(result.content.contains("Cancelled by the user"))
        assertTrue(platform.calls.none { it.method == "runCommand" })
    }

    @Test
    fun runCommandUnrestrictedModeRunsWithoutAsking() = runBlocking {
        val result = run(
            "run_command",
            argsOf("command" to "sudo rm -rf x", "title" to "Remove folder"),
            settings = Settings(permissionMode = PermissionMode.UNRESTRICTED),
        )
        assertTrue(confirms.isEmpty())
        assertFalse(result.isError)
        assertEquals(1, platform.calls.count { it.method == "runCommand" })
    }

    @Test
    fun runCommandRendersAFailedRunAsAnErrorWithTheExitCode() = runBlocking {
        platform.runResult = mapOf(
            "ok" to false,
            "exit_code" to 2,
            "stdout" to "",
            "stderr" to "no such file",
        )
        val result = run(
            "run_command",
            argsOf("command" to "ls /nope", "title" to "List missing path"),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("exit: 2"))
        assertTrue(result.content.contains("no such file"))
    }

    // ---- deferred safety_test.dart write guard ------------------------------

    @Test
    fun runCommandIsBlockedEntirelyWhenWritesAreOff() = runBlocking {
        val result = run(
            "run_command",
            argsOf("command" to "ls"),
            settings = testSettings(allowWrites = false),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("Writes are disabled"))
        assertTrue(confirms.isEmpty())
        assertTrue(platform.calls.none { it.method == "runCommand" })
    }

    // ---- extras: title/workdir/timeout, detach, timeout background ----------

    @Test
    fun runCommandRequiresATitleAndClampsTimeout() = runBlocking {
        val noTitle = run("run_command", argsOf("command" to "ls"))
        assertTrue(noTitle.isError)
        assertTrue(noTitle.content.contains("title is required"))

        val ok = run(
            "run_command",
            argsOf(
                "command" to "ls",
                "title" to "List files",
                "workdir" to " ~/proj ",
                "timeout_s" to 5000,
            ),
        )
        assertFalse(ok.isError)
        val sent = platform.calls.single { it.method == "runCommand" }
        assertEquals("List files", sent.args["title"])
        assertEquals("~/proj", sent.args["workdir"])
        assertEquals(900, sent.args["timeoutSec"])
    }

    @Test
    fun runCommandReturnsAtOnceWhenDetached() = runBlocking {
        platform.runDelayMs = 500
        val detach = CompletableDeferred<Int?>()
        detach.complete(7)
        val result = run(
            "run_command",
            argsOf("command" to "sleep 10", "title" to "Sleep"),
            settings = Settings(permissionMode = PermissionMode.UNRESTRICTED),
            detach = detach,
        )
        assertFalse(result.isError)
        assertTrue(result.content.contains("Command moved to background (job 7)"))
        val sent = platform.calls.first { it.method == "runCommand" }
        assertEquals(true, sent.args["stream"])
    }

    @Test
    fun runCommandStreamedTimeoutCompletesTheDetachSlot() = runBlocking {
        platform.runResult = mapOf(
            "ok" to false,
            "error" to "Timed out after 120s. The command may still be running in Termux.",
            "jobId" to 9,
        )
        val detach = CompletableDeferred<Int?>()
        val result = run(
            "run_command",
            argsOf("command" to "sleep 999", "title" to "Long sleep", "timeout_s" to 5),
            settings = Settings(permissionMode = PermissionMode.UNRESTRICTED),
            detach = detach,
        )
        assertFalse(result.isError)
        assertTrue(result.content.contains("still running in the background (job 9) after 5s"))
        assertTrue(detach.isCompleted)
        assertEquals(9, detach.await())
    }

    @Test
    fun cancellingAStreamedCommandCompletesTheDetachSlotAndStopsTheRace() = runBlocking {
        platform.runDelayMs = 5_000
        val detach = CompletableDeferred<Int?>()
        val job = launch(Dispatchers.Default) {
            run(
                "run_command",
                argsOf("command" to "sleep 10", "title" to "Sleep"),
                settings = Settings(permissionMode = PermissionMode.UNRESTRICTED),
                detach = detach,
            )
        }
        withTimeout(2_000) {
            while (platform.calls.none { it.method == "runCommand" }) delay(5)
        }
        job.cancel()
        job.join()
        assertTrue(detach.isCompleted)
        assertNull(detach.await())
    }

    // ---- build_apk ------------------------------------------------------------

    @Test
    fun buildApkGoesThroughThePermissionGateManualAsks() = runBlocking {
        val proj = File("$root/proj")
        proj.mkdirs()
        File(proj, "AndroidManifest.xml").writeText("<manifest/>")
        confirmAnswer = false
        val result = run(
            "build_apk",
            argsOf("project_dir" to "~/proj"),
            settings = testSettings(mode = PermissionMode.MANUAL),
        )
        assertTrue(result.content.contains("Cancelled by the user"))
        assertEquals(1, confirms.size)
        assertTrue(confirms.single().first.contains("Build an APK?"))
    }

    @Test
    fun buildApkWritesTheScriptRunsTermuxAndValidatesNames() = runBlocking {
        val proj = File("$root/proj")
        proj.mkdirs()
        File(proj, "AndroidManifest.xml").writeText("<manifest/>")

        val badName = run(
            "build_apk",
            argsOf("project_dir" to "~/proj", "output_name" to "../x"),
        )
        assertTrue(badName.isError)
        assertTrue(badName.content.contains("output_name must be a plain file name."))

        val noManifest = run("build_apk", argsOf("project_dir" to "~/nope"))
        assertTrue(noManifest.isError)
        assertTrue(noManifest.content.contains("No AndroidManifest.xml in"))

        platform.runResult = mapOf(
            "ok" to true,
            "exit_code" to 0,
            "stdout" to "APK_PATH=$root/proj/custom.apk\n",
            "stderr" to "",
        )
        val result = run(
            "build_apk",
            argsOf("project_dir" to "~/proj", "output_name" to "custom.apk"),
        )
        assertFalse(result.isError)
        assertTrue(result.content.contains("exit: 0"))
        assertTrue(result.content.contains("stdout:"))
        assertTrue(result.content.contains("APK_PATH="))
        val script = File(proj, ".mobileagent_build.sh")
        assertTrue(script.exists())
        assertTrue(script.readText().startsWith("set -eu\n"))
        val sent = platform.calls.single { it.method == "runCommand" }
        val dir = File("$root/proj").absolutePath.replace('\\', '/')
        val expectedCommand = "bash \"$dir/.mobileagent_build.sh\" \"$dir\" \"custom.apk\""
        assertEquals(expectedCommand, sent.args["command"])
        assertEquals(dir, sent.args["workdir"])
        assertEquals(900, sent.args["timeoutSec"])
    }

    @Test
    fun buildApkRefusesWritesOff() = runBlocking {
        val result = run(
            "build_apk",
            argsOf("project_dir" to "~/proj"),
            settings = Settings(allowWrites = false),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("Writes are off. Turn on \"Allow writes\" in Settings."))
    }

    // ---- install_apk ----------------------------------------------------------

    @Test
    fun installApkOpensInstallerAndHonoursTheStorageGuard() = runBlocking {
        val result = run("install_apk", argsOf("path" to "~/app.apk"))
        assertFalse(result.isError)
        assertTrue(result.content.contains("Installer opened for $root/app.apk"))
        assertEquals("$root/app.apk", platform.calls.single { it.method == "installApk" }.args["path"])

        platform.installError = IllegalArgumentException("Not an APK file: $root/x.apk")
        val failed = run("install_apk", argsOf("path" to "~/x.apk"))
        assertTrue(failed.isError)
        assertTrue(failed.content.contains("Not an APK file"))

        platform.allFiles = false
        val externalRoot = "/storage/emulated/0"
        val guarded = tool("install_apk").run(
            argsOf("path" to "$externalRoot/app.apk"),
            testCtx(
                storageRoot = externalRoot,
                platform = platform,
                settings = Settings(),
            ),
        )
        assertTrue(guarded.isError)
        assertTrue(guarded.content.contains("No storage access yet"))
    }
}
