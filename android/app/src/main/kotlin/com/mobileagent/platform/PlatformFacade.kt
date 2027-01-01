// Kotlin - platform/PlatformFacade.kt - typed app-scoped platform API (replaces DeviceBridge string dispatch)
package com.mobileagent.platform

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.FileProvider
import com.mobileagent.ConfirmNotifier
import com.mobileagent.ImageOps
import com.mobileagent.PromptReceiver
import com.mobileagent.Routines
import com.mobileagent.app.AppEvents
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.resume

/**
 * Typed replacement for `DeviceBridge`'s string-dispatched handler list. Every
 * method is suspend: blocking work runs on [ioDispatcher] via
 * [kotlinx.coroutines.runInterruptible] and main-looper work/callbacks run on
 * the main dispatcher, so nothing blocks the caller's dispatcher.
 *
 * Method names, arguments and result shapes follow `lib/core/bridge.dart`
 * wrappers; map keys and error messages match the old bridge handlers.
 */
class PlatformFacade(
    private val appContext: Context,
    private val events: AppEvents,
    private val gateway: ActivityGateway,
    private val ui: UiBackend = AndroidUiBackend(appContext),
    private val web: WebBackend = AndroidWebBackend(appContext),
    private val commands: CommandBackend = TermuxCommandBackend,
    private val runService: RunServiceBackend = AndroidRunServiceBackend,
    private val cipher: PlatformCipher = KeystorePlatformCipher(),
    private val clipboard: ClipboardBackend = AndroidClipboardBackend(appContext),
    private val pickedFiles: PickedFileStore = AndroidPickedFileStore(appContext),
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    mainDispatcher: CoroutineDispatcher? = null,
    tts: TtsBackend = AndroidTtsBackend(appContext, mainDispatcher),
) {
    private val io: CoroutineDispatcher = ioDispatcher
    private val mainOverride: CoroutineDispatcher? = mainDispatcher
    private val main: CoroutineDispatcher
        get() = mainOverride ?: Dispatchers.Main.immediate
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val speechController = SpeechController(appContext, gateway, mainDispatcher)
    val ttsController: TtsController = TtsController(
        backend = tts,
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + main),
    )

    /** Cancels any in-flight speech (called when the Activity detaches). */
    fun cancelSpeech() {
        speechController.cancelActive()
    }

    /** Stops any active or queued on-device TTS playback. */
    fun stopTts() {
        ttsController.stop()
    }

    // ---- capabilities ------------------------------------------------------

    suspend fun capabilities(): Map<String, Any?> = mapOf(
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

    suspend fun allFiles(): Boolean = hasAllFiles()

    suspend fun requestAllFiles() {
        withContext(main) {
            val activity = gateway.requireActivity("requestAllFiles")
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withContext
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
    }

    suspend fun accessibilityEnabled(): Boolean = AccessibilityState.isEnabled(appContext)

    suspend fun accessibilityStatus(): Map<String, Boolean> = mapOf(
        "enabled" to AccessibilityState.isEnabled(appContext),
        "connected" to ui.isConnected(),
    )

    /**
     * A reinstall leaves the accessibility binding stale: toggling the service
     * forces a rebind. Needs WRITE_SECURE_SETTINGS (granted once over adb).
     */
    suspend fun fixAccessibility(): Boolean = kotlinx.coroutines.runInterruptible(io) {
        // Already connected: never toggle the setting (toggling while MIUI is
        // binding wedges the service until reboot).
        if (com.mobileagent.A11yService.instance != null) return@runInterruptible true
        val resolver = appContext.contentResolver
        val component = "${appContext.packageName}/${com.mobileagent.A11yService::class.java.name}"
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
            if (!removedOk) return@runInterruptible false
            removed = true
            Thread.sleep(300)
            ok = Settings.Secure.putInt(
                resolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                1,
            )
        } catch (t: Throwable) {
            Log.e("MobileAgent", "fixAccessibility failed: ${t.message}")
            ok = false
        }
        if (removed) {
            // Restore path runs on every outcome past the removal (exceptions
            // included): leaving the service out of the list is the failure
            // this method exists to repair.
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
                Log.e("MobileAgent", "fixAccessibility restore failed: ${t.message}")
                ok = false
            }
        }
        ok
    }

    suspend fun openAccessibilitySettings() {
        withContext(main) {
            val activity = gateway.requireActivity("openAccessibilitySettings")
            activity.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    suspend fun requestNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        gateway.requestPermissions(
            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
            ActivityGateway.REQUEST_NOTIFICATIONS,
        )
    }

    suspend fun requestMedia() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                android.Manifest.permission.READ_MEDIA_IMAGES,
                android.Manifest.permission.READ_MEDIA_VIDEO,
                android.Manifest.permission.READ_MEDIA_AUDIO,
            )
        } else {
            arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        gateway.requestPermissions(perms, ActivityGateway.REQUEST_MEDIA)
    }

    suspend fun requestCalendar() {
        gateway.requestPermissions(
            arrayOf(
                android.Manifest.permission.READ_CALENDAR,
                android.Manifest.permission.WRITE_CALENDAR,
            ),
            ActivityGateway.REQUEST_CALENDAR,
        )
    }

    suspend fun calendarAccess(): Boolean =
        appContext.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    // ---- location ----------------------------------------------------------

    private fun locationGranted(): Boolean =
        appContext.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            appContext.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * One position for the composer. Asks for the runtime permission itself
     * (cancellable launcher wait, no polling sleep), then requests a single
     * fresh fix. A recent last-known position is used when no provider answers
     * within [LOCATION_WAIT_MS].
     */
    suspend fun currentLocation(): Map<String, Any?> = withContext(io) {
        gateway.requireActivity("currentLocation")
        if (!locationGranted()) {
            val granted = withTimeoutOrNull(LOCATION_PERMISSION_WAIT_MS) {
                gateway.requestPermissionResult(
                    arrayOf(
                        android.Manifest.permission.ACCESS_FINE_LOCATION,
                        android.Manifest.permission.ACCESS_COARSE_LOCATION,
                    ),
                    ActivityGateway.REQUEST_LOCATION,
                )
            } ?: false
            if (!granted && !locationGranted()) {
                throw SecurityException("Location permission was not granted.")
            }
        }
        if (!locationGranted()) {
            throw SecurityException("Location permission was not granted.")
        }
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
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
                fix = awaitSingleLocation(lm, provider) ?: recent
            }
        }
        val location = fix
            ?: throw IllegalStateException(
                "No location fix yet. Turn Location on and try again.",
            )
        mapOf(
            "ok" to true,
            "lat" to location.latitude,
            "lon" to location.longitude,
            "accuracy" to location.accuracy.toDouble(),
            "ageMs" to (System.currentTimeMillis() - location.time),
            "provider" to (location.provider ?: ""),
        )
    }

    private suspend fun awaitSingleLocation(lm: LocationManager, provider: String): Location? {
        var activeListener: LocationListener? = null
        try {
            return withTimeoutOrNull(LOCATION_WAIT_MS) {
                suspendCancellableCoroutine<Location?> { cont ->
                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            if (cont.isActive) cont.resume(location)
                        }
                    }
                    activeListener = listener
                    cont.invokeOnCancellation {
                        mainHandler.post {
                            try {
                                lm.removeUpdates(listener)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    mainHandler.post {
                        try {
                            @Suppress("DEPRECATION")
                            lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                        } catch (_: Throwable) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }
            }
        } finally {
            activeListener?.let { listener ->
                mainHandler.post {
                    try {
                        lm.removeUpdates(listener)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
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

    suspend fun speech(timeoutMs: Int = 15000, showToast: Boolean = true): String {
        return speechController.speech(timeoutMs, showToast = showToast)
    }

    // ---- calendar (device provider: read + create) -------------------------

    suspend fun calendar(
        query: String = "",
        days: Int = 7,
        max: Int = 20,
        fromMillis: Long? = null,
        calendarName: String = "",
    ): List<Map<String, Any?>> = kotlinx.coroutines.runInterruptible(io) {
        calendarImpl(query, days, max, fromMillis, calendarName)
    }

    suspend fun calendarInsert(
        title: String,
        description: String = "",
        location: String = "",
        startMs: Long,
        endMs: Long,
        allDay: Boolean = false,
        timeZoneId: String = "",
        calendarName: String = "",
    ): Map<String, Any?> = kotlinx.coroutines.runInterruptible(io) {
        calendarInsertImpl(title, description, location, startMs, endMs, allDay, timeZoneId, calendarName)
    }

    suspend fun calendars(): List<Map<String, Any?>> = kotlinx.coroutines.runInterruptible(io) {
        calendarsImpl()
    }

    suspend fun calendarDelete(eventId: String, calendarName: String = ""): Map<String, Any?> =
        kotlinx.coroutines.runInterruptible(io) {
            calendarDeleteImpl(eventId, calendarName)
        }

    private fun calendarImpl(
        query: String,
        days: Int,
        max: Int,
        fromMillis: Long?,
        calendarName: String,
    ): List<Map<String, Any?>> {
        if (!hasCalendarRead()) {
            throw SecurityException(
                "Calendar access is not granted. Ask the user to allow it in Settings.",
            )
        }
        val begin = fromMillis ?: System.currentTimeMillis()
        val span = days.coerceIn(1, 366).toLong() * 24L * 60L * 60L * 1000L
        val end = begin + span
        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.EVENT_ID,
        )
        val needle = query.trim()
        val wantedCalendar = calendarName.trim()
        var calendarIdArg: String? = null
        if (wantedCalendar.isNotEmpty()) {
            val calCursor = appContext.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID),
                "${CalendarContract.Calendars.CALENDAR_DISPLAY_NAME} = ? COLLATE NOCASE",
                arrayOf(wantedCalendar),
                null,
            )
            calCursor?.use { rows ->
                if (rows.moveToFirst()) calendarIdArg = rows.getLong(0).toString()
            }
            if (calendarIdArg == null) {
                val available = calendarsImpl().joinToString(", ") {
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
            selectionParts.add("${CalendarContract.Instances.TITLE} LIKE ?")
            selectionArgList.add("%$needle%")
        }
        if (calendarIdArg != null) {
            selectionParts.add("${CalendarContract.Instances.CALENDAR_ID} = ?")
            selectionArgList.add(calendarIdArg!!)
        }
        val selection =
            if (selectionParts.isEmpty()) null else selectionParts.joinToString(" AND ")
        val selectionArgs =
            if (selectionArgList.isEmpty()) null else selectionArgList.toTypedArray()
        val uri = CalendarContract.Instances.CONTENT_URI
            .buildUpon()
            .appendPath(begin.toString())
            .appendPath(end.toString())
            .build()
        val cursor = appContext.contentResolver.query(
            uri,
            projection,
            selection,
            selectionArgs,
            "${CalendarContract.Instances.BEGIN} ASC",
        ) ?: return emptyList()
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val out = ArrayList<Map<String, Any?>>()
        cursor.use { rows ->
            while (rows.moveToNext() && out.size < max.coerceIn(1, 100)) {
                val description = rows.getString(6) ?: ""
                out.add(
                    mapOf(
                        "title" to (rows.getString(0) ?: "(no title)"),
                        "start" to format.format(Date(rows.getLong(1))),
                        "end" to format.format(Date(rows.getLong(2))),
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

    private fun calendarInsertImpl(
        title: String,
        description: String,
        location: String,
        startMs: Long,
        endMs: Long,
        allDay: Boolean,
        timeZoneId: String,
        calendarName: String,
    ): Map<String, Any?> {
        if (appContext.checkSelfPermission(android.Manifest.permission.WRITE_CALENDAR) !=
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
        val resolver = appContext.contentResolver
        val editorAccess = CalendarContract.Calendars.CAL_ACCESS_EDITOR
        data class CalRow(val id: Long, val name: String, val primary: Boolean, val access: Int)
        val visible = ArrayList<CalRow>()
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
        )
        val cursor = resolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            "${CalendarContract.Calendars.VISIBLE} = 1",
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
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DESCRIPTION, description)
            put(CalendarContract.Events.EVENT_LOCATION, location)
            put(CalendarContract.Events.DTSTART, startMs)
            put(CalendarContract.Events.DTEND, endMs)
            put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
            put(
                CalendarContract.Events.EVENT_TIMEZONE,
                when {
                    allDay -> "UTC"
                    timeZoneId.isNotBlank() -> timeZoneId
                    else -> TimeZone.getDefault().id
                },
            )
            put(CalendarContract.Events.HAS_ALARM, 0)
        }
        val uri = resolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: throw IllegalStateException("Calendar insert failed.")
        return mapOf(
            "ok" to true,
            "id" to uri.lastPathSegment,
            "calendar" to chosenName,
        )
    }

    private fun calendarsImpl(): List<Map<String, Any?>> {
        if (!hasCalendarRead()) {
            throw SecurityException(
                "Calendar access is not granted. Ask the user to allow it in Settings.",
            )
        }
        val editorAccess = CalendarContract.Calendars.CAL_ACCESS_EDITOR
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.ACCOUNT_TYPE,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
        )
        val cursor = appContext.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            "${CalendarContract.Calendars.VISIBLE} = 1",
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

    private fun calendarDeleteImpl(eventId: String, calendarName: String): Map<String, Any?> {
        if (appContext.checkSelfPermission(android.Manifest.permission.WRITE_CALENDAR) !=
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
        val resolver = appContext.contentResolver
        var expectedId: Long? = null
        resolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID),
            "${CalendarContract.Calendars.CALENDAR_DISPLAY_NAME} = ? COLLATE NOCASE",
            arrayOf(wanted),
            null,
        )?.use { rows ->
            if (rows.moveToFirst()) expectedId = rows.getLong(0)
        }
        val expected = expectedId ?: throw IllegalStateException(
            "No calendar named '$wanted'. Available: " +
                calendarsImpl().joinToString(", ") { it["name"].toString() },
        )
        val uri = CalendarContract.Events.CONTENT_URI
            .buildUpon()
            .appendPath(id.toString())
            .build()
        var actualId: Long? = null
        resolver.query(
            uri,
            arrayOf(CalendarContract.Events.CALENDAR_ID),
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
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME),
                "${CalendarContract.Calendars._ID} = ?",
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

    private fun hasCalendarRead(): Boolean =
        appContext.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    // ---- device ------------------------------------------------------------

    suspend fun deviceInfo(): Map<String, Any?> = kotlinx.coroutines.runInterruptible(io) {
        val dm = realMetrics(appContext)
        val stat = StatFs(Environment.getExternalStorageDirectory().path)
        val battery = appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val level = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = battery?.isCharging ?: false
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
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
            appContext.packageManager.getPackageInfo("com.termux", 0)
            true
        } catch (_: Throwable) {
            false
        }
        val termuxReady = termux &&
            appContext.checkSelfPermission("com.termux.permission.RUN_COMMAND") ==
            PackageManager.PERMISSION_GRANTED
        val shizuku = try {
            appContext.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (_: Throwable) {
            false
        }
        val su = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su").any { File(it).exists() }
        val mediaOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            appContext.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
        val notificationsOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        mapOf(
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
            "accessibility" to AccessibilityState.isEnabled(appContext),
            "accessibilityConnected" to ui.isConnected(),
            "media" to mediaOk,
            "notifications" to notificationsOk,
            "termux" to termux,
            "termuxReady" to termuxReady,
            "shizuku" to shizuku,
            "root" to su,
            "versionName" to runCatching {
                appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
            }.getOrNull(),
        )
    }

    private fun realMetrics(ctx: Context): DisplayMetrics {
        val dm = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val display = try {
                (ctx.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager)
                    ?.getDisplay(Display.DEFAULT_DISPLAY)
            } catch (_: Throwable) {
                null
            }
            if (display != null) {
                @Suppress("DEPRECATION")
                display.getRealMetrics(dm)
            }
        }
        if (dm.widthPixels == 0) {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            try {
                @Suppress("DEPRECATION")
                wm?.defaultDisplay?.getRealMetrics(dm)
            } catch (_: Throwable) {
            }
        }
        if (dm.widthPixels == 0) {
            val fallback = ctx.resources.displayMetrics
            dm.widthPixels = fallback.widthPixels
            dm.heightPixels = fallback.heightPixels
            dm.density = fallback.density
        }
        return dm
    }

    // ---- images and media --------------------------------------------------

    suspend fun screenshot(maxPx: Int = 1400, quality: Int = 82): Map<String, Any?> =
        kotlinx.coroutines.runInterruptible(io) { ui.screenshot(maxPx, quality) }

    suspend fun encodeImage(
        path: String,
        maxPx: Int = 1400,
        quality: Int = 82,
    ): Map<String, Any?> = kotlinx.coroutines.runInterruptible(io) {
        if (path.isBlank()) throw IllegalArgumentException("path is required")
        val stream = if (path.startsWith("content://")) {
            appContext.contentResolver.openInputStream(Uri.parse(path))
        } else {
            val file = File(path)
            if (!file.exists()) throw IllegalArgumentException("File not found: $path")
            if (!file.canRead()) throw IllegalArgumentException("Cannot read file (permission): $path")
            file.inputStream()
        } ?: throw IllegalArgumentException("Could not open image: $path")
        ImageOps.encodeStream(stream, maxPx, quality)
    }

    suspend fun media(kind: String = "image", limit: Int = 60): List<Map<String, Any?>> =
        kotlinx.coroutines.runInterruptible(io) {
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
                appContext.contentResolver.query(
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
            out
        }

    // ---- document picker ---------------------------------------------------

    suspend fun pickFile(): Map<String, Any?>? {
        val uri = gateway.pickFileUri() ?: return null
        return kotlinx.coroutines.runInterruptible(io) { pickedFiles.import(uri) }
    }

    /**
     * Camera or gallery pick (image_picker equivalent): takes a URI, copies it
     * into app storage, then encodes it exactly like the file-attach path.
     * Returns `{base64, name, mime}` or null when cancelled.
     */
    suspend fun pickImage(source: String = "gallery", maxPx: Int = 1400): Map<String, Any?>? {
        val uri = gateway.pickImageUri(source) ?: return null
        val imported = kotlinx.coroutines.runInterruptible(io) { pickedFiles.import(uri) } ?: return null
        val path = imported["path"] as? String ?: return null
        val encoded = encodeImage(path, maxPx)
        val base64 = encoded["base64"] as? String ?: ""
        if (base64.isEmpty()) return null
        return mapOf(
            "base64" to base64,
            "name" to (imported["name"] ?: ""),
            "mime" to (imported["mime"] ?: "image/jpeg"),
        )
    }

    // ---- UI tree and input -------------------------------------------------

    suspend fun ui(maxNodes: Int = 260): String =
        kotlinx.coroutines.runInterruptible(io) { ui.dumpUi(maxNodes) }

    suspend fun findUi(query: String, max: Int = 10): String =
        kotlinx.coroutines.runInterruptible(io) { ui.findUi(query, max) }

    suspend fun scrollTo(
        text: String,
        maxSwipes: Int = 6,
        forward: Boolean = true,
    ): String = kotlinx.coroutines.runInterruptible(io) {
        ui.scrollTo(text, maxSwipes, forward)
    }

    suspend fun waitFor(text: String, timeoutMs: Int = 4000): String =
        kotlinx.coroutines.runInterruptible(io) { ui.waitFor(text, timeoutMs) }

    suspend fun screenHash(): String =
        kotlinx.coroutines.runInterruptible(io) { ui.screenHash() }

    suspend fun runSteps(steps: String): String =
        kotlinx.coroutines.runInterruptible(io) { ui.runSteps(steps) }

    suspend fun captureUi(maxNodes: Int = 600, changedFrom: String? = null): Map<String, Any?> =
        kotlinx.coroutines.runInterruptible(io) { ui.captureUi(maxNodes, changedFrom ?: "") }

    suspend fun uiAct(
        action: String,
        captureId: Long,
        ref: Int,
        path: String,
        expected: String,
        text: String = "",
        clear: Boolean = false,
        forward: Boolean = true,
    ): Map<String, Any?> = kotlinx.coroutines.runInterruptible(io) {
        ui.actOnUi(action, captureId, ref, path, expected, text, clear, forward)
    }

    suspend fun tapUiText(text: String, index: Int = 0): Map<String, Any?> =
        kotlinx.coroutines.runInterruptible(io) { ui.tapUiText(text, index) }

    suspend fun tap(x: Double, y: Double): Boolean =
        kotlinx.coroutines.runInterruptible(io) { ui.tap(x.toFloat(), y.toFloat()) }

    suspend fun longPress(x: Double, y: Double): Boolean =
        kotlinx.coroutines.runInterruptible(io) { ui.longPress(x.toFloat(), y.toFloat()) }

    suspend fun swipe(
        x1: Double,
        y1: Double,
        x2: Double,
        y2: Double,
        durationMs: Int = 300,
    ): Boolean = kotlinx.coroutines.runInterruptible(io) {
        ui.swipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), durationMs.toLong())
    }

    suspend fun typeText(text: String, submit: Boolean = false): Map<String, Any?> =
        kotlinx.coroutines.runInterruptible(io) { ui.typeText(text, submit) }

    suspend fun press(key: String): Boolean =
        kotlinx.coroutines.runInterruptible(io) { ui.pressKey(key) }

    // ---- apps --------------------------------------------------------------

    suspend fun openApp(query: String): Map<String, Any?> =
        kotlinx.coroutines.runInterruptible(io) {
            if (query.isBlank()) throw IllegalArgumentException("search text is required")
            val pm = appContext.packageManager
            val trimmed = query.trim()

            fun launch(pkg: String): Intent? = pm.getLaunchIntentForPackage(pkg)

            var pkg = trimmed.takeIf { it.contains('.') && launch(it) != null }
            if (pkg == null) {
                val matches = listAppsImpl(trimmed)
                if (matches.isEmpty()) {
                    throw IllegalArgumentException(
                        "No app matches \"$query\". Use list_apps to see what is installed.",
                    )
                }
                // Exact label beats a substring; otherwise prefer a system app.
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
                            (pm.getApplicationInfo(p, 0).flags and
                                android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                        } catch (_: Throwable) {
                            false
                        }
                    },
                )
                pkg = scored.first()["package"] as String
            }
            val intent = launch(pkg!!) ?: throw IllegalArgumentException("No launch activity for $pkg")
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(intent)
            // Launching takes the screen, so the marker belongs on it.
            ui.showIndicator("Mobile Agent is working")
            mapOf("ok" to true, "package" to pkg)
        }

    suspend fun listApps(query: String = ""): List<Map<String, Any?>> =
        kotlinx.coroutines.runInterruptible(io) { listAppsImpl(query) }

    private fun listAppsImpl(query: String): List<Map<String, Any?>> {
        val pm = appContext.packageManager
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

    // ---- clipboard ---------------------------------------------------------

    suspend fun clipboard(action: String = "get", text: String = ""): Map<String, Any?> =
        withContext(main) {
            if (action == "set") {
                clipboard.setText(text)
                mapOf("ok" to true)
            } else {
                val value = clipboard.getText()
                if (value == null) {
                    mapOf(
                        "ok" to false,
                        "reason" to "Android only lets the app in front read the clipboard. Open the app that holds the text, then try again.",
                    )
                } else {
                    mapOf("ok" to true, "text" to value)
                }
            }
        }

    // ---- links -------------------------------------------------------------

    suspend fun openUrl(url: String, partial: Boolean = true) {
        withContext(main) {
            val activity = gateway.requireActivity("openUrl")
            if (url.isBlank()) throw IllegalArgumentException("url is required")
            val uri = Uri.parse(url.trim())
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                throw IllegalArgumentException("Only http(s) URLs can be opened in the browser.")
            }
            val builder = CustomTabsIntent.Builder()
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
                activity.startActivity(
                    Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    suspend fun openExternalUrl(url: String) {
        withContext(main) {
            val activity = gateway.requireActivity("openExternalUrl")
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
    }

    suspend fun takeOAuthRedirect(): String? = events.takeOAuthRedirect()

    // ---- agent-owned WebView ----------------------------------------------

    suspend fun webOpen(url: String): Map<String, Any?> =
        kotlinx.coroutines.runInterruptible(io) { web.open(url) }

    suspend fun webSnapshot(): Map<String, Any?> =
        kotlinx.coroutines.runInterruptible(io) { web.snapshot() }

    suspend fun webClick(index: Int): Map<String, Any?> =
        kotlinx.coroutines.runInterruptible(io) { web.click(index) }

    suspend fun webType(index: Int, text: String, submit: Boolean = false): Map<String, Any?> =
        kotlinx.coroutines.runInterruptible(io) { web.typeText(index, text, submit) }

    suspend fun webEval(script: String): Map<String, Any?> =
        kotlinx.coroutines.runInterruptible(io) { web.eval(script) }

    suspend fun webClose() {
        kotlinx.coroutines.runInterruptible(io) { web.close() }
    }

    // ---- overlay / control session ----------------------------------------

    suspend fun hideControlIndicator() {
        withContext(main) { ui.setRunActive(false) }
    }

    suspend fun showControlIndicator(text: String = "Mobile Agent is working") {
        withContext(main) { ui.showIndicator(text) }
    }

    suspend fun armControlIndicator() {
        withContext(main) { ui.setRunActive(true) }
    }

    suspend fun startControlSession(): Boolean =
        withContext(main) { ui.startControlSession() }

    suspend fun stopControlSession(bringToFront: Boolean = true) {
        withContext(main) { ui.stopControlSession(bringToFront = bringToFront) }
    }

    suspend fun bringToFront() {
        withContext(main) { ui.bringToFront() }
    }

    // ---- at-rest encryption ------------------------------------------------

    suspend fun secureEncrypt(plain: String): String =
        kotlinx.coroutines.runInterruptible(io) { cipher.encrypt(plain) }

    suspend fun secureDecrypt(cipherBase64: String): String =
        kotlinx.coroutines.runInterruptible(io) { cipher.decrypt(cipherBase64) }

    // ---- installer ---------------------------------------------------------

    suspend fun installApk(path: String): Map<String, Any?> {
        val ctx = appContext
        val file = File(path)
        if (!file.exists()) throw IllegalArgumentException("APK not found: $path")
        if (!file.name.endsWith(".apk", ignoreCase = true)) {
            throw IllegalArgumentException("Not an APK file: $path")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !ctx.packageManager.canRequestPackageInstalls()
        ) {
            withContext(main) {
                try {
                    ctx.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${ctx.packageName}"),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (_: Throwable) {
                }
            }
            return mapOf(
                "ok" to false,
                "error" to "Allow 'Install unknown apps' for Mobile Agent in Settings, then try again.",
            )
        }
        val uri = kotlinx.coroutines.runInterruptible(io) {
            FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            clipData = android.content.ClipData.newRawUri(null, uri)
        }
        withContext(main) { ctx.startActivity(intent) }
        return mapOf("ok" to true, "opened" to true, "path" to path)
    }

    // ---- prompts, confirm, routines, runs ---------------------------------

    suspend fun takePrompt(): String? {
        val value = PromptReceiver.take(appContext) ?: return null
        return value.takeIf { it.trim().isNotEmpty() }
    }

    suspend fun notifyConfirm(title: String = "Confirm", body: String = "") {
        if (!events.isInForeground) {
            withContext(main) { ConfirmNotifier.notify(appContext, title, body) }
        }
    }

    suspend fun dismissConfirm() {
        withContext(main) { ConfirmNotifier.cancel(appContext) }
    }

    suspend fun scheduleRoutine(
        id: String,
        atMillis: Long,
        prompt: String,
        daily: Boolean = true,
        hour: Int = 7,
        minute: Int = 0,
    ): Boolean = kotlinx.coroutines.runInterruptible(io) {
        Routines.schedule(appContext, id, atMillis, prompt, daily, hour, minute)
    }

    suspend fun cancelRoutine(id: String) {
        kotlinx.coroutines.runInterruptible(io) { Routines.cancel(appContext, id) }
    }

    suspend fun runCommand(
        command: String,
        workdir: String? = null,
        timeoutSec: Int = 120,
        stream: Boolean = false,
        title: String = "",
    ): Map<String, Any?> = kotlinx.coroutines.runInterruptible(io) {
        commands.run(appContext, command, workdir?.ifBlank { null }, timeoutSec, stream, title)
    }

    suspend fun detachCommand(jobId: Int): Boolean =
        kotlinx.coroutines.runInterruptible(io) { commands.detach(jobId) }

    suspend fun startRun(title: String = "Working on your phone"): Boolean =
        withContext(main) {
            try {
                runService.start(appContext, title)
                runService.setRunActive(true)
                // Raise the overlay now, and let a rebind replay it later.
                ui.setRunActive(true)
                true
            } catch (_: Throwable) {
                false
            }
        }

    suspend fun stopRun() {
        withContext(main) {
            ui.setRunActive(false)
            runService.setRunActive(false)
            // Detached Termux jobs still need the process (and its wake lock)
            // alive; the last job's delivery stops the service.
            if (!commands.hasDetachedJobs()) {
                runService.stop(appContext)
            }
        }
    }

    suspend fun toast(
        text: String,
        long: Boolean = false,
        onlyIfBackground: Boolean = false,
    ) {
        if (onlyIfBackground && events.isInForeground) return
        val length = if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
        withContext(main) {
            Toast.makeText(appContext, text, length).show()
        }
    }

    private fun hasAllFiles(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }

    companion object {
        private const val LOCATION_WAIT_MS = 7_000L
        private const val LOCATION_FRESH_MS = 60_000L
        private const val LOCATION_PERMISSION_WAIT_MS = 20_000L
    }
}
