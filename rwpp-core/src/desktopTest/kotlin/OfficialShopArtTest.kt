/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.theme

import io.github.rwpp.account.AccountSession
import io.github.rwpp.net.shop.OfficialShopClient
import io.github.rwpp.logger
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfficialShopArtTest {
    @Test
    fun missingEquipmentFetchesNewArtOnlyInForegroundAndCoalescesRoomUpdates() = runBlocking {
        val root = Files.createTempDirectory("shop-room-update").toFile()
        val oldRoot = ArtThemeController.themeRootOverride
        val oldNetwork = AccountSession.networkEnabled
        val property = "rwjs.openPlatform.url"
        val oldPlatform = System.getProperty(property)
        val foreground = MutableStateFlow(false)
        val slot = "room.player.frame"
        val outfit = mapOf(slot to "i523af71782db59434d7a7891236d344b")
        suspend fun await(check: () -> Boolean) = withTimeout(5000) { while (!check()) delay(10) }
        try {
            logger = LoggerFactory.getLogger("OfficialShopArtTest")
            AccountSession.networkEnabled = true
            ArtThemeController.themeRootOverride = root
            MockWebServer().use { server ->
                val platform = "http://127.0.0.1:${server.port}"
                System.setProperty(property, platform)
                val archive = javaClass.getResourceAsStream("/official-shop/official-v1.zip")!!.use { it.readBytes() }
                val catalog = javaClass.getResourceAsStream("/official-shop/catalog.json")!!.bufferedReader().use { it.readText() }
                server.enqueue(MockResponse().setBody("""{"data":{"purchase_enabled":false,"point_type_id":1,"items":[]}}"""))
                server.enqueue(MockResponse().setBody(catalog))
                server.enqueue(MockResponse().setBody(Buffer().write(archive)))
                val observer = launch { OfficialShopArt.observe(OkHttpClient(), foreground) }
                try {
                    await { foreground.subscriptionCount.value == 1 }
                    assertEquals(0, server.requestCount)
                    foreground.value = true
                    await { server.requestCount == 1 }
                    assertNull(OfficialShopArt.variant(outfit, slot))
                    repeat(30) { OfficialShopArt.requestMissing(platform, outfit) }
                    await { OfficialShopArt.variant(outfit, slot) != null }
                    assertEquals(3, server.requestCount)
                    repeat(30) { OfficialShopArt.requestMissing(platform, mapOf(slot to "unknown")) }
                    delay(150)
                    assertEquals(3, server.requestCount)
                    foreground.value = false
                    delay(50)
                    OfficialShopArt.requestMissing(platform, outfit)
                    foreground.value = true
                    delay(150)
                    assertEquals(3, server.requestCount)
                } finally {
                    observer.cancelAndJoin()
                }
            }
        } finally {
            AccountSession.networkEnabled = oldNetwork
            ArtThemeController.themeRootOverride = oldRoot
            if (oldPlatform == null) System.clearProperty(property) else System.setProperty(property, oldPlatform)
            root.deleteRecursively()
        }
    }

    @Test
    fun goPublishedFourSlotPackSurvivesRestartAndDamagedDownload() = runBlocking {
        logger = LoggerFactory.getLogger("OfficialShopArtTest")
        val root = Files.createTempDirectory("official-shop-test").toFile()
        var downloadTimeout = -1L
        val http = OkHttpClient.Builder().addNetworkInterceptor { chain ->
            if (chain.request().url.encodedPath.endsWith("/archive")) downloadTimeout = chain.call().timeout().timeoutNanos()
            chain.proceed(chain.request())
        }.build()
        try {
            MockWebServer().use { server ->
                val archive = javaClass.getResourceAsStream("/official-shop/official-v1.zip")!!.use { it.readBytes() }
                val catalog = javaClass.getResourceAsStream("/official-shop/catalog.json")!!.bufferedReader().use { it.readText() }
                server.enqueue(MockResponse().setBody(catalog))
                server.enqueue(MockResponse().setBody(Buffer().write(archive)))
                val base = server.url("/").newBuilder().host("127.0.0.1").build().toString().trimEnd('/')
                assertNull(OfficialShopArt.cached(root, base))
                val published = OfficialShopClient(base, http).catalog()
                val release = assertNotNull(published.release)
                val theme = OfficialShopArt.install(root, base, http, release) {}
                assertEquals("/api/v1/shop/catalog", server.takeRequest(1, TimeUnit.SECONDS)?.path)
                assertEquals(release.downloadPath, server.takeRequest(1, TimeUnit.SECONDS)?.path)
                assertFalse(root.resolve("base").exists())
                val catalogSlots = assertNotNull(theme.personalizedCatalog).variants.associate { it.slot to it.variantId }
                assertEquals(published.items.associate { it.slot to it.id }, catalogSlots)
                assertEquals(4, theme.spec.personalization.referencedAssetPaths().size)
                assertEquals(0L, downloadTimeout)
                assertEquals(release.catalogHash, OfficialShopArt.cached(root, base)?.personalizedCatalog?.catalogHash)
                assertNull(OfficialShopArt.cached(root, base + "/staging"))
                server.enqueue(MockResponse().setBody("damaged"))
                assertFails { OfficialShopArt.install(root, base, http, release.copy(version=2, downloadPath="/api/v1/shop/releases/2/archive")) {} }
                assertEquals(theme.dir, OfficialShopArt.cached(root, base)?.dir)
                server.enqueue(MockResponse().setBody(Buffer().write(archive)))
                val staging = OfficialShopArt.install(root, base + "/staging", http, release) {}
                assertTrue(staging.dir != theme.dir)

                val revisions = (2..3).map { version ->
                    val (zip, catalogHash) = archiveVersion(theme.dir, version)
                    server.enqueue(MockResponse().setBody(Buffer().write(zip)))
                    OfficialShopArt.install(root, base, http, release.copy(version = version.toLong(),
                        sha256 = sha256(zip), size = zip.size.toLong(), catalogHash = catalogHash,
                        downloadPath = "/api/v1/shop/releases/$version/archive")) {}
                }
                assertFalse(theme.dir.exists())
                assertTrue(revisions.first().dir.exists())
                assertEquals(revisions.last().dir, OfficialShopArt.cached(root, base)?.dir)
                assertEquals(staging.dir, OfficialShopArt.cached(root, base + "/staging")?.dir)
                revisions.last().dir.resolve("theme.toml").writeText("")
                assertEquals(revisions.first().dir, OfficialShopArt.cached(root, base)?.dir)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun noPublishedReleaseLeavesOfficialArtEmptyEvenWithLegacyBase() = runBlocking {
        val themesRoot = Files.createTempDirectory("official-shop-legacy").toFile()
        val oldThemesRoot = ArtThemeController.themeRootOverride
        val platformProperty = "rwjs.openPlatform.url"
        val platform = "https://official-shop.example.invalid"
        val oldPlatform = System.setProperty(platformProperty, platform)
        val slot = "room.player.frame"
        try {
            ArtThemeController.themeRootOverride = themesRoot
            val root = ArtThemeController.shopCacheRoot
            val legacyBase = root.resolve("base").apply { mkdirs() }
            legacyBase.resolve("theme.toml").writeText(
                """
                    [theme]
                    id = "rwjs-official"
                    name = "Official"
                    version = "0"

                    [personalization]
                    platformPackId = "${OfficialShopArt.PACK_ID}"

                    [personalization.slots."$slot".variants.prism]
                    avatarFrameImage = "frame.png"
                """.trimIndent(),
            )
            legacyBase.resolve("frame.png").writeBytes(byteArrayOf(1, 2, 3))
            assertNotNull(ArtThemeController.loadTheme(legacyBase)?.personalizedCatalog)

            OfficialShopArt.ensureRelease(null, platform)

            assertNull(OfficialShopArt.cached(root, platform))
            assertNull(OfficialShopArt.theme)
            assertNull(OfficialShopArt.variant(mapOf(slot to "prism"), slot))
        } finally {
            ArtThemeController.themeRootOverride = oldThemesRoot
            if (oldPlatform == null) System.clearProperty(platformProperty)
            else System.setProperty(platformProperty, oldPlatform)
            themesRoot.deleteRecursively()
        }
    }

    private fun archiveVersion(installed: File, version: Int): Pair<ByteArray, String> {
        val files = installed.walkTopDown().filter { it.isFile }
            .associate { it.relativeTo(installed).invariantSeparatorsPath to it.readBytes() }.toSortedMap()
        files["theme.toml"] = files.getValue("theme.toml").decodeToString()
            .replace("version = \"1\"", "version = \"$version\"").encodeToByteArray()
        val digest = buildString {
            append("RWJS-ART-CATALOG-1\n").append(sha256(files.getValue("theme.toml"))).append('\n')
            files.filterKeys { it != "theme.toml" }.forEach { (name, data) -> append(name).append('\t').append(sha256(data)).append('\n') }
        }
        val result = ByteArrayOutputStream()
        ZipOutputStream(result).use { zip ->
            files.forEach { (name, data) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return result.toByteArray() to sha256(digest.encodeToByteArray())
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
