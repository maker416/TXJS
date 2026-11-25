/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.platform

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.WinCrypt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import org.cef.browser.CefDevToolsClient
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/** JCEF exposes only in-memory request contexts. Checkpoint Chromium's own cookies for each portal. */
internal class DesktopGamePortalCookies(storageKey: String) {
    private val file = Path.of(System.getProperty("user.home"), ".rwjs", "browser", "portal-cookies-v1",
        requireNotNull(storageKey.takeIf { it.matches(Regex("[a-f0-9]{64}")) }) + ".bin")
    private var saved: JsonArray? = null

    suspend fun restore(tools: CefDevToolsClient) {
        val cookies = withContext(Dispatchers.IO) {
            if (Files.notExists(file)) return@withContext JsonArray(emptyList())
            val bytes = Files.readAllBytes(file)
            val contents = if (Platform.isWindows()) Crypt32Util.cryptUnprotectData(bytes, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN) else bytes
            Json.decodeFromString<JsonArray>(contents.decodeToString())
        }
        saved = cookies
        val valid = restorableCookies(cookies)
        if (valid.isNotEmpty()) {
            withTimeout(3_000) {
                tools.executeDevToolsMethod("Network.setCookies", JsonObject(mapOf("cookies" to valid)).toString()).await()
            }
        }
    }

    suspend fun checkpoint(tools: CefDevToolsClient) {
        // Network uses the page's storage partition. Storage.getCookies defaults to the global context.
        val result = withTimeout(3_000) { tools.executeDevToolsMethod("Network.getAllCookies").await() }
        val cookies = restorableCookies(Json.decodeFromString<JsonObject>(result).getValue("cookies") as JsonArray)
        if (cookies == saved) return
        withContext(Dispatchers.IO) {
            if (cookies.isEmpty()) {
                Files.deleteIfExists(file)
                return@withContext
            }
            Files.createDirectories(file.parent)
            val bytes = cookies.toString().encodeToByteArray()
            val contents = if (Platform.isWindows()) Crypt32Util.cryptProtectData(bytes, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN) else bytes
            val temp = if (Platform.isWindows()) Files.createTempFile(file.parent, "cookies-", ".tmp")
            else Files.createTempFile(file.parent, "cookies-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            try {
                Files.write(temp, contents)
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
        saved = cookies
    }

    private fun restorableCookies(cookies: JsonArray): JsonArray {
        val now = System.currentTimeMillis() / 1000.0
        return JsonArray(cookies.filterIsInstance<JsonObject>()
            .mapNotNull { cookie ->
                if (cookie["partitionKeyOpaque"] == JsonPrimitive(true)) return@mapNotNull null
                val expiration = cookie["expires"]
                val expires = (expiration as? JsonPrimitive)?.doubleOrNull
                // Chromium reports -1 for a session cookie. Omit expires when restoring it.
                val session = expiration == null || expires == -1.0
                if (!session && (expires == null || !expires.isFinite() || expires <= now)) return@mapNotNull null
                buildJsonObject {
                    cookieFields.forEach { key -> cookie[key]?.let { put(key, it) } }
                    if (!session) put("expires", requireNotNull(expiration))
                }
            }
            .sortedBy(JsonObject::toString))
    }

    private companion object {
        val cookieFields = listOf("name", "value", "domain", "path", "secure", "httpOnly", "sameSite",
            "priority", "sourceScheme", "sourcePort", "partitionKey")
    }
}
