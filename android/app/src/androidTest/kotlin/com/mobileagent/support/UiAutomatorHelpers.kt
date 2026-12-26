// Kotlin - androidTest/support/UiAutomatorHelpers.kt - UiDevice helpers for system dialogs/back
package com.mobileagent.support

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.File

/** Thin wrappers over UiAutomator's UiDevice for the bits Compose semantics cannot
 * reach: runtime-permission dialogs, real BACK key events (popups), screenshots. */
object UiAutomatorHelpers {

    fun device(): UiDevice = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    private val permissionAllowResources = listOf(
        "com.android.permissioncontroller:id/permission_allow_button",
        "com.android.permissioncontroller:id/permission_allow_foreground_only_button",
        "com.google.android.permissioncontroller:id/permission_allow_button",
        "com.google.android.permissioncontroller:id/permission_allow_foreground_only_button",
    )

    private val permissionAllowTexts = listOf(
        "Allow",
        "While using the app",
        "Only this time",
    )

    /** Clicks the allow button of a system runtime-permission dialog if one is
     * on screen right now. Returns true when a dialog was answered. */
    fun dismissSystemPermissionDialogIfPresent(): Boolean {
        val device = device()
        for (res in permissionAllowResources) {
            val button = findById(device, res) ?: continue
            if (button.isEnabled) {
                button.click()
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                return true
            }
        }
        for (label in permissionAllowTexts) {
            val button = device.findObject(By.text(label)) ?: continue
            if (button.isEnabled) {
                button.click()
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                return true
            }
        }
        return false
    }

    /** Dismisses a runtime-permission dialog even if it appears a beat late. */
    fun waitAndDismissSystemPermissionDialog(timeoutMs: Long = 3_000): Boolean {
        val device = device()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (dismissSystemPermissionDialogIfPresent()) return true
            for (res in permissionAllowResources) {
                val button = device.wait(Until.findObject(By.res(res)), 250) ?: continue
                if (button.isEnabled) {
                    button.click()
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    return true
                }
            }
        }
        return false
    }

    private fun findById(device: UiDevice, resourceName: String): UiObject2? =
        device.findObject(By.res(resourceName))

    /** Real BACK key event (closes Compose popups/drawers through the window). */
    fun pressBack(): Boolean = device().pressBack()

    fun waitForText(text: String, substring: Boolean = false, timeoutMs: Long = 10_000): Boolean {
        val selector = if (substring) By.textContains(text) else By.text(text)
        return device().wait(Until.hasObject(selector), timeoutMs)
    }

    fun takeScreenshot(file: File): Boolean {
        file.parentFile?.mkdirs()
        return device().takeScreenshot(file)
    }
}
