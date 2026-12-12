/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.game

/** Display names for one locally opened game session. Engine players keep their original names. */
object AnonymousPlayerNames {
    private const val placeholder = "匿名玩家"

    private data class Member(val player: Player, val name: String, val slot: Int, val number: Int, val isAI: Boolean) {
        val displayName: String get() = if (number == 0 || name.isBlank()) name else placeholder + number
    }

    private class Session(val room: GameRoom, val includeName: (String) -> Boolean) {
        var members = emptyList<Member>()
        var nextNumber = 1

        // 退场播报可能晚于名单更新。本局只保留离开者的昵称和显示名，不持有其引擎对象。
        val aliases = mutableMapOf<String, String>()
        var namePattern: Regex? = null
    }

    private var session: Session? = null

    @get:Synchronized
    val enabled: Boolean get() = session != null

    @Synchronized
    fun begin(room: GameRoom, includeName: (String) -> Boolean = { true }) {
        session = Session(room, includeName)
    }

    @Synchronized
    fun clear() {
        session = null
    }

    @Synchronized
    fun observe(room: GameRoom) {
        if (session?.room === room) observe(room, room.getPlayers(), room.localPlayer)
    }

    @Synchronized
    fun observe(room: GameRoom, players: List<Player>, localPlayer: Player) {
        val active = session?.takeIf { it.room === room } ?: return
        val current = (players + localPlayer).distinct()
            .filter { it !== ConnectingPlayer && (it === localPlayer || active.includeName(it.name)) }
            .sortedBy { it.spawnPoint }
        val currentNameCounts = current.groupingBy { it.name }.eachCount()
        val previousByName = active.members.groupBy { it.name }
        val members = current.map { player ->
            val name = player.name
            val slot = player.spawnPoint
            val candidates = previousByName[name].orEmpty().filter { it.number != 0 }
            val isAI = player.isAI
            val previous = if (!isAI && currentNameCounts[name] == 1 && candidates.size == 1) {
                candidates.single()
            } else {
                candidates.firstOrNull { it.slot == slot }
            }
            val number = if (player === localPlayer) 0 else previous?.number ?: active.nextNumber++
            Member(player, name, slot, number, isAI)
        }
        if (active.members == members) return
        active.members = members
        val previousSize = active.aliases.size
        for (member in members) {
            // 本机席位有时在首次名单之后才确认，此时要将之前的临时编号更新为自己的昵称。
            if (member.name.isBlank()) continue
            active.aliases[member.name] = if (currentNameCounts[member.name] == 1) member.displayName else placeholder
        }
        if (active.aliases.size == previousSize) return
        // CJK sentences often place a player name next to another word without whitespace.
        val wordCharacter = "[\\p{L}\\p{N}_&&[^\\u3040-\\u30ff\\u3400-\\u9fff\\uac00-\\ud7af]]"
        val names = active.aliases.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        active.namePattern = Regex("(?<!$wordCharacter)(?:$names)(?!$wordCharacter)")
    }

    @Synchronized
    fun isAnonymous(player: Player): Boolean =
        session?.let { active -> player !== ConnectingPlayer && active.members.none { it.number == 0 && it.player === player } } == true

    @Synchronized
    fun displayName(player: Player): String {
        val active = session ?: return player.name
        val name = player.name
        if (player === ConnectingPlayer || name.isBlank()) return name
        if (active.members.any { it.number == 0 && it.player === player }) return name
        val member = active.members.firstOrNull { it.player === player && it.name == name }
        return member?.displayName ?: findDisplayName(active, name, player.spawnPoint)
    }

    @Synchronized
    fun displayName(rawName: String, slot: Int): String =
        session?.let { findDisplayName(it, rawName, slot) } ?: rawName

    @Synchronized
    fun displayName(rawName: String): String =
        session?.let { findDisplayName(it, rawName, null) } ?: rawName

    /** 服务器播报也可能带署名。只有名单中的真人玩家发言才原样显示正文。 */
    @Synchronized
    fun displayChatBody(sender: String?, body: String): String {
        val active = session ?: return body
        if (!sender.isNullOrBlank() && active.members.any { it.name == sender && !it.isAI }) return body
        return active.maskNames(body)
    }

    /** Android 原版在通知回调前已将发送者和正文拼成一行，昵称本身也可能含有分隔符。 */
    @Synchronized
    fun displayChatLine(line: String): String {
        val active = session ?: return line
        val sender = active.members.asSequence().map { it.name }
            .filter { line.startsWith("$it: ") }.maxByOrNull { it.length }
            ?: line.substringBefore(": ", missingDelimiterValue = "")
        if (sender.isBlank()) return active.maskNames(line)
        val body = line.substring(sender.length + 2)
        return "${findDisplayName(active, sender, null)}: ${displayChatBody(sender, body)}"
    }

    @Synchronized
    fun displayText(text: String): String = session?.maskNames(text) ?: text

    private fun Session.maskNames(text: String): String =
        namePattern?.replace(text) { aliases.getValue(it.value) } ?: text

    private fun findDisplayName(active: Session, name: String, slot: Int?): String {
        if (name.isBlank()) return name
        if (slot != null) {
            active.members.singleOrNull { it.slot == slot && it.name == name }?.let { return it.displayName }
        }
        return active.aliases[name] ?: placeholder
    }
}
