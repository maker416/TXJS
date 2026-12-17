/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.account

import androidx.compose.runtime.mutableStateMapOf
import io.github.rwpp.appKoin
import io.github.rwpp.core.ListDetectorPlayers
import io.github.rwpp.config.AccountPreferences
import io.github.rwpp.config.ConfigIO
import io.github.rwpp.config.DEFAULT_MOD_SYNC_API_URLS
import io.github.rwpp.config.MultiplayerPreferences
import io.github.rwpp.config.resolveOpenPlatformUrl
import io.github.rwpp.net.appearance.AppearanceClient
import io.github.rwpp.net.appearance.ShopRoomOutfit
import io.github.rwpp.theme.OfficialShopArt
import kotlinx.coroutines.withContext
import io.github.rwpp.config.resolveAccountAppKey
import io.github.rwpp.event.EventPriority
import io.github.rwpp.event.GlobalEventChannel
import io.github.rwpp.event.events.DisconnectEvent
import io.github.rwpp.game.GameRoom
import io.github.rwpp.game.ConnectingPlayer
import io.github.rwpp.game.Player
import io.github.rwpp.logger
import io.github.rwpp.net.Net
import io.github.rwpp.net.RoomDescription
import io.github.rwpp.net.account.PublicUser
import io.github.rwpp.net.roomid.RoomIdEntry
import io.github.rwpp.net.roomid.RoomIdFeatureUnavailableException
import io.github.rwpp.net.roomid.RoomIdUnauthorizedException
import io.github.rwpp.net.roomid.RoomIdentityClient
import io.github.rwpp.net.roomid.identityKeysForAddress
import io.github.rwpp.net.roomid.identityKeysForRoomDescription
import io.github.rwpp.net.roomid.nativeRoomIdentityKey
import io.github.rwpp.net.roomid.prioritizeIdentityKeys
import io.github.rwpp.net.sync.SID_PREFIX
import io.github.rwpp.net.sync.forAddress
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger

/** 房间内成员名片解析结果（点击成员 → 个人名片的数据源）。 */
sealed interface RoomIdentityResult {
    /** 点的是自己。 */
    data object Self : RoomIdentityResult

    /** 本机未登录账号。 */
    data object NotLoggedIn : RoomIdentityResult

    /** 目标是 AI 玩家（无账号概念，只展示游戏区）。 */
    data object AiPlayer : RoomIdentityResult

    /** relaymod 未提供可用的公开名片或兼容身份公示功能。 */
    data object FeatureUnavailable : RoomIdentityResult

    /** 命中唯一账号（[online] 查询失败时按离线）。 */
    data class Found(val user: PublicUser, val online: Boolean) : RoomIdentityResult

    /** 无匹配：对方未登录账号或未使用支持公示的客户端。 */
    data object NotFound : RoomIdentityResult

    /** 同名候选多于一个，身份不可信，需用户自行甄别。 */
    data class Ambiguous(val users: List<PublicUser>) : RoomIdentityResult

    /** 查询失败（网络错误等），可重试。 */
    data class Error(val message: String) : RoomIdentityResult
}

/**
 * 房间身份公示控制器：「等待房间内点击成员 → 个人名片 → 加好友」的带外机制。
 *
 * - 登录客户端在房内时每 25s 向 relaymod `/api/v1/roomid/publish` 公示
 *   `{room_keys, player_name}`（头带 `X-App-Key` + `Authorization: Bearer`，服务端转发 UAS 核验）；
 * - 点击成员时按 `room_key + player_name` 调 `lookup`，命中得账号三元组，
 *   再调 UAS 公开接口（lookup / presence）补齐名片数据；加好友走 [FriendsSession.sendRequest]。
 * - 与模组同步共用 `MultiplayerPreferences.modSyncApiUrls` 多镜像配置；
 *   没有支持名片的节点时，本次运行停用公示；公开查询不发送账号凭据。
 * - 游戏联机协议零改动；账号隐私沿用 [AccountSession] 的设置。
 */
object RoomIdentityController {
    /** 公示周期（服务端 TTL 90s，25s 心跳留有充足余量）。 */
    private const val PUBLISH_INTERVAL_MS = 25_000L
    private const val PLAYER_PROFILE_TTL_MS = 30_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 当前公示的候选 key（已按 sid > code > addr 优先级截断至 8 个）。 */
    @Volatile
    private var roomKeys: List<String> = emptyList()
    private var relayRoom = false

    /** 公示用的玩家名（进房时快照，`lastNetworkPlayerName`）。 */
    @Volatile
    private var playerName: String = ""

    /** 会话内降级标记：无可用的名片节点时置位，本次运行不再尝试公示。 */
    @Volatile
    var featureUnavailable: Boolean = false
        private set

    private val publishMutex = Mutex()

    private data class PublishedIdentity(
        val session: AccountSessionSnapshot,
        val client: RoomIdentityClient,
        val appKey: String,
    )
    private var publishedIdentity: PublishedIdentity? = null

    @Volatile
    internal var clientOverride: RoomIdentityClient? = null

    private var publishJob: Job? = null
    private var stopJob: Job? = null
    private var eventsBound = false
    private val cardEpoch = AtomicLong()
    private val prefetchMutex = Mutex()
    private val playerAccountsLock = Any()

    private data class PlayerAccountBinding(
        val player: Player,
        val connectionId: String,
        val room: GameRoom,
        val roomEpoch: Long,
        val session: AccountSessionSnapshot,
        val accountId: Long,
        val username: String,
        val refreshedAt: Long,
    )

    private data class PublicOutfit(
        val platform: String, val room: GameRoom, val player: Player, val connection: String,
        val slot: Int, val ref: String, val outfit: ShopRoomOutfit,
    )
    private val outfits = mutableStateMapOf<String, PublicOutfit>()
    internal var readOutfits: (String, Map<String, String>) -> Map<String, ShopRoomOutfit> = { platform, refs ->
        AppearanceClient(platform, appKoin.get<Net>().client).publicOutfits(refs)
    }

    internal fun outfitFor(player: Player, room: GameRoom, now: Long): Map<String, String>? =
        outfits[player.name.trim()]?.takeIf {
            it.platform == resolveOpenPlatformUrl() && it.room === room && it.player === player && it.connection == player.connectHexId &&
                it.slot == player.spawnPoint && it.outfit.expiresAt > now
        }?.outfit?.equipped

    private val playerAccountBindings = mutableMapOf<String, PlayerAccountBinding>()
    private val playerAvatarVersions = mutableStateMapOf<String, Int>()
    private val avatarVersion = AtomicInteger()

    /** 唯一公开名片与 UAS 账号 id 匹配的资料（不代表游戏成员核验），key 为 trim 后的玩家名。 */
    val playerAccounts = mutableStateMapOf<String, PublicUser>()

    /** 单调时钟；公开资料（含 hasAvatar）最多复用 30s，名片查询仍每轮执行。 */
    internal var playerAccountClock: () -> Long = { System.nanoTime() / 1_000_000 }

    /**
     * 房内真人玩家的名片可用性（行尾「查看名片」按钮状态数据源），key 为 trim 后的玩家名：
     * true=已公示可获取（按钮点亮）；false=确认获取不到（对方未登录账号或非极速版客户端）；
     * 无记录=未知（尚未查询或查询失败）。按钮只在 true 时点亮，其余状态点击仅提示原因。
     */
    val cardAvailability = mutableStateMapOf<String, Boolean>()

    /**
     * 组合侧只读缓存及玩家引用/连接标识，不重新扫描引擎列表。
     * 调用方还须用其房间快照排除同名成员；本机头像直接使用 [AccountSession.user]。
     */
    fun playerAccountFor(player: Player, room: GameRoom): PublicUser? {
        val session = AccountSession.sessionSnapshotOrNull() ?: return null
        val name = player.name.trim()
        val connectionId = player.connectHexId
        return synchronized(playerAccountsLock) {
            // Observe the empty cache as well, so a composed slot updates after prefetch completes.
            val user = playerAccounts[name] ?: return@synchronized null
            val binding = playerAccountBindings[name] ?: return@synchronized null
            user.takeIf {
                !featureUnavailable && binding.roomEpoch == cardEpoch.get() && binding.session == session &&
                    binding.room === room && binding.player === player && binding.connectionId == connectionId &&
                    user.id == binding.accountId && user.username == binding.username
            }
        }
    }

    /** 仅公开资料实际刷新成功时抬高版本，避免远端覆盖上传的头像被 Coil 的同 id 缓存永久复用。 */
    fun playerAvatarVersionFor(player: Player, room: GameRoom): Int {
        if (playerAccountFor(player, room) == null) return 0
        return synchronized(playerAccountsLock) { playerAvatarVersions[player.name.trim()] ?: 0 }
    }

    /** 登出/切号即作废迟到的公示查询，清除旧账号能读取到的房内资料。 */
    internal fun onAccountInvalidated() {
        cardEpoch.incrementAndGet()
        clearPlayerAccounts()
        cardAvailability.clear()
    }

    private fun clearPlayerAccounts() = synchronized(playerAccountsLock) {
        outfits.clear()
        playerAccounts.clear()
        playerAccountBindings.clear()
        playerAvatarVersions.clear()
    }

    private fun removePlayerAccount(name: String) = synchronized(playerAccountsLock) {
        playerAccounts.remove(name)
        playerAccountBindings.remove(name)
        playerAvatarVersions.remove(name)
    }

    /** 订阅断线事件：离房即停止公示并撤销记录（与 [io.github.rwpp.core.ModSyncController.init] 同款 MONITOR 订阅）。 */
    fun init() {
        if (eventsBound) return
        eventsBound = true
        GlobalEventChannel.filter(DisconnectEvent::class).subscribeAlways(Dispatchers.Main.immediate, priority = EventPriority.MONITOR) {
            stopPublishing()?.join()
        }
    }

    /**
     * 进房成功时调用（LoadingView 成功块）：暂存候选 key 与玩家名快照。
     * [address] 为本次加入地址（短码 → `code:`，直连 IP/域名 → `addr:`），
     * [desc] 非空时补充列表房间的 `sid:`/`code:` key。房主的 quickHost 指令串产不出 key，
     * 其 key 靠进房后 [addRoomCodeKey] 从 roomDetails 短码补充。
     */
    fun onJoiningRoom(address: String, desc: RoomDescription?, quickHost: Boolean = false) {
        cardEpoch.incrementAndGet()
        playerName = resolveDisplayName()
        val keys = buildList {
            desc?.let { addAll(identityKeysForRoomDescription(it)) }
            addAll(identityKeysForAddress(address))
        }
        roomKeys = prioritizeIdentityKeys(keys)
        relayRoom = quickHost || keys.any { it.startsWith("code:") }
        // 新房清空上一房间的可用性标记，避免旧房同名玩家的缓存误导按钮状态
        cardAvailability.clear()
        clearPlayerAccounts()
        logger.info("[ROOMID] 进房候选 key：$roomKeys（玩家名 $playerName）")
    }

    /** 补充短码 key（房间短码就绪时调用）并立即重发一次 publish。 */
    fun addRoomCodeKey(code: String) {
        val codes = forAddress(code)
        if (codes.isNotEmpty()) {
            relayRoom = true
            addKeys(codes)
        }
    }

    /** Called after room details on the UI thread, including native hosts without a join-address callback. */
    fun bindNativeRoom(room: GameRoom) {
        if (room.isSinglePlayerGame || room.localPlayer === ConnectingPlayer) return
        val name = room.localPlayer.name.trim()
        if (name.isNotEmpty()) playerName = name.take(64)
        if (relayRoom) return
        val key = nativeRoomIdentityKey(room.networkRoomServerId, room.randomSeed) ?: return
        // The engine id covers LAN, NAT and different DNS spellings. Query this room exclusively.
        if (roomKeys == listOf(key)) return
        cardEpoch.incrementAndGet()
        cardAvailability.clear()
        clearPlayerAccounts()
        updateKeys(listOf(key))
    }

    /** 补充 server_id 别名 key（发布到列表成功后调用）并立即重发一次 publish。 */
    fun addServerIdKey(serverId: String) {
        val s = serverId.trim()
        if (s.isEmpty()) return
        addKeys(listOf("$SID_PREFIX$s"))
    }

    private fun addKeys(newKeys: List<String>) {
        val previous = if (relayRoom) roomKeys.filterNot { it.startsWith("game:") } else roomKeys
        updateKeys(prioritizeIdentityKeys(previous + newKeys))
    }

    private fun updateKeys(value: List<String>) {
        if (roomKeys == value) return
        roomKeys = value
        // 让新 key 尽快生效；未在发布中（未登录/单人房）则跳过，由 startPublishing 后的首个周期兜底
        val publishing = publishJob
        if (publishing?.isActive == true) {
            scope.launch(publishing) { runCatching { publishOnce() } }
        }
    }

    /**
     * 幂等启动 25s 周期公示循环。单人/沙盒房调用方须先过滤（`GameRoom.isSinglePlayerGame`）。
     * 每个周期前置检查：已登录、[AccountSession.networkEnabled]、未开启「对陌生人隐身」、
     * key 集合非空、未标记 [featureUnavailable]；公示失败仅记日志，
     * 401 或发布能力不可用时记 warn 并停循环；公开查询独立探测能力。
     */
    fun startPublishing() {
        if (publishJob?.isActive == true) return
        val pendingStop = stopJob
        publishJob = scope.launch {
            pendingStop?.join()
            logger.info("[ROOMID] 房间身份公示已启动（间隔 ${PUBLISH_INTERVAL_MS}ms）")
            while (isActive) {
                if (!publishOnce()) break
                delay(PUBLISH_INTERVAL_MS)
            }
        }
    }

    /** 停止公示循环，并尽力向服务端撤销公示记录。 */
    @Synchronized
    fun stopPublishing(): Job? {
        cardEpoch.incrementAndGet()
        val stoppedPublish = publishJob
        stoppedPublish?.cancel()
        publishJob = null
        playerName = ""
        relayRoom = false
        cardAvailability.clear()
        clearPlayerAccounts()
        val keys = roomKeys
        roomKeys = emptyList()
        if (keys.isEmpty() && stoppedPublish == null) return stopJob
        val previousStop = stopJob
        return scope.launch(start = CoroutineStart.LAZY) {
            previousStop?.join()
            stoppedPublish?.join()
            runCatching {
                publishMutex.withLock { revokePublishedIdentity() }
            }.onFailure {
                logger.debug("[ROOMID] 撤销公示失败：${it.message}")
            }
        }.also { stopJob = it; it.start() }
    }

    /**
     * 解析房间内某个玩家的账号身份（名片弹窗数据源）。
     * 查询期间抛 [CancellationException] 时向上传播（弹窗关闭即取消）。
     */
    suspend fun resolvePlayer(player: Player, room: GameRoom): RoomIdentityResult {
        if (player == room.localPlayer) return RoomIdentityResult.Self
        if (player.isAI) return RoomIdentityResult.AiPlayer
        if (!AccountSession.loggedIn || !AccountSession.networkEnabled) return RoomIdentityResult.NotLoggedIn
        if (featureUnavailable) return RoomIdentityResult.FeatureUnavailable
        val keys = roomKeys
        // 本端没有任何 key 意味着自己不可能公示成功，对方亦然（同一房间同一推导逻辑），直接按未命中处理
        if (keys.isEmpty()) return RoomIdentityResult.NotFound
        return try {
            val entries = newClient().lookup(keys, player.name.trim(), resolveAppKey(), AccountSession.requireToken())
            when (entries.size) {
                0 -> RoomIdentityResult.NotFound
                1 -> enrich(entries[0])?.let { (user, online) -> RoomIdentityResult.Found(user, online) }
                    ?: RoomIdentityResult.NotFound
                else -> {
                    val users = entries.mapNotNull { lookupUser(it.username) }
                    if (users.isEmpty()) RoomIdentityResult.NotFound else RoomIdentityResult.Ambiguous(users)
                }
            }
        } catch (e: RoomIdFeatureUnavailableException) {
            featureUnavailable = true
            clearPlayerAccounts()
            RoomIdentityResult.FeatureUnavailable
        } catch (e: RoomIdUnauthorizedException) {
            RoomIdentityResult.Error(e.message ?: "unauthorized")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RoomIdentityResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 预取房内真人玩家（除自己外）的名片可用性，写入 [cardAvailability]，驱动行尾「查看名片」按钮置灰。
     * 由房间视图的周期循环调用；单个玩家查询失败保持未知（下轮再试），不做整批失败处理。
     * 自己永远可打开名片（[resolvePlayer] 返回 Self），不参与预取。
     */
    suspend fun prefetchPlayerCards(room: GameRoom) = prefetchMutex.withLock {
        val epoch = cardEpoch.get()
        val self = room.localPlayer
        val members = room.getPlayers().groupBy { it.name.trim() }
        fun isCardPlayer(player: Player): Boolean =
            !player.isAI && player != self && !ListDetectorPlayers.isDetector(player.name)
        // 名片沿用按名字查询的既有行为；多候选仍可打开歧义说明，头像另行要求唯一归属。
        val names = members.filter { (name, candidates) -> name.isNotEmpty() && candidates.any(::isCardPlayer) }.keys
        // 公示按玩家名查询，任何本地同名冲突（含自己/AI）都不能唯一归属一个连接。
        val players = members.filter { (name, candidates) -> name.isNotEmpty() && candidates.size == 1 }
            .mapValues { it.value.single() }
            .filterValues { !it.isAI && it !== self && it !== ConnectingPlayer && !ListDetectorPlayers.isDetector(it.name) }
        // 清理已离房玩家的标记
        cardAvailability.keys.filter { it !in names }.forEach { cardAvailability.remove(it) }
        val session = AccountSession.sessionSnapshotOrNull()
        synchronized(playerAccountsLock) {
            playerAccountBindings.keys.toList().forEach { name ->
                val binding = playerAccountBindings.getValue(name)
                val player = players[name]
                if (player == null || binding.roomEpoch != epoch || binding.room !== room || binding.session != session ||
                    binding.player !== player || binding.connectionId != player.connectHexId
                ) {
                    playerAccountBindings.remove(name)
                    playerAccounts.remove(name)
                    playerAvatarVersions.remove(name)
                }
            }
        }
        // 未登录 / 功能降级时不做判定：按钮保持可点，由名片弹窗解释全局状态（去登录 / 服务端未升级）
        if (!AccountSession.networkEnabled || featureUnavailable) {
            clearPlayerAccounts()
            cardAvailability.clear()
            return@withLock
        }
        val keys = roomKeys
        if (keys.isEmpty()) {
            // 同 resolvePlayer 口径：本端无 key 即双方都不可能查到，全部按获取不到处理
            names.forEach { cardAvailability[it] = false }
            clearPlayerAccounts()
            return@withLock
        }
        val client = newClient()
        val appKey = if (session != null) resolveAppKey() else ""
        val token = session?.token.orEmpty()
        val platform = resolveOpenPlatformUrl()
        val requested = mutableMapOf<String, PublicOutfit>()
        val memberSlots = players.mapValues { it.value.spawnPoint }
        val memberConnections = players.mapValues { it.value.connectHexId }
        outfits.keys.toList().filter { name -> outfits[name]?.let {
            it.platform != platform || it.room !== room || it.player !== players[name] || it.slot != memberSlots[name] ||
                it.connection != memberConnections[name]
        } != false }.forEach(outfits::remove)
        fun sessionCurrent(): Boolean = epoch == cardEpoch.get() && AccountSession.networkEnabled &&
            AccountSession.sessionSnapshotOrNull() == session && !featureUnavailable
        fun stillCurrent(name: String, player: Player, connectionId: String): Boolean {
            if (!sessionCurrent()) return false
            // 请求发起后成员可能离开、同名重进或改名；此检查在预取任务执行，不在组合中扫引擎。
            val current = room.getPlayers().filter { it.name.trim() == name }
            return current.size == 1 && current.single() === player && player.connectHexId == connectionId
        }
        for (name in names) {
            if (!sessionCurrent()) return@withLock
            val player = players[name]
            val connectionId = memberConnections[name]
            val entries = try {
                client.lookup(keys, name, appKey, token)
            } catch (e: RoomIdFeatureUnavailableException) {
                if (sessionCurrent()) {
                    if (session != null) featureUnavailable = true
                    clearPlayerAccounts()
                    cardAvailability.clear()
                }
                return@withLock
            } catch (e: CancellationException) {
                if (epoch == cardEpoch.get()) removePlayerAccount(name)
                throw e
            } catch (e: Exception) {
                // 网络错误等：该玩家保持未知（按钮可点），下一轮再试
                if (!sessionCurrent()) return@withLock
                if (epoch == cardEpoch.get()) {
                    removePlayerAccount(name)
                    outfits.remove(name)
                    cardAvailability.remove(name)
                }
                continue
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!sessionCurrent()) return@withLock
            val currentMembers = room.getPlayers().filter { it.name.trim() == name }
            if (currentMembers.none(::isCardPlayer)) {
                if (epoch == cardEpoch.get()) {
                    removePlayerAccount(name)
                    outfits.remove(name)
                    cardAvailability.remove(name)
                }
                continue
            }
            cardAvailability[name] = entries.isNotEmpty()
            if (player == null || connectionId == null || currentMembers.size != 1 ||
                currentMembers.single() !== player || player.connectHexId != connectionId
            ) {
                removePlayerAccount(name)
                outfits.remove(name)
                continue
            }
            val entry = entries.singleOrNull()
            val ref = entry?.displayRef.orEmpty()
            if (ref.isNotEmpty() && ref.length <= 64 && memberSlots[name] == player.spawnPoint) {
                val previous = outfits[name]?.takeIf { it.ref == ref }
                if (previous == null) outfits.remove(name)
                requested[name] = PublicOutfit(platform, room, player, connectionId, player.spawnPoint, ref,
                    previous?.outfit ?: ShopRoomOutfit(expiresAt = 0))
            } else outfits.remove(name)
            if (session == null) continue
            if (entry == null || entry.userId <= 0 || entry.username.isBlank()) {
                removePlayerAccount(name)
                continue
            }
            val now = playerAccountClock()
            val cached = synchronized(playerAccountsLock) {
                playerAccountBindings[name]?.takeIf {
                    it.player === player && it.connectionId == connectionId && it.room === room &&
                        it.roomEpoch == epoch && it.session == session && it.accountId == entry.userId &&
                        it.username == entry.username && now - it.refreshedAt in 0L until PLAYER_PROFILE_TTL_MS
                }?.let { playerAccounts[name] }
            }
            if (cached != null) continue
            // 过期/身份变化后不能在新请求失败时继续显示旧头像。
            removePlayerAccount(name)
            val user = try {
                AccountSession.client().lookup(token, entry.username)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionCurrent()) return@withLock
                continue
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!sessionCurrent()) return@withLock
            if (!stillCurrent(name, player, connectionId)) continue
            // 必须以服务端公示的稳定账号 id 校验公开资料，禁止按昵称猜测账号。
            if (user.id != entry.userId || user.username != entry.username) continue
            synchronized(playerAccountsLock) {
                if (epoch == cardEpoch.get()) {
                    playerAccountBindings[name] = PlayerAccountBinding(player, connectionId, room, epoch,
                        session, user.id, user.username, playerAccountClock())
                    playerAccounts[name] = user
                    playerAvatarVersions[name] = avatarVersion.incrementAndGet()
                }
            }
        }
        val timestamp = System.currentTimeMillis() / 1000
        val pending = requested.filterValues { it.outfit.expiresAt <= timestamp + 8 }
        for (chunk in pending.entries.chunked(64)) {
            val refs = chunk.associate { (name, binding) -> binding.ref to name }
            val results = try {
                withContext(Dispatchers.IO) { readOutfits(platform, refs) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { emptyMap() }
            if (!sessionCurrent()) return@withLock
            if (platform != resolveOpenPlatformUrl()) return@withLock
            for ((name, binding) in chunk) {
                val result = results[binding.ref]
                if (result != null && result.expiresAt in (timestamp + 1)..(timestamp + 95) &&
                    stillCurrent(name, binding.player, binding.connection) && binding.slot == binding.player.spawnPoint) {
                    outfits[name] = binding.copy(outfit = result)
                    OfficialShopArt.requestMissing(platform, result.equipped)
                } else outfits.remove(name)
            }
        }
    }

    /** 单条命中：UAS lookup 拿 [PublicUser]，presence 拿在线状态（失败按离线）。 */
    private suspend fun enrich(entry: RoomIdEntry): Pair<PublicUser, Boolean>? {
        val user = lookupUser(entry.username)?.takeIf { it.id == entry.userId } ?: return null
        val online = runCatching {
            AccountSession.client().getPresence(AccountSession.requireToken(), user.id).online
        }.getOrDefault(false)
        return user to online
    }

    /** UAS 公开接口按 username 查账号；失败（含用户不存在）返回 null。 */
    private suspend fun lookupUser(username: String): PublicUser? =
        runCatching {
            AccountSession.client().lookup(AccountSession.requireToken(), username)
        }.getOrNull()

    /** 隐身设置保存后立即撤销；与正在进行的公示串行，避免撤销后旧 PUT 又写回记录。 */
    internal suspend fun onPresenceSettingsChanged() {
        try {
            publishMutex.withLock {
                if (AccountSession.presenceSettings?.hideFromStrangers != false) revokePublishedIdentity()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 隐私设置已保存；保留撤销凭据，下次公示周期继续重试删除。
            logger.warn("[ROOMID] 隐身后的公示撤销失败：${e.message}")
        }
    }

    private suspend fun revokePublishedIdentity() {
        val published = publishedIdentity ?: return
        try {
            published.client.delete(published.appKey, published.session.token)
        } catch (e: RoomIdUnauthorizedException) {
            // 旧账号 Token 已失效，撤销无法重试；由服务端 90s TTL 清理，不能阻断新账号公示。
            publishedIdentity = null
            logger.warn("[ROOMID] 旧公示撤销凭据已失效，等待服务端 TTL 清理")
            return
        }
        publishedIdentity = null
        logger.info("[ROOMID] 已撤销房间身份公示")
    }

    /** 单次公示；返回 false 表示循环应终止（401 / FeatureUnavailable）。 */
    internal suspend fun publishOnce(): Boolean = publishMutex.withLock {
        if (featureUnavailable) return@withLock false
        try {
            val session = AccountSession.sessionSnapshotOrNull()
            if (session == null) {
                if (AccountSession.networkEnabled) revokePublishedIdentity()
                return@withLock true
            }
            if (publishedIdentity?.session?.let { it != session } == true) revokePublishedIdentity()
            val keys = roomKeys
            val name = playerName
            if (keys.isEmpty() || name.isBlank()) return@withLock true
            // 自动恢复登录不会打开账号页；未知隐私先加载，加载失败不得当作允许公示。
            if (AccountSession.presenceSettings == null) AccountSession.refreshPresenceSettings()
            if (!AccountSession.isCurrentSession(session)) return@withLock true
            if (AccountSession.presenceSettings?.hideFromStrangers != false) {
                revokePublishedIdentity()
                return@withLock true
            }
            val published = PublishedIdentity(session, newClient(), resolveAppKey())
            // 先登记撤销凭据，覆盖服务端已写入但响应丢失/请求取消的情况。
            publishedIdentity = published
            published.client.publish(keys, name, published.appKey, session.token)
            if (!AccountSession.isCurrentSession(session) ||
                AccountSession.presenceSettings?.hideFromStrangers != false
            ) revokePublishedIdentity()
            true
        } catch (e: RoomIdUnauthorizedException) {
            logger.warn("[ROOMID] 公示鉴权失败（token 无效），停止发布")
            false
        } catch (e: RoomIdFeatureUnavailableException) {
            // 发布受 UAS 配置约束，不能据此停用仍可用的匿名查询。
            logger.warn("[ROOMID] 服务端未提供可用的名片发布功能，停止发布")
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("[ROOMID] 公示失败：${e.message}")
            true
        }
    }

    internal suspend fun resetForTests() {
        stopPublishing()?.join()
        publishMutex.withLock {
            publishedIdentity = null
            clientOverride = null
            featureUnavailable = false
            playerAccountClock = { System.nanoTime() / 1_000_000 }
        }
    }

    private fun resolveAppKey(): String {
        val prefs = runCatching { appKoin.get<AccountPreferences>() }.getOrNull()
        return resolveAccountAppKey(prefs?.appKey.orEmpty())
    }

    private fun newClient(): RoomIdentityClient {
        clientOverride?.let { return it }
        val prefs = runCatching { appKoin.get<MultiplayerPreferences>() }.getOrNull()
        val baseUrls = (prefs?.modSyncApiUrls ?: DEFAULT_MOD_SYNC_API_URLS)
            .split(';')
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
        return RoomIdentityClient(baseUrls, appKoin.get<Net>().client)
    }

    /** 与 [io.github.rwpp.core.ModSyncController] 的 resolveDisplayName 同款口径。 */
    private fun resolveDisplayName(): String {
        val raw = runCatching {
            appKoin.get<ConfigIO>().getGameConfig<String?>("lastNetworkPlayerName")
        }.getOrNull().orEmpty().trim()
        val name = raw.ifBlank { "Player" }
        return if (name.length <= 64) name else name.take(64)
    }
}
