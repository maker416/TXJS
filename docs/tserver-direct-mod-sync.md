# TServer 同端口模组同步 Direct v4

客户端使用独立 TCP 连接访问游戏端口上的 Direct 服务，每条连接处理一项请求。普通模组房从清单按需下载独立模组，网游扩展房使用同一协议分发完整 ZIP。准备完毕后另开原版游戏连接，继续执行原版的版本、密码、单位校验及玩家注册。

## 探测和回落

手动 IP、列表直连、收藏和邀请共用加入流程，地址省略端口时使用 `5123`。客户端对可探测的主机和端口发一次初始 `TXJSMD4\n` 清单请求。若未收到可识别的 Direct 响应，普通加入继续走现有流程。有 relaymod 房间标识时先预检，没有时直接发起原版游戏连接。要求网游扩展的加入需要可用的 Direct 清单，探测未识别时提示加入失败。短码、中继地址及快速建房指令沿用对应入口。

客户端已停止探测 Direct v1–v3。收到可识别的 Direct `ERROR` 会报告对应错误。识别 Direct 后发生的非法响应、房间变化、下载或重载错误同样终止本次加入。

TServer 通过 `mods.sync.enabled=true` 提供 Direct，无需在客户端增加 `modSyncApiUrls`。`mods.sync.http.enabled=false` 会关闭独立 HTTP 同步端口及依赖它的列表接口，可使用现有房间目录服务或手动地址。relaymod 走独立的 HTTP 服务。 [模组同步架构](../AGENTS.md#模组同步带外方案)

## 同步、预约和游戏注册

1. 获取清单并验证游戏版本、房间 scope、状态及内容。加入等待中的房间时，先发送 `RESERVE` 为当前 scope 预约一个实际槽位，续租覆盖下载、应用和注册。
2. 普通模组房通过名称、大小及 SHA-256 匹配本地模组或已验证的缓存，只下载缺失项。下载完复核清单，再应用精确的启用集合，空清单也会关闭多余模组。已成功加载的内容快照与清单一致时可复用，否则沿用平台的 `modReload(forceImmediate=true)`。核对实际启用集和可用的服务端核心单位 checksum，保持两端原版初始化时的稳定校验缓存，再复核清单。
3. 扩展房按 SHA-256 下载完整 ZIP，或复用提前加载且与当前区服清单一致的包。客户端验证内容、应用整套资源并核对官方 checksum 后，发送当前修订的 `CONTENT_READY`，再复核清单。普通模组房预约时提交空修订，扩展房预约时提交完整 ZIP 的 SHA-256。 [网游扩展包制作与接入](网游扩展包制作与接入.md)
4. 客户端连接原版游戏 socket，把预约 token 的 64 个小写十六进制字符填入包 160 的已有 query 字段，格式为 `txjsmd4_<token>`。客户端在打开房间界面前轮询 `RENEW`，收到 `admitted` 表示真实玩家已完成注册。准入等待最多 30 秒。
5. 取消和失败时，客户端停止续租、关闭同步连接并尽力发送 `RELEASE`。已经接入引擎但尚未打开房间的连接会断开。成功后也会清理预约，已注册的玩家继续由真实连接持有原槽位。

`reserved` 表示槽位已为本次同步保留，`claimed` 表示挂接了在途原版握手，`admitted` 表示真实玩家已注册。TServer 通过同一容量账本处理普通玩家、同步预约及 AI，并用未完成的同步预约约束手动和自动开局。Direct 入房不创建 relay Presence。

## 对局恢复

支持恢复及本轮结果查询的区服会在清单同时置位 capabilities 的低两位。真实注册成功后，客户端可请求绑定实际端点、服务端实例、房间和内容修订的恢复凭证。客户端在平台受保护存储可用时保存凭证，供重启后恢复同一对局。连接已有对局时，客户端使用此前保存的凭证和本地内容，生成本轮 16 字节随机 nonce，并把 `txjsmd4r_<secret>_<nonce>` 填入原版预注册 query。secret 为 64 个小写十六进制字符，nonce 为 32 个。`CHECK_RESUME` 只确认同 nonce 对应的真实注册，成功后由原版恢复对局。

## 线格式

每个请求先写入八字节前缀 `54 58 4a 53 4d 44 34 0a`（`TXJSMD4` 和一个 LF）。请求和响应接着各用一帧 `int32 payload_length + int32 kind + payload`，长度仅计 payload，响应省略 magic。整数采用大端编码。`string` 是 `int32` UTF-8 字节数和对应字节，最大 64 KiB。

| kind | 名称 | payload |
|---:|---|---|
| 1 | GET_MANIFEST | 空 |
| 2 | MANIFEST | 见下文 |
| 3 | GET_FILE | 32 字节 SHA-256 + int64 offset |
| 4 | ERROR | string 错误码 |
| 5 | FILE | int64 total_size + int64 offset + 32 字节 SHA-256 + 从 offset 开始的文件内容 |
| 6 | RESERVE | string scope + 32 字节 token + string content_revision |
| 7 | LEASE | string scope + int64 ttl_ms + int64 renew_after_ms + string state + int32 occupied_slots + int32 slot_limit + int32 reserved_slots |
| 8 | RENEW | string scope + 32 字节 token |
| 9 | RELEASE | string scope + 32 字节 token |
| 10 | RELEASED | 空 |
| 11 | ISSUE_RESUME | string scope + 32 字节 token |
| 12 | RESUME_GRANT | string server_instance + 32 字节 secret |
| 13 | CONTENT_READY | string scope + 32 字节 token + string content_revision |
| 14 | CHECK_RESUME | string scope + 32 字节 secret + 16 字节 nonce |

`MANIFEST` 字段顺序如下。

```text
int32  protocol_version = 4
string game_version
string scope
string status
byte   lobby (0 或 1)
int64  host_units_checksum
int32  mod_count
repeat mod_count:
    string name
    int64  size
    byte[32] sha256
string server_instance
string phase (lobby / match / unavailable)
int32  capabilities
string content_revision
if content_revision 非空:
    string artifact_name
    string media_type
    string version
    int64  size
    byte[32] sha256
```

普通模组房的 `content_revision` 是空字符串且没有工件字段。扩展房的逐模组数组为空，清单提供单个工件，`content_revision` 等于完整 ZIP 的小写十六进制 SHA-256，媒体类型为 `application/vnd.rwjs.game-expansion+zip`。清单的位标志依次表示对局恢复（bit 0）、本轮恢复结果查询（bit 1）和独立下载端点（bit 2）。独立下载端点提供清单及文件，预约和原版注册访问游戏区服。

`FILE` 的 `payload_length` 为 `48 + total_size - offset`。客户端流式下载，短暂断流时在本次任务内按 offset 续传，并在校验完整 SHA-256 后发布到缓存。客户端清单上限为 1 MiB，普通模组最多 256 项、单项 512 MiB、合计 2 GiB，扩展包上限 1 GiB。SHA-256 用于验证收到的文件与清单一致，传输沿用明文 TCP。

## 回归入口

```powershell
.\gradlew.bat :rwpp-core-api:test --tests '*Direct*'
.\gradlew.bat :rwpp-core:desktopTest --tests '*Direct*'
.\gradlew.bat :rwpp-android:testDebugUnitTest --tests '*AndroidCoreChecksumTest'
.\gradlew.bat :rwpp-desktop:compileKotlin :rwpp-android:compileDebugKotlin
```
