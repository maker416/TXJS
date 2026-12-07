/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop.impl.inject

import com.corrodinggames.rts.game.n
import com.corrodinggames.rts.gameFramework.f.n as NativeChatRow
import io.github.rwpp.game.AnonymousPlayerNames
import io.github.rwpp.inject.Accessor
import io.github.rwpp.inject.InjectClassByString
import io.github.rwpp.inject.RedirectFieldRead
import io.github.rwpp.inject.SetInterfaceOn

internal const val GAME_PLAYER = "com.corrodinggames.rts.game.n"
private const val CHAT_ROW = "com.corrodinggames.rts.gameFramework.f.n"

internal fun nativeDisplayName(owner: Any): String? {
    val player = owner as n
    return player.v?.let { AnonymousPlayerNames.displayName(it, player.k) }
}

@InjectClassByString("com.corrodinggames.rts.gameFramework.g.e")
object LeaderboardPlayerNameInject {
    @RedirectFieldRead("b", "()Ljava/lang/String;", GAME_PLAYER, "v")
    @JvmStatic fun displayLeaderboardName(owner: Any): String? = nativeDisplayName(owner)
}

@InjectClassByString("com.corrodinggames.rts.gameFramework.f.y")
object StatsPlayerNameInject {
    @RedirectFieldRead("<init>", "(Ljava/util/ArrayList;Ljava/util/ArrayList;)V", GAME_PLAYER, "v")
    @JvmStatic fun displayStatsName(owner: Any): String? = nativeDisplayName(owner)
}

/** HUD 渲染时才替换显示文本，消息记录和回放继续使用原始内容。 */
@InjectClassByString("com.corrodinggames.rts.gameFramework.f.m")
object ChatPlayerNameInject {
    @RedirectFieldRead("a", "(FI)I", CHAT_ROW, "a")
    @JvmStatic fun displayChatSender(owner: Any): String? {
        val sender = (owner as ChatRowAccess).nativeSender
        return if (sender.isNullOrBlank()) sender else AnonymousPlayerNames.displayName(sender)
    }

    @RedirectFieldRead("a", "(FI)I", CHAT_ROW, "b")
    @JvmStatic fun displaySystemChat(owner: Any): String? {
        val row = owner as ChatRowAccess
        val text = row.nativeMessage
        return if (AnonymousPlayerNames.enabled && row.nativeSender.isNullOrBlank()) {
            text?.let(AnonymousPlayerNames::displayText)
        } else text
    }
}

@SetInterfaceOn([NativeChatRow::class])
interface ChatRowAccess {
    @Accessor("a")
    val nativeSender: String?

    @Accessor("b")
    val nativeMessage: String?
}
