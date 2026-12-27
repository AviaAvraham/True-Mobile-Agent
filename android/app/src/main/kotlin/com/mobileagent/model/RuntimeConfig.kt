// Kotlin - model/RuntimeConfig.kt - agent-editable settings whitelist
package com.mobileagent.model

import kotlinx.serialization.json.JsonElement

/** Pure half of runtime_config.dart: applies the model-writable override map
 * over saved settings. The security/gate keys are never read from the file. */
object RuntimeConfig {
    const val FILE_NAME = "agent-config.json"

    /** Accent colour override, `#RRGGBB` → ARGB int. Null when absent or invalid. */
    fun accent(overrides: Map<String, JsonElement>): Int? {
        val raw = overrides["accent"].asStringOrNull() ?: return null
        var hex = raw.trim().removePrefix("#")
        if (hex.length == 6) hex = "FF$hex"
        return hex.toLongOrNull(16)?.toInt()
    }

    fun apply(base: Settings, overrides: Map<String, JsonElement>): Settings {
        if (overrides.isEmpty()) return base

        fun asString(value: JsonElement?): String? =
            value.asStringOrNull()?.takeIf { it.trim().isNotEmpty() }

        val temperature = if (overrides.containsKey("temperature")) {
            overrides["temperature"].asDoubleOrNull()
        } else {
            base.temperature
        }
        val maxTokens = if (overrides.containsKey("maxTokens")) {
            overrides["maxTokens"].asIntOrNull()
        } else {
            base.maxTokens
        }
        val maxSteps = (overrides["maxSteps"].asIntOrNull() ?: base.maxSteps)
            .coerceIn(0, 10000)

        return Settings(
            provider = base.provider,
            keys = base.keys,
            apiKey = base.apiKey,
            baseUrl = asString(overrides["baseUrl"]) ?: base.baseUrl,
            model = asString(overrides["model"]) ?: base.model,
            temperature = temperature,
            maxTokens = maxTokens,
            maxSteps = maxSteps,
            stream = overrides["stream"].asBoolOrNull() ?: base.stream,
            // Security-critical flags are never taken from the model-writable file.
            allowWrites = base.allowWrites,
            confirmDestructive = base.confirmDestructive,
            permissionMode = base.permissionMode,
            returnToChatMode = base.returnToChatMode,
            classifierModel = base.classifierModel,
            showToolDetails = base.showToolDetails,
            vision = overrides["vision"].asBoolOrNull() ?: base.vision,
            onboarded = base.onboarded,
            systemPrompt = asString(overrides["systemPrompt"]) ?: base.systemPrompt,
            fallbackModels = base.fallbackModels,
            recentModels = base.recentModels,
            favoriteModels = base.favoriteModels,
            effortByModel = base.effortByModel,
            responsesModels = base.responsesModels,
        )
    }
}
