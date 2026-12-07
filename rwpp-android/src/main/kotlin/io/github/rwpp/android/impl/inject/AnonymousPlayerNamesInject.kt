/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.android.impl.inject

import com.corrodinggames.rts.gameFramework.f.p as HudChatEntry
import com.corrodinggames.rts.gameFramework.j.b as ChatEntry
import io.github.rwpp.android.impl.PlayerInternal
import io.github.rwpp.game.AnonymousPlayerNames
import io.github.rwpp.game.Player
import io.github.rwpp.inject.Accessor
import io.github.rwpp.inject.InjectClassByString
import io.github.rwpp.inject.RedirectFieldRead
import io.github.rwpp.inject.SetInterfaceOn

internal const val enginePlayerClass = "com.corrodinggames.rts.game.p"

internal fun anonymousEnginePlayerName(owner: Any): String? {
    val player = owner as PlayerInternal
    return if (AnonymousPlayerNames.enabled) AnonymousPlayerNames.displayName(player as Player) else player.w
}

@InjectClassByString("com.corrodinggames.rts.gameFramework.f.ab")
object AnonymousPlayerStatisticsInject {
    @JvmStatic
    @RedirectFieldRead("<init>", "(Ljava/util/ArrayList;Ljava/util/ArrayList;)V", enginePlayerClass, "w")
    fun statisticsLabel(owner: Any): String? = anonymousEnginePlayerName(owner)
}

@InjectClassByString("com.corrodinggames.rts.gameFramework.g.f")
object AnonymousPlayerLeaderboardInject {
    @JvmStatic
    @RedirectFieldRead("b", "()Ljava/lang/String;", enginePlayerClass, "w")
    fun leaderboardLabel(owner: Any): String? = anonymousEnginePlayerName(owner)
}

private const val hudChatEntryClass = "com.corrodinggames.rts.gameFramework.f.p"
private const val chatEntryClass = "com.corrodinggames.rts.gameFramework.j.b"

@SetInterfaceOn([HudChatEntry::class])
interface NativeHudChatFields {
    @Accessor("a") val chatSender: String?
    @Accessor("b") val chatBody: String?
}

@SetInterfaceOn([ChatEntry::class])
interface NativeChatFields {
    @Accessor("a") val chatSlot: Int
    @Accessor("b") val chatSender: String?
    @Accessor("c") val chatBody: String?
}

private fun NativeChatFields.displaySender(): String? =
    chatSender?.let { AnonymousPlayerNames.displayName(it, chatSlot) }

private fun displayBody(sender: String?, body: String?): String? =
    if (sender.isNullOrEmpty()) body?.let(AnonymousPlayerNames::displayText) else body

// Native HUD rendering reads the stored text. Mask the reads so the raw log remains available to the engine.
@InjectClassByString("com.corrodinggames.rts.gameFramework.f.o")
object AnonymousHudChatInject {
    @JvmStatic
    @RedirectFieldRead("a", "(I)I", hudChatEntryClass, "a")
    fun hudSender(owner: Any): String? =
        (owner as NativeHudChatFields).chatSender?.let { AnonymousPlayerNames.displayName(it) }

    @JvmStatic
    @RedirectFieldRead("a", "(I)I", hudChatEntryClass, "b")
    fun hudBody(owner: Any): String? = (owner as NativeHudChatFields).let { displayBody(it.chatSender, it.chatBody) }
}

@InjectClassByString("com.corrodinggames.rts.gameFramework.j.a")
object AnonymousChatDialogInject {
    @JvmStatic
    @RedirectFieldRead("a", "()Ljava/lang/String;", chatEntryClass, "b")
    fun dialogSender(owner: Any): String? = (owner as NativeChatFields).displaySender()

    @JvmStatic
    @RedirectFieldRead("a", "()Ljava/lang/String;", chatEntryClass, "c")
    fun dialogBody(owner: Any): String? = (owner as NativeChatFields).let { displayBody(it.chatSender, it.chatBody) }
}

@InjectClassByString(chatEntryClass)
object AnonymousHtmlChatInject {
    @JvmStatic
    @RedirectFieldRead("a", "()Ljava/lang/String;", chatEntryClass, "b")
    fun htmlSender(owner: Any): String? = (owner as NativeChatFields).displaySender()

    @JvmStatic
    @RedirectFieldRead("a", "()Ljava/lang/String;", chatEntryClass, "c")
    fun htmlBody(owner: Any): String? = (owner as NativeChatFields).let { displayBody(it.chatSender, it.chatBody) }
}
