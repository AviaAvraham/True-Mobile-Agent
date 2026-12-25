// Kotlin - tools/AppTools.kt - built-in registry list
//
// Group 1 (files/media/shell/memory/macros/routines/config), Group 2 (screen
// & app control), Group 3 (calendar/fetch/web/open_url) and Group 4 (use_mcp)
// built in Phase 5a/5b/5c/5d — 59 built-ins in Dart order.
package com.mobileagent.tools

/**
 * Builds the built-in tool list, filtered by [capabilities] exactly like
 * `buildTools()` in tools.dart (screen tools need screenControl, open_app needs
 * apps, screenshot needs screenshots, web_* need browser).
 */
fun buildTools(
    capabilities: Map<String, Any?> = mapOf("screenControl" to true),
): List<ToolDef> {
    val tools = listOf(
        listDirTool(),
        readFileTool(),
        writeFileTool(),
        makeDirTool(),
        deletePathTool(),
        movePathTool(),
        statPathTool(),
        searchFilesTool(),
        grepFilesTool(),
        listMediaTool(),
        viewImageTool(),
        // Group 2 — screen & app control (tools.dart 1565-2356)
        uiFindTool(),
        uiTapTextTool(),
        uiScrollToTool(),
        uiWaitForTool(),
        uiHashTool(),
        uiDoTool(),
        startScreenControlTool(),
        stopScreenControlTool(),
        driveScreenControlTool(),
        uiSnapshotTool(),
        tapSequenceTool(),
        screenshotTool(),
        screenUiTool(),
        uiDumpTool(),
        tapTool(),
        longPressTool(),
        swipeTool(),
        typeTextTool(),
        pressTool(),
        openAppTool(),
        // Group 3 — calendar/location/web/fetch (tools.dart 2209-2261, 2357-2693)
        calendarTool(),
        listAppsTool(),
        clipboardTool(),
        deviceInfoTool(),
        waitTool(),
        fetchUrlTool(),
        webOpenTool(),
        webSnapshotTool(),
        webClickTextTool(),
        webClickTool(),
        webTypeTool(),
        webEvalTool(),
        webCloseTool(),
        openUrlTool(),
        // Remaining Group 1 (tools.dart 2694-3316)
        runCommandTool(),
        addRoutineTool(),
        listRoutinesTool(),
        removeRoutineTool(),
        saveMacroTool(),
        runMacroTool(),
        listMacrosTool(),
        deleteMacroTool(),
        rememberTool(),
        forgetTool(),
        selfTestTool(),
        buildApkTool(),
        installApkTool(),
        // Group 4 — MCP on-demand loading (tools.dart 3317-3417)
        useMcpTool(),
    )
    return filterToolsForCapabilities(tools, capabilities)
}
