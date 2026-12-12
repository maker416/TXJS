# 铁锈战争模组系统内部机制

> 基于反编译 `android-game-lib.jar`（Android 端混淆类）分析整理。
> 桌面端 `game-lib.jar` 类名映射不同但逻辑一致。

同名 `.rwmod` 替换后的 ZIP、元信息及资源缓存失效机制，参见 [模组来源缓存分析与验证](mod-source-cache.md)。

## PC 模组目录约定

PC 使用原版的 `mods/units/`，导入、资源浏览器下载、网络缓存激活和引擎扫描均使用该目录；Android 继续使用自己的 `units/` 路径。PC 不扫描根目录 `units/`，旧目录中的用户文件不自动搬移或删除。

桌面注入 `CustomUnitLoadInject.customModDirectory` 统一引擎目录。页面的待应用开关通过完整路径快照传入重载，在扫描结束、解析单位之前应用，并在解析后校验、保存；不能靠解析结束后改开关来表示加载成功。

PC 普通重载由 `DesktopGameThreadDispatcher` 调度到原版 GL 游戏线程，未开始任务超时只撤销、报错，不切 IO 内联。保连接重载由 `DesktopReloadGlContext` 在工作线程绑定共享上下文，主线程继续网络 tick 并暂时跳过绘制；结束后清 Slick 纹理绑定缓存。共享上下文不可用时明确失败，不能退回无 GL 上下文解析。

Windows 上普通重载会占用 LWJGL 游戏线程，该线程同时负责原生子窗口消息泵。在解析期间新建原生 Dialog，可能使 Swing EDT 卡在 `WComponentPeer.pShow` 等待游戏线程，表现为整个启动器无响应。App 根容器的重载及取消提示使用内联遮罩，普通/嵌套弹层仍保留原生 Dialog；Direct 应用阶段复用已有入房加载框，不再叠加第二个重载窗口。真实引擎隔离探针中，同一 1049 单位模组旧版重载 25.99 秒、EDT 连续阻塞 26.17 秒；修复后完整新版重载 23.87 秒，期间处理 227 次心跳，最大延迟 323ms。首次解析仍需等待，不能把界面恢复响应等同于解析时间已经消除。

Direct 下载通过 `downloadWithProgress` 上报累计已收字节（含续传保留部分）、校验和缓存阶段，字节进度每 200ms 最多更新一次。PC 的 `LoadedModSnapshot` 只在启动或重载成功后发布，核对解析前后来源指纹、实际内容 SHA-256 与启用集合；查询再次核对当前文件。仅当它与二次 manifest 完全一致时跳过重复解析，仍执行核心 checksum 检查。仅修改启用开关、文件替换、加载失败和未知快照均不能跳过；Android 默认不启用此优化。

PC 每次启动保存独立的 `logs/rwjs-*.log`，保留最近 10 次；目录不可写时回落到 `%LOCALAPPDATA%/RWJS/logs`。日志覆盖引擎输出、启动器日志、未捕获异常、游戏更新异常、窗口关闭和主动退出来源堆栈；`Runtime.halt` 前主动刷新，不能只依赖 JVM shutdown hook。游戏循环遥测与同类更新异常最多每分钟输出一次，避免刷屏淹没关键事件。安装版及启动脚本将 JVM 原生崩溃报告保存到 `logs/hs_err_pid*.log`；断连 EOF 本身不能作为窗口崩溃的证据。

## 1. 核心类映射

| 层 | 混淆类（Android） | 混淆类（Desktop） | 作用 |
|---|---|---|---|
| 引擎主类 | `gameFramework.k` | `gameFramework.l` | `GameEngine.t()` 的返回类型，单例 |
| 模组管理器 | `gameFramework.i.a` | — | `GameEngine.t().bW` 的类型 |
| 模组对象 | `gameFramework.i.b` | — | 单个模组的注册信息 |
| 设置引擎 | `SettingsEngine` | 同 | `GameEngine.t().bN`，持久化 modSettings |
| 路径工具 | `gameFramework.e.a` | — | 目录扫描、路径解析 |
| 单位注册表 | `game.units.custom.l` / `ag` | — | 单位定义管理 |

## 2. 模组对象 `i.b` 关键字段

| 字段 | 类型 | 默认值 | 含义 |
|------|------|--------|------|
| `f` | `boolean` | `false` | **禁用标志**。`true`=禁用，`false`=启用。RWPP 中 `Mod.isEnabled = !it.f` |
| `g` | `boolean` | `false` | **设置已加载标志**。`e()` 方法从 modSettings 恢复状态后置 `true` |
| `c` | `String` | — | 模组显示名 |
| `e` | `String` | — | 模组路径（引擎内部格式，用于 `b(path)` 查找和 `d()` 保存） |
| `q` | `String` | — | 模组名（备用，来自 ini） |
| `s` | `String` | — | 描述 |
| `P` | `String` | `null` | 错误信息（`null`=无错误） |
| `a` | `int` | 自增 | 模组 ID |
| `B` | `boolean` | `true` | 构造时为 `true`，`a(false,false)` 后可能变 `false` |

> **关键**：构造函数 **不初始化 `f`**，Java 默认 `false`（启用）。这是新模组默认启用的根因。

## 3. 模组管理器 `i.a` 关键方法

### 3.1 `d()` — 保存状态

```
遍历 e 列表 → 对每个模组构造 "name|path|enabled/disabled" → 用 "," 拼接
→ 存入 SettingsEngine.modSettings
→ 设置 modSettingsVersion = 1
```

格式：`"ModA|/path/to/A.rwmod|enabled,ModB|/path/to/B.rwmod|disabled"`

### 3.2 `e()` — 恢复状态

```
读取 SettingsEngine.modSettings → split(",") → 每项 split("|") → [name, path, state]
→ b(path) 在 e 列表中查找模组对象
→ 如果找到：
     state=="enabled"  → it.f = false, it.g = true
     state=="disabled" → it.f = true,  it.g = true
→ 如果没找到（模组已被删除）：跳过，日志 "Did not find mod in settings"
```

> **关键**：`e()` 只处理 modSettings 中已记录的模组。扫描到的新模组不在 modSettings 中 → `e()` 不会碰它 → `f` 保持默认 `false`（启用）。

### 3.3 `f()` — 全部禁用

```java
for (i.b mod : e) { mod.f = true; }  // 全部设为禁用
```

### 3.4 `a(boolean p1, boolean p2)` — 重新注册/加载单位

```
1. 遍历 e 列表，重置每个模组的错误状态（P=null, 各种计数器=0）
2. 调用 j()（Android）/ k()（Desktop）扫描全部模组目录
3. 保存当前单位定义列表副本
4. 调用 ag.e()/ag.h() — 解析 f=false（启用）模组的单位定义
5. 如果 p1=true：检查丢失的单位定义
6. 调用 l.A() — 完成单位定义注册
7. 调用 p.F() / n.P() — 刷新玩家相关
8. 调用 f.i.n() / f.g.K() — 网络/其他刷新
```

> **关键**：目录扫描发生在这个方法内部。调用者在进入方法前修改 `e` 中旧对象的 `f`
> 仍然不够，因为步骤 2 会创建本次才发现的新对象。必须在 `j()/k()` 返回后、
> `ag.*()` 开始解析单位前应用状态。

### 3.5 `a(String dir, boolean, boolean)` — 扫描目录

```
列出 dir 下的文件/目录 → 对每个 .ini 文件或子目录
→ 调用 a(name, shortName, fullPath, displayName, p1, p2) 创建/注册模组
```

### 3.6 `a(String, String, String, String, boolean, boolean)` — 创建模组

```
1. b(path) 检查是否已存在同路径模组
2. 如果不存在 → new i.b()，并根据扫描目录参数设置 `f`
3. 设置 c=name, d=shortName, e=path, q=displayName 等
4. 调用 `i.b.j()/r()` 读取 `mod-info.txt` 元数据
5. 添加到 e 列表
```

> 创建方法只读取模组元数据，不在这里解析单位定义；真正的单位加载发生在
> `a(boolean, boolean)` 扫描完成后的 `ag.e()/ag.h()`。

### 3.7 `b(String path)` — 按路径查找

```
遍历 e 列表 → 匹配 it.e.equals(path) → 返回找到的 i.b 或 null
```

### 3.8 `a()` / `b()` — 统计计数

- `a()` 返回：启用（`f==false`）且正常（`B==false`）的模组数
- `b()` 返回：启用（`f==false`）且有错误（`P!=null`）的模组数

## 4. 统一的重载流程

`rwpp-core` 的 `BaseModManagerImpl.executeLocked` 是两端的重载入口。业务层只提交目标，不在获得重载锁前修改引擎开关。两端 `ModManagerImpl` 保留原版引擎调用、线程与资源释放适配，不能绕过共享流程另调 `a(false,false)`。

1. 固定选择快照，互斥重载、扫描和删除（同步从选源和工作副本激活到最终校验共用这把锁，网络下载不占锁），检查 `GameStartSafety`，使上一轮游玩统计和 PC 加载快照失效。
2. 在原生线程记录实际单位池 `custom.l.c` 的模组来源和已启用路径，只留路径，不跨轮保存旧单位引用。`ModReloadPlan` 决定是否先卸载。
3. **纯禁用、纯新增、相同选择、全部关闭**通常只解析一次。旧单位池非空且要移除旧来源并加载新来源，或者切换网游档案且有明确的新启用目标时，先按全禁用解析一次，确认已无模组单位，再清理旧资源。这样在读取新内容前就能释放旧资源，代价是多一次原版解析。中间阶段不切换全局档案、不保存全禁用、不采集 PC 目标快照、不重建菜单。
4. 每次原生解析均在 `ModReloadSelection.during` 内同步完成。扫描后、单位解析前应用目标，受控重载忽略原版 `loadDisabledModData`，**不改持久设置**。`null` 表示没有显式选择，空表表示全部关闭。最终选择经核验才保存；网游档案和临时恢复不覆盖普通配置。
5. 完成重建后清理未使用的图片、音效和本轮退役归档。依场景刷新地图或握手状态，成功后才发布加载快照。异常路径也要恢复线程局部状态、闸门、提示与互斥锁。失败保护见[资源加载安全](mod-load-safety.md)。

### 资源释放和观测

- 仅在原版 `game.i.g()` 确实销毁场景后，两端才清掉 HUD 上次选中的单位（音乐线程也会读取）、旧战报、AI 临时动作与查询列表、路径点查询器 `custom.a.a.b.w` 的命中单位和随机候选、上屏双缓冲的全部旧引用。原版快速清空只重置长度，数组尾部仍能保留整张单位引用图。房内保连接解析不主动销毁场景。
- 原版明确丢弃特效时，`EffectLimitInject.beforeEffectClear(false)` 解除全部槽位的挂载对象并恢复默认模板，包括已经死亡的特效。默认和无限上限都要清理；`keep=true` 完整保留。容量、活动计数和死亡回调仍由原版管理。
- 原版资源类型按名称复用，停用后仍可能持有图标。解析成功后只移除停用类型的图标引用，不删除类型；活动类型与其他单位仍在使用的共享图标继续受保护。
- `ModResourceCacheSweeper` 保护仍被使用的共享资源。PC 在主 GL 上下文释放 Slick 贴图和音效，房内每轮解析在共享 GL 上下文摘除缓存后交还主线程释放。Android 不主动 `Bitmap.recycle()`，音效通过 `SoundPool` 卸载。可继续的单人场景做纯美术刷新时不清场、不主动销毁旧场景贴图。
- 仅对旧来源减去仍启用来源的 `.rwmod` 做 ZIP 逐出。按物理文件而非文件名匹配别名，在缓存锁内复核句柄身份，再由原版延迟约 1.5 秒关闭。不会删除本地包或网络下载缓存；列表元数据保留，未来扫描仍可能重新打开归档。
- `[MODRELOAD]` 记录阶段、单位/图片/声音/ZIP 缓存数量和逐出句柄数；`[MODMEM]` 记录采样堆峰值，`[MODCACHE]` 记录具体清理。数量下降不等于进程工作集或显存立即归零，不用强制 GC 判断成功。
- 判断残留要分三步：先核对单位表、图片/音效缓存和延迟关闭后的归档；再在菜单正常运行时连续启停，观察旧对象弱引用与下一轮内存峰值；最后单独抓堆检查从 GC Root 出发的强引用路径（排除 `Reference.referent`）。先做不带 `-g` 的 `am dumpheap`，再用 `am dumpheap -g` 做回收对照，不能把后者当成用户点击重载后的自然内存。注册表为空不保证旧对象已经不可达，弱引用尚未归零也不一定是泄漏。
- 回归：`ModReloadPlanTest`、`ModReloadLifecycleTest`、`AndroidDiscardedSceneTest`、两端的 `ModSourceCacheTest`、`ModResourceCacheTest` 和 `EffectLimitInjectionTest`。指定完整桌面游戏目录后可运行 `./gradlew -Drwpp.heap.integrationGameRoot=<目录> :rwpp-mod-heap-tool:test --tests '*DesktopExpansionRuntimeWindowTest' --tests '*ModReloadRetentionIntegrationTest'`。离屏测试使用真实桌面核心和 GL/音频，不能替代 Android 真机及在线保活测试。

#### Android 模拟器对照（2026-12-12）

MuMu，Android 15 x86_64，4 核、4 GiB，应用 Java 堆上限 512 MiB。使用隔离 Debug 包和真实引擎，菜单主循环正常运行。每个版本在同一进程中执行 31 次本地重载、8 次跨入口切换、7 次大包重载（基线和三轮启停）。Direct、房内和网游使用本地测试数据，验证的是重载、档案隔离和恢复，不包含真实登录、传输或远端保活。另在模组管理页实际切换并重载，模组单位数为 0 → 32 → 0。

大包约 89.5 MiB，含 1,280 个模组单位。两组均使用统一重载流程，比较补充场景引用与资源图标清理前后。Java 堆是加载检查点采样，RSS 是 `dumpsys meminfo` 轮询值，均非连续测量的绝对峰值。

| 指标 | 补充清理前 | 补充清理后 |
| --- | ---: | ---: |
| 三次加载 Java 堆采样峰值（MiB） | 214.9 / 381.5 / 512.0 | 209.6 / 371.3 / 258.7 |
| 大包阶段最高采样 RSS（MiB） | 2,634.9 | 1,955.2 |
| 最后一次禁用后，单独 GC 诊断的存活弱引用数（单位 / 按归档路径跟踪的图片 / 音效） | 1,263 / 4,948 / 708 | 0 / 0 / 0 |
| 同一诊断点 Java 堆 / 原生堆已分配（MiB） | 134.1 / 717.0 | 20.9 / 99.0 |

补充清理后，每次禁用约 2.15 秒时，模组单位、模组图片/音效缓存和归档句柄都为 0，各轮移除 5,457 个图片键、710 个音效键。**第一轮仍有 1,263 个旧单位定义存活到第二轮加载后**，第二、三次禁用采样时跟踪的弱引用已全部清空。最后一次禁用后先抓不带 `-g` 的堆快照，发现 1,191 个尚未回收的旧定义，未找到强引用路径；随后独立 `-g` 诊断时已为 0。不能据此保证所有模组每轮都立即释放，也不要在产品重载流程中强制 GC。

### 4.1 为什么新模组被自动加载

```
时间线：
  d()/e() 保存状态（此时 e 中没有新模组）
  → a(false,false) 内部调用 j()/k() 扫描，新模组进入 e
  → 旧实现曾在调用 a(false,false) 之前应用状态，只能覆盖旧对象
  → 新对象仍按引擎默认状态进入 ag.e()/ag.h()
  → 单位定义已经被解析后再设 f=true，时机过晚
```

## 5. RWPP 模组管理 API 映射

| RWPP 接口 | 引擎调用 | 说明 |
|-----------|---------|------|
| `applyModSelection()` | 普通重载，最终校验后提交选择 | 模组管理页；唯一允许提交临时恢复选择的入口 |
| `modReload()` | 清场 → 受控重建 → 恢复场景 | 离线、开房前、Direct 加入前；PC 必须持有主 GL |
| `applyContentProfile()` | 切换来源隔离，按需同时刷新美术 | 网游进入、切换与还原 |
| `modReloadKeepConnected()` | 只重建单位表，不停网络 | 房内同步，取消时走原版回落 |
| `modSaveChange()` / `modReregister()` | 使用相同的受控解析及清理 | 兼容入口，PC 已联网时 `modSaveChange` 只保存 |
| `modUpdate()` | 沿用平台扫描入口，不重建单位 | 不触发资源清理 |
| `getAllMods()` | 读取引擎的模组登记表 | 包括禁用项 |

## 6. 解决方案

### 问题总结

1. **新模组被自动加载**：旧实现调用 `a(false,false)` 前就应用启用状态，但新模组是在该方法内部的 `j()/k()` 扫描中才创建，因此状态映射没有覆盖新对象。扫描后的 `ag.e()/ag.h()` 随即按引擎默认状态解析了它。

2. **UnloadedMod 不持久化**：UnloadedMod 只存在于 Compose 状态中，退出再进入模组界面时 `mods` 从 `getAllMods()` 重新初始化，引擎列表中不包含该模组 → 列表中消失。

### 方案：UnloadedMod + 扫描后注入 + 已加载集合

三个机制配合：

**`scanUnloadedMods(existing)`** — 扫描 `modDir` 中的 `.rwmod` 文件，过滤掉引擎已扫描的（按文件名匹配），返回 `UnloadedMod` 列表（默认禁用）。

**`ModReloadSelection` + `ModManagerInject`** — `applyModSelection` 激活完整 UI 状态；
Android 在 `i.a.j()`、Desktop 在 `i.a.k()` 返回后注入，将状态写入本次扫描产生的全部
模组对象。该时点位于单位解析之前。

**`loadedEnabledPaths`** — Mods 页面按规范路径记录最近一次成功重载时真正启用的来源。
若用户打开了不在集合中的模组，“应用”只提示“已启用但尚未加载”，要求先点“重载”。

```
导入流程：
  copyToWithProgress()  → 仅复制文件
  mods.add(UnloadedMod) → UI 列表显示（禁用），引擎零参与

退出再进入：
  mods = getAllMods() + scanUnloadedMods(getAllMods())
  → 文件系统扫描发现新 .rwmod → 以 UnloadedMod 显示（禁用）→ 持久化 ✓

点击重载：
  knownStates 记录所有模组状态（含 UnloadedMod: false）
  applyModSelection() → a(false,false) 内部 j()/k() 扫描
  j()/k() InsertAfter → 对新旧对象应用 knownStates
  ag.e()/ag.h() → 只解析启用模组
  getAllMods() + scanUnloadedMods() → 引擎已包含该模组，scanUnloadedMods 返回空
  → UI 记录本次真正启用的规范路径

点击应用：
  若存在 isEnabled=true 且不在 loadedEnabledPaths 中的模组 → 提示先重载
  若只是导入了默认禁用模组且没有已加载模组被禁用 → 直接退出，不调用引擎
  若禁用或删除了已加载模组 → 提示先重载；删除后退出也会经统一入口重建
```

### 涉及的类与方法

| 组件 | 说明 |
|------|------|
| `UnloadedMod` | 纯文件级 `Mod` 实现，不依赖引擎，默认 `isEnabled=false` |
| `scanUnloadedMods()` | 扫描 `modDir` 按文件名匹配，返回未被引擎加载的 `.rwmod` |
| `ModReloadSelection` | 一次受控扫描期间按完整路径优先匹配开关 |
| 平台 `ModManagerInject` | 在 Android `j()` / Desktop `k()` 扫描后应用状态 |
| `ModsView.mods` 初始化 | `getAllMods() + scanUnloadedMods()` 合并 |
| `ModsView.reloadMods()` | 传入 `knownStates`，成功后更新已加载集合 |

## 7. 重载失败分类与 OOM 防线

### 7.1 失败列表只收引擎真实加载错误

`ModsView.reloadMods()` 重载完成后用 `collectFailedMods()` 收集失败项并弹"加载失败"对话框。
收集时会排除 `TitleErrorMod` / `UnloadedMod` 的**元数据校验错误**（mod-info.txt 缺 title）：

- 禁用模组本就不会被引擎解析，缺 title 只是磁盘文件的元数据问题，与"加载"无关；
- 启用模组缺 title 时单位仍会被引擎正常加载（引擎仅用 title 做显示名）；
- 若把它们混入"加载失败"列表，对话框文案"它们仍保持启用，但单位未成功加载"对禁用模组
  完全失实，会误导用户以为"禁用模组也被加载了"。

元数据错误继续保留在模组卡片上展示（`ModCard` 的错误行），不进对话框。

### 7.2 OOM 防线（`UI.modReloadMemoryExhausted`）

原版会在单位解析期间继续持有旧模板。两阶段重载减少新旧模组同时存活的机会，但无法保证任意组合都能装入内存。`ModLoadSafety` 识别直接或包装的 OOM，记录失败并抛出 `ModLoadFailure`。`GameStartSafety` 锁定本进程后续加载与开局，不刷新地图、不上报同步成功，也不在损坏的单位表上再做取消回落。检查点不强制 GC；重启恢复见[资源加载安全](mod-load-safety.md)。

### 7.3 同步重载使用同一份清单规则

Direct 加入前与普通房间内同步都调用 `reloadSyncedMods`。`selectModSyncFiles` 按名称、大小、SHA-256 选择来源，`modSyncSelection` 构造覆盖已登记项和本次新激活文件的完整路径表。`BEFORE_JOIN` 使用普通重载；`IN_ROOM` 使用保连接重载。重载后用 `isEnabledModSetExact` 验证实际启用的集合，不接受只命中下载缓存、禁用副本、仍启用错误版本或已启用项有加载错误的情况。

## 8. 模组元数据轻量读取

引擎在创建模组对象时调用 `i.b.j()`，该方法调用 `m()` 从 `.rwmod`（ZIP）中读取 `mod-info.txt`，仅解析元数据（名称、描述、版本），**不加载单位定义**。

### mod-info.txt 格式（INI）

```ini
[mod]
title=模组名称
description=模组描述（支持 \n 换行）
minVersion=1.15

[music]
sourceFolder=music/
```

### 引擎解析流程（`i.b.j()` → `i.b.m()`）

1. 构建路径 `sourceFolder + "/mod-info.txt"`
2. 如果是 `.rwmod`（`h==true`）→ 从 ZIP 读取（`g.c("mods-info", path)`）
3. 如果是目录（`h==false`）→ 直接读文件（`a.k(path)`）
4. 解析 INI：`ae.get("mod", "title", null)` → `q` 字段，`ae.get("mod", "description", null)` → `s` 字段

### RWPP 中的轻量解析（`parseModMetadata`）

`UnloadedMod` 在构造时调用 `parseModMetadata(file)`，打开 `.rwmod` 作为 `ZipFile`，读取 `mod-info.txt` 并解析 `[mod]` 段的 `title`/`description`/`minVersion`。开销极小（只读一个小文本文件），不触及单位 `.ini` 文件。

## 9. 模组状态持久化格式

`SettingsEngine.modSettings`（String）：

```
ModName1|/path/to/mod1.rwmod|enabled,ModName2|/path/to/mod2.rwmod|disabled
```

- 分隔符：条目间 `,`，字段间 `|`
- 字段：`[显示名, 引擎路径, enabled|disabled]`
- `d()` 写入，`e()` 读取
- `bN.save()` 持久化到磁盘

## 10. 联机握手校验与 RWPP 握手放行（模组同步 v2）

### 10.1 原版的三道模组关卡

- **注册握手（包 110 REGISTER_CONNECTION，服务器侧）**：桌面 `ad.c(au)` / Android `ae.a(bi)` 的 case 110 依次检查名字长度 → 封禁 → 版本 → **核心单位校验和**（`l.z():I` / Android `k.r():I`，即 getAllUnitsChecksum；不匹配则 `"New Player kicked: Unit checksum mismatch"` + `sendKick(c, "Your core units are different to the server's core units. Game can not be synchronized")` + `c.a("kicked")`，见 `build/tmp-decompile/work/ad_code.txt:6622-6650`、`ae_android_full.txt:10396-10425`）→ 完整性应答 → 房间锁/已开局/密码。桌面该值是 init 时保存的内置核心校验，并不代表当前启用模组内容；自定义单位另走下述定义校验。
- **缺单位自断（客户端，注册后立刻）**：主机把要求的单位表塞进注册/房间信息；客户端 `l.a(j)` 读完整段后对缺失项调用 `l.a(ab, HashMap)` 抛 `custom.bw`，`ae.a(bi)`/`ad.c(au)` 捕获后 `b("Missing unit:"+msg)` 自断并 `closeBattleroom`。握手放行只绕过校验和，**不**过这一关——下载未完成时聊天必然 `not networked`。RWPP 在 `shouldDeferMissingUnitsCheck()` 为真时跳过该抛出并兜底拦截 `Missing unit:` 自断，连接保持到带外同步完成。
- **开局推送**：SERVER_INFO(106) 时服务器把全量单位表推给客户端覆盖本地；客户端缺单位定义直接抛异常断连（"Server sync mismatch"）。同步完成前开局门控应挡住；完成后单位表已齐，这一关按原版走。
- 校验和踢人之后仍有兜底价值：RWPP 放行只是跳过踢人，客户端必须在开局前完成下载+重载，否则开局推送阶段照样崩。
- **两端保留稳定 init 缓存**：`Game.getUnitsChecksum()` 读取原版桌面 `l.z()`（字段 `d`）或 Android `k.r()`（`game.i.c`），`refreshHandshakeChecksumCache()` 保留兼容入口，不再写缓存。桌面实时 `am.bM()` / Android `ce.bt()` 只折叠 52 种内置单位；建造者、运输艇的模板参数读取当前菜单地图水陆状态，实时结果会漂移，不能用于覆盖包 110 的缓存。模组文件 SHA-256、实际启用集合与原版自定义单位定义校验须分开处理，不能用核心 checksum 代替。
- **Android Direct 误报回归**：`AndroidCoreChecksumTest` 用真实内置模板和一格水地图复现实时校验值从 `678359601` 漂移到截图中的 `1130203129`，检查同步读取值与包 110 使用的 `r()` 均保留初始化值。修改只读取既有缓存，不迁移引擎入口线程。运行 `:rwpp-android:testDebugUnitTest --tests '*AndroidCoreChecksumTest'` 及 `:rwpp-core:desktopTest --tests '*DirectModSyncControllerTest'`；后者继续验证真实 checksum 不匹配仍拒绝加入。

### 10.2 RWPP 握手放行（`shouldAllowMismatch`）

普通加入在取得短码、列表等入口提供的 relaymod 房间 key 时，先限时查找清单。所有候选 key 和镜像共用 2 秒总预算。清单缺失、节点不可达、响应无效或预算用完时继续发起原版游戏连接。用户取消会中止查询并结束本次加入。

找到可用清单且本地模组需要同步时，客户端先上报 `joining` Presence、启动心跳并等待约 1.5 秒，让房主的轮询有机会看到本次进房。缺失模组在进房后通过 R2 下载，再走保连接重载。

两段式注入，两端同构（混淆名：桌面 `ad.c(au)`/`l.z()`，Android `ae.a(bi)`/`k.r()`）：

1. **暂存**：包处理 InsertBefore 注入（`NetworkInject.onReceivePacket` / `NetInject.onProcessPacket`）的 110 分支按注册包二进制布局解析出玩家名、客户端校验和，连同连接 `c.f()`（IP）写入 `ModSyncController.pendingRegistration`；解析失败静默回落原版行为。桌面读取顺序：前缀 `l()` → 格式 `f()` → 协议 `f()` → 游戏版本 `f()` → 玩家名 `l()` → 密码 `j()` → [格式≥1] UUID → [格式≥2] token → [格式≥3] 校验和 `f()`；Android 读取器为 `j`（`b.readUTF/readInt` + `j.a()` 密码）。
2. **重定向**：`@RedirectMethod` 把 `ad.c(au)` 内的 `l.z()`（仅比较与日志两处）重定向到 `NetworkInject.redirectUnitsChecksum`（Android：`NetInject.redirectUnitsChecksum` 对 `k.r()`）。回调 `ModSyncController.shouldAllowMismatch(name, ip)` 命中（房主同步会话活跃 + peers 有同名未 synced 的加入者 + IP 不冲突）时返回暂存的客户端校验和使 `!=` 不成立；否则返回真实校验和，原版照踢。

注意：`l.z()`/`k.r()` 在其他方法（如客户端组注册包的 `ad.h(c)`）中的调用不受影响——RedirectMethod 按方法作用域。

加入者侧另有缺单位自断推迟：`CustomUnitInject` 注入 `l.a(ab, HashMap)`，`NetInject`/`NetworkInject` 注入 `ae.b`/`ad.b(String)`。见 10.1。

### 10.3 注入框架的两个坑（已修复并有回归测试）

- `Builder.applyConfig` 必须先应用 redirectMethodInfos 再应用 injectInfos：InsertBefore 会把原方法体复制为 `__original__<m>` 并把原方法改写为跳板，redirect 后做会在跳板里找不到目标调用、静默失效。
- `InjectApi.redirect` 生成的 `__redirect__` 占位方法体必须带默认 return（javassist 对非 void 空方法体报 no return statement）；非 void 目标调用的 `m.replace` 必须经 `$_` 接返回值（否则报 the resulting value is not stored in `$_`）。
- 回归测试：`rwpp-core-api` `InjectRedirectApplyTest`（用真实 game-lib.jar 验证 redirect + InsertBefore 叠加后的字节码形态）。

## 11. 连接态重载红线与保连接重载（`modReloadKeepConnected`）

进房后同步的「应用」阶段需要在**保持联机连接**的前提下重载模组。已连接在房时禁止走普通 `modReload`（Android `t.f()`/`t.q()`、桌面 `B.e()`/`B.x()`）：

- **`t.f()` 停游戏主循环** → 网络保活泵停摆：网络引擎的 `l()`（超时检测）与 `a(float)`（网络 tick）由主循环每帧驱动（Android `i.a(float,int)` 内 `bU.l()`/`bU.a(float)`，桌面 `i.b(float,int)` 内 `bX.a(float)`），主循环一停，对端计时器超时断开连接（`ae.C=false`）。此后 `ae.k(msg)` 发送聊天退化为 `a(null, -1, null, msg)` 本地回显——消息只有文本没有名字，且根本不出网。
- **`k.bo=true`（重载标志）被网络 tick 读到会直接 `b("queDisconnect")` 断连**（`ae.a(float)` 内）。
- **`t.q()` 重建菜单态**：清空并重建玩家数组（`p.b(10,true)` + 新 Player 对象 + 重设本地玩家）、加载菜单背景图——房间状态被直接摧毁。
- **禁止把 `bW.a()` 投进主循环**：Android `Game.post` 在 `i.b(float)` InsertBefore **同步 invoke**。重模组单位解析可达数十秒，整段主循环（含网络泵）被堵住，效果与停主循环相同。Mods 页普通重载可走 `game.post`，开房前仍按平台约定执行；房内同步不得。

保连接重载共用第 4 节的重建流程，在 **IO 工作线程**解析，不清场，不重建菜单，两个解析阶段之间也不解除网络闸门。置位 `KeepConnectedReload` 期间：

- Android `BaseEngineInject.onMainLoop`（`a(float,int)`）、桌面 `GameInject.onMainLoop`（`b(float,int)`）只泵网络并 `InterruptResult` 跳过原方法体（避免单位 tick 与注册表重建打架）。
- 看门狗线程 `rwpp-modsync-net-watchdog`：若超过约 50ms 主循环未 `markGameTick`（GameView 暂停等），补调同一对网络方法；与主循环用 `lastGameTickAt` 互斥，避免双泵。
- 结束后调用平台握手准备钩子；桌面保持原版核心缓存，Android 原实现待独立验证（见 10.1）。
- apply 后读 `gameRoom.isConnecting`：须**连续稳定约 1s** 才算活着（`directJoinServer` 在 relay TCP 成功即返回，随后 `PACKET_RECONNECT_TO` 还会再断一次）；仍连接则 upsert `phase=synced`；已死则保持 `applying` Presence（握手放行要求 `phase != synced`）并用本轮加入地址重连（再等稳定），失败 `failInRoom`，禁止僵尸房。
- 资源失败向上传播，不再进行原版回落；只有用户主动取消才允许回落。

房内同步时 App 层按 `inRoomSyncActive` 抑制重载弹窗与下载卡片，进度由房间页 `RoomSelfSyncBar` 行内呈现。进房下载路径不得置 `UI.showNetworkDialog`；取消/失败须先自增 `receivingEpoch` 再清 phase，否则迟到进度回调会在回多人列表后把「正在下载房主模组」卡片漏出来。blob 走独立 `blobClient`（空闲 60s / 整次 15 分钟），断流用 HTTP Range 续传。

房主分享模组时，若节点启用了 Rainyun ROS，就优先向 ROS 签发上传票据。`/api/v1/capabilities` 需要声明 `upload_auth_required`、`upload_enabled`，以及 `r2_direct_upload` 或 `rainyun_direct_upload` 至少一项为 `true`，并提供 HTTPS 地址。本机联调可用回环 HTTP。房主仍向同步节点注册房间、查缺和发布清单。上传时，客户端通过 `POST /api/v1/files/{sha256}/upload-ticket?key=...` 领取带提供商信息的票据，向对应的签名存储地址流式 PUT，再调用 `complete` 确认。ROS 上传后的 `complete` 请求会同步校验 ROS 对象并登记副本，随后后台 worker 异步复制到 R2；客户端轮询 `sync-status`，直到 R2 副本可用后才完成分享。房间状态条显示上传到雨云和同步到 R2 两个阶段；若未启用 ROS，则继续直接上传 R2。账号和房间凭据只用于同步节点请求。对象已存在时跳过数据上传，但 ROS 对象尚未复制到 R2 时仍等待复制完成。确认暂时失败时，客户端使用同一上传会话重试确认。上传失败或取消时，客户端上报提供商、已发送字节和结果；成功事件与后台的 ROS→R2 复制事件由服务端记录。直传失败后房主可在客户端重新分享。

加入者通过 `GET /api/v1/files/{sha256}/download-sources?key=...` 获取 R2 主源和 ROS 备用源。R2 副本尚未可用时，ROS 会作为主源。客户端先尝试 R2，连接失败、临时票据失效或存储端暂时不可用时回退到 ROS，并从已写入位置使用 Range 续传。存储请求不携带同步节点的账号凭据、Cookie 或客户端拦截器。房间状态条显示 R2 下载、切换到雨云和雨云下载阶段。客户端校验清单长度和 SHA-256 后才会应用模组，并向服务端报告实际使用的提供商、回退来源和传输结果。协议回归位于 `rwpp-core-api` 的 `R2ModSyncTest`。

应用阶段点取消：先退房回多人列表，再弹 `cancellingReload`「正在取消」框。`ag.e()`/`ag.h()` 一开始就清空 `l.c`/`l.d`，不能半截停；注入在按目录加载入口对自定义模组抛 `ReloadAbortToVanilla`，然后全禁用并再跑一次原版-only 保连接重载。Android 退房不得立刻 `activityResume`/`i.q()`（会扫单位表 → CME）；须等回落结束、闸门仍开时由 `refreshMenuAfterDisconnect` 再跑，然后才 `KeepConnectedReload.end()`。`clearRoomPresence` 在回落期间不得取消该 job。

**relaymod 必须部署 `PeerPhaseSynced`**：客户端终态上报 `phase=synced`；旧服务端 `ValidPeerPhase` 不含该枚举会 400，心跳失败约 45s 后 `peer_secret` 失效。未升级的服务端上客户端会回退 `applying` 保 TTL，但房主开局门控会把该玩家视为未完成。
