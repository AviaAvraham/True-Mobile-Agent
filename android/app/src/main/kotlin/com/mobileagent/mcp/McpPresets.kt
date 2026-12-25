// Kotlin - mcp/McpPresets.kt - Phase 5d port of lib/core/mcp.dart presets
//
// The 8 baseline Google Workspace MCP presets, the unified-scope union in
// baseline order, and applyGoogleConnection (one shared token across selected
// presets, unselected baseline servers disabled but kept with cached tools).
package com.mobileagent.mcp

import com.mobileagent.tools.McpServerConfig
import com.mobileagent.tools.mcpSlug

/**
 * Bundled Android-type client ID for Google presets: bound to package
 * `com.mobileagent` + signing SHA-1, secretless by design (PKCE only). The
 * manifest scheme `com.googleusercontent.apps.<id>` must match this ID. A
 * per-server Client ID pasted in Settings overrides it.
 */
const val kDefaultGoogleOAuthClientId: String =
    "498086483379-h93i8ikkr6cnmhjnapcrf5acir6jjcs0.apps.googleusercontent.com"

/**
 * Secret for manual Desktop-type clients only (bundled Android client
 * ignores it). Desktop endpoints require it on exchange + refresh even
 * though installed-app secrets are not treated as confidential.
 */
const val kDefaultGoogleOAuthClientSecret: String = ""

data class McpPreset(
    val name: String,
    val endpoint: String,
    val blurb: String,
    /** OAuth scopes the in-app sign-in requests for this server. */
    val scopes: List<String> = emptyList(),
)

/** Official remote servers worth offering out of the box. */
val baselineMcpServers: List<McpPreset> = listOf(
    McpPreset(
        name = "Gmail",
        endpoint = "https://gmailmcp.googleapis.com/mcp/v1",
        blurb = "Search and read mail, manage drafts and labels",
        scopes = listOf("https://www.googleapis.com/auth/gmail.modify"),
    ),
    McpPreset(
        name = "Drive",
        endpoint = "https://drivemcp.googleapis.com/mcp/v1",
        blurb = "Find, read and upload files",
        scopes = listOf("https://www.googleapis.com/auth/drive"),
    ),
    McpPreset(
        name = "Calendar",
        endpoint = "https://calendarmcp.googleapis.com/mcp/v1",
        blurb = "List, search and manage events",
        scopes = listOf("https://www.googleapis.com/auth/calendar"),
    ),
    McpPreset(
        name = "Docs",
        endpoint = "https://docsmcp.googleapis.com/mcp/v1",
        blurb = "Read and edit documents",
        scopes = listOf("https://www.googleapis.com/auth/documents"),
    ),
    McpPreset(
        name = "Sheets",
        endpoint = "https://sheetsmcp.googleapis.com/mcp/v1",
        blurb = "Read and edit spreadsheets",
        scopes = listOf("https://www.googleapis.com/auth/spreadsheets"),
    ),
    McpPreset(
        name = "Slides",
        endpoint = "https://slidesmcp.googleapis.com/mcp/v1",
        blurb = "Read and edit presentations",
        scopes = listOf("https://www.googleapis.com/auth/presentations"),
    ),
    McpPreset(
        name = "Chat",
        endpoint = "https://chatmcp.googleapis.com/mcp/v1",
        blurb = "Read spaces and send messages",
        scopes = listOf(
            "https://www.googleapis.com/auth/chat.spaces.readonly",
            "https://www.googleapis.com/auth/chat.messages.create",
        ),
    ),
    McpPreset(
        name = "Tasks",
        endpoint = "https://tasksmcp.googleapis.com/mcp/v1",
        blurb = "List and manage task lists",
        scopes = listOf("https://www.googleapis.com/auth/tasks"),
    ),
)

/** Union of scopes for the baseline presets at [endpoints], baseline order. */
fun baselineScopesFor(endpoints: Set<String>): List<String> {
    val seen = mutableSetOf<String>()
    val out = mutableListOf<String>()
    for (preset in baselineMcpServers) {
        if (preset.endpoint !in endpoints) continue
        for (scope in preset.scopes) {
            if (seen.add(scope)) out.add(scope)
        }
    }
    return out
}

/**
 * A connected Google config whose grant already covers [scopes], so a
 * unified re-connect can reuse its token instead of signing in again.
 */
fun reusableGoogleConfig(
    servers: List<McpServerConfig>,
    scopes: List<String>,
): McpServerConfig? {
    for (s in servers) {
        if (s.isGoogle &&
            s.token.isNotEmpty() &&
            s.refreshToken.isNotEmpty() &&
            s.scopes.toSet().containsAll(scopes)
        ) {
            return s
        }
    }
    return null
}

/**
 * Server list after one unified Google sign-in: selected presets get the
 * shared token (union scopes recorded on each), unselected baseline servers
 * are disabled (kept, with their cached tools), everything else — custom
 * servers, duplicate-endpoint entries — passes through untouched.
 */
fun applyGoogleConnection(
    servers: List<McpServerConfig>,
    endpoints: Set<String>,
    token: String,
    refreshToken: String,
    clientId: String,
    clientSecret: String,
    accessExpiryMs: Long,
): List<McpServerConfig> {
    val scopes = baselineScopesFor(endpoints)
    val byEndpoint = baselineMcpServers.associateBy { it.endpoint }
    val seen = mutableSetOf<String>()
    val out = mutableListOf<McpServerConfig>()
    for (s in servers) {
        // Saved configs may still point at the old /mcp/v1self endpoints;
        // canonicalize them onto the preset's /mcp/v1 endpoint.
        val canonical = if (s.endpoint.endsWith("/mcp/v1self")) {
            s.endpoint.substring(0, s.endpoint.length - "v1self".length) + "v1"
        } else {
            s.endpoint
        }
        val preset = byEndpoint[canonical]
        if (preset == null || !seen.add(preset.endpoint)) {
            out.add(s)
            continue
        }
        if (preset.endpoint in endpoints) {
            out.add(
                s.copy(
                    endpoint = preset.endpoint,
                    enabled = true,
                    token = token,
                    refreshToken = refreshToken,
                    clientId = clientId,
                    clientSecret = clientSecret,
                    accessExpiryMs = accessExpiryMs,
                    scopes = scopes,
                    lastError = "",
                ),
            )
        } else {
            out.add(s.copy(endpoint = preset.endpoint, enabled = false))
        }
    }
    for (preset in baselineMcpServers) {
        if (preset.endpoint in endpoints && seen.add(preset.endpoint)) {
            out.add(
                McpServerConfig(
                    id = mcpSlug(preset.name),
                    name = preset.name,
                    endpoint = preset.endpoint,
                    token = token,
                    refreshToken = refreshToken,
                    clientId = clientId,
                    clientSecret = clientSecret,
                    accessExpiryMs = accessExpiryMs,
                    scopes = scopes,
                ),
            )
        }
    }
    return out
}
