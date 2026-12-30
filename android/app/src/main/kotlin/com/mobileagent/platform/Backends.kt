// Kotlin - platform/Backends.kt - injectable device backends and Android implementations
package com.mobileagent.platform

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import android.webkit.MimeTypeMap
import com.mobileagent.A11yService
import com.mobileagent.AgentRunService
import com.mobileagent.TermuxBridge
import com.mobileagent.WebAgent
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Read-only accessibility-setting checks shared by the facade and UI backend. */
object AccessibilityState {
    fun isEnabled(ctx: Context): Boolean {
        val expected = "${ctx.packageName}/${A11yService::class.java.name}"
        val enabled = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }
}

/** Accessibility/gesture/screen backend; fakeable in facade tests. */
interface UiBackend {
    fun isConnected(): Boolean
    fun dumpUi(maxNodes: Int): String
    fun findUi(query: String, max: Int): String
    fun scrollTo(query: String, maxSwipes: Int, forward: Boolean): String
    fun waitFor(query: String, timeoutMs: Int): String
    fun screenHash(): String
    fun runSteps(steps: String): String
    fun captureUi(maxNodes: Int, changedFrom: String): Map<String, Any?>
    fun actOnUi(
        action: String,
        captureId: Long,
        ref: Int,
        path: String,
        expected: String,
        text: String,
        clear: Boolean,
        forward: Boolean,
    ): Map<String, Any?>
    fun tapUiText(text: String, index: Int): Map<String, Any?>
    fun typeText(text: String, submit: Boolean): Map<String, Any?>
    fun pressKey(key: String): Boolean
    fun tap(x: Float, y: Float): Boolean
    fun longPress(x: Float, y: Float): Boolean
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean
    fun screenshot(maxPx: Int, quality: Int): Map<String, Any?>
    fun setRunActive(active: Boolean)
    fun showIndicator(text: String): Boolean
    fun startControlSession(): Boolean
    fun stopControlSession(bringToFront: Boolean = true): Boolean
    fun bringToFront() {}
}

class AndroidUiBackend(private val ctx: Context) : UiBackend {

    override fun isConnected(): Boolean = A11yService.instance != null

    /**
     * The bound service, with honest failure states instead of one blanket
     * "Screen control is off": disabled, enabled-rebinding, locked, no window.
     * Kept byte-identical to the old DeviceBridge behaviour (MIUI rebinds).
     */
    private fun service(): A11yService {
        A11yService.instance?.let { return it }
        if (!AccessibilityState.isEnabled(ctx)) {
            Log.i("MobileAgent", "a11y state: disabled (service not in the secure setting)")
            throw IllegalStateException(
                "Screen control is off. Enable it in Settings > Accessibility > Mobile Agent screen control.",
            )
        }
        val deadline = System.currentTimeMillis() + 2500
        while (System.currentTimeMillis() < deadline) {
            A11yService.instance?.let { return it }
            try {
                Thread.sleep(120)
            } catch (_: InterruptedException) {
                break
            }
        }
        val keyguard = try {
            (ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
        } catch (_: Throwable) {
            false
        }
        if (keyguard) {
            Log.i("MobileAgent", "a11y state: locked (keyguard up, no bound instance)")
            throw IllegalStateException("The screen is locked. Unlock the phone, then try again.")
        }
        Log.i("MobileAgent", "a11y state: enabled-rebinding (setting on, instance missing)")
        throw IllegalStateException(
            "Screen control is enabled but its service is reconnecting (a MIUI rebind). " +
                "Try again in a few seconds.",
        )
    }

    override fun dumpUi(maxNodes: Int): String = service().dumpUi(maxNodes)

    override fun findUi(query: String, max: Int): String = service().findUi(query, max)

    override fun scrollTo(query: String, maxSwipes: Int, forward: Boolean): String =
        service().scrollTo(query, maxSwipes, forward)

    override fun waitFor(query: String, timeoutMs: Int): String =
        service().waitFor(query, timeoutMs)

    override fun screenHash(): String = service().screenHash()

    override fun runSteps(steps: String): String = service().runSteps(steps)

    override fun captureUi(maxNodes: Int, changedFrom: String): Map<String, Any?> =
        service().captureUi(maxNodes, changedFrom)

    override fun actOnUi(
        action: String,
        captureId: Long,
        ref: Int,
        path: String,
        expected: String,
        text: String,
        clear: Boolean,
        forward: Boolean,
    ): Map<String, Any?> = service().actOnUi(
        action, captureId, ref, path, expected, text, clear, forward,
    )

    override fun tapUiText(text: String, index: Int): Map<String, Any?> =
        service().tapUiText(text, index)

    override fun typeText(text: String, submit: Boolean): Map<String, Any?> =
        service().typeText(text, submit)

    override fun pressKey(key: String): Boolean = service().pressKey(key)

    override fun tap(x: Float, y: Float): Boolean = service().tap(x, y)

    override fun longPress(x: Float, y: Float): Boolean = service().longPress(x, y)

    override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean =
        service().swipe(x1, y1, x2, y2, durationMs)

    override fun screenshot(maxPx: Int, quality: Int): Map<String, Any?> =
        service().screenshot(maxPx, quality)

    override fun setRunActive(active: Boolean) {
        A11yService.setRunActive(active)
    }

    override fun showIndicator(text: String): Boolean {
        val svc = A11yService.instance
        svc?.showIndicator(text)
        return svc != null
    }

    override fun startControlSession(): Boolean = A11yService.requestControlSession()

    override fun stopControlSession(bringToFront: Boolean): Boolean {
        val svc = A11yService.instance
        if (svc != null) {
            svc.stopControlSession(bringToFront = bringToFront)
            return true
        }
        val hadRequest = A11yService.clearControlSessionRequest()
        if (hadRequest && bringToFront) {
            A11yService.bringAppFront(ctx)
        }
        return hadRequest
    }

    override fun bringToFront() {
        A11yService.bringAppFront(ctx)
    }
}

/** Agent-owned WebView backend (web_* methods). */
interface WebBackend {
    fun open(url: String): Map<String, Any?>
    fun snapshot(): Map<String, Any?>
    fun click(index: Int): Map<String, Any?>
    fun typeText(index: Int, text: String, submit: Boolean): Map<String, Any?>
    fun eval(script: String): Map<String, Any?>
    fun close()
}

class AndroidWebBackend(private val ctx: Context) : WebBackend {
    override fun open(url: String): Map<String, Any?> = WebAgent.open(ctx, url)
    override fun snapshot(): Map<String, Any?> = WebAgent.snapshot(ctx)
    override fun click(index: Int): Map<String, Any?> = WebAgent.click(ctx, index)
    override fun typeText(index: Int, text: String, submit: Boolean): Map<String, Any?> =
        WebAgent.typeText(ctx, index, text, submit)
    override fun eval(script: String): Map<String, Any?> = WebAgent.eval(ctx, script)
    override fun close() {
        WebAgent.close(ctx)
    }
}

/** Termux command backend (RUN_COMMAND protocol left untouched). */
interface CommandBackend {
    fun run(
        ctx: Context,
        command: String,
        workdir: String?,
        timeoutSec: Int,
        stream: Boolean,
        title: String,
    ): Map<String, Any?>
    fun detach(jobId: Int): Boolean
    fun hasDetachedJobs(): Boolean
}

object TermuxCommandBackend : CommandBackend {
    override fun run(
        ctx: Context,
        command: String,
        workdir: String?,
        timeoutSec: Int,
        stream: Boolean,
        title: String,
    ): Map<String, Any?> = TermuxBridge.run(ctx, command, workdir, timeoutSec, stream, title)

    override fun detach(jobId: Int): Boolean = TermuxBridge.detach(jobId)

    override fun hasDetachedJobs(): Boolean = TermuxBridge.hasDetachedJobs()
}

/** Foreground run service backend (AgentRunService). */
interface RunServiceBackend {
    fun start(ctx: Context, title: String)
    fun stop(ctx: Context)
    fun setRunActive(active: Boolean)
    fun isRunActive(): Boolean
}

object AndroidRunServiceBackend : RunServiceBackend {
    override fun start(ctx: Context, title: String) {
        AgentRunService.start(ctx, title)
    }

    override fun stop(ctx: Context) {
        AgentRunService.stop(ctx)
    }

    override fun setRunActive(active: Boolean) {
        AgentRunService.setRunActive(active)
    }

    override fun isRunActive(): Boolean = AgentRunService.isRunActive()
}

/** Raw AES-GCM Keystore encryptor matching the old secureEncrypt/secureDecrypt output. */
interface PlatformCipher {
    fun encrypt(text: String): String
    fun decrypt(cipherBase64: String): String
}

class KeystorePlatformCipher(
    private val alias: String = "mobileagent_prefs_v1",
) : PlatformCipher {

    private fun prefsKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
        )
        gen.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    override fun encrypt(text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, prefsKey())
        val ct = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + ct, Base64.NO_WRAP)
    }

    override fun decrypt(cipherBase64: String): String {
        val raw = Base64.decode(cipherBase64, Base64.NO_WRAP)
        require(raw.size > 12) { "ciphertext too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, prefsKey(),
            GCMParameterSpec(128, raw.copyOfRange(0, 12)),
        )
        return String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
    }
}

/** Clipboard access, always driven on the main dispatcher by the facade. */
interface ClipboardBackend {
    fun setText(text: String)
    fun getText(): String?
}

class AndroidClipboardBackend(private val ctx: Context) : ClipboardBackend {
    override fun setText(text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("agent", text))
    }

    override fun getText(): String? {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(ctx)?.toString()
    }
}

/** Copies a document-picker result URI into app-readable storage. */
interface PickedFileStore {
    fun import(uri: String): Map<String, Any?>?
}

class AndroidPickedFileStore(private val ctx: Context) : PickedFileStore {
    override fun import(uri: String): Map<String, Any?>? {
        return try {
            val parsed = Uri.parse(uri)
            val resolver = ctx.contentResolver
            val mime = resolver.getType(parsed) ?: "application/octet-stream"
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
            val fallbackName = "pick-${System.currentTimeMillis()}.$ext"
            val displayName = queryDisplayName(resolver, parsed, fallbackName)
            val input = resolver.openInputStream(parsed) ?: return null
            val target = copyPickedFile(input, displayName, fallbackName) ?: return null
            mapOf(
                "path" to target.absolutePath,
                "mime" to mime,
                "size" to target.length(),
                "name" to target.name,
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun queryDisplayName(
        resolver: android.content.ContentResolver,
        uri: Uri,
        fallback: String,
    ): String {
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name = cursor.getString(0)?.trim()
                            ?.replace('/', '_')?.replace('\\', '_')
                        if (!name.isNullOrEmpty()) return name
                    }
                }
        } catch (_: Throwable) {
        }
        return fallback
    }

    /**
     * Copies the picked stream into shared storage when possible; without
     * All-files access the cache copy stands (old copyPickedFile contract).
     */
    private fun copyPickedFile(
        input: java.io.InputStream,
        displayName: String,
        fallbackName: String,
    ): File? {
        val shared = File(
            Environment.getExternalStorageDirectory(),
            "Download/MobileAgentPicks",
        )
        val cache = File(ctx.cacheDir, "picked").apply { mkdirs() }
        fun attempt(dir: File): File? {
            return try {
                dir.mkdirs()
                var target = File(dir, displayName)
                if (target.exists()) target = File(dir, fallbackName)
                input.use { source ->
                    target.outputStream().use { sink -> source.copyTo(sink) }
                }
                target
            } catch (_: Throwable) {
                null
            }
        }
        val sharedUsable = try {
            (shared.isDirectory || shared.mkdirs()) && shared.canWrite()
        } catch (_: Throwable) {
            false
        }
        return if (sharedUsable) attempt(shared)
        else attemptCache(input, cache, displayName, fallbackName)
    }

    private fun attemptCache(
        input: java.io.InputStream,
        dir: File,
        displayName: String,
        fallbackName: String,
    ): File? = try {
        dir.mkdirs()
        var target = File(dir, displayName)
        if (target.exists()) target = File(dir, fallbackName)
        input.use { source ->
            target.outputStream().use { sink -> source.copyTo(sink) }
        }
        target
    } catch (_: Throwable) {
        null
    }
}
