// Kotlin - model/Settings.kt - provider config and permission mode
package com.mobileagent.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put

/** Common contract for user-chosen discrete settings rendered as chip groups. */
interface SettingChoice {
    val wire: String
    val label: String
    val detail: String
}

/** How much the agent may do without asking. Chosen by the user only. */
enum class PermissionMode(override val wire: String) : SettingChoice {
    MANUAL("manual"),
    AUTO("auto"),
    UNRESTRICTED("unrestricted");

    override val label: String
        get() = when (this) {
            MANUAL -> "Manual"
            AUTO -> "Auto"
            UNRESTRICTED -> "Unrestricted"
        }

    override val detail: String
        get() = when (this) {
            MANUAL -> "Ask before every shell command or write."
            AUTO -> "A small model classifies each command; risky ones ask."
            UNRESTRICTED -> "Run everything without asking."
        }

    companion object {
        fun fromWire(value: Any?, legacyAutoApprove: Boolean = false): PermissionMode {
            val name = value as? String
            return entries.firstOrNull { it.wire == name }
                ?: if (legacyAutoApprove) UNRESTRICTED else MANUAL
        }
    }
}

/** Whether Mobile Agent brings itself back to the foreground after screen control. */
enum class ReturnToChatMode(override val wire: String) : SettingChoice {
    AUTO("auto"),
    ALWAYS("always"),
    NEVER("never");

    override val label: String
        get() = when (this) {
            AUTO -> "Auto"
            ALWAYS -> "Always"
            NEVER -> "Never"
        }

    override val detail: String
        get() = when (this) {
            AUTO -> "Agent decides: stay in target app after actions, return for answers."
            ALWAYS -> "Always bring Mobile Agent back to the front when done."
            NEVER -> "Stay in the app being controlled and show a brief toast."
        }

    /**
     * Resolves whether the app should jump to the foreground.
     * Errors and step-limit aborts always return so the user sees why it stopped.
     */
    fun shouldBringToFront(agentHint: Boolean? = null, failed: Boolean = false): Boolean {
        if (failed) return true
        return when (this) {
            ALWAYS -> true
            NEVER -> false
            AUTO -> agentHint ?: true
        }
    }

    companion object {
        fun fromWire(value: Any?): ReturnToChatMode {
            val name = value as? String
            return entries.firstOrNull { it.wire == name } ?: AUTO
        }
    }
}

/** Presets that only need a base URL (and sometimes a model) to be usable. */
data class ProviderPreset(
    val id: String,
    val label: String,
    val baseUrl: String,
    val model: String? = null,
    val vision: Boolean = true,
    val hint: String = "",
) {
    companion object {
        val opencode = ProviderPreset(
            id = "opencode",
            label = "OpenCode Go",
            baseUrl = "https://opencode.ai/inference/go/openai/v1",
            model = "qwen3.8-flash",
            hint = "Subscription key from opencode.ai/console",
        )
        val openrouter = ProviderPreset(
            id = "openrouter",
            label = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            model = "anthropic/claude-sonnet-4.5",
            hint = "One key, every model",
        )
        val openai = ProviderPreset(
            id = "openai",
            label = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-4o-mini",
            hint = "Uses /chat/completions",
        )
        val groq = ProviderPreset(
            id = "groq",
            label = "Groq",
            baseUrl = "https://api.groq.com/openai/v1",
            model = "llama-3.3-70b-versatile",
            hint = "Fast free tier, low token limits",
        )
        val gemini = ProviderPreset(
            id = "gemini",
            label = "Google Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            model = "gemini-3.5-flash-lite",
            hint = "Free key from aistudio.google.com/apikey",
        )
        val custom = ProviderPreset(
            id = "custom",
            label = "Custom",
            baseUrl = "",
            hint = "Any OpenAI-compatible base URL",
        )

        val all: List<ProviderPreset> = listOf(
            opencode,
            openrouter,
            openai,
            groq,
            gemini,
            custom,
        )

        fun byId(id: String): ProviderPreset = all.firstOrNull { it.id == id } ?: custom
    }
}

class Settings(
    val provider: String = "opencode",
    baseUrl: String? = null,
    val apiKey: String = "",
    model: String? = null,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val maxSteps: Int = 0,
    val stream: Boolean = true,
    val allowWrites: Boolean = true,
    val confirmDestructive: Boolean = true,
    permissionMode: PermissionMode? = null,
    legacyAutoApproveShell: Boolean? = null,
    val returnToChatMode: ReturnToChatMode = ReturnToChatMode.AUTO,
    val classifierModel: String = "",
    val showToolDetails: Boolean = false,
    vision: Boolean? = null,
    val onboarded: Boolean = false,
    val systemPrompt: String = "",
    fallbackModels: List<String>? = null,
    val keys: Map<String, String> = emptyMap(),
    val recentModels: List<String> = emptyList(),
    val favoriteModels: List<String> = emptyList(),
    val effortByModel: Map<String, String> = emptyMap(),
    val responsesModels: Set<String> = emptySet(),
) {
    val baseUrl: String = if (baseUrl == null || baseUrl.trim().isEmpty()) defaultBaseUrl else baseUrl
    val model: String = if (model == null || model.trim().isEmpty()) defaultModel else model
    val permissionMode: PermissionMode = permissionMode
        ?: if (legacyAutoApproveShell == true) PermissionMode.UNRESTRICTED else PermissionMode.MANUAL
    val vision: Boolean = vision ?: secrets.modelSeesImages
    val fallbackModels: List<String> = fallbackModels ?: emptyList()

    val classifierModelOverride: String get() = classifierModel.trim()

    val effectiveClassifierModel: String get() =
        if (classifierModelOverride.isEmpty()) model else classifierModelOverride

    /** Kept as a readable alias: the old boolean meant "never ask". */
    val autoApproveShell: Boolean get() = permissionMode == PermissionMode.UNRESTRICTED

    fun effortFor(id: String): String? = effortByModel[id]

    fun usesResponses(id: String): Boolean = responsesModels.contains(id)

    fun withEffort(modelId: String, level: String?): Settings {
        val next = effortByModel.toMutableMap()
        if (level == null || level.isEmpty()) {
            next.remove(modelId)
        } else {
            next[modelId] = level
        }
        return copyWith(effortByModel = next)
    }

    val effectiveApiKey: String
        get() {
            val typed = apiKey.trim()
            if (typed.isNotEmpty()) return typed
            val saved = (keys[provider] ?: "").trim()
            if (saved.isNotEmpty()) return saved
            return if (provider == "opencode") secrets.apiKey else ""
        }

    val hasKey: Boolean get() = effectiveApiKey.isNotEmpty()

    fun copyWith(
        provider: String? = null,
        baseUrl: String? = null,
        apiKey: String? = null,
        model: String? = null,
        temperature: Double? = null,
        clearTemperature: Boolean = false,
        maxTokens: Int? = null,
        clearMaxTokens: Boolean = false,
        maxSteps: Int? = null,
        stream: Boolean? = null,
        allowWrites: Boolean? = null,
        confirmDestructive: Boolean? = null,
        permissionMode: PermissionMode? = null,
        autoApproveShell: Boolean? = null,
        returnToChatMode: ReturnToChatMode? = null,
        classifierModel: String? = null,
        showToolDetails: Boolean? = null,
        vision: Boolean? = null,
        onboarded: Boolean? = null,
        systemPrompt: String? = null,
        fallbackModels: List<String>? = null,
        keys: Map<String, String>? = null,
        recentModels: List<String>? = null,
        favoriteModels: List<String>? = null,
        effortByModel: Map<String, String>? = null,
        responsesModels: Set<String>? = null,
    ): Settings = Settings(
        provider = provider ?: this.provider,
        baseUrl = baseUrl ?: this.baseUrl,
        apiKey = apiKey ?: this.apiKey,
        model = model ?: this.model,
        temperature = if (clearTemperature) null else (temperature ?: this.temperature),
        maxTokens = if (clearMaxTokens) null else (maxTokens ?: this.maxTokens),
        maxSteps = maxSteps ?: this.maxSteps,
        stream = stream ?: this.stream,
        allowWrites = allowWrites ?: this.allowWrites,
        confirmDestructive = confirmDestructive ?: this.confirmDestructive,
        permissionMode = permissionMode ?: (
            if (autoApproveShell == null) {
                this.permissionMode
            } else if (autoApproveShell) {
                PermissionMode.UNRESTRICTED
            } else {
                PermissionMode.MANUAL
            }
            ),
        returnToChatMode = returnToChatMode ?: this.returnToChatMode,
        classifierModel = classifierModel ?: this.classifierModel,
        showToolDetails = showToolDetails ?: this.showToolDetails,
        vision = vision ?: this.vision,
        onboarded = onboarded ?: this.onboarded,
        systemPrompt = systemPrompt ?: this.systemPrompt,
        fallbackModels = fallbackModels ?: this.fallbackModels,
        keys = keys ?: this.keys,
        recentModels = recentModels ?: this.recentModels,
        favoriteModels = favoriteModels ?: this.favoriteModels,
        effortByModel = effortByModel ?: this.effortByModel,
        responsesModels = responsesModels ?: this.responsesModels,
    )

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("provider", provider)
        put("baseUrl", baseUrl)
        put("apiKey", apiKey)
        put("model", model)
        if (temperature != null) put("temperature", temperature) else put("temperature", JsonNull)
        if (maxTokens != null) put("maxTokens", maxTokens) else put("maxTokens", JsonNull)
        put("maxSteps", maxSteps)
        put("stream", stream)
        put("allowWrites", allowWrites)
        put("confirmDestructive", confirmDestructive)
        put("permissionMode", permissionMode.wire)
        put("autoApproveShell", autoApproveShell)
        put("returnToChatMode", returnToChatMode.wire)
        put("classifierModel", classifierModel)
        put("showToolDetails", showToolDetails)
        put("vision", vision)
        put("onboarded", onboarded)
        put("systemPrompt", systemPrompt)
        put("fallbackModels", buildJsonArray { fallbackModels.forEach { add(it) } })
        put("keys", buildJsonObject { keys.forEach { (k, v) -> put(k, v) } })
        put("recentModels", buildJsonArray { recentModels.forEach { add(it) } })
        put("favoriteModels", buildJsonArray { favoriteModels.forEach { add(it) } })
        put("effortByModel", buildJsonObject { effortByModel.forEach { (k, v) -> put(k, v) } })
        put("responsesModels", buildJsonArray { responsesModels.forEach { add(it) } })
    }

    fun toJsonString(): String = tolerantJson.encodeToString(SettingsSerializer, this)

    companion object {
        @Volatile
        var secrets: Secrets = Secrets.fromBuildConfig()

        val defaultBaseUrl: String
            get() = secrets.baseUrl.trim().ifEmpty { ProviderPreset.openrouter.baseUrl }

        val defaultModel: String
            get() = secrets.model.trim().ifEmpty { ProviderPreset.openrouter.model!! }

        val defaultFallbackModels: List<String>
            get() = secrets.fallbackModels.toList()

        fun fromJsonObject(json: JsonObject): Settings {
            val keys = mutableMapOf<String, String>()
            json["keys"].asObjectOrNull()?.forEach { (key, value) ->
                val text = value.asStringOrNull()
                if (text != null) keys[key] = text
            }
            val provider = json["provider"].asStringOrNull() ?: "opencode"
            val apiKey = json["apiKey"].asStringOrNull() ?: keys[provider] ?: ""
            val permissionNode = json["permissionMode"]
            val hasMode = permissionNode != null && permissionNode !is JsonNull
            val permissionMode = if (hasMode) {
                PermissionMode.fromWire(permissionNode.asStringOrNull())
            } else {
                null
            }
            val legacyAutoApprove = if (hasMode) {
                null
            } else {
                json["autoApproveShell"].asBoolOrNull() ?: false
            }
            return Settings(
                provider = provider,
                baseUrl = json["baseUrl"].asStringOrNull(),
                apiKey = apiKey,
                model = json["model"].asStringOrNull(),
                temperature = json["temperature"].asDoubleOrNull(),
                maxTokens = json["maxTokens"].asIntOrNull(),
                maxSteps = json["maxSteps"].asIntOrNull() ?: 0,
                stream = json["stream"].asBoolOrNull() ?: true,
                allowWrites = json["allowWrites"].asBoolOrNull() ?: true,
                confirmDestructive = json["confirmDestructive"].asBoolOrNull() ?: true,
                permissionMode = permissionMode,
                legacyAutoApproveShell = legacyAutoApprove,
                returnToChatMode = ReturnToChatMode.fromWire(json["returnToChatMode"]?.asStringOrNull()),
                classifierModel = json["classifierModel"].asStringOrNull() ?: "",
                showToolDetails = json["showToolDetails"].asBoolOrNull() ?: false,
                vision = json["vision"].asBoolOrNull(),
                onboarded = json["onboarded"].asBoolOrNull() ?: false,
                systemPrompt = json["systemPrompt"].asStringOrNull() ?: "",
                fallbackModels = json["fallbackModels"].asArrayOrNull()?.mapNotNull { element ->
                    element.asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                } ?: emptyList(),
                keys = keys,
                recentModels = json["recentModels"].asArrayOrNull()?.mapNotNull { element ->
                    element.asStringOrNull()?.takeIf { it.isNotEmpty() }
                } ?: emptyList(),
                favoriteModels = json["favoriteModels"].asArrayOrNull()?.mapNotNull { element ->
                    element.asStringOrNull()?.takeIf { it.isNotEmpty() }
                } ?: emptyList(),
                effortByModel = buildMap {
                    json["effortByModel"].asObjectOrNull()?.forEach { (key, value) ->
                        val text = value.asStringOrNull()
                        if (text != null && text.isNotEmpty()) put(key, text)
                    }
                },
                responsesModels = (json["responsesModels"].asArrayOrNull()?.mapNotNull { element ->
                    element.asStringOrNull()?.takeIf { it.isNotEmpty() }
                } ?: emptyList()).toSet(),
            )
        }

        fun fromJsonString(raw: String): Settings =
            tolerantJson.decodeFromString(SettingsSerializer, raw)
    }
}

object SettingsSerializer : JsonElementSerializer<Settings>("Settings") {
    override fun toJson(value: Settings): JsonObject = value.toJsonObject()
    override fun fromJson(json: JsonObject): Settings = Settings.fromJsonObject(json)
}

/** Display label for an effort override; empty/null is the provider default. */
fun effortLabel(value: String?): String {
    if (value == null || value.isEmpty()) return "Default"
    return value[0].uppercaseChar() + value.substring(1)
}

/** Reasoning levels strongest first; unknown levels keep provider order. */
fun orderedEfforts(levels: List<String>): List<String> {
    val known = listOf("max", "high", "medium", "low", "minimal")
    val left = levels.toMutableList()
    val ordered = ArrayList<String>()
    for (level in known) {
        for (candidate in levels) {
            if (candidate.lowercase() == level) ordered.add(candidate)
        }
        left.removeAll { it.lowercase() == level }
    }
    ordered.addAll(left)
    return ordered
}
