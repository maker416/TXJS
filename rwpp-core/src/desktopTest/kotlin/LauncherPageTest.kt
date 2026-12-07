/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import io.github.rwpp.account.OfficialShopVisibility
import io.github.rwpp.config.resolveOpenPlatformUrl
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LauncherPageTest {
    @AfterTest
    fun reset() { SwingUtilities.invokeAndWait { resetNavigation(LauncherPage.MainMenu) } }

    @Test
    fun hidingTheShopClosesItAndRemovesBuriedShopPagesWithoutClosingAccount() {
        SwingUtilities.invokeAndWait {
            val platform = resolveOpenPlatformUrl()
            val previousVisibility = OfficialShopVisibility.visible
            val previousAccount = UI.showAccountView
            try {
                OfficialShopVisibility.record(platform, true)
                resetNavigation(LauncherPage.Multiplayer)
                navigateTo(LauncherPage.DecorationShop)
                navigateTo(LauncherPage.Settings)
                navigateTo(LauncherPage.DecorationShop)
                UI.showAccountView = true
                OfficialShopVisibility.record(platform, false)
                dismissHiddenDecorationShop()
                assertEquals(LauncherPage.Settings, launcherPage)
                assertEquals(true, UI.showAccountView)
                navigateTo(LauncherPage.DecorationShop)
                resetNavigation(LauncherPage.DecorationShop)
                assertEquals(LauncherPage.Settings, launcherPage)
                OfficialShopVisibility.record(platform, true)
                navigateBack()
                assertEquals(LauncherPage.Multiplayer, launcherPage)
                navigateTo(LauncherPage.DecorationShop)
                assertEquals(LauncherPage.DecorationShop, launcherPage)
            } finally {
                OfficialShopVisibility.record(platform, previousVisibility)
                UI.showAccountView = previousAccount
            }
        }
    }

    @Test
    fun childReturnsToParentAndDuplicatePushIsIgnored() {
        SwingUtilities.invokeAndWait {
            resetNavigation(LauncherPage.MainMenu)
            navigateTo(LauncherPage.SinglePlayer)
            navigateTo(LauncherPage.Room)
            navigateTo(LauncherPage.Room)
            closePage(LauncherPage.SinglePlayer)
            assertEquals(LauncherPage.Room, launcherPage)
            navigateBack()
            assertEquals(LauncherPage.SinglePlayer, launcherPage)
            navigateBack()
            assertEquals(LauncherPage.MainMenu, launcherPage)
        }
    }

    @Test
    fun forcedNavigationDropsTheOldStack() {
        SwingUtilities.invokeAndWait {
            navigateTo(LauncherPage.Settings)
            navigateTo(LauncherPage.Themes)
            resetNavigation(LauncherPage.Multiplayer)
            navigateBack()
            assertEquals(LauncherPage.MainMenu, launcherPage)
        }
    }

    @Test
    fun resourceDestinationsReturnToResourceCenterThenHome() {
        SwingUtilities.invokeAndWait {
            resetNavigation(LauncherPage.MainMenu)
            navigateTo(LauncherPage.ResourceCenter)
            listOf(LauncherPage.ResourceBrowser, LauncherPage.Esports, LauncherPage.Extensions).forEach { child ->
                navigateTo(child)
                closePage(child)
                assertEquals(LauncherPage.ResourceCenter, launcherPage)
            }
            closePage(LauncherPage.ResourceCenter)
            assertEquals(LauncherPage.MainMenu, launcherPage)
        }
    }

    @Test
    fun backgroundMutationFailsBeforeChangingNavigation() {
        assertFailsWith<IllegalStateException> { navigateTo(LauncherPage.Room) }
        assertFailsWith<IllegalStateException> { navigateBack() }
        assertFailsWith<IllegalStateException> { resetNavigation(LauncherPage.Room) }
        assertFailsWith<IllegalStateException> { closePage(LauncherPage.Room) }
    }

    @Test
    fun tracksNavigationOriginAndDirection() {
        SwingUtilities.invokeAndWait {
            resetNavigation(LauncherPage.MainMenu)
            assertEquals(
                LauncherNavigationTransition(LauncherPage.MainMenu, LauncherPage.MainMenu, NavigationDirection.Reset),
                launcherNavigationTransition,
            )

            navigateTo(LauncherPage.GameplayHall)
            assertEquals(
                LauncherNavigationTransition(LauncherPage.MainMenu, LauncherPage.GameplayHall, NavigationDirection.Forward),
                launcherNavigationTransition,
            )

            // 重复压入当前页不改变导航记录。
            navigateTo(LauncherPage.GameplayHall)
            assertEquals(
                LauncherNavigationTransition(LauncherPage.MainMenu, LauncherPage.GameplayHall, NavigationDirection.Forward),
                launcherNavigationTransition,
            )

            navigateTo(LauncherPage.Multiplayer)
            assertEquals(
                LauncherNavigationTransition(LauncherPage.GameplayHall, LauncherPage.Multiplayer, NavigationDirection.Forward),
                launcherNavigationTransition,
            )

            // 不匹配当前页的 closePage 不改变导航记录。
            closePage(LauncherPage.GameplayHall)
            assertEquals(
                LauncherNavigationTransition(LauncherPage.GameplayHall, LauncherPage.Multiplayer, NavigationDirection.Forward),
                launcherNavigationTransition,
            )

            navigateBack()
            assertEquals(
                LauncherNavigationTransition(LauncherPage.Multiplayer, LauncherPage.GameplayHall, NavigationDirection.Backward),
                launcherNavigationTransition,
            )

            closePage(LauncherPage.GameplayHall)
            assertEquals(
                LauncherNavigationTransition(LauncherPage.GameplayHall, LauncherPage.MainMenu, NavigationDirection.Backward),
                launcherNavigationTransition,
            )

            // 已在主菜单时再次返回保持最后一次有效转场，不产生自跳。
            navigateBack()
            assertEquals(
                LauncherNavigationTransition(LauncherPage.GameplayHall, LauncherPage.MainMenu, NavigationDirection.Backward),
                launcherNavigationTransition,
            )

            navigateTo(LauncherPage.Settings)
            resetNavigation(LauncherPage.GameplayHall)
            assertEquals(
                LauncherNavigationTransition(LauncherPage.Settings, LauncherPage.GameplayHall, NavigationDirection.Reset),
                launcherNavigationTransition,
            )
        }
    }
}
