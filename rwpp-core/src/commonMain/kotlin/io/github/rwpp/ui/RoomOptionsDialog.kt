/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.rwpp.config.ConfigIO
import io.github.rwpp.external.Extension
import io.github.rwpp.game.Game
import io.github.rwpp.game.GameRoom
import io.github.rwpp.game.units.UnitType
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.scripts.Render
import io.github.rwpp.widget.AnimatedAlertDialog
import io.github.rwpp.widget.ExitButton
import io.github.rwpp.widget.UiSwitch
import org.koin.compose.koinInject

private const val UNIT_CAP = "teamUnitCapHostedGame"

// 只在打开弹窗时读引擎。数字保留输入文本，允许清空和输入尚未完成的小数。
internal class RoomOptionsDraft(room: GameRoom, unitCap: Int?, units: List<UnitType>) {
    var noNukes by mutableStateOf(room.noNukes)
    var sharedControl by mutableStateOf(room.sharedControl)
    var spectators by mutableStateOf(room.allowSpectators)
    var teamLock by mutableStateOf(room.teamLock)
    var difficulty by mutableIntStateOf(room.aiDifficulty)
    var fog by mutableStateOf(room.fogMode)
    var startingUnits by mutableIntStateOf(room.startingUnits)
    var credits by mutableIntStateOf(room.startingCredits)
    var team by mutableStateOf(room.teamMode)
    var income by mutableStateOf(room.incomeMultiplier.toString())
    var speed by mutableStateOf(room.gameSpeed.toString())
    var cap by mutableStateOf((unitCap ?: 100).toString())
    var playerLimit by mutableIntStateOf(room.maxPlayerCount)
    var bannedUnits by mutableStateOf(units)

    // 两端在开局时都会用游戏速度的倒数设置引擎步长。
    val speedValid get() = speed.toFloatOrNull()?.let { it.isFinite() && it > 0f } == true
    val valid get() = speedValid && income.toFloatOrNull()?.isFinite() == true && cap.toIntOrNull() != null

    fun commit(game: Game, config: ConfigIO, playerCount: Int) {
        val room = game.gameRoom
        val limit = cap.toInt()
        config.setGameConfig(UNIT_CAP, limit)
        game.setTeamUnitCapHostGame(limit)
        room.applyRoomConfig(
            maxPlayerCount = playerLimit.coerceAtLeast(playerCount),
            sharedControl = sharedControl,
            startingCredits = credits,
            startingUnits = startingUnits,
            fogMode = fog,
            aiDifficulty = difficulty,
            incomeMultiplier = income.toFloat(),
            noNukes = noNukes,
            allowSpectators = spectators,
            teamLock = teamLock,
            teamMode = team,
        )
        room.gameSpeed = speed.toFloat()
    }
}

@Composable
internal fun RoomOptionsDialog(
    visible: Boolean,
    canEdit: Boolean,
    playerCount: Int,
    extensions: List<Extension>,
    onDismiss: () -> Unit,
) {
    // 名单属于本次房间，编辑中的副本只在本次弹窗存在。
    var appliedBans by remember { mutableStateOf(emptyList<UnitType>()) }
    AnimatedAlertDialog(visible, onDismissRequest = onDismiss) { dismiss ->
        val game = koinInject<Game>()
        val config = koinInject<ConfigIO>()
        val draft = remember(canEdit) {
            RoomOptionsDraft(game.gameRoom, if (canEdit) config.getGameConfig<Int?>(UNIT_CAP) else null, appliedBans)
        }
        val startingOptions = remember { game.getStartingUnitOptions() }
        var showBans by remember(canEdit) { mutableStateOf(false) }

        RoomOptionsCard(
            draft, startingOptions, canEdit, playerCount, extensions,
            onBans = { showBans = true },
            onDismiss = dismiss,
            onApply = {
                if (canEdit && game.gameRoom.isHost && draft.valid) {
                    draft.commit(game, config, playerCount)
                    // 非空名单会向全房广播，调整其他参数时不能重复发送。
                    if (appliedBans.toSet() != draft.bannedUnits.toSet()) {
                        appliedBans = draft.bannedUnits
                        game.onBanUnits(appliedBans)
                    }
                }
                dismiss()
            },
        )
        BanUnitViewDialog(showBans, { showBans = false }, draft.bannedUnits) {
            draft.bannedUnits = it
        }
    }
}

@Composable
private fun RoomOptionsCard(
    draft: RoomOptionsDraft,
    startingOptions: List<Pair<Int, String>>,
    canEdit: Boolean,
    playerCount: Int,
    extensions: List<Extension>,
    onBans: () -> Unit,
    onDismiss: () -> Unit,
    onApply: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val base = if (colors.background.luminance() < .5f) lerp(colors.background, Color(0xFF0D1112), .68f)
        else colors.surface
    val shape = RoundedCornerShape(22.dp)
    val scroll = rememberScrollState()
    BoxWithConstraints(
        Modifier.padding(horizontal = 12.dp, vertical = 8.dp).widthIn(max = 920.dp).fillMaxWidth()
            .clip(shape).background(base).border(1.dp, colors.onSurface.copy(.15f), shape)
            .testTag("room-options-dialog"),
    ) {
        val short = maxHeight < 540.dp
        val inset = if (maxWidth < 560.dp || short) 14.dp else 24.dp
        val width = (maxWidth - inset * 2) / LocalDensity.current.fontScale.coerceAtLeast(1f)
        val wide = width >= 684.dp
        val gap = if (short) 12.dp else 20.dp
        Column {
            OptionsHeader(canEdit, short, onDismiss)
            HorizontalDivider(color = colors.onSurface.copy(.09f))
            Column(
                modifier = Modifier.weight(1f, fill = false).fillMaxWidth()
                    .drawWithCache {
                        val ink = colors.onSurface.copy(.3f)
                        val thickness = 3.dp.toPx()
                        onDrawWithContent {
                            drawContent()
                            if (scroll.maxValue in 1 until Int.MAX_VALUE) {
                                val height = size.height * size.height / (size.height + scroll.maxValue)
                                val top = (size.height - height) * scroll.value / scroll.maxValue
                                val x = size.width - 2 * thickness
                                drawLine(ink, Offset(x, top), Offset(x, top + height), thickness, StrokeCap.Round)
                            }
                        }
                    }
                    .verticalScroll(scroll).padding(horizontal = inset, vertical = gap),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                        OptionRules(draft, canEdit, Modifier.weight(.34f), short = short)
                        OptionParameters(draft, startingOptions, canEdit, Modifier.weight(.66f), twoColumns = true, short = short)
                    }
                } else {
                    OptionRules(draft, canEdit, Modifier.fillMaxWidth(), paired = width >= 460.dp)
                    OptionParameters(draft, startingOptions, canEdit, Modifier.fillMaxWidth(), twoColumns = width >= 390.dp, short = short)
                }
                PlayerLimit(draft, playerCount, canEdit, compact = width < 480.dp)
                for (extension in extensions) {
                    if (extension.isEnabled && extension.extraRoomOptions.isNotEmpty()) key(extension.config.id) {
                        Column {
                            OptionsSectionTitle(extension.config.displayName)
                            for (widget in extension.extraRoomOptions) widget.Render()
                        }
                    }
                }
            }
            HorizontalDivider(color = colors.onSurface.copy(.10f))
            OptionsActions(draft, canEdit, width < 400.dp, onBans, onDismiss, onApply,
                Modifier.fillMaxWidth().padding(horizontal = inset, vertical = if (short) 4.dp else 12.dp))
        }
    }
}

// 用主题色绘制等高线，尺寸变化时才重建路径。
@Composable
private fun OptionsHeader(canEdit: Boolean, short: Boolean, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.fillMaxWidth().clipToBounds().drawWithCache {
            val w = size.width
            val h = size.height
            val wash = Brush.horizontalGradient(listOf(colors.primary.copy(.05f), colors.primary.copy(.13f)))
            val contours = Path().apply {
                repeat(32) { i ->
                    val x = w - (i - 4) * 12.dp.toPx()
                    moveTo(x, -h * .1f)
                    cubicTo(x - h * .9f, h * .5f, x + h * .3f, h * .62f, x - h, h * 1.1f)
                }
            }
            val lines = Brush.horizontalGradient(listOf(Color.Transparent, colors.primary.copy(.2f)), w * .55f, w)
            onDrawBehind {
                drawRect(wash)
                drawPath(contours, lines, style = Stroke(1.dp.toPx()))
            }
        }.padding(horizontal = if (short) 12.dp else 20.dp, vertical = if (short) 2.dp else 12.dp),
    ) {
        Row(Modifier.align(Alignment.CenterStart).padding(end = 52.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.size(40.dp).background(colors.primary.copy(.15f), RoundedCornerShape(12.dp))
                .padding(9.dp).drawWithCache {
                    val stroke = 2.dp.toPx()
                    onDrawBehind {
                        repeat(3) { i ->
                            val y = size.height * (i + 1) / 4
                            val center = Offset(size.width * if (i == 1) .66f else .33f, y)
                            drawLine(colors.primary, Offset(0f, y), Offset(size.width, y), stroke, StrokeCap.Round)
                            drawCircle(colors.primary, stroke * 1.65f, center)
                        }
                    }
                })
            Text(
                readI18n(if (canEdit) "multiplayer.room.optionsTitle" else "multiplayer.room.viewOption"),
                modifier = Modifier.padding(start = 14.dp).semantics { heading() },
                color = colors.onSurface, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
            )
        }
        ExitButton(onDismiss)
    }
}

@Composable
internal fun OptionsSectionTitle(title: String) {
    Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.size(3.dp, 15.dp).background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp)))
        Text(
            title, modifier = Modifier.padding(start = 8.dp).semantics { heading() },
            color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun OptionRules(
    draft: RoomOptionsDraft,
    canEdit: Boolean,
    modifier: Modifier,
    paired: Boolean = false,
    short: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        OptionsSectionTitle(readI18n("multiplayer.room.rulesTitle"))
        Column(Modifier.clip(RoundedCornerShape(14.dp)).background(colors.onSurface.copy(.045f))) {
            @Composable
            fun Rule(name: String, checked: Boolean, onChange: (Boolean) -> Unit) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = if (paired || short) 61.dp else 69.dp)
                        .toggleable(checked, enabled = canEdit, role = Role.Switch, onValueChange = onChange)
                        .padding(horizontal = if (short) 10.dp else 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(readI18n("multiplayer.room.$name"), color = colors.onSurface,
                            style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        Text(readI18n("multiplayer.room.${name}Hint"), color = colors.onSurface.copy(.65f),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                    UiSwitch(
                        checked, onCheckedChange = null,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = colors.onPrimary, checkedTrackColor = colors.primary,
                            uncheckedTrackColor = colors.onSurface.copy(.14f), uncheckedBorderColor = Color.Transparent,
                            uncheckedThumbColor = colors.onSurface.copy(.72f),
                        ),
                    )
                }
            }
            @Composable
            fun Divider() = HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = colors.onSurface.copy(.09f))

            @Composable
            fun RulePair(first: @Composable () -> Unit, second: @Composable () -> Unit) {
                if (paired) {
                    Row {
                        Box(Modifier.weight(1f)) { first() }
                        Box(Modifier.weight(1f)) { second() }
                    }
                } else {
                    first()
                    Divider()
                    second()
                }
            }

            RulePair(
                first = { Rule("noNukes", draft.noNukes) { draft.noNukes = it } },
                second = { Rule("sharedControl", draft.sharedControl) { draft.sharedControl = it } },
            )
            Divider()
            RulePair(
                first = { Rule("allowSpectators", draft.spectators) { draft.spectators = it } },
                second = { Rule("teamLock", draft.teamLock) { draft.teamLock = it } },
            )
        }
    }
}

@Composable
private fun OptionsActions(
    draft: RoomOptionsDraft,
    canEdit: Boolean,
    narrow: Boolean,
    onBans: () -> Unit,
    onDismiss: () -> Unit,
    onApply: () -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (canEdit) {
            TextButton(
                onClick = onBans, shape = shape, modifier = Modifier.testTag("room-options-ban")
                    .then(if (narrow) Modifier.weight(1f) else Modifier),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
            ) {
                if (!narrow) {
                    Spacer(Modifier.size(18.dp).drawWithCache {
                        val stroke = 1.8.dp.toPx()
                        onDrawBehind {
                            drawCircle(colors.onSurface.copy(.78f), style = Stroke(stroke), radius = size.width / 2 - stroke / 2)
                            drawLine(colors.onSurface.copy(.78f), center * .33f, center * 1.67f, stroke)
                        }
                    })
                    Spacer(Modifier.width(9.dp))
                }
                Text(readI18n("multiplayer.room.banUnits"), color = colors.onSurface, style = MaterialTheme.typography.bodyLarge)
                if (draft.bannedUnits.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    Text(draft.bannedUnits.size.toString(), color = colors.primary,
                        modifier = Modifier.background(colors.primary.copy(.12f), shape).padding(horizontal = 8.dp, vertical = 2.dp))
                }
            }
            if (!narrow) Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss, shape = shape, modifier = Modifier.testTag("room-options-cancel")) {
                Text(readI18n("common.cancel"), color = colors.onSurface.copy(.8f), style = MaterialTheme.typography.bodyLarge)
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        Button(
            onClick = if (canEdit) onApply else onDismiss,
            enabled = !canEdit || draft.valid,
            shape = shape,
            modifier = Modifier.heightIn(min = 48.dp).widthIn(min = if (narrow) 76.dp else 128.dp)
                .testTag(if (canEdit) "room-options-apply" else "room-options-close"),
            contentPadding = PaddingValues(horizontal = if (narrow) 12.dp else 22.dp, vertical = 10.dp),
        ) {
            if (canEdit && !narrow) {
                Icon(Icons.Filled.Check, null, Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(readI18n(if (canEdit) "multiplayer.room.apply" else "common.close"),
                color = LocalContentColor.current, style = MaterialTheme.typography.bodyLarge)
        }
    }
}
