/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rwpp.game.Game
import io.github.rwpp.game.units.MovementType
import io.github.rwpp.game.units.UnitPreviewProvider
import io.github.rwpp.game.units.UnitType
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.widget.*
import kotlinx.coroutines.delay
import my.nanihadesuka.compose.InternalLazyVerticalGridScrollbar
import my.nanihadesuka.compose.ScrollbarSettings
import org.koin.compose.koinInject

@Composable
fun BanUnitViewDialog(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    lastSelectedUnits: List<UnitType>,
    onSelectedUnits: (List<UnitType>) -> Unit,
) = AnimatedAlertDialog(visible, onDismissRequest) { dismiss ->
    val game = koinInject<Game>()
    val picker = remember(game) { BanUnitPicker(game.getAllUnitTypes(), lastSelectedUnits, game as? UnitPreviewProvider) }
    if (LocalDialogInteractive.current && picker.previews != null) {
        LaunchedEffect(picker) { picker.previews.load() }
    }
    BanUnitPanel(picker, dismiss) {
        onSelectedUnits(picker.selection())
        dismiss()
    }
}

// 引擎返回的是实时列表。每次打开仅取一次显示快照，用两端实际禁用的内部名称匹配上次选择。
private class UnitEntry(val source: UnitType) {
    val id = source.name
    val title = source.displayName.ifBlank { id }
    val type = source.movementType
}

private class BanUnitPicker(units: List<UnitType>, initial: List<UnitType>, provider: UnitPreviewProvider?) {
    val previews = provider?.let(::BanUnitPreviews)
    val entries = units.map(::UnitEntry).distinctBy { it.id }
    val counts = entries.groupingBy { it.type }.eachCount()
    val categories = listOf(null) + counts.keys
    val original = initial.mapTo(mutableSetOf()) { it.name }.intersect(entries.map { it.id }.toSet())
    var selected by mutableStateOf(original)
        private set
    var beforeClear by mutableStateOf<Set<String>?>(null)
        private set
    var query by mutableStateOf("")
    var category by mutableStateOf<MovementType?>(null)
    var selectedOnly by mutableStateOf(false)

    val results by derivedStateOf {
        val keyword = query.trim()
        entries.filter {
            (category == null || category == it.type) &&
                (!selectedOnly || it.id in selected) &&
                (keyword.isEmpty() || it.title.contains(keyword, true) || it.id.contains(keyword, true))
        }
    }
    val checkState by derivedStateOf {
        when (results.count { it.id in selected }) {
            0 -> ToggleableState.Off
            results.size -> ToggleableState.On
            else -> ToggleableState.Indeterminate
        }
    }

    fun toggle(id: String) {
        beforeClear = null
        selected = if (id in selected) selected - id else selected + id
    }

    fun toggleResults() {
        beforeClear = null
        val ids = results.mapTo(mutableSetOf()) { it.id }
        selected = if (checkState == ToggleableState.On) selected - ids else selected + ids
    }

    fun clearOrUndo() {
        val previous = beforeClear
        beforeClear = if (previous == null) selected else null
        selected = previous ?: emptySet()
    }

    fun resetFilters() {
        category = null
        query = ""
        selectedOnly = false
    }

    fun selection() = entries.filter { it.id in selected }.map { it.source }
}

private fun label(key: String) = readI18n("multiplayer.room.unitPicker.$key")

private val accent: Color
    @Composable get() = MaterialTheme.colorScheme.primary.let {
        if (it == defaultRWPPColorScheme.primary) Color(0xFFB5E484) else it
    }

private val ink: Color
    @Composable get() = MaterialTheme.colorScheme.onSurface

private val divider: Color
    @Composable get() = ink.copy(alpha = 0.09f)

// 正常一两帧即可完成的请求无需闪烁加载提示。慢请求共用同一个绘制时钟。
@Composable
private fun showPreviewLoading(previews: BanUnitPreviews?): Boolean {
    if (previews?.loading != true || !LocalDialogInteractive.current) return false
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(140)
        show = true
    }
    return show
}

@Composable
private fun BanUnitPanel(picker: BanUnitPicker, dismiss: () -> Unit, confirm: () -> Unit) {
    val loading = showPreviewLoading(picker.previews)
    val phase = if (loading && uiAnimationsEnabled()) {
        rememberInfiniteTransition(label = "Unit previews").animateFloat(
            0f, 1f, infiniteRepeatable(tween(1450, easing = LinearEasing)), label = "Preview sweep",
        )
    } else null
    BoxWithConstraints {
        val focus = LocalFocusManager.current
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val narrow = maxWidth < 600.dp * scale
        val tight = maxWidth < 340.dp * scale
        val short = maxHeight < 510.dp
        val sidebar = maxWidth >= 760.dp * scale && !short
        val gap = if (short || narrow) 8.dp else 24.dp
        val background = MaterialTheme.colorScheme.background
        val base = if (background.luminance() < 0.5f) lerp(background, Color(0xFF0B121A), 0.74f)
            else lerp(background, Color.White, 0.72f)
        Surface(
            modifier = Modifier.size(
                width = (maxWidth - gap * 2).coerceIn(0.dp, 1060.dp),
                height = (maxHeight - gap * 2).coerceIn(0.dp, 720.dp),
            ).testTag("banUnitPanel"),
            color = base,
            contentColor = ink,
            shape = RoundedCornerShape(if (short || narrow) 16.dp else 24.dp),
            border = BorderStroke(1.dp, ink.copy(alpha = 0.14f)),
        ) {
            Column(Modifier.pointerInput(focus) { detectTapGestures { focus.clearFocus() } }) {
                PickerHeader(picker, narrow, short, tight, loading, dismiss)
                Box(Modifier.fillMaxWidth().height(2.dp)) {
                    if (loading) {
                        val description = label("loading")
                        Box(Modifier.testTag("banPreviewLoading").progressSemantics().semantics {
                            contentDescription = description
                        }) { ReloadTrace(accent, phase) }
                    } else HorizontalDivider(color = divider)
                }
                Row(Modifier.weight(1f)) {
                    if (sidebar) {
                        CategoryRail(picker)
                        VerticalDivider(color = divider)
                    }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        ResultToolbar(picker, sidebar, narrow, short)
                        UnitGrid(picker, short, phase)
                    }
                }
                HorizontalDivider(color = divider)
                PickerFooter(picker, narrow, short, dismiss, confirm)
            }
        }
    }
}

@Composable
private fun PickerHeader(
    picker: BanUnitPicker, narrow: Boolean, short: Boolean, tight: Boolean, loading: Boolean, dismiss: () -> Unit,
) {
    val compact = narrow || short
    val singleRow = narrow && short
    @Composable
    fun CloseButton() = IconButton(dismiss) {
        Icon(Icons.Default.Close, readI18n("common.close"), Modifier.size(21.dp), tint = ink.copy(0.72f))
    }
    Column(Modifier.background(Brush.horizontalGradient(listOf(accent.copy(0.07f), Color.Transparent)))) {
        if (!singleRow) Row(
            Modifier.fillMaxWidth().padding(
                start = if (compact) 14.dp else 24.dp,
                end = if (compact) 4.dp else 12.dp,
                top = if (compact) 6.dp else 20.dp,
                bottom = if (compact) 6.dp else 20.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 14.dp),
        ) {
            if (!tight) Icon(
                BanUnitIcons.Ban, null,
                Modifier.size(if (compact) 34.dp else 46.dp)
                    .background(accent.copy(0.13f), RoundedCornerShape(12.dp))
                    .padding(if (compact) 7.dp else 10.dp),
                tint = accent,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    readI18n("multiplayer.room.banUnits"),
                    style = if (tight) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    fontSize = when {
                        tight -> 16.sp
                        compact -> 19.sp
                        else -> 23.sp
                    },
                    color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                if (!compact) Text(
                    label(if (loading) "loading" else "hint"),
                    style = MaterialTheme.typography.bodyMedium, color = if (loading) accent else ink.copy(0.68f),
                )
            }
            if (narrow) SelectedFilter(picker) else UnitSearch(picker, Modifier.fillMaxWidth(0.36f))
            CloseButton()
        }
        // 软键盘缩短窗口时仍使用同一个输入框，保持输入焦点和选区。
        if (narrow) Row(
            Modifier.fillMaxWidth().padding(
                start = 12.dp, end = if (singleRow) 4.dp else 12.dp,
                top = if (singleRow) 6.dp else 0.dp, bottom = 8.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UnitSearch(picker, Modifier.weight(1f))
            if (singleRow) {
                SelectedFilter(picker)
                CloseButton()
            }
        }
    }
}

@Composable
private fun UnitSearch(picker: BanUnitPicker, modifier: Modifier) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val focus = LocalFocusManager.current
    val shape = RoundedCornerShape(12.dp)
    BasicTextField(
        value = picker.query,
        onValueChange = { picker.query = it },
        modifier = modifier.testTag("banUnitSearch")
            .background(Color.Black.copy(alpha = 0.16f), shape)
            .border(1.dp, if (focused) accent else ink.copy(0.16f), shape),
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = ink, fontSize = 14.sp),
        interactionSource = interaction,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        cursorBrush = SolidColor(accent),
        decorationBox = { field ->
            Row(
                Modifier.heightIn(min = 46.dp).padding(start = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Search, null, Modifier.size(20.dp), tint = if (focused) accent else ink.copy(0.65f))
                Box(Modifier.weight(1f).padding(horizontal = 9.dp)) {
                    if (picker.query.isEmpty()) Text(
                        label("search"), color = ink.copy(0.60f), style = MaterialTheme.typography.bodyMedium,
                        fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    field()
                }
                if (picker.query.isNotEmpty()) {
                    IconButton({ picker.query = "" }, Modifier.size(44.dp)) {
                        Icon(Icons.Default.Close, label("clearSearch"), Modifier.size(18.dp), tint = ink.copy(0.8f))
                    }
                }
            }
        },
    )
}

@Composable
private fun CategoryRail(picker: BanUnitPicker) {
    Column(
        Modifier.width(204.dp).fillMaxHeight().background(ink.copy(0.018f))
            .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            label("categories"), Modifier.padding(start = 12.dp, top = 5.dp, bottom = 11.dp),
            style = MaterialTheme.typography.labelMedium, color = ink.copy(0.60f),
        )
        picker.categories.forEach { type ->
            val active = type == picker.category
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(11.dp))
                    .background(if (active) accent.copy(0.13f) else Color.Transparent)
                    .testTag("banCategory-${type?.name ?: "all"}")
                    .selectable(active, role = Role.Tab) { picker.category = type }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                CategoryIcon(type, if (active) accent else ink.copy(0.68f))
                Text(
                    label(type?.name ?: "all"), modifier = Modifier.weight(1f),
                    color = if (active) accent else ink.copy(0.88f),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                )
                Text(
                    (picker.counts[type] ?: picker.entries.size).toString(),
                    color = if (active) accent else ink.copy(0.58f),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@Composable
private fun CategoryIcon(type: MovementType?, tint: Color) {
    Icon(type?.let(BanUnitIcons::movement) ?: BanUnitIcons.All, null, Modifier.size(20.dp), tint)
}

@Composable
private fun ResultToolbar(picker: BanUnitPicker, sidebar: Boolean, narrow: Boolean, short: Boolean) {
    Row(
        Modifier.fillMaxWidth().padding(
            horizontal = if (sidebar) 22.dp else 12.dp, vertical = if (short) 0.dp else 7.dp,
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            var expanded by remember { mutableStateOf(false) }
            val selector = if (sidebar) Modifier else Modifier.clip(RoundedCornerShape(8.dp))
                .testTag("banCategoryMenu").clickable { expanded = true }.padding(horizontal = 4.dp)
            Row(selector.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    label(picker.category?.name ?: "all"),
                    Modifier.weight(1f, fill = false), color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = if (narrow) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    picker.results.size.toString(),
                    Modifier.padding(start = 8.dp).background(ink.copy(0.08f), RoundedCornerShape(7.dp))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelMedium, color = ink.copy(0.78f),
                )
                if (!sidebar) Icon(Icons.Default.KeyboardArrowDown, null, tint = ink.copy(0.75f))
            }
            if (!sidebar) DropdownMenu(expanded, { expanded = false }) {
                picker.categories.forEach { type ->
                    DropdownMenuItem(
                        modifier = Modifier.testTag("banCategory-${type?.name ?: "all"}"),
                        text = { Text(label(type?.name ?: "all")) },
                        leadingIcon = { CategoryIcon(type, if (type == picker.category) accent else ink) },
                        trailingIcon = { Text((picker.counts[type] ?: picker.entries.size).toString()) },
                        onClick = {
                            picker.category = type
                            expanded = false
                        },
                    )
                }
            }
        }
        if (!narrow) {
            SelectedFilter(picker)
            VerticalDivider(Modifier.padding(horizontal = 14.dp).height(18.dp), color = ink.copy(0.16f))
        }
        val all = picker.checkState
        val enabled = picker.results.isNotEmpty()
        val action = when {
            all == ToggleableState.On -> "deselect"
            picker.query.isNotBlank() -> "selectMatches"
            else -> "selectAll"
        }
        Row(
            Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).testTag("banSelectResults")
                .triStateToggleable(all, enabled = enabled, role = Role.Checkbox, onClick = picker::toggleResults)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                label(action), color = ink.copy(if (enabled) 0.86f else 0.38f),
                style = if (narrow) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.labelLarge,
            )
            SelectionMark(all, enabled)
        }
    }
}

@Composable
private fun SelectedFilter(picker: BanUnitPicker) {
    val active = picker.selectedOnly
    Row(
        Modifier.heightIn(min = 46.dp).clip(RoundedCornerShape(10.dp))
            .toggleable(active, role = Role.Switch) { picker.selectedOnly = it }
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label("selectedOnly"), color = if (active) accent else ink.copy(0.85f), style = MaterialTheme.typography.bodyMedium)
        Box(
            Modifier.size(32.dp, 18.dp).background(if (active) accent else ink.copy(0.23f), RoundedCornerShape(10.dp))
                .padding(3.dp),
            contentAlignment = if (active) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(Modifier.size(12.dp).background(if (active) MaterialTheme.colorScheme.onPrimary else ink, RoundedCornerShape(6.dp)))
        }
    }
}

@Composable
private fun SelectionMark(state: ToggleableState, enabled: Boolean = true) {
    val shape = RoundedCornerShape(6.dp)
    val onAccent = MaterialTheme.colorScheme.onPrimary
    Box(
        Modifier.size(20.dp).then(
            if (state == ToggleableState.Off) Modifier.border(1.5.dp, ink.copy(if (enabled) 0.40f else 0.18f), shape)
            else Modifier.background(accent, shape),
        ),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            ToggleableState.On -> Icon(Icons.Default.Check, null, Modifier.size(16.dp), onAccent)
            ToggleableState.Indeterminate -> Box(Modifier.size(10.dp, 2.dp).background(onAccent))
            ToggleableState.Off -> Unit
        }
    }
}

@Composable
private fun UnitGrid(picker: BanUnitPicker, short: Boolean, phase: State<Float>?) {
    val results = picker.results
    val grid = rememberLazyGridState()
    LaunchedEffect(picker.category, picker.query, picker.selectedOnly) { grid.scrollToItem(0) }
    if (results.isEmpty()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
        ) {
            val reason = when {
                picker.entries.isEmpty() -> "empty"
                picker.selectedOnly && picker.selected.isEmpty() -> "noSelection"
                else -> "noMatches"
            }
            if (!short) Icon(
                Icons.Default.Search, null, Modifier.padding(bottom = 12.dp).size(32.dp), tint = ink.copy(0.45f),
            )
            Text(label(reason), color = ink.copy(0.76f), style = MaterialTheme.typography.bodyLarge)
            if (picker.entries.isNotEmpty()) TextButton(picker::resetFilters) {
                Text(label("reset"), color = accent)
            }
        }
        return
    }
    // 切换分类时整个网格共用一次过渡，滚动和关键字变化不会让每个单元格重播。
    val motion = key(picker.category) { unitGroupMotion() }
    val inset = if (short) 12.dp else 20.dp
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(209.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)),
            modifier = Modifier.fillMaxSize().then(motion).testTag("banUnitGrid"),
            state = grid,
            contentPadding = PaddingValues(start = inset, end = inset, bottom = inset),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(if (short) 8.dp else 10.dp),
        ) {
            items(results, key = { it.id }) { entry ->
                UnitCard(entry, entry.id in picker.selected, short, picker.previews, phase) { picker.toggle(entry.id) }
            }
        }
        if (grid.canScrollForward || grid.canScrollBackward) {
            InternalLazyVerticalGridScrollbar(
                state = grid,
                settings = ScrollbarSettings(
                    alwaysShowScrollbar = true, thumbThickness = 4.dp, scrollbarPadding = 4.dp,
                    thumbUnselectedColor = ink.copy(0.25f), thumbSelectedColor = accent,
                    durationAnimationMillis = if (uiAnimationsEnabled()) 180 else 0,
                ),
            )
        }
    }
}

@Composable
private fun unitGroupMotion(): Modifier {
    val animated = uiAnimationsEnabled()
    var finished by remember { mutableStateOf(!animated) }
    if (finished) return Modifier
    val progress = remember { Animatable(0f) }
    LaunchedEffect(animated) {
        if (animated) progress.animateTo(1f, tween(ANIMATION_TIME.toInt()))
        finished = true
    }
    if (!animated) return Modifier
    return Modifier.graphicsLayer {
        val fraction = progress.value
        alpha = fraction
        scaleX = 0.96f + 0.04f * fraction
        scaleY = scaleX
    }
}

@Composable
private fun UnitCard(
    entry: UnitEntry, checked: Boolean, short: Boolean, previews: BanUnitPreviews?, phase: State<Float>?,
    onToggle: () -> Unit,
) {
    val shape = RoundedCornerShape(13.dp)
    Row(
        Modifier.fillMaxWidth().heightIn(min = if (short) 62.dp else 74.dp)
            .clip(shape).background(if (checked) accent.copy(0.115f) else ink.copy(0.052f))
            .border(1.dp, if (checked) accent.copy(0.8f) else ink.copy(0.08f), shape)
            .testTag("banUnit-${entry.id}")
            .toggleable(checked, role = Role.Checkbox) { onToggle() }
            .padding(start = 10.dp, end = 13.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        UnitThumbnail(entry, short, previews, phase)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                entry.title, style = MaterialTheme.typography.bodyLarge, color = if (checked) accent else ink,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (entry.title != entry.id) Text(
                entry.id, color = ink.copy(0.60f), style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        SelectionMark(if (checked) ToggleableState.On else ToggleableState.Off)
    }
}

@Composable
private fun UnitThumbnail(entry: UnitEntry, short: Boolean, previews: BanUnitPreviews?, phase: State<Float>?) {
    val result = previews?.preview(entry.id, entry.source)
    val tint = when (entry.type) {
        MovementType.NONE, MovementType.BUILDING -> Color(0xFFB3BCCA)
        MovementType.LAND -> Color(0xFFEDC487)
        MovementType.AIR -> Color(0xFF92CFFF)
        MovementType.WATER -> Color(0xFF74D8DA)
        MovementType.HOVER -> Color(0xFFC6ACFA)
        MovementType.OVER_CLIFF, MovementType.OVER_CLIFF_WATER -> Color(0xFFECA997)
    }
    val color = if (ink.luminance() > 0.5f) tint else lerp(tint, ink, 0.62f)
    val shape = RoundedCornerShape(11.dp)
    Box(
        Modifier.size(if (short) 42.dp else 50.dp).clip(shape)
            .background(Brush.radialGradient(listOf(color.copy(0.22f), ink.copy(0.09f))))
            .border(1.dp, ink.copy(0.06f), shape),
        contentAlignment = Alignment.Center,
    ) {
        when {
            result?.image != null -> Image(
                bitmap = result.image, contentDescription = label(entry.type.name),
                modifier = Modifier.fillMaxSize().padding(3.dp).testTag("banPreview-${entry.id}"),
                filterQuality = FilterQuality.Low,
            )
            previews != null && result == null -> Box(Modifier.fillMaxSize().drawWithCache {
                val clear = color.copy(0f)
                val sheen = Brush.horizontalGradient(
                    listOf(clear, color.copy(0.19f), clear), endX = size.width,
                )
                onDrawBehind {
                    if (phase != null) translate(left = (phase.value * 2f - 1f) * size.width) {
                        drawRect(sheen)
                    }
                    for (i in -1..1) drawCircle(color.copy(0.46f), 1.5.dp.toPx(), center + Offset(i * 6.dp.toPx(), 0f))
                }
            })
            else -> Icon(BanUnitIcons.movement(entry.type), label(entry.type.name), Modifier.size(22.dp), color)
        }
    }
}

@Composable
private fun PickerFooter(picker: BanUnitPicker, narrow: Boolean, short: Boolean, dismiss: () -> Unit, confirm: () -> Unit) {
    val compact = narrow || short
    Row(
        Modifier.fillMaxWidth().background(ink.copy(0.023f))
            .padding(horizontal = if (compact) 12.dp else 24.dp, vertical = if (compact) 6.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 12.dp),
    ) {
        Row(
            Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 12.dp),
        ) {
            Text(
                readI18n("multiplayer.room.unitPicker.selected", arg = arrayOf(picker.selected.size.toString())),
                color = if (picker.selected.isEmpty()) ink.copy(0.68f) else accent,
                style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f, fill = false),
            )
            TextButton(
                onClick = picker::clearOrUndo, enabled = picker.selected.isNotEmpty() || picker.beforeClear != null,
                contentPadding = PaddingValues(horizontal = 6.dp),
            ) {
                Text(label(if (picker.beforeClear != null) "undo" else "clear"), color = LocalContentColor.current)
            }
        }
        if (!narrow) OutlinedButton(
            dismiss, shape = RoundedCornerShape(11.dp), border = BorderStroke(1.dp, ink.copy(0.18f)),
            modifier = Modifier.heightIn(min = 44.dp),
        ) {
            Text(readI18n("common.cancel"), color = ink)
        }
        Button(
            confirm, modifier = Modifier.heightIn(min = 44.dp).testTag("room-ban-confirm"),
            enabled = picker.selected != picker.original,
            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = MaterialTheme.colorScheme.onPrimary),
            shape = RoundedCornerShape(11.dp),
            contentPadding = PaddingValues(horizontal = if (compact) 16.dp else 26.dp),
        ) {
            if (!narrow) {
                Icon(Icons.Default.Check, null, Modifier.size(18.dp))
                Spacer(Modifier.width(7.dp))
            }
            Text(readI18n("common.done"), fontWeight = FontWeight.SemiBold, color = LocalContentColor.current)
        }
    }
}
