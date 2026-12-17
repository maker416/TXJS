/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.account

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.rwpp.appKoin
import io.github.rwpp.config.AccountPreferences
import io.github.rwpp.config.resolveAccountAppKey
import io.github.rwpp.config.resolveOpenPlatformUrl
import io.github.rwpp.net.Net
import io.github.rwpp.net.shop.*
import io.github.rwpp.theme.OfficialShopArt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object OfficialShopSession {
    private val wardrobeLock = Mutex()
    private data class SavedWardrobe(val epoch: Long, val platform: String, val value: ShopWardrobe)
    private var saved by mutableStateOf<SavedWardrobe?>(null)

    val wardrobe: ShopWardrobe? get() {
        val snapshot = AccountSession.sessionSnapshotOrNull() ?: return null
        return saved?.takeIf { it.epoch == snapshot.epoch && it.platform == resolveOpenPlatformUrl() }?.value
    }

    private fun client(platform: String) =
        OfficialShopClient(platform, AccountSession.httpOverride ?: appKoin.get<Net>().client)

    suspend fun catalog(platform: String): ShopCatalog {
        ensurePlatform(platform)
        return client(platform).catalog().also { ensurePlatform(platform) }
    }

    private fun ensurePlatform(platform: String) {
        if (platform != resolveOpenPlatformUrl()) throw CancellationException("Shop platform changed")
    }

    private class Identity(val platform: String) {
        val session = AccountSession.sessionSnapshotOrNull() ?: throw ShopApiException(401, "login_required")
        val appKey = resolveAccountAppKey(appKoin.getOrNull<AccountPreferences>()?.appKey.orEmpty())
        fun ensureCurrent() {
            ensurePlatform(platform)
            if (!AccountSession.isCurrentSession(session)) {
                throw CancellationException("Shop account changed")
            }
        }
    }

    suspend fun refreshWardrobe(platform: String = resolveOpenPlatformUrl()) {
        if (!AccountSession.networkEnabled || AccountSession.sessionSnapshotOrNull() == null) return
        updateWardrobe(platform) { client, identity -> client.wardrobe(identity.appKey, identity.session.token) }
    }

    suspend fun equip(platform: String, slot: String, itemId: String) {
        updateWardrobe(platform) { client, identity -> client.equip(identity.appKey, identity.session.token, slot, itemId) }
    }

    // Serialize refreshes and writes so a late GET cannot replace a successful equipment change.
    private suspend fun updateWardrobe(platform: String, fetch: suspend (OfficialShopClient, Identity) -> ShopWardrobe) {
        val identity = Identity(platform)
        wardrobeLock.withLock {
            identity.ensureCurrent()
            val result = fetch(client(identity.platform), identity)
            identity.ensureCurrent()
            saved = SavedWardrobe(identity.session.epoch, identity.platform, result)
            OfficialShopArt.requestMissing(identity.platform, result.equipped)
        }
    }

    suspend fun order(platform: String, itemId: String): ShopOrder {
        val identity = Identity(platform)
        identity.ensureCurrent()
        val order = client(identity.platform).order(identity.appKey, identity.session.token, itemId)
        identity.ensureCurrent()
        return order
    }
}
