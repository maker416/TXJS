/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.config

import io.github.rwpp.i18n.LanguageHelper
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import org.koin.core.annotation.Single

@Single
@Serializable
data class Settings(
    var showWelcomeMessage: Boolean? = null, // @Deprecated: 欢迎消息功能已移除，保留仅用于旧配置兼容
    var ignoreVersion: String? = null,
    var autoCheckUpdate: Boolean = true,
    var enhancedReinforceTroops: Boolean = false,
    var backgroundImagePath: String? = null,
    /** false 时隐藏自选图片及主题包背景，保留主题包的其他外观。 */
    var backgroundImageEnabled: Boolean = true,
    var selectedTheme: String? = null,
    /**
     * 当前启用的主题美术包 id（`themes/<id>/` 目录名）。null 表示未启用，使用内置主题。
     */
    var selectedThemePack: String? = null,
    var backgroundTransparency: Float = 0.7f,
    var backgroundImageTransparency: Float = 1f,
    /** 主题美术包背景音乐音量（0-1），0 为静音。 */
    var launcherMusicVolume: Float = 0.5f,
    @Volatile var showBuildingAttackRange: Boolean = false,
    @Volatile var showExtraButton: Boolean = false,
    /** @see unitAttackRangeTypes */
    @Volatile var showAttackRangeUnit: String = "Never",
    @Volatile var enableAnimations: Boolean = true,
    var maxDisplayUnitGroupCount: Int = 7,
    var displayUnitGroupXOffset: Int = 0,
    var changeGameTheme: Boolean = false,
    @Volatile var showUnitTargetLine: Boolean = false,
    @Volatile var improvedHealthBar: Boolean = false,
    var mouseMoveView: Boolean = false,
    //var pathfindingOptimization: Boolean = false,
    var boldText: Boolean = false,
    var forceEnglish: Boolean = false, // @Deprecated: 已由 language 字段替代，保留仅用于旧配置兼容
    var language: String = "zh", // "auto": 自动检测, "zh": 简体中文, "en": 英文
    /** null 表示尚未选择，首次进入资源页面时询问。 */
    var resourceBrowserOrientation: ResourceBrowserOrientation? = null,
    /** null 表示尚未选择，首次上传模组时询问。 */
    var browserUploadSource: BrowserUploadSource? = null,
    var keepGamePortalInBackground: Boolean = true,
    var enableOffscreenPanel: Boolean = false,
    @Volatile var displayTimeInGame: Boolean = false,
    var effectLimitForAllEffects: String = "Keep", // Zero, Keep, Unlimited

    // --- Android ---
    var enableVolumeKeyMapping: Boolean = false,
    @Volatile var enableLargerKeys: Boolean = false,
    // ---------------

    // --- Desktop ---
    var renderingBackend: String = "OpenGL", // Default, Software, OpenGL
    /**
     * Decide whether to allow game in full screen (Only PC)
     */
    var isFullscreen: Boolean = true,
    // ---------------

    // 原生引擎 HUD，不再依赖 enableOffscreenPanel。
    @Volatile var enableQuickSelectMenu: Boolean = false,

    /**
     * 配置版本号，用于迁移旧配置。null 表示旧版本配置（迁移前）。
     */
    var configVersion: Int? = null,
    @Transient var openPlatformApiUrl: String = "",
) : Config {
    companion object {
        val unitAttackRangeTypes = listOf("Never", "Land", "Air", "All")
    }

    override fun migrate() {
        val version = configVersion ?: 0
        // v2: language 成为唯一真相源；旧版仅有 forceEnglish=true 时迁移为英文
        if (version < 2 && forceEnglish && language == "zh") {
            language = "en"
        }
        if (version < 3) {
            // v3: 纠正旧版关闭动画的默认值，之后保留玩家的选择。
            enableAnimations = true
            configVersion = 3
        }
        // 每次加载都让 Settings.forceEnglish 与 language（含 auto）解析结果对齐
        LanguageHelper.applyToSettings(this)

        // 仅保留已下架的增强出兵和旧离屏渲染开关；原生局内辅助功能尊重用户设置。
        enhancedReinforceTroops = false
        enableOffscreenPanel = false
        if (showAttackRangeUnit !in unitAttackRangeTypes) showAttackRangeUnit = "Never"
    }
}
