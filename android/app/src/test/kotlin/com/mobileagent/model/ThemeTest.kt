// Kotlin - model/ThemeTest.kt - palette, accent override and typography values
package com.mobileagent.model

import androidx.compose.ui.graphics.Color
import com.mobileagent.ui.theme.AppPalette
import com.mobileagent.ui.theme.appColorScheme
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThemeTest {

    @After
    fun tearDown() {
        AppPalette.resetAccent()
    }

    private fun overrides(vararg pairs: Pair<String, String>): Map<String, kotlinx.serialization.json.JsonElement> =
        pairs.associate { (k, v) -> k to JsonPrimitive(v) }

    @Test
    fun paletteMatchesExactSpectrumSectionsHexValues() {
        assertEquals(Color(0xFF15171B), AppPalette.ink)
        assertEquals(Color(0xFF1E2127), AppPalette.panel)
        assertEquals(Color(0xFF2A2F38), AppPalette.panelHi)
        assertEquals(Color(0xFF242932), AppPalette.field)
        assertEquals(Color(0xFF404857), AppPalette.line)
        assertEquals(Color(0xFFEDEFF3), AppPalette.text)
        assertEquals(Color(0xFFAFB7C3), AppPalette.dim)
        assertEquals(Color(0xFF8B94A3), AppPalette.faint)
        assertEquals(Color(0xFFF87171), AppPalette.danger)
        assertEquals(Color(0x22F87171), AppPalette.dangerSoft)
        assertEquals(Color(0xFF4ADE80), AppPalette.ok)
        assertEquals(Color(0xFFFBBF24), AppPalette.warn)
        assertEquals(Color(0xFF7DD3FC), AppPalette.info)
        assertEquals(Color(0xFF2DD4BF), AppPalette.accent)
        assertEquals(0.18f, AppPalette.accentSoft.alpha, 0.001f)
    }

    @Test
    fun accentOverrideParsesRrGgBbLikeRuntimeConfig() {
        // Dart RuntimeConfig.accent: '#RRGGBB' or RRGGBB gets an FF alpha.
        assertEquals(0xFFFF8800.toInt(), RuntimeConfig.accent(overrides("accent" to "#FF8800")))
        assertEquals(0xFFFF8800.toInt(), RuntimeConfig.accent(overrides("accent" to "FF8800")))
        assertEquals(0x80FF8800.toInt(), RuntimeConfig.accent(overrides("accent" to "80FF8800")))
        assertEquals(0x00ABCDEF, RuntimeConfig.accent(overrides("accent" to "#00abcdef")))
        assertNull(RuntimeConfig.accent(overrides("accent" to "zzz")))
        assertNull(RuntimeConfig.accent(overrides("accent" to "")))
        assertNull(RuntimeConfig.accent(emptyMap()))
        assertNull(
            RuntimeConfig.accent(mapOf("accent" to JsonPrimitive(42))),
        )
    }

    @Test
    fun setAccentRestylesAccentAndSoftVariantThenResets() {
        AppPalette.setAccentColor(0xFFFF8800.toInt())
        assertEquals(Color(0xFFFF8800), AppPalette.accent)
        assertEquals(Color(0xFFFF8800).copy(alpha = 0.18f), AppPalette.accentSoft)
        val scheme = appColorScheme()
        assertEquals(Color(0xFFFF8800), scheme.primary)
        assertEquals(Color(0xFFFF8800), scheme.secondary)
        assertEquals(AppPalette.panel, scheme.surface)
        assertEquals(AppPalette.text, scheme.onSurface)
        assertEquals(AppPalette.line, scheme.outline)
        assertEquals(AppPalette.panelHi, scheme.surfaceContainerHighest)
        AppPalette.resetAccent()
        assertEquals(Color(0xFF2DD4BF), AppPalette.accent)
    }

    @Test
    fun monoStyleMatchesDartKMonospace() {
        val style = AppPalette.mono()
        assertEquals(AppPalette.monoFamily, style.fontFamily)
        assertEquals(12.5f, style.fontSize.value, 0.001f)
        assertEquals(17.5f, style.lineHeight.value, 0.01f)
        assertEquals(AppPalette.dim, style.color)
    }
}
