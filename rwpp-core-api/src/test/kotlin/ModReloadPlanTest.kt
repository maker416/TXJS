/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

import io.github.rwpp.game.mod.*
import java.io.File
import kotlin.test.*

class ModReloadPlanTest {
    private val old = File("old/pack.rwmod").canonicalFile
    private val new = File("new/pack.rwmod").canonicalFile
    private val other = File("old/other.rwmod").canonicalFile

    private fun plan(vararg target: File, switching: Boolean = false, loaded: Set<File> = setOf(old)) =
        ModReloadPlan(loaded.mapTo(mutableSetOf()) { it.path }, emptyList(), target.associate { it.path to true }, switching)

    @Test fun onlyReplacementsOrProfileSwapsWithLiveUnitsRequireAnUnloadPass() {
        assertFalse(plan().unloadFirst)
        assertFalse(plan(old).unloadFirst)
        assertFalse(plan(old, new).unloadFirst)
        assertFalse(plan(old, loaded = setOf(old, other)).unloadFirst)
        assertTrue(plan(new).unloadFirst)
        assertTrue(plan(old, new, loaded = setOf(old, other)).unloadFirst)
        assertTrue(plan(old, switching = true).unloadFirst)
        assertFalse(plan(new, switching = true, loaded = emptySet()).unloadFirst)
        assertFalse(plan(switching = true).unloadFirst)
        assertFalse(ModReloadPlan(setOf(old.path), emptyList(), null, true).unloadFirst)
        assertFalse(ModReloadPlan(setOf(old.path), emptyList(), mapOf("PACK.rwmod" to true), false).unloadFirst)
    }

    @Test fun protectsActivePhysicalArchiveAndIncludesAbortedAndMetadataOnlySources() {
        val plan = ModReloadPlan(setOf(old.path + "/root", "units/directory"), listOf(other.path), emptyMap(), false)
        assertEquals(setOf(other), plan.retiredArchives(listOf(old.path)))
        plan.includeAbortedSources(listOf(new.path))
        assertEquals(setOf(old, new, other), plan.retiredArchives(emptyList()))
        assertEquals(setOf(old, other), plan.retiredArchives(listOf(new.path + "/child")))
    }

    @Test fun skipsReopenedHandlesAndUnrelatedArchives() {
        val cache = linkedMapOf("old" to Any(), "alias" to Any(), "active" to Any())
        val replacement = Any()
        val count = releaseRetiredModArchives(cache, setOf(old), source = { key, _ ->
            if (key == "old") cache[key] = replacement
            if (key == "active") new else old
        }, unlink = { cache.remove(it) })
        assertEquals(1, count)
        assertSame(replacement, cache["old"])
        assertEquals(setOf("old", "active"), cache.keys)
    }

    @Test fun controlledEvenWithoutExplicitSelectionAndAlwaysRestoresThreadState() {
        assertFalse(ModReloadSelection.controlled)
        ModReloadSelection.during(null) {
            assertTrue(ModReloadSelection.controlled)
            assertFalse(ModReloadSelection.unloading)
            assertFalse(java.util.concurrent.CompletableFuture.supplyAsync { ModReloadSelection.controlled }.get())
        }
        assertFailsWith<ReloadAbortToVanilla> {
            ModReloadSelection.during(emptyMap(), unload = true) { throw ReloadAbortToVanilla() }
        }
        assertFalse(ModReloadSelection.controlled)
        assertFalse(ModReloadSelection.unloading)
    }

    @Test fun unloadOverridesExpansionOnlyOnTheParsingThreadAndDoesNotRestageIt() {
        val expansion = ContentProfile.Expansion("game", "revision", listOf(ContentModSource("id", old)))
        ContentProfiles.stage(expansion)
        try {
            ModReloadSelection.during(emptyMap(), unload = true) {
                assertEquals(false, ModReloadSelection.resolveForScan(listOf(old.path)))
                assertSame(expansion, ContentProfiles.current)
            }
            ModReloadSelection.during(null) {
                assertEquals(true, ModReloadSelection.resolveForScan(listOf(old.path)))
                assertEquals(false, ModReloadSelection.resolveForScan(listOf(new.path)))
            }
        } finally { ContentProfiles.finishNormal() }
    }
}
