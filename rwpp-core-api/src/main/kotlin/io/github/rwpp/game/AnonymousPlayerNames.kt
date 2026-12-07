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

    private data class Member(val player: Player, val name: String, val slot: Int, val number: Int) {
        val displayName: String get() = if (number == 0 || name.isBlank()) name else placeholder + number
    }

    private class Session(val room: GameRoom, val includeName: (String) -> Boolean) {
        var members = emptyList<Member>()
        var nextNumber = 1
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
            val previous = if (!player.isAI && currentNameCounts[name] == 1 && candidates.size == 1) {
                candidates.single()
            } else {
                candidates.firstOrNull { it.slot == slot }
            }
            val number = if (player === localPlayer) 0 else previous?.number ?: active.nextNumber++
            Member(player, name, slot, number)
        }
        if (active.members == members) return
        active.members = members
        val names = members.filter { it.number != 0 && it.name.isNotBlank() }
            .map { it.name }.distinct().sortedByDescending { it.length }
        // CJK sentences often place a player name next to another word without whitespace.
        val wordCharacter = "[\\p{L}\\p{N}_&&[^\\u3040-\\u30ff\\u3400-\\u9fff\\uac00-\\ud7af]]"
        active.namePattern = names.takeIf { it.isNotEmpty() }?.joinToString("|") { Regex.escape(it) }?.let {
            Regex("(?<!$wordCharacter)(?:$it)(?!$wordCharacter)")
        }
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

    /** Only use this on generated messages. Chat written by players is shown verbatim. */
    @Synchronized
    fun displayText(text: String): String {
        val active = session ?: return text
        return active.namePattern?.replace(text) { findDisplayName(active, it.value, null) } ?: text
    }

    private fun findDisplayName(active: Session, name: String, slot: Int?): String {
        if (name.isBlank()) return name
        val matches = active.members.filter { it.name == name }
        return (if (slot == null) null else matches.singleOrNull { it.slot == slot })?.displayName
            ?: matches.singleOrNull()?.displayName
            ?: placeholder
    }
}
