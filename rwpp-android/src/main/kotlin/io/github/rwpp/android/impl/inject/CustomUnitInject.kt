/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.android.impl.inject

import com.corrodinggames.rts.game.units.custom.ab
import com.corrodinggames.rts.game.units.custom.l
import com.corrodinggames.rts.gameFramework.SettingsEngine
import io.github.rwpp.core.ModSyncController
import io.github.rwpp.game.mod.KeepConnectedReload
import io.github.rwpp.game.mod.ReloadAbortToVanilla
import io.github.rwpp.inject.Inject
import io.github.rwpp.inject.InjectClass
import io.github.rwpp.inject.InjectMode
import io.github.rwpp.inject.InterruptResult
import io.github.rwpp.inject.RedirectFieldRead
import io.github.rwpp.logger
import java.util.HashMap

/**
 * 进房后同步期间推迟 `l.a(ab, HashMap)` 抛出的缺单位异常。
 * 该方法在读完整包后再抛，跳过它不会打乱后续包解析，连接才能在下载期保持可聊天。
 */
@InjectClass(l::class)
object CustomUnitInject {
    @Inject(
        "a",
        InjectMode.InsertBefore,
        "(Lcom/corrodinggames/rts/game/units/custom/ab;Ljava/util/HashMap;)V",
    )
    @Suppress("UNUSED_PARAMETER")
    fun deferMissingUnits(mismatch: ab, mods: HashMap<*, *>): Any {
        if (!ModSyncController.shouldDeferMissingUnitsCheck()) return Unit
        logger.info("[MODSYNC] defer engine missing-unit check until in-room sync finishes")
        return InterruptResult.Unit
    }
}

/**
 * `ag.e()` 按目录加载：原版 `units/` 的 [mod] 为 null，自定义模组非 null。
 * 取消同步时抛 [ReloadAbortToVanilla]，让 `ag.e()` 在跑完当前模组后的下一次入口中止，
 * 避免半残自定义单位表继续走 `l.A()`。
 */
@InjectClass(com.corrodinggames.rts.game.units.custom.ag::class)
object CustomUnitLoadInject {
    private const val loadDirectorySignature =
        "(Ljava/lang/String;IZLcom/corrodinggames/rts/gameFramework/i/b;Ljava/lang/String;Ljava/lang/String;)V"
    private val skipDisabledMods = ThreadLocal<Boolean>()

    internal fun withoutDisabledMods(reload: () -> Unit) {
        skipDisabledMods.set(true)
        try {
            reload()
        } finally {
            skipDisabledMods.remove()
        }
    }

    // 原版扫描目录时可能保存设置。只替换本次解析对该设置的读取。
    @JvmStatic
    @RedirectFieldRead("a", loadDirectorySignature, "com.corrodinggames.rts.gameFramework.SettingsEngine", "loadDisabledModData")
    fun loadDisabledModData(settings: Any): Boolean =
        skipDisabledMods.get() != true && (settings as SettingsEngine).loadDisabledModData

    @Inject("a", InjectMode.InsertBefore,
        "(Ljava/lang/String;Lcom/corrodinggames/rts/gameFramework/i/b;Ljava/lang/String;Ljava/lang/String;)Lcom/corrodinggames/rts/game/units/custom/l;")
    @Suppress("UNUSED_PARAMETER")
    fun checkUnitLoadBudget(path: String?, mod: com.corrodinggames.rts.gameFramework.i.b?, source: String?, extra: String?): Any {
        io.github.rwpp.game.mod.ModLoadSafety.checkpoint(mod?.a())
        return Unit
    }

    @Inject("a", InjectMode.InsertBefore,
        "(Ljava/lang/String;Ljava/lang/Exception;Lcom/corrodinggames/rts/gameFramework/i/b;)V")
    @Suppress("UNUSED_PARAMETER")
    fun stopWrappedMemoryFailure(path: String?, error: Exception, mod: com.corrodinggames.rts.gameFramework.i.b?): Any {
        io.github.rwpp.game.mod.ModLoadSafety.onEngineError(error)
        return Unit
    }

    @Inject(
        "a",
        InjectMode.InsertBefore,
        loadDirectorySignature,
    )
    @Suppress("UNUSED_PARAMETER")
    fun abortCustomModLoadIfRequested(
        path: String?,
        type: Int,
        recursive: Boolean,
        mod: com.corrodinggames.rts.gameFramework.i.b?,
        source: String?,
        extra: String?,
    ): Any {
        if (mod != null && KeepConnectedReload.shouldAbortCustomModLoad()) {
            logger.info("[MODSYNC] abort custom mod load: ${mod.a()}")
            throw ReloadAbortToVanilla()
        }
        return Unit
    }
}

/** A single script-heavy unit can exhaust the heap before the next unit boundary. */
@InjectClass(com.corrodinggames.rts.game.units.custom.logicBooleans.LogicBooleanLoader::class)
object LogicBooleanLoadInject {
    @Inject("parseBooleanBlock", InjectMode.InsertBefore,
        "(Lcom/corrodinggames/rts/game/units/custom/l;Ljava/lang/String;Z)Lcom/corrodinggames/rts/game/units/custom/logicBooleans/LogicBoolean;")
    @Suppress("UNUSED_PARAMETER")
    fun checkExpressionBudget(unit: l?, expression: String?, boolean: Boolean) {
        io.github.rwpp.game.mod.ModLoadSafety.checkpoint()
    }
}
