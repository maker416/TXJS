<div align="center">
<h1>铁锈战争极速版</h1>
<div align="center">
  <strong>基于 RWPP，面向萌新云生态的多平台铁锈战争启动器</strong>
</div>
<br />
<div align="center">
 <img src = "https://github.com/Minxyzgo/RWPP/blob/main/rwpp-core/src/commonMain/composeResources/drawable/logo.png" width = "100px"/>
</div>
<br />

----
[![Kotlin](https://img.shields.io/badge/kotlin-2.1.20-blue.svg?logo=kotlin)](http://kotlinlang.org)
[![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-1.10.1-brightgreen)](https://www.jetbrains.com/lp/compose-multiplatform/)
![Android](https://img.shields.io/badge/Android-green)
![Desktop](https://img.shields.io/badge/Desktop-tomato)
[![License](https://img.shields.io/badge/License-AGPL--3.0-blue.svg)](./LICENSE)
</div>

## 关于本项目

**铁锈战争极速版**是从 [RWPP](https://github.com/Minxyzgo/RWPP) 体系 fork 并独立维护的项目，在遵守上游及本仓库**开源许可**的前提下持续开发。技术基底与 RWPP 一脉相承，产品方向聚焦于**萌新云**与更清爽的铁锈联机体验，致力于缓解当前铁锈生态中的典型痛点。

### 我们关注的问题

- **上手与开放流程繁琐**：原版路径长、步骤多，不利于快速开局。
- **服务器列表体验混乱**：列表信息杂乱，难以快速找到合适房间。
- **广告与干扰过多**：影响浏览与进房效率。
- **公开房间曝光困难**：房间难以稳定、清晰地出现在公开列表中，房主与玩家匹配成本高。

本项目以「极速版」为定位，在 RWPP 能力之上持续优化上述体验（具体能力以各版本 Release 说明为准）。

### 模组分享与双桶同步

通过 relaymod 分享模组需要先登录极速版账号；接收同步和下载仍免登录。
服务端每次验证房主 token 并检查房间归属。分享中登录失效会停止上传，在房间状态条重新登录后可点击「重新分享」。

部署新版服务端时配置 UAS 地址及 TXJS 应用 Key 白名单，并将客户端「同步服务器地址」设为实际的 HTTPS 入口；
公网 HTTP 地址和未升级的同步节点不能接收上传凭据，本机 HTTP 仅用于联调。
新分享只向雨云上传。服务端应启用雨云 ROS 并转发 `/api/v1/` 和 `/api/v2/mod-sync/`。检查 `GET /api/v1/capabilities` 的 `mod_sync.api_versions` 是否包含 `2`；`protocol_version` 是账号协议，不能代替模组协议声明。未声明 v2 的旧节点可继续提供兼容下载；房主只兼容支持雨云直传的旧节点。仅提供 R2 上传的节点无法新开分享。

- **房主**：同一份内容只上传一次，复用已校验的雨云原件。v2 在原件校验完成后即可发布，不必等待 R2 填充。雨云暂停接收或容量不足时不会转传其他存储桶。
- **玩家**：优先读 R2，未缓存时直接读雨云。双源下载从开始接收 R2 正文起按整秒计量，连续 10 秒每秒都不足 1 MiB 时切到雨云，优先从已有字节继续。任一秒达到 1 MiB 就重新计时。低速只影响当前文件，下一次仍优先尝试 R2。仅有 R2 时不会因低速主动中断。
- **断网与恢复**　v2 保留 3 秒首字节和 8 秒空闲超时。真正连接失败或断流的线路在当前网络冷却约 5 分钟，换网后可重新试连。常规重试耗尽后，客户端会在约 2 分钟内等待恢复并重试。恢复下载并超过此前最远断点后，再断网会重新计时。取消会停止自动重试。重进同一房间或重启后，同节点、同清单、同一文件的断点可以继续使用。下次同步会清理超过 24 小时的断点，未使用断点合计最多保留 512 MiB。仅当文件长度和 SHA-256 校验通过、房主清单仍匹配时才应用。
- **运维**：服务端可选的核查留样复用原件校验流，客户端无需额外上传。具体配置见 RWJS-all 的 `modules/relaymod/README.md`。

手动联调：在 TXJS 根目录执行 `./gradlew :rwpp-core-api:modSyncSmoke`，默认只读检查正式配置的第一个 HTTPS 节点、v2 房间查询及登录要求。Android Debug 默认用测试渠道，联调正式节点时显式指定 `-PclientApiProfile=official`。普通构建和单元测试不会执行此任务。

上传联调需要为当前终端设置专用测试账号的 `RELAYMOD_TOKEN`（默认使用客户端应用标识，可用 `RELAYMOD_APP_KEY` 覆盖），再执行 `./gradlew :rwpp-core-api:modSyncSmoke --args=upload`。任务会创建随机房间，实际上传一个小型测试模组，检查发布、匿名下载与 SHA-256、雨云 Range、R2 优先和原件复用，最后注销房间。拿到双源计划后，诊断客户端会在本机截断 R2 响应，验证雨云跨桶续传和线路冷却；模拟故障不向服务端上报。对象仍按服务器的保留策略回收。若 45 秒内没拿到 R2 来源、正常下载发生回退或无法取得续传所需的 R2 数据，输出 `PARTIAL`，即使任务成功，也不代表已验证 R2 可用。令牌不要写入命令行或提交到仓库。

在 TXJS 根目录执行 `./gradlew :rwpp-core-api:modSyncResilienceCheck` 可离线复跑断网恢复、独立 JVM 重启续传、36 个模组混合下载和四路并发低速切换。该任务只使用本机回环服务，无需账号。场景与实测字节数见[第三阶段联调记录](docs/模组同步第三阶段联调.md)。

公网大文件验收复用 `modSyncSmoke` 任务与专用账号，显式替换 `--args=upload` 参数。每次执行只跑一个场景，使用 96 MiB Java 堆，线上场景会产生真实存储和下载流量。实测数据见[第一阶段多场景联调](docs/模组同步第一阶段联调.md)和[第二阶段 100 MiB 公网与限速联调](docs/模组同步第二阶段联调.md)。

| 参数 | 验证内容 |
| --- | --- |
| `--args=1m`、`--args=10m`、`--args=50m`、`--args=100m` | 流式生成相应 MiB 数的有效测试模组，记录雨云上传、等待校验、发布、首次观察到 R2 和下载耗时，落盘后再验 SHA-256。 |
| `--args=batch` | 1 个 10 MiB 和 9 个 512 KiB 的不同模组，发布后立即在另一个房间重新分享，断言零上传计划、零回执，再从原房间下载并校验全部模组。 |
| `--args=cancel` | 10 MiB 模组写出部分数据后取消，检查房间仍在准备、没有可下载清单，再注销房间。上传预留由服务端按票据过期和清理策略释放。 |

10 MiB 和批量场景另用独立下载器在 R2 传输中途模拟断流与网络标识改变，检查跨源 Range、重新试连和旧线路冷却，不会切换系统网络。缓存时间从发布响应到首次观察到缓存来源，按约 2 秒轮询，最长等 150 秒；校验等待含回执与状态轮询。请检查 `CACHE`、`TRANSFER` 和 `PARTIAL`，区分原件兜底成功和 R2 直接命中。

### 开放平台积分支付

账号中心的「积分支付」可输入平台订单号，核对收款应用和积分后输入独立六位支付密码确认；支付密码通过 UAS 绑定邮箱验证码设置或重置。网游也可用支付 ID 拉起确认界面。部署须先启用 UAS HTTPS 和新版支付接口，详见 [客户端积分支付](docs/积分支付.md)。

### 网游网页入口

在玩法大厅选择网游即可查看封面和完整介绍。点击「进入网游」后，已登录的玩家会打开审核通过的供应商网页，未登录的玩家先登录再进入。网页通过受限桥接选择区服，下载许可和真实入服仍由客户端处理。接入方式与独立联调包见 [网游网页入口](docs/网游网页入口.md)。

<h1 align="center">下载</h1>

请在 **本仓库 Releases** 页面下载对应平台的发行包（若仓库已迁移，请使用新仓库的 Releases）。

<h1 align="center">运行</h1>

## Windows（Inno Setup）

- 运行 `RWJS-Setup.exe`，默认安装到 `C:\Program Files\RWJS`，也可选择独立目录。
- 安装包自带游戏运行资源和 Java 运行时；通过桌面/开始菜单快捷方式或 `RWJS.exe` 启动。
- 此安装器采用全新的 RWJS 身份，不迁移旧 MSI 安装。

## Jar 版本

- 安装 **Java 17** 或以上。
- 将发行包中的 `.jar` 放到游戏根目录，例如：  
  `SteamLibrary\steamapps\common\Rusted Warfare\`
- 使用随包提供的 `launcher.bat` 或等价脚本启动（以 Release 说明为准）。

<h1 align="center">构建</h1>

- 使用 **OpenJDK 17** 或以上。
- 桌面端可执行任务：`rwpp-desktop:packageReleaseUberJarForCurrentOS`
- 构建 Windows 一体包：执行 `./gradlew :rwpp-desktop:packageInnoDistribution`，或 `powershell -File packaging/build.ps1 installer`（需 Inno Setup 6.5+ 和本机原版游戏目录；见 [打包说明](packaging/README.md)）。
- Android 端若缺少部分 assets/res，可从本机已安装的铁锈战争客户端中对照补齐。

## 模组堆内存分析工具

安装 Java 21 后，双击仓库根目录的 `启动模组内存分析.bat` 即可打开独立桌面界面，支持选择或拖入模组、批量分析、单位占用排行及 TXT / CSV 导出。结果为静态估算。构建、命令行用法与估算范围见 [工具说明](docs/mod-heap-tool.md)。

<h1 align="center">参与贡献</h1>

若发现缺陷或有功能建议，欢迎提交 Issue；也欢迎通过 Pull Request 参与改进。

<h1 align="center">致谢与协议</h1>

- 上游启动器：[RWPP](https://github.com/Minxyzgo/RWPP)
- 相关生态：[RW-HPS](https://github.com/deng-rui/RW-HPS)

**许可**：本仓库沿用 **GNU Affero General Public License v3.0（AGPL-3.0）**（见根目录 [`LICENSE`](./LICENSE)）。fork 与再分发时请务必保留许可与版权信息，并遵守 AGPL-3.0 的全部义务。
