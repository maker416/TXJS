/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

import io.github.rwpp.game.Game
import io.github.rwpp.game.GameStartSafety
import io.github.rwpp.game.mod.*
import io.github.rwpp.impl.BaseModManagerImpl
import io.github.rwpp.logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.*

class ModReloadLifecycleTest {
    @Suppress("UNCHECKED_CAST")
    private val safety = GameStartSafety::class.java.getDeclaredField("failure").run {
        isAccessible = true
        get(null) as MutableStateFlow<GameStartSafety.Failure>
    }
    private val previous = safety.value

    @BeforeTest fun setup() {
        logger = LoggerFactory.getLogger("ModReloadLifecycleTest")
        safety.value = GameStartSafety.Failure.NONE
        ContentProfiles.finishNormal()
        KeepConnectedReload.end()
    }

    @AfterTest fun restore() {
        safety.value = previous
        ContentProfiles.finishNormal()
        KeepConnectedReload.end()
    }

    private class Source(override val name: String, override var isEnabled: Boolean) : Mod {
        override val id = name.hashCode()
        override val description = ""
        override val minVersion = ""
        override val errorMessage: String? = null
        override val path = File("units/$name.rwmod").canonicalPath
        override fun getRamUsed() = ""
        override fun getSize() = 0L
        override fun getBytes() = byteArrayOf()
    }

    private class TestManager : BaseModManagerImpl() {
        val a = Source("A", true)
        val b = Source("B", false)
        val target = mutableMapOf(b.path to true)
        val steps = mutableListOf<String>()
        var beforePass: () -> Unit = {}
        var beforeDispatch: () -> Unit = {}
        var retired = emptySet<File>()
        var loaded = setOf(a.path)
        private val enabled get() = getAllMods().filter { it.isEnabled }
        override val game = Proxy.newProxyInstance(Game::class.java.classLoader, arrayOf(Game::class.java)) { _, method, _ ->
            when (method.name) {
                "invalidateModPlaytimeSnapshot" -> Unit
                "getAllMaps" -> { steps += "maps"; emptyList<Any>() }
                "refreshHandshakeChecksumCache" -> { check(KeepConnectedReload.active); steps += "checksum" }
                "refreshMenuAfterDisconnect" -> { check(KeepConnectedReload.active); steps += "menu"; Unit }
                else -> error(method.name)
            }
        } as Game
        override fun getAllMods(): List<Mod> = listOf(a, b)
        override suspend fun showProtectedHint(selection: Map<String, Boolean>?) = Unit
        override suspend fun onGameThread(forceImmediate: Boolean, action: () -> Unit) {
            check(!KeepConnectedReload.active)
            beforeDispatch()
            action()
        }
        override fun withLocalScene(refreshArt: Boolean, preserve: Boolean, rebuild: () -> Unit) {
            steps += "scene"
            rebuild()
        }
        override fun parseNativeUnits() {
            check(ModReloadSelection.controlled && ModLoadSafety.loading)
            beforePass()
            getAllMods().forEach { mod ->
                ModReloadSelection.resolveForScan(listOf(mod.path))?.let { mod.isEnabled = it }
            }
            loaded = enabled.mapTo(mutableSetOf()) { it.path }
            steps += if (ModReloadSelection.unloading) "unload" else "parse:${enabled.joinToString { it.name }}"
        }
        override fun persistSelection() {
            check(!ModReloadSelection.unloading)
            steps += "save:${enabled.joinToString { it.name }}"
        }
        override fun scanOnly() { steps += "scan" }
        override fun loadedModPaths() = loaded
        override fun sweep() { steps += "sweep" }
        override fun releaseArchives(retired: Set<File>): Int {
            this.retired = retired
            steps += "archives"
            return retired.size
        }
        override fun completeSnapshot(token: Long) { steps += "snapshot" }
        override fun resourceCounts() = "units=${loaded.size}"
        override fun pumpNetwork() = KeepConnectedReload.markGameTick()
    }

    @Test fun localSnapshotsRequestAndOnlyCommitsAndPublishesTheFinalPass() = runBlocking {
        val manager = TestManager()
        manager.beforeDispatch = {
            manager.target.clear()
            assertTrue(manager.a.isEnabled)
            assertFalse(manager.deleteModFile(File(manager.a.path)))
            assertFailsWith<IllegalStateException> { runBlocking { manager.modUpdate() } }
        }
        manager.modReload(enabledByFileName = manager.target)
        assertEquals(listOf("scene", "unload", "sweep", "parse:B", "save:B", "sweep", "archives", "maps", "snapshot"), manager.steps)
        assertEquals(setOf(File(manager.a.path)), manager.retired)
        assertFalse(ModReloadSelection.controlled)
    }

    @Test fun onlyValidatedUserApplyCanReplaceTheTemporaryRecoverySelection() = runBlocking {
        val manager = TestManager()
        ModLoadSafety.useRecoverySelection(mapOf(manager.a.path to true))
        try {
            manager.modReload(forceImmediate = true, enabledByFileName = manager.target)
            assertTrue(ModLoadSafety.temporaryRecovery)
            assertTrue(manager.steps.none { it.startsWith("save:") })
            manager.beforePass = { check(ModReloadSelection.suppressSelectionSave && ModLoadSafety.temporaryRecovery) }
            manager.applyModSelection(mapOf(manager.a.path to true))
            assertFalse(ModLoadSafety.temporaryRecovery)
            assertEquals(listOf("save:A"), manager.steps.filter { it.startsWith("save:") })
        } finally { ModLoadSafety.commitRecoverySelection() }
    }

    @Test fun expansionUsesTheSameUnloadButDoesNotPersistEitherSelection() = runBlocking {
        val manager = TestManager()
        val profile = ContentProfile.Expansion("game", "rev", listOf(ContentModSource("B", File(manager.b.path))))
        manager.applyContentProfile(profile, refreshGameArt = false)
        assertEquals(listOf("scene", "unload", "sweep", "parse:B", "sweep", "archives", "maps", "snapshot"), manager.steps)
        assertEquals(profile, ContentProfiles.current)
        assertTrue(ContentProfiles.preserveSelection)
    }

    @Test fun roomKeepsGateAcrossBothPassesAndNeverTearsDownSceneOrRefreshesMaps() = runBlocking {
        val manager = TestManager()
        manager.beforePass = { check(KeepConnectedReload.active) }
        manager.modReloadKeepConnected(manager.target)
        assertEquals(listOf("unload", "sweep", "parse:B", "save:B", "sweep", "archives", "checksum", "snapshot"), manager.steps)
        assertFalse(KeepConnectedReload.active)
    }

    @Test fun abortDuringRoomParsingFallsBackOnceAndReleasesGateBeforePublishing() = runBlocking {
        val manager = TestManager()
        var attempts = 0
        manager.beforePass = {
            check(KeepConnectedReload.active)
            if (++attempts == 2) {
                manager.b.isEnabled = true
                KeepConnectedReload.requestAbortToVanilla()
                throw ReloadAbortToVanilla()
            }
        }
        manager.modReloadKeepConnected(manager.target)
        assertEquals(listOf("unload", "sweep", "parse:", "save:", "sweep", "archives", "checksum", "menu", "snapshot"), manager.steps)
        assertEquals(setOf(File(manager.a.path), File(manager.b.path)), manager.retired)
        assertFalse(KeepConnectedReload.active)
        assertTrue(KeepConnectedReload.didVanillaFallback)
    }

    @Test fun resourceFailureAfterUnloadNeverPublishesOrSavesAndCannotRetry() = runBlocking {
        val manager = TestManager()
        manager.beforePass = { if (!ModReloadSelection.unloading) throw OutOfMemoryError("fixture") }
        val failure = assertFailsWith<ModLoadFailure> { manager.modReloadKeepConnected(manager.target) }
        assertTrue(failure.memoryExhausted)
        assertEquals(listOf("unload", "sweep"), manager.steps)
        assertFalse(KeepConnectedReload.active)
        assertFalse(ModLoadSafety.loading)
        assertFailsWith<ModLoadFailure> { manager.modReloadKeepConnectedVanillaOnly() }
        assertFailsWith<ModLoadFailure> { manager.modReload() }
        assertEquals(listOf("unload", "sweep"), manager.steps)
    }

    @Test fun cancelWhileActivatingCacheWaitsForExclusiveOwnershipAndFallsBackOnce() = runBlocking {
        val manager = TestManager()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cache = Proxy.newProxyInstance(NetworkModCache::class.java.classLoader, arrayOf(NetworkModCache::class.java)) { _, method, args ->
            check(method.name == "activate")
            entered.complete(Unit)
            runBlocking { release.await() }
            val file = File(manager.b.path)
            NetworkModCacheEntry(args!!.first() as NetworkModDescriptor, file, file, 0)
        } as NetworkModCache
        val manifest = listOf(NetworkModDescriptor.fromBytes("download", byteArrayOf()))
        val sync = async { manager.reloadSyncedMods(manifest, cache, ModSyncPhase.IN_ROOM) }
        entered.await()
        try {
            assertFailsWith<IllegalStateException> { manager.modReload() }
            assertFalse(manager.deleteModFile(File(manager.a.path)))
            KeepConnectedReload.requestAbortToVanilla()
            assertFalse(KeepConnectedReload.shouldAbortCustomModLoad(), "未进入房内闸门，不能打断其它引擎扫描")
            val cancel = async(start = CoroutineStart.UNDISPATCHED) { manager.modReloadKeepConnectedVanillaOnly() }
            assertFalse(cancel.isCompleted)
            release.complete(Unit)
            assertFalse(sync.await())
            cancel.await()
            assertEquals(listOf("parse:", "save:", "sweep", "archives", "checksum", "menu", "snapshot"), manager.steps)
            assertFalse(KeepConnectedReload.active)
        } finally { release.complete(Unit) }
    }

    @Test fun compatibilityEntrypointsAlsoControlDisabledParsingButScanOnlyNeverSweeps() = runBlocking {
        val manager = TestManager()
        manager.modUpdate()
        manager.modReregister()
        manager.modSaveChange(emptyMap())
        assertEquals(listOf("scan", "parse:A", "sweep", "archives", "snapshot", "parse:", "save:", "sweep", "archives", "snapshot"), manager.steps)
    }
}
