/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import io.github.rwpp.account.AccountSession
import io.github.rwpp.account.RoomIdentityController
import io.github.rwpp.coil.AccountAvatar
import io.github.rwpp.config.Settings
import io.github.rwpp.core.ListDetectorPlayers
import io.github.rwpp.core.RoomSnapshotStore
import io.github.rwpp.game.AnonymousPlayerNames
import io.github.rwpp.game.ConnectingPlayer
import io.github.rwpp.game.GameRoom
import io.github.rwpp.game.Player
import io.github.rwpp.theme.ArtThemeController
import io.github.rwpp.theme.OfficialShopArt
import io.github.rwpp.theme.PersonalizedAppearanceController
import io.github.rwpp.theme.RoomPlayerCardContentSpec
import io.github.rwpp.theme.RoomPlayerCardSpec
import io.github.rwpp.theme.RoomPlayerSizingSpec
import org.koin.compose.koinInject

/** Stable text geometry excludes temporary sync status and the dimensions of downloaded images. */
private data class RoomPlayerCardMetrics(
    val baseHeight: Dp,
    val mainRowHeight: Dp,
    val infoRowHeight: Dp,
    val avatarPadding: Dp,
    val avatarLimit: Dp,
    val avatarWidth: Dp,
    val columns: Int,
    val rowSpacing: Dp,
) {
    fun avatarSize(content: RoomPlayerCardContentSpec): Dp {
        val infoHeight = content.rows.fold(0.dp) { total, row ->
            total + row.cells.chunked(columns).fold(0.dp) { height, cells ->
                height + maxOf(infoRowHeight, row.height.dp, cells.maxOfOrNull { it.height }?.dp ?: 0.dp) + rowSpacing
            }
        }
        val contentHeight = if (content.rows.isEmpty()) baseHeight else maxOf(baseHeight, mainRowHeight + infoHeight)
        return minOf(avatarLimit, contentHeight - avatarPadding * 2)
    }
}

@Composable
private fun RoomPlayerCardSpec.metrics(compact: Boolean, minimumHeight: Int = 0): RoomPlayerCardMetrics {
    val settings = koinInject<Settings>()
    val density = LocalDensity.current
    val businessStyle = if (settings.boldText) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodyMedium
    val labelStyle = MaterialTheme.typography.labelMedium
    val businessHeight = with(density) {
        (businessStyle.lineHeight.takeIf { it.isSp }
            ?: businessStyle.fontSize.takeIf { it.isSp }?.times(1.4f) ?: 20.sp).toDp()
    } + 8.dp
    val infoHeight = maxOf(24.dp, with(density) {
        (labelStyle.lineHeight.takeIf { it.isSp }
            ?: labelStyle.fontSize.takeIf { it.isSp }?.times(1.4f) ?: 16.sp).toDp()
    } + 4.dp)
    val personalContent = ArtThemeController.activeTheme?.spec?.personalization?.slots?.keys.orEmpty()
        .any { it == "room.player.badges" || it == "room.player.info" }
    return remember(this, compact, minimumHeight, businessHeight, infoHeight, personalContent) {
        val mainHeight = maxOf(if (compact) 32.dp else 36.dp, businessHeight)
        val baseHeight = maxOf(if (compact) 48.dp else 54.dp, businessHeight, minimumHeight.dp)
        val padding = if (compact) 4.dp else 3.dp
        val limit = minOf(avatar.size, if (compact) 56 else 64).dp
        val geometry = RoomPlayerCardMetrics(baseHeight, mainHeight, infoHeight, padding, limit, 0.dp, columns, rowSpacing.dp)
        val contents = if (enabled) listOf(content) + listOfNotNull(local, host, ai, spectator) + slots.values
            else listOf(RoomPlayerCardContentSpec())
        geometry.copy(avatarWidth = if (avatar.enabled) {
            (if (personalContent) limit else contents.maxOf { geometry.avatarSize(it) }) + padding * 2
        } else 0.dp)
    }
}

/** Header and every player reserve one column, even when static overrides use different row counts. */
@Composable
internal fun RoomPlayerCardSpec.avatarCellWidth(compact: Boolean, minimumHeight: Int = 0): Dp = metrics(compact, minimumHeight).avatarWidth

/** Only the inside of an occupied player row is extended; actions and engine cells keep their owners. */
@Composable
internal fun RowScope.RoomPlayerCardBody(
    card: RoomPlayerCardSpec,
    player: Player,
    room: GameRoom,
    compact: Boolean,
    sizing: RoomPlayerSizingSpec = RoomPlayerSizingSpec(),
    cells: @Composable RowScope.() -> Unit,
) {
    val anonymous = AnonymousPlayerNames.isAnonymous(player)
    val badges = if (anonymous) null else io.github.rwpp.theme.PersonalizedAppearanceController.variantFor(player, "room.player.badges")
    val personalInfo = if (anonymous) null else io.github.rwpp.theme.PersonalizedAppearanceController.variantFor(player, "room.player.info")
    if (!card.enabled && !card.avatar.enabled && badges == null && personalInfo == null) {
        cells()
        return
    }
    val metrics = card.metrics(compact, sizing.minHeight)
    val connecting = player == ConnectingPlayer
    val slot = player.spawnPoint + 1
    val content = if (connecting) RoomPlayerCardContentSpec() else
        card.contentFor(slot, player == room.localPlayer, player.isRoomHost, player.isAI, player.isSpectator)
    val rows = if (connecting) emptyList() else (badges?.content?.rows.orEmpty() +
        (personalInfo?.content?.rows ?: if (card.enabled) content.rows else emptyList())).take(12)
    if (card.avatar.enabled) {
        if (connecting) {
            // A placeholder reserves the column without inventing a player identity.
            Spacer(Modifier.width(metrics.avatarWidth))
        } else {
            val avatar = card.avatar
            val size = metrics.avatarSize(content.copy(rows = rows))
            val shape = RoundedCornerShape(avatar.corner.dp)
            val tint = roomThemeColor(avatar.tint, MaterialTheme.colorScheme.primary)
            Box(
                Modifier.width(metrics.avatarWidth).fillMaxHeight().padding(metrics.avatarPadding),
                contentAlignment = Alignment.Center,
            ) {
                val theme = ArtThemeController.activeTheme
                val file = remember(theme, content.avatarImage) { roomThemeAsset(content.avatarImage) }
                val shopTheme = OfficialShopArt.theme
                val worn = if (anonymous) emptyMap() else PersonalizedAppearanceController.shopOutfit(player, room)
                val shopFrame = OfficialShopArt.variant(worn, "room.player.frame")?.avatarFrameImage.orEmpty()
                val personalFrame = if (anonymous) "" else PersonalizedAppearanceController.variantFor(player, "room.player.frame")?.avatarFrameImage.orEmpty()
                val frame = remember(theme, avatar.frameImage, shopFrame, shopTheme, personalFrame) {
                    roomThemeAsset(shopFrame, shopTheme) ?: roomThemeAsset(personalFrame, theme)
                        ?: roomThemeAsset(avatar.frameImage, theme)
                }
                var loaded by remember(theme, file) { mutableStateOf(false) }
                var frameLoaded by remember(theme, frame) { mutableStateOf(false) }
                val accountAvatar = if (anonymous) null else roomPlayerAccountAvatar(player, room)
                val portraitShape = if (frameLoaded) CircleShape else shape
                Box(
                    Modifier.size(size).testTag("room-player-avatar-$slot"),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.fillMaxSize(if (frameLoaded) .80f else 1f).clip(portraitShape)
                            .background(roomThemeColor(avatar.backgroundColor, MaterialTheme.colorScheme.primary.copy(alpha = .12f)))
                            .roomThemeBorder(if (frameLoaded) 0 else avatar.borderWidth,
                                roomThemeColor(avatar.borderColor, tint.copy(alpha = .6f)), portraitShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (!loaded) {
                            Icon(
                                if (player.isAI) RoomRobotAvatarIcon else Icons.Default.Person,
                                contentDescription = null,
                                modifier = Modifier.size(size * .65f).testTag("room-player-avatar-fallback-$slot"),
                                tint = tint,
                            )
                        }
                        if (file != null) key(theme, file) {
                            AsyncImage(file, null, Modifier.fillMaxSize().testTag("room-player-default-avatar-$slot"), contentScale = ContentScale.Fit,
                                onSuccess = { loaded = true }, onError = { loaded = false })
                        }
                        // Account images always draw over the pack's default, without a theme tint.
                        // Loading, missing or corrupt account images leave the default visible below.
                        if (accountAvatar != null) key(accountAvatar) {
                            AsyncImage(accountAvatar, null,
                                Modifier.fillMaxSize().testTag("room-player-account-avatar-$slot"),
                                contentScale = ContentScale.Crop)
                        }
                    }
                    if (frame != null) key(theme, frame) {
                        AsyncImage(frame, null, Modifier.matchParentSize(), contentScale = ContentScale.Fit,
                            onSuccess = { frameLoaded = true }, onError = { frameLoaded = false })
                    }
                }
            }
        }
    }
    Column(Modifier.weight(1f).heightIn(min = if (card.avatar.enabled) metrics.baseHeight else metrics.mainRowHeight)) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max)
            .heightIn(min = if (rows.isEmpty() && card.avatar.enabled) metrics.baseHeight else metrics.mainRowHeight), content = cells)
        rows.forEachIndexed { rowIndex, row ->
            RoomPlayerInfoLayout(
                row = row,
                columns = card.columns,
                cellSpacing = card.cellSpacing,
                rowSpacing = card.rowSpacing,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = (card.rowSpacing / 2f).dp)
                    .testTag("room-player-info-$slot-$rowIndex"),
            ) {
                row.cells.forEachIndexed { cellIndex, cell ->
                    val shape = RoundedCornerShape(cell.corner.dp)
                    val color = roomThemeColor(cell.contentColor, MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(
                        Modifier
                            .testTag("room-player-info-$slot-$rowIndex-$cellIndex")
                            .clip(shape).background(roomThemeColor(cell.backgroundColor, Color.Transparent))
                            .roomThemeBorder(cell.borderWidth, roomThemeColor(cell.borderColor, color.copy(alpha = .4f)), shape)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val theme = ArtThemeController.activeTheme
                        val icon = remember(theme, cell.iconImage) { roomThemeAsset(cell.iconImage) }
                        if (icon != null) key(theme, icon) {
                            AsyncImage(icon, null, Modifier.size(16.dp), contentScale = ContentScale.Fit)
                        }
                        if (cell.text.isNotEmpty()) Text(
                            cell.text, color = color, style = MaterialTheme.typography.labelMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/** Self identity is local; other players require a unique, verified room membership binding. */
@Composable
private fun roomPlayerAccountAvatar(player: Player, room: GameRoom): AccountAvatar? {
    if (player.isAI || player == ConnectingPlayer || ListDetectorPlayers.isDetector(player.name)) return null
    if (!AccountSession.loggedIn) return null
    if (player == room.localPlayer) {
        val user = AccountSession.user ?: return null
        return if (user.hasAvatar) AccountAvatar(user.id, true, AccountSession.avatarVersion) else null
    }
    val snapshot by RoomSnapshotStore.snapshot.collectAsState()
    val name = player.name.trim()
    if (snapshot.players.count { it.name.trim() == name } != 1 || snapshot.players.none { it === player }) return null
    val user = RoomIdentityController.playerAccountFor(player, room) ?: return null
    return if (user.hasAvatar) AccountAvatar(user.id, true,
        RoomIdentityController.playerAvatarVersionFor(player, room)) else null
}

/** Small native vector avoids a platform emoji font or an extra icon library for the fallback. */
private val RoomRobotAvatarIcon = ImageVector.Builder("RoomRobotAvatar", 24.dp, 24.dp, 24f, 24f).apply {
    path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
        moveTo(11f, 2f); lineTo(13f, 2f); lineTo(13f, 6f); lineTo(11f, 6f); close()
        moveTo(6f, 6f); lineTo(18f, 6f)
        curveTo(19.1f, 6f, 20f, 6.9f, 20f, 8f)
        lineTo(20f, 19f); curveTo(20f, 20.1f, 19.1f, 21f, 18f, 21f)
        lineTo(6f, 21f); curveTo(4.9f, 21f, 4f, 20.1f, 4f, 19f)
        lineTo(4f, 8f); curveTo(4f, 6.9f, 4.9f, 6f, 6f, 6f); close()
        moveTo(1f, 10f); lineTo(3f, 10f); lineTo(3f, 17f); lineTo(1f, 17f); close()
        moveTo(21f, 10f); lineTo(23f, 10f); lineTo(23f, 17f); lineTo(21f, 17f); close()
        moveTo(7f, 10f); lineTo(10f, 10f); lineTo(10f, 14f); lineTo(7f, 14f); close()
        moveTo(14f, 10f); lineTo(17f, 10f); lineTo(17f, 14f); lineTo(14f, 14f); close()
        moveTo(9f, 17f); lineTo(15f, 17f); lineTo(15f, 18f); lineTo(9f, 18f); close()
    }
}.build()
