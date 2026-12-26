// Kotlin - model/UsageApi.kt - Go quota and device usage shapes
package com.mobileagent.model

import kotlinx.serialization.json.JsonObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** One quota window: how full it is, when it clears, and the status word. */
data class UsageWindow(
    val percent: Int,
    val resetsAt: Instant? = null,
    val status: String = "ok",
) {
    companion object {
        fun fromJsonObject(json: JsonObject): UsageWindow = UsageWindow(
            percent = (json["percent"].asIntOrNull() ?: 0).coerceIn(0, 100),
            resetsAt = json["resetsAt"].asStringOrNull()?.let(::parseInstant),
            status = json["status"].asStringOrNull() ?: "ok",
        )
    }
}

/** The rolling / weekly / monthly quota the Go usage endpoint reports. */
data class GoUsage(
    val rolling: UsageWindow,
    val weekly: UsageWindow,
    val monthly: UsageWindow,
    val fetchedAt: Instant,
) {
    companion object {
        /** null when the payload is not the expected usage.rolling/weekly/monthly shape. */
        fun tryParse(json: JsonObject): GoUsage? {
            val usage = json["usage"].asObjectOrNull() ?: return null
            val rolling = usage["rolling"].asObjectOrNull() ?: return null
            val weekly = usage["weekly"].asObjectOrNull() ?: return null
            val monthly = usage["monthly"].asObjectOrNull() ?: return null
            return GoUsage(
                rolling = UsageWindow.fromJsonObject(rolling),
                weekly = UsageWindow.fromJsonObject(weekly),
                monthly = UsageWindow.fromJsonObject(monthly),
                fetchedAt = Instant.now(),
            )
        }
    }
}

/** A fetch that never throws: either usage or a one-line reason. */
class GoUsageResult private constructor(
    val usage: GoUsage?,
    val error: String?,
) {
    companion object {
        fun ok(usage: GoUsage): GoUsageResult = GoUsageResult(usage, null)
        fun failed(error: String): GoUsageResult = GoUsageResult(null, error)
    }
}

/** Token totals already stored on this phone, summed over saved replies. */
data class DeviceUsage(
    val turns: Int = 0,
    val prompt: Int = 0,
    val completion: Int = 0,
    val cached: Int = 0,
    val listCost: Double = 0.0,
) {
    val cachePercent: Int get() = cachePercentOf(cached, prompt)
}

/** Derives the quota endpoint from the chat base URL:
 * `…/inference/go/openai/v1` -> `…/inference/go/v1/usage`. */
fun usageUrlFor(baseUrl: String): String {
    var base = baseUrl.trim()
    while (base.endsWith("/")) {
        base = base.dropLast(1)
    }
    val chatSuffix = "/chat/completions"
    if (base.lowercase().endsWith(chatSuffix)) {
        base = base.dropLast(chatSuffix.length)
    }
    val openaiSuffix = "/openai/v1"
    if (base.lowercase().endsWith(openaiSuffix)) {
        base = base.dropLast(openaiSuffix.length)
    }
    return "$base/v1/usage"
}

/** Reopening the screen within this window serves the cached fetch. */
val usageCacheTtl: Duration = Duration.ofSeconds(60)

fun parseInstant(raw: String): Instant? {
    if (raw.isBlank()) return null
    return try {
        Instant.parse(raw)
    } catch (_: DateTimeParseException) {
        try {
            OffsetDateTime.parse(raw, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant()
        } catch (_: Exception) {
            try {
                LocalDateTime.parse(raw, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .atZone(ZoneId.systemDefault()).toInstant()
            } catch (_: Exception) {
                try {
                    LocalDate.parse(raw, DateTimeFormatter.ISO_LOCAL_DATE)
                        .atStartOfDay(ZoneId.systemDefault()).toInstant()
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
}

private val weekdayNames = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
private val monthNames = listOf(
    "Jan", "Feb", "Mar", "Apr", "May", "Jun",
    "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
)

/** `resets in 6h` while the window clears within a day, otherwise the
 * calendar form `resets Mon 07 Dec`. A reset already past reads `resets now`. */
fun resetLabel(resetsAt: Instant, now: Instant): String {
    val remaining = Duration.between(now, resetsAt)
    if (remaining.toMinutes() <= 0) return "resets now"
    if (remaining.toHours() < 24) {
        return if (remaining.toHours() == 0L) {
            "resets in ${remaining.toMinutes()}m"
        } else {
            "resets in ${remaining.toHours()}h"
        }
    }
    val local = resetsAt.atZone(ZoneId.systemDefault())
    val weekday = weekdayNames[local.dayOfWeek.value - 1]
    val month = monthNames[local.monthValue - 1]
    val day = local.dayOfMonth.toString().padStart(2, '0')
    return "resets $weekday $day $month"
}
