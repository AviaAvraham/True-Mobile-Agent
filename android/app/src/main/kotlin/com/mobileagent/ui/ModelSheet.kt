// Kotlin - ui/ModelSheet.kt - model picker, model row, effort popover
// Ported from lib/ui/model_sheet.dart (Phase 7b).
package com.mobileagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.agent.AppState
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.effortLabel
import com.mobileagent.model.orderedEfforts
import com.mobileagent.ui.theme.AppPalette
import kotlinx.coroutines.launch

/** Anchored radio menu for one model's reasoning effort (Dart showEffortMenu).
 * Strongest level first, Default last; picking Default reports null. */
@Composable
fun EffortMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    levels: List<String>,
    current: String?,
    onPick: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier
            .background(AppPalette.panelHi)
            .testTag("effort_menu"),
    ) {
        for (level in orderedEfforts(levels)) {
            EffortMenuItem(
                value = level,
                checked = current == level,
                onPick = onPick,
            )
        }
        EffortMenuItem(
            value = "",
            checked = current.isNullOrEmpty(),
            onPick = onPick,
        )
    }
}

@Composable
private fun EffortMenuItem(
    value: String,
    checked: Boolean,
    onPick: (String?) -> Unit,
) {
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(
                    icon = if (checked) AppIcons.CheckCircle else AppIcons.RadioUnchecked,
                    contentDescription = if (checked) "selected effort" else null,
                    size = 16.dp,
                    tint = if (checked) AppPalette.accent else AppPalette.dim,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = effortLabel(value),
                    style = TextStyle(
                        fontSize = 13.5.sp,
                        color = if (checked) AppPalette.accent else AppPalette.text,
                    ),
                )
            }
        },
        onClick = { onPick(value.ifEmpty { null }) },
        modifier = Modifier.testTag("effort_option_${value.ifEmpty { "default" }}"),
    )
}

/** Model picker sheet bound to AppState (catalog, settings, load/refresh).
 * Pass [onSelect] to pick a model for another purpose (e.g. the Auto-mode
 * classifier) without touching the active chat model or recents. */
@Composable
fun ModelSheet(
    appState: AppState,
    modifier: Modifier = Modifier,
    title: String = "Select model",
    selectedId: String? = null,
    showEffort: Boolean = true,
    onSelect: ((ModelInfo) -> Unit)? = null,
    onDismiss: () -> Unit = {},
) {
    val settings by appState.settings.collectAsState()
    val catalog by appState.catalog.collectAsState()
    val catalogError by appState.catalogError.collectAsState()
    val catalogLoading by appState.catalogLoading.collectAsState()
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var freeOnly by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (appState.catalog.value.isEmpty()) appState.loadCatalog(force = true)
    }

    val all = catalog.filter { it.chat }
    val provider = ProviderPreset.byId(settings.provider)
    val q = query.lowercase()
    val visible = all.filter { model ->
        if (freeOnly && !model.free) return@filter false
        if (q.isEmpty()) return@filter true
        model.id.lowercase().contains(q) || model.label.lowercase().contains(q)
    }
    val seen = HashSet<String>()
    val unique = visible.filter { seen.add(it.id) }
    val freeCount = all.count { it.free }
    val byId = unique.associateBy { it.id }
    val recent = settings.recentModels.mapNotNull { byId[it] }
    val recentIds = recent.map { it.id }.toSet()
    val rest = unique.filter { it.id !in recentIds }
    val selectedModelId = selectedId ?: settings.model

    fun pick(model: ModelInfo) {
        if (onSelect != null) {
            onSelect(model)
            onDismiss()
            return
        }
        val current = appState.settings.value
        val recents = (listOf(model.id) + current.recentModels.filter { it != model.id }).take(6)
        appState.updateSettingsAsync(current.copyWith(model = model.id, recentModels = recents))
        onDismiss()
    }

    fun setEffort(model: ModelInfo, level: String?) {
        appState.updateSettingsAsync(appState.settings.value.withEffort(model.id, level))
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("model_sheet"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 18.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = TextStyle(
                        fontSize = 16.sp,
                        fontWeight = FontWeight.W600,
                        color = AppPalette.text,
                    ),
                    modifier = Modifier.testTag("model_sheet_title"),
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "${unique.size} of ${all.size} · $freeCount free · ${provider.label}",
                    style = AppPalette.mono(size = 10.5f, color = AppPalette.dim),
                    modifier = Modifier.testTag("model_sheet_subtitle"),
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (freeOnly) AppPalette.ok.copy(alpha = 0.2f) else AppPalette.panelHi)
                    .border(1.dp, AppPalette.line, RoundedCornerShape(10.dp))
                    .clickable { freeOnly = !freeOnly }
                    .semantics { role = Role.Button }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .testTag("model_sheet_free_filter"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (freeOnly) "Free ($freeCount)" else "Free",
                    style = TextStyle(
                        fontSize = 11.sp,
                        color = if (freeOnly) AppPalette.ok else AppPalette.text,
                    ),
                )
            }
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            if (all.isEmpty()) {
                val loading = catalogLoading ||
                    (catalog.isEmpty() && catalogError.isEmpty())
                val message = when {
                    catalogError.isNotEmpty() -> catalogError
                    loading -> "Loading models…"
                    else -> "No chat models available."
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (loading) {
                        AppSpinner(
                            modifier = Modifier.testTag("model_sheet_spinner"),
                            size = 18.dp,
                            strokeWidth = 1.5.dp,
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    Text(
                        text = message,
                        textAlign = TextAlign.Center,
                        style = TextStyle(fontSize = 12.5.sp, color = AppPalette.dim),
                        modifier = Modifier.testTag("model_sheet_loading_text"),
                    )
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .clickable { scope.launch { appState.loadCatalog(force = true) } }
                            .semantics { role = Role.Button }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .testTag("model_sheet_reload"),
                    ) {
                        Text(
                            text = "Reload",
                            style = TextStyle(fontSize = 14.sp, color = AppPalette.accent),
                        )
                    }
                }
            } else if (unique.isEmpty()) {
                Text(
                    text = "No models match.",
                    style = TextStyle(color = AppPalette.dim),
                    modifier = Modifier
                        .align(Alignment.Center)
                        .testTag("model_sheet_empty"),
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("model_sheet_list"),
                    contentPadding = PaddingValues(bottom = 12.dp),
                ) {
                    modelSection(
                        sectionKey = "recent",
                        title = "Recent",
                        models = recent,
                        selectedModelId = selectedModelId,
                        showEffort = showEffort,
                        effortFor = { settings.effortFor(it) },
                        providerLabel = provider.label,
                        onPick = { pick(it) },
                        onEffortPick = { model, level -> setEffort(model, level) },
                    )
                    modelSection(
                        sectionKey = "provider",
                        title = provider.label,
                        models = rest,
                        selectedModelId = selectedModelId,
                        showEffort = showEffort,
                        effortFor = { settings.effortFor(it) },
                        providerLabel = provider.label,
                        onPick = { pick(it) },
                        onEffortPick = { model, level -> setEffort(model, level) },
                    )
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(AppPalette.line))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 10.dp)
                .navigationBarsPadding(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                textStyle = TextStyle(fontSize = 13.sp, color = AppPalette.text),
                cursorBrush = SolidColor(AppPalette.accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("model_sheet_search")
                    .semantics { contentDescription = "Search models" },
                decorationBox = { inner ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(AppPalette.field, RoundedCornerShape(10.dp))
                            .border(1.dp, AppPalette.line, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppIcon(
                            icon = AppIcons.Search,
                            contentDescription = null,
                            size = 18.dp,
                            tint = AppPalette.dim,
                        )
                        Spacer(Modifier.width(8.dp))
                        Box(modifier = Modifier.weight(1f)) {
                            if (query.isEmpty()) {
                                Text(
                                    text = "Search models",
                                    style = TextStyle(fontSize = 13.sp, color = AppPalette.dim),
                                )
                            }
                            inner()
                        }
                    }
                },
            )
        }
    }
}

private fun LazyListScope.modelSection(
    sectionKey: String,
    title: String,
    models: List<ModelInfo>,
    selectedModelId: String,
    showEffort: Boolean,
    effortFor: (String) -> String?,
    providerLabel: String,
    onPick: (ModelInfo) -> Unit,
    onEffortPick: (ModelInfo, String?) -> Unit,
) {
    if (models.isEmpty()) return
    item(key = "header_$sectionKey", contentType = "header") {
        Text(
            text = "$title (${models.size})",
            style = AppPalette.mono(
                size = 10.5f,
                color = AppPalette.dim,
                letterSpacing = 0.4f,
            ),
            modifier = Modifier.padding(start = 18.dp, top = 14.dp, end = 18.dp, bottom = 4.dp),
        )
    }
    items(
        items = models,
        key = { "$sectionKey:${it.id}" },
        contentType = { "model" },
    ) { model ->
        ModelRow(
            model = model,
            selected = model.id == selectedModelId,
            effort = if (showEffort) effortFor(model.id) else null,
            provider = providerLabel,
            onTap = { onPick(model) },
            onEffortPick = if (showEffort) {
                { level -> onEffortPick(model, level) }
            } else {
                null
            },
        )
    }
}

/** Bottom-sheet style host for [ModelSheet] (modal overlay in the app). */
@Composable
fun ModelSheetDialog(
    appState: AppState,
    onDismiss: () -> Unit,
    title: String = "Select model",
    selectedId: String? = null,
    showEffort: Boolean = true,
    onSelect: ((ModelInfo) -> Unit)? = null,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.22f)
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable(onClick = onDismiss)
                .testTag("sheet_scrim"),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.78f)
                .background(AppPalette.panel, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, bottom = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(width = 36.dp, height = 4.dp)
                        .background(AppPalette.line, RoundedCornerShape(2.dp)),
                )
            }
            ModelSheet(
                appState = appState,
                title = title,
                selectedId = selectedId,
                showEffort = showEffort,
                onSelect = onSelect,
                onDismiss = onDismiss,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** One row of the picker. Public so the effort rules (trailing text only for
 * effort-capable models, subtitle only on the selected row) are testable. */
@Composable
fun ModelRow(
    model: ModelInfo,
    selected: Boolean,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
    effort: String? = null,
    onEffortPick: ((String?) -> Unit)? = null,
    provider: String = "",
) {
    var menuOpen by remember(model.id) { mutableStateOf(false) }
    val hasEffort = model.efforts.isNotEmpty() && onEffortPick != null
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 1.dp)
            .testTag("model_row_${model.id}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(if (selected) AppPalette.accentSoft else Color.Transparent)
                .clickable(onClick = onTap)
                .semantics { this.selected = selected }
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .background(AppPalette.panelHi, RoundedCornerShape(7.dp))
                    .border(1.dp, AppPalette.line, RoundedCornerShape(7.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (model.label.isEmpty()) "?" else model.label.take(1).uppercase(),
                    style = AppPalette.mono(
                        size = 11f,
                        color = if (selected) AppPalette.accent else AppPalette.dim,
                    ),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = model.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(
                            fontSize = 13.5.sp,
                            color = if (selected) AppPalette.accent else AppPalette.text,
                            fontWeight = if (selected) FontWeight.W600 else FontWeight.W400,
                        ),
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (model.free) Badge("FREE", AppPalette.ok)
                    if (model.training) Badge("TRAINS", AppPalette.danger)
                }
                if (selected) {
                    Text(
                        text = if (model.training) {
                            "$provider · needs \"allow training\" in Console privacy"
                        } else {
                            provider
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = AppPalette.mono(size = 10.5f, color = AppPalette.dim),
                        modifier = Modifier.testTag("model_row_subtitle_${model.id}"),
                    )
                }
            }
            if (hasEffort) {
                val label = effortLabel(effort)
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { menuOpen = true }
                        .semantics {
                            contentDescription = "Effort: $label"
                            role = Role.Button
                        }
                        .padding(horizontal = 4.dp, vertical = 4.dp)
                        .testTag("model_effort_${model.id}"),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = label,
                            style = AppPalette.mono(
                                size = 10.5f,
                                color = if (effort == null) AppPalette.dim else AppPalette.accent,
                            ),
                        )
                        Spacer(Modifier.width(2.dp))
                        AppIcon(
                            icon = AppIcons.ArrowDropDown,
                            contentDescription = null,
                            size = 15.dp,
                            tint = AppPalette.dim,
                        )
                    }
                }
                EffortMenu(
                    expanded = menuOpen,
                    onDismiss = { menuOpen = false },
                    levels = model.efforts,
                    current = effort,
                    onPick = { level ->
                        menuOpen = false
                        onEffortPick?.invoke(level)
                    },
                )
            }
        }
    }
}

@Composable
private fun Badge(text: String, color: Color) {
    Box(
        modifier = Modifier
            .padding(start = 8.dp)
            .background(color.copy(alpha = 0.14f), RoundedCornerShape(5.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    ) {
        Text(
            text = text,
            style = TextStyle(fontSize = 8.5.sp, color = color, fontWeight = FontWeight.W700),
        )
    }
}
