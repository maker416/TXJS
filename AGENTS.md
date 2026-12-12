# AGENTS.md

本文件为 AI 编程助手提供项目背景、构建方式、代码组织与开发约定。阅读者应对本项目一无所知，所有信息均基于仓库实际内容，不做假设。

## 项目概述

**铁锈战争极速版**（仓库名 RWPP，内部版本号 1.6.4）是从上游 [RWPP](https://github.com/Minxyzgo/RWPP) 体系 fork 并独立维护的多平台启动器，面向「萌新云」生态与更清爽的铁锈战争（Rusted Warfare）联机体验。产品方向聚焦于降低上手门槛、优化服务器列表、减少广告干扰，以及改善公开房间曝光。

项目采用 **AGPL-3.0** 许可证。所有源文件头部必须保留版权声明模板（参见 `settings.gradle.kts` 中的注释块）。

## 技术栈与关键版本

| 技术 | 版本 | 说明 |
|------|------|------|
| Kotlin | 2.4.20 | 主语言，使用 KMP（Kotlin Multiplatform） |
| Compose Multiplatform | 1.10.1 | 跨平台 UI 框架 |
| Android Gradle Plugin | 9.1.1 | Android 构建，Gradle 9.3.1，compileSdk 37.1 |
| Koin | 4.1.0 | 依赖注入，编译期注解 + KSP 生成 DI 代码 |
| Koin Annotations | 2.3.1 | Koin 的 KSP2 注解处理器 |
| KSP | 2.3.12 | Kotlin Symbol Processing，KMP 按 Android/Desktop 目标配置 |
| Coil3 | 3.2.0 | 图片加载（`coil-compose` + `coil-network-okhttp`） |
| LuaJ | 4.0.2 | Lua 脚本支持（`luajava` + `lua54`） |
| LWJGL | — | 桌面端 OpenGL 渲染（`lib/lwjgl.jar` 等） |
| Javassist | 3.30.2-GA | 运行时字节码操作与注入 |
| OkHttp | 4.12.0 | 网络请求 |
| GeckoView | 157.0.20260924084938 | Android 内置浏览器内核，正式版从 R2 按需下载；详见 `docs/android-browser.md`、`docs/browser-kernel-distribution.md` |
| kotlinx.serialization | — | 序列化（通过 Gradle plugin 引入） |
| markdown renderer | 0.29.0 | `multiplatform-markdown-renderer` 用于渲染更新日志 |
| reorderable | 2.4.3 | Compose 拖拽排序 |

构建要求：**JDK 17+**；但编译目标与 toolchain 实际指向 **Java 21**（兼容 `androidx.core:core-ktx 1.16+` 等依赖）。

## 模块架构

项目包含 7 个 Gradle 子模块，依赖流向为：`rwpp-core-api` ← `rwpp-core` ← `rwpp-android` / `rwpp-desktop`。`rwpp-ksp` 作为 KSP 插件被 android/desktop 使用。独立 Swing 工具 `rwpp-mod-heap-tool` 依赖 `rwpp-core-api` 及桌面游戏库，在独立 JVM 中用真实核心和离屏 OpenGL 加载模组，测量堆净增及去重单位对象图；运行需完整桌面游戏资源和 native 库（见 `docs/mod-heap-tool.md`）。

| 模块 | 类型 | 职责 | 源文件数（约） |
|------|------|------|--------------|
| `rwpp-core-api` | JVM Library | 纯接口/数据模型层：Game、Net、Config、Event、Inject 注解、IO 等抽象；**无 Compose 依赖** | ~102 |
| `rwpp-core` | KMP (Android + Desktop JVM) | 共享 Compose Multiplatform UI + 核心逻辑；通过 `expect`/`actual` 实现平台抽象 | ~92 |
| `rwpp-android` | Android Application | Android 入口（`MainApplication`、`MainActivity`、`LoadingScreen`）+ `impl/` 平台实现 + `impl/inject/` 注入模块 | ~50 |
| `rwpp-desktop` | Compose Desktop Application | 桌面入口（`Main.kt` — Swing `JFrame` + `ComposePanel` + OpenGL `Canvas`）+ `impl/` 平台实现 + `impl/inject/` 注入模块 | ~55 |
| `rwpp-ksp` | KSP Processor | 编译期代码生成：扫描 `lib/` 中的游戏库 jar，为平台模块生成注入配置与元数据 | 2 |
| `rwpp-mod-heap-tool` | JVM Desktop Tool | 独立模组堆内存实测工具，真实核心加载、共享对象去重、批量分析与报告导出 | — |
| `rwpp-browser-kernel-test` | Android Test Host | 独立包名验证外置 Gecko 加载、真实子进程、论坛桥接和认证传输，不覆盖正式客户端 | — |

当环境变量 `JITPACK` 被设置时，`settings.gradle.kts` 会排除 `rwpp-android`、`rwpp-desktop` 、`rwpp-mod-heap-tool` 与 `rwpp-browser-kernel-test`，仅保留 library 模块，以支持 JitPack 发布。

## 代码组织

### rwpp-core-api（接口与数据模型）

包结构如下，所有接口与数据类均位于 `io.github.rwpp` 下：

- `app/` — `PermissionHelper` 等应用级能力抽象
- `command/` — 命令处理器
- `config/` — 配置模型（`Settings`、`CoreData`、`ServerConfig`、`Blacklist` 等）及 ConfigIO 抽象
- `core/` — 初始化与类加载器抽象
- `event/` — 事件总线（`GlobalEventChannel`、`Event`、`Listener`）及各类游戏事件（`game.kt`、`player.kt`、`world.kt`、`desktop.kt`）
- `external/` — 扩展/插件模型（`Extension`、`ExternalHandler`）
- `game/` — 游戏核心接口
  - `audio/` — 音效与音池
  - `base/` — `GameCanvas`、`GamePaint`、`BaseFactory`、`Difficulty`、`Rect`
  - `data/` — 玩家数据、房间选项、统计
  - `map/` — 地图、任务、回放、网络地图、XML 地图、迷雾模式
  - `mod/` — Mod 与 Mod 管理器
  - `team/` — 队伍模式
  - `ui/` — `GUI` 抽象
  - `units/` — 游戏单位、命令动作、内部单位、`GameObject`
  - `units/comp/` — 单位组件系统接口
  - `world/` — 世界接口
- `i18n/` — 国际化解析
- `inject/` — **注入系统的核心注解与运行时支持**
  - `annotations.kt` — `@InjectClass`、`@InjectClassByString`、`@Inject`、`@RedirectMethod`、`@SetInterfaceOn`、`@NewField`、`@Accessor`、`@RedirectTo`
  - `runtime/Builder.kt` — 运行时字节码注入构建器
  - `runtime/InjectApi.kt` — 注入 API
  - `InjectInfo.kt`、`InjectMode.kt`、`InterruptResult.kt`、`ClassTree.kt`、`GameLibraries.kt`、`BuildLogger.kt`
- `io/` — IO 工具
- `net/` — 网络层：房间列表解析、数据包定义、版本查询；`net/sync/` — 模组同步服务器客户端（DTO、key 推导、OkHttp 客户端）；**真正的单元测试集中于此**（`RwListParserTest.kt`、`ModSyncKeysTest.kt`、`ModSyncModelsTest.kt`）
- `ui/` — UI 工具接口
- `utils/` — 通用工具

### rwpp-core（共享 UI 与核心逻辑）

使用 KMP 的 `commonMain` + `androidMain` + `desktopMain`：

- `commonMain/kotlin/io/github/rwpp/`
  - `App.kt` — 根 Compose 应用，使用 `AnimatedVisibility` 管理页面切换
  - `impl/` — 通用实现基类（`BaseAppContextImpl`、`BaseExternalHandlerImpl`、`BaseNetImpl`、`BaseGameI18nResolverImpl` 等）
  - `ui/` — 各功能页面：主菜单、多人联机、房间、设置、Mod 管理、任务、回放、资源浏览器、扩展、Ban 单位、注入控制台
  - `widget/` — 自定义 Compose 组件（按钮、主题、加载动画、对话框、导航栏、滚动条等）
  - `widget/v2/` — 第二版组件（Brush、按钮动画、LazyColumn 滚动条、加载指示器）
  - `coil/` — 自定义 Coil `ImageableFetcher`/`ImageableKeyer`
  - `graphics/` — OpenGL 抽象（`GL20`、`GL30`、`ShaderProgram`）
  - `platform/` — 平台差异 `expect` 声明：`Back.kt`、`ContextMenuArea.kt`、`Graphics.kt`
  - `scripts/` — Lua 脚本注入与渲染支持（`LuaInjectInfo`、`Render`、`Scripts`）
  - `game/units/comp/` — 通用单位组件实现
  - `event/ComposeUtil.kt` — Compose 侧的事件工具
- `androidMain/` — Android 平台 `actual` 实现（`GL20.android.kt`、`GL30.android.kt`、`platform/Back.kt`、`platform/ContextMenuArea.kt`）
- `desktopMain/` — Desktop 平台 `actual` 实现（仅 `lwjgl.jar` compileOnly 依赖）

`commonMain/composeResources/` 下包含：
- `drawable/` — 图片资源（logo 等）
- `files/` — `bundle_en.toml`、`bundle_zh.toml`（国际化文本，由 `BaseGameI18nResolverImpl` 解析）
- `font/` — 字体资源

### rwpp-desktop（桌面端实现）

`src/main/kotlin/io/github/rwpp/desktop/`：

- `Main.kt` — 程序入口：`main()` 初始化 Koin、配置、游戏库加载，随后进入 Swing 事件循环创建 `JFrame` + `ComposePanel` + `Canvas`
- `swingApplication()` — 构建窗口、显示切换器（`DisplaySwitcher`）、聊天对话框、游戏内挂件对话框
- `GameSessionManager.kt`、`DisplaySwitcher.kt`、`OffscreenComposeRenderer.kt`
- `impl/` — 全部桌面平台实现（约 30 个文件），包括 `GameImpl`、`GameCanvasImpl`、`NetImpl`、`ModManagerImpl`、`GUIImpl` 等
- `impl/inject/` — **桌面端注入模块**（约 20 个），如 `GameInject.kt`、`NetPacketInject.kt`、`GuiInject.kt`、`NetworkInject.kt` 等，使用 `rwpp-core-api` 中的注解标记注入点

### rwpp-android（Android 端实现）

`src/main/kotlin/io/github/rwpp/android/`：

- `MainApplication.kt` — Application 入口
- `MainActivity.kt` — 主 Activity
- `LoadingScreen.kt` — 启动 Loading Activity（也是 `LAUNCHER` intent-filter 的入口）
- `ExternalHelperActivity.kt`、`FileHelper.kt`、`OffscreenSurfaceView.kt`
- `impl/` — Android 平台实现（约 30 个文件），命名与桌面端一一对应
- `impl/inject/` — **Android 端注入模块**（约 15 个）

Android 端有大量资源需要从原版铁锈战争客户端提取（assets、res/drawable、res/raw 等），`.gitignore` 已将这些路径排除。

### rwpp-ksp（编译期代码生成）

`src/main/kotlin/io/github/rwpp/ksp/`：

- `MainProcessor.kt` — 扫描 `@InjectClass`、`@SetInterfaceOn`、`@RedirectTo` 等注解，使用 Javassist 分析 `lib/` 下的游戏 jar，生成注入元数据
- `MainProcessorProvider.kt` — KSP 处理器提供者
- `resources/META-INF/services/...` — SPI 注册文件

构建参数通过 `ksp { arg(...) }` 传入：
- `outputDir` — 生成代码输出目录
- `lib` — 处理哪个库（桌面为 `game-lib`，Android 为 `android-game-lib`）
- `libDir` — `lib/` 根目录路径
- `pathType` — 注入函数路径风格（`Path`）

## 构建与运行

### 常用命令

```bash
# 桌面端 fat jar（当前 OS）
./gradlew :rwpp-desktop:packageReleaseUberJarForCurrentOS

# Linux 完整包（自动配置 JDK 21 / Python 3.9+，原版 ZIP 放 build/Rusted-Warfare-linux.zip）
./packaging/build.sh linux --channel official

# Windows Inno Setup 安装包（需要 Inno Setup 6.5+）
./gradlew :rwpp-desktop:packageInnoDistribution

# 运行测试（rwpp-core-api 与 rwpp-core 中的测试）
./gradlew :rwpp-core-api:test
./gradlew :rwpp-core:test

# Android Debug APK
./gradlew :rwpp-android:assembleDebug

# Android Release APK（签名见 build/key/keystore.properties）
./gradlew :rwpp-android:assembleRelease
```

Gradle JVM 参数在根目录 `gradle.properties` 中定义（`-Xmx2048M`）。

### 构建前准备

1. 确保 `lib/` 目录中的游戏库 jar 存在：
   - 桌面端需要 `lib/game-lib.jar`
   - Android 端需要 `lib/android-game-lib.jar`
2. Android 若缺少 assets/res，需从本地已安装的铁锈战争客户端对照补齐。
3. Android Release 签名：`build/key/release.keystore` + `build/key/keystore.properties`（`gradlew clean` 不会删除 `build/key/`）。
4. Windows 安装包需要 JDK 21 和 Inno Setup 6.5+（`ISCC.exe`）。`build/build.ps1` / `packaging/build.ps1` 自动检测并配置本次打包环境，缺少工具时优先通过 WinGet 安装，无 WinGet 或安装后仍不可用时下载并校验官方固定版本，配置到 `%LOCALAPPDATA%\RWJS\BuildTools`（JDK ZIP、Inno 当前用户便携模式）。Inno 版本须读取真实编译引擎，不能依赖可能为 0.0.0.0 的 EXE 文件版本；WinGet“无可用升级”应重新检测工具。`-NoInstall` 禁止安装，`-Check` 只检查。Windows 原版 ZIP 默认放在 `build/build.ps1` 同级，命名为 `Rusted-Warfare-win.zip`；可用 `-GameArchive` 覆盖。根 `clean` 必须保留同级 ZIP。
5. 若首次运行或注入配置变更，`rwpp-desktop` 会在启动时进入「应用注入配置」模式，完成后自动重启。
6. Linux 入口自动检测 Python 3.9+ 和完整 JDK 21，缺失时使用 apt-get / dnf 安装并配置当前进程环境；`--check` / `--no-install` 不安装软件。默认将 `Rusted-Warfare-linux.zip` 放到 `build/build.sh` 同级，显式 `--game-archive` 优先。根 `clean` 保留 Windows 与 Linux 同级 ZIP 和两份 `build/client-api-*.json`。根 `build/` 只纳入这两份 API 配置。

### Git 工作树（worktree）使用指引

功能/代码修改可直接在当前检出目录（包括主检出）中进行，是否使用专用 worktree 按任务需要决定。选择使用 worktree 时，可参考以下流程：

1. `git worktree add ../TXJS-<特性名> -b feature/<特性名>` 创建工作树；
2. **立即**按下方一键同步命令同步本地必需文件（否则 Android 构建、签名、注入元数据生成会失败）；
3. 在 worktree 内完成开发、测试与验证（提交信息使用中文）；
4. 回主仓库 `git merge <特性分支>` 合并到 `main` 并确认测试通过；
5. `git worktree remove ../TXJS-<特性名>` 删除工作树，并删除已合并的特性分支。

新建 git worktree 时，`.gitignore` 排除的本地文件**不会**进入新工作树，但构建/测试依赖其中一部分。**创建 worktree 后必须立即把这部分文件同步过去**，否则 Android 构建、Release 签名、注入元数据生成会失败。

**这是每次创建工作树的必做步骤，不得等用户要求打包时再补。** 无论通过 Git 命令、Claude 工具还是桌面应用自动创建，助手进入新工作树后都必须先检查并补齐下方文件，使用户可直接在该工作树构建 PC JAR、Windows 安装包及 Android Debug/Release APK。同步源优先使用同一仓库的主检出目录（通过 `git worktree list` 确认）；当前会话所在的旧工作树可能也缺依赖，不能把「旧工作树不存在」当作无需同步。只复制构建所需的本地文件，不覆盖目标中已修改的受 Git 跟踪源码或已有不同配置；有差异时先确认。源目录也缺失时明确报告缺项及受影响的构建目标，不能宣称已具备打包条件。

必须同步的文件（相对于仓库根）：

- `local.properties` — Android SDK 路径（无此文件 Android 模块无法配置）
- `packaging/game-archive.local.txt` — PC 原版 ZIP 的兼容自定义路径（未使用 build 同级 ZIP 时使用，可继续引用本机 ZIP）
- `packaging/game-root.local.txt` — 兼容旧 Windows 流程的本机游戏根路径
- `build/key/`（`release.keystore`、`keystore.properties`）— Android Release 签名
- `build/*.ps1`、`build/*.sh` — 本机打包入口（维护实现位于 `packaging/`）
- `build/Rusted-Warfare-win.zip` — Windows 原版资源包（若本机使用同级 ZIP，工作树也需同步此文件）
- `build/Rusted-Warfare-linux.zip` — Linux 原版资源包（若本机使用同级 ZIP，工作树也需同步此文件）
- `rwpp-android/src/main/assets/` 全部 — 从原版客户端提取的资源（约 23MB）
- `rwpp-android/src/main/res/` 下被忽略的文件（drawable/anim/raw/values 等，从原版客户端提取）
- `listserver/` — 列表服务器资料

不需要同步：`.gradle/`、`.idea/`、`.kotlin/`、`.claude/`、`.codegraph/`、各模块 `build/` 与 `bin/` 输出、`build/` 下的临时子目录（`artifacts/reports/tmp/tmp-decompile/wix311/wt-verify`）、日志、桌面运行时目录（`generated_lib/`、`maps/`、`units/` 等）、本机用户配置（`io.github.rwpp.config.*.toml`）。`lib/*.jar` 已全部纳入 git 跟踪，worktree 自带，无需复制。

在主仓库根目录执行以下命令一键同步（Git Bash；把 `<worktree路径>` 换成实际路径）：

```bash
git ls-files --others --ignored --exclude-standard -z \
  | grep -z -v -E '^\.(gradle|idea|kotlin|claude|codegraph|cursor)/|^rwpp-[a-z-]+/build/|/bin/|^build/(artifacts|reports|tmp|tmp-decompile|wix311|wt-verify)/|\.log$|^generated_lib/|^extension/|^maps/|^units/|^resource_generated/|^io\.github\.rwpp\.config\.' \
  | tar --null --files-from=- -cf - | tar -xf - -C <worktree路径>
```

同步后必须在新工作树完成以下检查：

- 按清单核对文件确实已落盘；Android `assets/` 和被忽略的 `res/` 按相对路径、文件数及大小与源目录比对，不能只检查目录存在。
- 确认 `local.properties` 指向本机有效的 Android SDK；确认 `packaging/game-archive.local.txt` 指向有效且完整的原版 ZIP（Linux 包需 Linux x64 原生库，Windows 包需 Windows x64 DLL）；旧 Windows 流程也可用 `packaging/game-root.local.txt` 指向原版目录。游戏资源可继续引用该本机路径，无需复制到每个工作树。
- 确认 `build/key/keystore.properties` 引用的 keystore 在新工作树可解析且存在；必须沿用原有 Release 签名，禁止为补齐依赖重新生成密钥。密钥及密码只作本地复制与校验，不输出内容、不纳入 Git 提交或上传。
- 确认 Java 21、Android SDK、Inno Setup 6.5+（或 `INNO_SETUP_COMPILER`）等本机工具可用；这些工具不复制进仓库，缺失时报告。
- 在新工作树运行 `./gradlew :rwpp-core-api:test` 冒烟验证，并告知同步结果及未满足条件。冒烟测试不能替代双端实际打包和运行测试；未执行完整构建时明确说明，不自动安装或发布客户端。

用户可在工作树根目录使用 `powershell -NoProfile -File ./packaging/build.ps1 installer -Channel official` 构建 PC 安装包，或使用 `powershell -NoProfile -File ./packaging/build.ps1 android-release -Channel official` 构建 Android 正式 APK；`desktop`、`android-debug` 分别用于 PC JAR 与 Android 调试包。产物位于该工作树自己的 `build/artifacts/<目标>-official/`，不依赖先合入 `main`。

Linux 使用 `./build/build.sh linux --channel official`（本机入口）或 `./packaging/build.sh linux --channel official`（仓库入口）生成自带 Java 21 的完整包，产物在 `build/artifacts/linux-official/`；先用 `--check` 检查依赖且不安装。`installer` 在 Linux 是完整包别名，在 Windows 继续生成 Inno Setup EXE。原版 ZIP 优先级为命令行 `--game-archive` / `-GameArchive` → `build/Rusted-Warfare-linux.zip`（Linux）或 `build/Rusted-Warfare-win.zip`（Windows）→ `RW_GAME_ARCHIVE` → `packaging/game-archive.local.txt`。详见 `packaging/README.md`。

### 发布产物

- 桌面端：fat jar 配合 `launcher.bat` 使用；Windows 安装器由 `packaging/inno/` 生成到 `build/installer/RWJS-Setup.exe`，`packaging/build.ps1 installer` 收集到 `build/artifacts/installer-<渠道>/` 并生成发布分卷。
- Android：`rwpp-android/build/outputs/apk/` 下生成 APK

### 自动更新（R2 与旧版 Gitee Release）

浏览器组件独立版本在 `packaging/browser-kernels.properties` 中维护，运行时从共享索引选择兼容的组件。保留仍受支持的组件清单和完整分卷，校验分卷、完整 ZIP 和解压文件的 SHA-256。升级安装后提示重启。详见 `docs/browser-kernel-distribution.md`。

- 正式版的 `Net.getLatestVersionProfile()` 和浏览器组件共读 R2 的 `update/version.json`。客户端从 `platform_versions` 选择 Windows 或 Android 的版本，兼容只提供 `tag_name` 的既有清单，安装包和 SHA-256 下载地址取自 `assets`。
- 正式渠道的 R2 上传文件集中在 `build/artifacts/release-<版本>/upneed/update/`。先上传安装包、SHA-256 和新内核文件，再上传 `version.json`。打包脚本保留已发布的其他条目。详见 `packaging/README.md`。
- 旧客户端沿用 Gitee Release 和 ZIP 分卷。`UpdatePackageDownloader` 共用流式下载及校验。Windows 用 `/RWJS_UPDATE=1 /SILENT /SP- /NORESTART /LOG` 启动 Inno 安装器，Android 使用系统安装器并沿用原签名。

## 平台抽象模式

`rwpp-core/src/commonMain/` 中通过 `expect` 声明平台差异：

| 文件 | 职责 |
|------|------|
| `platform/Back.kt` | 返回/回退导航 |
| `platform/ContextMenuArea.kt` | 右键/长按菜单 |
| `platform/Graphics.kt` | 图形初始化 |
| `graphics/GL20.kt`、`graphics/GL30.kt` | OpenGL 接口抽象 |

Android `actual` 实现在 `rwpp-core/src/androidMain/`；桌面 `actual` 实现在 `rwpp-desktop/src/main/kotlin/io/github/rwpp/desktop/impl/` 中（部分直接内联实现，部分通过独立类）。

## 引擎线程契约（踩过坑，务必先读）

两端的真实线程模型**不对称**，不要想当然对齐：

- **桌面端**：引擎写操作约定投游戏线程——`AbstractGame` 的大量方法用 `post {}`（`RWPPContainer` channel，主循环消费）包住引擎调用。
- **桌面模组重载**：普通重载必须持有游戏线程的主 GL 上下文，排队超时只能撤销未开始任务，禁止回落到 IO 内联。房内保连接解析通过 `DesktopReloadGlContext` 在工作线程绑定 LWJGL 共享上下文，主游戏线程继续网络 tick 并跳过绘制；不要把耗时解析迁回主循环。
- **Android 端**：原版大量引擎入口**隐含 UI 线程依赖**（会触碰 Android View/Activity 路径），原版就在 UI 线程调用它们，与主循环之间靠引擎监视锁（`k`）互斥。`LevelSelectActivity.loadSinglePlayerMapRaw`、`ae.r()/s()` 等即属此类。**曾把 `hostNewSinglePlayer`/`startNewMissionGame` 迁入 `mainThreadChannel`（游戏线程）导致：点沙盒闪退（游戏线程抛异常致死）、任务/生存启动动作积压丢失、直到多人对局开新主循环才被冲刷执行（commit `bfc6cb2`，已全量回滚）。**
- 因此：`Game.post` 只表示「在游戏主循环线程上执行」，**不等于**「引擎写操作都可以/应该投进来」。任何引擎调用要换线程，必须逐点核实其线程依赖（是否触碰 View/Activity、是否需 GL 上下文、是否阻塞）并**真机验证**；阻塞型网络操作（`directJoinServer` 的连接）无论如何不得投游戏线程（会停掉保活泵）。
- Android 进入遭遇战/沙盒时 Compose 的一次性卡顿（UI 线程跑 `loadSinglePlayerMapRaw`）目前视为原版固有行为保留，未找到安全迁移方案前不要动。
- 跨线程可见的会话标志（Android `isSinglePlayerGame`/`isGaming`/`isReturnToBattleRoom`/`gameOver`/`questionOption`）用 `@Volatile`。
- **Android 后台保活**（`BackgroundKeepAlive` + `KeepAliveService`）：多人判定须用 `bU.C && !bU.G`（单人遭遇战/沙盒也会置 C）。连接 token 在等待旧退房/预同步前于 Main 申请前台服务，finally 释放；短暂失连保留 10s 宽限，显式退房立即清除。服务启动按 generation 确认，旧销毁回调不得覆盖新请求。后台网络泵在原游戏线程、引擎锁 `ai` 内运行，20Hz 的等待在锁外；与保连接重载/看门狗共用互斥。除 `onActivityStop` 外，原版 700ms Timer 执行时也需检查连接并用 `i.ap()` 清除旧 Timer。CPU 锁仅后台持有（120s 期限、30s 续期）；WifiLock 仅 Android <34 使用后台有效的 HIGH_PERF。原版恢复、异步准备和资源目录音乐回调均受前后台门控，不跳过后台退房的菜单刷新。房主后台不推进模拟；Doze/厂商省电仍需设备验证。详见 `docs/android-background-keepalive.md`。

## 导航与 UI 架构

### 启动器动画与性能

动画设置统一经 `Settings.setUiAnimationsEnabled()` 写入、`uiAnimationsEnabled()` 读取，`RWPPTheme` 同时控制 Material 内部动效和波纹。禁用时无限动画必须退出组合，加载器显示静态不定进度；真实进度/业务超时仍继续。不要用动画完成作为邀请等业务计时依据。动画值尽量在布局/绘制阶段读取。当前 Material3 1.9.0-beta03 的 MotionScheme 适配集中在 `widget/UiMotion.kt`，升级依赖须运行两端编译、`UiMotionTest` 和 `ThemeSettingsUiTest`。详情见 `docs/ui-performance.md`。

Windows 透明菜单优先由 `DesktopLauncherOverlay` 的原生 `ComposeDialog` 承载，菜单局部选择 Direct3D；显式软件模式、初始化失败和设备回退保留 Swing 兼容路径。不要把正常菜单恢复为整窗 SwingGraphics 回读/透明窗提交，也不要临时改全局渲染属性来选择菜单后端。局部 Renderer 回调只在首次 `pack()` 初始化期间生效，之后必须允许真实设备回退；正常路径只组合一次 App，游戏 Canvas 句柄和父容器不变。验证运行 `DesktopMenuBackgroundWindowTest`、`DesktopNativeMenuInputWindowTest`、`DesktopStartupWindowTest`、`MatchStartLoadingWindowTest`。页面纯文件扫描使用 `PageFileLoadState`，引擎字段先在原线程捕获；不要直接把包含原版 UI/GL 调用的整组接口移到 IO。

游戏线程经 `GameSessionManager.returnToMenu()` 返回启动器时只排 EDT 任务，不得恢复为同步等待：Windows 显示原生菜单的 `pShow` 可能等待 LWJGL 线程响应，`invokeAndWait` 会形成互等。引擎清理继续由原调用方执行；EDT 调用保持同步，旧返回任务由新开局代次作废。验证 `GameSessionManagerReturnTest` 和真实对局开始/返回，普通 Canvas 窗口测试不能替代原生消息泵验证。

### 局内辅助渲染

攻击范围圈、目标线、改进血条、快速选择、局内时间/延迟、范围快捷按钮和保护/巡逻放大按键走两端 `UnitAssistInject` / `InGameHudInject` 的**原生引擎渲染与输入回调**，默认关闭，可在设置「游戏玩法 → 局内辅助」独立开启。共享规则在 `rwpp-core-api/game/ui/InGameAssistRules.kt`，共享绘制在 `rwpp-core/game/InGameAssistRenderer.kt`。禁止恢复旧 `OffscreenSurfaceView`、离屏 Compose 整屏纹理上传、忙等线程与逐单位组件列表。保连接重载期间跳过绘制/选择；迷雾按原版可见性过滤，选择在引擎 HUD 回调内完成并消费按钮抬起事件。`GameUnit.attackRangeHighlighted` 仅为本地显示字段。详情及验收清单见 `docs/in-game-assists.md`。

项目**未使用**任何第三方导航库。页面级导航的单一事实来源是 `rwpp-core` 的 `ui/LauncherPage.kt`：密封类 `LauncherPage`（`MainMenu`/`SinglePlayer`/`Mission`/`Survival`/`Multiplayer`/`Room`/`Replay`/`Settings`/`Mods`/`Extensions`/`ResourceBrowser`/`Esports`/`OpenSourceInfo`/`Themes`）+ 全局 `launcherPage` 状态 + **页面返回栈**。

- `navigateTo(page)`：**压栈前进**（当前页入栈，与当前页相同则忽略）；`navigateBack()`：**返回上一级**（弹出栈顶，栈空回主菜单）；`closePage(page)`：仅当当前页匹配时才 `navigateBack()`（过期调用自动忽略）。子页面退出应回到父页面——如「单人游戏 → 遭遇战/沙盒 → 房间，退出房间回单人游戏」。
- `resetNavigation(page)`：**硬跳转**（清空返回栈直达目标页），用于被踢回列表、接受房间邀请、房内同步取消退房等放弃导航上下文的系统驱动转场。
- 旧的 11 个 `UI.showXxxView` 布尔量（`showMultiplayerView`、`showSettingsView`、`showRoomView`、`showMissionView`、`showModsView`、`showExtensionView`、`showReplayView`、`showResourceBrowser`、`showSinglePlayerView`、`showSurvivalView`）保留为 `pageBinding(page)` 读写代理（读 = 当前页是否为该页；写 true = `navigateTo`，写 false = `closePage`），既有调用点零改动；新代码请直接使用 `navigateTo`/`navigateBack`/`resetNavigation`/`launcherPage`。
- **上层叠加页**不参与页面级互斥：账号页（`UI.showAccountView`）与好友页（`UI.showFriendsView`）保持独立布尔量，可合法叠加在房间页之上（房间内邀请好友就地登录、房间名片发私信）。
- 页面动画由 `LauncherPageHost` / `LauncherOverlayHost` 内的 `AnimatedVisibility` 呈现；`launcherPage == LauncherPage.MainMenu` 且无叠加页打开时显示主菜单（`UI.UiProvider.MainMenu`）。返回栈中只有栈顶页面可交互；退出动画中的页面仍在组合内，但不能接收返回或指针点击。父页面在子页面打开期间退出组合，返回时重组。
- 导航写入函数会检查 UI 线程；IO 加入成功回调必须切到 `Dispatchers.Main.immediate` 后导航。账号、好友、页面的交互优先级从高到低，两个叠加页均绘制在房间之上，并拦截空白区域点击。桌面 `BackHandler` 统一分派给最后注册的可用处理器，用 `rememberUpdatedState` 更新回调；通过 Swing EDT 执行，避免同步键盘广播与 Main 等待死锁。

`UI.kt` 中维护了一些全局 UI 状态（`UI.warning`、`UI.question`、`UI.dialogWidget`、`UI.showNetworkDialog` 等），通过 Compose 重组驱动弹窗与覆盖层。

## 会话生命周期（GameSessionController）

`rwpp-core` 的 `core/GameSessionController.kt` 是游戏会话（单人遭遇战/沙盒、多人加入/开房、任务、回放）生命周期的单一事实来源，阶段为 `IDLE → STARTING → IN_ROOM → CLOSING`（`sessionPhase`，信息性标记）。

- **新会话必须经 `beginSession { setup }`**（挂起函数）：互斥覆盖等待旧退房和整个 setup，期间重复请求返回 null，不排队开启第二个会话。旧清理取消或失败会向上传播，不放行 setup。引擎调用保留调用方原有线程；控制器只将阶段写入切到 Main，不能据此把 Android 引擎入口搬到游戏线程。
- **房间退出统一经 `scheduleClose { cleanup }` 登记**：清理在控制器持有的独立 Main 作用域执行，不随 App 重建取消。等待房间退出动画真正完成并 dispose 后，再执行 `cancelJoinServer`/`onBanUnits`/`disconnectAndWait`，不使用固定毫秒延迟猜测 UI 生命周期。重复退出不会取消正在进行的清理；新会话等待其 `Deferred` 完成。
- `disconnectAndWait` 等待 `DisconnectEvent` 订阅者完成；模组 Presence/房主会话清理、公示撤销所派生的任务也由订阅者等待，避免旧任务迟到清空新会话或撤销新公示。应用阶段的原版回落任务继续保留。事件拦截立即停止后续订阅者（含同优先级），普通订阅者异常记日志后仍执行其余清理订阅者。
- 被踢回列表、引擎断连、房内同步取消退房等**绕过 `scheduleClose` 的结束路径**，调用 `onExternalSessionEnd()` 同步阶段标记。
- 房间视图打开（进房/开房成功）调 `onRoomOpened()`。
- 注意：本控制器只串行「开始/结束」的时序，不镜像引擎房间状态；引擎仍是房间状态的真身。

### 局内启动器后台开销

- Android 核心在注入后通过 `OptimizedGameDexCompiler` 转为 DEX，必须显式开启 `CfOptions.optimize=true`。旧 `javassist.android.DexFile` 包装器默认关闭优化，Release 打包不会替它开启。覆盖安装由既有安装标记作废旧 DEX；修改转换路径须跑 `OptimizedGameDexCompilerTest`（含完整生产注入转换）和 Android Release 编译。对照包已有用户反馈改善，但不代表桌面端问题已解决；详情见 `docs/in-game-performance.md`。
- 模组游玩统计的本局生效集合由两端 `GameImpl` 的 `ModPlaytimeSnapshotCache` 捕获一次；每秒只采样轻量状态。模组重载前后调用 `invalidateModPlaytimeSnapshot()`，加载/损坏状态不得读取单位注册表。
- 本地统计哈希缓存位于应用内部 `cache/mod-playtime-hashes-v1.json`，只用于统计身份；新增导入/替换/删除入口应在写入前调用 `ModPlaytimeHashCache.sourceChanged()`，不得替代同步传输校验。
- `LauncherVisibility` 由平台画面切换/生命周期维护；不可见时暂停好友/私信、房间采样/名片/同步 peers 等界面轮询，恢复时补刷。协程内部直接收集可见性流，不能依赖隐藏 Activity 的 Compose 重组。账号在线、身份公示和模组同步 TTL 心跳及引擎保活继续运行。
- 实现边界、回归命令与待做的真机 FPS 对比见 `docs/in-game-performance.md`。

### 房间状态快照（RoomSnapshotStore）

`rwpp-core` 的 `core/RoomSnapshotStore.kt` 是等待房间核心状态（玩家列表、地图名/地图类型、房主状态）的**单一采样点**：`App.kt` 在 `RefreshUIEvent`（引擎→UI 的既有刷新漏斗）上于 Main 线程 `resample(game)` 一次，房间 UI 只 `collectAsState()` 采集不可变的 `RoomSnapshot`，不再在组合中直读这些引擎字段；玩家列表的去重/按队伍排序（防 `connectHexId` 撞 key 崩溃）也在采样时完成。房间内的本地动作（踢人/换队等）经 `updateAction` 追加一次即时重采样。锁房状态、开局单位选项、实时 ping 等可写/高频字段仍由旧的 `remember(update)` 翻转驱动，后续逐步迁移。

## 依赖注入（DI）

使用 **Koin 4.0.1**，采用编译期注解 + KSP 生成代码的方式：

- 模块定义：
  - `rwpp-core-api`：`ConfigModule`
  - `rwpp-desktop`：`DesktopModule`
  - `rwpp-android`：`AndroidModule`
  - `rwpp-core`：`CompModule`
- 在入口中通过 `startKoin { modules(...).module }` 组装
- 组件内通过 `koinInject<T>()` 获取依赖
- Koin KSP 生成代码输出到 `build/generated/ksp/main/kotlin`（已加入 `sourceSets`）

## 运行时注入系统（Javassist）

这是本项目最核心的底层机制：通过自定义注解 + KSP 生成元数据 + Javassist 运行时修改游戏库字节码，将启动器逻辑「缝合」进原版游戏。

流程：
1. **编译期**：`rwpp-ksp` 扫描平台模块中的 `@InjectClass` / `@Inject` / `@SetInterfaceOn` / `@RedirectMethod` / `@RedirectTo` 注解，结合 `lib/` 下游戏 jar 的类结构，生成注入配置（`RootInfo`）序列化到 `build/generated/config.toml`
2. **运行时**：`Builder`（在 `rwpp-core-api` 的 `inject/runtime/` 中）读取配置，使用 Javassist 对游戏类进行方法重写、插入、重定向、接口嫁接等操作
3. 生成的修改后类库输出到 `generated_lib/`，由自定义类加载器加载

注入模式（`InjectMode`）：`Override`（覆盖原方法）、`InsertBefore`（插入前置逻辑，要求返回 `Any`）等。

## 模组同步（带外方案）

**游戏联机通讯完全保持原版**，模组同步是启动器自身的带外功能，不注入任何自定义联机包。加入者优先尝试 TServer 同端口 Direct；只有对端未识别 Direct 时才走 relaymod v2 的**先进房再同步**路径（模组未下完也能立即进房聊天，进度显示在玩家列表该玩家名字旁，见下「握手放行」）。

- **TServer Direct**：`rwpp-core-api/net/sync/direct/` 使用独立 TCP 控制 Socket，一连接一请求，默认探测 v2 前缀 `TXJSMD2\n`；只有尚未识别合法 v2 MANIFEST/ERROR 时才可探测 v1 `TXJSMD1\n`，两个版本均未识别才可回落 relay。合法 v2 错误不能通过降级绕过；v1 兼容路径不预留槽位。入房前的统一 Loading 链覆盖手动 IP、列表直连、收藏与邀请：v2 先按 scope 预约真实容量，再完成缺失下载、断点续传、完整 SHA-256、二次 manifest 复核、普通 `modReload(forceImmediate=true)`、核心单位 checksum 校验与平台握手准备（双端保留原版 init 缓存）、重载后第三次 manifest 复核，最后调用原版连接。空清单也必须禁用多余 Mod，重载沿用双端原有线程/GL 契约。独立心跳与到期观察覆盖下载、重载和真实注册，直到 RENEW 返回 `admitted` 才确认成功并关闭预约；取消/失败尽力 RELEASE，已注册后的 RELEASE 不踢玩家。凭证仅填入原版包 160 已有 query 字段 `txjsmd2_<短期token的64位小写hex>`，不改变加入地址、relay UUID、游戏包号或双端 `directJoinServer` 接口，不接管游戏 Socket，不跳过原版版本、密码与 checksum 检查。Direct 路径不调用 relay `preJoinSync`、不创建 Presence、不使用保连接重载。Loading 取消必须关闭活动 Socket，临时文件未校验不得发布；文件帧仍须流式读写并限制单项及总大小。协议与生命周期详见 [TServer Direct v2](docs/tserver-direct-mod-sync-v2.md)。
- **中转服务端**：独立 Go 服务 `relaymod`（源码在 `D:\workspace\RW\relaymod`，非本仓库模块），部署在公网 IPv4；仅标准库 `net/http`。房间同步记录（清单 + TTL + secret + `host_units_checksum`）与内容寻址 blob（按 SHA-256 去重存储）；另提供加入者进度 Presence（内存态，45s TTL，不落盘；新建 PUT 返回一次性 `peer_secret`，后续须 `X-Peer-Secret`；连接 IP 仅房主可见）。`GET .../peers` 双通道：房主 `X-Secret` 得全量（含 ip），加入者 `X-Peer-Secret` 得脱敏列表。Direct 与该 HTTP 服务完全独立。
- **模组上传账号认证与 R2 直传（协议 v2）**：分享房主必须登录 UAS，下载及加入者 Presence 仍免账号登录。房主上传仅走 R2 直传。客户端先无凭据请求 `/api/v1/capabilities`，仅选择声明 `protocol_version >= 2`、`upload_auth_required=true`、`upload_enabled=true` 和 `r2_direct_upload=true` 的 HTTPS 节点，本机联调允许回环 HTTP。房主单次会话固定节点，使用 `X-App-Key` 和 Bearer token 调用控制接口，文件查缺、领取票据和确认上传均携带房间 query `key`。客户端向 R2 签名地址流式上传，请求只带对象存储所需的头。加入者找到可用清单后，在同一节点读取后续清单、获取 R2 下载地址和维护 Presence。relay 每次房主请求实时向 `/users/me` 核验，并验证持久化的 `owner_user_id` 和房间 secret；ready 确认清单文件齐全。房主客户端固定账号会话快照；登出或切号立即取消上传、轮询和心跳，使用原凭据尽力清理。relay 返回 401/403 时结束分享并显示登录或权限提示。直传失败时可点「重新分享」，同一房间保留原房间 secret 供同账号恢复，断线清除。旧任务 UI 回写受会话代次限制。relay 必须配置 `account_api_url`、`account_app_keys` 并启用 R2 直传。UAS 无需新增接口，房内名片缓存不用于上传。回归覆盖 `ModSyncAuthenticationTest` 和 `R2ModSyncTest`。部署及迁移规则见相邻 relaymod 仓库 README。
- **客户端协议层**：`rwpp-core-api` 的 `net/sync/` —— `ModSyncModels.kt`（DTO，snake_case 与 Go 对齐）、`ModSyncKeys.kt`（relay 房间 key 推导：`code:<短码>`、发布后绑定 `sid:<server_id>` 别名；直连 IP 房不提供 relay 同步）、`ModSyncClient.kt`（OkHttp，多 baseUrl failover；Presence 带 peer/room secret）。
- **编排层**：`rwpp-core` 的 `core/ModSyncController.kt` ——
  - 房主侧：开房勾选「传输模组」后进房拿到短码即注册（status=preparing，含 `hostUnitsChecksum`）→ `files/check` 查缺 → 上传缺失 blob → ready → 60s 心跳续期 → 发布列表后绑定 sid 别名 → 离房（`DisconnectEvent`）注销；注册成功后每 1s 带 `X-Secret` 拉 peers；可 `clearHostPeers()`。
  - 加入者侧：`NativeRoomEntry` 在 `directJoinServer` 前调用 relaymod `preJoinSync`。短码或列表等入口能推导房间 key 时，所有候选 key 和镜像共用 2 秒清单发现预算。清单缺失、服务不可达、响应无效或预算耗尽时继续连接游戏。取消入房会中止发现并结束本次加入。找到有效清单后，本地集合已一致时直接连接游戏，否则上报 `joining` Presence 并启动心跳，等约 1.5 秒（`JOIN_SETTLE_MS`，给房主留出轮询窗口）后连接。进房成功后 `onJoinedRoom` 启动 `runPostJoinSync`：preparing 轮询（≤60s，上报 `waiting_host`；轮询中 404=房主已注销则失败退房）→ diff 本地（三路匹配）→ 下载缺失（`downloading`，房间内联进度条 `RoomSelfSyncBar`，不再弹阻塞卡片）→ 启用 + **`modReloadKeepConnected` 保连接重载**（`applying`，见下「连接态重载红线」）→ 双校验（本地集合命中 + `getUnitsChecksum()` vs 清单 `hostUnitsChecksum`）→ 等 `gameRoom.isConnecting` 连续稳定约 1s（已断则保持 `applying` Presence 并用本轮地址 `directJoinServer` 重连，再等稳定，失败 `failInRoom`）→ `synced` 心跳保留至开局/断线。失败/取消（`cancelInRoomSync`）提示、自动退房并**直接**清 Presence/心跳（不只依赖 `DisconnectEvent` 兜底——连接已死时它不会来）。进房窗口期内被踢由 `onKickedDuringSyncEntry` 静默重试（≤2 次，平台层被踢告警钩子抑制弹窗）；重试期间 `finishJoinerPresence` 保留 Presence，重试成功直接打开房间视图并 `onJoinedRoom`。Presence upsert/`listPeersAsPeer` 失败同一错误只 warn 一次并指数退避（2s→8s，须短于 45s TTL）；旧 relay 拒绝 `phase=synced` 时回退 `applying` 心跳保 TTL（房主开局门控会视该玩家未完成，**必须先部署承认 `synced` 的 relaymod**）。
- **连接态重载红线（踩过坑）**：已连接在房时**禁止**走 `modReload`/`runReloadCore`（`t.f()`/`t.q()`，桌面端 `B.e()`/`B.x()`）：`t.f()` 停掉游戏主循环后，网络保活泵（`ae.l()`/`ae.a(float)` tick，由主循环每帧驱动）停摆，连接被超时断开（`ae.C=false`，聊天发送退化为无名字的本地回显）；`k.bo=true` 被网络 tick 读到会直接 `queDisconnect`；`t.q()` 重建菜单态并**清空玩家数组**，直接摧毁房间状态。更进一步：**禁止把 `bW.a()` 投进 `i.b`/`a(float,int)`**——Android `Game.post` 在主循环 InsertBefore **同步 invoke**，单位解析占满主循环同样导致保活停摆（重模组可达数十秒，远超原版超时）。保连接重载只做「保存 → ModReloadSelection → `bW.a(false,false)`」（先例：`modSaveChange`），在**当前协程线程**跑解析；置位 `KeepConnectedReload` 期间主循环只泵网络并 `InterruptResult` 跳过单位 tick，主循环超过约 50ms 未进入则看门狗补泵。apply 后必须等 `isConnecting` **连续稳定约 1s**（`directJoinServer` 在 relay TCP 成功即返回，随后 `PACKET_RECONNECT_TO` 还会再断），已死则保持 `applying` 并重连，禁止留在可打字的僵尸房。房内同步期间 App 层抑制重载弹窗与下载卡片（`inRoomSyncActive`），进度由 `RoomSelfSyncBar` 行内呈现。
- **应用阶段取消回落原版**：等待/下载取消仍立刻退房。`applying` 时先关房间回多人列表，再弹不可关闭的「正在取消」框（`cancellingReload`）；`KeepConnectedReload.requestAbortToVanilla()` + 两端 `CustomUnitLoadInject` 在 `ag.a(String,int,boolean,b,String,String)` 对自定义模组抛 `ReloadAbortToVanilla`（当前模组仍会跑完），随后全关模组并再跑一次原版-only 保连接重载（不广播 `ReloadModEvent`）。Android 此时**禁止**立刻 `activityResume`/`i.q()`（`ag.m` 会扫单位表，与工作线程重建撞车 → `ConcurrentModificationException`）；须等回落结束、闸门仍开时由 `refreshMenuAfterDisconnect` 再跑，然后才 `KeepConnectedReload.end()`。`DisconnectEvent`/`clearRoomPresence` 在 `cancellingReload` 期间不得取消回落 job。不恢复进房前启用集合；OOM 后跳过第二次重载。
- **核心单位 checksum 与模组内容校验分开**：两端 `Game.getUnitsChecksum()` 读取原版 init 时保存的稳定核心缓存：桌面 `l.z()`（字段 `d`）、Android `k.r()`（`game.i.c`）。桌面 `am.bM()` / Android `ce.bt()` 只遍历 52 种内置单位，且建造者、运输艇的模板参数受当前菜单地图水陆状态影响，禁止用其实时值覆盖握手缓存。两端 `refreshHandshakeChecksumCache()` 保留兼容入口但不写缓存。模组一致性由文件 SHA-256、实际启用集合及原版自定义单位定义校验分别保证，核心 checksum 不能替代它们。Android `AndroidCoreChecksumTest` 用真实模板和水地图复现 `678359601 → 1130203129` 的菜单地形漂移；本修复不改变 Android 引擎调用线程，仍须真机验证实际 TServer 入房。
- **握手放行（房主侧注入）**：原版在注册握手（包 110 REGISTER_CONNECTION）比对单位校验和，不匹配即踢。注入层在包处理入口暂存注册包解析出的玩家名/校验和/连接 IP（`ModSyncController.pendingRegistration`），并用 `@RedirectMethod` 把校验和读取重定向到 `shouldAllowMismatch` 回调——房主同步会话活跃且 peers 里有同名未 synced 的加入者（IP 不冲突）时返回暂存的客户端校验和使比对通过，否则返回真实校验和、原版照踢。桌面：`NetworkInject.redirectUnitsChecksum`（`ad.c(au)` 内 `l.z()`）；Android：`NetInject.redirectUnitsChecksum`（`ae.a(bi)` 内 `k.r()`）。对原版/未同步客户端零影响（其名字永不在 relay peers 列表），线上协议零改动。
- **缺单位自断推迟（加入者侧注入）**：握手放行之后，原版仍会在注册/SERVER_INFO 里核对主机要求的单位表；客户端缺失即抛 `custom.bw`，`ae.a(bi)`/`ad.c(au)` 捕获后调用 `b("Missing unit:...")` 自断（`ae.C=false`），聊天变成 `sendChatMessage: not networked` 本地回显。进房后同步期间 `CustomUnitInject` 跳过 `l.a(ab, HashMap)` 的抛出（该方法在读完整包后再抛，不打乱后续解析），并兜底拦截 `ae.b`/`ad.b` 以 `Missing unit:` 开头的自断。同步完成（`phase=synced`）后恢复原版核对。
- **blob 下载**：进房后的清单轮询与心跳使用共享 OkHttp（15s）；`GET /files/{sha256}` 走独立 `blobClient`（块间空闲 60s 即重试，整次调用最多 15 分钟）。中途断流用 HTTP Range 续传（relaymod `ServeContent` 支持 206），失败整段重试 3 次但不丢已收字节；读到一半后不再换镜像（避免下一台 404 把整次判死）。进度约 200ms 节流，每 5s 打下载日志。进房下载**不得**置 `UI.showNetworkDialog`；`cancelInRoomSync`/`failInRoom` 先自增 `receivingEpoch` 作废迟到回调，再在 Main 上同步关弹窗清进度，避免回多人列表后弹出「正在下载房主模组」。下载阶段也要 `startPhaseHeartbeat`，进度停住 Presence 也不掉 TTL。
- **进度 UI**：同步进度画在玩家列表该行名称格内（`RoomPlayerNameCell`：阶段/单位名/下载百分比/已加载单位数，数据源 `ModSyncController.roomPeerBadges`——房主取 peers 轮询快照，同步中房客用 `X-Peer-Secret` 轮询脱敏列表）；房主另有 `ModSyncHostStatusBar`（有未 synced 者时带「清除同步状态」）；加入者自身进度为 `RoomSelfSyncBar`。开局门控：房内有未 synced 玩家 → 硬阻断（可「踢出并开局」）；房外同步中 peer → 二次确认强制开始。
- **服务器地址配置**：`MultiplayerPreferences.modSyncApiUrls`（`;` 分隔多镜像，常量 `DEFAULT_MOD_SYNC_API_URLS`）。
- **注入机制注意**：`Builder.applyConfig` 必须先应用 redirectMethodInfos 再应用 injectInfos（InsertBefore 会把方法体搬入 `__original__<m>` 跳板，redirect 后做会在跳板里找不到目标调用而静默失效）；`InjectApi.redirect` 生成的 `__redirect__` 占位方法体必须带默认 return（javassist 对非 void 空方法体报 no return statement），非 void 目标调用的替换必须经 `$_` 接返回值。回归测试：`rwpp-core-api` 的 `InjectRedirectApplyTest`（用真实 game-lib.jar 走 redirect + InsertBefore 叠加验证字节码形态）。
- **已移除的旧方案**（勿恢复）：自定义联机包 500-511（`ModPacket`）、`HostModTransferScheduler`、`HostManifestCache`、`UnitEngineInject` 校验拦截、PREREGISTER_INFO(161) 中的 `RoomOption` TOML 与 `GameRoom.isRWPPRoom/option`、协议版本检查。

## 测试策略

当前测试覆盖度**极低**，以手动/集成测试为主：

- **导航与生命周期回归**：`rwpp-core-api` 的 `EventChannelTest`，以及 `rwpp-core/src/desktopTest/kotlin/` 的 `LauncherPageTest`、`BackDispatcherTest`、`BackHandlerComposeTest`、`SessionLifecycleTest`。覆盖同优先级拦截、订阅者异常后的清理、返回栈与线程约束、最新返回回调、叠加页优先级、退出动画中的点击/返回屏蔽、UI 订阅释放、重复开始/退出、取消/失败与断线清理屏障。两端编译通过仍不能代替 Android 真机与实际游戏会话验证。

- **单元测试**：`rwpp-core-api/src/test/kotlin/`
  - `RwListParserTest.kt` — 房间列表 JSON 解析、URL 迁移、可加入性过滤、mod 房间版本映射等
  - `ModSyncKeysTest.kt` — 模组同步 key 推导（`sid:`/`code:`）与模组集合指纹计算（顺序无关、目录递归、mtime/size 敏感）
  - `ModSyncModelsTest.kt` — 同步协议 DTO 的 JSON 序列化往返与 snake_case 字段名锚定（防与 Go 端漂移）
  - 使用 `kotlin.test` 断言（`assertEquals`、`assertTrue`、`assertFalse`、`assertNull`）
- **资源校验测试**：`rwpp-core/src/test/kotlin/BundleParseTest.kt`
  - 用与运行时相同的方式实解析两个 `bundle_*.toml`，并检查模组同步相关键存在，把 TOML 非法挡在编译期
- **集成/调试用测试**：`rwpp-core/src/test/kotlin/MainTest.kt`
  - 包含对外部 HTTP API（`rtsbox.cn`）的真实网络请求测试
  - 主要用于开发调试，**不应在 CI 中运行**

运行命令：
```bash
./gradlew :rwpp-core-api:test
./gradlew :rwpp-core:test
```

## 代码风格与开发约定

1. **版权头**：所有 `.kt` 文件头部必须包含统一的 AGPL 版权声明块（双语：中文 + 英文），参见任何现有源文件。
2. **代码风格**：`kotlin.code.style=official`（已在 `gradle.properties` 中设定）。
3. **包名**：统一使用 `io.github.rwpp`。
4. **编译参数**：`-Xjvm-default=all`（所有模块统一）。
5. **命名习惯**：
   - 平台实现类以 `Impl` 结尾（如 `GameImpl`、`NetImpl`）
   - 注入模块以 `Inject` 结尾，按领域分组（如 `GameInject.kt`、`NetPacketInject.kt`）
   - 接口与数据模型放在 `rwpp-core-api`，实现放在平台模块
6. **日志**：使用 SLF4J API（`rwpp-core-api` 引入 `slf4j-api`）；桌面端运行时提供 `slf4j-simple`，Android 端使用 `logback-android`。
   PC 的 `DesktopRuntimeLog` 必须在 SLF4J 初始化前接管标准输出与错误输出。两端统一使用 `DailyLogOutputStream` 按本机日期追加 `rwjs-yyyy-MM-dd.log`，保留包含当天的七天，跨午夜自动切换；PC 在运行目录 `logs`（不可写时回退 `%LOCALAPPDATA%/RWJS/logs`），Android 在 `filesDir/logs`，不依赖外部存储权限。反馈页在玩家同意后流式打包七天日志并提交到 `FeedbackClient`，失败保留表单。默认反馈域名由 core-api 的 `feedbackApiUrl` 构建参数确定，也支持 `FeedbackPreferences.apiUrl`、`RWJS_FEEDBACK_API_URL` 或 `rwjs.feedback.apiUrl` 覆盖。服务端在相邻 `fakuiserver` 目录，协议与部署见 `docs/feedback.md`。主动退出会用 `Runtime.halt`，调用前必须写入退出来源并刷新，不能仅靠 shutdown hook。原生 JVM 崩溃报告为 `logs/hs_err_pid*.log`。
7. **中文注释**：核心业务逻辑与复杂注入点通常使用中文注释；公开 API 的 KDoc 也大量使用中文。
8. **资源引用**：Compose Multiplatform 资源通过 generated accessor 访问，如 `Res.drawable.logo`。
9. **提交信息**：git 提交说明统一使用中文。

## 国际化

- 文本资源位于 `rwpp-core/src/commonMain/composeResources/files/`
- `bundle_en.toml`（英文）、`bundle_zh.toml`（中文）
- 通过 `BaseGameI18nResolverImpl` 解析，游戏内文本分为 `I18nType.RWPP`（启动器自身）与 `I18nType.Game`（游戏本体）

### i18n bundle 编辑规范（重要，踩过坑）

`bundle_*.toml` 在**运行时**才被 `BaseGameI18nResolverImpl.init()` → `Toml.parseToTomlTable(...)` 解析，**编译期不做任何校验**。一旦 TOML 非法，启动器一打开就闪退（解析异常抛在 App 初始化路径上）。修改时必须遵守：

1. **点分键路径唯一性**：同一键路径只能有一种类型，**不能既是标量又是表**。下面这种写法会直接让整个 bundle 解析失败、App 闪退：
   ```toml
   [menu]
   singlePlayer = "单人游戏"     # menu.singlePlayer 是字符串

   [menu.singlePlayer]            # menu.singlePlayer 又是表 —— 非法！
   title = "单人游戏"
   ```
   正确做法是让两者名称错开，例如标量项用 `menu.singlePlayerGame`，子表用 `menu.singlePlayer`。
2. **新增键后必须肉眼沿点分路径逐层核对**：确认没有任何祖先/兄弟键与自己冲突，也不要重复定义同一个键。
3. **不要用「编译通过」当作资源正确的证据**：Gradle `BUILD SUCCESSFUL` 只说明 Kotlin 代码合法，对 TOML 资源零校验。改了 `bundle_*.toml` 后，运行 `./gradlew :rwpp-core:testDebugUnitTest --tests BundleParseTest`（用与运行时相同的方式实解析两个 bundle）确认合法，再交付。
4. `readI18n(path)` 在路径不存在时会抛 NPE（`table[next]!!`），不会静默回退；非法 bundle 更会导致全局解析失败。两种情况都可能在运行期才暴露。

## 主题美术包（`.rwtheme`）

网游扩展包将模组和美术作为 Direct v4 单一不可变 ZIP，在应用内部 `expansions/` 独立存放，与普通 modDir 和 `.network` 缓存隔离。`ContentProfiles` 为两端原生扫描注册额外来源并精确选择启用集合。`ExpansionContentController` 在一次受控离线重载中同时应用模组和美术，成功后才提交可见状态和 `CONTENT_READY`。从网游退房或关闭网页时在玩法大厅保留已加载的扩展，通过网游标识、发布绑定和单位校验和复用。从玩法大厅返回第一主界面或进入其他需要普通内容的会话前恢复原选择、原生 modSettings 和主题。异常恢复记录在原生首次扫描前处理，触发资源重启保护时保留记录。扩展内容仅供对应网游使用。原 ZIP 的 SHA-256、各模组可移植树摘要和美术 catalog 均须校验。[网游扩展包制作与接入](docs/网游扩展包制作与接入.md) [网游扩展内容事务](docs/网游扩展内容事务.md)

同一方法的多个Path注入必须保留完整先前方法体链；不得让后来的After覆盖Before，否则原生首次扫描恢复会失效。`Builder`按注入器产物修订标记作废旧生成库；修改该机制须执行注入链实测、Android完整生产注入DEX测试及实际引擎扫描测试。

网游上架由开放平台独立网游/区服审核提供，第二主界面 `GameplayHall` 读取公开 `/api/v1/games`，原 24 小时申请保留。`net/games/OnlineGameClient` 不携带账号或节点凭据。`OnlineGameThemeController` 在用户同意后准备指定包及不可变目录，使用独立版本缓存、不覆盖用户包；加入流程在旧清理屏障后临时切换并等待贴图同步完成，按 token 清理失败/取消，完整退房事件恢复旧主题且不修改持久选择。`GameArtOverlayManager` 必须按实际缓存目录及 pack/catalog 标记来源，不能按用户主题 ID 猜缓存路径。专属分配仍以实际 Socket 的平台登记 `game_app_id`、绑定包/版本/目录和真实槽位证明为准，旧服及核验失败回默认。详见 `docs/网游上架与玩法大厅.md`。

大厅列表、详情和状态筛选统一使用 `OnlineGame.canEnter`。开发者主动维护、入口未就绪或无在线可用区服时，玩家仍能选中网游并阅读介绍，点击详情中的「维护中」会看到「维护中，暂不可进入」。配置了测试密码时，详情在「维护中」旁显示「开发者测试」，测试者可直接点击，登录后输入密码。测试密码由官方平台校验，短效测试权限仅供当前网游和账号，网页无法读取。进入主页和入服前须按官方平台当前状态重新校验。目录请求失败时在大厅可见期间自动重试，1 秒起翻倍、最长 30 秒，后台暂停，恢复立即刷新。详见 `docs/网游网页入口.md`。

玩家专属外观（`personalization` schema 1）只消费开放平台登记节点对真实游戏连接的核验结果，不复用 relaymod 的昵称公示。客户端先验证当前 Socket 原始包141的 `sourceConnection=0`、`sender=RWJS-ID` 与注册完成欢迎语，再开始短期票据交换；首份115不是注册完成 ACK。TServer 业务实现位于独立 `TS/uas-identity` 插件，使用冻结 API27，本体不识别 UAS/美术包。平台按全局字符串 `account_id` 分配包内变体，支持背景、描边、徽章和静态信息；目录摘要绑定原始清单与引用资源，未核验、冲突、过期、旧服、缺资源均回默认。客户端 IO 批量读取，迟到结果受 Socket、账号代次、包与玩家对象限制，独立时钟驱动到期，不能靠网络请求结束才清外观。完整协议、制作与接入见 `docs/玩家专属美术包.md`。

美术包每次启用/停用都须进入幂等同步，核对磁盘标记和本进程已加载来源，不能仅靠扫描时缓存的 `LoadedTheme.gameOverlayDir` 判断是否刷新。存在可继续的单人对局时，专用贴图重载跳过清场/菜单重建（Android `f()/q()`，Desktop `e()/x()`），保留地图与单位，由原版单位重载重新绑定现有自定义单位；Android 在引擎 `ai` 锁内完成图片和单位刷新，Desktop 仍须持有游戏线程 GL 上下文。普通模组重载行为保持不变。

玩家可导入主题包自定义启动器外观。**全部仅本地生效**，不影响联机。

- **v1**：主题配色、启动器背景图、主菜单标题图、文本覆盖（含主菜单按钮文字）。
- **v2**：主菜单按钮区布局（方向/列数/对齐/偏移/宽度比/按钮高度/圆角/间距）、按钮槽位排序与隐藏、按钮背景图、全局字体。
- **v3**：背景音乐（包根 `music.<扩展名>`）。
- **v4**：游戏内贴图——包内 `game/` 目录镜像 assets 结构（`game/units/...` 覆盖原版单位贴图、`game/tilesets/bitmaps/...` 覆盖地块贴图）。
- **战斗室主题**：`[room]` 支持背景、玩家槽位/状态图片、字体家族/字重、配色、描边、圆角等外观。内置外观与旧包默认显示头像格；`[room.player.card] enabled=true` 仅开启已占用玩家行内部的静态信息行。`card.avatar.enabled` 独立默认 true，显式 false 可隐藏头像；头像框和所有 `avatarImage` 配置不要求开启 `card.enabled`。`MultiplayerRoom.kt` 保留提交 `64cc613b` 的 WindowManager 分支、面板和按钮位置，紧凑视图为位置和队伍列保留可读宽度。渲染位于 `RoomPlayerCardStyle.kt`，每份内容最多 12 个配置行、每行最多 12 格（最多 144 格）；`card.columns` 默认 4，范围 1–12，作为每条视觉行的格数上限，按可用宽度自动换行。`rowSpacing`/`cellSpacing` 默认 6dp、范围 0–24dp。行 `height` 和格 `height` 为 0 自动或 24–240dp 最小高度，不能裁内容；格 `width` 为 0 弹性或 24–1200dp，超可用宽度时缩小，格 `weight` 默认 1、范围 0.1–10，仅对弹性宽度生效。支持配置背景、边框或明确非零尺寸的空装饰格，完全空格忽略。附加文案和图标由美术包写死，新增格子不产生玩家席位、权限或动作。`avatar.size` 为随稳定内容高度增长的自适应上限，默认 48dp，配置范围 32–64dp，并受紧凑视图 56dp、桌面视图 64dp 的平台上限限制；普通字体下内置紧凑槽位约 52dp 高（含外边距）/40dp 头像，桌面约 64dp/48dp，文字放大可撑高行。静态行可促使头像增大至有效上限；全表、表头及连接占位行统一头像列宽，准备/同步等临时状态不得改变头像尺寸或列宽，图片像素尺寸不参与测量。头像优先显示登录账号设置的图片，所有卡片 `avatarImage` 仅为默认头像；未设置、加载中或失败时回落主题默认图，再回落内置人像/机器人。本机直接使用 `AccountSession.user/avatarVersion`；远端只使用 `RoomIdentityController` 经唯一公开记录和 UAS 账号 ID 匹配的缓存，结合 `RoomSnapshotStore` 排除重名，禁止按昵称猜账号或在组合中扫描引擎列表。禁止恢复曾撤回的 `RoomLobbyLayout` 或移动端布局重构。玩家槽位尺寸通过新的 `[room.player.sizing]` 配置：`minHeight` 默认 0 沿用原生、非零限制为 48–480dp 最小高度，`widthPercent` 默认 100、范围 50–100%；名称/位置/队伍/延迟列相对权重 `nameWidth`/`spawnWidth`/`teamWidth`/`pingWidth` 全部未填写时沿用平台原生比例；填写任一列后启用自定义，缺列补 0.6/0.1/0.1/0.2，显式默认数值也必须生效。权重接受 0.05–10 的正有限数，不要求和为 1。旧 `room.player.rowHeight`、直接位于 `room.player` 下的同名列宽等结构字段仍经 `RoomThemeSpec.sanitized()` 归一化为内置值，导入/重扫和渲染均须遵守；`validateThemeToml` 对显式旧字段给出忽略提示。完整字段和迁移表见 `docs/战斗室美术包开发.md`。资源路径导入前校验，缺图/坏图回落内置；停用主题后恢复带头像的内置玩家行。配置只在本地生效，不改变权限、准备/同步状态、引擎线程或会话生命周期；退出、玩家信息和原有触控区域保留。`slotImages` 与卡片 `slots` 使用出生位置加一，不是排序后的行号。回归：`RoomThemeSpecTest`、`RoomPlayerCardSpecTest`、`RoomArtThemeUiTest`、`RoomIdentityPlayerAccountsTest`、`ThemePackDocumentationTest` 和既有 `MapSelectionUiTest`/`ListDetectorDialogTest`/房间轮询测试。

包格式与机制：

- **包格式**：zip（后缀 `.rwtheme`），含 `theme.toml`（必需：`[theme]` id/name，`[colors]` 角色 → `#RRGGBB`/`#AARRGGBB`；可选 `[menu]` showTitleBadge + `[menu.layout]` + `[menu.buttons.<id>]` order/span/hidden + `[fonts]` regular/bold 包内相对路径）、可选 `strings_zh.toml`/`strings_en.toml`（i18n 覆盖）、`background.png|jpg`、`title.png`、`icon.png`、`buttons/<语义id>.png`、`fonts/*.ttf`、`music.<ext>`、`game/**`。
- **背景音乐**：格式按平台分——Android 走 `MediaPlayer`（mp3/ogg/m4a/aac/wav/flac），桌面端走 `javax.sound.sampled`（wav）+ 仓库 `lib/` 内置 jorbis（ogg），**桌面不支持 mp3**（无解码库）。编排器 `theme/LauncherMusicController.kt`：启用主题+有音乐+音量>0+非对局中才播；对局进出由 `StartGameEvent`/`ReturnMainMenuEvent` 驱动停/续；Android `onPause/onResume` 暂停/恢复；音量在设置页（`Settings.launcherMusicVolume`，0 即静音）。播放器 `platform/LauncherMusic.kt` expect/actual（`LauncherMusic.android.kt` / `LauncherMusic.desktop.kt`），全部幂等静默失败。
- **坑**：`lib/jogg-0.0.7.jar`/`jorbis-0.0.15.jar` 的原始 zip 结构（2004 年格式）会被 Kotlin 编译器**静默忽略**（jorbis 可见而 jogg 不可见），已重写为现代 zip 结构（类内容不变）；若从上游恢复旧 jar 会复发「Unresolved reference 'jogg'」。
- **游戏内贴图（v4）机制**：编排器 `theme/GameArtOverlayManager.kt`——启用/停用主题时若 `gameOverlayDir` 变化，重建 `resource_generated/`（原版基线 + `.rwres` + 主题 `game/` 依序叠加）后经 `ModManager.reloadGameArt()` 清除 `custom.ag.g` 图片路径缓存、重读原生单位图（Android `ce.bp()` / Desktop `am.bH()`，含队伍色派生图），再重载单位。普通 `modReload()` 复用旧图，禁止替代专用入口。磁盘标记与本进程已加载来源分别跟踪，重载成功才提交标记；失败显示重试入口。平台线程/GL 约束和普通重载互斥保持一致。地块贴图下次进图自然生效。启动期由 `BaseExternalHandlerImpl.init()` 的 `syncAtStartup()` 同步（引擎读资产前，不触发重载）；`.rwpp_theme_overlay` 标记文件使幂等（启动已同步则运行期跳过）。**红线**：两端注入层的重定向闸门（桌面 `AssetInject.usingResource`、Android `redirect.kt` 四个注入点）是**运行时目录存在检查**，禁止改回启动期缓存；重建必须先建 `resource_generated_tmp` 再原子换名，避免引擎读到半成品目录崩溃（重定向激活但文件缺失会返回 null 流）。**注意 `resourceOutputDir` 自带结尾 `/`，临时目录必须用 `File(outDir.parentFile, outDir.name + "_tmp")` 生成同级目录——直接 `resourceOutputDir + "_tmp"` 拼出的是子目录 `resource_generated/_tmp`，renameTo 父目录必失败且回退复制丢失源（踩过坑）。控制器必须在写入选择前检查连接/开局状态（含删除当前包），专用重载入口再次检查，不能只依赖页面互斥推断离线。原版退出单人对局也会保留可继续状态，不能仅以 `isGameCouldContinue()` 为由永久禁止切换。`maps/**`（.tmx）按既有注入排除规则不可覆盖；TMX 内嵌 base64 图像绕过文件系统，不可覆盖。
- **主菜单按钮语义 id**（`MENU_BUTTON_IDS`，文档承诺稳定）：保留 `singlePlayer`、`multiplayer`、`resourceBrowser`（极速论坛）、`esports`（赛事资讯站）、`mods`、`settings`、`openSourceInfo`，新增 `resources`（资源中心）和 `extensions`（扩展/美术包管理）。主题包统一由新版 `LauncherMainMenu` 卡片渲染，禁止因存在按钮图片或布局配置回退旧菜单。仅按钮图、单按钮 `widthPercent`/`showBorder` 和全局 `buttonHeight`/`buttonCorner`/`showBorder` 保留默认双主卡与工具区；显式设置布局结构参数（`orientation`/`columns`/`align`/`offsetY`/全局 `widthPercent`/`spacing`）、按钮 `order`/`span`/`hidden` 或直达槽位时启用新版自定义卡片网格，结构参数等于模型默认值也须尊重作者设置。`resourceBrowser`/`esports`/`extensions` 在资源中心继续生效，显式配置或提供按钮图时主页额外显示直达卡片；不再沿用论坛/赛事半格配对。自定义网格单人/多人默认整行，其他卡片默认一列，手机按可用宽度减列，`span` 钳制到实际列数。主菜单宽度上限 880dp；点击区域至少 48dp。布局及按钮参数仍经 `sanitized()` 限制范围。主页页头固定管理入口不能被主题隐藏，保证可停用主题。制作与调试流程详见 `docs/主题包开发文档v3.md`。
- **资源中心主题卡片**：`resourceBrowser`、`esports`、`extensions` 的 `order`/`hidden`/`span` 或显式设置全局布局结构参数会启用响应式网格；网格读取方向/列数/间距/宽度，卡片宽度按资源中心自身内容区计算。纯图片、单卡片宽度/描边和全局高度/圆角/描边保留大论坛卡与侧边小卡的默认排布。页头固定管理入口不参与主题隐藏。
- **显式布局字段**：`ArtThemeSpec.explicitMenuLayoutFields` 是导入校验时从 `menu.layout.keys` 捕获的运行时元数据，标记为 `@Transient`，不属于包格式。界面不能仅以布局数值与 `MenuLayoutSpec()` 比较推断是否填写；未提供圆角时保留新版卡片默认，显式 `buttonCorner=20` 必须生效，显式 `widthPercent=65` 也不能被忽略。
- **战斗室布局与主题隔离**：宽屏视图仍为左地图/设置、右玩家、下方操作/聊天；紧凑视图按原窗口规则在玩家/地图横排或纵排间选择，下方保留聊天。原有 OutlinedTextField 输入框、只读消息区、滚动条、添加 AI 长按与开局门控均保留。主题不能增加面板 padding、调整名字字号、重排/隐藏真实业务列或移动按钮；仅新的 `[room.player.sizing]` 可调整玩家槽位最小高度、宽度百分比及四个业务列权重，`card` 可配置有界的信息格尺寸与排版，旧路径尺寸字段仍然忽略；玩家行默认显示有界自适应头像，可选静态信息只扩展行内部，头像显示独立于静态行开关。尺寸来源仅为客户端确定的稳定内容与有界配置，全表头像列对齐，准备/同步等临时状态不得驱动头像尺寸或列宽变化。主题图片不能参与测量，图片缺失、加载中和解码失败只回落外观。主题切换前后须保持同一内容组合，避免草稿、焦点或滚动状态丢失。`RoomArtThemeUiTest` 验证三个尺寸分支的真实几何、内置与旧包默认头像、两个开关独立、静态行自适应上限、同步状态期间头像尺寸和列宽稳定、旧结构字段无效、外观热切换/停用、坏图回落、卡片宽窄屏滚动及真实动作。
- **玩家头像与槽位裁切**：紧凑和宽屏视图共用 `room.player.corner`（默认 6dp）作为玩家行、表头和邀请空槽位的轮廓。方形头像格使用 `avatar.corner`（默认 8dp）。玩家父行保留 `clip(shape)`，限制头像、背景和其他内容的绘制范围。
- **模型与安装器（rwpp-core-api，纯 JVM 可测）**：`theme/ArtThemeSpec.kt`（spec + `SUPPORTED_COLOR_ROLES` + `parseColorHex` + `validateThemeToml` + `isSafeZipEntryName`）、`theme/ThemePackInstaller.kt`（导入校验与解压；**校验全部在落盘前完成**，缺 theme.toml/坏 id/重复 id/路径穿越/非法 strings TOML/非法字体路径均拒绝）。
- **控制器（rwpp-core）**：`theme/ArtThemeController.kt` 单例——`installedThemes`/`activeTheme`（`mutableStateOf`，热切换），`import/apply/delete/scan/ensureInitialized`（App 根 `LaunchedEffect` 调一次）。包存放于 `themeDir`（`global.kt`，`externalStoragePath("themes/")`，每包一个 `<id>/` 子目录）。启用 id 持久化在 `Settings.selectedThemePack`。
- **生效链路**：配色 = `RWPPTheme` 优先取 `activeTheme.colorScheme`，新版主页与资源中心也使用主题提供的配色角色，未配置角色保留默认外观；标题图 = 主菜单磁盘优先、缺失或解码失败回落内置 `Res.drawable.title`；背景 = 两端 Main 取 `activeTheme.backgroundFile` 优先于 `Settings.backgroundImagePath`；文本 = `i18nOverrideTable`，`readI18n` 先安全导航覆盖表、缺键回落内置 bundle，语言切换经 `BaseGameI18nResolverImpl.init()` 重放；新版主页退出优先 `menu.home.exit` 并兼容旧主题 `menu.exit`。字体 = `platform/ThemeFonts.kt` expect/actual，包字体存在时替换 Typography 正文/标题档；按钮背景图 = 新版卡片按圆角 Crop 裁切并按配置绘制描边，解码失败保留卡片底色。
- **管理界面**：`ui/Themes.kt`，从「主界面 → 资源中心 → 扩展（美术包管理）」进入，主页页头另有固定管理入口；`ui/Extensions.kt` 直接呈现管理页，`LauncherPage.Themes` 旧路由复用同一界面。设置页保留内置配色、背景和音乐选项。
- **回归测试**：core-api `ArtThemeSpecTest`/`ThemePackInstallerTest`/`I18nOverrideTest`；core `BundleParseTest.themesKeysExistInAllBundles`；desktopTest `ArtThemeControllerTest`（用 `themeRootOverride` 指临时目录，不碰真实游戏目录）。
- **设计红线**：主页按钮配色走 ColorScheme 令牌，不开放逐主页按钮独立配色；战斗室 `room.buttons` 可使用独立视觉配色。所有按钮的点击逻辑都不得由主题改写，按钮文本走 i18n 覆盖。运行时解析失败须安全回落；主题包资源缺失或损坏必须回落内置。菜单定制始终保留新版主页和固定管理入口。

## 账号系统约定

- **多人房间昵称绑定账号昵称**：登录 RWJS 统一账号后，多人页顶部用户名固定为账号显示名（`AccountSession.displayName`），输入框只读并显示锁图标。联动点有两处：`AccountSession.applySession()` 末尾的 `syncMultiplayerName()`（登录/注册/改昵称/刷新资料/恢复会话后写入 `lastNetworkPlayerName` 与 `game.setUserName`），以及 `Multiplayer.kt` 中 `LaunchedEffect(loggedIn, displayName)` 的实时同步。退出登录不回退已写入的名字，输入框恢复可编辑。
- **登录方式与昵称唯一**：支持三种登录——账号+密码（`POST /users/login`）、邮箱+密码（`POST /users/login/email`，文档 6.3.1）、邮箱+验证码（`POST /users/login/email-code`，文档 6.3.2，先 `send-code` 带 `purpose=login`，即 `EmailCodePurpose.LOGIN`）。登录弹窗（`AccountLoginDialog`）默认「账号或邮箱 + 密码」单输入框，按是否含 `@` 自动分流到账号/邮箱端点（用户名规则不含 `@`，分流可靠），可切换为邮箱验证码免密登录（`AccountSession.sendLoginCode`/`loginWithEmailCode`）。**昵称应用内唯一**：注册与改昵称可能返回 `nickname_taken`（`AccountErrorCode.NICKNAME_TAKEN` → `accountError.nicknameTaken`）。密码登录失败仍走 `accountLoginUnauthorizedText`（unauthorized→「账号或密码错误」），验证码登录失败走 `accountErrorText`（`invalid_code`→验证码错误提示）。
- **账号 UI 组件**：用户页/好友/登录注册弹窗的现代化组件集中在 `rwpp-core` 的 `ui/AccountWidgets.kt`（头像、状态胶囊、信息行、操作项、主按钮、弹窗头部、提示条、`AccountAuthCard`），新增账号相关界面时优先复用。
- **账号 API 功能边界（presence / 头像 / 积分 / 拉黑 / 换邮箱）**：客户端对接文档 6.23/6.22/6.9-6.10/6.17/6.6-6.7，全部只需 AppKey + Bearer，**不接 `POST /points/change`**（需 AppSecret，文档明确不得进客户端）。
  - **在线状态**：服务端以「最后活跃时间」判定在线（默认 TTL 5 分钟），任何带 Token 的请求都会被动刷新；客户端另在 `AccountSession` 挂了**主动心跳循环**：登录 / 恢复会话即开始每 5 秒 `POST /presence/heartbeat`（`AccountApiClient.heartbeat`），登出 / 清会话停止；循环在全局协程作用域上，**对局中照常上报**，预览模式（`networkEnabled=false`）不启动。429 按 `Retry-After` 退避，`unauthorized`/`user_disabled`/`not_found` 视为 Token 失效直接停止循环（不清本地会话）。回归测试：`rwpp-core` 的 `AccountPresenceHeartbeatTest`（MockWebServer 实收请求）。好友列表项自带 `online`/`last_active_at`（`FriendItem`），随 `refreshLists()` 轮询刷新；对方开启隐藏或任一方向拉黑时响应与真实离线完全无差别，UI 不做区分。自己的可见性开关在账号页「隐私」区块（`AccountSession.presenceSettings` / `updatePresenceSettings`，乐观更新失败回滚）。聊天头部副标题的相对时间用 `account/RelativeTime.kt`（手写 RFC3339 解析，项目无 kotlinx-datetime）。
  - **头像**：`GET /users/{id}/avatar` 返回 JPEG 字节（非 JSON），client 的 `getAvatar` 404 返回 null。Compose 侧走 Coil：`coil/AccountAvatar.kt`（userId + hasAvatar + version）+ Fetcher/Keyer（已注册进 `App.kt` ImageLoader），`AccountAvatarBox(avatar=, online=)` 有头像显真图、否则首字母。自己上传/删除成功后 `AccountSession.avatarVersion++` 使缓存 key 失效；好友覆盖上传会话内可能陈旧（可接受）。上传前客户端预检 ≤1MiB 且 jpg/jpeg/png。
  - **更换邮箱**：`AccountSession.changeEmail()` 成功后服务端使该身份所有 Token 立即失效，该方法**已自动清空本地会话**（`clearSession` + `FriendsSession.clear()`），UI 只需提示重新登录。
  - **积分**：账号页「积分」区块只读展示余额（`AccountSession.points`）与分页流水（`fetchPointLedgers`，不常驻会话状态）。
  - **拉黑**：`FriendsSession.blocks` 随 `refreshLists()` 一起拉取（`runCatching` 容错旧服务端无此端点）；`block()` 后服务端自动删除好友关系与互申，拉黑当前聊天对象会自动 `closeChat()`。入口：好友行拉黑图标（确认弹窗）+ 好友页头部黑名单对话框（解除拉黑）。
  - **私聊消息封禁 / 解封同步**：`ChatMessageDto.deleted` 标记违规删除，正文使用服务端完整快照。`after_id` 只拉新消息；`FriendsSession.refreshLists()` 另调用 `GET /chats/message-changes` → 本地原消息及匹配的会话预览原子替换 → `POST /chats/message-changes/ack`（传 `change_ids`，不可用消息 id）。设备 UUID 存在 `AccountPreferences.chatClientId`，领取前必须保存，登出不清除。相同设备串行领取与确认，`has_more` 时继续分页；每条缓存消息记录最大变更 id，重复 / 较旧变更只确认、不回退内容；未缓存消息可直接确认。替换或 ACK 失败保留未确认记录，下轮重试；账号切换 / 清缓存使迟到响应失效。聊天列表与消息读取和替换共用缓存锁，分页间隔释放缓存锁，仍可发送新消息。列表 / 申请箱 / 消息 / 变更 GET 与 ACK 共用 `20/10s` 配额：列表轮询 5s、新消息轮询 2s、变更分页间隔 3s，429 按 `Retry-After` 共同退避。回归测试：core-api `AccountApiClientTest` / `AccountModelsTest`，core `ChatMessageChangesTest`（MockWebServer 实收请求）。
  - **AppKey 迁移**：`resolveAccountAppKey()` 把存储值等于上一代出厂 Key（`LEGACY_ACCOUNT_APP_KEY`）按空处理回落新默认。旧版设置页可能已持久化旧 Key，不迁移换 Key 对其不生效；环境变量/系统属性覆盖不迁移。论坛网址、账号服务器、账号 AppKey 和模组时长统计服务器不在玩家设置页展示或编辑，仍保留本地配置、环境变量与系统属性覆盖。
- **好友聊天输入法（踩过坑）**：同一台全屏设备上，等待房间输入框能弹出输入法，是因为它在紧凑栏中部，键盘挡住的是下面的消息区；好友聊天输入框在卡片最底部，不顶起来就看不见。好友聊天输入框保持普通 `OutlinedTextField`（`weight` 直接加在输入框上）。不要用 `RWSingleOutlinedTextField`（外层 `weight` + `IntrinsicSize` 点不中），不要在弹出过程中用 `imePadding()` 重排（重排可能让输入框在输入法显示完成前丢焦点）。避让用 `settledImeAvoidance()`：等 IME inset 稳定后再垫卡片底部（并扣掉窗口已经 `adjustResize` 掉的高度），禁止把输入框钉死在键盘下面。点消息区收起键盘用 `dismissImeOnTap()`（不可聚焦），不要把 `autoClearFocus()` 套在输入框父级上。
  - **系统栏闸门（关键）**：沉浸式隐藏系统栏与软键盘天生冲突——键盘弹出时系统会连带亮出导航栏，此时再去隐藏/显示系统栏，可能把正在弹起的输入法打断（表现为键盘弹起即收、循环闪烁，完全无法输入；伴随 `adjustResize` 反复缩放窗口、游戏 GL 画面透过半透明卡片变暗闪烁）。这是 **Android 各 ROM 的通病**（Google issue tracker #37130873 等早有记录），华为/鸿蒙平板上必现程度更高，但**不是鸿蒙特有**——早期记录写成「华为平板隐藏系统栏时会把输入法一起关掉」是单设备观察的过度概括，归因不严谨。因此 `MainActivity` 用 `OnApplyWindowInsetsListener` 维护 `imeVisible` 状态，`applyImeImmersiveMode(activity, imeVisible)` 在 IME 可见期间**不做任何系统栏操作**（既不 hide 也不 show），键盘收起后才恢复沉浸式隐藏。任何新代码都不得在 IME 可见时触碰系统栏。
  - 已删除的做法（勿恢复）：输入框获焦时 `setImeImmersiveSuspended(true/false)` 显隐系统栏——`ab3b320` 删掉 Friends.kt 的调用点后该守卫即成死代码（`UI.imeImmersiveSuspended` 恒为 false，`MainActivity` 的 `SideEffect` 退化为每次重组无条件 `hide(systemBars)`，正是 2026-09 好友聊天键盘弹起即收循环的元凶之一）；expect/actual `setImeImmersiveSuspended` 与 `UI.imeImmersiveSuspended` 字段已一并移除。
  - **远程诊断（无真机时）**：Android 端带 `[IMEGUARD]` logcat 打点（IME 可见性翻转、每次系统栏隐藏/跳过），让有设备的用户复现时抓 `adb logcat | grep IMEGUARD` 对照键盘消失瞬间的时序。
- **房间邀请（好友私信通道）**：等待房间内可通过「邀请好友」入口（按钮行按钮 + 玩家列表空槽位行 `RoomInviteSlotRow`，`MultiplayerRoom.kt`）向好友发邀请。协议在 `rwpp-core-api` 的 `net/account/RoomInvite.kt`：私信 body = `[RWJSINV1]` + JSON（地址/短码/邀请人/地图/人数/模组数/版本/时间戳，TTL 30 分钟），编解码 `RoomInviteCodec`（回归测试 `RoomInviteCodecTest`）。邀请地址优先取当前房间短码（`roomDetails()` 的 `[QR]\d+`），无短码才回退 `lastNetworkIP` 且必须过 `isPlausibleJoinAddress` 校验（拒绝 `Qnews`/`QC6666` 这类快速建房指令——它们会被直连输入框写入 `lastNetworkIP`，但不是可加入地址），都不可用则禁止发送。发送走 `FriendsSession.sendTo(peerId, body)`（不依赖当前会话）。接收端 `Friends.kt` 消息流按前缀识别渲染为 `RoomInviteCard`（`ui/RoomInvite.kt`），点击「立即加入」写入 `UI.pendingInviteJoin` 并跳到多人页，由 `MultiplayerView` 的 `LaunchedEffect(UI.pendingInviteJoin)` 消费后走既有 `LoadingView` → `directJoinServer` 链路（`selectedRoomDescription = null`，等价直连 IP 加入）。房间内聊天不做卡片化（`RoomChatMessageView` 是整段 AnnotatedString 只读 TextField）。
- **邀请悬浮卡片（房间外通知）**：收到好友邀请私信且不在等待房间/对局中时，屏幕右侧滑入悬浮卡片（`RoomInviteToastHost`，挂在 `App.kt` 根布局退出遮罩之前；卡片 `RoomInviteToastCard`），底部 3dp 进度条 10 秒线性耗尽后自动忽略（`Animatable` + `tween(LinearEasing)`），点「立即加入」关闭其他顶层页并写 `UI.pendingInviteJoin` 走既有加入链路（版本不符先经共用的 `InviteVersionMismatchDialog` 确认），点卡片空白处打开好友页并 `FriendsSession.openChat(peer)` 直达会话。检测在 `FriendsSession.refreshLists()` 末尾（`maybeNotifyRoomInvite`）：未读 >0、非自己发送、`RoomInviteCodec.decode` 命中且未过期才置位 `UI.incomingInviteNotification`，每会话同一条消息只弹一次（`inviteToastSeen`，被抑制也记，避免反复打扰）；正在查看该会话或 `showRoomView` 时不弹，进房瞬间已弹出的卡片由宿主侧的 `LaunchedEffect(UI.showRoomView)` 收起。轮询：主菜单局部轮询已上移到 `App.kt` 根的全局 5s 轮询（好友页/账号页打开时跳过，它们有自有轮询）。
- **房主邀请策略（软约束）**：房主可开关「成员邀请」（`RoomInvitePolicy`，`ui/RoomInvite.kt`；开关为 `MultiplayerRoom.kt` 中设置项式的 `RoomToggleChip`——图标 + 功能名 + 尾部迷你开关指示，与锁房开关并排，整卡可点，仅 `isHost` 可点）。机制：邀请走账号私信带外通道，游戏协议无法硬阻断，故房主切换时经房间聊天广播控制消息 `[RWJSCTL1] invite=true|false`；`UI.onReceiveChatMessage(sender, message, color, senderPlayer)` **先校验 `senderPlayer.isRoomHost` 且发送者昵称在房内唯一**（成员侧注入层按昵称匹配玩家，同名可冒名；歧义时一律不信任）（`Player` 接口新增，桌面实现 `n.A()==-99 || n.r()`，Android 实现 `p.T==1 || p.t()==-99`，与引擎 ping 列的 "HOST"/" (HOST)" 标记同源），是房主才应用并抑制显示，非房主伪造的控制消息按普通聊天暴露；两端注入层（`NetworkInject`/`NetInject` 的 `onShowChat`）负责把匹配到的 `Player` 传入。禁止期间每个新进房真人玩家由房主补播一次（`PlayerJoinEvent` 订阅，`MultiplayerRoomView`）。成员端 `canInvite = isHost || membersCanInvite` 为 false 时隐藏邀请按钮与空槽位行。离房（房间视图 dispose）时重置为允许。回归测试 `rwpp-core` 的 `RoomInvitePolicyTest`。
- **房间身份公示（房内名片/加好友）**：等待房间内点击成员 → 个人名片 → 加好友。带外机制，**游戏联机协议零改动**。
  - **启用条件**：relaymod 公开名片现已恢复，能力接口声明 `room_id_enabled:true`、`room_id_public_lookup:true`；发布可用性由 `room_id_publish_enabled` 声明。`room_id_membership_verified:false` 保持真实含义，不把自报房间昵称视为游戏成员核验。旧版成员核验节点仍兼容。
  - **机制**：登录客户端在房内每 25s 向 relaymod `/api/v1/roomid/publish` 公示 `{room_keys, player_name}`（PUT，头带 `X-App-Key` + `Authorization: Bearer`，服务端向 UAS 转发 token 核验身份；记录 TTL 90s，25s 心跳续期；离房 `DELETE` 撤销）。点击成员时按 `room_key + player_name` 匿名调 `GET .../lookup`（room_key 重复 query 参数，无匹配返回 200 空数组，不发送应用 Key 或 Token），命中得账号三元组（user_id/username/nickname），再调 UAS 公开接口 `lookup` + `presence` 补齐名片；加好友走既有 `FriendsSession.sendRequest`。
  - **key 推导**（`rwpp-core-api` 的 `net/roomid/RoomIdentityKeys.kt`）：短码 → `code:XXX`（复用 `ModSyncKeys.forAddress`，归一大写）；直连地址 → `addr:host:port`（去空白、host 小写、无端口补 5123；`Qnews`/`QC6666` 等快速建房指令串不产出 key）；列表房间委托 `ModSyncKeys.forRoomDescription`（sid + code）。每玩家最多 8 个 key，按 sid > code > addr 截断（`prioritizeIdentityKeys`）。
  - **连接和镜像**：先用无凭据的能力探测确认支持公开名片或旧版成员核验，公网必须使用 HTTPS，本机 HTTP 必须直连环回地址。请求不跟随重定向。401 或明确返回 `room_id_membership_unavailable` 时停止尝试镜像；全部节点均不支持时会话内停用账号名片。公开查询不要求调用者同房绑定；发布和撤销仍实时验证 UAS，未登录或私密账号不发布；发布能力不可用只停止发布循环，不连带停用公开查询。
  - **隐私**：开启「对陌生人隐身」（`AccountSession.presenceSettings.hideFromStrangers`）时不发布；未登录 / 预览模式（`networkEnabled=false`）不发布；单人/沙盒房不启动公示。
  - **UI 入口**：`RoomPlayerTableRow` 点击分派（房主/主机/自己 → 玩家配置弹窗，其余真人玩家 → `PlayerCardDialog`）；行尾「查看名片」图标按钮（`RoomPlayerCardActionCell`）；桌面右键菜单「查看名片」（`ContextMenuArea.kt`，踢出项仍仅房主）；`PlayerOverrideDialog` 底部「查看名片」按钮。名片弹窗 `ui/PlayerCard.kt`：游戏区（名字/队伍/延迟/房主标记）+ 账号区按 `RoomIdentityResult` 渲染（Self/NotLoggedIn/AiPlayer/FeatureUnavailable/Found/NotFound/Ambiguous/Error）。**名片按钮点亮门控**：非单人房内每秒一轮 `prefetchPlayerCards` 按玩家名预取公示记录，写入 `cardAvailability`（true=有名片/false=确认获取不到/无记录=未知）；按钮只在确认为 true（或是自己）时点亮并打开弹窗，未点亮点击按状态提示（未登录引导登录/服务端未升级/确认获取不到 `playerCard.unavailable`/查询中）；自己不参与预取（弹窗走 Self 分支常亮）。
  - **编排**：`rwpp-core` 的 `account/RoomIdentityController.kt`。挂点：`Multiplayer.kt` LoadingView 成功块 `onJoiningRoom(address, desc)`；`MultiplayerRoom.kt` 短码就绪 `addRoomCodeKey` + 非单人房 `startPublishing`、发布成功 `addServerIdKey`、onDispose `stopPublishing`；`DisconnectEvent` 订阅兜底 stop。baseUrls 复用 `MultiplayerPreferences.modSyncApiUrls`。远端头像资料由 `prefetchPlayerCards` 在公开记录唯一且 UAS 账号 ID 匹配后缓存 30 秒，成功刷新时递增图片版本；缓存绑定房间/账号代次、玩家对象、连接 ID 和稳定账号 ID。退房、登出、切号、成员冲突、身份请求失败或能力降级均清除缓存，`AccountSession` 认证与清理路径同步作废迟到请求。服务端没有公开查询能力且也不支持旧版成员核验时，远端头像回落默认。客户端 SDK 的公开查询可省略凭据；现有游戏内账号资料、在线状态和好友操作继续使用 UAS 登录会话。
  - **回归测试**：`rwpp-core-api` 的 `RoomIdentityModelsTest`、`RoomIdentityKeysTest` 和 `RoomIdentityClientTest`（MockWebServer）覆盖协议字段、房间 key 以及凭据发送条件。

## 安全与部署注意事项

1. **AGPL-3.0**：fork 与再分发时必须保留许可与版权信息，并遵守 AGPL-3.0 的全部义务（包括网络交互版本的源代码提供义务）。
2. **游戏库依赖**：`lib/game-lib.jar` 与 `lib/android-game-lib.jar` 是原版铁锈战争的反编译/提取库，**不**包含在本仓库的纯源码发布中；构建前需自行准备。
3. **Android 权限**：需要 `INTERNET`、`READ_EXTERNAL_STORAGE`、`WRITE_EXTERNAL_STORAGE`、`MANAGE_EXTERNAL_STORAGE` 等广泛存储与网络权限。
4. **桌面端运行**：`.jar` 或 `.exe` 必须放置在游戏根目录（与原版游戏同级），以便加载 `mods/`、`maps/` 等资源。
5. **Windows 安装包**：完全采用 `packaging/inno/RWJS.iss` 与 PowerShell，Gradle 任务 `packageInnoDistribution` 调用 `packaging/inno/package.ps1`；需要 Inno Setup 6.5+，不依赖 .NET/WiX。
   - 全新 RWJS 身份，固定 AppId 为 `{C9F7D3ED-E974-4C19-9291-9D5460608316}`；不迁移旧 MSI 或旧 RWPP 注册表。
   - 单 exe `RWJS-Setup.exe`，默认 `%ProgramFiles%\RWJS`，自带 Java 与游戏运行资源，仅保留 RWJS 入口。
   - 安装在 64 位 `HKLM\SOFTWARE\RWJS` 写入 `InstallDir` / `InstalledVersion`；Inno Setup 自动登记卸载项。
   - 更新参数 `/RWJS_UPDATE=1 /SILENT /SP- /NORESTART /LOG`：只允许覆盖有效的新 RWJS 安装路径，缺少记录则中止并要求正常安装。
   - 拒绝装进原版游戏目录（有 `game-lib.jar` + `assets/` 但不是 RWJS 安装）：选择目录页 `NextButtonClick` 拦截，`PrepareToInstall` 兜底；否则卸载会删掉被覆盖的原版文件。回归见 `packaging/inno/tests/installer-test.ps1`。
   - 仅清理安装器管理的旧 app jar；卸载保留用户添加的配置、存档、回放与模组。详见 `packaging/README.md`。
6. **网络配置**：桌面与 Android 的 `jvmArgs` / manifest 中都设置了 `preferIPv4Stack=true` 与 `usesCleartextTraffic="true"`。

## 常见问题

- **桌面端全屏/窗口切换（免重启）**：`Settings.isFullscreen` 的开关在运行时即时生效，不再依赖重启。实现位于 `rwpp-desktop` 的 `FullscreenController.kt`：Windows 下通过 JNA 调 `SetWindowLongPtr(GWL_STYLE)` 去/加 `WS_CAPTION|WS_THICKFRAME` 等装饰样式并铺满当前显示器（无边框窗口化，非独占全屏），窗口句柄与 LWJGL GL 上下文均不销毁，对局中也可切换；非 Windows 平台回退 `GraphicsDevice.setFullScreenWindow`。启动路径统一为带装饰窗口，全屏在 `pack()` 后、`setVisible` 前应用，避免闪现标题栏（此时禁止 `SWP_SHOWWINDOW`，否则会提前显示窗口）。`Main.kt` 另挂了 F11 全局快捷键走同一切换路径并立即持久化配置。
- **桌面端启动窗口几何与启动层门控**：启动层 `startupOverlay` 必须以 `initiallyVisible = false` 创建，由 `InitialWindowGeometryGate` 在宿主达到最终几何（或 600ms 超时）后再调用 `showMenu()`；禁止在 `window.isVisible = true` 的同一个 EDT 任务里按未最大化的 Java 尺寸定位启动层；主窗口工作区适配、最小尺寸与还原尺寸统一由 `DesktopWindowGeometry` 计算。
- **KSP 增量编译**：根目录 `gradle.properties` 中显式设置了 `ksp.incremental=false`，因为注入元数据变更通常需要全量重新生成。
- **JitPack 构建**：通过检测 `JITPACK` 环境变量排除 app 模块，仅发布 library（`rwpp-core-api`、`rwpp-core`）。
- **模组资源加载与 OOM 恢复**：两端由 `ModLoadSafety` 统一包住启动和重载。单位及表达式解析检查点采样 Java 堆，每轮首次进入低余量区间只记录告警并继续解析，GC 由运行时调度。捕获实际 `OutOfMemoryError`（含引擎包装的异常）时抛出内存类 `ModLoadFailure`。资源加载失败后禁止继续刷新地图或上报 synced。`GameStartSafety` 锁定本进程的开局/重载，退出不保存损坏注册表；预写小型加载日志让下次启动进入原生恢复页，临时减少本轮模组但保留文件与原有启用配置。Android 队列重载必须在原始帧开始前消费，并在执行后再次检查闸门，禁止失败后继续同一帧读取单位表。PC 缓存采用分块认证和文件流，旧 v1 缓存保留并按未命中重取。详见 `docs/mod-load-safety.md`。
- **深层模组表达式**：`SelectChainParser` 与两端 `SelectLoadInject` 仅优化严格匹配的深 select else 链，用区间扫描与迭代组装减少递归长子串保留，保留原版 AST、解析顺序、类型校验和短路求值；不支持的语法回退。改动须跑真实引擎差分与注入字节码验证。`am.bM()` 仅覆盖内置单位，验证模组一致性应另比 `custom.l.d` 的 `M`/`H`。实测边界见 `docs/mod-memory-recovery-validation.md`。
- **HiDPI**：LWJGL2 在 `Display.setParent` 模式下直接以 Canvas 组件尺寸创建原生渲染子窗口，系统缩放 >100% 时需补偿到物理像素。桌面端 `NativeCanvasCardLayout` 在同一次布局中直接设置 Canvas 物理尺寸（容器逻辑尺寸 × 当前显示器缩放比例），其余 Compose 卡片保持逻辑尺寸。`Main.kt` 的 `syncGameCanvasSizeToNative()` 只请求重做此布局，窗口 resize/move、`graphicsConfiguration` 更新和全屏切换均复用它。**禁止恢复 Canvas 自身 resize 回调回写尺寸**：普通 CardLayout 与回调反复改写逻辑/物理尺寸会形成反馈，导致界面抽搐。回归测试 `NativeCanvasCardLayoutTest` 覆盖重复布局、切卡与跨屏缩放。

- **关闭按钮与界面稳定性**：共用 `ExitButton` 保持 48dp 命中区并置于正文之上；新增标题/工具栏须为其预留区域。`LauncherOverlayHost` 活动层在退出层之上，退出层不接收点击和返回，其原生弹窗立即撤销。不可关闭的进度弹窗必须显式 `enableDismiss=false`。房间玩家列表始终预留滚动条宽度，禁止按滚动状态动画改变列宽；地图卡片保持固定行高并使用自适应列数。回归与人工检查见 `docs/ui-stability.md`。
- **PC 开局加载提示**：`MatchStartLoadingOverlay` 必须位于启动器整窗根容器，PC 使用 `inlineDesktop=true` 随 ComposePanel 同步隐藏，Android 继续原生 Dialog。不要改回独立桌面 Dialog：先切换到游戏 Canvas、再 commit RUNNING 时隐藏的启动器会暂停界面帧，原生加载窗可能永远盖在对局上。仅此开局提示与账号根层允许内联遮罩，浏览器及普通/嵌套弹层继续原生 WINDOW。回归跑 `MatchStartLoadingWindowTest`（真实窗口、沙盒/多人、动画开关）与 `MatchStartRecoveryTest`。
- **Windows 原生弹层**：`DesktopWindowLayers.install()` 必须在首个 `ComposePanel` 创建前执行，为 Compose 1.10.1 的可聚焦 WINDOW 弹层固定宿主视口；禁止恢复动画/缩略图驱动的逐帧 native 窗口裁剪与绘制期间 resize。所有弹层首次显示前取消系统级 `alwaysOnTop`，通过游戏窗口的 owner 关系保持层级并跟随最小化/恢复，禁止覆盖其他前台应用。非聚焦浏览器悬浮控件保留按内容裁剪的小窗口，避免挡住网页。保留 WINDOW 模式覆盖 Chromium 原生子窗口，宿主 resize/move 统一更新视口。该兼容处理校验内部 ABI，升级 Compose 时须检查启动日志 `[UI]` 并运行真实原生窗口回归 `DesktopWindowLayersTest`（支持 `-Prwjs.test.uiScale=1/1.5/2`，覆盖 Win32 层级及最小化/恢复），离屏测试不能代替。

## 玩家反馈账号历史（2026-11-15）

反馈界面在 ui/Feedback.kt、ui/FeedbackHistory.kt，区分提交、账号历史和本机匿名记录。账号上传复用现有 UAS 会话和 X-App-Key/Bearer，服务器核验归属；匿名仍可上传且不会自动认领到后续账号。本地只保存端点/身份分组/UUID，上传前先保存，失败不发送。账号分组不含 Token；切号或登出取消任务，账号历史以身份 key 销毁并校验原会话，防迟到回写。切换账号、服务端点或匿名/关联模式时生成新 UUID，原 UUID 仅属于原提交身份。公开状态只显示状态/时间/公开回复，管理员内部 note 不进入客户端 DTO。默认反馈 URL 改 HTTPS；旧 HTTP 地址仅保留匿名兼容，回环认证直连且不经代理，所有请求禁止重定向。SDK 和回执存储测试为 FeedbackClientTest、FeedbackHistoryStoreTest，Compose 回归为 FeedbackUiTest；两端 Kotlin 编译与公网真机联调分别验收。部署及接口见 docs/feedback.md。
