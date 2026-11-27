/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.rwpp.account.AccountSession
import io.github.rwpp.account.ForumSsoSession
import io.github.rwpp.config.AccountPreferences
import io.github.rwpp.config.ConfigIO
import io.github.rwpp.config.ResourceBrowserOrientation
import io.github.rwpp.config.ResourceEndpoints
import io.github.rwpp.config.Settings
import io.github.rwpp.config.resolveForumUrl
import io.github.rwpp.event.broadcastIn
import io.github.rwpp.event.events.CloseUIPanelEvent
import io.github.rwpp.game.Game
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.net.account.ForumSsoUrls
import io.github.rwpp.platform.BackHandler
import io.github.rwpp.platform.EmbeddedBrowser
import io.github.rwpp.platform.BrowserKernelGate
import io.github.rwpp.platform.EmbeddedBrowserState
import io.github.rwpp.platform.ResourceBrowserLayout
import io.github.rwpp.widget.UiLinearProgressIndicator
import kotlinx.coroutines.CancellationException
import org.koin.compose.koinInject

/** 赛事资讯站地址：普通网页，不做论坛单点登录。 */
internal const val ESPORTS_SITE_URL = ResourceEndpoints.ESPORTS_SITE_URL

/** 极速论坛：先经统一账号单点登录，再进入论坛首页。 */
@Composable
fun ResourceBrowser(onExit: () -> Unit) {
    val accountPrefs = koinInject<AccountPreferences>()
    val forumUrl = resolveForumUrl(accountPrefs.forumUrl)
    val normalizedUrl = remember(forumUrl) { runCatching { ForumSsoUrls.base(forumUrl) }.getOrDefault(forumUrl) }
    val bootstrapUrl = remember(normalizedUrl) { runCatching { ForumSsoUrls.bootstrap(normalizedUrl) }.getOrDefault(normalizedUrl) }
    val browser = remember(normalizedUrl, AccountSession.token, AccountSession.loggedIn, ForumSsoSession.generation) {
        EmbeddedBrowserState(bootstrapUrl, normalizedUrl).also { it.clientAuthenticating = true }
    }
    BrowserPage(LauncherPage.ResourceBrowser, browser, onExit) {
        AccountSession.restoreIfNeeded()
        val session = AccountSession.playtimeIdentityOrNull()?.first
        val prepared = ForumSsoSession.prepare(normalizedUrl, session)
        browser.error = null
        browser.submitClientLogin(bootstrapUrl, prepared?.handoff)
    }
}

/** 赛事资讯站：与论坛共用应用内浏览器外壳，直接加载网址。 */
@Composable
fun EsportsBrowser(onExit: () -> Unit) {
    val browser = remember { EmbeddedBrowserState(ESPORTS_SITE_URL) }
    BrowserPage(LauncherPage.Esports, browser, onExit, clientLogin = null)
}

/**
 * 应用内网页的公共外壳：显示方向、加载进度、错误浮层、悬浮退出与模组/地图下载。
 * [clientLogin] 为空时按普通网页加载，错误浮层只提供刷新。
 */
@Composable
internal fun BrowserPage(
    page: LauncherPage,
    browser: EmbeddedBrowserState,
    onExit: () -> Unit,
    nativeBusy: Boolean = false,
    checkKernelUpdates: Boolean = true,
    topContent: @Composable () -> Unit = {},
    clientLogin: (suspend () -> Unit)?,
) {
    val settings = koinInject<Settings>()
    val game = koinInject<Game>()
    val configIO = koinInject<ConfigIO>()
    val isGamePortal = page is LauncherPage.GamePortal
    var preferredOrientation by remember(settings) { mutableStateOf(settings.resourceBrowserOrientation) }
    val orientation = if (isGamePortal) ResourceBrowserOrientation.Landscape else preferredOrientation
    // 退出动画尚未 dispose 时也要立即恢复方向，以免其他页面暂时留在竖屏。
    val active = launcherPage == page
    if (orientation == null && active) {
        ResourceBrowserOrientationDialog(
            onSelected = {
                settings.resourceBrowserOrientation = it
                configIO.saveConfig(settings)
                preferredOrientation = it
            },
            onDismissRequest = onExit,
        )
    }

    val overlaysAvailable = active && !nativeBusy && !UI.showFriendsView && !UI.showAccountView &&
        browser.modDownload == null && browser.fileUpload == null
    var attempt by remember { mutableIntStateOf(0) }
    var kernelReady by remember(browser) { mutableStateOf(false) }
    if (clientLogin != null) {
        browser.retryClientLogin = { attempt++ }
        LaunchedEffect(browser, attempt, orientation, active, kernelReady) {
            if (!active || orientation == null || !kernelReady) return@LaunchedEffect
            browser.beginClientLogin()
            try {
                clientLogin()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                browser.failClientLogin(forumSsoErrorText(e))
            }
        }
    }
    BackHandler(active && !nativeBusy) {
        if (!browser.goBack()) onExit()
    }
    DisposableEffect(browser) {
        onDispose {
            browser.fileUpload?.cancel()
            browser.modDownload?.transfer?.cancel()
            browser.modDownload = null
            CloseUIPanelEvent("browser").broadcastIn()
        }
    }

    ResourceBrowserLayout(
        orientation = orientation.takeIf { active || browser.gamePortalBridge != null },
        modifier = Modifier.fillMaxSize(),
        keepLandscapeViewport = isGamePortal,
    ) {
        Column(Modifier.fillMaxSize()) {
            if (active && orientation == null) topContent()
            Box(Modifier.weight(1f).fillMaxSize()) {
                // 选择完成后才创建原生浏览器，让首次弹窗拥有完整的输入焦点。
                if (orientation != null) {
                    BrowserKernelGate(active, showNotice = overlaysAvailable, checkForUpdates = checkKernelUpdates,
                        onReady = { kernelReady = it }, header = { if (active) topContent() }) {
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            key(browser) { EmbeddedBrowser(browser, Modifier.fillMaxSize()) }
                            if (browser.isLoading && overlaysAvailable) {
                                Popup(alignment = Alignment.TopStart, properties = PopupProperties(focusable = false)) {
                                    val progress = browser.progress
                                    if (progress == null) {
                                        UiLinearProgressIndicator(modifier = Modifier.width(maxWidth).height(3.dp))
                                    } else {
                                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.width(maxWidth).height(3.dp))
                                    }
                                }
                            }
                            val error = browser.clientLoginError ?: browser.error
                            if (error != null && overlaysAvailable) {
                                BrowserLoadError(browser, error, maxWidth, canSignIn = clientLogin != null, onRetryLogin = { attempt++ })
                            }
                        }
                    }
                }

                if (orientation != null && overlaysAvailable) {
                    ResourceBrowserFloatingExit(onExit)
                }
            }
        }
    }
    // UI 线程沿用选图页面的采样入口，安装后无需重启或手动刷新地图列表。
    BrowserModDownloadDialog(browser, onMapsInstalled = { game.getAllMaps(true) })
    BrowserModUploadDialog(browser)
}

@Composable
private fun BrowserLoadError(
    browser: EmbeddedBrowserState,
    error: String,
    viewportWidth: Dp,
    canSignIn: Boolean,
    onRetryLogin: () -> Unit,
) {
    // 独立浮层，避免被桌面 Chromium 的原生窗口遮住。
    Popup(alignment = Alignment.TopCenter, properties = PopupProperties(focusable = false)) {
        Surface(color = MaterialTheme.colorScheme.surface) {
            Column(
                modifier = Modifier.widthIn(max = minOf(viewportWidth, 440.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val loginFailed = canSignIn && browser.clientLoginError != null
                Text(readI18n(if (loginFailed) "browser.loginFailedTitle" else "browser.loadFailed"), color = MaterialTheme.colorScheme.error)
                Text(error, style = MaterialTheme.typography.bodySmall)
                Row {
                    if (canSignIn) {
                        TextButton(onClick = onRetryLogin) { Text(readI18n("browser.retryLogin")) }
                        TextButton(onClick = browser::openAsGuest) { Text(readI18n("browser.guest")) }
                    } else {
                        TextButton(onClick = browser::retryLoad) { Text(readI18n("browser.refresh")) }
                    }
                }
            }
        }
    }
}
