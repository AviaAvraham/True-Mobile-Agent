// Kotlin - ui/AppThemeTest.kt - app layout stays LTR regardless of system locale
package com.mobileagent.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.LayoutDirection
import com.mobileagent.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class AppThemeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun appThemePinsLtrEvenWhenCallerIsRtl() {
        var seen: LayoutDirection? = null
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                AppTheme { seen = LocalLayoutDirection.current }
            }
        }
        composeRule.waitForIdle()
        assertEquals(LayoutDirection.Ltr, seen)
    }
}
