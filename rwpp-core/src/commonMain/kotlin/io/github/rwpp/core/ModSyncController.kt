/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.rwpp.app.LauncherVisibility
import io.github.rwpp.app.pollWhileVisible
import io.github.rwpp.app.whileVisible
import io.github.rwpp.account.AccountSession
import io.github.rwpp.config.AccountPreferences
import io.github.rwpp.config.resolveAccountAppKey
import io.github.rwpp.net.sync.ModSyncCredentials
import io.github.rwpp.appKoin
import io.github.rwpp.config.ConfigIO
import io.github.rwpp.config.MultiplayerPreferences
import io.github.rwpp.event.EventPriority
import io.github.rwpp.event.GlobalEventChannel
import io.github.rwpp.event.broadcastIn
import io.github.rwpp.event.events.DisconnectEvent
import io.github.rwpp.event.events.JoinGameEvent
import io.github.rwpp.event.events.StartGameEvent
import io.github.rwpp.game.Game
import io.github.rwpp.game.mod.KeepConnectedReload
import io.github.rwpp.game.mod.Mod
import io.github.rwpp.game.mod.ModPayload
import io.github.rwpp.game.mod.ModLoadFailure
import io.github.rwpp.game.mod.payloadDescriptor
import io.github.rwpp.game.mod.preparePayload
import io.github.rwpp.game.GameStartSafety
import io.github.rwpp.AppContext
import java.io.File
import java.io.IOException
import io.github.rwpp.game.mod.ModManager
import io.github.rwpp.game.mod.NetworkModCache
import io.github.rwpp.game.mod.NetworkModDescriptor
import io.github.rwpp.game.mod.selectModSyncFiles
import io.github.rwpp.gameVersion
import io.github.rwpp.i18n.I18nType
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.io.SizeUtils
import io.github.rwpp.logger
import io.github.rwpp.net.ConnectionFailure
import io.github.rwpp.net.ConnectionFailureReason
import io.github.rwpp.net.ConnectionFailureStage
import io.github.rwpp.net.connectionFailure
import io.github.rwpp.net.localized
import io.github.rwpp.net.Net
import io.github.rwpp.net.RoomDescription
import io.github.rwpp.net.sync.ModSyncClient
import io.github.rwpp.net.sync.ModSyncException
import io.github.rwpp.net.sync.ModTransferStage
import io.github.rwpp.net.sync.RoomManifestResponse
import io.github.rwpp.net.sync.RoomRegisterRequest
import io.github.rwpp.net.sync.SID_PREFIX
import io.github.rwpp.net.sync.SyncPeerPhase
import io.github.rwpp.net.sync.SyncPeerSnapshot
import io.github.rwpp.net.sync.SyncPeerUpsertRequest
import io.github.rwpp.net.sync.forAddress
import io.github.rwpp.net.sync.forRoomDescription
import io.github.rwpp.net.sync.toNetwork
import io.github.rwpp.net.sync.toSnapshot
import io.github.rwpp.net.sync.toSync
import io.github.rwpp.ui.LauncherPage
import io.github.rwpp.ui.UI
import io.github.rwpp.ui.resetNavigation
import io.github.rwpp.widget.loadingMessage
import io.github.rwpp.widget.parseEngineLoadProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 模组同步控制器（带外同步方案，v2：进房后同步）。
 *
 * 游戏联机通讯保持原版；模组同步完全由启动器在公网同步服务器（relaymod）上带外完成：
 * - 房主侧：进房拿到短码后注册同步房间（含单位校验和）、上传缺失的 mod blob、心跳续期，
 *   离房时注销；并轮询加入者 Presence 进度供房间页展示与握手放行判定（[shouldAllowMismatch]）。
 * - 加入者侧：进房前 [preJoinSync] 只做轻量段——查清单、本地已完全一致则按原版加入，
 *   否则上报 joining Presence 供房主握手放行；进房成功后由 [onJoinedRoom] 启动
 *   [runPostJoinSync]，在房间内后台等待/下载/重载/校验，全程可正常聊天，
 *   进度显示在玩家列表该玩家名字旁（[roomPeerBadges]）。
 */
object ModSyncController {
    private val scope = CoroutineScope(SupervisorJob())
    private val syncEntryJobs = JoinEntryJobs(scope)

    /** 开房对话框「传输模组」开关的选择，由 HostGameDialog 在点击开房时写入。 */
    var hostSyncRequested by mutableStateOf(false)

    /** 房主侧同步会话状态，供房间页展示一行状态。 */
    var hostSyncState by mutableStateOf<HostSyncState>(HostSyncState.Off)
        private set

    /** 房主侧：正在带外同步、尚未进房的加入者进度快照。 */
    var hostPeerSnapshots by mutableStateOf<List<SyncPeerSnapshot>>(emptyList())
        private set

    /** 房客视角的行内徽章快照（peer 脱敏轮询结果），按显示名索引。 */
    private var peerViewSnapshots by mutableStateOf<Map<String, SyncPeerSnapshot>>(emptyMap())

    /**
     * 房间页玩家名字旁的同步徽章数据源，按显示名索引。
     * 房主取 peers 轮询快照（含 ip）；同步中的房客取 peer 视角脱敏轮询结果。
     */
    val roomPeerBadges: Map<String, SyncPeerSnapshot>
        get() = if (hostKey != null) {
            hostPeerSnapshots.associateBy { it.displayName }
        } else {
            peerViewSnapshots
        }

    // ---------------- 握手放行（v2 进房后同步） ----------------

    /** 注册握手暂存：包 110（REGISTER_CONNECTION）入口由注入层解析写入，仅房主侧有意义。 */
    class PendingRegistration(
        val name: String,
        val ip: String?,
        val clientChecksum: Int,
    )

    /**
     * 当前正在处理的注册请求。ad.c / ae.a 均为 synchronized，注册包在单网络线程内串行处理，
     * 且单位校验和读取仅在包 110 分支内发生，因此该暂存无需加锁也不会被跨包串扰。
     */
    @Volatile
    var pendingRegistration: PendingRegistration? = null

    /**
     * 握手放行判定（跑在持锁的网络线程上，必须纯内存、不阻塞）：
     * 仅当房主同步会话活跃、peers 中存在同名且尚未 synced 的加入者、且 IP 不冲突时放行。
     * IP 双匹配是防同名撞车的加固；relay 未记录 ip（旧服务端）或连接取不到 ip 时退化为仅名字匹配。
     */
    fun shouldAllowMismatch(name: String, ip: String?): Boolean {
        if (hostKey == null) return false
        val peer = hostPeerSnapshots.firstOrNull {
            it.displayName == name.trim() && it.phase != SyncPeerPhase.SYNCED
        } ?: return false
        return peer.ip == null || ip == null || peer.ip == ip
    }

    /**
     * 进房后同步尚未完成（waiting / downloading / applying / joining）。
     * 真正失败走 [failInRoom]（先清 phase 再 isKicked 警告），此时本方法为 false，允许回列表。
     */
    fun isInRoomSyncInProgress(): Boolean {
        val phase = inRoomSyncPhase
        return phase != null && phase != SyncPeerPhase.SYNCED
    }

    /** 引擎 Loading/`Missing`/`Kicked` 不得当成踢人回列表（含保连接重载尚未结束）。 */
    fun shouldSuppressEngineKickUi(): Boolean =
        KeepConnectedReload.active || isInRoomSyncInProgress() || cancellingReload

    /**
     * 进房后同步期间推迟客户端「缺单位 / 缺模组」自断。
     * 原版在注册后仍会核对主机要求的单位表，缺失即 `Disconnect: Missing unit`（`ae.C=false`），
     * 聊天退化成 `sendChatMessage: not networked` 本地回显。握手放行只绕过包 110 校验和，
     * 这一关必须另外拦住，下载期才能真正出网聊天。
     */
    fun shouldDeferMissingUnitsCheck(): Boolean {
        if (KeepConnectedReload.active) return true
        if (cancellingReload) return true
        if (isInRoomSyncInProgress()) return true
        if (syncEntryActive) return true
        if (pendingPostJoin != null) return true
        return postJoinJob?.isActive == true
    }

    /** 等待房主 preparing 的轮询次数上限（每次 2s，共约 60s）。 */
    private const val PREPARING_POLL_MAX = 30
    private const val PREPARING_POLL_MS = 2_000L
    private const val HEARTBEAT_MS = 60_000L
    private const val PEER_POLL_MS = 1_000L
    private const val PEER_REPORT_MIN_INTERVAL_MS = 500L
    /** applying / joining 阶段 Presence 心跳间隔（须明显短于 relaymod PeerTTL=45s）。 */
    private const val PEER_PHASE_HEARTBEAT_MS = 5_000L
    /** 应用阶段从引擎 loading 文案刷 Presence 单位计数的间隔。 */
    private const val APPLY_UNIT_PROGRESS_MS = 200L
    /** 上报 joining Presence 后等待房主轮询看到自己的时间（房主侧 1s 轮询）。 */
    private const val JOIN_SETTLE_MS = 1_500L
    /** 同步进房被踢的静默重试次数上限。 */
    private const val SYNC_ENTRY_MAX_RETRY = 2
    /** 进房成功后被踢重试窗口的宽限期（覆盖注册后异步到达的 kick 包）。 */
    private const val ENTRY_GRACE_MS = 4_000L
    /** apply 后等待连接稳定：须长于 relay `PACKET_RECONNECT_TO` 换线窗口（约数百毫秒）。 */
    private const val CONNECT_STABLE_MS = 1_000L
    /** apply 后若已在房，短等确认不是换线瞬间的假连接。 */
    private const val APPLY_CONNECT_WAIT_MS = 1_500L
    /** 重连后等待真正进房（过完 relay 换线 + 第二次 REGISTER）的上限。 */
    private const val REJOIN_CONNECT_TIMEOUT_MS = 8_000L

    private var hostJob: Job? = null
    @Volatile
    private var hostScope: CoroutineScope? = null
    @Volatile
    private var hostClient: ModSyncClient? = null
    @Volatile
    private var preparedHostClient: ModSyncClient? = null
    @Volatile
    private var retryHostRoom: Triple<String, String, String>? = null
    private val hostGeneration = AtomicLong()
    private var heartbeatJob: Job? = null
    private var peerPollJob: Job? = null
    private var hostCleanupJob: Job? = null
    @Volatile
    private var hostKey: String? = null
    @Volatile
    private var hostSecret: String? = null

    private var preJoinJob: Job? = null
    private var postJoinJob: Job? = null
    /** [preJoinSync] 轻量段暂存、[onJoinedRoom] 启动进房后同步时消费的上下文。 */
    private var pendingPostJoin: PostJoinContext? = null
    /** 同步进房窗口（含被踢静默重试宽限期）是否活跃；平台层被踢告警据此判定是否抑制。 */
    @Volatile
    var syncEntryActive = false
        private set
    private var syncEntryRetriesLeft = 0
    private var syncEntryAddress: String? = null
    private var syncEntryRelayUuid: String? = null
    /** 进房后同步期间保留的加入地址，供 apply 后连接已死时重连（不依赖 4s 后清掉的 syncEntryActive）。 */
    private var inRoomJoinAddress: String? = null
    private var inRoomJoinRelayUuid: String? = null
    /** 被踢静默重试是否已排定尚未执行；排定期间 [finishJoinerPresence] 不得清理 ctx/Presence。 */
    @Volatile
    private var syncEntryRetryScheduled = false
    /** 进房成功后继续保留的 Presence reporter（synced 心跳）；开局或断线时由 [clearRoomPresence] 清理。 */
    private var roomPresenceReporter: PeerProgressReporter? = null
    private val roomPresenceMutex = Mutex()
    private var peerViewPollJob: Job? = null
    private var presenceCleanupJob: Job? = null
    private var eventsBound = false

    sealed interface HostSyncState {
        data object Off : HostSyncState
        data class Preparing(
            val doneCount: Int,
            val totalCount: Int,
            val uploadedBytes: Long,
            val totalBytes: Long,
            val transferStage: ModTransferStage? = null,
        ) : HostSyncState
        data object Ready : HostSyncState
        data class Error(val message: String) : HostSyncState
    }

    fun init() {
        if (eventsBound) return
        eventsBound = true
        GlobalEventChannel.filter(DisconnectEvent::class).subscribeAlways(priority = EventPriority.MONITOR) {
            val hostCleanup = stopHostSession()
            retryHostRoom = null
            val presenceCleanup = clearRoomPresence()
            hostCleanup.join()
            presenceCleanup.join()
        }
        GlobalEventChannel.filter(StartGameEvent::class).subscribeAlways(priority = EventPriority.MONITOR) {
            // 开局后行内徽章失去意义；未广播该事件的端由 DisconnectEvent / relay TTL 兜底
            clearRoomPresence()
        }
    }

    private fun newClient(credentials: ModSyncCredentials? = null, currentSession: () -> Boolean = { true }): ModSyncClient {
        val prefs = appKoin.get<MultiplayerPreferences>()
        val baseUrls = prefs.modSyncApiUrls
            .split(';')
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
        return ModSyncClient(baseUrls, appKoin.get<Net>().client, credentials, currentSession)
    }

    // ---------------- 房主侧 ----------------

    /** 在游戏连接之前检查上传节点，保留同一个客户端供进房后的上传使用。 */
    suspend fun prepareHostSession() {
        stopHostSession(clearRequest = false).join()
        val session = AccountSession.sessionSnapshotOrNull()
            ?: throw ModSyncException("account_login_required", 401)
        val credentials = ModSyncCredentials(
            resolveAccountAppKey(appKoin.get<AccountPreferences>().appKey), session.token,
        )
        lateinit var client: ModSyncClient
        client = newClient(credentials) {
            AccountSession.isCurrentSession(session) && (preparedHostClient === client || hostClient === client)
        }
        preparedHostClient = client
        try {
            client.prepareHostUpload()
            currentCoroutineContext().ensureActive()
        } catch (error: Throwable) {
            if (preparedHostClient === client) preparedHostClient = null
            throw error
        }
    }

    /** 连接取消/失败时丢弃尚未绑定房间的预检，不保留账号凭据。 */
    fun discardPreparedHostSession() {
        preparedHostClient = null
    }

    /**
     * 进房提取到房间短码后调用（可能随 UI 刷新反复触发，必须幂等）。
     */
    fun startHostSession(roomCode: String) = launchHostSession(roomCode, retry = false)

    private fun launchHostSession(roomCode: String, retry: Boolean) {
        if (!hostSyncRequested) return
        val key = forAddress(roomCode).firstOrNull() ?: return
        // 失败保留给玩家显式重试，不能随房间刷新反复重启上传/弹窗。
        if (hostKey == key && !retry) return
        val session = AccountSession.sessionSnapshotOrNull()
        if (session == null) {
            hostSyncRequested = false
            setHostState(HostSyncState.Error(readI18n("modSync.loginRequired")))
            return
        }
        val credentials = ModSyncCredentials(
            resolveAccountAppKey(appKoin.get<AccountPreferences>().appKey), session.token,
        )
        lateinit var client: ModSyncClient
        client = preparedHostClient
            ?: newClient(credentials) { AccountSession.isCurrentSession(session) && hostClient === client }
        val cleanup = stopHostSession(clearRequest = false)
        hostClient = client
        val lifetime = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        hostScope = lifetime
        hostKey = key
        val secret = retryHostRoom?.takeIf { it.first == key }?.third
            ?: UUID.randomUUID().toString().replace("-", "")
        retryHostRoom = Triple(key, roomCode, secret)
        hostSecret = secret
        hostJob = lifetime.launch(Dispatchers.IO) {
            cleanup.join()
            runHostSession(key, secret, client)
        }
    }

    private suspend fun runHostSession(key: String, secret: String, client: ModSyncClient) {
        fun publishHostState(state: HostSyncState) = setHostState(state, client)
        val prepared = mutableListOf<ModPayload>()
        try {
            val manager = appKoin.get<ModManager>()
            val enabled = manager.getAllMods().filter { it.isEnabled }
            val networkMods = enabled.filter { it.isNetworkMod }
            if (networkMods.isNotEmpty()) {
                // 安全兜底：LoadingView 开房前已禁用网络缓存模组，正常不会走到这里
                logger.warn("[MODSYNC-HOST] refused to sync network cache mods: ${networkMods.map { it.name }}")
                val message = readI18n("multiplayer.networkModHostBlocked")
                withContext(Dispatchers.Main.immediate) { UI.showWarning(message, true) }
                appKoin.get<Game>().gameRoom.disconnect(message)
                return
            }
            if (enabled.isEmpty()) {
                logger.info("[MODSYNC-HOST] no enabled mods, skip sync registration")
                publishHostState(HostSyncState.Off)
                return
            }

            logger.info("[MODSYNC-HOST] preparing manifest for ${enabled.size} mod(s), key=$key")
            publishHostState(HostSyncState.Preparing(0, enabled.size, 0L, 0L))
            // Stable disk snapshots keep the manifest/upload bytes identical without retaining all mods.
            val prepareContext = currentCoroutineContext()
            enabled.forEach { mod ->
                prepared += mod.preparePayload(transferDirectory()) { prepareContext.ensureActive() }
            }
            val descriptors = prepared.map { it.descriptor }
            val totalBytes = descriptors.sumOf { it.payloadSize }

            client.register(
                RoomRegisterRequest(
                    key = key,
                    secret = secret,
                    gameVersion = gameVersion.toString(),
                    // 房主当前单位校验和：加入者重载后据此自查是否与房主一致（v2 进房后同步）
                    hostUnitsChecksum = appKoin.get<Game>().getUnitsChecksum().toLong(),
                    mods = descriptors.map { it.toSync() },
                )
            )
            // 注册成功后即轮询加入者进度（preparing 阶段也会有 waiting_host 上报）
            startPeerPolling(key, secret, client)

            val missing = client.checkFiles(key, secret, descriptors.map { it.normalizedSha256 }).toMutableSet()
            logger.info("[MODSYNC-HOST] registered; server missing ${missing.size}/${descriptors.size} blob(s)")

            var uploadedBytes = 0L
            var doneCount = 0
            prepared.forEach { payload ->
                val descriptor = payload.descriptor
                if (missing.remove(descriptor.normalizedSha256)) {
                    var currentUploadedBytes = uploadedBytes
                    var currentTransferStage: ModTransferStage? = null
                    client.uploadFileWithStages(
                        key, descriptor.normalizedSha256, secret, payload.file,
                        onProgress = { progress ->
                            currentUploadedBytes = uploadedBytes + (descriptor.payloadSize * progress).toLong()
                            publishHostState(
                                HostSyncState.Preparing(
                                    doneCount, prepared.size, currentUploadedBytes, totalBytes, currentTransferStage,
                                )
                            )
                        },
                        onStage = { stage ->
                            currentTransferStage = stage
                            publishHostState(
                                HostSyncState.Preparing(doneCount, prepared.size, currentUploadedBytes, totalBytes, stage)
                            )
                        },
                    )
                }
                uploadedBytes += descriptor.payloadSize
                doneCount++
                publishHostState(HostSyncState.Preparing(doneCount, prepared.size, uploadedBytes, totalBytes))
            }
            client.markReady(key, secret)
            logger.info("[MODSYNC-HOST] sync room ready: key=$key, total=${totalBytes}B")
            publishHostState(HostSyncState.Ready)
            startHeartbeat(key, secret, client)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            stopAfterTransferMemoryFailure("host-transfer")
        } catch (e: Exception) {
            logger.error("[MODSYNC-HOST] host session failed: ${e.stackTraceToString()}")
            if (!handleHostAuthFailure(e, client)) reportHostFailure(e, client)
        } finally {
            prepared.forEach { it.close() }
        }
    }

    private fun startHeartbeat(key: String, secret: String, client: ModSyncClient) {
        heartbeatJob?.cancel()
        heartbeatJob = hostScope?.launch(Dispatchers.IO) {
            while (true) {
                delay(HEARTBEAT_MS)
                runCatching { client.heartbeat(key, secret) }.onFailure {
                    if (it is CancellationException) throw it
                    if (handleHostAuthFailure(it, client)) return@launch
                    logger.warn("[MODSYNC-HOST] heartbeat failed: ${it.message}")
                }
            }
        }
    }

    private fun startPeerPolling(key: String, secret: String, client: ModSyncClient) {
        peerPollJob?.cancel()
        peerPollJob = hostScope?.launch(Dispatchers.IO) {
            LauncherVisibility.visible.pollWhileVisible(PEER_POLL_MS) {
                if (!withContext(Dispatchers.Main.immediate) { RoomSnapshotStore.shouldSample(appKoin.get<Game>()) }) {
                    return@pollWhileVisible
                }
                runCatching {
                    val peers = client.listPeers(key, secret).map { it.toSnapshot() }
                    withContext(Dispatchers.Main.immediate) { hostPeerSnapshots = peers }
                }.onFailure {
                    if (it is CancellationException) throw it
                    if (!handleHostAuthFailure(it, client)) {
                        logger.warn("[MODSYNC-HOST] listPeers failed: ${it.message}")
                        delay(if (it is ModSyncException && it.statusCode == 429) (it.retryAfterSeconds ?: 2) * 1000L else 2_000L)
                    }
                }
            }
        }
    }

    /** 房主清空异常/伪造的 Presence 占槽，并立即刷新本地快照。 */
    fun clearHostPeers() {
        val key = hostKey ?: return
        val secret = hostSecret ?: return
        val client = hostClient ?: return
        hostScope?.launch(Dispatchers.IO) {
            runCatching { client.clearPeers(key, secret) }
                .onSuccess {
                    withContext(Dispatchers.Main.immediate) { hostPeerSnapshots = emptyList() }
                    logger.info("[MODSYNC-HOST] cleared all peer presence for key=$key")
                }
                .onFailure { if (it is CancellationException) throw it; handleHostAuthFailure(it, client); logger.warn("[MODSYNC-HOST] clearPeers failed: ${it.message}") }
        }
    }

    /** 发布到房间列表成功后绑定 server_id 别名，让加入者可用 sid 查到同一记录。 */
    fun bindPublishedServerId(serverId: String) {
        val key = hostKey ?: return
        val secret = hostSecret ?: return
        if (serverId.isBlank()) return
        val client = hostClient ?: return
        hostScope?.launch(Dispatchers.IO) {
            runCatching { client.addAlias(key, secret, SID_PREFIX + serverId) }
                .onFailure { if (it is CancellationException) throw it; handleHostAuthFailure(it, client); logger.warn("[MODSYNC-HOST] bind server_id alias failed: ${it.message}") }
        }
    }

    @Synchronized
    fun stopHostSession(clearRequest: Boolean = true): Job {
        val key = hostKey
        val secret = hostSecret
        val client = hostClient
        val lifetime = hostScope?.coroutineContext?.get(Job)
        hostGeneration.incrementAndGet()
        hostClient = null
        preparedHostClient = null
        hostScope = null
        val previousCleanup = hostCleanupJob
        val stoppedJobs = listOfNotNull(lifetime, hostJob, heartbeatJob, peerPollJob)
        stoppedJobs.forEach { it.cancel() }
        hostJob = null
        heartbeatJob = null
        peerPollJob = null
        hostKey = null
        hostSecret = null
        if (clearRequest) hostSyncRequested = false
        return scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            previousCleanup?.join()
            stoppedJobs.forEach { it.join() }
            withContext(Dispatchers.Main.immediate) {
                hostSyncState = HostSyncState.Off
                hostPeerSnapshots = emptyList()
            }
            if (key != null && secret != null && client != null) {
                runCatching { client.unregister(key, secret) }
                    .onFailure { logger.warn("[MODSYNC-HOST] unregister failed: ${it.message}") }
            }
        }.also { hostCleanupJob = it; it.start() }
    }

    /** 只停止房主分享；加入者下载不依赖账号。 */
    fun onAccountInvalidated(): Job? = if (hostClient != null || preparedHostClient != null) stopHostSession() else null

    fun retryHostSession() {
        if (AccountSession.sessionSnapshotOrNull() == null) {
            UI.showAccountView = true
            return
        }
        val room = retryHostRoom ?: return
        hostSyncRequested = true
        launchHostSession(room.second, retry = true)
    }

    internal fun hostErrorText(error: Throwable): String = when {
        error is ModSyncException && error.statusCode == 401 -> readI18n("modSync.loginRequired")
        error is ModSyncException && error.statusCode == 403 -> readI18n("modSync.accountForbidden")
        error is ModSyncException && error.message == "authenticated_upload_unavailable" -> readI18n("modSync.authServiceUnavailable")
        error is ModSyncException && error.message == "authenticated_upload_requires_https" -> readI18n("modSync.uploadRequiresSecureService")
        error is IOException && error !is ModSyncException -> readI18n("modSync.uploadServiceUnreachable")
        else -> error.message ?: error.javaClass.simpleName
    }

    private fun reportHostFailure(error: Throwable, client: ModSyncClient) {
        val generation = hostGeneration.get()
        scope.launch(Dispatchers.Main.immediate) {
            if (hostGeneration.get() != generation || hostClient !== client) return@launch
            val message = hostErrorText(error)
            hostSyncState = HostSyncState.Error(message)
            UI.showWarning(readI18n("modSync.hostSharingFailed", I18nType.RWPP, message), false)
        }
    }

    private fun handleHostAuthFailure(error: Throwable, client: ModSyncClient): Boolean {
        if (error !is ModSyncException || error.statusCode !in setOf(401, 403)) return false
        if (hostClient !== client) return true
        val cleanup = stopHostSession()
        val generation = hostGeneration.get()
        scope.launch {
            cleanup.join()
            withContext(Dispatchers.Main.immediate) {
                if (hostGeneration.get() == generation) {
                    val message = hostErrorText(error)
                    hostSyncState = HostSyncState.Error(message)
                    UI.showWarning(readI18n("modSync.hostSharingFailed", I18nType.RWPP, message), false)
                }
            }
        }
        return true
    }

    // ---------------- 加入者侧 ----------------

    /**
     * 加入者进房前的轻量段：查同步清单；本地模组已与清单完全一致则按原版加入；
     * 否则上报 joining Presence（供房主握手放行识别），等待房主轮询窗口后放行连接。
     * 真正的等待/下载/重载在进房后由 [runPostJoinSync] 完成，期间房间内可正常聊天。
     *
     * @return true 表示可以继续加入（无需同步或已登记放行）；false 表示中止加入。
     */
    suspend fun preJoinSync(desc: RoomDescription?, address: String, loadingContext: LoadingContext): Boolean {
        val entryEpoch = syncEntryJobs.invalidate()
        syncEntryJobs.awaitCleanup()
        val keys = if (desc != null) forRoomDescription(desc) else forAddress(address)
        if (keys.isEmpty()) return true
        preJoinJob = currentCoroutineContext().job
        try {
            val (found, usedKey) = fetchFirstAvailable(newClient(), keys) ?: return true
            val response = found.manifest
            val client = found.client
            if (!response.isReady && !response.isPreparing) return true
            val descriptors = response.mods.map { it.toNetwork() }
            if (descriptors.isEmpty()) return true

            // 本地启用集合已与清单完全一致：原版握手校验和本就能通过，无需带外同步与放行
            val cache = appKoin.get<NetworkModCache>()
            val manager = appKoin.get<ModManager>()
            if (isEngineAlreadyExact(manager.getAllMods(), descriptors, cache)) {
                logger.info("[MODSYNC] local mods already exact match, plain join")
                return true
            }

            // 上报 joining Presence 并起心跳保活；房主 1s 轮询看到后才会在握手时放行。
            // 留出轮询窗口再连接；若仍在窗口内被踢，由 onKickedDuringSyncEntry 静默重试
            val reporter = PeerProgressReporter(client, usedKey, resolveDisplayName())
            val joiningRequest = SyncPeerUpsertRequest(
                displayName = reporter.displayName,
                phase = SyncPeerPhase.JOINING,
                modCount = descriptors.size,
            )
            currentCoroutineContext().ensureActive()
            val accepted = synchronized(this) {
                if (!syncEntryJobs.isCurrent(entryEpoch)) false else {
                    pendingPostJoin = PostJoinContext(reporter, client, usedKey, response, entryEpoch)
                    syncEntryActive = true
                    syncEntryRetriesLeft = SYNC_ENTRY_MAX_RETRY
                    syncEntryAddress = address
                    syncEntryRelayUuid = desc?.joinRelayUuid()
                    inRoomJoinAddress = address
                    inRoomJoinRelayUuid = syncEntryRelayUuid
                    // report/heartbeat 都在独立 scope 启动：先交给 ctx 持有，并在取消同一把锁内启动，
                    // 避免 ensureActive 抛出或取消拿到空 ctx 后留下无人清理的 joining 心跳。
                    reporter.report(joiningRequest, force = true)
                    reporter.startPhaseHeartbeat(joiningRequest)
                    true
                }
            }
            if (!accepted) {
                reporter.clear()
                return false
            }
            loadingContext.message(readI18n("modSync.phaseJoining", I18nType.RWPP))
            delay(JOIN_SETTLE_MS)
            return true
        } catch (e: CancellationException) {
            logger.info("[MODSYNC] pre-join sync cancelled by user")
            return false
        } catch (e: OutOfMemoryError) {
            stopAfterTransferMemoryFailure("pre-join-transfer")
            return false
        } catch (e: Exception) {
            logger.error("[MODSYNC] pre-join sync failed: ${e.stackTraceToString()}")
            val failure = connectionFailure(e, ConnectionFailureStage.SYNC_MANIFEST) ?: return false
            loadingContext.failure(failure)
            return false
        } finally {
            preJoinJob = null
        }
    }

    /** 进房后同步上下文：[preJoinSync] 轻量段暂存，[onJoinedRoom] 启动 [runPostJoinSync] 时消费。 */
    private class PostJoinContext(
        val reporter: PeerProgressReporter,
        val client: ModSyncClient,
        val roomKey: String,
        val manifest: RoomManifestResponse,
        val entryEpoch: Int,
    )

    /**
     * 加入者进房流程结束（失败/取消）后清理 Presence 与同步进房状态。
     * 幂等；可在 LoadingView onLoaded 与 loadContent finally 中重复调用。
     * 进房成功（ctx 已被 [onJoinedRoom] 消费）或被踢重试已排定时为空操作——
     * 后者必须保留 ctx/Presence/放行窗口，否则重试连接时房主轮询看不到 peer 会再次被踢。
     */
    @Synchronized
    fun finishJoinerPresence() {
        if (syncEntryRetryScheduled || syncEntryJobs.hasRunningRetry()) return
        val ctx = pendingPostJoin ?: return
        pendingPostJoin = null
        syncEntryActive = false
        syncEntryJobs.invalidate()
        scope.launch(Dispatchers.IO) { ctx.reporter.clear() }
    }

    /** 新的加入或开房必须等被取消的静默重试彻底清理旧连接。 */
    suspend fun awaitJoinEntryCleanup() {
        syncEntryJobs.awaitCleanup()
    }

    /**
     * 用户主动取消加入（LoadingView 关闭/取消）：取消轻量段、解除被踢重试武装并清理 Presence。
     * 与 [finishJoinerPresence] 的区别：取消语义下绝不保留重试。
     */
    @Synchronized
    fun cancelJoinEntry() {
        preJoinJob?.cancel()
        syncEntryJobs.invalidate()
        syncEntryRetriesLeft = 0
        syncEntryRetryScheduled = false
        syncEntryActive = false
        syncEntryAddress = null
        syncEntryRelayUuid = null
        inRoomJoinAddress = null
        inRoomJoinRelayUuid = null
        // 在调用线程捕获旧 ctx，不能等清理协程启动后再读全局字段。
        val ctx = pendingPostJoin
        pendingPostJoin = null
        scope.launch(Dispatchers.IO) { ctx?.reporter?.clear() }
    }

    /**
     * 加入者成功进房后调用：启动进房后同步（[runPostJoinSync]），Presence 心跳保留，
     * 供房主/房客在玩家列表行内展示同步徽章；开局或断线时由 [clearRoomPresence] 清理。
     * 无待同步上下文（无需同步的原版加入）时为空操作。
     */
    @Synchronized
    fun onJoinedRoom() {
        val ctx = pendingPostJoin
        pendingPostJoin = null
        if (ctx == null) return
        if (!syncEntryJobs.isCurrent(ctx.entryEpoch)) {
            scope.launch(Dispatchers.IO) { ctx.reporter.clear() }
            return
        }
        postJoinJob = scope.launch(Dispatchers.IO) {
            roomPresenceMutex.withLock { roomPresenceReporter = ctx.reporter }
            startPeerViewPolling(ctx.reporter, ctx.client)
            runPostJoinSync(ctx)
        }
        // 被踢静默重试窗口：进房成功后再留一段宽限期（校验和踢人在注册后 ~1s 内异步到达）
        syncEntryJobs.scheduleExpiry(syncEntryJobs.currentEpoch(), ENTRY_GRACE_MS) { syncEntryActive = false }
    }

    /** 清理进房后保留的 Presence、同步任务与 peer 视角轮询（开局/断线/失败触发；幂等）。 */
    @Synchronized
    fun clearRoomPresence(): Job {
        val previousCleanup = presenceCleanupJob
        val stoppedPoll = peerViewPollJob
        stoppedPoll?.cancel()
        peerViewPollJob = null
        // 应用阶段取消要先退房：DisconnectEvent 会走进这里，但不能掐掉原版回落。
        val keepReloadJob = cancellingReload || KeepConnectedReload.active || KeepConnectedReload.abortToVanilla
        val stoppedSync = if (keepReloadJob) null else postJoinJob
        if (!keepReloadJob) {
            stoppedSync?.cancel()
            postJoinJob = null
        }
        inRoomJoinAddress = null
        inRoomJoinRelayUuid = null
        return scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            previousCleanup?.join()
            stoppedSync?.join()
            stoppedPoll?.join()
            // onJoinedRoom 的初始化也由 postJoinJob 持有，取消后不会迟到写入 reporter。
            peerViewPollJob?.cancel()
            peerViewPollJob?.join()
            peerViewPollJob = null
            val reporter = roomPresenceMutex.withLock {
                val current = roomPresenceReporter
                roomPresenceReporter = null
                current
            }
            reporter?.clear()
            receivingEpoch.incrementAndGet()
            withContext(Dispatchers.Main.immediate) {
                peerViewSnapshots = emptyMap()
                inRoomSyncPhase = null
                resetReceivingStateOnMain()
            }
        }.also { presenceCleanupJob = it; it.start() }
    }

    /** 房客视角：进房后用自己的 peer secret 轮询本房 peers 的脱敏进度，驱动行内徽章。 */
    private fun startPeerViewPolling(reporter: PeerProgressReporter, client: ModSyncClient) {
        peerViewPollJob?.cancel()
        peerViewPollJob = scope.launch(Dispatchers.IO) {
            var delayMs = PEER_POLL_MS
            var lastError: String? = null
            var secretMismatchStreak = 0
            var stopPolling = false
            LauncherVisibility.visible.whileVisible {
                while (!stopPolling) {
                    val secret = reporter.currentPeerSecret()
                    if (secret != null) {
                        try {
                            val peers = client.listPeersAsPeer(reporter.roomKey, secret)
                            delayMs = PEER_POLL_MS
                            secretMismatchStreak = 0
                            lastError = null
                            withContext(Dispatchers.Main.immediate) {
                                peerViewSnapshots = peers.map { it.toSnapshot() }.associateBy { it.displayName }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val message = e.message.orEmpty()
                            if (message != lastError) {
                                logger.warn("[MODSYNC] listPeersAsPeer failed: $message")
                                lastError = message
                            }
                            delayMs = if (e is ModSyncException && e.statusCode == 429) {
                                (e.retryAfterSeconds ?: 2).coerceAtMost(300) * 1_000L
                            } else {
                                (delayMs * 2).coerceAtMost(8_000L)
                            }
                            secretMismatchStreak = if (message.contains("secret does not match")) secretMismatchStreak + 1 else 0
                            if (secretMismatchStreak >= 3) {
                                logger.warn("[MODSYNC] peer secret expired, stopping peer view polling")
                                stopPolling = true
                                break
                            }
                        }
                    }
                    delay(delayMs)
                }
            }
        }
    }

    /**
     * 进房后同步主流程：等房主 ready → diff → 下载缺失 → 启用 + modReload（连接保持）→
     * 校验（本地集合 + 单位校验和 vs 房主）→ synced 心跳保留。
     * 任何失败都提示并自动退房（模组不一致留在房内没有意义），清理由 DisconnectEvent 完成。
     */
    private suspend fun runPostJoinSync(ctx: PostJoinContext) {
        val reporter = ctx.reporter
        var stage = ConnectionFailureStage.SYNC_MANIFEST
        try {
            val client = ctx.client
            var response = ctx.manifest

            // 房主仍在准备：房间内等待（可正常聊天），上报 waiting_host；
            // 轮询中 404 说明房主已注销/离房，不得当作「无需同步」继续
            var polls = 0
            while (response.isPreparing) {
                setInRoomPhase(SyncPeerPhase.WAITING_HOST)
                reporter.report(
                    SyncPeerUpsertRequest(
                        displayName = reporter.displayName,
                        phase = SyncPeerPhase.WAITING_HOST,
                    ),
                    force = true,
                )
                if (polls >= PREPARING_POLL_MAX) {
                    failInRoom(ConnectionFailure(ConnectionFailureReason.PREPARING, stage))
                    return
                }
                polls++
                delay(PREPARING_POLL_MS)
                val polled = client.fetchManifest(ctx.roomKey)
                if (polled == null) {
                    failInRoom(ConnectionFailure(ConnectionFailureReason.NO_ROOM, stage))
                    return
                }
                response = polled
            }
            if (!response.isReady) {
                failInRoom(ConnectionFailure(ConnectionFailureReason.SYNC_FAILED, stage))
                return
            }

            val descriptors = response.mods.map { it.toNetwork() }
            val cache = appKoin.get<NetworkModCache>()
            val manager = appKoin.get<ModManager>()
            val allMods = manager.getAllMods()
            val localMatches = findLocalMatchKeys(allMods, descriptors, cache)
            val missing = descriptors.filter { it.cacheKey() !in localMatches }
            logger.info("[MODSYNC] in-room sync: required=${descriptors.size}, missing=${missing.size}")

            stage = ConnectionFailureStage.SYNC_DOWNLOAD
            if (missing.isNotEmpty()) {
                setInRoomPhase(SyncPeerPhase.DOWNLOADING)
                setDownloadingTitle(missing)
                val downloadingHeartbeat = SyncPeerUpsertRequest(
                    displayName = reporter.displayName,
                    phase = SyncPeerPhase.DOWNLOADING,
                    currentModName = missing.first().name,
                    currentBytes = 0L,
                    currentTotal = missing.first().payloadSize,
                    modIndex = 0,
                    modCount = missing.size,
                )
                reporter.report(downloadingHeartbeat, force = true)
                reporter.startPhaseHeartbeat(downloadingHeartbeat)
                missing.forEachIndexed { index, descriptor ->
                    lastSpeedSampleAt = 0L
                    lastSpeedSampleBytes = 0L
                    lastSpeedBps = 0L
                    reporter.report(
                        SyncPeerUpsertRequest(
                            displayName = reporter.displayName,
                            phase = SyncPeerPhase.DOWNLOADING,
                            currentModName = descriptor.name,
                            currentBytes = 0L,
                            currentTotal = descriptor.payloadSize,
                            modIndex = index,
                            modCount = missing.size,
                        ),
                        force = true,
                    )
                    val staging = File.createTempFile("mod-download-", ".tmp", transferDirectory())
                    try {
                        client.downloadFileToWithStages(
                            descriptor.normalizedSha256,
                            descriptor.payloadSize,
                            staging,
                            ctx.roomKey,
                            onProgress = { progress ->
                                updateDownloadingProgress(descriptor, progress, missing.size, index + 1)
                                val received = (descriptor.payloadSize * progress).toLong()
                                reporter.report(
                                    SyncPeerUpsertRequest(
                                        displayName = reporter.displayName,
                                        phase = SyncPeerPhase.DOWNLOADING,
                                        currentModName = descriptor.name,
                                        currentBytes = received,
                                        currentTotal = descriptor.payloadSize,
                                        modIndex = index,
                                        modCount = missing.size,
                                    ),
                                )
                            },
                            onStage = ::updateInRoomTransferStage,
                        )
                        cache.storeVerified(descriptor, staging)
                    } finally { staging.delete() }
                    logger.info("[MODSYNC] mod cached OK: ${descriptor.name}")
                }
            }

            // 启用 + 重载（保连接重载：引擎线程与网络保活保持运行，连接不断、聊天可用）
            stage = ConnectionFailureStage.SYNC_APPLY
            val applyModCount = missing.size.coerceAtLeast(descriptors.size)
            setInRoomPhase(SyncPeerPhase.APPLYING)
            hideNetworkDownloadDialog()
            val applyingRequest = SyncPeerUpsertRequest(
                displayName = reporter.displayName,
                phase = SyncPeerPhase.APPLYING,
                currentModName = "",
                modIndex = missing.size,
                modCount = applyModCount,
            )
            reporter.report(applyingRequest, force = true)
            reporter.startPhaseHeartbeat(applyingRequest)
            val applyProgressJob = scope.launch(Dispatchers.IO) {
                reportApplyUnitProgress(reporter, applyingRequest)
            }
            val applied = try {
                finalizeModSync(descriptors, cache, manager)
            } finally {
                applyProgressJob.cancel()
            }
            if (!applied) {
                if (cancellingReload) finishCancelReload()
                return
            }
            if (cancellingReload) {
                finishCancelReload()
                return
            }

            // 双校验之二：单位校验和与房主一致（房主注册清单时写入；旧 relay 无此字段则跳过）
            val expectedChecksum = response.hostUnitsChecksum
            if (expectedChecksum != null) {
                val local = appKoin.get<Game>().getUnitsChecksum().toLong()
                if (local != expectedChecksum) {
                    failInRoom(ConnectionFailure(
                        ConnectionFailureReason.CHECKSUM_MISMATCH,
                        stage,
                        details = "Unit checksum mismatch (local $local / host $expectedChecksum)",
                    ))
                    return
                }
            }

            // apply 后必须确认游戏连接仍活着；保活失败则保持 applying Presence 并重连，禁止僵尸房。
            stage = ConnectionFailureStage.SYNC_RECONNECT
            if (!ensureConnectedOrRejoin()) return

            // 同步完成：synced 心跳保留至开局/断线，玩家行内徽章显示 ✓
            val syncedRequest = SyncPeerUpsertRequest(
                displayName = reporter.displayName,
                phase = SyncPeerPhase.SYNCED,
                modIndex = descriptors.size,
                modCount = descriptors.size,
            )
            reporter.report(syncedRequest, force = true)
            reporter.startPhaseHeartbeat(syncedRequest)
            withContext(Dispatchers.Main.immediate) { inRoomSyncPhase = SyncPeerPhase.SYNCED }
            resetReceivingState()
            logger.info("[MODSYNC] in-room sync completed")
        } catch (e: CancellationException) {
            // clearRoomPresence / cancelInRoomSync 触发，清理由调用方负责
            throw e
        } catch (e: ModLoadFailure) {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                cancellingReload = false
                GameSessionController.closeFailedResourceLoad(appKoin.get<Game>())
            }
        } catch (e: OutOfMemoryError) {
            stopAfterTransferMemoryFailure("room-transfer")
        } catch (e: Exception) {
            logger.error("[MODSYNC] in-room sync failed: ${e.stackTraceToString()}")
            val failure = connectionFailure(e, stage) ?: return
            failInRoom(if (stage == ConnectionFailureStage.SYNC_RECONNECT) {
                failure.copy(reason = ConnectionFailureReason.RECONNECT_FAILED)
            } else failure)
        }
    }

    /**
     * apply 后若连接已死：保持 applying 心跳（握手放行仍认未 synced），用本轮加入地址重连。
     * 成功则打开房间视图；失败则 [failInRoom]。
     */
    private suspend fun ensureConnectedOrRejoin(): Boolean {
        val game = appKoin.get<Game>()
        // 不能在 relay TCP 刚连上（directJoinServer 返回点）就当真进房：随后 PACKET_RECONNECT_TO
        // 会再断一次。须连续稳定 [CONNECT_STABLE_MS] 才算活着。
        if (waitUntilConnecting(APPLY_CONNECT_WAIT_MS)) return true
        val address = inRoomJoinAddress
        if (address.isNullOrBlank()) {
            failInRoom(ConnectionFailure(ConnectionFailureReason.RECONNECT_FAILED, ConnectionFailureStage.SYNC_RECONNECT))
            return false
        }
        logger.warn("[MODSYNC] connection lost during apply, rejoining $address")
        withContext(Dispatchers.Main.immediate) {
            UI.showWarning(readI18n("modSync.reconnecting"), false)
        }
        val entryEpoch = syncEntryJobs.invalidate()
        syncEntryJobs.awaitCleanup()
        syncEntryActive = true
        syncEntryRetryScheduled = false
        syncEntryRetriesLeft = SYNC_ENTRY_MAX_RETRY
        syncEntryAddress = address
        syncEntryRelayUuid = inRoomJoinRelayUuid
        game.cancelJoinServer()
        val result = runCatching {
            game.directJoinServer(address, inRoomJoinRelayUuid, LoadingContext {})
        }.getOrElse { Result.failure(it) }
        if (!syncEntryJobs.isCurrent(entryEpoch)) return false
        if (result.isSuccess && waitUntilConnecting(REJOIN_CONNECT_TIMEOUT_MS)) {
            logger.info("[MODSYNC] rejoin after apply succeeded")
            withContext(Dispatchers.Main.immediate) { UI.showRoomView = true }
            JoinGameEvent(address).broadcastIn()
            syncEntryJobs.scheduleExpiry(syncEntryJobs.currentEpoch(), ENTRY_GRACE_MS) { syncEntryActive = false }
            return true
        }
        val reconnectError = result.exceptionOrNull()
        if (reconnectError != null && connectionFailure(reconnectError, ConnectionFailureStage.SYNC_RECONNECT) == null) {
            throw reconnectError
        }
        logger.warn("[MODSYNC] rejoin after apply failed: ${reconnectError?.message}")
        failInRoom(ConnectionFailure(
            ConnectionFailureReason.RECONNECT_FAILED,
            ConnectionFailureStage.SYNC_RECONNECT,
            details = reconnectError?.message.orEmpty(),
        ))
        return false
    }

    /**
     * 等到 [GameRoom.isConnecting] 连续为 true 至少 [CONNECT_STABLE_MS]，以滤掉
     * `PACKET_RECONNECT_TO` 换线时「relay 已连、真主机未注册」的假成功。
     */
    private suspend fun waitUntilConnecting(timeoutMs: Long): Boolean {
        val game = appKoin.get<Game>()
        val deadline = System.currentTimeMillis() + timeoutMs
        var stableSince = 0L
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            if (game.gameRoom.isConnecting) {
                if (stableSince == 0L) stableSince = System.currentTimeMillis()
                if (System.currentTimeMillis() - stableSince >= CONNECT_STABLE_MS) return true
            } else {
                stableSince = 0L
            }
            delay(200L)
        }
        return game.gameRoom.isConnecting
    }

    /** 进房后同步失败：提示并自动退房（模组不一致留在房内无意义）。
     *  Presence/心跳在这里直接清理（[clearRoomPresence] 最后调用，它会取消本协程所在 job，
     *  因此放在所有挂起点之后）；DisconnectEvent 的清理仍作兜底，二者幂等。 */
    private suspend fun failInRoom(failure: ConnectionFailure) {
        if (cancellingReload) {
            finishCancelReload()
            return
        }
        receivingEpoch.incrementAndGet()
        withContext(Dispatchers.Main.immediate) {
            inRoomSyncPhase = null
            resetReceivingStateOnMain()
            UI.showConnectionFailure(failure, isKicked = true)
        }
        runCatching { appKoin.get<Game>().gameRoom.disconnect(failure.localized().title) }
        clearRoomPresence()
    }

    /** 房间内取消进行中的模组同步（RoomSelfSyncBar 取消按钮）：取消任务、提示并退房。 */
    @Synchronized
    fun cancelInRoomSync() {
        if (cancellingReload) return
        if (postJoinJob?.isActive != true && !KeepConnectedReload.active) return
        syncEntryJobs.invalidate()
        syncEntryActive = false
        syncEntryRetryScheduled = false
        val applyCancel = KeepConnectedReload.active ||
            inRoomSyncPhase == SyncPeerPhase.APPLYING ||
            KeepConnectedReload.abortToVanilla
        receivingEpoch.incrementAndGet()
        if (applyCancel) {
            KeepConnectedReload.requestAbortToVanilla()
            cancellingReload = true
            scope.launch(Dispatchers.Main.immediate) {
                inRoomSyncPhase = null
                resetReceivingStateOnMain()
                // 取消同步退房是硬跳转：放弃返回栈直达多人列表
                resetNavigation(GameSessionController.multiplayerReturnPage)
                GameSessionController.onExternalSessionEnd()
            }
            scope.launch(Dispatchers.IO) {
                // 只断网，不立刻 activityResume/`i.q()`：单位表回落仍在工作线程。
                runCatching { appKoin.get<Game>().gameRoom.disconnect("mod sync cancelled") }
                if (!KeepConnectedReload.active && !KeepConnectedReload.didVanillaFallback) {
                    postJoinJob?.cancel()
                    runCatching { appKoin.get<ModManager>().modReloadKeepConnectedVanillaOnly() }
                    finishCancelReload()
                }
            }
            clearRoomPresence()
            return
        }
        // 先作废进度回调，再清 phase：否则 inRoomSyncActive 变 false 后迟到的
        // showNetworkDialog=true 会把下载卡片漏到多人列表上。
        postJoinJob?.cancel()
        scope.launch(Dispatchers.Main.immediate) {
            inRoomSyncPhase = null
            resetReceivingStateOnMain()
            UI.showWarning(readI18n("modSync.syncCancelled"), true)
        }
        scope.launch(Dispatchers.IO) {
            runCatching { appKoin.get<Game>().gameRoom.disconnect("mod sync cancelled") }
        }
        // 直接停心跳并删除 Presence：不再依赖 DisconnectEvent（连接已死等场景它不会来）
        clearRoomPresence()
    }

    private suspend fun finishCancelReload() {
        withContext(Dispatchers.Main.immediate) {
            cancellingReload = false
        }
    }

    /**
     * 平台层被踢告警回调：同步进房窗口内（握手放行依赖房主 1s 轮询看到自己，存在窗口期）
     * 被踢时静默重连重试；窗口外或重试耗尽返回 false，走正常踢人提示与清理。
     *
     * 重试成功时直接打开房间视图并走 [onJoinedRoom] 启动进房后同步——
     * 此时 LoadingView 的首次加入已失败返回，房间视图不会由正常流程打开。
     */
    @Synchronized
    fun onKickedDuringSyncEntry(kickMessage: String): Boolean {
        // 只抑制校验和踢人（握手放行窗口期）；密码/满员/封禁等其他原因立即走正常提示。
        if (!kickMessage.contains("core units are different", ignoreCase = true)) return false
        if (!syncEntryActive) return false
        if (syncEntryRetryScheduled) return true
        val address = syncEntryAddress
        if (address == null || syncEntryRetriesLeft <= 0) {
            syncEntryActive = false
            syncEntryJobs.invalidate()
            val ctx = pendingPostJoin
            pendingPostJoin = null
            scope.launch(Dispatchers.IO) { ctx?.reporter?.clear() }
            clearRoomPresence()
            return false
        }
        val entryEpoch = syncEntryJobs.currentEpoch()
        val relayUuid = syncEntryRelayUuid
        syncEntryRetryScheduled = true
        val scheduled = syncEntryJobs.scheduleRetry(entryEpoch, 1_000L) {
            try {
                val allowed = synchronized(this) {
                    if (!syncEntryJobs.isCurrent(entryEpoch) || !syncEntryActive) false else {
                        syncEntryRetryScheduled = false
                        true
                    }
                }
                if (!allowed) return@scheduleRetry
                val game = appKoin.get<Game>()
                game.cancelJoinServer()
                val result = game.directJoinServer(address, relayUuid, LoadingContext {})
                currentCoroutineContext().ensureActive()
                if (!syncEntryJobs.isCurrent(entryEpoch)) return@scheduleRetry
                if (result.isSuccess) {
                    val accepted = withContext(Dispatchers.Main.immediate) {
                        synchronized(this@ModSyncController) {
                            if (!syncEntryJobs.isCurrent(entryEpoch) || !syncEntryActive) false else {
                                UI.showRoomView = true
                                onJoinedRoom()
                                true
                            }
                        }
                    }
                    if (accepted) {
                        logger.info("[MODSYNC] sync entry retry connected")
                        JoinGameEvent(address).broadcastIn()
                        syncEntryJobs.scheduleExpiry(entryEpoch, ENTRY_GRACE_MS) { syncEntryActive = false }
                    }
                } else {
                    val error = result.exceptionOrNull()
                    if (error != null && connectionFailure(error, ConnectionFailureStage.SYNC_RECONNECT) == null) throw error
                    logger.warn("[MODSYNC] sync entry retry failed: ${error?.message}")
                    val ctx = synchronized(this) {
                        if (!syncEntryJobs.isCurrent(entryEpoch)) null else {
                            pendingPostJoin.also { pendingPostJoin = null }
                        }
                    }
                    ctx?.reporter?.clear()
                    withContext(Dispatchers.Main.immediate) {
                        if (syncEntryJobs.isCurrent(entryEpoch)) {
                            syncEntryActive = false
                            UI.showConnectionFailure(ConnectionFailure(
                                ConnectionFailureReason.RECONNECT_FAILED,
                                ConnectionFailureStage.SYNC_RECONNECT,
                                details = error?.message.orEmpty(),
                            ), isKicked = true)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failure = connectionFailure(e, ConnectionFailureStage.SYNC_RECONNECT) ?: throw e
                logger.error("[MODSYNC] sync entry retry threw: ${e.stackTraceToString()}")
                val ctx = synchronized(this) {
                    if (!syncEntryJobs.isCurrent(entryEpoch)) null else {
                        syncEntryActive = false
                        pendingPostJoin.also { pendingPostJoin = null }
                    }
                }
                ctx?.reporter?.clear()
                withContext(Dispatchers.Main.immediate) {
                    if (syncEntryJobs.isCurrent(entryEpoch)) {
                        UI.showConnectionFailure(failure.copy(reason = ConnectionFailureReason.RECONNECT_FAILED), isKicked = true)
                    }
                }
            }
        }
        if (!scheduled) {
            syncEntryRetryScheduled = false
            return false
        }
        syncEntryRetriesLeft--
        logger.warn("[MODSYNC] kicked during sync entry, retry in 1s ($syncEntryRetriesLeft left)")
        return true
    }

    /** 依次尝试候选 key；全部 404 返回 null；服务器不可达抛异常。 */
    private suspend fun fetchFirstAvailable(
        client: ModSyncClient,
        keys: List<String>,
    ): Pair<ModSyncClient.LocatedManifest, String>? {
        var lastError: Exception? = null
        for (key in keys) {
            try {
                val manifest = client.locateManifest(key)
                if (manifest != null) return manifest to key
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        lastError?.let { throw it }
        return null
    }

    /** 取消正在进行的加入前同步轻量段（LoadingView 取消按钮调用）；进房后的取消走 [cancelInRoomSync]。 */
    fun cancelPreJoin() {
        preJoinJob?.cancel()
    }

    private suspend fun finalizeModSync(
        descriptors: List<NetworkModDescriptor>,
        cache: NetworkModCache,
        manager: ModManager,
    ): Boolean {
        withContext(Dispatchers.Main.immediate) { UI.showNetworkDialog = false }
        val allMods = manager.getAllMods()
        val selectedFiles = selectModSyncFiles(allMods, descriptors, cache) { mod, error ->
            logger.warn("[MODSYNC] failed to hash local mod '${mod.name}': ${error.message}")
        }
        allMods.forEach { mod ->
            mod.isEnabled = java.io.File(mod.path).canonicalFile in selectedFiles
        }
        // 只启用内容匹配的唯一副本；完整路径避免同名旧版本/不同目录的同文件名误开。
        // 新激活缓存尚未登记进引擎，扫描后由此表启用；其它游离文件默认禁用。
        val enabledByFileName = allMods.associate { mod ->
            java.io.File(mod.path).canonicalPath to mod.isEnabled
        }.toMutableMap()
        selectedFiles.forEach { file -> enabledByFileName[file.path] = true }
        // 保连接重载：不停止引擎线程/不重建菜单场景（t.f() 会停主循环使网络保活泵停摆、
        // 连接被超时断开；t.q() 会清空玩家数组摧毁房间状态；k.bo 置位会被网络 tick 直接断连）。
        // 单位表重建后连接与房间不受影响，可继续聊天。
        logger.info("[MODSYNC] calling modReloadKeepConnected ...")
        manager.modReloadKeepConnected(enabledByFileName)
        GameStartSafety.requireCanReload()
        if (cancellingReload) {
            if (!KeepConnectedReload.didVanillaFallback) {
                manager.modReloadKeepConnectedVanillaOnly()
            }
            return false
        }
        val matched = findLocalMatchKeys(manager.getAllMods(), descriptors, cache)
        if (!descriptors.all { it.cacheKey() in matched }) {
            failInRoom(ConnectionFailure(
                ConnectionFailureReason.MISSING_MODS,
                ConnectionFailureStage.SYNC_APPLY,
                details = "Local mod set does not match manifest after reload",
            ))
            return false
        }
        logger.info("[MODSYNC] SUCCESS: mods synced")
        return true
    }

    /**
     * 引擎当前已启用的模组集合是否与房主清单完全一致（名称集合相同，且每个启用模组内容哈希匹配）。
     * 仅用于跳过多余的 [finalizeModSync]/modReload；有多余启用、缺启用或内容不一致时返回 false。
     */
    private fun isEngineAlreadyExact(
        mods: List<Mod>,
        descriptors: List<NetworkModDescriptor>,
        cache: NetworkModCache,
    ): Boolean {
        if (descriptors.isEmpty()) return true
        val requiredByName = descriptors.associateBy { it.name }
        val enabled = mods.filter { it.isEnabled }
        if (enabled.size != descriptors.size) return false
        if (enabled.map { it.name }.toSet() != requiredByName.keys) return false
        return enabled.all { mod ->
            val expected = requiredByName[mod.name] ?: return@all false
            if (mod.isNetworkMod) {
                cache.descriptorForManagedPath(mod.path)?.cacheKey() == expected.cacheKey()
            } else {
                runCatching {
                    mod.payloadDescriptor() == expected
                }.getOrElse {
                    logger.warn("[MODSYNC] failed to hash enabled mod '${mod.name}': ${it.message}")
                    false
                }
            }
        }
    }

    /**
     * 返回本地已满足的 descriptor cacheKey 集合：验证过的网络缓存、哈希一致的本地网络模组、
     * 或哈希一致的本地模组。身份永远是 name + payloadSize + sha256；同名不同内容不算命中。
     */
    private fun findLocalMatchKeys(
        mods: List<Mod>,
        descriptors: List<NetworkModDescriptor>,
        cache: NetworkModCache,
    ): Set<String> {
        val targetKeys = descriptors.map { it.cacheKey() }.toSet()
        val matches = mutableSetOf<String>()
        descriptors.forEach { descriptor ->
            if (cache.find(descriptor) != null) matches.add(descriptor.cacheKey())
        }
        val namesToHashes = descriptors.associateBy { it.name }
        mods.forEach { mod ->
            if (mod.isNetworkMod) {
                val descriptor = cache.descriptorForManagedPath(mod.path)
                if (descriptor != null && descriptor.cacheKey() in targetKeys) matches.add(descriptor.cacheKey())
            } else {
                val expected = namesToHashes[mod.name] ?: return@forEach
                runCatching {
                    val descriptor = mod.payloadDescriptor()
                    if (descriptor.cacheKey() in targetKeys && descriptor == expected) matches.add(descriptor.cacheKey())
                }.onFailure { logger.warn("[MODSYNC] failed to hash local mod '${mod.name}': ${it.message}") }
            }
        }
        return matches
    }

    private val transferRoot by lazy {
        File(appKoin.get<AppContext>().internalStoragePath(".rwpp/mod-transfer")).apply {
            check(isDirectory || mkdirs()) { "Cannot create mod transfer directory" }
            // Once per process, before any transfer starts. Remove only our interrupted staging files.
            listFiles().orEmpty().filter {
                it.isFile && it.name.endsWith(".tmp") &&
                    (it.name.startsWith("mod-upload-") || it.name.startsWith("mod-download-"))
            }.forEach { it.delete() }
        }
    }

    private fun transferDirectory(): File = transferRoot

    private suspend fun stopAfterTransferMemoryFailure(stage: String) {
        io.github.rwpp.game.mod.ModLoadSafety.recordMemoryFailure(stage)
        withContext(NonCancellable + Dispatchers.Main.immediate) {
            cancellingReload = false
            GameSessionController.closeFailedResourceLoad(appKoin.get<Game>())
        }
    }

    private fun resolveDisplayName(): String {
        val raw = runCatching {
            appKoin.get<ConfigIO>().getGameConfig<String?>("lastNetworkPlayerName")
        }.getOrNull().orEmpty().trim()
        val name = raw.ifBlank { "Player" }
        return if (name.length <= 64) name else name.take(64)
    }

    // ---------------- UI 状态 ----------------

    /** 加入者进房后同步的当前阶段（驱动房间页 RoomSelfSyncBar；null 表示无进行中同步）。 */
    var inRoomSyncPhase by mutableStateOf<String?>(null)
        private set

    var inRoomTransferStage by mutableStateOf<ModTransferStage?>(null)
        private set

    /** 应用阶段取消：已退房，正在回落到原版单位（驱动「正在取消」进度框）。 */
    var cancellingReload by mutableStateOf(false)
        private set

    /** 下载 UI 世代：取消/失败时自增，迟到的进度回调对不上则丢弃。 */
    private val receivingEpoch = AtomicInteger(0)
    @Volatile private var lastUiProgressAt = 0L
    @Volatile private var lastSpeedSampleAt = 0L
    @Volatile private var lastSpeedSampleBytes = 0L
    @Volatile private var lastSpeedBps = 0L

    private suspend fun setInRoomPhase(phase: String) {
        withContext(Dispatchers.Main.immediate) { inRoomSyncPhase = phase }
    }

    private fun updateInRoomTransferStage(stage: ModTransferStage) {
        scope.launch(Dispatchers.Main.immediate) {
            if (inRoomSyncPhase == SyncPeerPhase.DOWNLOADING) inRoomTransferStage = stage
        }
    }

    private fun setHostState(state: HostSyncState, client: ModSyncClient? = null) {
        val generation = hostGeneration.get()
        scope.launch(Dispatchers.Main.immediate) {
            if (hostGeneration.get() == generation && (client == null || hostClient === client)) hostSyncState = state
        }
    }

    private suspend fun setDownloadingTitle(missing: List<NetworkModDescriptor>) {
        receivingEpoch.incrementAndGet()
        withContext(Dispatchers.Main.immediate) { inRoomTransferStage = null }
        lastUiProgressAt = 0L
        lastSpeedSampleAt = 0L
        lastSpeedSampleBytes = 0L
        lastSpeedBps = 0L
        val totalSize = missing.sumOf { it.payloadSize }
        withContext(Dispatchers.Main.immediate) {
            UI.receivingNetworkDialogTitle = readI18n(
                "mod.downloadingTitleStart",
                I18nType.RWPP,
                missing.first().name,
                SizeUtils.byteToMB(totalSize).toString(),
                missing.size.toString(),
            )
            UI.receivingModName = missing.first().name
            UI.receivingModProgress = 0f
            UI.receivingModReceivedBytes = 0L
            UI.receivingModTotalBytes = 0L
            UI.receivingModTotalCount = missing.size
            UI.receivingModDoneCount = 0
            UI.receivingModSpeedBps = 0L
            // 进房后进度只走 RoomSelfSyncBar，禁止打开全局下载卡片。
            UI.showNetworkDialog = false
        }
    }

    private fun updateDownloadingProgress(
        descriptor: NetworkModDescriptor,
        progress: Float,
        totalCount: Int,
        doneCount: Int,
    ) {
        val epoch = receivingEpoch.get()
        val now = System.currentTimeMillis()
        if (progress < 1f && now - lastUiProgressAt < 200L) return
        lastUiProgressAt = now
        val received = (descriptor.payloadSize * progress).toLong()
        val speedBps = sampleDownloadSpeed(received, now)
        scope.launch(Dispatchers.Main.immediate) {
            if (epoch != receivingEpoch.get()) return@launch
            if (inRoomSyncPhase != SyncPeerPhase.DOWNLOADING) return@launch
            UI.receivingNetworkDialogTitle = readI18n(
                "mod.downloadingTitleProgress",
                I18nType.RWPP,
                descriptor.name,
                SizeUtils.byteToMB(received).toString(),
                SizeUtils.byteToMB(descriptor.payloadSize).toString(),
                doneCount.toString(),
                totalCount.toString(),
            )
            UI.receivingModName = descriptor.name
            UI.receivingModProgress = progress.coerceIn(0f, 1f)
            UI.receivingModReceivedBytes = received
            UI.receivingModTotalBytes = descriptor.payloadSize
            UI.receivingModTotalCount = totalCount
            UI.receivingModDoneCount = doneCount
            UI.receivingModSpeedBps = speedBps
        }
    }

    private fun sampleDownloadSpeed(received: Long, now: Long): Long {
        if (lastSpeedSampleAt == 0L) {
            lastSpeedSampleAt = now
            lastSpeedSampleBytes = received
            return 0L
        }
        val dt = now - lastSpeedSampleAt
        if (dt < 200L) return lastSpeedBps
        val delta = received - lastSpeedSampleBytes
        lastSpeedSampleAt = now
        lastSpeedSampleBytes = received
        lastSpeedBps = if (delta <= 0L) 0L else (delta * 1000L) / dt
        return lastSpeedBps
    }

    private suspend fun hideNetworkDownloadDialog() {
        withContext(Dispatchers.Main.immediate) { UI.showNetworkDialog = false }
    }

    private fun resetReceivingStateOnMain() {
        inRoomTransferStage = null
        UI.showNetworkDialog = false
        UI.receivingNetworkDialogTitle = ""
        UI.receivingModName = ""
        UI.receivingModProgress = 0f
        UI.receivingModReceivedBytes = 0L
        UI.receivingModTotalBytes = 0L
        UI.receivingModTotalCount = 0
        UI.receivingModDoneCount = 0
        UI.receivingModSpeedBps = 0L
    }

    private suspend fun resetReceivingState() {
        withContext(Dispatchers.Main.immediate) { resetReceivingStateOnMain() }
    }

    /**
     * 应用阶段把引擎 `Loading units - N (name)` 写进 Presence：
     * [SyncPeerUpsertRequest.currentBytes] = 已加载单位数，[currentModName] = 当前单位名。
     * 与重载弹窗同一数据源，房主待同步条才能显示计数。
     */
    private suspend fun reportApplyUnitProgress(
        reporter: PeerProgressReporter,
        base: SyncPeerUpsertRequest,
    ) {
        var lastCount = -1
        var lastName = ""
        while (currentCoroutineContext().isActive) {
            val parsed = withContext(Dispatchers.Main.immediate) {
                parseEngineLoadProgress(loadingMessage)
            }
            if (parsed != null && (parsed.count != lastCount || parsed.detail.orEmpty() != lastName)) {
                lastCount = parsed.count
                lastName = parsed.detail.orEmpty()
                reporter.report(
                    base.copy(
                        currentModName = lastName,
                        currentBytes = parsed.count.toLong(),
                        currentTotal = 0L,
                    ),
                )
            }
            delay(APPLY_UNIT_PROGRESS_MS)
        }
    }

    /**
     * 加入者向同步服上报 Presence；[force]=false 时按 [PEER_REPORT_MIN_INTERVAL_MS] 节流。
     * [report] 可在任意线程调用（下载进度回调非 suspend）；失败仅记日志。
     * applying / joining / downloading 阶段通过 [startPhaseHeartbeat] 周期刷新，避免超过 relaymod PeerTTL。
     */
    internal class PeerProgressReporter(
        private val client: ModSyncClient,
        /** 房间 key（peer 视角轮询 listPeersAsPeer 用）。 */
        val roomKey: String,
        val displayName: String,
    ) {
        private val peerId: String = "p" + UUID.randomUUID().toString().replace("-", "")
        private val peerSecret = AtomicReference<String?>(null)
        private val upsertMutex = Mutex()
        private val cleared = AtomicBoolean(false)
        private val lastReportAt = AtomicLong(0L)
        private val heartbeatRequest = AtomicReference<SyncPeerUpsertRequest?>(null)
        private var heartbeatJob: Job? = null
        private val lastErrorKey = AtomicReference<String?>(null)
        private val failCount = AtomicInteger(0)
        private val nextRetryAt = AtomicLong(0L)

        /** 当前持有的一次性 peer secret；首次 PUT 返回前为 null。 */
        fun currentPeerSecret(): String? = peerSecret.get()

        fun report(request: SyncPeerUpsertRequest, force: Boolean = false) {
            if (cleared.get()) return
            heartbeatRequest.set(request)
            val now = System.currentTimeMillis()
            if (now < nextRetryAt.get()) return
            if (!force && now - lastReportAt.get() < PEER_REPORT_MIN_INTERVAL_MS) return
            lastReportAt.set(now)
            scope.launch(Dispatchers.IO) {
                runCatching {
                    upsertMutex.withLock {
                        // 排队的上报在 clear 接管后不得再 PUT，避免 DELETE 后复活旧 Presence。
                        if (cleared.get()) return@withLock
                        val issued = client.upsertPeer(roomKey, peerId, request, peerSecret.get())
                        if (!issued.isNullOrBlank()) peerSecret.set(issued)
                    }
                }.onSuccess {
                    failCount.set(0)
                    lastErrorKey.set(null)
                    nextRetryAt.set(0L)
                }.onFailure { error ->
                    val msg = error.message.orEmpty()
                    if (lastErrorKey.getAndSet(msg) != msg) {
                        logger.warn("[MODSYNC] upsertPeer failed: $msg")
                    }
                    if (request.phase == SyncPeerPhase.SYNCED &&
                        (msg.contains("invalid peer progress") ||
                            (error as? ModSyncException)?.statusCode == 400)
                    ) {
                        logger.error(
                            "[MODSYNC] relaymod rejected phase=synced; falling back to applying heartbeat " +
                                "(deploy relaymod with synced support)"
                        )
                        val fallback = request.copy(phase = SyncPeerPhase.APPLYING)
                        heartbeatRequest.set(fallback)
                        failCount.set(0)
                        nextRetryAt.set(0L)
                        report(fallback, force = true)
                        return@onFailure
                    }
                    val n = failCount.incrementAndGet().coerceAtMost(3)
                    val backoff = (2_000L shl (n - 1)).coerceAtMost(8_000L)
                    nextRetryAt.set(System.currentTimeMillis() + backoff)
                }
            }
        }

        /** 启动/切换 phase 心跳：每 [PEER_PHASE_HEARTBEAT_MS] force upsert 一次。 */
        fun startPhaseHeartbeat(request: SyncPeerUpsertRequest) {
            if (cleared.get()) return
            heartbeatRequest.set(request)
            heartbeatJob?.cancel()
            heartbeatJob = scope.launch(Dispatchers.IO) {
                while (isActive && !cleared.get()) {
                    delay(PEER_PHASE_HEARTBEAT_MS)
                    val current = heartbeatRequest.get() ?: continue
                    report(current, force = true)
                }
            }
        }

        fun stopHeartbeat() {
            heartbeatJob?.cancel()
            heartbeatJob = null
        }

        /** 停止心跳并 DELETE peer；使用 NonCancellable，保证取消路径也能清掉 Presence。 */
        suspend fun clear() {
            cleared.set(true)
            stopHeartbeat()
            withContext(NonCancellable) {
                upsertMutex.withLock {
                    // 等已开始的 PUT 返回并写入 peerSecret，再 DELETE；后续排队 PUT 由 cleared 阻断。
                    runCatching { client.deletePeer(roomKey, peerId, peerSecret = peerSecret.get()) }
                        .onFailure { logger.warn("[MODSYNC] deletePeer failed: ${it.message}") }
                }
            }
        }
    }
}
