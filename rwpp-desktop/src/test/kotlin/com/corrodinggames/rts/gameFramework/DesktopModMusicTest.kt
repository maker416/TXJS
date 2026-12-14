/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package com.corrodinggames.rts.gameFramework

import com.corrodinggames.rts.gameFramework.i.a as EngineModManager
import com.corrodinggames.rts.java.assignedTrack
import com.corrodinggames.rts.java.audio.a.a as AudioFile
import com.corrodinggames.rts.java.audio.lwjgl.OpenALAudio
import com.corrodinggames.rts.java.audio.lwjgl.OpenALMusic
import com.corrodinggames.rts.java.l as MusicFactory
import com.corrodinggames.rts.java.n as Player
import io.github.rwpp.desktop.impl.DesktopModSourceCache
import io.github.rwpp.game.mod.ModSourceChanges
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class DesktopModMusicTest {
    // 用真实音乐工厂、双播放器和 ZIP 流，仅替代需要本机播放设备的部分。
    private class SilentAudio : OpenALAudio() {
        lateinit var last: Track
        override fun newMusic(file: AudioFile) = Track(this, file).also { last = it }
    }

    private class Track(private val device: SilentAudio, file: AudioFile) : OpenALMusic(device, file) {
        private val input = file.a()
        var playing = false
        var released = false
        override fun read(buffer: ByteArray): Int = input.read(buffer)
        override fun play() { playing = true }
        override fun isPlaying() = playing
        override fun stop() {
            assertTrue(Thread.holdsLock(device))
            if (playing) reset()
            playing = false
        }
        override fun reset() { input.close() }
        override fun dispose() {
            assertFalse(playing)
            assertFailsWith<java.io.IOException> { input.read() }
            released = true
        }
    }

    private val audio = allocate(SilentAudio::class.java)
    private val factory = MusicFactory(audio)
    private val music = am().apply { k = factory.a(); A = factory.a() }
    private val cache = DesktopModSourceCache(
        musicManager = { music },
        invalidateResources = {},
        cacheFile = { group, _ -> File(archive.parentFile, "unused/$group") },
    )
    private lateinit var archive: File
    private lateinit var original: File
    private val path get() = archive.path + "/BGM/demo.ogg"
    private val desktop = l.aU

    @BeforeTest fun setup() {
        l.aU = true
        val root = Files.createTempDirectory("rwjs-music-").toFile().canonicalFile
        original = File(root, "original.ogg").apply { writeBytes(ByteArray(64)) }
        archive = File(root, "demo.rwmod")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("mod-info.txt"))
            zip.write("[mod]\ntitle: demo".toByteArray())
            zip.putNextEntry(ZipEntry("BGM/demo.ogg"))
            zip.write(ByteArray(64))
        }
    }

    @AfterTest fun cleanup() {
        try {
            music.k.d()
            music.A.d()
            cache.deleteWithArchiveReleased(archive) { archive.delete() }
            original.delete()
            archive.parentFile.delete()
        } finally { l.aU = desktop }
    }

    private fun queue(name: String = path, previous: Boolean = false, start: Boolean = true): Track {
        val player = (if (previous) music.A else music.k) as Player
        player.a(factory.a(name))
        player.a(name == original.path)
        if (start) player.f()
        if (previous) {
            music.B = true
            music.C = true
            music.D = 0.75f
        } else {
            music.l = true
            music.m = name
        }
        return audio.last
    }

    @Test fun disablingAndReenablingTheSameModReleasesOnlyTheOldStream() {
        val old = queue()
        assertEquals(4, old.read(ByteArray(4)))
        assertEquals(1, cache.releaseRetired(setOf(archive)))
        assertTrue(old.released)
        assertNull((music.k as Player).assignedTrack)
        assertNull(music.m)
        assertFalse(music.l)
        assertEquals(0, cache.releaseRetired(setOf(archive)))
        val next = queue()
        assertTrue(next.playing)
        assertEquals(4, next.read(ByteArray(4)))
    }

    @Test fun retiringQueuedMusicRestoresTheOriginalDuringCrossfade() {
        val fading = queue(original.path, previous = true)
        val queued = queue(start = false)
        cache.releaseRetired(setOf(archive))
        assertTrue(queued.released)
        assertTrue(fading.playing)
        assertEquals(original.path, music.m)
        assertEquals(original.path, (music.k as Player).assignedTrack)
        assertTrue(music.l && music.o)
        assertEquals(0f, music.D, "恢复上一首时应清除淡出进度，避免音量被压到零")
        assertFalse(music.n || music.B || music.C)
    }

    @Test fun retiringOnlyTheFadingTrackKeepsTheNewTrackAndItsFade() {
        val fading = queue(previous = true)
        val current = queue(original.path)
        cache.releaseRetired(setOf(archive))
        assertTrue(fading.released)
        assertTrue(current.playing)
        assertTrue(music.C && music.l)
        assertEquals(0.75f, music.D, "仅卸载旧曲目时保留当前曲目的淡入进度")
        assertFalse(music.B)
        assertEquals(original.path, music.m)
    }

    @Test fun mutedPlayersAreBothDetachedBeforeDeletionWithoutUnmuting() {
        val current = queue()
        val fading = queue(previous = true)
        music.u = true
        music.l = false
        music.B = false
        assertTrue(cache.deleteWithArchiveReleased(archive) {
            assertTrue(current.released && fading.released)
            archive.delete()
        })
        assertTrue(music.u)
        assertFalse(music.s)
    }

    @Test fun unchangedScanKeepsMusicAndExplicitReplacementDropsIt() {
        val manager = allocate(EngineModManager::class.java)
        EngineModManager::class.java.getDeclaredField("e").apply { isAccessible = true }.set(manager, arrayListOf<Any>())
        val track = queue()
        cache.afterScan(manager)
        cache.beforeScan(manager)
        assertFalse(track.released)
        ModSourceChanges.sourceChanged(archive)
        cache.beforeScan(manager)
        assertTrue(track.released)
    }

    @Test fun archiveUnlinkIsSerializedWithTheMusicThread() {
        val track = queue()
        music.unlinkMusicArchives({ it == path }) {
            assertTrue(Thread.holdsLock(music.b))
            assertTrue(track.released)
            assertFalse(Thread.holdsLock(audio))
        }
    }

    private fun <T> allocate(type: Class<T>): T {
        val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
            .apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        return type.cast(unsafe.allocateInstance(type))
    }
}
