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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import io.github.rwpp.coil.AccountAvatar
import io.github.rwpp.game.Player
import io.github.rwpp.game.teamAlias
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.net.account.PublicUser
import io.github.rwpp.theme.LEGACY_PLAYER_BACKGROUND_SLOT
import io.github.rwpp.theme.OfficialShopArt
import io.github.rwpp.theme.PLAYER_CARD_BACKGROUND_SLOT
import io.github.rwpp.theme.PLAYER_SLOT_BACKGROUND_SLOT
import io.github.rwpp.theme.PLAYER_SLOT_FRAME_SLOT
import io.github.rwpp.theme.ArtThemeController
import io.github.rwpp.theme.PersonalizedAppearanceController
import io.github.rwpp.theme.PersonalizedVariantSpec

private val Brass = Color(0xFFEAC58C)
private val Ink = Color(0xFF122329)
private val Silver = Color(0xFFB8C7C8)

private data class CardCosmetic(
    val variant: PersonalizedVariantSpec? = null,
    val packImage: String = "",
    val source: ArtThemeController.LoadedTheme? = null,
)

@Composable
internal fun PlayerCardShowcase(
    player: Player,
    account: PublicUser?,
    avatar: AccountAvatar?,
    online: Boolean?,
    ownCard: Boolean,
    worn: Map<String, String>,
    dismiss: () -> Unit,
) {
    val equippedCover = PersonalizedAppearanceController.variantFor(player, PLAYER_CARD_BACKGROUND_SLOT)
        ?: PersonalizedAppearanceController.variantFor(player, LEGACY_PLAYER_BACKGROUND_SLOT)
    val equippedFrame = PersonalizedAppearanceController.variantFor(player, "room.player.frame")
    val theme = ArtThemeController.activeTheme
    val style = roomThemeSpec().player.card
    val packCover = remember(theme, style.coverImage) {
        roomThemeAsset(style.coverImage)?.let { CardCosmetic(packImage = style.coverImage) }
    }
    val packFrame = remember(theme, style.avatar.frameImage) {
        roomThemeAsset(style.avatar.frameImage)?.let { CardCosmetic(packImage = style.avatar.frameImage) }
    }
    val cover = shopCosmetic(worn, PLAYER_CARD_BACKGROUND_SLOT)
        ?: equippedCover?.let { CardCosmetic(variant = it) }
        ?: packCover ?: CardCosmetic()
    val frame = shopCosmetic(worn, "room.player.frame")
        ?: equippedFrame?.let { CardCosmetic(variant = it) }
        ?: packFrame ?: CardCosmetic()

    BoxWithConstraints(Modifier.fillMaxWidth().background(Ink)) {
        val compact = maxWidth < 420.dp
        val inset = if (compact) 16.dp else 24.dp
        RoomThemeImage(cover.packImage, Modifier.matchParentSize(), scale = ContentScale.FillBounds)
        cover.variant?.let { RoomThemeImage(it.image, Modifier.matchParentSize(), theme = cover.source ?: theme) }
        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
            0f to Ink.copy(alpha = .72f), .58f to Ink.copy(alpha = .52f), 1f to Ink.copy(alpha = .04f),
        )))
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            0f to Color.Black.copy(alpha = .18f), .45f to Color.Transparent, 1f to Ink.copy(alpha = .86f),
        )))
        Column(Modifier.fillMaxWidth().heightIn(min = if (compact) 168.dp else 198.dp),
            verticalArrangement = Arrangement.SpaceBetween) {
            Row(Modifier.fillMaxWidth().padding(start = inset, end = 6.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.size(3.dp, 13.dp).background(Brass))
                val title = if (ownCard) "playerCard.myCard" else "playerCard.title"
                Text(readI18n(title), Modifier.weight(1f).padding(start = 8.dp),
                    color = Color.White, style = MaterialTheme.typography.labelLarge, letterSpacing = 1.sp)
                IconButton(onClick = dismiss) {
                    Box(Modifier.size(30.dp).background(Ink.copy(alpha = .78f), CircleShape),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Close, readI18n("common.close"), Modifier.size(18.dp), tint = Color.White)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = inset, end = inset, top = 8.dp, bottom = inset),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 18.dp)) {
                CardPortrait(player.name, avatar, frame, compact)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    if (player.isRoomHost || online != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (player.isRoomHost) CardBadge(readI18n("playerCard.hostBadge"), Brass)
                            if (online != null) CardBadge(readI18n(if (online) "friends.online" else "friends.offline"),
                                if (online) Color(0xFFAFDFC6) else Silver)
                        }
                    }
                    Text(player.name, color = Color.White, fontWeight = FontWeight.Bold,
                        style = if (compact) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.headlineMedium,
                        fontSize = if (compact) 24.sp else 32.sp, lineHeight = if (compact) 28.sp else 36.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (account != null) {
                        val nickname = account.nickname.takeIf { it.isNotBlank() && it != player.name && it != account.username }
                        Text(listOfNotNull(nickname, "@${account.username}").joinToString("  ·  "),
                            color = Color(0xFFDEE7E6), style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth().background(Ink).padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        CardStat(readI18n("multiplayer.room.colTeam"), player.teamAlias())
        VerticalDivider(Modifier.height(26.dp), color = Silver.copy(alpha = .22f))
        CardStat(readI18n("multiplayer.room.colSpawn"), if (player.isSpectator) "S" else (player.spawnPoint + 1).toString())
        VerticalDivider(Modifier.height(26.dp), color = Silver.copy(alpha = .22f))
        val ping = player.ping.removeSuffix(" (HOST)").trim()
        CardStat(readI18n("multiplayer.room.colPing"), if (ping.toIntOrNull() != null) "$ping ms" else ping)
    }
}

@Composable
private fun CardBadge(label: String, color: Color) {
    Text(label, Modifier.background(Ink.copy(alpha = .90f), RoundedCornerShape(4.dp))
        .border(1.dp, color.copy(alpha = .55f), RoundedCornerShape(4.dp)).padding(horizontal = 7.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelSmall, color = color, fontWeight = FontWeight.Bold)
}

@Composable
private fun RowScope.CardStat(label: String, value: String) {
    Column(Modifier.weight(1f).padding(horizontal = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = Silver, style = MaterialTheme.typography.labelMedium)
        Text(value, color = Color.White, style = MaterialTheme.typography.titleMedium,
            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun CardPortrait(name: String, avatar: AccountAvatar?, frame: CardCosmetic, compact: Boolean) {
    val variant = frame.variant
    val tint = roomThemeColor(variant?.borderColor.orEmpty(), Brass)
    val size = if (compact) 80.dp else 100.dp
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxSize(.87f).background(Ink, CircleShape)
            .roomThemeBorder(variant?.borderWidth ?: if (frame.packImage.isEmpty()) 2 else 0, tint, CircleShape)
            .padding(5.dp).clip(CircleShape).background(Color(0xFF344F54)),
            contentAlignment = Alignment.Center) {
            Text(name.firstOrNull()?.uppercase().orEmpty(), color = Color.White,
                style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            if (avatar != null) {
                key(avatar) { AsyncImage(avatar, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            }
        }
        if (frame.packImage.isEmpty() && (variant == null || variant.borderWidth > 0)) {
            Spacer(Modifier.fillMaxSize(.95f).border(1.dp, tint.copy(alpha = .6f), CircleShape))
        }
        RoomThemeImage(frame.packImage, Modifier.matchParentSize(), scale = ContentScale.Fit)
        if (variant != null) RoomThemeImage(variant.avatarFrameImage, Modifier.matchParentSize(), scale = ContentScale.Fit,
            theme = frame.source ?: ArtThemeController.activeTheme)
    }
}

private fun shopCosmetic(worn: Map<String, String>, slot: String): CardCosmetic? =
    OfficialShopArt.variant(worn, slot)?.let { CardCosmetic(variant = it, source = OfficialShopArt.theme) }

@Composable
internal fun Modifier.shopRowDecoration(
    cover: PersonalizedVariantSpec?, frame: PersonalizedVariantSpec?, shape: androidx.compose.ui.graphics.Shape,
    background: String = "", color: Color = Ink, opacity: Int = 100,
    scale: ContentScale = ContentScale.Crop, borderImage: String = "",
    borderWidth: Int = 1, borderColor: Color = Brass,
    frameTheme: ArtThemeController.LoadedTheme? = OfficialShopArt.theme,
): Modifier {
    val framed = if (frame == null) roomThemeBorder(borderWidth, borderColor, shape)
        else roomSlotBorder(frame.slotBorder, frame.borderWidth, roomThemeColor(frame.borderColor, borderColor),
            shape, frameTheme)
    return framed.roomThemePaint(cover?.image ?: background, color, shape, opacity, scale,
        if (frame == null) borderImage else "",
        if (cover == null) ArtThemeController.activeTheme else OfficialShopArt.theme)
}

@Composable
internal fun OfficialShopPreview(equipped: Map<String,String>, playerName: String, modifier: Modifier = Modifier) {
    val cover = shopCosmetic(equipped, PLAYER_CARD_BACKGROUND_SLOT)
    val frame = shopCosmetic(equipped, "room.player.frame") ?: CardCosmetic()
    val shape = RoundedCornerShape(8.dp)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth().height(106.dp).clip(shape).background(Ink)) {
            cover?.variant?.let { RoomThemeImage(it.image, Modifier.matchParentSize(), theme = cover.source) }
            Row(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Ink.copy(alpha=.74f), Color.Transparent)))
                .padding(horizontal=10.dp), verticalAlignment=Alignment.CenterVertically) {
                CardPortrait(playerName, null, frame, compact = true)
                Text(playerName, Modifier.padding(start=8.dp), color=Color.White, fontWeight=FontWeight.Bold)
            }
        }
        Row(Modifier.fillMaxWidth().height(44.dp).shopRowDecoration(
            OfficialShopArt.variant(equipped, PLAYER_SLOT_BACKGROUND_SLOT),
            OfficialShopArt.variant(equipped, PLAYER_SLOT_FRAME_SLOT), shape).padding(horizontal=14.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Text(playerName, Modifier.weight(1f), color=Color.White)
            Text("1", color=Color.White)
        }
    }
}
