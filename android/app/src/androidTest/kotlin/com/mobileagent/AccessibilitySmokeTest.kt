// Kotlin - AccessibilitySmokeTest.kt - instrumentation smoke with UI automation kept live
package com.mobileagent

import android.app.UiAutomation
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobileagent.app.MobileAgentApp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccessibilitySmokeTest {
    @Test
    fun appLaunchAndAccessibilityStatusCallDoesNotCrash() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val uiAutomation: UiAutomation = instrumentation.getUiAutomation(
            UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES,
        )
        checkNotNull(uiAutomation)
        val app = instrumentation.targetContext.applicationContext as MobileAgentApp
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertEquals(Lifecycle.State.RESUMED, scenario.state)

            val capabilities = runBlocking { app.container.facade.capabilities() }
            assertEquals("android", capabilities["platform"])

            val status = runBlocking { app.container.facade.accessibilityStatus() }
            assertTrue(status.containsKey("enabled"))
            assertTrue(status.containsKey("connected"))
        }
    }
}
