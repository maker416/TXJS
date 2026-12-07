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
import io.github.rwpp.app.pollWhileVisible
import io.github.rwpp.config.ConfigIO
import io.github.rwpp.config.resolveOpenPlatformUrl
import io.github.rwpp.io.HashUtils
import io.github.rwpp.net.shop.OfficialShopClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

internal object OfficialShopVisibility {
    private const val CACHE_GROUP = "io.github.rwpp.shopVisibility"
    private data class Setting(val platform: String, val visible: Boolean)
    private var setting by mutableStateOf<Setting?>(null)

    val visible: Boolean
        get() = setting?.takeIf { it.platform == resolveOpenPlatformUrl() }?.visible == true

    internal fun record(platform: String, visible: Boolean) {
        if (platform == resolveOpenPlatformUrl()) setting = Setting(platform, visible)
    }

    suspend fun observe(platform: String, client: OfficialShopClient, config: ConfigIO, foreground: StateFlow<Boolean>) {
        val key = HashUtils.sha256(platform.encodeToByteArray())
        var cached = withContext(Dispatchers.IO) {
            runCatching { config.readSingleConfig(CACHE_GROUP, key)?.toBooleanStrictOrNull() }.getOrNull()
        }
        if (setting?.platform != platform) record(platform, cached == true)
        foreground.pollWhileVisible(60_000L) {
            val current = try {
                client.storefrontVisible()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return@pollWhileVisible
            }
            if (platform != resolveOpenPlatformUrl()) return@pollWhileVisible
            record(platform, current)
            if (current != cached) {
                val saved = withContext(Dispatchers.IO) {
                    runCatching { config.saveSingleConfig(CACHE_GROUP, key, current) }.isSuccess
                }
                if (saved) cached = current
            }
        }
    }
}
