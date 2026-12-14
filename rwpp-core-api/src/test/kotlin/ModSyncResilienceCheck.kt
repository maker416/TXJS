/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.rwpp.game.mod.ModPayload
import io.github.rwpp.game.mod.NetworkModDescriptor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/** Explicit, local-only integration check. Use the same guest API and on-disk checkpoints as the room UI. */
object ModSyncResilienceCheck {
    private const val MIB = 1024 * 1024
    private const val CUT = 25L * MIB + 37
    private const val STOPPED_OFFLINE = 23
    private const val ROOM = "local"
    private const val PREFIX = "$SYNC_V2/rooms/$ROOM"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isNotEmpty()) {
            // Exit the isolated worker during a live download, bypassing coroutine and file cleanup.
            require(args.size == 3 && args[0] in setOf("interrupt", "resume"))
            val base = "http://127.0.0.1:${args[1].toInt()}"
            receive(base, File(args[2]), args[0] == "interrupt")
            exitProcess(0)
        }
        val root = Files.createTempDirectory("txjs-resilience-").toFile()
        try {
            val large = transferSample(root, 100 * MIB, "large")
            for (mode in listOf(Mode.OUTAGE, Mode.RESTART)) {
                val dir = File(root, mode.name).apply { check(mkdir()) }
                Fixture(mode, listOf(large)).use { server ->
                    if (mode == Mode.RESTART) {
                        worker("interrupt", server.port, dir, STOPPED_OFFLINE)
                        val part = dir.listFiles()!!.single()
                        check(part.extension == "part" && part.length() == CUT)
                        worker("resume", server.port, dir, 0)
                    } else {
                        val stages = receive(server.base, dir)
                        check(ModTransferStage.WAITING_NETWORK in stages)
                        check(ModTransferStage.RESUMING_RAINYUN in stages)
                    }
                    server.verifyRecovery()
                }
                check(dir.listFiles()!!.isEmpty())
            }
            val files = List(32) { i ->
                val size = if (i < 4) 6 * MIB else (i % 8 + 1) * MIB / 2
                transferSample(root, size, "batch-$i")
            }
            val dir = File(root, "mixed").apply { check(mkdir()) }
            Fixture(Mode.MIXED, files).use { server ->
                val stages = receive(server.base, dir)
                check(ModTransferStage.SLOW_R2_TO_RAINYUN in stages)
                server.verifyMixed()
            }
            check(dir.listFiles()!!.isEmpty())
        } finally {
            check(root.deleteRecursively())
        }
        exitProcess(0)
    }

    private fun worker(mode: String, port: Int, dir: File, expected: Int) {
        val java = File(System.getProperty("java.home"), "bin/java")
        val child = ProcessBuilder(java.path, "-Xmx96m", "-cp", System.getProperty("java.class.path"),
            ModSyncResilienceCheck::class.java.name, mode, port.toString(), dir.absolutePath)
            .inheritIO().start()
        try {
            check(child.waitFor(45, TimeUnit.SECONDS)) { "Client timed out during $mode" }
            check(child.exitValue() == expected) { "$mode exited with ${child.exitValue()}" }
        } finally {
            if (child.isAlive) child.destroyForcibly().waitFor()
        }
    }

    private fun receive(base: String, dir: File, interrupt: Boolean = false): List<ModTransferStage> = runBlocking {
        val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false).build()
        try {
            withTimeout(45_000) {
                val found = checkNotNull(ModSyncClient(listOf(base), http).locateManifest(ROOM))
                val mods = found.manifest.mods.map { it.toNetwork() }
                val saved = mutableSetOf<NetworkModDescriptor>()
                val stages = mutableListOf<ModTransferStage>()
                var previous = 0
                found.client.downloadMods(ROOM, found.manifest, mods, dir, { descriptor, file ->
                    check(descriptor.matches(file) && saved.add(descriptor))
                }) { _, done, fraction, stage ->
                    check(done in previous until mods.size && fraction in 0f..1f)
                    previous = done
                    if (stage != null && stage != stages.lastOrNull()) stages += stage
                    if (interrupt && stage == ModTransferStage.WAITING_NETWORK) exitProcess(STOPPED_OFFLINE)
                }
                check(saved.size == mods.size && saved == mods.toSet())
                println("VERIFIED files=${saved.size} hash=SHA256 heapLimit=${Runtime.getRuntime().maxMemory()}")
                stages
            }
        } finally {
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }

    private enum class Mode { OUTAGE, RESTART, MIXED }

    private class Fixture(val mode: Mode, val files: List<ModPayload>) : AutoCloseable {
        private val pool = Executors.newFixedThreadPool(12)
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val base = "http://127.0.0.1:$port"
        private val plans = AtomicInteger()
        private val byHash = files.mapIndexed { i, file -> file.descriptor.sha256 to i }.toMap()
        private val mods = files.map { it.descriptor } + if (mode == Mode.MIXED)
            List(4) { files[it].descriptor.copy(name = "alias-$it.rwmod") } else emptyList()
        private val downloads = ConcurrentLinkedQueue<Triple<Int, String, Long>>()
        private val events = ConcurrentLinkedQueue<DownloadEvent>()
        private val failures = ConcurrentLinkedQueue<Throwable>()
        private val reports = CountDownLatch(files.size)
        private val slowStarts = CountDownLatch(4)
        private val resumes = CountDownLatch(4)

        init {
            server.executor = pool
            server.createContext("/") { call ->
                try {
                    call.use { handle(it) }
                } catch (e: Throwable) {
                    failures.add(e)
                }
            }
            server.start()
        }

        private fun HttpExchange.json(body: String) {
            val bytes = body.toByteArray()
            sendResponseHeaders(200, bytes.size.toLong())
            responseBody.use { it.write(bytes) }
        }

        private fun handle(call: HttpExchange) = with(call) {
            check(listOf("X-App-Key", "Authorization", "X-Secret", "Cookie").none { requestHeaders.containsKey(it) })
            val body = requestBody.bufferedReader().use { it.readText() }
            when (val path = requestURI.path) {
                "/api/v1/capabilities" -> json("""{"mod_sync":{"api_versions":[2],"max_parallel_downloads":4}}""")
                PREFIX -> json(syncJson.encodeToString(PublishedRoom("v1", "ready", mods = mods.map { it.toSync() })))
                "$PREFIX/download-plan" -> {
                    val request = syncJson.parseToJsonElement(body).jsonObject
                    check(request.getValue("manifest_id").jsonPrimitive.content == "v1")
                    val hashes = request.getValue("hashes").jsonArray.map { it.jsonPrimitive.content }
                    check(hashes.size in 1..4 && hashes.distinct() == hashes)
                    val plan = plans.incrementAndGet()
                    // Keep the control plane offline across all three attempts of the first renewal.
                    if (mode == Mode.OUTAGE && plan in 2..4) return@with
                    val items = hashes.map { hash -> item(byHash.getValue(hash), plan) }
                    json("""{"manifest_id":"v1","items":${syncJson.encodeToString(items)}}""")
                }
                "$SYNC_V2/reports" -> {
                    val batch = syncJson.decodeFromString<Map<String, List<DownloadEvent>>>(body).getValue("events")
                    events.addAll(batch)
                    json("""{"accepted":${batch.size}}""")
                    reports.countDown()
                }
                else -> serve(call, path)
            }
        }

        private fun item(i: Int, plan: Int): PlannedFile {
            val file = files[i].descriptor
            val roles = when {
                mode == Mode.OUTAGE && plan > 1 -> listOf("origin")
                mode == Mode.MIXED && i >= 4 && i % 4 == 0 -> listOf("origin")
                mode == Mode.MIXED && i >= 4 && i % 4 == 1 -> listOf("cache")
                else -> listOf("cache", "origin")
            }
            val sources = roles.map { role ->
                PlannedSource("$role-$i", role, "route-$port-$role", "GET", "$base/$role/$i/$plan")
            }
            return PlannedFile(file.sha256, file.payloadSize, "file-$i", true, sources)
        }

        private fun serve(call: HttpExchange, path: String) = with(call) {
            val (role, index, generation) = path.trimStart('/').split('/')
            val i = index.toInt()
            val file = files[i].file
            val range = requestHeaders.getFirst("Range")
            val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toLong() ?: 0L
            check(range == null || range == "bytes=$start-" && start in 1 until file.length())
            downloads.add(Triple(i, role, start))
            if (mode != Mode.MIXED && generation == "1") {
                // R2 drops after a non-aligned prefix. Both origin attempts close without a response.
                if (role == "cache") {
                    sendResponseHeaders(200, 0)
                    responseBody.use { out ->
                        file.inputStream().use { input -> input.transferPrefix(out, CUT) }
                    }
                }
                return@with
            }
            if (start > 0) responseHeaders.add("Content-Range", "bytes $start-${file.length() - 1}/${file.length()}")
            sendResponseHeaders(if (start > 0) 206 else 200, file.length() - start)
            file.inputStream().use { input ->
                input.skipNBytes(start)
                if (mode == Mode.MIXED && i < 4) {
                    if (role == "cache") {
                        // Keep each socket busy below the speed threshold, then block until the fallback.
                        val out = responseBody
                        out.write(input.readNBytes(65536))
                        out.flush()
                        slowStarts.countDown()
                        check(slowStarts.await(3, TimeUnit.SECONDS))
                        repeat(8) {
                            Thread.sleep(1000)
                            out.write(input.readNBytes(65536))
                            out.flush()
                        }
                        check(resumes.await(7, TimeUnit.SECONDS))
                        return@with
                    }
                    resumes.countDown()
                    check(resumes.await(5, TimeUnit.SECONDS))
                }
                responseBody.use { input.copyTo(it, 65536) }
            }
        }

        private fun java.io.InputStream.transferPrefix(out: java.io.OutputStream, size: Long) {
            val buf = ByteArray(65536)
            var left = size
            while (left > 0) {
                val count = read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                check(count > 0)
                out.write(buf, 0, count)
                left -= count
            }
        }

        fun verifyRecovery() {
            val restarting = mode == Mode.RESTART
            val role = if (restarting) "cache" else "origin"
            check(plans.get() == if (restarting) 2 else 5) { "Unexpected plan count: $plans" }
            check(downloads.toList() == listOf(Triple(0, "cache", 0L), Triple(0, "origin", CUT),
                Triple(0, "origin", CUT), Triple(0, role, CUT))) { "Wrong offsets: $downloads" }
            println("PASS $mode plans=$plans offset=$CUT resumedFrom=$role remaining=${files.single().file.length() - CUT}")
        }

        fun verifyMixed() {
            check(reports.await(5, TimeUnit.SECONDS)) { "Missing ${reports.count} reports" }
            check(plans.get() == 8 && downloads.size == 36 && events.size == 36)
            val times = mutableListOf<Long>()
            for ((i, file) in files.withIndex()) {
                val attempts = events.filter { it.transfer == "file-$i" }
                val requests = downloads.filter { it.first == i }
                check(attempts.sumOf { it.bytes } == file.file.length() && attempts.last().outcome == "success")
                if (i < 4) {
                    val prefix = 9 * 65536L
                    check(requests == listOf(Triple(i, "cache", 0L), Triple(i, "origin", prefix)))
                    val (cache, origin) = attempts
                    check(cache.reason == "slow_download" && cache.outcome == "interrupted" && cache.bytes == prefix)
                    check(cache.duration in 10000L..14999L)
                    check(origin.status == 206 && origin.from == cache.source && origin.source == "origin-$i")
                    times += cache.duration
                } else {
                    val role = if (i % 4 == 0) "origin" else "cache"
                    check(requests.single() == Triple(i, role, 0L) && attempts.single().source == "$role-$i")
                }
            }
            val cache = events.filter { it.source.startsWith("cache-") }.sumOf { it.bytes }
            val origin = events.sumOf { it.bytes } - cache
            println("PASS MIXED mods=${mods.size} unique=${files.size} plans=$plans transfers=${events.size} " +
                "slowMs=$times r2=$cache origin=$origin fallback=${events.filter { it.status == 206 }.sumOf { it.bytes }}")
        }

        override fun close() {
            server.stop(0)
            pool.shutdownNow()
            check(pool.awaitTermination(5, TimeUnit.SECONDS))
            failures.peek()?.let { throw AssertionError("Fixture failed", it) }
        }
    }
}
