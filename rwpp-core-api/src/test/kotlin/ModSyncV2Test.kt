/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import io.github.rwpp.game.mod.ModPayload
import io.github.rwpp.game.mod.NetworkModDescriptor
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ModSyncV2Test {
    private val caps = """{"protocol_version":2,"upload_auth_required":true,"upload_enabled":true,"mod_sync":{"api_versions":[2],"base_path":"/api/v2/mod-sync","max_plan_files":3,"max_parallel_downloads":3}}"""
    private val mod = NetworkModDescriptor.fromBytes("demo", "abcdefgh".toByteArray())
    private val hash = mod.normalizedSha256
    private val room = RoomRegisterRequest("demo", "room-private", "1.15", listOf(mod.toSync()), 123)
    private val prefix = "/api/v2/mod-sync/rooms/demo"
    private val credentials = ModSyncCredentials("app-key", "user-token")
    private val server = MockWebServer()
    private val bucket = MockWebServer()
    private val temp = Files.createTempDirectory("sync-v2").toFile()
    private val target = File(temp, "file.tmp")
    private val http = OkHttpClient.Builder().retryOnConnectionFailure(false)
        .readTimeout(4, TimeUnit.SECONDS).build()
    private val route get() = "cache-" + bucket.port
    private fun MockWebServer.local(path: String) = "http://127.0.0.1:$port$path"
    private fun client(transport: OkHttpClient = http) = ModSyncClient(listOf(server.local("")), transport, credentials)
    private fun response(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setBody(body)
    private fun MockWebServer.next() = assertNotNull(takeRequest(3, TimeUnit.SECONDS))
    private fun RecordedRequest.json() = Json.parseToJsonElement(body.readUtf8()).jsonObject
    private fun RecordedRequest.anonymous() {
        for (name in listOf("X-App-Key", "X-Secret", "Authorization", "Cookie", "X-Peer-Secret")) assertNull(getHeader(name))
    }

    @BeforeTest fun start() {
        io.github.rwpp.logger = org.slf4j.LoggerFactory.getLogger(ModSyncV2Test::class.java)
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        bucket.start(InetAddress.getByName("127.0.0.1"), 0)
        server.enqueue(response(caps))
    }

    @AfterTest fun stop() {
        server.shutdown()
        bucket.shutdown()
        temp.deleteRecursively()
    }

    private fun state(status: String, ready: Boolean = false, extra: String = "") =
        response("""{"manifest_id":"v1","can_publish":$ready,"retry_after_ms":10,"files":[{"sha256":"$hash","origin_status":"$status","cache_status":"waiting_capacity"$extra}]}""")
    private fun upload(id: String, role: String = "origin") = response(
        """{"manifest_id":"v1","items":[{"sha256":"$hash","action":"upload","upload_id":"$id","target":{"role":"$role","method":"PUT","url":"${bucket.local("/put/$id")}","headers":{"Content-Length":"8","Content-Type":"application/octet-stream"}}}]}""",
    )
    private fun receipt() = response("""{"sha256":"$hash","code":"verifying","retry_after_ms":10}""", 202)
    private fun published() = response("""{"manifest_id":"v1","room_status":"ready"}""")
    private fun payload() = ModPayload(mod, target.apply { writeText("abcdefgh") })

    @Test fun lostPutAndReceiptAreReconciledBeforePublishingWithoutR2() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(state("missing"))
        server.enqueue(upload("a"))
        bucket.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(response("""{"code":"busy","retry_after_ms":10}""", 429))
        server.enqueue(receipt())
        server.enqueue(state("verifying"))
        server.enqueue(state("available", true))
        server.enqueue(published())
        val stages = mutableListOf<ModTransferStage?>()
        val c = client()
        c.prepareHostUpload(originOnly = true)
        c.shareMods(room, listOf(payload()), onProgress = { _, _, stage -> stages += stage })
        assertTrue(ModTransferStage.VERIFYING_ORIGIN in stages)
        assertFalse(ModTransferStage.SYNCING_R2 in stages)
        assertEquals(1, bucket.requestCount)
        val put = bucket.next()
        put.anonymous()
        assertEquals("abcdefgh", put.body.readUtf8())
        assertEquals("PUT", put.method)
        assertEquals("application/octet-stream", put.getHeader("Content-Type"))
        server.next().anonymous()
        val calls = List(8) { server.next() }
        assertEquals(listOf("$prefix/manifest", "$prefix/manifest", "$prefix/upload-plan",
            "$SYNC_V2/uploads/a/complete", "$SYNC_V2/uploads/a/complete", "$prefix/sync", "$prefix/sync", "$prefix/publish"), calls.map { it.path })
        val first = calls[0].json()
        assertEquals(first, calls[1].json())
        assertNotNull(first["operation_id"])
        assertEquals(JsonNull, first["base_manifest_id"])
        assertFalse("secret" in first)
        assertEquals("direct_put", calls[2].json()["supported_methods"]!!.jsonArray.single().jsonPrimitive.content)
        calls.forEach {
            assertEquals("app-key", it.getHeader("X-App-Key"))
            assertEquals("Bearer user-token", it.getHeader("Authorization"))
            assertEquals("room-private", it.getHeader("X-Secret"))
        }
    }

    @Test fun onlyConfirmedMissingBytesGetAnotherUploadPlan() = runBlocking {
        server.enqueue(state("uploading", extra = ""","upload_id":"old""""))
        server.enqueue(receipt())
        server.enqueue(state("missing", extra = ""","upload_id":"old","code":"upload_missing""""))
        server.enqueue(upload("new"))
        bucket.enqueue(MockResponse())
        server.enqueue(receipt())
        server.enqueue(state("available", true))
        server.enqueue(published())
        client().shareMods(room, listOf(payload()))
        assertEquals(1, bucket.requestCount)
        assertEquals("/put/new", bucket.next().path)
        val calls = List(8) { server.next() }
        assertEquals("$SYNC_V2/uploads/old/complete", calls[2].path)
        val file = calls[4].json()["files"]!!.jsonArray.single().jsonObject
        assertEquals("old", file["previous_upload_id"]?.jsonPrimitive?.content)
        assertEquals("upload_missing", file["reason"]?.jsonPrimitive?.content)
    }

    @Test fun capacityFailureNeverFallsBackToV1OrAnotherProvider() = runBlocking {
        server.enqueue(state("missing"))
        server.enqueue(response("""{"code":"storage_capacity_exceeded","scope":"rainyun","next_action":"free_space"}""", 507))
        val error = assertFailsWith<ModSyncException> { client().shareMods(room, listOf(payload())) }
        assertEquals(507, error.statusCode)
        assertEquals("rainyun", error.scope)
        assertEquals(3, server.requestCount)
        assertEquals(0, bucket.requestCount)
    }

    @Test fun refusesCacheUploadTarget() = runBlocking {
        server.enqueue(state("missing"))
        server.enqueue(upload("bad", "cache"))
        val failure = assertFailsWith<ModSyncException> { client().shareMods(room, listOf(payload())) }
        assertEquals("invalid_upload_target", failure.message)
        assertEquals(0, bucket.requestCount)
    }

    @Test fun sharingSkipsAnR2OnlyNodeAndDoesNotSendItHostCredentials() = runBlocking {
        MockWebServer().use { old ->
            old.start(InetAddress.getByName("127.0.0.1"), 0)
            old.enqueue(response("""{"protocol_version":2,"upload_auth_required":true,"upload_enabled":true,"r2_direct_upload":true}"""))
            server.enqueue(state("available", true))
            server.enqueue(published())
            val c = ModSyncClient(listOf(old.local(""), server.local("")), http, credentials)
            c.prepareHostUpload(originOnly = true)
            c.shareMods(room, listOf(payload()))
            assertEquals(1, old.requestCount)
            old.next().anonymous()
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun contentMismatchNeverUploadsAnAlteredSnapshot() = runBlocking {
        val snapshot = payload()
        snapshot.file.writeText("modified")
        server.enqueue(state("missing", extra = ""","code":"content_mismatch""""))
        val error = assertFailsWith<ModSyncException> { client().shareMods(room, listOf(snapshot)) }
        assertEquals(422, error.statusCode)
        assertEquals(2, server.requestCount)
        assertEquals(0, bucket.requestCount)
    }

    @Test fun reusedAndBusyFilesArePolledByRoomWithoutUploading() = runBlocking {
        server.enqueue(state("missing"))
        server.enqueue(plan("""{"sha256":"$hash","action":"wait","retry_after_ms":10}"""))
        server.enqueue(state("missing"))
        server.enqueue(plan("""{"sha256":"$hash","action":"reuse"}"""))
        server.enqueue(state("available", true))
        server.enqueue(published())
        client().shareMods(room, listOf(payload()))
        assertEquals(0, bucket.requestCount)
        assertEquals(listOf("/api/v1/capabilities", "$prefix/manifest", "$prefix/upload-plan", "$prefix/sync",
            "$prefix/upload-plan", "$prefix/sync", "$prefix/publish"), List(7) { server.next().path })
    }

    private fun ready(mods: List<NetworkModDescriptor> = listOf(mod)) = response(
        """{"manifest_id":"v1","room_status":"ready","host_units_checksum":123,"mods":[${mods.joinToString(",") { """{"name":"${it.name}","size":${it.payloadSize},"sha256":"${it.normalizedSha256}"}""" }}]}""",
    )
    private fun source(role: String, path: String, expires: String = "") =
        """{"source_id":"$role-id","route_id":"$route","role":"$role","method":"GET","url":"${bucket.local(path)}","expires_at":"$expires"}"""
    private fun item(
        descriptor: NetworkModDescriptor = mod,
        cache: String = "/cache",
        origin: String = "/origin",
        report: Boolean = false,
        expires: String = "",
    ): String {
        val sources = listOfNotNull(cache.takeIf { it.isNotEmpty() }?.let { source("cache", it) },
            origin.takeIf { it.isNotEmpty() }?.let { source("origin", it, expires) })
        return """{"sha256":"${descriptor.sha256}","size":${descriptor.payloadSize},"transfer_id":"transfer","report_enabled":$report,"sources":[${sources.joinToString(",")}]}"""
    }
    private fun plan(vararg items: String) = response("""{"manifest_id":"v1","items":[${items.joinToString(",")}] }""")
    private fun half() = response("abcdefgh").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
    private fun rest(text: String = "efgh") = response(text, 206).setHeader("Content-Range", "bytes 4-7/8")
    private suspend fun ModSyncClient.getFile() = downloadFileToWithStages(hash, 8, target, "demo")

    @Test fun r2NeedsTenConsecutiveSlowSecondsAndExactlyOneMiBResetsIt() {
        val clock = R2SpeedWindow(0)
        fun tick(second: Long, bytes: Int = 0) = clock.slow(bytes, TimeUnit.SECONDS.toNanos(second))
        val mib = 1024 * 1024
        for (second in 0L..8L) assertFalse(tick(second, mib - 1))
        assertFalse(tick(9, mib / 2))
        assertFalse(tick(9, mib / 2))
        for (second in 10L..19L) assertFalse(tick(second, 4096))
        assertTrue(tick(20))
    }

    @Test fun slowCacheSwitchesDuringBlockedReadAndNextFileRetriesR2() = runBlocking {
        server.enqueue(ready())
        server.enqueue(plan(item(report = true)))
        server.enqueue(response("{}"))
        // Each byte beats the 8s idle timeout. At 10s we are waiting for byte 3, due at 12s.
        bucket.enqueue(response("abcdefgh").throttleBody(1, 6, TimeUnit.SECONDS))
        bucket.enqueue(response("cdefgh", 206).setHeader("Content-Range", "bytes 2-7/8"))
        val c = assertNotNull(client().locateManifest("demo")).client
        val stages = mutableListOf<ModTransferStage>()
        withTimeout(14_000) {
            val result = c.downloadFileToWithStages(hash, 8, target, "demo", onStage = stages::add)
            assertEquals("abcdefgh", result.readText())
        }
        assertEquals(listOf(ModTransferStage.DOWNLOADING_R2, ModTransferStage.SLOW_R2_TO_RAINYUN), stages)
        assertEquals("/cache", bucket.next().path)
        val resume = bucket.next()
        assertEquals("/origin", resume.path)
        assertEquals("bytes=2-", resume.getHeader("Range"))
        val events = List(4) { server.next() }.last().json().getValue("events").jsonArray
        assertEquals("slow_download", events[0].jsonObject.getValue("reason").jsonPrimitive.content)
        assertEquals(2L, events[0].jsonObject.getValue("bytes").jsonPrimitive.long)
        assertEquals(6L, events[1].jsonObject.getValue("bytes").jsonPrimitive.long)
        assertEquals("cache-id", events[1].jsonObject.getValue("fallback_from").jsonPrimitive.content)
        target.delete()
        server.enqueue(plan(item()))
        bucket.enqueue(response("abcdefgh"))
        assertEquals("abcdefgh", c.getFile().readText())
        assertEquals("/cache", bucket.next().path)
    }

    @Test fun preparingRoomCanBeFoundAndResumedWithAnonymousRangeAndNonblockingReports() = runBlocking {
        server.enqueue(response("""{"manifest_id":"v1","room_status":"preparing"}"""))
        server.enqueue(ready())
        server.enqueue(plan(item(report = true)))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        bucket.enqueue(half())
        bucket.enqueue(rest())
        val decorated = http.newBuilder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("Cookie", "private").header("X-Secret", "private").build())
        }.build()
        val found = assertNotNull(client(decorated).locateManifest("demo"))
        assertTrue(found.manifest.isPreparing)
        assertTrue(found.manifest.mods.isEmpty())
        assertTrue(assertNotNull(found.client.fetchManifest("demo")).isReady)
        withTimeout(2000) { found.client.getFile() }
        assertEquals("abcdefgh", target.readText())
        assertEquals(2, bucket.requestCount)
        val primary = bucket.next()
        val backup = bucket.next()
        primary.anonymous(); backup.anonymous()
        assertEquals("/cache", primary.path)
        assertEquals("/origin", backup.path)
        assertEquals("bytes=4-", backup.getHeader("Range"))
        val calls = List(5) { server.next() }
        calls.forEach { it.anonymous() }
        assertEquals(listOf("/api/v1/capabilities", prefix, prefix, "$prefix/download-plan", "$SYNC_V2/reports"), calls.map { it.path })
        val events = calls.last().json()["events"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("interrupted", "success"), events.map { it.getValue("outcome").jsonPrimitive.content })
        assertEquals(listOf(4L, 4L), events.map { it.getValue("bytes").jsonPrimitive.long })
        assertEquals("cache-id", events.last().getValue("fallback_from").jsonPrimitive.content)
        assertEquals(2, events.map { it["event_id"] }.distinct().size)
    }

    @Test fun corruptMixedBytesRestartOnceFromOriginOnly() = runBlocking {
        server.enqueue(ready()); server.enqueue(plan(item()))
        bucket.enqueue(half()); bucket.enqueue(rest("bad!")); bucket.enqueue(response("abcdefgh"))
        val c = assertNotNull(client().locateManifest("demo")).client
        assertEquals("abcdefgh", c.getFile().readText())
        val requests = List(3) { bucket.next() }
        assertEquals(listOf("/cache", "/origin", "/origin"), requests.map { it.path })
        assertEquals(listOf(null, "bytes=4-", null), requests.map { it.getHeader("Range") })
    }

    @Test fun expiredBackupRenewsOnlyFailedFileAndIgnoresCacheOnRenewal() = runBlocking {
        server.enqueue(ready())
        server.enqueue(plan(item(expires = "2000-01-01T00:00:00Z")))
        server.enqueue(plan(item(origin = "/renewed")))
        bucket.enqueue(half()); bucket.enqueue(response("abcdefgh"))
        val c = assertNotNull(client().locateManifest("demo")).client
        assertEquals("abcdefgh", c.getFile().readText())
        assertEquals("/cache", bucket.next().path)
        val retry = bucket.next()
        assertEquals("/renewed", retry.path)
        assertEquals("bytes=4-", retry.getHeader("Range"))
        val refresh = List(4) { server.next() }.last().json()
        assertEquals(listOf(hash), refresh["hashes"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun expiredOriginCanResumeFromTheOnlyCacheOnTheRenewedPlan() = runBlocking {
        server.enqueue(ready())
        server.enqueue(plan(item()))
        server.enqueue(plan(item(cache = "/only-cache", origin = "")))
        bucket.enqueue(response("", 404))
        bucket.enqueue(response("", 403))
        bucket.enqueue(rest())
        val found = assertNotNull(client().locateManifest("demo"))
        val part = ModDownloadCheckpoint.file(temp, server.local(""), "demo", "v1", hash, 8)
        part.writeText("abcd")
        var stored = ""
        found.client.downloadMods("demo", found.manifest, listOf(mod), temp, { _, f -> stored = f.readText() }) { _, _, _, _ -> }
        assertEquals("abcdefgh", stored)
        val attempts = List(3) { bucket.next() }
        assertEquals(listOf("/cache", "/origin", "/only-cache"), attempts.map { it.path })
        assertTrue(attempts.all { it.getHeader("Range") == "bytes=4-" })
        assertTrue(temp.listFiles().orEmpty().isEmpty())
    }

    @Test fun unsatisfiedRangeResetsAndInvalidRangeIsNeverPublished() = runBlocking {
        server.enqueue(ready()); server.enqueue(plan(item()))
        bucket.enqueue(half()); bucket.enqueue(response("", 416)); bucket.enqueue(response("abcdefgh"))
        val c = assertNotNull(client().locateManifest("demo")).client
        assertEquals("abcdefgh", c.getFile().readText())
        assertEquals(listOf(null, "bytes=4-", null), List(3) { bucket.next().getHeader("Range") })
        target.delete()
        server.enqueue(plan(item(cache = "")))
        bucket.enqueue(rest())
        assertFailsWith<ModSyncException> { c.getFile() }
        assertFalse(target.exists())
    }

    @Test fun notFoundOnlyAffectsOneObjectAndRoutesResetAfterNetworkChangeOrCooldown() = runBlocking {
        server.enqueue(ready()); repeat(4) { server.enqueue(plan(item())) }
        bucket.enqueue(response("", 404)); bucket.enqueue(response("abcdefgh"))
        bucket.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        repeat(3) { bucket.enqueue(response("abcdefgh")) }
        var network = 1L
        val c = assertNotNull(client().locateManifest("demo") { network }).client
        repeat(4) { index ->
            if (index == 3) network++
            withTimeout(5500) { assertEquals("abcdefgh", c.getFile().readText()) }
            target.delete()
        }
        assertEquals(listOf("/cache", "/origin", "/cache", "/origin", "/origin", "/cache"), List(6) { bucket.next().path })
        var now = 0L
        val routes = ModCacheRoutes { now }
        assertNotNull(routes.acquire(network, route)).offline()
        assertNull(routes.acquire(network, route))
        now += TimeUnit.MINUTES.toNanos(5)
        assertNotNull(routes.acquire(network, route)).release()
    }

    @Test fun onlyOneCacheProbeRunsAndOriginOnlyFileDoesNotWaitForIt() = runBlocking {
        val other = NetworkModDescriptor.fromBytes("other", "other".toByteArray())
        val direct = NetworkModDescriptor.fromBytes("direct", "direct".toByteArray())
        val mods = listOf(mod, other, direct, mod.copy(name = "alias"))
        server.enqueue(ready(mods))
        server.enqueue(plan(item(), item(other, "/cache2", "/origin2"), item(direct, "", "/direct")))
        val cacheRequests = java.util.concurrent.atomic.AtomicInteger()
        val directReady = CompletableDeferred<Unit>()
        val cacheStarted = CompletableDeferred<Unit>()
        val stored = mutableMapOf<String, String>()
        bucket.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/direct" -> response("direct")
                "/origin" -> response("abcdefgh")
                "/origin2" -> response("other")
                else -> {
                    cacheRequests.incrementAndGet()
                    cacheStarted.complete(Unit)
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                }
            }
        }
        val room = assertNotNull(client().locateManifest("demo"))
        val job = async {
            room.client.downloadMods("demo", room.manifest, mods, temp, { file, data ->
                stored[file.name] = data.readText()
                if (file == direct) directReady.complete(Unit)
            }) { _, _, _, _ -> }
        }
        withTimeout(2000) { cacheStarted.await(); directReady.await() }
        assertFalse(job.isCompleted)
        withTimeout(5000) { job.await() }
        assertEquals(1, cacheRequests.get())
        assertEquals(4, bucket.requestCount)
        assertEquals(mapOf("demo" to "abcdefgh", "alias" to "abcdefgh", "other" to "other", "direct" to "direct"), stored)
        assertEquals(3, List(3) { server.next() }.last().json()["hashes"]!!.jsonArray.size)
        assertTrue(temp.listFiles().orEmpty().isEmpty())
    }

    @Test fun cancelledFirstProbeFreesWaitersAndDoesNotStartBackup() = runBlocking {
        server.enqueue(ready()); server.enqueue(plan(item())); server.enqueue(plan(item()))
        bucket.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        bucket.enqueue(response("abcdefgh"))
        val c = assertNotNull(client().locateManifest("demo")).client
        val downloading = launch { c.getFile() }
        withContext(Dispatchers.IO) { assertEquals("/cache", bucket.next().path) }
        withTimeout(1500) { downloading.cancelAndJoin() }
        assertFalse(target.exists())
        assertEquals(1, bucket.requestCount)
        withTimeout(1500) { assertEquals("abcdefgh", c.getFile().readText()) }
        assertEquals("/cache", bucket.next().path)
    }

    private fun interruptedTransfer() {
        server.enqueue(ready())
        server.enqueue(plan(item()))
        bucket.enqueue(half())
        repeat(2) { bucket.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) }
    }

    @Test fun repeatedDisconnectReportsRespectTheServerLimitWithoutReplayingEvents() {
        val received = mutableListOf<List<DownloadEvent>>()
        val reports = DownloadReports { received.add(it) }
        repeat(129) {
            reports.add(DownloadEvent("t", "source", "interrupted", 1, 200, 100, "stream_interrupted", "", "e$it"))
        }
        assertEquals(listOf(64, 64), received.map { it.size })
        reports.flush()
        reports.flush()
        assertEquals(listOf(64, 64, 1), received.map { it.size })
        assertEquals(List(129) { "e$it" }, received.flatten().map { it.event })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aSecondOutageAfterMinutesOfProgressGetsANewRetryWindow() = runTest {
        var bytes = 12L
        val waiting = mutableListOf<Long>()
        val result = withDownloadRecovery(
            onWaiting = { waiting += testScheduler.currentTime },
            downloaded = { bytes },
            nanoTime = { TimeUnit.MILLISECONDS.toNanos(testScheduler.currentTime) },
        ) { retry ->
            if (!retry) throw DownloadDisconnected(java.io.IOException())
            if (bytes == 12L) {
                delay(180_000)
                bytes += 64L * 1024 * 1024
                throw DownloadDisconnected(java.io.IOException())
            }
            testScheduler.currentTime
        }
        assertEquals(listOf(0L, 182_000L), waiting)
        assertEquals(184_000L, result)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun reconnectsThatOnlyReplayOldBytesCannotExtendTheOfflineWindow() = runTest {
        var bytes = 8192L
        var attempts = 0
        assertFailsWith<DownloadDisconnected> {
            withDownloadRecovery<Unit>(
                onWaiting = {},
                downloaded = { bytes },
                nanoTime = { TimeUnit.MILLISECONDS.toNanos(testScheduler.currentTime) },
            ) {
                bytes = if (++attempts % 2 == 0) 4096L else 8192L
                check(attempts < 20)
                throw DownloadDisconnected(java.io.IOException())
            }
        }
        assertEquals(114_000L, testScheduler.currentTime)
    }

    @Test fun outageRenewsSameManifestAndContinuesFromDisk() = runBlocking {
        interruptedTransfer()
        server.enqueue(plan(item(cache = "", origin = "/reconnected")))
        bucket.enqueue(rest())
        val found = assertNotNull(client().locateManifest("demo"))
        val seen = mutableSetOf<ModTransferStage>()
        var stored = ""
        withTimeout(10_000) {
            found.client.downloadMods("demo", found.manifest, listOf(mod), temp, { _, file -> stored = file.readText() }) {
                _, _, _, stage -> stage?.let(seen::add)
            }
        }
        assertTrue(ModTransferStage.WAITING_NETWORK in seen)
        assertTrue(ModTransferStage.RESUMING_RAINYUN in seen)
        assertEquals("abcdefgh", stored)
        val resumed = List(4) { bucket.next() }.last()
        assertEquals("/reconnected", resumed.path)
        assertEquals("bytes=4-", resumed.getHeader("Range"))
        assertTrue(temp.listFiles().orEmpty().isEmpty())
    }

    @Test fun stoppingOfflinePreventsRetriesAndANewClientCanResume() = runBlocking {
        interruptedTransfer()
        val found = assertNotNull(client().locateManifest("demo"))
        val waiting = CompletableDeferred<Unit>()
        val active = launch {
            found.client.downloadMods("demo", found.manifest, listOf(mod), temp, { _, _ -> fail("incomplete") }) {
                _, _, _, stage -> if (stage == ModTransferStage.WAITING_NETWORK) waiting.complete(Unit)
            }
        }
        withTimeout(6000) { waiting.await(); active.cancelAndJoin() }
        assertEquals("abcd", temp.listFiles().orEmpty().single().readText())
        assertEquals(3, bucket.requestCount)
        server.enqueue(response(caps)); server.enqueue(ready()); server.enqueue(plan(item(cache = "")))
        bucket.enqueue(rest())
        val other = assertNotNull(client().locateManifest("demo"))
        var stored = ""
        other.client.downloadMods("demo", other.manifest, listOf(mod), temp, { _, file -> stored = file.readText() }) { _, _, _, _ -> }
        assertEquals("abcdefgh", stored)
        assertEquals("bytes=4-", List(4) { bucket.next() }.last().getHeader("Range"))
        assertTrue(temp.listFiles().orEmpty().isEmpty())
    }

    @Test fun changedManifestWhileOfflineRejectsAndRemovesPartialFile() = runBlocking {
        interruptedTransfer()
        server.enqueue(response("""{"manifest_id":"changed","items":[${item()}]}"""))
        val found = assertNotNull(client().locateManifest("demo"))
        val failure = assertFailsWith<ModSyncException> {
            withTimeout(10_000) {
                found.client.downloadMods("demo", found.manifest, listOf(mod), temp, { _, _ -> fail("stale") }) { _, _, _, _ -> }
            }
        }
        assertEquals(409, failure.statusCode)
        assertEquals(3, bucket.requestCount)
        assertTrue(temp.listFiles().orEmpty().isEmpty())
    }

    @Test fun hostUpdateBetweenBatchesStopsTheOldPlanAndRequiresTheNewManifest() = runBlocking {
        val old = List(4) { NetworkModDescriptor.fromBytes("mod-$it", "old-$it".toByteArray()) }
        val replacement = NetworkModDescriptor.fromBytes("mod-3", "new".toByteArray())
        server.enqueue(ready(old))
        server.enqueue(plan(*old.take(3).mapIndexed { i, file -> item(file, "", "/old-$i") }.toTypedArray()))
        server.enqueue(response("""{"code":"manifest_changed"}""", 409))
        server.enqueue(response("""{"manifest_id":"v2","room_status":"ready","mods":[{"name":"mod-3","size":3,"sha256":"${replacement.sha256}"}]}"""))
        server.enqueue(response("""{"manifest_id":"v2","items":[${item(replacement, "", "/new")}]}"""))
        bucket.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = response(request.path!!.removePrefix("/"))
        }
        val found = assertNotNull(client().locateManifest("demo"))
        val stored = mutableListOf<NetworkModDescriptor>()
        val store: (NetworkModDescriptor, File) -> Unit = { descriptor, data ->
            assertTrue(descriptor.matches(data))
            stored += descriptor
        }
        val error = assertFailsWith<ModSyncException> {
            found.client.downloadMods("demo", found.manifest, old, temp, store) { _, _, _, _ -> }
        }
        assertEquals(409, error.statusCode)
        assertEquals("manifest_changed", error.message)
        assertEquals(old.take(3).toSet(), stored.toSet())
        assertEquals(3, bucket.requestCount)
        val updated = assertNotNull(found.client.fetchManifest("demo"))
        val stale = assertFailsWith<ModSyncException> {
            found.client.downloadMods("demo", found.manifest, old, temp, store) { _, _, _, _ -> }
        }
        assertEquals(409, stale.statusCode)
        found.client.downloadMods("demo", updated, updated.mods.map { it.toNetwork() }, temp, store) { _, _, _, _ -> }
        assertEquals(replacement, stored.last())
        assertEquals(4, bucket.requestCount)
        assertTrue(temp.listFiles().orEmpty().isEmpty())
    }

    @Test fun corruptedCheckpointIsNeverStoredAndExpiredCheckpointsArePruned() = runBlocking {
        val saved = ModDownloadCheckpoint.file(temp, server.local(""), "demo", "v1", hash, 8)
        val old = ModDownloadCheckpoint.file(temp, server.local(""), "demo", "old", hash, 8)
        val unrelated = File(temp, "other.part").apply { writeText("keep") }
        saved.writeText("bad!")
        old.writeText("abcd")
        assertTrue(old.setLastModified(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)))
        server.enqueue(ready()); server.enqueue(plan(item(cache = "")))
        bucket.enqueue(rest()); bucket.enqueue(response("abcdefgh"))
        val found = assertNotNull(client().locateManifest("demo"))
        val stored = mutableListOf<String>()
        found.client.downloadMods("demo", found.manifest, listOf(mod), temp, { _, f -> stored.add(f.readText()) }) { _, _, _, _ -> }
        assertEquals(listOf("abcdefgh"), stored)
        assertEquals("bytes=4-", bucket.next().getHeader("Range"))
        assertNull(bucket.next().getHeader("Range"))
        assertEquals(listOf(unrelated), temp.listFiles().orEmpty().toList())
    }

    @Test fun stalePlanNeverWritesBytesAndOriginOnlyWorksAfterManifestRefresh() = runBlocking {
        server.enqueue(ready())
        server.enqueue(response("""{"manifest_id":"different","items":[${item()}]}"""))
        server.enqueue(ready())
        server.enqueue(plan(item(cache = "")))
        bucket.enqueue(response("abcdefgh"))
        val c = assertNotNull(client().locateManifest("demo")).client
        assertEquals(409, assertFailsWith<ModSyncException> { c.getFile() }.statusCode)
        assertEquals(0, bucket.requestCount)
        assertFalse(target.exists())
        assertTrue(assertNotNull(c.fetchManifest("demo")).isReady)
        assertEquals("abcdefgh", c.getFile().readText())
        assertEquals("/origin", bucket.next().path)
    }

    @Test fun verifiedOriginalCanPublishWithoutAnyStorageRequests() = runBlocking {
        server.enqueue(state("available", true))
        server.enqueue(published())
        client().shareMods(room, listOf(payload()))
        assertEquals(0, bucket.requestCount)
        assertEquals(listOf("/api/v1/capabilities", "$prefix/manifest", "$prefix/publish"), List(3) { server.next().path })
    }

    @Test fun guestWithNoBackupRefreshesBeforeReusingACoolingCache() = runBlocking {
        val routes = ModCacheRoutes()
        assertNotNull(routes.acquire(1L, route)).offline()
        val relay = ModDownloadPlan(server.local(""), SyncCapabilities(), http, http, { 1L }, routes)
        server.enqueue(plan(item(origin = "")))
        server.enqueue(plan(item(cache = "/cache2", origin = "")))
        bucket.enqueue(response("abcdefgh"))
        // 先完成公开能力探测，然后用本次测试隔离的线路状态执行计划。
        assertTrue(http.newCall(okhttp3.Request.Builder().url(server.local("/api/v1/capabilities")).build()).execute().use { it.isSuccessful })
        val initial = relay.plan("demo", "v1", listOf(hash)).getValue(hash)
        PlannedDownload(relay, "demo", "v1", hash, 8, {}, {}).download(initial, target)
        assertEquals("abcdefgh", target.readText())
        assertEquals("/cache2", bucket.next().path)
        assertEquals(3, server.requestCount)
    }
}
