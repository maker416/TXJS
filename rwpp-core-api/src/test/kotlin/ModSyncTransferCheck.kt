/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import io.github.rwpp.game.mod.ModPayload
import io.github.rwpp.game.mod.NetworkModDescriptor
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Random
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

// Two STORED entries, no compression or whole-file arrays. The ZIP is exactly the target size.
internal fun transferSample(dir: File, size: Int, name: String): ModPayload {
    val file = File(dir, "$name.rwmod")
    val info = "[mod]\ntitle: TXJS transfer check $name\ndescription: ${UUID.randomUUID()}\n".toByteArray()
    val block = ByteArray(65536).also { Random().nextBytes(it) }
    val metadata = "mod-info.txt"
    val padding = "sample.bin"
    val length = size - info.size - 22 - 2 * (30 + 46 + metadata.length + padding.length)
    val digest = MessageDigest.getInstance("SHA-256")
    ZipOutputStream(DigestOutputStream(file.outputStream().buffered(), digest)).use { zip ->
        fun entry(path: String, data: ByteArray, count: Int) {
            val crc32 = CRC32()
            for (pos in 0 until count step data.size) crc32.update(data, 0, minOf(count - pos, data.size))
            zip.putNextEntry(ZipEntry(path).apply {
                method = ZipEntry.STORED
                this.size = count.toLong()
                crc = crc32.value
            })
            for (pos in 0 until count step data.size) zip.write(data, 0, minOf(count - pos, data.size))
            zip.closeEntry()
        }
        entry(metadata, info, info.size)
        entry(padding, block, length)
    }
    check(file.length() == size.toLong())
    val hash = digest.digest().joinToString("") { "%02x".format(it) }
    return ModPayload(NetworkModDescriptor(file.name, file.length(), hash), file)
}

/** Explicitly invoked by modSyncSmoke only. One random room per transfer; payloads stay on disk. */
internal class ModSyncTransferCheck(
    private val base: String, private val http: OkHttpClient,
    private val credentials: ModSyncCredentials, private val caps: SyncCapabilities,
) {
    companion object {
        val scenarios = setOf("1m", "10m", "50m", "100m", "batch", "cancel")
        private const val MIB = 1024 * 1024
        private fun now() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
    }

    private class Trace : EventListener() {
        var start = 0L
        val put = AtomicLong()
        var lastReceipt = 0L
        var publish = 0L
        var plans = 0
        var receipts = 0
        @Synchronized override fun callStart(call: Call) {
            when (call.request().url.pathSegments.last()) {
                "upload-plan" -> plans++
                "complete" -> {
                    lastReceipt = now()
                    receipts++
                }
                "publish" -> publish = now()
            }
        }
        fun print(end: Long) {
            val span = if (receipts == 1) lastReceipt - put.get() else 0L
            val verify = if (receipts > 0) publish - lastReceipt else 0L
            println("HOST plans=$plans receipts=$receipts putMs=$span uploadWindowMs=${if (receipts > 0) lastReceipt - put.get() else 0L} " +
                "waitMs=$verify publishMs=${end - publish} shareMs=${end - start}")
        }
    }

    private val downloadPlans = AtomicLong()
    private val guest = ModSyncClient(listOf(base), http.newBuilder().eventListenerFactory { call ->
        val observer = http.eventListenerFactory.create(call)
        object : EventListener() {
            override fun callStart(call: Call) {
                if (call.request().url.pathSegments.last() == "download-plan") downloadPlans.incrementAndGet()
                observer.callStart(call)
            }

            override fun responseHeadersEnd(call: Call, response: Response) = observer.responseHeadersEnd(call, response)
        }
    }.build())
    private val relay = ModDownloadPlan(base, caps, http, http, { 0L })

    suspend fun run(mode: String) {
        require(mode in scenarios)
        val dir = Files.createTempDirectory("txjs-transfer-").toFile()
        try {
            val size = when (mode) {
                "batch" -> MIB / 2
                "cancel" -> 10 * MIB
                else -> mode.dropLast(1).toInt() * MIB
            }
            val files = List(if (mode == "batch") 10 else 1) {
                val bytes = if (mode == "batch" && it == 0) 10 * MIB else size
                transferSample(dir, bytes, "smoke-$mode-$it")
            }
            println("BEGIN mode=$mode count=${files.size} bytes=${files.sumOf { it.file.length() }} maxHeap=${Runtime.getRuntime().maxMemory()}")
            room(mode, files, dir)
            val heap = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == java.lang.management.MemoryType.HEAP }
            println("DONE mode=$mode heapUsed=${ManagementFactory.getMemoryMXBean().heapMemoryUsage.used} sumHeapPoolPeaks=${heap.sumOf { it.peakUsage.used }}")
        } finally {
            check(dir.deleteRecursively())
        }
    }

    private suspend fun room(mode: String, files: List<ModPayload>, dir: File) {
        val trace = Trace()
        val host = ModSyncClient(listOf(base), http.newBuilder().eventListener(trace).build(), credentials)
        val key = "code:TX" + UUID.randomUUID().toString().replace("-", "").uppercase()
        val room = RoomRegisterRequest(key, UUID.randomUUID().toString(), "1.15", files.map { it.descriptor.toSync() }, 123)
        check(guest.locateManifest(key) == null)
        host.prepareHostUpload(originOnly = true)
        var registered = false
        try {
            trace.start = now()
            var cancelledAt = 0L
            val step = maxOf(MIB.toLong(), files.sumOf { it.file.length() } / 5)
            var next = step
            withTimeout(15 * 60_000L) {
                val sending = launch {
                    host.shareMods(room, files, { registered = true }) { _, bytes, stage ->
                        check(stage != ModTransferStage.UPLOADING_R2 && stage != ModTransferStage.SYNCING_R2)
                        if (stage == ModTransferStage.UPLOADING_RAINYUN) {
                            trace.put.compareAndSet(0, now())
                            if (mode == "cancel" && bytes in 1L until files.single().file.length()) {
                                cancelledAt = bytes
                                cancel()
                            } else if (bytes >= next) {
                                println("SENDING bytes=$bytes elapsedMs=${now() - trace.start}")
                                next += step
                            }
                        }
                    }
                }
                sending.join()
                check(sending.isCancelled == (mode == "cancel"))
            }
            val published = now()
            val located = checkNotNull(guest.locateManifest(key))
            val manifest = located.manifest
            if (mode == "cancel") {
                check(cancelledAt > 0 && trace.receipts == 0 && trace.publish == 0L && manifest.isPreparing && manifest.mods.isEmpty())
                println("PASS cancelledAt=$cancelledAt noReceipt=true notPublished=true")
                return
            }
            trace.print(published)
            check(manifest.isReady && manifest.mods == room.mods && manifest.hostUnitsChecksum == 123L)
            if (mode == "reuse") {
                check(trace.plans == 0 && trace.put.get() == 0L && trace.receipts == 0)
                println("PASS cross-room reuse count=${files.size}")
                return
            }
            check(trace.receipts == files.size && trace.plans == (files.size + caps.uploadBatch - 1) / caps.uploadBatch)
            if (mode == "batch") room("reuse", files, dir)
            transfer(key, located, files, dir, published, mode)
        } finally {
            withContext(NonCancellable) {
                cleanup(host, room, registered, mode)
            }
        }
    }

    // A network outage can outlive the normal request retry window. Check visibility after a lost DELETE reply.
    private suspend fun cleanup(host: ModSyncClient, room: RoomRegisterRequest, registered: Boolean, mode: String) {
        val deadline = now() + 10 * 60_000
        var attempts = 0
        while (true) {
            try {
                if (registered && attempts == 0 || guest.locateManifest(room.key) != null) {
                    host.unregister(room.key, room.secret)
                }
                check(guest.locateManifest(room.key) == null)
                println("PASS room cleanup mode=$mode")
                return
            } catch (e: IOException) {
                if (now() >= deadline || e is ModSyncException && e.statusCode in listOf(401, 403)) throw e
                println("RETRY cleanup mode=$mode attempt=${++attempts} cause=${e.javaClass.simpleName}")
                delay(minOf(30_000L, 2000L * attempts))
            }
        }
    }

    private suspend fun transfer(
        key: String, located: ModSyncClient.LocatedManifest, files: List<ModPayload>, dir: File, published: Long, mode: String,
    ) {
        val manifest = located.manifest
        val id = checkNotNull(manifest.manifestId)
        val hashes = manifest.mods.map { it.sha256 }
        var plans = 0
        val cached = withTimeoutOrNull(150_000) {
            val missing = hashes.toMutableSet()
            while (missing.isNotEmpty()) {
                for (chunk in missing.toList().chunked(caps.maxFiles)) {
                    val plan = relay.plan(key, id, chunk)
                    plans++
                    for ((hash, file) in plan) {
                        check(file.sources.last().role == "origin")
                        if (file.sources.first().role == "cache") missing.remove(hash)
                    }
                }
                if (plans == 1 || plans % 10 == 0) println("CACHE pending=${missing.size} seenMs=${now() - published}")
                if (missing.isNotEmpty()) delay(2000)
            }
            true
        } == true
        println("CACHE ready=$cached observedMs=${now() - published} polls=$plans")
        val saved = mutableSetOf<String>()
        val stages = linkedSetOf<ModTransferStage>()
        val began = now()
        var nextPercent = 20
        var lastSample = began
        var lastSource: ModTransferStage? = null
        val descriptors = files.map { it.descriptor }
        located.client.downloadMods(key, manifest, descriptors, dir, { expected, temp ->
            check(expected.matches(temp) && saved.add(expected.normalizedSha256))
        }) { descriptor, _, fraction, stage ->
            stage?.let(stages::add)
            // During a slow transfer a single 20% step can take several minutes.
            val time = now()
            val percent = (fraction * 100).toInt()
            if (descriptors.size == 1 && (stage != lastSource || percent >= nextPercent || time - lastSample >= 30_000)) {
                val kib = (fraction.toDouble() * descriptor.payloadSize / 1024).toLong()
                println("RECEIVING percent=$percent receivedKiB=$kib elapsedMs=${time - began} source=$stage")
                nextPercent = (percent / 20 + 1) * 20
                lastSample = time
                lastSource = stage
            }
        }
        check(saved == hashes.toSet())
        println("DOWNLOAD verified=${saved.size} totalMs=${now() - began} plans=${downloadPlans.get()} stages=$stages")
        check(downloadPlans.get() >= (hashes.size + caps.downloadBatch - 1) / caps.downloadBatch)
        check(dir.listFiles().orEmpty().none { it.name.startsWith("mod-download-") })
        if (cached && mode in setOf("10m", "batch")) {
            ModSyncSmoke.checkResume(relay, http, key, id, descriptors.first(), dir)
        }
    }
}
