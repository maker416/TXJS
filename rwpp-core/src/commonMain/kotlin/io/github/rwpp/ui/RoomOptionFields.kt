/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.rwpp.game.base.Difficulty
import io.github.rwpp.game.map.FogMode
import io.github.rwpp.game.team.TeamMode
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.widget.LocalDialogInteractive
import kotlin.math.roundToInt

private val speedPresets = (1..10).map { "$it.0" }
private val capPresets = listOf("100", "250", "500", "1000", "2000", "5000", "10000")
private val incomePresets = listOf("1.0", "1.5", "2.0", "2.5", "3.0", "10.0")

@Composable
internal fun OptionParameters(
    draft: RoomOptionsDraft,
    startingOptions: List<Pair<Int, String>>,
    canEdit: Boolean,
    modifier: Modifier,
    twoColumns: Boolean,
    short: Boolean,
) {
    val teams = remember { listOf(null) + TeamMode.modes }
    val credits = remember {
        listOf(readI18n("multiplayer.room.startingCreditsDefault"),
            "$0", "$1000", "$2000", "$5000", "$10000", "$50000", "$100000", "$200000")
    }
    val gap = if (short) 8.dp else 10.dp
    @Composable
    fun FieldRow(first: @Composable () -> Unit, second: (@Composable () -> Unit)? = null) {
        if (twoColumns && second != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                val field = Modifier.weight(1f).heightIn(min = if (short) 56.dp else 62.dp)
                Box(field, propagateMinConstraints = true) { first() }
                Box(field, propagateMinConstraints = true) { second() }
            }
        } else {
            first()
            second?.invoke()
        }
    }
    Column(modifier) {
        OptionsSectionTitle(readI18n("multiplayer.room.parametersTitle"))
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            FieldRow(first = {
                Choice(readI18n("common.difficulty"), Difficulty.entries, draft.difficulty + 2, canEdit,
                    ::difficultyDisplayName) { index -> draft.difficulty = index - 2 }
            }, second = {
                Choice(readI18n("common.fog"), FogMode.entries, draft.fog.ordinal, canEdit,
                    ::fogModeDisplayName) { index -> draft.fog = FogMode.entries[index] }
            })
            FieldRow(first = {
                Choice(readI18n("multiplayer.room.setTeam"), teams, teams.indexOf(draft.team), canEdit,
                    { it?.let(::teamModeDisplayName) ?: readI18n("multiplayer.room.keepCurrentTeam") }
                ) { index -> draft.team = teams[index] }
            }, second = {
                NumberOption("gameSpeed", "speed", draft.speed, speedPresets, canEdit,
                    valid = draft.speedValid) { draft.speed = it }
            })
            FieldRow(first = {
                Choice(readI18n("multiplayer.room.startingUnit"), startingOptions,
                    startingOptions.indexOfFirst { it.first == draft.startingUnits }, canEdit,
                    { localizeStartingUnitOption(it.second) }) { index -> draft.startingUnits = startingOptions[index].first }
            }, second = if (canEdit) {
                { NumberOption("teamUnitCapHostedGame", "cap", draft.cap, capPresets, true, integer = true) { draft.cap = it } }
            } else null)
            FieldRow(first = {
                Choice(readI18n("multiplayer.room.startingCredits"), credits, draft.credits, canEdit,
                    { it }) { index -> draft.credits = index }
            }, second = {
                NumberOption("incomeMultiplier", "income", draft.income, incomePresets, canEdit) { draft.income = it }
            })
        }
    }
}

private fun fogModeDisplayName(fogMode: FogMode): String = when (fogMode) {
    FogMode.NoFog -> readI18n("common.fogMode.noFog")
    FogMode.BasicFog -> readI18n("common.fogMode.basicFog")
    FogMode.LOSFog -> readI18n("common.fogMode.losFog")
}

private fun teamModeDisplayName(mode: TeamMode): String = when (mode.name) {
    "2t" -> readI18n("multiplayer.room.teamMode.twoTeams")
    "3t" -> readI18n("multiplayer.room.teamMode.threeTeams")
    "FFA" -> readI18n("multiplayer.room.teamMode.ffa")
    "spectators" -> readI18n("multiplayer.room.teamMode.spectators")
    "random-team" -> readI18n("multiplayer.room.teamMode.randomTeam")
    "all-vs-ai" -> readI18n("multiplayer.room.teamMode.allVsAi")
    "all-vs-2" -> readI18n("multiplayer.room.teamMode.allVs2")
    else -> mode.displayName
}

@Composable
private fun NumberOption(
    key: String,
    tag: String,
    text: String,
    presets: List<String>,
    canEdit: Boolean,
    integer: Boolean = false,
    valid: Boolean = if (integer) text.toIntOrNull() != null else text.toFloatOrNull()?.isFinite() == true,
    onChange: (String) -> Unit,
) {
    Choice(
        readI18n("multiplayer.room.$key"), presets, presets.indexOf(text), canEdit, { it },
        number = text, tag = tag, integer = integer, onEdit = onChange, invalid = canEdit && !valid,
    ) { onChange(presets[it]) }
}

@Composable
private fun <T> Choice(
    label: String,
    items: List<T>,
    selected: Int,
    canEdit: Boolean,
    display: (T) -> String,
    number: String? = null,
    tag: String = "",
    integer: Boolean = false,
    onEdit: (String) -> Unit = {},
    invalid: Boolean = false,
    onSelect: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val focusManager = LocalFocusManager.current
    var expanded by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val interactive = canEdit && items.isNotEmpty() && LocalDialogInteractive.current
    val outline = when {
        invalid -> colors.error
        focused || expanded -> colors.primary
        else -> colors.onSurface.copy(.11f)
    }
    val openMenu = { focusManager.clearFocus(); expanded = true }
    val textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface, fontWeight = FontWeight.SemiBold)
    Box(propagateMinConstraints = true) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(shape).background(colors.onSurface.copy(.05f))
                .border(1.dp, outline, shape)
                .then(if (interactive && number == null) Modifier.clickable(role = Role.DropdownList, onClick = openMenu) else Modifier)
                .padding(start = 14.dp, end = if (interactive) 0.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            @Composable
            fun Label() {
                Text(
                    if (invalid) "$label · " + readI18n("multiplayer.room.invalidNumber") else label,
                    color = if (invalid || focused || expanded) outline else colors.onSurface.copy(.68f),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (number != null && canEdit) {
                BasicTextField(
                    value = number,
                    onValueChange = { raw ->
                        val next = raw.replace(',', '.')
                        if (next.length <= (if (integer) 6 else 5) && next.all { it in '0'..'9' || it == '.' } &&
                            next.count { it == '.' } <= (if (integer) 0 else 1)) onEdit(next)
                    },
                    modifier = Modifier.weight(1f).testTag("room-option-$tag")
                        .semantics { contentDescription = label }.onFocusChanged { focused = it.isFocused },
                    singleLine = true,
                    textStyle = textStyle,
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (integer) KeyboardType.Number else KeyboardType.Decimal,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    decorationBox = { input ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Label()
                            input()
                        }
                    },
                )
            } else {
                Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Label()
                    Text(number ?: if (selected in items.indices) display(items[selected]) else "—", style = textStyle)
                }
            }
            if (canEdit && items.isNotEmpty()) {
                Box(
                    Modifier.size(48.dp).then(if (number != null) Modifier.testTag("room-option-$tag-presets").clickable(
                        enabled = interactive, role = Role.DropdownList, onClick = openMenu,
                    ) else Modifier),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        contentDescription = if (number != null) label else null,
                        tint = if (expanded) colors.primary else colors.onSurface.copy(.64f),
                        modifier = Modifier.size(21.dp),
                    )
                }
            }
        }
        if (expanded && interactive) {
            DropdownMenu(
                expanded = true, onDismissRequest = { expanded = false },
                modifier = Modifier.widthIn(min = 176.dp, max = 360.dp).heightIn(max = 320.dp),
                shape = shape, containerColor = colors.background,
            ) {
                items.forEachIndexed { index, item ->
                    DropdownMenuItem(
                        text = {
                            Text(display(item), color = if (index == selected) colors.primary else colors.onSurface,
                                style = MaterialTheme.typography.bodyLarge)
                        },
                        trailingIcon = if (index == selected) {
                            { Icon(Icons.Filled.Check, null, tint = colors.primary, modifier = Modifier.size(18.dp)) }
                        } else null,
                        onClick = {
                            expanded = false
                            onSelect(index)
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerLimit(draft: RoomOptionsDraft, playerCount: Int, canEdit: Boolean, compact: Boolean) {
    val colors = MaterialTheme.colorScheme
    val label = readI18n("multiplayer.room.maxPlayer")
    val minimum = playerCount.coerceIn(10, 100)
    val count = draft.playerLimit.coerceAtLeast(playerCount)
    val canSlide = canEdit && minimum < 100

    @Composable
    fun Track(modifier: Modifier) {
        Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(minimum.toString(), style = MaterialTheme.typography.bodyMedium, color = colors.onSurface.copy(.65f))
            Slider(
                value = count.toFloat().coerceIn(minimum.toFloat(), 100f),
                valueRange = minimum.toFloat()..100f,
                steps = 99 - minimum,
                onValueChange = { draft.playerLimit = it.roundToInt() },
                modifier = Modifier.weight(1f).semantics { contentDescription = label },
                thumb = { Spacer(Modifier.size(18.dp).background(colors.primary, CircleShape)) },
                track = {
                    Box(Modifier.fillMaxWidth().height(5.dp).clip(CircleShape).background(colors.onSurface.copy(.16f))) {
                        Spacer(Modifier.fillMaxHeight().fillMaxWidth((count - minimum).toFloat().coerceAtLeast(0f) / (100 - minimum))
                            .background(colors.primary))
                    }
                },
            )
            Text("100", style = MaterialTheme.typography.bodyMedium, color = colors.onSurface.copy(.65f))
        }
    }

    Column(Modifier.fillMaxWidth().background(colors.onSurface.copy(.045f), RoundedCornerShape(14.dp))
        .padding(start = 16.dp, end = 10.dp, top = 8.dp, bottom = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall,
                color = colors.onSurface, modifier = if (compact || !canSlide) Modifier.weight(1f) else Modifier)
            if (canSlide && !compact) Track(Modifier.weight(1f).padding(horizontal = 12.dp))
            Row(
                Modifier.clip(RoundedCornerShape(10.dp)).background(colors.onSurface.copy(.06f)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (canEdit) StepButton(increase = false, enabled = count > minimum) { draft.playerLimit = count - 1 }
                Text(count.toString(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    color = colors.primary, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                if (canEdit) StepButton(increase = true, enabled = count < 100) { draft.playerLimit = (count + 1).coerceAtLeast(minimum) }
            }
        }
        if (canSlide && compact) Track(Modifier.fillMaxWidth().padding(end = 6.dp))
    }
}

@Composable
private fun StepButton(increase: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val description = readI18n(if (increase) "multiplayer.room.morePlayers" else "multiplayer.room.fewerPlayers")
    IconButton(
        onClick, enabled = enabled,
        modifier = Modifier.testTag(if (increase) "room-options-increase" else "room-options-decrease")
            .semantics { contentDescription = description },
    ) {
        val color = MaterialTheme.colorScheme.onSurface.copy(if (enabled) .94f else .28f)
        Box(contentAlignment = Alignment.Center) {
            Spacer(Modifier.size(14.dp, 2.dp).background(color, CircleShape))
            if (increase) Spacer(Modifier.size(2.dp, 14.dp).background(color, CircleShape))
        }
    }
}
