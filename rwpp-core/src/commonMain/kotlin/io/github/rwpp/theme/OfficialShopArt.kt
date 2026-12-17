/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.theme

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.rwpp.account.AccountSession
import io.github.rwpp.app.whileVisible
import io.github.rwpp.appKoin
import io.github.rwpp.config.resolveOpenPlatformUrl
import io.github.rwpp.logger
import io.github.rwpp.net.Net
import io.github.rwpp.net.games.OnlineGameArtBinding
import io.github.rwpp.net.shop.OfficialShopClient
import io.github.rwpp.net.shop.ShopRelease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal object OfficialShopArt {
    const val PACK_ID = "50a9b42f-4ae0-413a-9858-e6d68fcefea7"
    private val lock = Mutex()
    private val refreshInterval = 10.minutes
    private val missingInterval = 1.minutes
    private data class MissingArt(val platform: String, val slot: String, val id: String)
    private val requests = Channel<MissingArt>(Channel.CONFLATED)
    private var lastCheck: TimeMark? = null
    private var lastMissingCheck: TimeMark? = null
    private data class Selection(val platform: String, val pack: ArtThemeController.LoadedTheme?)
    private var selection by mutableStateOf<Selection?>(null)
    val theme: ArtThemeController.LoadedTheme?
        get() = selection?.takeIf { it.platform == resolveOpenPlatformUrl() }?.pack

    fun variant(worn: Map<String, String>, slot: String): PersonalizedVariantSpec? {
        val id = worn[slot] ?: return null
        return theme?.spec?.personalization?.slots?.get(slot)?.variants?.get(id)?.sanitized(slot)
    }

    // 只在收到新的穿戴数据时检查。房间轮询不等待目录请求或美术包下载。
    fun requestMissing(platform: String, equipped: Map<String, String>) {
        if (equipped.isEmpty() || platform != resolveOpenPlatformUrl()) return
        val slots = theme?.spec?.personalization?.slots
        val missing = equipped.entries.firstOrNull { (slot, id) ->
            id.isNotBlank() && slots?.get(slot)?.variants?.containsKey(id) != true
        } ?: return
        requests.trySend(MissingArt(platform, missing.key, missing.value))
    }

    suspend fun observe(http: OkHttpClient, foreground: StateFlow<Boolean>) {
        val platform = resolveOpenPlatformUrl()
        val client = OfficialShopClient(platform, http)
        foreground.whileVisible {
            refresh(platform, client, http, null)
            while (true) {
                val request = withTimeoutOrNull(refreshInterval) { requests.receive() }
                if (request == null || request.platform == platform) refresh(platform, client, http, request)
            }
        }
    }

    private suspend fun refresh(
        platform: String, client: OfficialShopClient, http: OkHttpClient, missing: MissingArt?,
    ) = lock.withLock {
        if (!AccountSession.networkEnabled || platform != resolveOpenPlatformUrl()) return@withLock
        try {
            val root = ArtThemeController.shopCacheRoot
            loadLocal(root, platform)
            if (missing == null) {
                if (lastCheck?.elapsedNow()?.let { it < refreshInterval } == true) return@withLock
            } else {
                if (theme?.spec?.personalization?.slots?.get(missing.slot)?.variants?.containsKey(missing.id) == true ||
                    lastMissingCheck?.elapsedNow()?.let { it < missingInterval } == true) return@withLock
            }
            val release = client.catalog().release
            installIfNewer(release, root, platform, http)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Official shop art update failed: ${e.message}")
        }
        // 失败也限频，取消不计入。首次发现缺图时可跳过常规定时检查间隔。
        lastCheck = TimeSource.Monotonic.markNow()
        if (missing != null) lastMissingCheck = lastCheck
    }

    suspend fun ensureRelease(release: ShopRelease?, platform: String = resolveOpenPlatformUrl()) = lock.withLock {
        if (platform != resolveOpenPlatformUrl()) return@withLock
        val root = ArtThemeController.shopCacheRoot
        loadLocal(root, platform)
        if (release != null) installIfNewer(release, root, platform, appKoin.get<Net>().client)
    }

    private suspend fun loadLocal(root: File, platform: String) {
        if (selection?.platform == platform) return
        val pack = withContext(Dispatchers.IO) { cached(root, platform) }
        if (platform == resolveOpenPlatformUrl()) {
            selection = Selection(platform, pack)
            lastCheck = null
            lastMissingCheck = null
        }
    }

    private suspend fun installIfNewer(release: ShopRelease?, root: File, platform: String, http: OkHttpClient) {
        if (release == null || platform != resolveOpenPlatformUrl() ||
            release.version < (theme?.spec?.theme?.version?.toLongOrNull() ?: 0) ||
            release.catalogHash == theme?.personalizedCatalog?.catalogHash) return
        val context = currentCoroutineContext()
        val pack = withContext(Dispatchers.IO) {
            install(root, platform, http, release) {
                context.ensureActive()
                if (platform != resolveOpenPlatformUrl()) throw CancellationException("Shop platform changed")
            }
        }
        if (platform == resolveOpenPlatformUrl()) selection = Selection(platform, pack)
    }

    private val releaseDir = Regex("[1-9][0-9]{0,18}-[a-f0-9]{64}-[a-f0-9-]{36}")

    private fun platformRoot(root: File, platform: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(platform.trimEnd('/').toByteArray(Charsets.UTF_8))
        return File(root, digest.joinToString("") { "%02x".format(it) })
    }

    private fun releases(dir: File): List<File> = dir.listFiles().orEmpty()
        .filter { releaseDir.matches(it.name) && !Files.isSymbolicLink(it.toPath()) }
        .sortedByDescending { it.name.substringBefore('-').toLongOrNull() ?: 0 }

    private fun validRelease(dir: File): ArtThemeController.LoadedTheme? =
        ArtThemeController.loadTheme(dir)?.takeIf {
            it.id == "rwjs-official" && it.spec.personalization.platformPackId == PACK_ID &&
                it.spec.theme.version == dir.name.substringBefore('-') &&
                it.personalizedCatalog?.catalogHash == dir.name.substringAfter('-').substringBefore('-')
        }

    internal fun cached(root: File, platform: String): ArtThemeController.LoadedTheme? =
        releases(platformRoot(root, platform)).firstNotNullOfOrNull(::validRelease)

    /** A second desktop instance can update this directory while the launcher is starting. */
    private fun <T> withCacheLock(dir: File, block: () -> T): T {
        Files.createDirectories(dir.toPath())
        check(!Files.isSymbolicLink(dir.toPath()))
        return FileChannel.open(File(dir, ".lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use { block() }
        }
    }

    private fun discard(dir: File) {
        if (dir.exists() || Files.isSymbolicLink(dir.toPath())) {
            Files.walk(dir.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    internal fun install(root: File, base: String, http: OkHttpClient, release: ShopRelease,
                        checkCancelled: () -> Unit): ArtThemeController.LoadedTheme {
        require(release.downloadPath == "/api/v1/shop/releases/${release.version}/archive")
        val binding = OnlineGameArtBinding(PACK_ID, release.version.toString(), release.catalogHash,
            base.trimEnd('/') + release.downloadPath, release.sha256)
        val dir = platformRoot(root, base)
        return withCacheLock(dir) {
            checkCancelled()
            val work = File(dir, "pending")
            discard(work)
            val previous = releases(dir).firstNotNullOfOrNull(::validRelease)
            if (previous != null) {
                val version = previous.spec.theme.version.toLong()
                if (version > release.version || version == release.version &&
                    previous.personalizedCatalog?.catalogHash == release.catalogHash) return@withCacheLock previous
            }
            try {
                val unpacked = OnlineGameThemePackage.officialShop(http).install(binding, work, checkCancelled)
                val spec = validateThemeToml(File(unpacked, "theme.toml").readText()).first
                require(spec?.theme?.id == "rwjs-official")
                checkCancelled()
                val target = File(dir, "${release.version}-${release.catalogHash}-${UUID.randomUUID()}")
                Files.move(unpacked.toPath(), target.toPath())
                val active = requireNotNull(validRelease(target))
                // Only delete after the new release validates in its final location. Keep one known-good rollback.
                releases(dir).filter { it != target && it != previous?.dir }.forEach { old ->
                    runCatching { discard(old) }.onFailure { logger.warn("Could not retire cached shop pack: ${it.message}") }
                }
                active
            } finally {
                discard(work)
            }
        }
    }
}
