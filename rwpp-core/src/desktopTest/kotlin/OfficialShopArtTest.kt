/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.theme

import io.github.rwpp.net.shop.OfficialShopClient
import io.github.rwpp.logger
import kotlinx.coroutines.runBlocking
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
