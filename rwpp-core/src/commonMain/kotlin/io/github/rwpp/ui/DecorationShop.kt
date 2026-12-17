/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.rwpp.account.AccountSession
import io.github.rwpp.account.OfficialShopSession
import io.github.rwpp.account.OfficialShopVisibility
import io.github.rwpp.account.PaymentController
import io.github.rwpp.config.resolveOpenPlatformUrl
import io.github.rwpp.i18n.I18nType
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.net.shop.*
import io.github.rwpp.platform.BackHandler
import io.github.rwpp.theme.OfficialShopArt
import io.github.rwpp.widget.UiCircularProgressIndicator
import io.github.rwpp.widget.v2.ExpandedCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val shopSlots = mapOf(
    "room.player.frame" to "avatarFrame",
    "room.player.card.background" to "cardBackground",
    "room.player.slot.background" to "slotBackground",
    "room.player.slot.frame" to "slotFrame",
)

internal fun shopText(key: String, vararg args: String) = readI18n("shop.$key", I18nType.RWPP, *args)

@Composable
internal fun DecorationShopView(onExit: () -> Unit) {
    if (!OfficialShopVisibility.visible) return
    BackHandler(true, onExit)
    ExpandedCard(modifier = Modifier.tacticalSheetContentMotion()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(shopText("title"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            PanelCloseIconButton(onExit)
        }
        HorizontalDivider()
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            ShopBrowser(wardrobeOnly = false)
        }
    }
}

@Composable
internal fun ShopBrowser(wardrobeOnly: Boolean) {
    val platform = resolveOpenPlatformUrl()
    key(platform) { ShopBrowser(wardrobeOnly, platform) }
}

@Composable
private fun ShopBrowser(wardrobeOnly: Boolean, platform: String) {
    val user = AccountSession.user
    val loggedIn = AccountSession.loggedIn
    val wardrobe = OfficialShopSession.wardrobe
    val accountOverlay = UI.showAccountView
    var revision by remember { mutableIntStateOf(0) }
    var catalog by remember { mutableStateOf<ShopCatalog?>(null) }
    var loading by remember { mutableStateOf(true) }
    var artError by remember { mutableStateOf(false) }
    var error by remember(user?.accountId) { mutableStateOf("") }
    var acting by remember(user?.accountId) { mutableStateOf(false) }
    var loginRequested by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var slot by rememberSaveable { mutableStateOf(shopSlots.keys.first()) }
    var selectedBySlot by rememberSaveable(wardrobeOnly, if (wardrobeOnly) user?.accountId else null) {
        mutableStateOf(mapOf<String, String>())
    }

    LaunchedEffect(loggedIn, accountOverlay) {
        if (loginRequested && loggedIn && accountOverlay && launcherPage == LauncherPage.DecorationShop) {
            loginRequested = false
            UI.showAccountView = false
        } else if (!accountOverlay) loginRequested = false
    }
    LaunchedEffect(revision, loggedIn, user?.accountId, accountOverlay) {
        if ((!wardrobeOnly && accountOverlay) || !AccountSession.networkEnabled) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        error = ""
        try {
            catalog = OfficialShopSession.catalog(platform)
            OfficialShopSession.refreshWardrobe(platform)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = shopError(failure)
        } finally { loading = false }
    }
    LaunchedEffect(catalog?.release, revision) {
        artError = false
        val release = catalog?.release ?: return@LaunchedEffect
        try {
            OfficialShopArt.ensureRelease(release, platform)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            artError = true
        }
    }

    val products = catalog?.items.orEmpty().filter { item ->
        item.slot == slot && if (wardrobeOnly) item.id in wardrobe?.owned.orEmpty()
        else item.onSale || item.id in wardrobe?.pendingOrders.orEmpty()
    }
    val worn = wardrobe?.equipped.orEmpty()
    val pickedId = selectedBySlot[slot] ?: worn[slot]
    val selected = products.firstOrNull { it.id == pickedId } ?: products.firstOrNull()
    val owned = selected != null && selected.id in wardrobe?.owned.orEmpty()
    val pending = selected?.let { wardrobe?.pendingOrders?.get(it.id) }
    val equipped = selected != null && selected.id == worn[slot]
    val canBuy = catalog?.purchaseEnabled == true && selected?.onSale == true

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            LazyRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(shopSlots.keys.toList()) { id ->
                    FilterChip(selected = id == slot, onClick = { slot = id },
                        label = { Text(shopText(shopSlots.getValue(id))) })
                }
            }
            IconButton(onClick = { revision++ }, enabled = !loading && !acting) {
                Icon(Icons.Default.Refresh, readI18n("account.refresh"))
            }
        }
        if (error.isNotEmpty()) AccountMessageBanner(error, isError = true)
        if (artError) AccountMessageBanner(shopText("artFailed"), isError = true)
        if (loading && catalog == null) {
            UiCircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
        } else if (products.isEmpty()) {
            Text(shopText(if (wardrobeOnly) "emptyWardrobe" else "emptyCategory"))
        } else {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(products, key = { it.id }) { item ->
                    ShopItemCard(platform, item, selected?.id == item.id,
                        if (item.id == worn[slot]) shopText("equipped")
                        else if (item.id in wardrobe?.owned.orEmpty()) shopText("owned")
                        else shopText("points", item.price.toString()),
                    ) { selectedBySlot = selectedBySlot + (slot to item.id) }
                }
            }
        }
        if (selected != null) {
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(selected.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                val actionLabel = when {
                    equipped -> shopText("unequip")
                    wardrobeOnly -> shopText("equip")
                    owned -> shopText("equipNow")
                    pending != null -> shopText("resume")
                    !canBuy -> shopText("closed")
                    !loggedIn -> shopText("loginToBuy")
                    else -> shopText("buy", selected.price.toString())
                }
                Button(
                    modifier = Modifier.testTag("shop-item-action"),
                    enabled = !acting && !loading && (owned ||
                        !wardrobeOnly && (canBuy || pending != null) && (!loggedIn || wardrobe != null)),
                    onClick = {
                        if (platform != resolveOpenPlatformUrl() || (!wardrobeOnly && !OfficialShopVisibility.visible)) return@Button
                        if (!loggedIn) {
                            loginRequested = true
                            UI.showAccountView = true
                        } else if (!acting) {
                            val session = AccountSession.sessionSnapshotOrNull() ?: return@Button
                            val targetSlot = slot
                            acting = true
                            error = ""
                            scope.launch {
                                try {
                                    if (!AccountSession.isCurrentSession(session) || platform != resolveOpenPlatformUrl()) return@launch
                                    if (owned) {
                                        OfficialShopSession.equip(platform, targetSlot, if (equipped) "" else selected.id)
                                        if (wardrobeOnly) selectedBySlot = selectedBySlot - targetSlot
                                        else selectedBySlot = selectedBySlot + (targetSlot to selected.id)
                                    } else {
                                        val paymentId = pending ?: OfficialShopSession.order(platform, selected.id).paymentId
                                        PaymentController.openShop(paymentId, platform, selected)
                                        UI.showAccountView = true
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (failure: Exception) {
                                    error = shopError(failure)
                                } finally { acting = false }
                            }
                        }
                    },
                ) { Text(actionLabel) }
            }
            if (!wardrobeOnly) {
                val preview = worn + selectedBySlot + (slot to selected.id)
                Text(shopText("preview"), style = MaterialTheme.typography.labelLarge)
                OfficialShopPreview(preview, AccountSession.displayName.ifBlank { readI18n("menu.home.commander") })
            }
        }
    }
}

private fun shopError(failure: Exception): String = shopText(when ((failure as? ShopApiException)?.httpStatus) {
    401, 403 -> "authFailed"
    409 -> "changed"
    429 -> "rateLimited"
    else -> "loadFailed"
})

@Composable
private fun ShopItemCard(platform: String, item: ShopItem, selected: Boolean, status: String, onSelect: () -> Unit) {
    OutlinedCard(onClick = onSelect, modifier = Modifier.width(140.dp).testTag("shop-item-${item.id}"),
        border = BorderStroke(if (selected) 2.dp else 1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) {
        AsyncImage(platform.trimEnd('/') + item.thumbnailPath, null,
            Modifier.fillMaxWidth().height(64.dp).padding(6.dp), contentScale = ContentScale.Fit)
        Column(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 8.dp)) {
            Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            Text(status, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
