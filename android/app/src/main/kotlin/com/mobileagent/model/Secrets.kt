// Kotlin - model/Secrets.kt - build-time provider defaults
package com.mobileagent.model

import com.mobileagent.BuildConfig

/** Build-time secrets holder. Values come from BuildConfig (populated from
 * the optional gitignored android/secrets.properties or env); tests can
 * override [Settings.secrets] with an instance of this class. */
data class Secrets(
    val apiKey: String = "",
    val baseUrl: String = "",
    val model: String = "",
    val modelSeesImages: Boolean = true,
    val maxTokens: Int = 0,
    val fallbackModels: List<String> = emptyList(),
) {
    companion object {
        fun fromBuildConfig(): Secrets = Secrets(
            apiKey = BuildConfig.MOBILEAGENT_API_KEY,
            baseUrl = BuildConfig.MOBILEAGENT_BASE_URL,
            model = BuildConfig.MOBILEAGENT_MODEL,
            modelSeesImages = BuildConfig.MOBILEAGENT_MODEL_SEES_IMAGES,
            maxTokens = BuildConfig.MOBILEAGENT_MAX_TOKENS,
            fallbackModels = parseFallbackModels(BuildConfig.MOBILEAGENT_FALLBACK_MODELS),
        )

        fun parseFallbackModels(raw: String): List<String> =
            raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }
}
