// Kotlin - DeviceBridge.kt - every native capability the Dart agent can call
package com.mobileagent

import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.widget.Toast
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object DeviceBridge {

    // Runtime-permission dialog request codes, shared with MainActivity's
    // result forwarding so the Settings rows can close their grant loop.
    const val REQUEST_NOTIFICATIONS = 1001
    const val REQUEST_MEDIA = 1002
    const val REQUEST_CALENDAR = 1003

    private val blockingMethods = setOf(
        "screenshot",
        "encodeImage",
        "media",
        "ui",
        "uiFind",
        "uiScrollTo",
        "uiWaitFor",
        "uiSteps",
        "uiCapture",
        "uiAct",
        // These can poll/sleep waiting for an accessibility rebind; never
        // run them on the platform thread.
        "uiHash",
        "typeText",
        "press",
        "fixAccessibility",
        "uiTapText",
        // Calendar queries touch the provider and can be slow.
        "calendar",
        "listApps",
        // Gestures wait for the completion callback, which is delivered on the
        // platform thread: never run them there or the wait deadlocks.
        "tap",
        "longPress",
        "swipe",
        // WebView calls block on the main thread and on page load.
        "webSnapshot",
        "webClick",
        "webType",
        "webEval",
        "webOpen",
        // Termux waits for the command to finish and sends the result back.
        "runCommand",
        // FileProvider work and Activity.startActivity on the platform thread.
        "installApk",
        // Waits for the document picker to return.
        "pickFile",
        // Waits for the location permission answer and for a single fix.
        "currentLocation",
        // PackageManager scan on the query path; never on the platform thread.
        "openApp",
    )

    fun isBlocking(method: String): Boolean = method in blockingMethods

    /** Methods whose result arrives from a main-thread Android callback. */
    fun handleAsync(
        activity: Activity,
        method: String,
        args: Map<*, *>,
        result: MethodChannel.Result,
    ): Boolean {
        if (method != "speech") return false
        speech(activity, intArg(args, "timeoutMs", 15000), result)
        return true
    }

    @Volatile
    private var activityRef: Activity? = null

    fun attach(activity: Activity) {
        activityRef = activity
    }

    fun detach(activity: Activity) {
        if (activityRef === activity) {
            cancelSpeech(activity)
            activityRef = null
        }
    }

    fun handle(activity: Activity, method: String, args: Map<*, *>): Any? {
        val ctx: Context = activity.applicationContext
        return when (method) {
            "capabilities" -> capabilities()
            "takeOAuthRedirect" -> MainActivity.consumePendingOAuthRedirect()
            "allFiles" -> hasAllFiles()
            "requestAllFiles" -> {
                openAllFilesSettings(activity)
                true
            }

            "accessibilityEnabled" -> isAccessibilityEnabled(ctx)

            "accessibilityStatus" -> mapOf(
                "enabled" to isAccessibilityEnabled(ctx),
                "connected" to (A11yService.instance != null),
            )

            "fixAccessibility" -> fixAccessibility(ctx)

            "openAccessibilitySettings" -> {
                activity.startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                true
            }

            "requestNotifications" -> {
                requestNotifications(activity)
                true
            }

            "requestMedia" -> {
                requestMedia(activity)
                true
            }

            "requestCalendar" -> {
                requestCalendar(activity)
                true
            }

            "calendarAccess" -> calendarAccess(ctx)

            "currentLocation" -> currentLocation(activity)

            "speech" -> throw IllegalStateException("Speech requires an async bridge result.")

            "calendar" -> calendar(
                activity,
                strArg(args, "query", ""),
                intArg(args, "days", 7),
                intArg(args, "max", 20),
                (args["fromMillis"] as? Number)?.toLong(),
                strArg(args, "calendarName", ""),
            )

            "calendarInsert" -> calendarInsert(
                activity,
                strArg(args, "title"),
                strArg(args, "description", ""),
                strArg(args, "location", ""),
                (args["startMillis"] as? Number)?.toLong() ?: 0L,
                (args["endMillis"] as? Number)?.toLong() ?: 0L,
                boolArg(args, "allDay", false),
                strArg(args, "timeZoneId", ""),
                strArg(args, "calendarName", ""),
            )

            "calendars" -> calendars(activity)

            "calendarDelete" -> calendarDelete(
                activity,
                strArg(args, "eventId", ""),
                strArg(args, "calendarName", ""),
            )

            "deviceInfo" -> deviceInfo(activity)
            "pickFile" -> pickFile(activity)
            "screenshot" -> screenshot(
                ctx,
                intArg(args, "maxPx", 1400),
                intArg(args, "quality", 82),
            )

            "encodeImage" -> encodeImage(ctx, strArg(args, "path"), intArg(args, "maxPx", 1400), intArg(args, "quality", 82))
            "ui" -> accessibility(ctx).dumpUi(intArg(args, "maxNodes", 260))

            "uiFind" -> accessibility(ctx).findUi(
                strArg(args, "query"),
                intArg(args, "max", 10),
            )

            "uiScrollTo" -> accessibility(ctx).scrollTo(
                strArg(args, "text"),
                intArg(args, "maxSwipes", 6),
                boolArg(args, "forward", true),
            )

            "uiWaitFor" -> accessibility(ctx).waitFor(
                strArg(args, "text"),
                intArg(args, "timeoutMs", 4000),
            )

            "uiHash" -> accessibility(ctx).screenHash()

            "uiSteps" -> accessibility(ctx).runSteps(strArg(args, "steps", "[]"))

            "uiCapture" -> accessibility(ctx).captureUi(
                intArg(args, "maxNodes", 600),
                strArg(args, "changedFrom", ""),
            )

            "uiAct" -> accessibility(ctx).actOnUi(
                strArg(args, "action"),
                (args["captureId"] as? Number)?.toLong() ?: 0L,
                intArg(args, "ref", -1),
                strArg(args, "path"),
                strArg(args, "expected"),
                strArg(args, "text"),
                boolArg(args, "clear", false),
                strArg(args, "direction", "forward") == "forward",
            )

            "uiTapText" -> accessibility(ctx).tapUiText(
                strArg(args, "text"),
                intArg(args, "index", 0),
            )

            "tap" -> gesture(ctx) {
                it.tap(numArg(args, "x"), numArg(args, "y"))
            }

            "longPress" -> gesture(ctx) {
                it.longPress(numArg(args, "x"), numArg(args, "y"))
            }

            "swipe" -> gesture(ctx) {
                it.swipe(
                    numArg(args, "x1"),
                    numArg(args, "y1"),
                    numArg(args, "x2"),
                    numArg(args, "y2"),
                    intArg(args, "durationMs", 300).toLong(),
                )
            }

            "typeText" -> accessibility(ctx).typeText(
                strArg(args, "text"),
                boolArg(args, "submit", false),
            )

            "press" -> mapOf("ok" to accessibility(ctx).pressKey(strArg(args, "key")))
            "openApp" -> openApp(ctx, strArg(args, "query"))
            "listApps" -> listApps(ctx, strArg(args, "query", ""))
            "clipboard" -> clipboard(activity, strArg(args, "action", "get"), strArg(args, "text", ""))
            "openUrl" -> {
                openUrl(activity, strArg(args, "url"), boolArg(args, "partial", true))
                mapOf("ok" to true)
            }
            "openExternalUrl" -> {
                openExternalUrl(activity, strArg(args, "url"))
                mapOf("ok" to true)
            }

            "webOpen" -> WebAgent.open(activity.applicationContext, strArg(args, "url"))
            "webSnapshot" -> WebAgent.snapshot(activity.applicationContext)
            "webClick" -> WebAgent.click(activity.applicationContext, intArg(args, "index", -1))
            "webType" -> WebAgent.typeText(
                activity.applicationContext,
                intArg(args, "index", -1),
                strArg(args, "text"),
                boolArg(args, "submit", false),
            )

            "webEval" -> WebAgent.eval(activity.applicationContext, strArg(args, "script"))
            "webClose" -> WebAgent.close(activity.applicationContext)
            "hideIndicator" -> {
                A11yService.setRunActive(false)
                true
            }

            "armIndicator" -> {
                A11yService.setRunActive(true)
                true
            }

            "showIndicator" -> {
                val svc = A11yService.instance
                svc?.showIndicator(strArg(args, "text", "Mobile Agent is working"))
                svc != null
            }

            "startControl" -> A11yService.requestControlSession()

            "stopControl" -> {
                val bringToFront = boolArg(args, "bringToFront", true)
                val svc = A11yService.instance
                val hadRequest = A11yService.clearControlSessionRequest()
                if (svc != null) {
                    svc.stopControlSession(
                        bringToFront = bringToFront,
                        wasRequested = hadRequest,
                    )
                } else if (hadRequest && bringToFront) {
                    A11yService.bringAppFront(ctx)
                }
                hadRequest || svc != null
            }

            // Keystore-backed at-rest encryption for secret-bearing prefs
            // (provider keys, MCP tokens). AES-GCM, IV prepended, base64 out.
            "secureEncrypt" -> secureEncrypt(strArg(args, "text"))
            "secureDecrypt" -> secureDecrypt(strArg(args, "text"))

            "runCommand" -> TermuxBridge.run(
                ctx,
                strArg(args, "command"),
                strArg(args, "workdir").ifBlank { null },
                intArg(args, "timeoutSec", 120),
                boolArg(args, "stream", false),
                strArg(args, "title", ""),
            )

            // Marks a streamed job detached; the run keeps going in Termux and
            // the completion arrives as an event + notification.
            "detachCommand" -> mapOf("ok" to TermuxBridge.detach(intArg(args, "jobId", -1)))

            "installApk" -> installApk(activity, strArg(args, "path"))

            "takePrompt" -> PromptReceiver.take(ctx)

            "notifyConfirm" -> {
                // Foreground: the in-app dialog already shows this ask;
                // the shade duplicate only helps when backgrounded.
                if (!MainActivity.isInForeground) {
                    ConfirmNotifier.notify(ctx, strArg(args, "title", "Confirm"), strArg(args, "body"))
                }
                true
            }

            "dismissConfirm" -> {
                ConfirmNotifier.cancel(ctx)
                true
            }

            "scheduleRoutine" -> Routines.schedule(
                ctx,
                strArg(args, "id"),
                (args["atMillis"] as? Number)?.toLong() ?: 0L,
                strArg(args, "prompt"),
                boolArg(args, "daily", true),
                intArg(args, "hour", 7),
                intArg(args, "minute", 0),
            )

            "cancelRoutine" -> {
                Routines.cancel(ctx, strArg(args, "id"))
                true
            }
            "media" -> media(ctx, strArg(args, "kind", "image"), intArg(args, "limit", 60))
            "startRun" -> {
                val ok = try {
                    AgentRunService.start(ctx, strArg(args, "title", "Working on your phone"))
                    AgentRunService.setRunActive(true)
                    // Raise the overlay now, and let a rebind replay it later.
                    A11yService.setRunActive(true)
                    true
                } catch (t: Throwable) {
                    false
                }
                mapOf("ok" to ok)
            }

            "stopRun" -> {
                A11yService.setRunActive(false)
                AgentRunService.setRunActive(false)
                // Detached Termux jobs still need the process (and its wake
                // lock) alive; the last job's delivery stops the service.
                if (!TermuxBridge.hasDetachedJobs()) {
                    AgentRunService.stop(ctx)
                }
                true
            }

            "toast" -> {
                val text = strArg(args, "text", "")
                val long = boolArg(args, "long", false)
                val onlyIfBackground = boolArg(args, "onlyIfBackground", false)
                if (text.isNotEmpty() && (!onlyIfBackground || !MainActivity.isInForeground)) {
                    val duration = if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                    mainThread { Toast.makeText(ctx, text, duration).show() }
                }
                true
            }

            else -> throw IllegalArgumentException("Unknown device method: $method")
        }
    }

    // ---- capabilities ------------------------------------------------------

    /**
     * What this platform can actually do. The Dart agent hides tools that the
     * current bridge cannot honour, so an iOS bridge can ship a subset without
     * touching any Dart code.
     */
    // ---- links -------------------------------------------------------------

    /**
     * Opens a URL in the real browser as a Custom Tab. With partial = true it
     * appears as a bottom sheet over the app, the way the Google app does it,
     * so the user can peek at the page and drop back into the chat.
     */
    // ---- at-rest encryption (Keystore AES-GCM) ------------------------------

    private fun prefsKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry("mobileagent_prefs_v1", null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore",
        )
        gen.init(
            KeyGenParameterSpec.Builder(
                "mobileagent_prefs_v1",
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun secureEncrypt(text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, prefsKey())
        val ct = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + ct, Base64.NO_WRAP)
    }

    private fun secureDecrypt(b64: String): String {
        val raw = Base64.decode(b64, Base64.NO_WRAP)
        require(raw.size > 12) { "ciphertext too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, prefsKey(),
            GCMParameterSpec(128, raw.copyOfRange(0, 12)),
        )
        return String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
    }

    /**
     * Opens the system document picker and copies the chosen file into the app
     * cache, so Dart gets a real path it can read or encode. The bridge call
     * blocks; the result arrives through [deliverPick] on the UI thread.
     */
    private const val PICK_REQUEST = 4711
    private val pickStateLock = Any()
    private val pickInFlight =
        java.util.concurrent.atomic.AtomicBoolean(false)
    private var pickLatch: CountDownLatch? = null
    private var pickUri: Uri? = null

    fun deliverPick(requestCode: Int, uri: Uri?) {
        if (requestCode != PICK_REQUEST) return
        synchronized(pickStateLock) { pickUri = uri }
        pickLatch?.countDown()
    }

    private fun pickFile(activity: Activity): Map<String, Any?>? {
        // One pick at a time: a second call must not clobber the latch/uri
        // the first call is waiting on (it would strand that bridge thread
        // for the full timeout).
        if (!pickInFlight.compareAndSet(false, true)) return null
        val latch = CountDownLatch(1)
        synchronized(pickStateLock) {
            pickLatch = latch
            pickUri = null
        }
        try {
            activity.runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    activity.startActivityForResult(intent, PICK_REQUEST)
                } catch (_: Throwable) {
                    synchronized(pickStateLock) { pickUri = null }
                    latch.countDown()
                }
            }
            if (!latch.await(5, TimeUnit.MINUTES)) return null
            val uri = synchronized(pickStateLock) { pickUri } ?: return null
            val resolver = activity.contentResolver
            val mime = resolver.getType(uri) ?: "application/octet-stream"
            val ext = android.webkit.MimeTypeMap.getSingleton()
                .getExtensionFromMimeType(mime) ?: "bin"
            val fallbackName = "pick-${System.currentTimeMillis()}.$ext"
            val displayName = queryDisplayName(resolver, uri, fallbackName)
            val input = resolver.openInputStream(uri) ?: return null
            val target = copyPickedFile(activity, input, displayName, fallbackName)
                ?: return null
            return mapOf(
                "path" to target.absolutePath,
                "mime" to mime,
                "size" to target.length(),
                "name" to target.name,
            )
        } catch (_: Throwable) {
            return null
        } finally {
            synchronized(pickStateLock) {
                if (pickLatch === latch) {
                    pickLatch = null
                    pickUri = null
                }
            }
            pickInFlight.set(false)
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
     * Copies the picked stream into shared storage when possible: the agent's
     * file tools are confined to the storage root, so a cache copy would be
     * unreadable to them (image attachments, read from here directly, are the
     * exception). Without All-files access the copy fails and the cache copy
     * stands.
     */
    private fun copyPickedFile(
        activity: Activity,
        input: java.io.InputStream,
        displayName: String,
        fallbackName: String,
    ): File? {
        val shared = File(
            Environment.getExternalStorageDirectory(),
            "Download/MobileAgentPicks",
        )
        val cache = File(activity.cacheDir, "picked").apply { mkdirs() }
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
        // The stream can only be consumed once, so probe writability first
        // and make exactly one attempt: shared storage when writable,
        // cache otherwise.
        val sharedUsable = try {
            shared.mkdirs() && shared.canWrite()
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

    /**
     * Opens a URL in the user's default browser with a plain ACTION_VIEW.
     * Unlike [openUrl] this is not a Custom Tab inside our task: the user
     * leaves the app for their browser's own tabs and history.
     */
    private fun openExternalUrl(activity: Activity, url: String) {
        if (url.isBlank()) throw IllegalArgumentException("url is required")
        val uri = Uri.parse(url.trim())
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw IllegalArgumentException("Only http(s) URLs can be opened in the browser.")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            activity.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            throw IllegalArgumentException("No browser can open that link.")
        }
    }

    private fun openUrl(activity: Activity, url: String, partial: Boolean) {
        if (url.isBlank()) throw IllegalArgumentException("url is required")
        val uri = Uri.parse(url.trim())
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw IllegalArgumentException("Only http(s) URLs can be opened in the browser.")
        }
        val builder = androidx.browser.customtabs.CustomTabsIntent.Builder()
            .setShowTitle(true)
            .setUrlBarHidingEnabled(true)
        if (partial) {
            val height = (activity.resources.displayMetrics.heightPixels * 0.62f).toInt()
            builder.setInitialActivityHeightPx(height)
        }
        val intent = builder.build()
        intent.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            intent.launchUrl(activity, uri)
        } catch (_: Throwable) {
            activity.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /**
     * Hands an APK to the system installer. Android always shows its own
     * confirmation; there is no silent install without device-owner rights.
     */
    private fun installApk(activity: Activity, path: String): Map<String, Any?> {
        val file = File(path)
        if (!file.exists()) throw IllegalArgumentException("APK not found: $path")
        if (!file.name.endsWith(".apk", ignoreCase = true)) {
            throw IllegalArgumentException("Not an APK file: $path")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            try {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}"),
                    ),
                )
            } catch (_: Throwable) {
            }
            return mapOf(
                "ok" to false,
                "error" to "Allow 'Install unknown apps' for Mobile Agent in Settings, then try again.",
            )
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.files",
            file,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            clipData = ClipData.newRawUri(null, uri)
        }
        activity.startActivity(intent)
        return mapOf("ok" to true, "opened" to true, "path" to path)
    }

    private fun capabilities(): Map<String, Any?> = mapOf(
        "platform" to "android",
        "files" to true,
        "media" to true,
        "apps" to true,
        "clipboard" to true,
        "screenControl" to true,
        "browser" to true,
        "calendar" to true,
        "screenshots" to (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R),
    )

    // ---- permissions -------------------------------------------------------

    private fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true

    private fun openAllFilesSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val perApp = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${activity.packageName}"),
        )
        try {
            activity.startActivity(perApp)
        } catch (_: Throwable) {
            activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun isAccessibilityEnabled(ctx: Context): Boolean {
        val expected = "${ctx.packageName}/${A11yService::class.java.name}"
        val enabled = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    /**
     * A reinstall leaves the accessibility binding stale: the secure setting says
     * enabled while our process has no service instance. Toggling the service
     * forces a rebind. Needs WRITE_SECURE_SETTINGS (granted once over adb).
     */
    private fun fixAccessibility(ctx: Context): Boolean {
        val resolver = ctx.contentResolver
        val component = "${ctx.packageName}/${A11yService::class.java.name}"
        var others: List<String> = emptyList()
        var removed = false
        var ok = false
        try {
            val current = Settings.Secure.getString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            // Never drop another service: keep every entry that is not ours.
            others = current.split(':').filter {
                it.isNotEmpty() && !it.equals(component, ignoreCase = true)
            }
            val removedOk = Settings.Secure.putString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                others.joinToString(":"),
            )
            // putString fails silently (returns false) without
            // WRITE_SECURE_SETTINGS; nothing changed, nothing to restore.
            if (!removedOk) return false
            removed = true
            Thread.sleep(300)
            ok = Settings.Secure.putInt(
                resolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                1,
            )
        } catch (t: Throwable) {
            android.util.Log.e("MobileAgent", "fixAccessibility failed: ${t.message}")
            ok = false
        }
        if (removed) {
            // Restore path runs on every outcome past the removal (exceptions
            // included): leaving the service out of the list is the failure
            // this method exists to repair. A process death mid-window is
            // the one case no in-process path can cover.
            try {
                Settings.Secure.putString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    (others + component).joinToString(":"),
                )
                Settings.Secure.putInt(
                    resolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    1,
                )
                val after = Settings.Secure.getString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                ).orEmpty()
                ok = ok && after.split(':').any {
                    it.equals(component, ignoreCase = true)
                }
            } catch (t: Throwable) {
                android.util.Log.e("MobileAgent", "fixAccessibility restore failed: ${t.message}")
                ok = false
            }
        }
        return ok
    }

    private fun requestNotifications(activity: Activity) {        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS,
            )
        }
    }

    private fun requestMedia(activity: Activity) {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                android.Manifest.permission.READ_MEDIA_IMAGES,
                android.Manifest.permission.READ_MEDIA_VIDEO,
                android.Manifest.permission.READ_MEDIA_AUDIO,
            )
        } else {
            arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        activity.requestPermissions(perms, REQUEST_MEDIA)
    }

    // ---- calendar (device provider: read + create) --------------------------

    private fun requestCalendar(activity: Activity) {
        activity.requestPermissions(
            arrayOf(
                android.Manifest.permission.READ_CALENDAR,
                android.Manifest.permission.WRITE_CALENDAR,
            ),
            REQUEST_CALENDAR,
        )
    }

    private fun calendarAccess(ctx: Context): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    // ---- location ----------------------------------------------------------

    private const val LOCATION_WAIT_MS = 7_000L
    private const val LOCATION_FRESH_MS = 60_000L

    private fun locationGranted(activity: Activity): Boolean =
        activity.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            activity.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestLocation(activity: Activity) {
        activity.requestPermissions(
            arrayOf(
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
            1004,
        )
    }

    /**
     * One position for the composer. Asks for the runtime permission itself
     * (answering on the UI thread while this blocking bridge call waits), then
     * requests a single fresh fix. A recent last-known position is used when no
     * provider answers within [LOCATION_WAIT_MS].
     */
    private fun currentLocation(activity: Activity): Map<String, Any?> {
        if (!locationGranted(activity)) {
            // requestPermissions mutates Activity state owned by the main
            // thread; this call runs on a bridge thread, so post it and let
            // the poll below observe the answer.
            activity.runOnUiThread { requestLocation(activity) }
            val deadline = System.currentTimeMillis() + 20_000
            while (!locationGranted(activity) && System.currentTimeMillis() < deadline) {
                Thread.sleep(200)
            }
        }
        if (!locationGranted(activity)) {
            throw SecurityException("Location permission was not granted.")
        }
        val lm = activity.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: throw IllegalStateException("Location service is unavailable.")

        var last: Location? = null
        for (provider in listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
        )) {
            val fix = try {
                lm.getLastKnownLocation(provider)
            } catch (_: Throwable) {
                null
            }
            val newest = last
            if (fix != null && (newest == null || fix.time > newest.time)) last = fix
        }
        val recent = last
        var fix = if (recent != null &&
            System.currentTimeMillis() - recent.time < LOCATION_FRESH_MS
        ) {
            recent
        } else {
            null
        }
        if (fix == null) {
            val provider = pickProvider(lm)
            if (provider != null) {
                val latch = CountDownLatch(1)
                val holder = arrayOfNulls<Location>(1)
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        holder[0] = location
                        latch.countDown()
                    }
                }
                mainThread {
                    try {
                        @Suppress("DEPRECATION")
                        lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                    } catch (_: Throwable) {
                        latch.countDown()
                    }
                }
                latch.await(LOCATION_WAIT_MS, TimeUnit.MILLISECONDS)
                mainThread { try { lm.removeUpdates(listener) } catch (_: Throwable) {} }
                fix = holder[0] ?: recent
            }
        }
        val location = fix
            ?: throw IllegalStateException(
                "No location fix yet. Turn Location on and try again.",
            )
        return mapOf(
            "ok" to true,
            "lat" to location.latitude,
            "lon" to location.longitude,
            "accuracy" to location.accuracy.toDouble(),
            "ageMs" to (System.currentTimeMillis() - location.time),
            "provider" to (location.provider ?: ""),
        )
    }

    private fun pickProvider(lm: LocationManager): String? {
        val enabled = try {
            lm.getProviders(true)
        } catch (_: Throwable) {
            emptyList()
        }
        return when {
            LocationManager.GPS_PROVIDER in enabled -> LocationManager.GPS_PROVIDER
            LocationManager.NETWORK_PROVIDER in enabled -> LocationManager.NETWORK_PROVIDER
            else -> enabled.firstOrNull()
        }
    }

    // ---- dictation ---------------------------------------------------------

    private const val AUDIO_REQUEST = 1005
    private const val AUDIO_WAIT_MS = 12_000L
    private const val SPEECH_TAG = "MobileAgentSpeech"

    private class SpeechSession(
        val activity: Activity,
        val result: MethodChannel.Result,
        val timeoutMs: Int,
    ) {
        var recognizer: SpeechRecognizer? = null
        var timeout: Runnable? = null
        var finished = false
    }

    private val speechHandler by lazy { Handler(Looper.getMainLooper()) }
    private var speechSession: SpeechSession? = null

    private fun recordGranted(activity: Activity): Boolean =
        activity.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Starts one recogniser pass and returns immediately. The pending Flutter
     * result is completed by permission, recogniser, or handler callbacks; no
     * bridge thread waits for main-thread speech events.
     */
    private fun speech(activity: Activity, timeoutMs: Int, result: MethodChannel.Result) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainThread { speech(activity, timeoutMs, result) }
            return
        }
        if (speechSession != null) {
            result.error("device_error", "The recogniser is busy. Try again.", null)
            return
        }
        val session = SpeechSession(activity, result, timeoutMs)
        speechSession = session
        Log.d(SPEECH_TAG, "speech request timeoutMs=$timeoutMs")
        if (!recordGranted(activity)) {
            armSpeechTimeout(session, AUDIO_WAIT_MS, "Microphone permission was not granted.")
            try {
                activity.requestPermissions(
                    arrayOf(android.Manifest.permission.RECORD_AUDIO),
                    AUDIO_REQUEST,
                )
            } catch (t: Throwable) {
                finishSpeech(
                    session,
                    error = "Could not request microphone permission: " +
                        (t.message ?: t.javaClass.simpleName),
                )
            }
            return
        }
        startSpeech(session, timeoutMs)
    }

    fun deliverAudioPermission(requestCode: Int, grantResults: IntArray) {
        if (requestCode != AUDIO_REQUEST) return
        mainThread {
            val session = speechSession ?: return@mainThread
            val granted = recordGranted(session.activity) ||
                grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            Log.d(SPEECH_TAG, "microphone permission granted=$granted")
            if (!granted) {
                finishSpeech(session, error = "Microphone permission was not granted.")
            } else {
                startSpeech(session, session.timeoutMs)
            }
        }
    }

    private fun startSpeech(session: SpeechSession, timeoutMs: Int) {
        if (speechSession !== session || session.finished) return
        clearSpeechTimeout(session)
        val activity = session.activity
        if (!recordGranted(activity)) {
            finishSpeech(session, error = "Microphone permission was not granted.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
            finishSpeech(
                session,
                error = "No speech recognition service is installed. Add one in Settings > " +
                    "Apps > Default apps > Digital assistant, or install Google.",
            )
            return
        }
        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(activity)
        } catch (t: Throwable) {
            finishSpeech(
                session,
                error = "Speech recognition is unavailable: " +
                    (t.message ?: t.javaClass.simpleName),
            )
            return
        }
        session.recognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                Log.d(SPEECH_TAG, "ready for speech")
            }

            override fun onBeginningOfSpeech() {
                Log.d(SPEECH_TAG, "speech began")
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                // Android delivers the final Bundle after this callback. Do
                // not complete here: doing so would race away the transcript.
                Log.d(SPEECH_TAG, "speech ended; awaiting results")
            }

            override fun onError(error: Int) {
                Log.w(SPEECH_TAG, "recogniser error=$error ${speechError(error)}")
                finishSpeech(session, error = speechError(error))
            }

            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                Log.d(SPEECH_TAG, "recognition result length=${text.length}")
                if (text.isEmpty()) {
                    finishSpeech(session, error = "Nothing was recognised.")
                } else {
                    finishSpeech(session, transcript = text)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        armSpeechTimeout(
            session,
            timeoutMs.toLong().coerceIn(4_000L, 60_000L),
            "Speech recognition timed out. Nothing was heard.",
        )
        try {
            recognizer.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                    )
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Listening…")
                },
            )
            Toast.makeText(activity, "Listening…", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            finishSpeech(
                session,
                error = "Could not start the recogniser: " +
                    (t.message ?: t.javaClass.simpleName),
            )
        }
    }

    private fun armSpeechTimeout(session: SpeechSession, waitMs: Long, message: String) {
        clearSpeechTimeout(session)
        val timeout = Runnable {
            if (speechSession !== session || session.finished) return@Runnable
            Log.w(SPEECH_TAG, "timeout: $message")
            finishSpeech(session, error = message)
        }
        session.timeout = timeout
        speechHandler.postDelayed(timeout, waitMs)
    }

    private fun clearSpeechTimeout(session: SpeechSession) {
        session.timeout?.let(speechHandler::removeCallbacks)
        session.timeout = null
    }

    private fun finishSpeech(
        session: SpeechSession,
        transcript: String? = null,
        error: String? = null,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainThread { finishSpeech(session, transcript, error) }
            return
        }
        if (speechSession !== session || session.finished) return
        session.finished = true
        clearSpeechTimeout(session)
        speechSession = null
        val recognizer = session.recognizer
        session.recognizer = null
        try {
            recognizer?.cancel()
        } catch (_: Throwable) {
        }
        try {
            recognizer?.destroy()
        } catch (_: Throwable) {
        }
        if (error != null) {
            session.result.error("device_error", error, null)
        } else {
            session.result.success(mapOf("ok" to true, "text" to transcript.orEmpty()))
        }
    }

    private fun cancelSpeech(activity: Activity) {
        mainThread {
            val session = speechSession ?: return@mainThread
            if (session.activity !== activity) return@mainThread
            finishSpeech(session, error = "Speech recognition was cancelled.")
        }
    }

    private fun speechError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "The microphone could not be read."
        SpeechRecognizer.ERROR_CLIENT -> "The recogniser was interrupted."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Microphone permission was refused."
        SpeechRecognizer.ERROR_NETWORK -> "Speech recognition needs a network right now."
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "The recognition service timed out."
        SpeechRecognizer.ERROR_NO_MATCH -> "Nothing was recognised."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The recogniser is busy. Try again."
        SpeechRecognizer.ERROR_SERVER -> "The recognition service refused the request."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech was heard."
        else -> "Speech recognition failed (error $code)."
    }

    /**
     * Instances in a window, because recurring events only make sense expanded.
     * Read-only: no insert, no update, no delete.
     */
    private fun calendar(
        activity: Activity,
        query: String,
        days: Int,
        max: Int,
        fromMillis: Long?,
        calendarName: String,
    ): List<Map<String, Any?>> {
        if (!calendarAccess(activity)) {
            throw SecurityException(
                "Calendar access is not granted. Ask the user to allow it in Settings.",
            )
        }
        val begin = fromMillis ?: System.currentTimeMillis()
        val span = days.coerceIn(1, 366).toLong() * 24L * 60L * 60L * 1000L
        val end = begin + span
        val projection = arrayOf(
            android.provider.CalendarContract.Instances.TITLE,
            android.provider.CalendarContract.Instances.BEGIN,
            android.provider.CalendarContract.Instances.END,
            android.provider.CalendarContract.Instances.ALL_DAY,
            android.provider.CalendarContract.Instances.EVENT_LOCATION,
            android.provider.CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
            android.provider.CalendarContract.Instances.DESCRIPTION,
            android.provider.CalendarContract.Instances.EVENT_ID,
        )
        val needle = query.trim()
        val wantedCalendar = calendarName.trim()
        var calendarIdArg: String? = null
        if (wantedCalendar.isNotEmpty()) {
            val calCursor = activity.contentResolver.query(
                android.provider.CalendarContract.Calendars.CONTENT_URI,
                arrayOf(android.provider.CalendarContract.Calendars._ID),
                "${android.provider.CalendarContract.Calendars.CALENDAR_DISPLAY_NAME} = ? COLLATE NOCASE",
                arrayOf(wantedCalendar),
                null,
            )
            calCursor?.use { rows ->
                if (rows.moveToFirst()) calendarIdArg = rows.getLong(0).toString()
            }
            if (calendarIdArg == null) {
                val available = calendars(activity).joinToString(", ") {
                    it["name"].toString()
                }
                throw IllegalStateException(
                    "No calendar named '$wantedCalendar'. Available: $available",
                )
            }
        }
        val selectionParts = ArrayList<String>()
        val selectionArgList = ArrayList<String>()
        if (needle.isNotEmpty()) {
            selectionParts.add("${android.provider.CalendarContract.Instances.TITLE} LIKE ?")
            selectionArgList.add("%$needle%")
        }
        if (calendarIdArg != null) {
            selectionParts.add("${android.provider.CalendarContract.Instances.CALENDAR_ID} = ?")
            selectionArgList.add(calendarIdArg!!)
        }
        val selection =
            if (selectionParts.isEmpty()) null else selectionParts.joinToString(" AND ")
        val selectionArgs =
            if (selectionArgList.isEmpty()) null else selectionArgList.toTypedArray()
        val uri = android.provider.CalendarContract.Instances.CONTENT_URI
            .buildUpon()
            .appendPath(begin.toString())
            .appendPath(end.toString())
            .build()
        val cursor = activity.contentResolver.query(
            uri,
            projection,
            selection,
            selectionArgs,
            "${android.provider.CalendarContract.Instances.BEGIN} ASC",
        ) ?: return emptyList()
        val format = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
        val out = ArrayList<Map<String, Any?>>()
        cursor.use { rows ->
            while (rows.moveToNext() && out.size < max.coerceIn(1, 100)) {
                val description = rows.getString(6) ?: ""
                out.add(
                    mapOf(
                        "title" to (rows.getString(0) ?: "(no title)"),
                        "start" to format.format(java.util.Date(rows.getLong(1))),
                        "end" to format.format(java.util.Date(rows.getLong(2))),
                        "allDay" to (rows.getInt(3) == 1),
                        "location" to (rows.getString(4) ?: ""),
                        "calendar" to (rows.getString(5) ?: ""),
                        "description" to description.take(200),
                        "startMillis" to rows.getLong(1),
                        "eventId" to rows.getLong(7).toString(),
                    ),
                )
            }
        }
        return out
    }

    /**
     * Creates one event in a writable calendar: the named one when
     * [calendarName] is given, else the primary (else highest access
     * level). Needs WRITE_CALENDAR; the Dart tool asks the user before
     * calling, this only enforces the platform permission.
     */
    private fun calendarInsert(
        activity: Activity,
        title: String,
        description: String,
        location: String,
        startMs: Long,
        endMs: Long,
        allDay: Boolean,
        timeZoneId: String,
        calendarName: String,
    ): Map<String, Any?> {
        if (activity.checkSelfPermission(android.Manifest.permission.WRITE_CALENDAR) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException(
                "Calendar write access is not granted. Ask the user to allow Calendar in Settings > Permissions.",
            )
        }
        if (title.isBlank()) throw IllegalArgumentException("title is required")
        if (startMs <= 0L) throw IllegalArgumentException("start is required")
        if (endMs <= startMs && !allDay) {
            throw IllegalArgumentException("end must be after start")
        }
        val resolver = activity.contentResolver
        val editorAccess = android.provider.CalendarContract.Calendars.CAL_ACCESS_EDITOR
        data class CalRow(val id: Long, val name: String, val primary: Boolean, val access: Int)
        val visible = ArrayList<CalRow>()
        val projection = arrayOf(
            android.provider.CalendarContract.Calendars._ID,
            android.provider.CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            android.provider.CalendarContract.Calendars.IS_PRIMARY,
            android.provider.CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
        )
        val cursor = resolver.query(
            android.provider.CalendarContract.Calendars.CONTENT_URI,
            projection,
            "${android.provider.CalendarContract.Calendars.VISIBLE} = 1",
            null,
            null,
        )
        cursor?.use { rows ->
            while (rows.moveToNext()) {
                visible.add(
                    CalRow(
                        rows.getLong(0),
                        rows.getString(1) ?: "",
                        rows.getInt(2) == 1,
                        rows.getInt(3),
                    ),
                )
            }
        }
        val writable = visible.filter { it.access >= editorAccess }
        val chosen: CalRow = when {
            calendarName.isNotBlank() -> {
                val wanted = calendarName.trim()
                val match = visible.firstOrNull {
                    it.name.equals(wanted, ignoreCase = true)
                } ?: throw IllegalStateException(
                    "No calendar named '$wanted'. Available: " +
                        visible.joinToString(", ") { it.name },
                )
                if (match.access < editorAccess) {
                    throw IllegalStateException(
                        "Calendar '$wanted' is read-only. Writable calendars: " +
                            writable.joinToString(", ") { it.name },
                    )
                }
                match
            }
            writable.isEmpty() ->
                throw IllegalStateException("No writable calendar on this phone.")
            else -> writable.maxByOrNull {
                (if (it.primary) 1000 else 0) + it.access
            }!!
        }
        val calendarId = chosen.id
        val chosenName = chosen.name
        val values = android.content.ContentValues().apply {
            put(android.provider.CalendarContract.Events.CALENDAR_ID, calendarId)
            put(android.provider.CalendarContract.Events.TITLE, title)
            put(android.provider.CalendarContract.Events.DESCRIPTION, description)
            put(android.provider.CalendarContract.Events.EVENT_LOCATION, location)
            put(android.provider.CalendarContract.Events.DTSTART, startMs)
            put(android.provider.CalendarContract.Events.DTEND, endMs)
            put(
                android.provider.CalendarContract.Events.ALL_DAY,
                if (allDay) 1 else 0,
            )
            put(
                android.provider.CalendarContract.Events.EVENT_TIMEZONE,
                when {
                    allDay -> "UTC"
                    timeZoneId.isNotBlank() -> timeZoneId
                    else -> java.util.TimeZone.getDefault().id
                },
            )
            put(android.provider.CalendarContract.Events.HAS_ALARM, 0)
        }
        val uri = resolver.insert(
            android.provider.CalendarContract.Events.CONTENT_URI,
            values,
        ) ?: throw IllegalStateException("Calendar insert failed.")
        return mapOf(
            "ok" to true,
            "id" to uri.lastPathSegment,
            "calendar" to chosenName,
        )
    }

    /** Visible calendars for the model/user to choose from. Read-only. */
    private fun calendars(activity: Activity): List<Map<String, Any?>> {
        if (!calendarAccess(activity)) {
            throw SecurityException(
                "Calendar access is not granted. Ask the user to allow it in Settings.",
            )
        }
        val editorAccess = android.provider.CalendarContract.Calendars.CAL_ACCESS_EDITOR
        val projection = arrayOf(
            android.provider.CalendarContract.Calendars._ID,
            android.provider.CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            android.provider.CalendarContract.Calendars.ACCOUNT_NAME,
            android.provider.CalendarContract.Calendars.ACCOUNT_TYPE,
            android.provider.CalendarContract.Calendars.IS_PRIMARY,
            android.provider.CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
        )
        val cursor = activity.contentResolver.query(
            android.provider.CalendarContract.Calendars.CONTENT_URI,
            projection,
            "${android.provider.CalendarContract.Calendars.VISIBLE} = 1",
            null,
            null,
        ) ?: return emptyList()
        val out = ArrayList<Map<String, Any?>>()
        cursor.use { rows ->
            while (rows.moveToNext()) {
                out.add(
                    mapOf(
                        "id" to rows.getLong(0).toString(),
                        "name" to (rows.getString(1) ?: ""),
                        "account" to (rows.getString(2) ?: ""),
                        "type" to (rows.getString(3) ?: ""),
                        "primary" to (rows.getInt(4) == 1),
                        "writable" to (rows.getInt(5) >= editorAccess),
                    ),
                )
            }
        }
        return out
    }

    /**
     * Deletes one event (a recurring series deletes as a whole), but only
     * when the event actually lives on the named calendar — the named
     * calendar is the safety check against deleting by a stale/wrong id.
     */
    private fun calendarDelete(
        activity: Activity,
        eventId: String,
        calendarName: String,
    ): Map<String, Any?> {
        if (activity.checkSelfPermission(android.Manifest.permission.WRITE_CALENDAR) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException(
                "Calendar write access is not granted. Ask the user to allow Calendar in Settings > Permissions.",
            )
        }
        val id = eventId.trim().toLongOrNull()
            ?: throw IllegalArgumentException("eventId must be numeric, got '$eventId'")
        val wanted = calendarName.trim()
        if (wanted.isEmpty()) {
            throw IllegalArgumentException("calendar is required for delete")
        }
        val resolver = activity.contentResolver
        var expectedId: Long? = null
        resolver.query(
            android.provider.CalendarContract.Calendars.CONTENT_URI,
            arrayOf(android.provider.CalendarContract.Calendars._ID),
            "${android.provider.CalendarContract.Calendars.CALENDAR_DISPLAY_NAME} = ? COLLATE NOCASE",
            arrayOf(wanted),
            null,
        )?.use { rows ->
            if (rows.moveToFirst()) expectedId = rows.getLong(0)
        }
        val expected = expectedId ?: throw IllegalStateException(
            "No calendar named '$wanted'. Available: " +
                calendars(activity).joinToString(", ") { it["name"].toString() },
        )
        val uri = android.provider.CalendarContract.Events.CONTENT_URI
            .buildUpon()
            .appendPath(id.toString())
            .build()
        var actualId: Long? = null
        resolver.query(
            uri,
            arrayOf(android.provider.CalendarContract.Events.CALENDAR_ID),
            null,
            null,
            null,
        )?.use { rows ->
            if (rows.moveToFirst()) actualId = rows.getLong(0)
        }
        val actual = actualId
            ?: throw IllegalStateException("No event with id $id.")
        if (actual != expected) {
            var actualName = actual.toString()
            resolver.query(
                android.provider.CalendarContract.Calendars.CONTENT_URI,
                arrayOf(android.provider.CalendarContract.Calendars.CALENDAR_DISPLAY_NAME),
                "${android.provider.CalendarContract.Calendars._ID} = ?",
                arrayOf(actual.toString()),
                null,
            )?.use { rows ->
                if (rows.moveToFirst()) actualName = rows.getString(0) ?: actualName
            }
            throw IllegalStateException(
                "Event $id is on calendar '$actualName', not '$wanted'. Refusing to delete.",
            )
        }
        val deleted = resolver.delete(uri, null, null)
        if (deleted == 0) {
            throw IllegalStateException("No event with id $id.")
        }
        return mapOf("ok" to true, "id" to id.toString(), "deleted" to deleted)
    }

    // ---- device ------------------------------------------------------------

    private fun deviceInfo(activity: Activity): Map<String, Any?> {
        val dm = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display?.getRealMetrics(dm)
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.getRealMetrics(dm)
        }
        val stat = StatFs(Environment.getExternalStorageDirectory().path)
        val battery = activity.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val level = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = battery?.isCharging ?: false
        val cm = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val network = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        val storage = Environment.getExternalStorageDirectory().absolutePath
        val termux = try {
            activity.packageManager.getPackageInfo("com.termux", 0)
            true
        } catch (_: Throwable) {
            false
        }
        val termuxReady = termux &&
            activity.checkSelfPermission("com.termux.permission.RUN_COMMAND") ==
                PackageManager.PERMISSION_GRANTED
        val shizuku = try {
            activity.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (_: Throwable) {
            false
        }
        val su = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su").any { File(it).exists() }
        val mediaOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
        } else {
            activity.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
        val notificationsOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return mapOf(
            "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL,
            "device" to Build.DEVICE,
            "android" to Build.VERSION.RELEASE,
            "sdk" to Build.VERSION.SDK_INT,
            "screenWidth" to dm.widthPixels,
            "screenHeight" to dm.heightPixels,
            "density" to dm.density,
            "storageRoot" to storage,
            "storageTotal" to stat.totalBytes,
            "storageFree" to stat.availableBytes,
            "battery" to level,
            "charging" to charging,
            "network" to network,
            "allFiles" to hasAllFiles(),
            "accessibility" to isAccessibilityEnabled(activity),
            "accessibilityConnected" to (A11yService.instance != null),
            "media" to mediaOk,
            "notifications" to notificationsOk,
            "termux" to termux,
            "termuxReady" to termuxReady,
            "shizuku" to shizuku,
            "root" to su,
            "versionName" to runCatching {
                activity.packageManager.getPackageInfo(activity.packageName, 0).versionName
            }.getOrNull(),
        )
    }

    private fun screenSizeText(activity: Activity): String {
        val dm = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display?.getRealMetrics(dm)
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.getRealMetrics(dm)
        }
        return "${dm.widthPixels}x${dm.heightPixels}"
    }

    // ---- screen ------------------------------------------------------------

    private fun screenshot(ctx: Context, maxPx: Int, quality: Int): Map<String, Any?> =
        accessibility(ctx).screenshot(maxPx, quality)

    /**
     * The bound service, with honest failure states instead of one blanket
     * "Screen control is off":
     * - disabled: the secure setting no longer names our service;
     * - enabled-rebinding: enabled but not bound yet (MIUI rebinds every few
     *   seconds) — wait once briefly, then say so;
     * - locked: the keyguard is up and no instance is bound;
     * - no active window: connected but the tree is unreadable (dumpUi).
     */
    private fun accessibility(ctx: Context): A11yService {
        A11yService.instance?.let { return it }
        if (!isAccessibilityEnabled(ctx)) {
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

    private fun gesture(ctx: Context, block: (A11yService) -> Boolean): Map<String, Any?> {
        val ok = block(accessibility(ctx))
        return mapOf("ok" to ok)
    }

    // ---- images and media --------------------------------------------------

    private fun encodeImage(ctx: Context, path: String, maxPx: Int, quality: Int): Map<String, Any?> {
        if (path.isBlank()) throw IllegalArgumentException("path is required")
        val stream = if (path.startsWith("content://")) {
            ctx.contentResolver.openInputStream(Uri.parse(path))
        } else {
            val file = File(path)
            if (!file.exists()) throw IllegalArgumentException("File not found: $path")
            if (!file.canRead()) throw IllegalArgumentException("Cannot read file (permission): $path")
            file.inputStream()
        } ?: throw IllegalArgumentException("Could not open image: $path")
        return ImageOps.encodeStream(stream, maxPx, quality)
    }

    private fun media(ctx: Context, kind: String, limit: Int): List<Map<String, Any?>> {
        val collection = when (kind.lowercase()) {
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val albumColumn = if (kind.lowercase() == "audio") {
            MediaStore.Audio.Media.ALBUM
        } else {
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
        }
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            albumColumn,
        )
        val out = ArrayList<Map<String, Any?>>(limit)
        try {
            ctx.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val albumCol = cursor.getColumnIndex(albumColumn)
                while (cursor.moveToNext() && out.size < limit) {
                    val id = cursor.getLong(idCol)
                    out.add(
                        mapOf(
                            "uri" to Uri.withAppendedPath(collection, id.toString()).toString(),
                            "name" to cursor.getString(nameCol),
                            "size" to cursor.getLong(sizeCol),
                            "date" to cursor.getLong(dateCol) * 1000,
                            "album" to if (albumCol >= 0) cursor.getString(albumCol) else null,
                        ),
                    )
                }
            }
        } catch (e: SecurityException) {
            throw IllegalStateException(
                "No media access. Grant Photos access in Settings > Apps > Mobile Agent > Permissions.",
            )
        }
        return out
    }

    // ---- apps --------------------------------------------------------------

    private fun listApps(ctx: Context, query: String): List<Map<String, Any?>> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        } catch (_: Throwable) {
            emptyList()
        }
        val seen = HashSet<String>()
        val apps = ArrayList<Map<String, Any?>>(resolved.size)
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (!seen.add(pkg)) continue
            val label = info.loadLabel(pm)?.toString() ?: pkg
            if (query.isNotBlank() && !label.contains(query, true) && !pkg.contains(query, true)) continue
            apps.add(mapOf("package" to pkg, "label" to label))
        }
        apps.sortBy { (it["label"] as String).lowercase() }
        return apps
    }

    private fun openApp(ctx: Context, query: String): Map<String, Any?> {
        if (query.isBlank()) throw IllegalArgumentException("search text is required")
        val pm = ctx.packageManager
        val trimmed = query.trim()

        fun launch(pkg: String): Intent? = pm.getLaunchIntentForPackage(pkg)

        var pkg = trimmed.takeIf { it.contains('.') && launch(it) != null }
        if (pkg == null) {
            val matches = listApps(ctx, trimmed)
            if (matches.isEmpty()) {
                throw IllegalArgumentException("No app matches \"$query\". Use list_apps to see what is installed.")
            }
            // Exact label beats a substring; otherwise prefer a system app so
            // "Settings" does not open some random third-party app.
            val wanted = trimmed.lowercase()
            val scored = matches.sortedWith(
                compareBy<Map<String, Any?>> {
                    val label = (it["label"] as String).lowercase()
                    when {
                        label == wanted -> 0
                        label.startsWith(wanted) -> 1
                        else -> 2
                    }
                }.thenByDescending {
                    val p = it["package"] as String
                    try {
                        (pm.getApplicationInfo(p, 0).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                    } catch (_: Throwable) {
                        false
                    }
                },
            )
            pkg = scored.first()["package"] as String
        }
        val intent = launch(pkg!!) ?: throw IllegalArgumentException("No launch activity for $pkg")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        // Launching takes the screen, so the marker belongs on it; a chat-only
        // answer still shows no overlay (nothing touches the screen).
        A11yService.instance?.showIndicator()
        return mapOf("ok" to true, "package" to pkg)
    }

    // ---- clipboard ---------------------------------------------------------

    private fun clipboard(activity: Activity, action: String, text: String): Any {
        if (action == "set") {
            mainThread {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("agent", text))
            }
            return mapOf("ok" to true)
        }
        var value: String? = null
        onMainBlocking {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            value = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString()
        }
        return if (value == null) {
            mapOf(
                "ok" to false,
                "reason" to "Android only lets the app in front read the clipboard. Open the app that holds the text, then try again.",
            )
        } else {
            mapOf("ok" to true, "text" to value)
        }
    }

    // ---- helpers -----------------------------------------------------------

    private fun mainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else {
            Handler(Looper.getMainLooper()).post(block)
        }
    }

    private fun onMainBlocking(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
    }

    private fun strArg(args: Map<*, *>, key: String, fallback: String = ""): String =
        (args[key] as? String)?.takeIf { it.isNotEmpty() } ?: fallback

    private fun numArg(args: Map<*, *>, key: String): Float =
        when (val v = args[key]) {
            is Number -> v.toFloat()
            is String -> v.toFloatOrNull() ?: throw IllegalArgumentException("$key must be a number")
            else -> throw IllegalArgumentException("$key is required")
        }

    private fun intArg(args: Map<*, *>, key: String, fallback: Int): Int =
        when (val v = args[key]) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: fallback
            else -> fallback
        }

    private fun boolArg(args: Map<*, *>, key: String, fallback: Boolean): Boolean =
        when (val v = args[key]) {
            is Boolean -> v
            is String -> v.equals("true", true)
            else -> fallback
        }
}
