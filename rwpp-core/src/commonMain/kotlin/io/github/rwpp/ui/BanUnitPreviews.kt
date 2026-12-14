/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import io.github.rwpp.game.units.UnitPreviewProvider
import io.github.rwpp.game.units.UnitType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory

/** 每次打开弹窗单独缓存，避免换模组或美术包后复用同名单位的旧贴图。 */
internal class BanUnitPreviews(private val provider: UnitPreviewProvider) {
    // 已加载但没有有效贴图也缓存，避免反复滚动时一直请求坏图。
    class Result(val image: ImageBitmap?)
    private class Request(val id: String, val unit: UnitType, cached: Result?) {
        var result by mutableStateOf(cached)
    }

    // 192 张 96×96 的 RGBA 缩略图最多约 6.75 MiB。
    private val capacity = 192
    private val cache = LinkedHashMap<String, Result>(capacity, 0.75f, true)
    private val pending = mutableStateListOf<Request>()
    private var timedOut = false
    val loading by derivedStateOf { pending.isNotEmpty() }

    @Composable
    fun preview(id: String, unit: UnitType): Result? {
        val request = remember(this, id) { Request(id, unit, cache[id]) }
        DisposableEffect(request) {
            if (request.result == null) {
                if (timedOut) request.result = Result(null) else pending.add(request)
            }
            onDispose { pending.remove(request) }
        }
        return request.result
    }

    // 只加载网格当前需要的卡片。切换筛选时会自动移除旧请求，最多保留一批在途任务。
    suspend fun load() {
        snapshotFlow { pending.take(8) }.collect { batch ->
            if (batch.isEmpty()) return@collect
            val images = try {
                withTimeoutOrNull(3_000L) { provider.loadUnitPreviews(batch.map { it.unit }, 96) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LoggerFactory.getLogger(BanUnitPreviews::class.java).warn("Unable to load unit previews", e)
                emptyList()
            }
            currentCoroutineContext().ensureActive()
            // 引擎线程无响应时一次性退回分类图标，避免后续每一批都重复等待。
            if (images == null) {
                timedOut = true
                pending.forEach { it.result = Result(null) }
                pending.clear()
                return@collect
            }
            batch.forEachIndexed { index, request ->
                cache[request.id] = Result(images.getOrNull(index))
                if (cache.size > capacity) cache.remove(cache.keys.first())
            }
            // 切换分类又返回时，同一单位可能已换成新的卡片实例。
            pending.removeAll { request ->
                request.result = cache[request.id]
                request.result != null
            }
        }
    }
}
