/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*

class R2ModSyncTest {
    private val caps = """{"protocol_version":2,"upload_auth_required":true,"upload_enabled":true,"r2_direct_upload":true,"legacy_upload_enabled":true}"""
    private val credentials = ModSyncCredentials("app-key", "token")
    private val hash = "a".repeat(64)

    @BeforeTest fun setup() {
        io.github.rwpp.logger = org.slf4j.LoggerFactory.getLogger(R2ModSyncTest::class.java)
    }

    private fun ticket(url: String, headers: String = """{"Content-Length":"3","If-None-Match":"*"}""") =
        MockResponse().setBody("""{"upload_id":"stage123","url":"$url","headers":$headers}""")

    private fun loopbackServer() = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private fun MockWebServer.localUrl(path: String) = url(path).newBuilder().host("127.0.0.1").build().toString()

    @Test fun ticketAndCompletionUseHostCredentialsWhileFileHasNoAccountHeadersOrCookies() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { storage ->
            val http = OkHttpClient.Builder().addNetworkInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("Cookie", "session=private").build())
            }.build()
            val c = ModSyncClient(listOf(relay.localUrl("/")), http, credentials)
            relay.enqueue(MockResponse().setBody(caps))
            relay.enqueue(ticket(storage.localUrl("/staging/stage123?signature=private")))
            storage.enqueue(MockResponse().setResponseCode(412)) // a replay of an already stored PUT
            relay.enqueue(MockResponse().setResponseCode(502))
            relay.enqueue(MockResponse().setBody("""{"sha256":"$hash","size":3}"""))

            val snapshot = File.createTempFile("r2-mod-", ".tmp")
            try {
                snapshot.writeText("mod")
                c.uploadFile("code:room", hash, "secret", snapshot)
            } finally { snapshot.delete() }
            assertEquals(1, storage.requestCount)
            val upload = storage.takeRequest()
            assertEquals("PUT", upload.method)
            assertEquals("mod", upload.body.readUtf8())
            assertEquals("*", upload.getHeader("If-None-Match"))
            assertEquals("3", upload.getHeader("Content-Length"))
            for (name in listOf("Authorization", "X-App-Key", "X-Secret", "Cookie", "X-Peer-Secret"))
                assertNull(upload.getHeader(name))

            assertEquals("/api/v1/capabilities", relay.takeRequest().path)
            assertEquals(4, relay.requestCount)
            for (suffix in listOf("upload-ticket", "complete", "complete")) {
                val request = relay.takeRequest()
                assertEquals("/api/v1/files/$hash/$suffix", request.requestUrl!!.encodedPath)
                assertEquals("code:room", request.requestUrl!!.queryParameter("key"))
                assertEquals("Bearer token", request.getHeader("Authorization"))
                assertEquals("secret", request.getHeader("X-Secret"))
                if (suffix == "complete") assertEquals("""{"upload_id":"stage123"}""", request.body.readUtf8())
            }
        } }
    }

    @Test fun invalidTicketsNeverSendModBytesAndDeduplicationSkipsPutAndCompletion() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { storage ->
            val c = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient(), credentials)
            relay.enqueue(MockResponse().setBody(caps))
            val url = storage.localUrl("/upload")
            for (bad in listOf(ticket("https://other.invalid/"), ticket(url, """{"If-None-Match":"*","Content-Length":"4"}"""),
                ticket(url, """{"If-None-Match":"*","Content-Length":"3","Authorization":"private"}"""))) {
                relay.enqueue(bad)
                assertFailsWith<ModSyncException> { c.uploadFile("room", hash, "secret", "mod".toByteArray()) }
            }
            relay.enqueue(MockResponse().setBody("""{"already_present":true}"""))
            c.uploadFile("room", hash, "secret", "mod".toByteArray())
            assertEquals(0, storage.requestCount)
            assertEquals(5, relay.requestCount)
        } }
    }

    @Test fun expiredPutGetsANewTicketAndAReplacedManifestStopsCompletion() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { storage ->
            val c = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient(), credentials)
            relay.enqueue(MockResponse().setBody(caps))
            relay.enqueue(ticket(storage.localUrl("/old")))
            storage.enqueue(MockResponse().setResponseCode(403))
            relay.enqueue(ticket(storage.localUrl("/new")))
            storage.enqueue(MockResponse())
            relay.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"room_changed"}"""))
            val error = assertFailsWith<ModSyncException> { c.uploadFile("room", hash, "secret", "mod".toByteArray()) }
            assertEquals(409, error.statusCode)
            assertEquals("/old", storage.takeRequest().path)
            assertEquals("/new", storage.takeRequest().path)
            assertEquals(4, relay.requestCount)
        } }
    }

    @Test fun storageFailureDoesNotUseLegacyUploadEvenWhenAdvertised() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { storage ->
            relay.enqueue(MockResponse().setBody(caps))
            relay.enqueue(ticket(storage.localUrl("/staging/first")))
            relay.enqueue(ticket(storage.localUrl("/staging/retry")))
            relay.enqueue(MockResponse())
            repeat(2) { storage.enqueue(MockResponse().setResponseCode(403)) }

            val client = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient(), credentials)
            val error = assertFailsWith<ModSyncException> {
                client.uploadFile("room", hash, "secret", "mod".toByteArray())
            }
            assertEquals("R2 upload HTTP 403", error.message)
            assertNull(error.statusCode)
            assertEquals(4, relay.requestCount)
            assertEquals("/api/v1/capabilities", relay.takeRequest().path)
            repeat(2) {
                val request = relay.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/api/v1/files/$hash/upload-ticket?key=room", request.path)
            }
            val report = relay.takeRequest()
            assertEquals("/api/v1/files/$hash/upload-report?key=room", report.path)
            val reportBody = kotlinx.serialization.json.Json.decodeFromString<ModUploadFailureReport>(report.body.readUtf8())
            assertEquals("stage123", reportBody.uploadId)
            assertEquals("r2", reportBody.provider)
            assertEquals("failed", reportBody.outcome)
            assertEquals(3L, reportBody.bytes)
            assertEquals(403, reportBody.httpStatus)
            assertEquals(2, storage.requestCount)
        } }
    }

    @Test fun cancelledDirectUploadReportsInterruptedBytes() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { storage ->
            relay.enqueue(MockResponse().setBody(caps))
            relay.enqueue(ticket(storage.localUrl("/staging/cancelled")))
            relay.enqueue(MockResponse())
            storage.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

            val client = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient(), credentials)
            val upload = launch(Dispatchers.IO) {
                client.uploadFile("room", hash, "secret", "mod".toByteArray())
            }
            val uploadError = AtomicReference<Throwable?>()
            upload.invokeOnCompletion { uploadError.set(it) }
            val storageRequest = storage.takeRequest(5, TimeUnit.SECONDS) ?: run {
                val wasActive = upload.isActive
                val storageRequestCount = storage.requestCount
                val relayRequests = buildList {
                    repeat(relay.requestCount) {
                        relay.takeRequest(100, TimeUnit.MILLISECONDS)?.let { add(it.path) }
                    }
                }
                upload.cancelAndJoin()
                fail("upload did not reach storage: active=$wasActive, storageRequests=$storageRequestCount, relayRequests=$relayRequests, error=${uploadError.get()?.stackTraceToString()}")
            }
            assertEquals("PUT", storageRequest.method)
            assertEquals("mod", storageRequest.body.readUtf8())
            upload.cancelAndJoin()

            assertEquals("/api/v1/capabilities", relay.takeRequest().path)
            assertEquals("/api/v1/files/$hash/upload-ticket?key=room", relay.takeRequest().path)
            val report = relay.takeRequest(5, TimeUnit.SECONDS)
                ?: fail("cancelled upload did not report its interrupted transfer")
            assertEquals("/api/v1/files/$hash/upload-report?key=room", report.path)
            val reportBody = kotlinx.serialization.json.Json.decodeFromString<ModUploadFailureReport>(report.body.readUtf8())
            assertEquals("interrupted", reportBody.outcome)
            assertEquals(3L, reportBody.bytes)
            assertNull(reportBody.httpStatus)
        } }
    }

    @Test fun accountChangeStopsStorageRetriesAndCompletion() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { storage ->
            val current = AtomicBoolean(true)
            storage.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    current.set(false)
                    return MockResponse().setResponseCode(503)
                }
            }
            relay.enqueue(MockResponse().setBody(caps))
            relay.enqueue(ticket(storage.localUrl("/staging/session")))
            val client = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient(), credentials, current::get)

            val error = assertFailsWith<ModSyncException> {
                client.uploadFile("room", hash, "secret", "mod".toByteArray())
            }
            assertEquals("account_session_changed", error.message)
            assertEquals(401, error.statusCode)
            assertEquals(1, storage.requestCount)
            assertEquals(2, relay.requestCount)
        } }
    }

    @Test fun downloadResumesFromANewTicketAfterAnExpiredRangeRequest() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { storage ->
            for (index in 1..3) relay.enqueue(MockResponse().setResponseCode(307)
                .setHeader("Location", storage.localUrl("/mod?ticket=$index")))
            storage.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-2/6").setBody("abc"))
            storage.enqueue(MockResponse().setResponseCode(403))
            storage.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 3-5/6").setBody("def"))
            val c = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient(), credentials)
            val target = File.createTempFile("r2-range-", ".tmp")
            try {
                val expected = MessageDigest.getInstance("SHA-256").digest("abcdef".toByteArray())
                    .joinToString("") { "%02x".format(it) }
                assertEquals("abcdef", c.downloadFileTo(expected, 6, target).readText())
                for (index in 1..3) {
                    val control = relay.takeRequest()
                    val objectRequest = storage.takeRequest()
                    assertEquals("/api/v1/files/$expected", control.path)
                    assertEquals("/mod?ticket=$index", objectRequest.path)
                    assertEquals(if (index == 1) null else "bytes=3-", objectRequest.getHeader("Range"))
                    assertNull(objectRequest.getHeader("Authorization"))
                    assertEquals("identity", objectRequest.getHeader("Accept-Encoding"))
                }
            } finally { target.delete() }
        } }
    }

    @Test fun rainyunUploadUsesTicketHeadersAndWaitsForR2Sync() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { ros ->
            val capsWithRainyun = """{"protocol_version":2,"upload_auth_required":true,"upload_enabled":true,"r2_direct_upload":false,"rainyun_direct_upload":true}"""
            relay.enqueue(MockResponse().setBody(capsWithRainyun))
            relay.enqueue(MockResponse().setBody(
                """{"provider":"rainyun","endpoint_host":"127.0.0.1","upload_id":"ros123","url":"${ros.localUrl("/put?sig=private")}","headers":{"Content-Length":"3","X-Rainyun-Signature":"signed"},"expires_at":"2027-01-01T00:00:00Z"}"""
            ))
            relay.enqueue(MockResponse().setBody("""{"r2_sync_status":"syncing"}"""))
            relay.enqueue(MockResponse().setBody("""{"sha256":"$hash","size":3,"status":"syncing"}"""))
            relay.enqueue(MockResponse().setBody("""{"sha256":"$hash","size":3,"status":"synced"}"""))
            ros.enqueue(MockResponse())

            val stages = mutableListOf<ModTransferStage>()
            val client = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient(), credentials)
            client.uploadFileWithStages("room", hash, "secret", "mod".toByteArray(), onStage = stages::add)

            assertEquals(listOf(ModTransferStage.UPLOADING_RAINYUN, ModTransferStage.SYNCING_R2), stages)
            val put = ros.takeRequest()
            assertEquals("PUT", put.method)
            assertEquals("mod", put.body.readUtf8())
            assertEquals("signed", put.getHeader("X-Rainyun-Signature"))
            assertNull(put.getHeader("Authorization"))
            assertNull(put.getHeader("X-Secret"))

            val capability = relay.takeRequest()
            assertEquals("/api/v1/capabilities", capability.path)
            val ticket = relay.takeRequest()
            assertEquals("/api/v1/files/$hash/upload-ticket?key=room", ticket.path)
            val completion = relay.takeRequest()
            assertEquals("/api/v1/files/$hash/complete?key=room", completion.path)
            val completionJson = kotlinx.serialization.json.Json.decodeFromString<ModUploadCompletion>(completion.body.readUtf8())
            assertEquals("ros123", completionJson.uploadId)
            assertEquals("rainyun", completionJson.provider)
            val statusPaths = listOf(relay.takeRequest().path, relay.takeRequest().path)
            assertEquals(
                listOf("/api/v1/files/$hash/sync-status?key=room", "/api/v1/files/$hash/sync-status?key=room"),
                statusPaths,
            )
        } }
    }

    @Test fun downloadFallsBackFromR2ToRainyunAndReportsTheProvider() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { r2 -> loopbackServer().use { rainyun ->
            val bytes = "verified mod bytes".toByteArray()
            val expected = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            relay.enqueue(MockResponse().setBody(
                """{"primary":{"provider":"r2","url":"${r2.localUrl("/blob")}"},"fallback":{"provider":"rainyun","url":"${rainyun.localUrl("/blob")}"},"report_token":"report123"}"""
            ))
            relay.enqueue(MockResponse())
            r2.enqueue(MockResponse().setResponseCode(503))
            rainyun.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))

            val stages = mutableListOf<ModTransferStage>()
            val target = File.createTempFile("rainyun-fallback-", ".tmp")
            try {
                val client = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient())
                assertEquals(target, client.downloadFileToWithStages(expected, bytes.size.toLong(), target, "room", onStage = stages::add))
                assertContentEquals(bytes, target.readBytes())
                assertTrue(ModTransferStage.FALLING_BACK_TO_RAINYUN in stages)

                val sourceRequest = relay.takeRequest()
                assertEquals("/api/v1/files/$expected/download-sources?key=room", sourceRequest.path)
                val r2Request = r2.takeRequest()
                assertEquals("GET", r2Request.method)
                assertNull(r2Request.getHeader("Authorization"))
                val rainyunRequest = rainyun.takeRequest()
                assertEquals("GET", rainyunRequest.method)
                assertNull(rainyunRequest.getHeader("Authorization"))
                val report = relay.takeRequest()
                assertEquals("/api/v1/files/$expected/transfer-report", report.path)
                assertNull(report.getHeader("Authorization"))
                val reportBody = kotlinx.serialization.json.Json.decodeFromString<ModTransferReport>(report.body.readUtf8())
                assertEquals("report123", reportBody.reportToken)
                assertEquals("rainyun", reportBody.provider)
                assertEquals("r2", reportBody.fallbackFrom)
                assertEquals("success", reportBody.outcome)
                assertEquals(bytes.size.toLong(), reportBody.bytes)
                assertEquals(mapOf("rainyun" to bytes.size.toLong()), reportBody.providerBytes)
                assertTrue(reportBody.durationMs >= 0L)
            } finally { target.delete() }
        } } }
    }

    @Test fun slowLegacyR2ResumesFromRainyunEvenDuringBlockedRead() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { storage ->
            val expected = MessageDigest.getInstance("SHA-256").digest("abcdefgh".toByteArray()).joinToString("") { "%02x".format(it) }
            relay.enqueue(MockResponse().setBody(
                """{"primary":{"provider":"r2","url":"${storage.localUrl("/r2")}"},"fallback":{"provider":"rainyun","url":"${storage.localUrl("/ros")}"}}"""
            ))
            storage.enqueue(MockResponse().setBody("abcdefgh").throttleBody(1, 6, TimeUnit.SECONDS))
            storage.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 2-7/8").setBody("cdefgh"))
            val file = File.createTempFile("legacy-slow-r2-", ".tmp")
            val stages = mutableListOf<ModTransferStage>()
            try {
                val client = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient())
                kotlinx.coroutines.withTimeout(14_000) {
                    client.downloadFileToWithStages(expected, 8, file, "room", onStage = stages::add)
                }
                assertEquals("abcdefgh", file.readText())
                assertEquals(ModTransferStage.SLOW_R2_TO_RAINYUN, stages.last())
                assertEquals("/r2", storage.takeRequest().path)
                assertEquals("bytes=2-", storage.takeRequest().getHeader("Range"))
            } finally { file.delete() }
        } }
    }

    @Test fun downloadFallsBackFromUnauthorizedR2ToRainyun() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { r2 -> loopbackServer().use { rainyun ->
            val bytes = "verified mod bytes".toByteArray()
            val expected = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            relay.enqueue(MockResponse().setBody(
                """{"primary":{"provider":"r2","url":"${r2.localUrl("/blob")}"},"fallback":{"provider":"rainyun","url":"${rainyun.localUrl("/blob")}"},"report_token":"report123"}"""
            ))
            relay.enqueue(MockResponse())
            r2.enqueue(MockResponse().setResponseCode(401))
            rainyun.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))

            val target = File.createTempFile("unauthorized-r2-fallback-", ".tmp")
            try {
                val client = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient())
                client.downloadFileToWithStages(expected, bytes.size.toLong(), target, "room")
                assertContentEquals(bytes, target.readBytes())

                relay.takeRequest()
                val r2Request = r2.takeRequest()
                assertEquals("GET", r2Request.method)
                val rainyunRequest = rainyun.takeRequest()
                assertEquals("GET", rainyunRequest.method)
                val report = kotlinx.serialization.json.Json.decodeFromString<ModTransferReport>(relay.takeRequest().body.readUtf8())
                assertEquals("rainyun", report.provider)
                assertEquals("r2", report.fallbackFrom)
            } finally { target.delete() }
        } } }
    }

    @Test fun downloadReportSeparatesBytesReceivedFromEachProviderAcrossFallback() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { r2 -> loopbackServer().use { rainyun ->
            val bytes = ByteArray(128 * 1024) { (it % 239).toByte() }
            val expected = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            relay.enqueue(MockResponse().setBody(
                """{"primary":{"provider":"r2","url":"${r2.localUrl("/blob")}"},"fallback":{"provider":"rainyun","url":"${rainyun.localUrl("/blob")}"},"report_token":"report123"}"""
            ))
            relay.enqueue(MockResponse())
            r2.enqueue(MockResponse().setBody(okio.Buffer().write(bytes))
                .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            rainyun.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val start = request.getHeader("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toInt() ?: 0
                    val response = MockResponse().setBody(okio.Buffer().write(bytes, start, bytes.size - start))
                    if (start > 0) response.setResponseCode(206).setHeader("Content-Range", "bytes $start-${bytes.lastIndex}/${bytes.size}")
                    return response
                }
            }

            val target = File.createTempFile("provider-byte-audit-", ".tmp")
            try {
                val client = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient())
                client.downloadFileToWithStages(expected, bytes.size.toLong(), target, "room")
                assertContentEquals(bytes, target.readBytes())

                relay.takeRequest()
                val report = kotlinx.serialization.json.Json.decodeFromString<ModTransferReport>(relay.takeRequest().body.readUtf8())
                assertEquals("rainyun", report.provider)
                assertEquals("r2", report.fallbackFrom)
                assertTrue(report.providerBytes.getValue("r2") > 0L)
                assertEquals(bytes.size.toLong(), report.providerBytes.values.sum())
                assertEquals(bytes.size.toLong() - report.providerBytes.getValue("r2"), report.providerBytes.getValue("rainyun"))
            } finally { target.delete() }
        } } }
    }

    @Test fun downloadReportCountsBytesDiscardedWhenFallbackIgnoresRange() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { r2 -> loopbackServer().use { rainyun ->
            val bytes = ByteArray(128 * 1024) { (it % 239).toByte() }
            val expected = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            relay.enqueue(MockResponse().setBody(
                """{"primary":{"provider":"r2","url":"${r2.localUrl("/blob")}"},"fallback":{"provider":"rainyun","url":"${rainyun.localUrl("/blob")}"},"report_token":"report123"}"""
            ))
            relay.enqueue(MockResponse())
            r2.enqueue(MockResponse().setBody(okio.Buffer().write(bytes))
                .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            rainyun.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))

            val target = File.createTempFile("provider-retry-audit-", ".tmp")
            try {
                val client = ModSyncClient(listOf(relay.localUrl("/")), OkHttpClient())
                client.downloadFileToWithStages(expected, bytes.size.toLong(), target, "room")
                assertContentEquals(bytes, target.readBytes())

                relay.takeRequest()
                val report = kotlinx.serialization.json.Json.decodeFromString<ModTransferReport>(relay.takeRequest().body.readUtf8())
                assertEquals("rainyun", report.provider)
                assertEquals("r2", report.fallbackFrom)
                assertTrue(report.providerBytes.getValue("r2") in 1 until bytes.size.toLong())
                assertEquals(bytes.size.toLong(), report.providerBytes.getValue("rainyun"))
                assertTrue(report.providerBytes.values.sum() > bytes.size.toLong())

                val fallbackRequest = rainyun.takeRequest()
                assertEquals("bytes=${report.providerBytes.getValue("r2")}-", fallbackRequest.getHeader("Range"))
            } finally { target.delete() }
        } } }
    }

    @Test fun directStorageDownloadDoesNotSendRelayCredentialsOrClientInterceptors() = runBlocking {
        loopbackServer().use { relay -> loopbackServer().use { storage ->
            val bytes = "verified mod bytes".toByteArray()
            val expected = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            relay.enqueue(MockResponse().setBody(
                """{"primary":{"provider":"r2","url":"${storage.localUrl("/blob")}"},"report_token":"report123"}"""
            ))
            relay.enqueue(MockResponse())
            storage.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))

            val http = OkHttpClient.Builder().addNetworkInterceptor { chain ->
                chain.proceed(chain.request().newBuilder()
                    .header("Authorization", "Bearer private")
                    .header("Cookie", "session=private")
                    .build())
            }.build()
            val client = ModSyncClient(listOf(relay.localUrl("/")), http)
            val target = File.createTempFile("storage-download-", ".tmp")
            try {
                client.downloadFileToWithStages(expected, bytes.size.toLong(), target, "room")
                val storageRequest = storage.takeRequest()
                assertNull(storageRequest.getHeader("Authorization"))
                assertNull(storageRequest.getHeader("Cookie"))

                assertEquals("/api/v1/files/$expected/download-sources", relay.takeRequest().requestUrl!!.encodedPath)
                val report = relay.takeRequest()
                assertEquals("/api/v1/files/$expected/transfer-report", report.requestUrl!!.encodedPath)
                assertNull(report.getHeader("Authorization"))
                assertNull(report.getHeader("Cookie"))
            } finally { target.delete() }
        } }
    }
}
