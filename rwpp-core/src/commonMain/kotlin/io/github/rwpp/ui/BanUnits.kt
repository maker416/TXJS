/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.rwpp.LocalWindowManager
import io.github.rwpp.game.Game
import io.github.rwpp.game.units.MovementType
import io.github.rwpp.game.units.UnitType
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.widget.*
import org.koin.compose.koinInject

@Composable
fun BanUnitViewDialog(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    lastSelectedUnits: List<UnitType>,
    onSelectedUnits: (List<UnitType>) -> Unit
) {

    val game = koinInject<Game>()

    AnimatedAlertDialog(
        visible = visible, onDismissRequest = onDismissRequest
    ) { d ->
        val selectedUnits = remember(lastSelectedUnits) { SnapshotStateList<UnitType>().apply { addAll(lastSelectedUnits) } }
        BorderCard(
            modifier = Modifier
                .padding(10.dp)
                .autoClearFocus()
        ) {
            var filter by remember { mutableStateOf("") }

            val allUnits = remember(filter) { game.getAllUnitTypes().filter { filter.isBlank() || it.displayName.contains(filter, ignoreCase = true) } }

            val current = LocalWindowManager.current

            val movementTypeToUnits = remember(allUnits) {
                buildMap<MovementType, MutableList<UnitType>> {
                    allUnits.forEach { u ->
                        getOrPut(u.movementType) { mutableListOf() }.add(u)
                    }
                }
            }

            val expanded = remember { mutableStateSetOf<MovementType>() }
            // 按展开的分组共享进度。滚动复用列表项时不重播，也不让每行订阅 layoutInfo。
            val groupMotion = expanded.associateWith { type -> key(type) { unitGroupMotion() } }

            if (current != WindowManager.Small) {
                //Fix the filter field
                FilterField(filter) { filter = it }
            }

            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f).padding(5.dp)) {

                if (current == WindowManager.Small) {
                    //When it is small, let the field can be scrolled
                    item { FilterField(filter) { filter = it } }
                }

                movementTypeToUnits.forEach { (t, units) ->
                    val motion = groupMotion[t]
                    item(key = t.name) {
                        val checked = remember(units, selectedUnits.size) { selectedUnits.containsAll(units) }
                        BanUnitHeader("$t: ${units.size}", motion != null, checked,
                            { if (!checked) selectedUnits.addAll(units.filterNot { it in selectedUnits }) else selectedUnits.removeAll(units) }
                        ) {
                            if (!expanded.add(t)) expanded.remove(t)
                        }
                    }

                    if (motion != null) {
                        items(units.size) { index ->
                            val unit = units[index]
                            val checked = remember(lastSelectedUnits, unit, selectedUnits.size) { selectedUnits.contains(unit) }
                            BanUnitItem(checked, unit, motion) { c ->
                                if (c) {
                                    selectedUnits.add(unit)
                                } else {
                                    selectedUnits.remove(unit)
                                }
                            }
                        }
                    }
                }
            }

            LargeDividingLine { 0.dp }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                RWTextButton(readI18n("multiplayer.room.clearBans"), Modifier.padding(5.dp)) {
                    onSelectedUnits(listOf())
                    d()
                }

                RWTextButton(readI18n("common.done"), Modifier.padding(5.dp).testTag("room-ban-confirm")) {
                    onSelectedUnits(selectedUnits.toList())
                    d()
                }
            }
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
private fun BanUnitItem(
    checked: Boolean,
    unit: UnitType,
    modifier: Modifier,
    onChanged: (checked: Boolean) -> Unit
) {
    BorderCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(10.dp)
            .sizeIn(maxHeight = 200.dp, maxWidth = 200.dp),
        backgroundColor = MaterialTheme.colorScheme.surfaceContainer.copy(.7f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Start
        ) {
            RWCheckbox(checked, modifier = Modifier.padding(5.dp), onCheckedChange = {
                onChanged(it)
            })

            Column {
                Text(
                    unit.displayName,
                    modifier = Modifier.padding(5.dp),
                    style = MaterialTheme.typography.bodyLarge
                )

                Text(
                    unit.name,
                    modifier = Modifier.padding(5.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}

@Composable
private fun BanUnitHeader(
    text: String,
    isExpanded: Boolean,
    checked: Boolean,
    onChecked: () -> Unit,
    onHeaderClicked: () -> Unit
) {
    Row(modifier = Modifier
        .clickable { onHeaderClicked() }
        .background(MaterialTheme.colorScheme.surface)
        .padding(vertical = 8.dp, horizontal = 16.dp)) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1.0f)
        )

        RWCheckbox(checked, modifier = Modifier.padding(5.dp), onCheckedChange = {
            onChecked()
        })

        val icon = if(isExpanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown
        Icon(icon, "", tint = MaterialTheme.colorScheme.surfaceTint)
    }

    HorizontalDivider(modifier = Modifier.fillMaxWidth(), 2.dp)
}

@Composable
private fun FilterField(filter: String, onFilterChange: (String) -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        RWSingleOutlinedTextField(
            readI18n("multiplayer.room.findUnit"),
            filter,
            modifier = Modifier.fillMaxWidth(.5f).padding(5.dp),
            leadingIcon = { Icon(Icons.Default.Search, null) }
        ) {
            onFilterChange(it)
        }
    }
}
