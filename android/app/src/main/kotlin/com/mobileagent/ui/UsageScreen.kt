// Kotlin - ui/UsageScreen.kt - OpenCode Go quota display (port of
// lib/ui/usage_screen.dart): three quota windows, device totals card,
// pull-to-refresh forcing a re-fetch.
package com.mobileagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.llm.GoUsageClient
import com.mobileagent.model.DeviceUsage
import com.mobileagent.model.GoUsage
import com.mobileagent.model.GoUsageResult
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.Settings
import com.mobileagent.model.UsageWindow
import com.mobileagent.model.resetLabel
import com.mobileagent.storage.ThreadStore
import com.mobileagent.storage.storedDeviceUsage
import com.mobileagent.ui.theme.AppPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/** Fill colour of a quota bar and its percent: the accent under 75%,
 * danger from 75% up. */
fun usageFillColor(percent: Int): Color =
    if (percent >= 75) AppPalette.danger else AppPalette.accent

/** Semantics seam so Robolectric tests can read the bar fill colour without
 * pixels (the Dart test read `Text.style.color` and bar `valueColor`). */
val UsageFillColorKey = SemanticsPropertyKey<Color>("UsageFillColor")
var SemanticsPropertyReceiver.usageFill by UsageFillColorKey

/** Test seam for the screen: production leaves it null and the screen calls
 * the cached GoUsageClient path itself. */
typealias UsageFetcher = suspend (settings: Settings, force: Boolean) -> GoUsageResult

/** Test seam for the device card: production leaves it null and the screen
 * sums the stored threads itself. */
typealias DeviceUsageSource = suspend () -> DeviceUsage

/** `HH:mm` in the device's local zone (Dart `_clockLabel`). */
fun clockLabel(time: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
    val local = time.atZone(zone)
    return "${local.hour.toString().padStart(2, '0')}:${local.minute.toString().padStart(2, '0')}"
}

@Composable
fun UsageScreen(
    settings: Settings,
    modifier: Modifier = Modifier,
    fetcher: UsageFetcher? = null,
    deviceUsage: DeviceUsageSource? = null,
    onBack: () -> Unit = {},
    now: () -> Instant = { Instant.now() },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var usage by remember { mutableStateOf<GoUsage?>(null) }
    var device by remember { mutableStateOf<DeviceUsage?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var fetching by remember { mutableStateOf(false) }
    var pulling by remember { mutableStateOf(false) }

    // Only the OpenCode Go provider exposes a quota endpoint; everything else
    // gets the explanation instead of invented zeros.
    val supported = settings.provider == "opencode"

    val defaultClient = remember { if (fetcher == null) GoUsageClient() else null }
    val fetch: suspend (Boolean) -> GoUsageResult = { force ->
        val custom = fetcher
        if (custom != null) {
            custom(settings, force)
        } else {
            withContext(Dispatchers.IO) { defaultClient!!.fetchCached(settings, force) }
        }
    }

    suspend fun refresh(force: Boolean) {
        if (!supported) return
        fetching = true
        try {
            val result = try {
                fetch(force)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                GoUsageResult.failed(e.message ?: "could not read the response")
            }
            val next = result.usage
            if (next != null) {
                usage = next
                error = null
            } else {
                // A failed refresh keeps the last good data visible; the error
                // line below "Updated" says what went wrong.
                error = result.error
            }
        } finally {
            fetching = false
        }
    }

    val defaultDeviceSource: DeviceUsageSource = remember(context) {
        {
            withContext(Dispatchers.IO) {
                storedDeviceUsage(ThreadStore.open(context.filesDir))
            }
        }
    }
    val localDeviceUsage = deviceUsage
    val deviceSource = remember(localDeviceUsage, defaultDeviceSource) {
        localDeviceUsage ?: defaultDeviceSource
    }

    LaunchedEffect(Unit) {
        // Provider-independent: the device card sums what is already on
        // disk, no network.
        launch {
            try {
                device = deviceSource()
            } catch (_: Throwable) {
            }
        }
        if (supported) refresh(false)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(AppPalette.ink)
            .testTag("usage_screen"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(AppPalette.ink)
                .statusBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(start = 4.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconAction(
                    icon = AppIcons.ArrowBack,
                    tooltip = "Back",
                    onClick = onBack,
                    size = 20.dp,
                    padding = 10.dp,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "Usage",
                    style = TextStyle(
                        fontSize = 17.sp,
                        fontWeight = FontWeight.W600,
                        color = AppPalette.text,
                    ),
                )
                Spacer(Modifier.weight(1f))
                IconAction(
                    icon = AppIcons.Refresh,
                    tooltip = "Refresh",
                    onClick = { scope.launch { refresh(true) } },
                    enabled = supported && !fetching,
                    size = 19.dp,
                    padding = 10.dp,
                )
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(AppPalette.line))
        }
        if (supported) {
            QuotaBody(
                usage = usage,
                device = device,
                error = error,
                fetching = fetching,
                pulling = pulling,
                now = now(),
                onRefresh = {
                    if (!pulling && !fetching) {
                        pulling = true
                        scope.launch {
                            try {
                                refresh(true)
                            } finally {
                                pulling = false
                            }
                        }
                    }
                },
            )
        } else {
            UnsupportedBody(settings)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuotaBody(
    usage: GoUsage?,
    device: DeviceUsage?,
    error: String?,
    fetching: Boolean,
    pulling: Boolean,
    now: Instant,
    onRefresh: () -> Unit,
) {
    PullToRefreshBox(
        isRefreshing = pulling,
        onRefresh = onRefresh,
        modifier = Modifier
            .fillMaxSize()
            .testTag("usage_pull_refresh"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 24.dp),
        ) {
            val current = usage
            if (current == null) {
                if (device != null && device.turns > 0) {
                    DeviceCard(device)
                    Spacer(Modifier.height(14.dp))
                }
                if (error == null || fetching) Loading() else Unavailable(error)
            } else {
                if (device != null && device.turns > 0) {
                    DeviceCard(device)
                    Spacer(Modifier.height(14.dp))
                }
                UsageRow(label = "Rolling", window = current.rolling, now = now)
                Spacer(Modifier.height(14.dp))
                UsageRow(label = "Weekly", window = current.weekly, now = now)
                Spacer(Modifier.height(14.dp))
                UsageRow(label = "Monthly", window = current.monthly, now = now)
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Updated ${clockLabel(current.fetchedAt)}",
                    style = AppPalette.mono(size = 11f, color = AppPalette.dim),
                )
                if (error != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Usage unavailable — $error",
                        style = AppPalette.mono(size = 11f, color = AppPalette.danger),
                    )
                }
            }
        }
    }
}

@Composable
private fun Loading() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 96.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(20.dp)) {
            CircularProgressIndicator(
                modifier = Modifier.fillMaxSize().testTag("usage_loading"),
                color = AppPalette.accent,
                strokeWidth = 1.5.dp,
            )
        }
    }
}

@Composable
private fun Unavailable(error: String?) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 96.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        AppIcon(
            icon = AppIcons.CloudOff,
            contentDescription = null,
            size = 28.dp,
            tint = AppPalette.dim,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "Usage unavailable",
            style = TextStyle(
                fontSize = 15.sp,
                fontWeight = FontWeight.W600,
                color = AppPalette.text,
            ),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = error ?: "Pull down to try again.",
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontSize = 12.5.sp,
                color = AppPalette.dim,
                lineHeight = (12.5 * 1.45f).sp,
            ),
        )
    }
}

@Composable
private fun UnsupportedBody(settings: Settings) {
    val preset = ProviderPreset.byId(settings.provider)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            AppIcon(
                icon = AppIcons.DataUsage,
                contentDescription = null,
                size = 28.dp,
                tint = AppPalette.dim,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "${preset.label} has no usage endpoint — only OpenCode Go reports quota.",
                textAlign = TextAlign.Center,
                style = TextStyle(
                    fontSize = 13.5.sp,
                    color = AppPalette.text,
                    lineHeight = (13.5 * 1.45f).sp,
                ),
            )
        }
    }
}

/** This device's own totals, summed from the stored threads — what the
 * prompt cache already saved here, with no network call. */
@Composable
private fun DeviceCard(usage: DeviceUsage) {
    val summary = buildString {
        append("${formatTokens(usage.prompt)} in · ${formatTokens(usage.cached)} cached")
        val percent = usage.cachePercent
        if (percent > 0) append(" ($percent%)")
        append(" · ${formatTokens(usage.completion)} out")
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(AppPalette.panel)
            .border(1.dp, AppPalette.line, RoundedCornerShape(16.dp))
            .padding(14.dp),
    ) {
        Text(
            text = "This device",
            style = TextStyle(
                fontSize = 14.sp,
                fontWeight = FontWeight.W600,
                color = AppPalette.text,
            ),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = summary,
            style = AppPalette.mono(size = 11f, color = AppPalette.dim),
        )
        if (usage.listCost > 0) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "list cost $${String.format(Locale.US, "%.4f", usage.listCost)}",
                style = AppPalette.mono(size = 11f, color = AppPalette.dim),
            )
        }
    }
}

/** One quota window: label, right-aligned percentage, a 6 px rounded track
 * and the reset subtitle. */
@Composable
private fun UsageRow(label: String, window: UsageWindow, now: Instant) {
    val fill = usageFillColor(window.percent)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(AppPalette.panel)
            .border(1.dp, AppPalette.line, RoundedCornerShape(16.dp))
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = TextStyle(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.W600,
                    color = AppPalette.text,
                ),
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = "${window.percent}%",
                modifier = Modifier
                    .testTag("usage_percent_$label")
                    .semantics { usageFill = fill },
                style = TextStyle(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.W600,
                    color = fill,
                ),
            )
        }
        Spacer(Modifier.height(10.dp))
        LinearProgressIndicator(
            progress = { window.percent / 100f },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .testTag("usage_bar_$label")
                .semantics { usageFill = fill },
            color = fill,
            trackColor = AppPalette.panelHi,
            strokeCap = StrokeCap.Round,
        )
        val resets = window.resetsAt
        if (resets != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = resetLabel(resets, now),
                style = AppPalette.mono(size = 11f, color = AppPalette.dim),
            )
        }
    }
}
