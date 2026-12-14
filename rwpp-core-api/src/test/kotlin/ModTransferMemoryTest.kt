/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */
import com.sun.net.httpserver.HttpServer
import io.github.rwpp.game.mod.*
import io.github.rwpp.io.HashUtils
import io.github.rwpp.io.zipFolderToByte
import io.github.rwpp.net.sync.ModSyncCredentials
import io.github.rwpp.net.sync.ModSyncClient
import io.github.rwpp.net.sync.RoomRegisterRequest
import io.github.rwpp.net.sync.toSync
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

/** Also run by lowMemoryModTransferTest with -Xmx96m. Neither fixture nor server retains the payload. */
class ModTransferMemoryTest {
    @Test fun largeDownloadUploadAndEncryptedActivationStayWithinSmallHeap() = runBlocking {
        val root = Files.createTempDirectory("mod-transfer-memory").toFile()
        val size = 60L * 1024 * 1024
        val source = File(root, "source.rwmod")
        val block = ByteArray(64 * 1024) { (it % 251).toByte() }
        source.outputStream().use { output -> repeat((size / block.size).toInt()) { output.write(block) } }
        val hash = HashUtils.sha256(source)
        val uploaded = AtomicLong(-1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/files/$hash") { exchange ->
            exchange.sendResponseHeaders(200, size)
            exchange.responseBody.use { output -> source.inputStream().use { it.copyTo(output, 64 * 1024) } }
            exchange.close()
        }
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/api/v1/files/$hash/upload-ticket") { exchange ->
            val bytes = """{"upload_id":"staging123","url":"$base/staging/staging123","headers":{"Content-Length":"$size","If-None-Match":"*"}}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.createContext("/staging/staging123") { exchange ->
            var count = 0L
            val buffer = ByteArray(64 * 1024)
            exchange.requestBody.use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    count += n
                }
            }
            uploaded.set(count)
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.createContext("/api/v1/files/$hash/complete") { exchange ->
            exchange.requestBody.close()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.createContext("/api/v1/capabilities") { exchange ->
            val bytes = """{"protocol_version":2,"upload_auth_required":true,"upload_enabled":true,"r2_direct_upload":true}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        val http = OkHttpClient()
        try {
            val client = ModSyncClient(listOf(base), http, ModSyncCredentials("app", "token"))
            val download = File(root, "download.tmp")
            client.downloadFileTo(hash, size, download)
            assertEquals(hash, HashUtils.sha256(download))
            client.uploadFile("room", hash, "test", download)
            assertEquals(size, uploaded.get())
            val descriptor = NetworkModDescriptor("large", size, hash)
            val key = ByteArray(32) { it.toByte() }
            val encrypted = File(root, "encrypted")
            encrypted.outputStream().use { ChunkedModEnvelope.write(download, descriptor, 123, key, it) }
            val active = File(root, "active")
            active.outputStream().use { ChunkedModEnvelope.read(encrypted, key, it, descriptor) }
            assertTrue(descriptor.matches(active))
        } finally {
            server.stop(0)
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            root.deleteRecursively()
        }
    }

    @Test fun v2StreamsAFileLargerThanTheHeapThroughBothRoles() = runBlocking {
        val dir = Files.createTempDirectory("mod-v2-memory").toFile()
        val source = File(dir, "source")
        val block = ByteArray(64 * 1024) { it.toByte() }
        source.outputStream().use { output -> repeat(1600) { output.write(block) } }
        val size = source.length()
        val hash = HashUtils.sha256(source)
        val descriptor = NetworkModDescriptor("large", size, hash)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val path = "/api/v2/mod-sync/rooms/demo"
        fun respond(endpoint: String, body: String) {
            server.createContext(endpoint) { exchange ->
                exchange.requestBody.close()
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        respond("/api/v1/capabilities", """{"protocol_version":2,"upload_auth_required":true,"upload_enabled":true,"mod_sync":{"api_versions":[2]}}""")
        respond("$path/manifest", """{"manifest_id":"v","can_publish":false,"files":[{"sha256":"$hash","origin_status":"missing"}],"retry_after_ms":10}""")
        respond("$path/upload-plan", """{"manifest_id":"v","items":[{"sha256":"$hash","action":"upload","upload_id":"t","target":{"role":"origin","method":"PUT","url":"$base/put","headers":{"Content-Length":"$size"}}}]}""")
        val received = File(dir, "origin")
        server.createContext("/put") { exchange ->
            exchange.requestBody.use { input -> received.outputStream().use { input.copyTo(it) } }
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        respond("/api/v2/mod-sync/uploads/t/complete", """{"sha256":"$hash","origin_status":"available"}""")
        respond("$path/sync", """{"manifest_id":"v","can_publish":true,"files":[{"sha256":"$hash","origin_status":"available"}]}""")
        respond("$path/publish", """{"manifest_id":"v","room_status":"ready"}""")
        respond(path, """{"manifest_id":"v","room_status":"ready","mods":[{"name":"large","size":$size,"sha256":"$hash"}]}""")
        val splitAt = size / 2 + 37
        val resumedAt = AtomicLong(-1)
        respond("$path/download-plan", """{"manifest_id":"v","items":[{"sha256":"$hash","size":$size,"transfer_id":"t","sources":[
            {"role":"cache","method":"GET","route_id":"mem","source_id":"s","url":"$base/get"},
            {"role":"origin","method":"GET","route_id":"ros","source_id":"o","url":"$base/resume"}
        ]}]}""")
        server.createContext("/get") { exchange ->
            // A clean EOF on a chunked response still means the file stopped early.
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { output ->
                received.inputStream().use { input ->
                    var left = splitAt
                    val buffer = ByteArray(64 * 1024)
                    while (left > 0) {
                        val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                        check(n > 0)
                        output.write(buffer, 0, n)
                        left -= n
                    }
                }
            }
        }
        server.createContext("/resume") { exchange ->
            if (exchange.requestHeaders.getFirst("Range") != "bytes=$splitAt-") {
                exchange.sendResponseHeaders(416, -1)
                exchange.close()
                return@createContext
            }
            resumedAt.set(splitAt)
            exchange.responseHeaders.add("Content-Range", "bytes $splitAt-${size - 1}/$size")
            exchange.sendResponseHeaders(206, size - splitAt)
            exchange.responseBody.use { output -> received.inputStream().use { it.skipNBytes(splitAt); it.copyTo(output) } }
        }
        server.start()
        val http = OkHttpClient()
        try {
            val client = ModSyncClient(listOf(base), http, ModSyncCredentials("app", "token"))
            client.shareMods(RoomRegisterRequest("demo", "secret", "1.15", listOf(descriptor.toSync())), listOf(ModPayload(descriptor, source)))
            val found = assertNotNull(client.locateManifest("demo"))
            val result = found.client.downloadFileToWithStages(hash, size, File(dir, "download"), "demo")
            assertEquals(splitAt, resumedAt.get())
            assertEquals(hash, HashUtils.sha256(result))
        } finally {
            server.stop(0)
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            dir.deleteRecursively()
        }
    }

    @Test fun folderPayloadRetainsExistingWireIdentity() {
        val root = Files.createTempDirectory("mod-folder-stream").toFile()
        try {
            val source = File(root, "mod").apply { mkdir() }
            File(source, "unit.ini").writeText("[core]\nname:unit\n")
            File(source, "nested").mkdir()
            File(source, "nested/data.txt").writeText("payload")
            val expected = NetworkModDescriptor.fromBytes("folder", source.zipFolderToByte())
            val mod = testMod(source)
            assertEquals(expected, mod.payloadDescriptor())
            mod.preparePayload(File(root, "staging")).use { snapshot ->
                assertEquals(expected, snapshot.descriptor)
                assertTrue(expected.matches(snapshot.file))
            }
            assertTrue(File(root, "staging").listFiles().orEmpty().isEmpty())
        } finally { root.deleteRecursively() }
    }

    private fun testMod(file: File) = object : Mod {
        override val id = 1
        override val name = "folder"
        override val description = ""
        override val minVersion = ""
        override val errorMessage: String? = null
        override var isEnabled = true
        override val path = file.path
        override fun getRamUsed() = ""
        override fun getSize() = 0L
        override fun getBytes(): ByteArray = error("Streaming path must not call getBytes")
    }
}
