// Kotlin - androidTest/support/A11yTestSupport.kt - shared accessibility,
// overlay-window and native-tool helpers for the 8b instrumentation suite.
//
// Pattern from ScreenRefsTest / AccessibilitySmokeTest: keep ONE UiAutomation
// acquired with FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES for the whole test
// class (a second getUiAutomation without the flag tears our a11y service down
// mid-test). Overlay detection parses `dumpsys window windows` like
// tools/ui-cases/run-lifecycle.case.ps1 Get-OverlayWindows: the screen-control
// bar is a TYPE_ACCESSIBILITY_OVERLAY window of the bare package, so its window
// title carries no '/' (and/or ty=2032). Never uiautomator-dump while the bar
// is up: on MIUI a dump tears the service down and rebinds it (overlay-proof.ps1).
package com.mobileagent.support

import android.app.UiAutomation
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.provider.Settings as AndroidSettings
import androidx.test.platform.app.InstrumentationRegistry
import com.mobileagent.A11yService
import com.mobileagent.app.MobileAgentApp
import com.mobileagent.model.Settings
import com.mobileagent.platform.PlatformFacade
import com.mobileagent.tools.PlatformFacadeToolPlatform
import com.mobileagent.tools.ToolContext
import com.mobileagent.tools.ToolDef
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.buildTools
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assume

object A11yTestSupport {

    /** One UiAutomation for the class, keeping the real a11y service live. */
    fun uiAutomation(): UiAutomation {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        return checkNotNull(
            instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES),
        ) { "UiAutomation with FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES is unavailable" }
    }

    /** Settings.Secure enabled-services list names our A11yService. */
    fun isA11yEnabledInSettings(context: Context): Boolean {
        val expected = "${context.packageName}/${A11yService::class.java.name}"
        val enabled = AndroidSettings.Secure.getString(
            context.contentResolver,
            AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    /** enabled && connected from [PlatformFacade.accessibilityStatus]. */
    fun isBound(status: Map<String, Boolean>): Boolean =
        status["enabled"] == true && status["connected"] == true

    /**
     * JUnit assumption: skip the test with a clear message when the
     * accessibility service is not enabled AND bound right now. CI gates this
     * with tools/ci/prepare-emulator.sh; a physical phone with
     * tools/grant-permissions.ps1.
     */
    fun assumeAccessibilityBound(
        facade: PlatformFacade,
        context: Context? = null,
    ): Map<String, Boolean> {
        // am instrument force-stops the app before starting the test process;
        // MIUI can take a few seconds to bind the enabled service again.
        val deadline = System.currentTimeMillis() + 8_000
        var status = runBlocking { facade.accessibilityStatus() }
        while (!isBound(status) && System.currentTimeMillis() < deadline) {
            Thread.sleep(200)
            status = runBlocking { facade.accessibilityStatus() }
        }
        val setting = context?.let { isA11yEnabledInSettings(it) }
        Assume.assumeTrue(
            "SKIPPED: accessibility service not bound (enabled=${status["enabled"]}, " +
                "connected=${status["connected"]}" +
                (if (setting == null) "" else ", settings=$setting") +
                "). Run tools/grant-permissions.ps1 -Serial <serial> (or " +
                "tools/ci/prepare-emulator.sh), open the app once and retry.",
            isBound(status),
        )
        return status
    }

    /**
     * Non-throwing variant of [assumeAccessibilityBound]: prints SKIPPED and
     * returns false so the caller can `return@runBlocking` like ScreenRefsTest.
     */
    fun assertA11yOrSkip(facade: PlatformFacade, tag: String = ""): Boolean {
        val status = runBlocking { facade.accessibilityStatus() }
        if (isBound(status)) return true
        println(
            "SKIPPED${if (tag.isEmpty()) "" else " ($tag)"}: accessibility service not bound " +
                "(enabled=${status["enabled"]}, connected=${status["connected"]}). Run " +
                "tools/grant-permissions.ps1 -Serial <serial> and retry.",
        )
        return false
    }

    // ---- shell / overlay window detection -----------------------------------

    /** Runs a shell command through the retained UiAutomation and returns stdout. */
    fun shell(ui: UiAutomation, command: String): String {
        val pfd = ui.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd)
            .bufferedReader()
            .use { it.readText() }
    }

    private val numberedHeader =
        Regex("""Window #\d+ Window\{\S+ u\d+ ([^\s}]+)""")
    private val plainHeader =
        Regex("""Window\{\S+ u\d+ ([^\s}]+)""")
    private val overlayTypeMarkers = listOf("ty=2032", "ty=ACCESSIBILITY_OVERLAY")

    /**
     * Counts accessibility-overlay windows of [packageName] in a
     * `dumpsys window` dump. Port of run-lifecycle.case.ps1 Get-OverlayWindows:
     * a window block belongs to the package when a line names
     * `package=<pkg>`, and it is the bar (not an Activity window) when the
     * window title has no '/' (e.g. `Window{ab12 u0 com.mobileagent}`) or the
     * attributes say `ty=2032` / `ty=ACCESSIBILITY_OVERLAY`.
     */
    fun parseOverlayWindowCount(dump: String, packageName: String): Int {
        var count = 0
        var title: String? = null
        val block = StringBuilder()
        fun finish() {
            val current = title ?: return
            val text = block.toString()
            title = null
            block.setLength(0)
            val ownPackage = text.contains("package=$packageName") ||
                text.contains("pkg=$packageName")
            if (!ownPackage) return
            val overlayType = overlayTypeMarkers.any { text.contains(it) }
            if (overlayType || !current.contains('/')) count++
        }
        for (line in dump.lineSequence()) {
            val numbered = numberedHeader.find(line)
            val header = if (numbered != null) {
                numbered
            } else {
                val trimmed = line.trimStart()
                if (trimmed.startsWith("Window{")) plainHeader.find(line) else null
            }
            if (header != null) {
                finish()
                title = header.groupValues[1]
            } else if (title != null) {
                block.appendLine(line)
            }
        }
        finish()
        return count
    }

    /** Live overlay window count from `dumpsys window windows` (fallback `dumpsys window`). */
    fun overlayWindowCount(ui: UiAutomation, packageName: String): Int {
        var dump = try {
            shell(ui, "dumpsys window windows")
        } catch (_: Throwable) {
            ""
        }
        if (dump.isBlank() || !dump.contains("Window") || dump.contains("Unknown argument")) {
            dump = try {
                shell(ui, "dumpsys window")
            } catch (_: Throwable) {
                ""
            }
        }
        return parseOverlayWindowCount(dump, packageName)
    }

    /**
     * Bounded wait for the overlay count to reach the wanted state (>= 1 when
     * [wantUp], 0 otherwise). Returns elapsed ms from [startedAtMs] (default
     * now) or -1 on timeout. No fixed sleeps beyond the 200 ms sample step.
     */
    fun waitForOverlay(
        ui: UiAutomation,
        packageName: String,
        wantUp: Boolean,
        timeoutMs: Long,
        startedAtMs: Long = System.currentTimeMillis(),
    ): Long {
        val deadline = startedAtMs + timeoutMs
        while (true) {
            val count = overlayWindowCount(ui, packageName)
            val ok = if (wantUp) count >= 1 else count == 0
            if (ok) return System.currentTimeMillis() - startedAtMs
            if (System.currentTimeMillis() >= deadline) return -1
            Thread.sleep(200)
        }
    }

    // ---- permissions / packages --------------------------------------------

    fun permissionGranted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun packageInstalled(context: Context, packageName: String): Boolean = try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: Throwable) {
        false
    }

    // ---- native tool helpers -------------------------------------------------

    fun toolsByName(): Map<String, ToolDef> = buildTools().associateBy { it.name }

    /**
     * ToolContext wired to the real [PlatformFacade] (native services, no
     * mocks) for direct tool invocations from instrumentation. Confirmations
     * default to denied: instrumentation that expects an ask asserts the
     * refusal copy instead of blocking on a dialog.
     */
    fun toolContext(
        app: MobileAgentApp,
        settings: Settings? = null,
        confirm: suspend (String, String) -> Boolean = { _, _ -> false },
    ): ToolContext = ToolContext(
        settings = settings ?: app.container.appState.settings.value,
        confirm = confirm,
        storageRoot = app.filesDir.absolutePath,
        platform = PlatformFacadeToolPlatform(app.container.facade),
        app = app,
    )

    suspend fun callTool(
        tools: Map<String, ToolDef>,
        name: String,
        args: JsonObject,
        ctx: ToolContext,
    ): ToolResult {
        val tool = tools[name] ?: throw AssertionError("tool $name is missing from buildTools()")
        return tool.run(args, ctx)
    }
}
