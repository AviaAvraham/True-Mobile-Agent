// Kotlin - androidTest/support/ScreenshotOnFailureRule.kt - PNG capture on test failure
@file:Suppress("DEPRECATION")
package com.mobileagent.support

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.screenshot.ScreenCapture
import androidx.test.runner.screenshot.ScreenCaptureProcessor
import androidx.test.runner.screenshot.Screenshot
import androidx.test.uiautomator.UiDevice
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saves a failing test's screen as PNG under
 * `<externalFilesDir>/screenshots/<class>_<test>_<ts>.png`. */
@Suppress("DEPRECATION")
class FailureScreenshotProcessor(private val dir: File) : ScreenCaptureProcessor {
    override fun process(capture: ScreenCapture): String {
        dir.mkdirs()
        val raw = capture.name?.takeIf { it.isNotBlank() } ?: "screenshot"
        val file = File(dir, if (raw.endsWith(".png")) raw else "$raw.png")
        FileOutputStream(file).use { out ->
            capture.bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        return file.absolutePath
    }
}

/**
 * JUnit `TestWatcher` rule: when a test fails, capture the screen with
 * `androidx.test.runner.screenshot.Screenshot`, falling back to
 * `UiDevice.takeScreenshot`. Screenshot trouble is logged only so the
 * original test failure (and stack trace) always propagates untouched.
 *
 * Rule order: give this rule a lower order than the Compose rule so it is
 * outermost and also observes failures raised while launching the Activity.
 */
@Suppress("DEPRECATION")
class ScreenshotOnFailureRule(
    private val targetContext: () -> Context = {
        InstrumentationRegistry.getInstrumentation().targetContext
    },
) : TestWatcher() {

    override fun failed(e: Throwable?, description: Description?) {
        try {
            val context = targetContext()
            val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "screenshots")
            dir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
            val cls = description?.className?.substringAfterLast('.') ?: "UnknownClass"
            val method = description?.methodName ?: "unknownTest"
            val base = "${cls}_${method}_$stamp".replace(Regex("[^A-Za-z0-9_.-]"), "_")
            val png = File(dir, "$base.png")
            var path: String? = null

            try {
                val capture = Screenshot.capture()
                capture.setName(base)
                val processor = FailureScreenshotProcessor(dir)
                capture.process(setOf<ScreenCaptureProcessor>(processor))
                path = png.absolutePath
            } catch (t: Throwable) {
                Log.w(TAG, "Screenshot.capture failed, trying UiDevice: ${t.message}")
            }

            if (path == null) {
                try {
                    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                    if (device.takeScreenshot(png)) path = png.absolutePath
                } catch (t: Throwable) {
                    Log.w(TAG, "UiDevice.takeScreenshot failed: ${t.message}")
                }
            }

            if (path != null) {
                Log.i(TAG, "Failure screenshot: $path")
                try {
                    InstrumentationRegistry.getInstrumentation().sendStatus(
                        2,
                        Bundle().apply { putString("stream", "failure screenshot: $path") },
                    )
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failure screenshot helper failed: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "MobileAgentE2E"
    }
}
