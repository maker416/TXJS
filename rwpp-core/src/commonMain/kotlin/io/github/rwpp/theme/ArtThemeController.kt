/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import io.github.rwpp.appKoin
import io.github.rwpp.config.Settings
import io.github.rwpp.game.Game
import io.github.rwpp.i18n.LanguageHelper
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.i18n.setI18nOverride
import io.github.rwpp.logger
import io.github.rwpp.platform.LauncherMusic
import io.github.rwpp.platform.themeFontFamily
import io.github.rwpp.themeDir
import io.github.rwpp.ui.UI
import io.github.rwpp.widget.defaultRWPPColorScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.peanuuutz.tomlkt.Toml
import java.io.File

/**
 * 主题美术包（`.rwtheme`）控制器：扫描、导入、启用/停用、删除与热切换。
 *
 * v1 覆盖范围：主题配色、启动器背景图、主菜单标题图、文本覆盖（含主菜单按钮文字）。
 * 所有资源缺失或损坏时都回落内置外观；校验全部在导入时完成，运行时路径零解析失败风险。
 */
object ArtThemeController {

    /** 一个已解压安装的主题包（`themes/<id>/`）。 */
    class LoadedTheme(
        val dir: File,
        val spec: ArtThemeSpec,
        val backgroundFile: File?,
        val titleFile: File?,
        val iconFile: File?,
        val stringsZhFile: File?,
        val stringsEnFile: File?,
        /** 按钮背景图：语义 id（[MENU_BUTTON_IDS]）→ 图片文件，来自包内 `buttons/` 目录。 */
        val buttonImages: Map<String, File> = emptyMap(),
        val fontRegularFile: File? = null,
        val fontBoldFile: File? = null,
        /** 背景音乐文件（包根 `music.<扩展名>`，扩展名须为当前平台支持格式）。 */
        val musicFile: File? = null,
    ) {
        val id: String get() = spec.theme.id

        /** 扫描的 IO 阶段实测，渲染时只读取；未登记或资源不完整时保持默认外观。 */
        val personalizedCatalog: PersonalizedThemeCatalog? = personalizedThemeCatalog(dir, spec.personalization)

        /** 结构定制使用新版卡片网格；仅图片、圆角、描边或按钮宽度不改变新版首页的排布。 */
        val hasCustomMenuLayout: Boolean
            get() {
                val defaults = MenuLayoutSpec()
                val layout = spec.menu.layout.sanitized().copy(
                    buttonHeight = defaults.buttonHeight,
                    buttonCorner = defaults.buttonCorner,
                    showBorder = defaults.showBorder,
                )
                val directIds = setOf("resourceBrowser", "esports", "extensions")
                val structureFields = setOf("orientation", "columns", "align", "offsetY", "widthPercent", "spacing")
                return layout != defaults || spec.explicitMenuLayoutFields.any { it in structureFields } || spec.menu.buttons.any { (id, button) ->
                    id in MENU_BUTTON_IDS && (id in directIds || button.order != 0 || button.sanitized().span != 0 || button.hidden)
                } || buttonImages.keys.any { it in directIds }
            }

        /**
         * 游戏内贴图覆盖层（v4）：包内 `game/` 目录（镜像 assets 结构），
         * 仅在目录存在且含文件时非 null。
         */
        val gameOverlayDir: File? =
            File(dir, "game").takeIf { it.isDirectory && it.walkTopDown().any { f -> f.isFile } }

        /** 主题字体（v2）：包内字体文件构建的 FontFamily；缺失或加载失败为 null，回落内置字体。 */
        val fontFamily: androidx.compose.ui.text.font.FontFamily? by lazy {
            themeFontFamily(fontRegularFile, fontBoldFile)
        }

        /** 以内置 RWPP 主题为底、按包内 `[colors]` 逐角色覆盖生成的 [ColorScheme]。 */
        val colorScheme: ColorScheme by lazy {
            val parsed = spec.colors.mapNotNull { (role, hex) ->
                if (role in SUPPORTED_COLOR_ROLES) {
                    parseColorHex(hex)?.let { role to Color(it) }
                } else null
            }.toMap()
            fun pick(role: String, fallback: Color) = parsed[role] ?: fallback
            defaultRWPPColorScheme.copy(
                primary = pick("primary", defaultRWPPColorScheme.primary),
                onPrimary = pick("onPrimary", defaultRWPPColorScheme.onPrimary),
                primaryContainer = pick("primaryContainer", defaultRWPPColorScheme.primaryContainer),
                onPrimaryContainer = pick("onPrimaryContainer", defaultRWPPColorScheme.onPrimaryContainer),
                secondary = pick("secondary", defaultRWPPColorScheme.secondary),
                onSecondary = pick("onSecondary", defaultRWPPColorScheme.onSecondary),
                secondaryContainer = pick("secondaryContainer", defaultRWPPColorScheme.secondaryContainer),
                onSecondaryContainer = pick("onSecondaryContainer", defaultRWPPColorScheme.onSecondaryContainer),
                tertiary = pick("tertiary", defaultRWPPColorScheme.tertiary),
                onTertiary = pick("onTertiary", defaultRWPPColorScheme.onTertiary),
                tertiaryContainer = pick("tertiaryContainer", defaultRWPPColorScheme.tertiaryContainer),
                onTertiaryContainer = pick("onTertiaryContainer", defaultRWPPColorScheme.onTertiaryContainer),
                background = pick("background", defaultRWPPColorScheme.background),
                onBackground = pick("onBackground", defaultRWPPColorScheme.onBackground),
                surface = pick("surface", defaultRWPPColorScheme.surface),
                onSurface = pick("onSurface", defaultRWPPColorScheme.onSurface),
                surfaceContainer = pick("surfaceContainer", defaultRWPPColorScheme.surfaceContainer),
                error = pick("error", defaultRWPPColorScheme.error),
                onError = pick("onError", defaultRWPPColorScheme.onError),
                inversePrimary = pick("inversePrimary", defaultRWPPColorScheme.inversePrimary),
            )
        }
    }

    /** 当前启用的主题包；null 表示使用内置外观。 */
    var activeTheme by mutableStateOf<LoadedTheme?>(null)
        private set

    /** 已安装（扫描到的合法）主题包列表。 */
    var installedThemes by mutableStateOf<List<LoadedTheme>>(emptyList())
        private set

    private var initialized = false

    internal data class TemporarySelection(
        val token: Long, val previous: LoadedTheme?, val previousKey: String?,
    )
    private var selectionGeneration = 0L
    private var temporaryToken: Long? = null
    internal val temporarySelectionActive: Boolean get() = temporaryToken != null
    internal var temporaryOverlayKey: String? = null
        private set

    /** 测试钩子：覆盖主题根目录（默认 [themeDir]）。 */
    internal var themeRootOverride: File? = null

    private val themesRoot: File get() = themeRootOverride ?: File(themeDir)
    internal val shopCacheRoot: File get() = File(themesRoot, ".official-shop")
    internal val onlineGameCacheRoot: File get() = File(themesRoot, ".online-game-packs")

    /** 运行期按真实目录核对，不能把早期扫描时缺少游戏资源的结果永久缓存为 null。 */
    internal fun resolveGameOverlayDir(id: String): File? =
        File(themesRoot, "$id/game").takeIf { it.isDirectory && it.walkTopDown().any { file -> file.isFile } }

    private val settings: Settings get() = appKoin.get<Settings>()

    /** 作者复制到开放平台发布页；目录只含资源摘要及变体标识，不含任何账号或凭据。 */
    fun platformCatalogJson(theme: LoadedTheme): String? {
        val catalog = theme.personalizedCatalog ?: return null
        return catalog.platformReleaseJson(theme.spec.personalization.platformPackId, theme.spec.theme.version)
    }

    /** 进程内一次：扫描并按 [Settings.selectedThemePack] 恢复激活项。 */
    fun ensureInitialized() {
        if (initialized) return
        initialized = true
        scan()
        val saved = settings.selectedThemePack
        if (!saved.isNullOrBlank()) {
            if (installedThemes.any { it.id == saved }) {
                apply(saved)
            } else {
                logger.warn("Theme pack $saved not found, fallback to built-in theme")
                settings.selectedThemePack = null
            }
        }
    }

    /** 重新扫描主题根目录的一级子目录。坏包跳过并记日志，不中断整体列表。 */
    fun scan() {
        val root = themesRoot
        installedThemes = root.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull(::loadTheme)
            ?.sortedBy { it.spec.theme.name }
            ?: emptyList()
    }

    /** Also used for versioned game caches, which are deliberately outside the user's theme list. */
    internal fun loadTheme(dir: File): LoadedTheme? {
        val tomlFile = File(dir, "theme.toml")
        if (!tomlFile.exists()) return null
        val (spec, validation) = runCatching { validateThemeToml(tomlFile.readText()) }
            .getOrElse {
                logger.warn("Failed to read theme.toml in ${dir.name}: ${it.message}")
                return null
            }
        if (spec == null) {
            logger.warn("Invalid theme pack ${dir.name}: ${validation.errors.joinToString()}")
            return null
        }
        return LoadedTheme(
            dir = dir,
            spec = spec,
            backgroundFile = pickFile(dir, "background.png", "background.jpg"),
            titleFile = pickFile(dir, "title.png"),
            iconFile = pickFile(dir, "icon.png"),
            stringsZhFile = pickFile(dir, "strings_zh.toml"),
            stringsEnFile = pickFile(dir, "strings_en.toml"),
            buttonImages = scanButtonImages(dir),
            fontRegularFile = resolveInDir(dir, spec.fonts.regular),
            fontBoldFile = resolveInDir(dir, spec.fonts.bold),
            musicFile = scanMusicFile(dir),
        )
    }

    /** 启用指定主题包；传 null 停用并回落内置外观。配色/标题/背景/音乐经 Compose 状态与播放器热生效。 */
    fun apply(id: String?): Boolean {
        if (io.github.rwpp.game.mod.ContentProfiles.expansionActive || io.github.rwpp.content.ExpansionContentController.switching) {
            UI.showWarning(readI18n("themes.gameArtSessionActive"))
            return false
        }
        val target = if (id == null) null else installedThemes.firstOrNull { it.id == id }
        if (!canApply(target)) return false
        temporaryToken = null
        temporaryOverlayKey = null
        commitTheme(target, persist = true)
        return true
    }

    /** Session-only selection never changes the saved theme, even if the process terminates in a room. */
    internal fun applyTemporary(target: LoadedTheme?, sourceKey: String?, synchronizeOverlay: Boolean = true): TemporarySelection? {
        if (!canApply(target)) return null
        val handle = TemporarySelection(++selectionGeneration, activeTheme, temporaryOverlayKey)
        temporaryToken = handle.token
        temporaryOverlayKey = sourceKey
        commitTheme(target, persist = false, synchronizeOverlay = synchronizeOverlay)
        return handle
    }

    internal fun restoreTemporary(handle: TemporarySelection, synchronizeOverlay: Boolean = true): Boolean {
        // A later explicit user selection takes precedence over this session's automatic restoration.
        if (temporaryToken != handle.token) return true
        if (!canApply(handle.previous)) return false
        temporaryToken = null
        temporaryOverlayKey = handle.previousKey
        commitTheme(handle.previous, persist = false, synchronizeOverlay = synchronizeOverlay)
        return true
    }

    private fun canApply(target: LoadedTheme?): Boolean {
        val oldOverlay = GameArtOverlayManager.currentThemeOverlayDir()
        if (oldOverlay != target?.gameOverlayDir) {
            if (GameArtOverlayManager.applying) return false
            val game = appKoin.getOrNull<Game>()
            val room = game?.gameRoom
            // 联网/开局中拒绝切换前不能先改选择/持久化；离线暂停由专用重载保留场景。
            if (room != null && (room.isConnecting || room.isStartGame || room.isStartingGame)) {
                UI.showWarning(readI18n("themes.gameArtSessionActive"))
                return false
            }
        }
        return true
    }

    private fun commitTheme(target: LoadedTheme?, persist: Boolean, synchronizeOverlay: Boolean = true) {
        activeTheme = target
        if (persist) settings.selectedThemePack = target?.id
        applyStringOverrides()
        LauncherMusicController.sync()
        // 以磁盘/内存的实际来源做幂等核对，不能只靠已扫描主题对象的目录比较跳过。
        if (synchronizeOverlay) GameArtOverlayManager.syncAsync()
    }

    /**
     * 按当前语言把激活主题包的 strings_*.toml 应用为 i18n 覆盖表。
     * 语言切换导致 bundle 重载后需要重放（见 BaseGameI18nResolverImpl.init）。
     */
    fun applyStringOverrides() {
        val theme = activeTheme
        val file = when (LanguageHelper.resolveEffectiveLanguage(settings)) {
            "zh" -> theme?.stringsZhFile
            else -> theme?.stringsEnFile
        }
        if (theme == null || file == null || !file.exists()) {
            setI18nOverride(null)
            return
        }
        val table = runCatching {
            Toml.parseToTomlTable(file.readText().replace("\r", "\n"))
        }.onFailure {
            logger.warn("Failed to parse theme strings ${file.name}: ${it.message}")
        }.getOrNull()
        setI18nOverride(table)
    }

    /** 导入 `.rwtheme` zip：校验与解压由 [ThemePackInstaller] 完成，成功后重扫列表。 */
    suspend fun import(file: File): ThemeInstallResult = withContext(Dispatchers.IO) {
        ThemePackInstaller.install(file, themesRoot).also { result ->
            if (result.success) scan()
        }
    }

    /** 删除主题包；正在启用的先停用。拒绝删除主题根目录之外或不存在的路径。 */
    fun delete(id: String): Boolean {
        // The ordinary selection is the session's restore target, so preserve it until the expansion leaves.
        if (io.github.rwpp.game.mod.ContentProfiles.expansionActive || io.github.rwpp.content.ExpansionContentController.switching) {
            UI.showWarning(readI18n("themes.gameArtSessionActive"))
            return false
        }
        val root = themesRoot.canonicalFile
        val dir = File(themesRoot, id)
        if (!dir.exists()) return false
        if (!dir.canonicalFile.path.startsWith(root.path)) return false
        if (activeTheme?.id == id && !apply(null)) return false
        val ok = runCatching { dir.deleteRecursively() }.getOrDefault(false)
        scan()
        return ok
    }

    private fun pickFile(dir: File, vararg names: String): File? =
        names.firstNotNullOfOrNull { name -> File(dir, name).takeIf { it.exists() } }

    /** 扫描包内 `buttons/` 目录，键为去掉扩展名的文件名，只承认 [MENU_BUTTON_IDS] 中的语义 id。 */
    private fun scanButtonImages(dir: File): Map<String, File> {
        val buttonsDir = File(dir, "buttons")
        if (!buttonsDir.isDirectory) return emptyMap()
        return buttonsDir.listFiles()
            ?.filter {
                it.isFile && it.extension.lowercase() in setOf("png", "jpg", "jpeg") &&
                    it.nameWithoutExtension in MENU_BUTTON_IDS
            }
            ?.associateBy { it.nameWithoutExtension }
            ?: emptyMap()
    }

    /** 扫描包根 `music.<扩展名>`，只保留当前平台支持的格式，按平台偏好顺序取最优。 */
    private fun scanMusicFile(dir: File): File? {
        val supported = LauncherMusic.supportedMusicExtensions
        return dir.listFiles()
            ?.filter { it.isFile && it.nameWithoutExtension == "music" && it.extension.lowercase() in supported }
            ?.minByOrNull { supported.indexOf(it.extension.lowercase()) }
    }

    /** 解析包内相对路径；逃逸出包目录或不存在的返回 null。 */
    private fun resolveInDir(dir: File, path: String): File? {
        if (path.isBlank()) return null
        return runCatching {
            val file = File(dir, path)
            if (file.canonicalPath.startsWith(dir.canonicalPath) && file.exists()) file else null
        }.getOrNull()
    }
}
