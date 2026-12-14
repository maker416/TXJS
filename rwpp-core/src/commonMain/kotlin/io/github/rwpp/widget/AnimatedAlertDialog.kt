/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.widget

import androidx.compose.animation.*
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import io.github.rwpp.platform.BackHandler
import io.github.rwpp.platform.BackHandlerScope

internal const val ANIMATION_TIME = 200L
// 页面/弹窗的退出动画只保留绘制，其弹窗与下拉层不能继续抢占输入。
internal val LocalDialogInteractive = compositionLocalOf { true }

private const val DESKTOP_INLINE_DIALOG_Z_INDEX = 32f

// 桌面 WINDOW 的默认遮罩画在宿主上；关闭它后，由弹窗自己绘制。Android 沿用系统遮罩。
internal expect val desktopDialogProperties: DialogProperties?

internal class DialogMotion(
    val fadeInSpec: FiniteAnimationSpec<Float>,
    val fadeOutSpec: FiniteAnimationSpec<Float>,
    enter: EnterTransition,
    exit: ExitTransition,
) {
    val enter = fadeIn(fadeInSpec) + enter
    val exit = fadeOut(fadeOutSpec) + exit
}

private val defaultDialogMotion = DialogMotion(
    fadeInSpec = tween(ANIMATION_TIME.toInt()),
    fadeOutSpec = tween(ANIMATION_TIME.toInt()),
    enter = scaleIn(tween(ANIMATION_TIME.toInt()), initialScale = 0.96f),
    exit = scaleOut(tween(ANIMATION_TIME.toInt()), targetScale = 0.96f),
)

// Inspired by https://medium.com/tech-takeaways/ios-like-modal-view-dialog-animation-in-jetpack-compose-fac5778969af

@Composable
internal fun AnimatedModalBottomSheetTransition(
    visible: Boolean,
    content: @Composable AnimatedVisibilityScope.() -> Unit
) {
    val enableAnimations = uiAnimationsEnabled()

    AnimatedVisibility(
        visible = visible,
        enter = if (enableAnimations) slideInVertically(
            animationSpec = tween(ANIMATION_TIME.toInt()),
            initialOffsetY = { fullHeight -> fullHeight }
        ) else EnterTransition.None,
        exit = if (enableAnimations) slideOutVertically(
            animationSpec = tween(ANIMATION_TIME.toInt()),
            targetOffsetY = { fullHeight -> fullHeight }
        ) else ExitTransition.None,
        content = content
    )
}

@Composable
internal fun AnimatedScaleInTransition(
    visible: Boolean,
    content: @Composable AnimatedVisibilityScope.() -> Unit
) {
    val enableAnimations = uiAnimationsEnabled()

    AnimatedVisibility(
        visible = visible,
        enter = if (enableAnimations) scaleIn(
            animationSpec = tween(ANIMATION_TIME.toInt()), initialScale = 0.96f
        ) else EnterTransition.None,
        exit = if (enableAnimations) scaleOut(
            animationSpec = tween(ANIMATION_TIME.toInt()), targetScale = 0.96f
        ) else ExitTransition.None,
        content = content
    )
}

/** 保留扩展已经编译使用的原签名。 */
@Composable
fun AnimatedTransitionDialog(
    onDismissRequest: () -> Unit,
    enableDismiss: Boolean,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable (AnimatedTransitionDialogHelper) -> Unit,
) = AnimatedTransitionDialog(onDismissRequest, enableDismiss, contentAlignment, inlineDesktop = false, content)

/**
 * [inlineDesktop] 由桌面账号页及开局提示在整窗根容器下显式开启；普通调用和嵌套弹层保留原生窗口。
 */
@Composable
fun AnimatedTransitionDialog(
    onDismissRequest: () -> Unit,
    enableDismiss: Boolean,
    contentAlignment: Alignment = Alignment.Center,
    inlineDesktop: Boolean,
    content: @Composable (AnimatedTransitionDialogHelper) -> Unit
) = AnimatedTransitionDialog(
    onDismissRequest, enableDismiss, contentAlignment, inlineDesktop, onDismissStarted = {}, content,
)

/** [onDismissStarted] runs immediately; [onDismissRequest] still waits for the exit animation. */
@Composable
fun AnimatedTransitionDialog(
    onDismissRequest: () -> Unit,
    enableDismiss: Boolean,
    contentAlignment: Alignment = Alignment.Center,
    inlineDesktop: Boolean,
    onDismissStarted: () -> Unit,
    content: @Composable (AnimatedTransitionDialogHelper) -> Unit,
) {
    AnimatedTransitionDialogInternal(
        onDismissRequest = onDismissRequest,
        enableDismiss = enableDismiss,
        contentAlignment = contentAlignment,
        inlineDesktop = inlineDesktop,
        onDismissStarted = onDismissStarted,
        motion = defaultDialogMotion,
        content = content,
    )
}

@Composable
internal fun AnimatedTransitionDialogInternal(
    onDismissRequest: () -> Unit,
    enableDismiss: Boolean,
    contentAlignment: Alignment = Alignment.Center,
    inlineDesktop: Boolean,
    onDismissStarted: () -> Unit = {},
    motion: DialogMotion,
    externalVisibility: MutableTransitionState<Boolean>? = null,
    content: @Composable (AnimatedTransitionDialogHelper) -> Unit,
) {
    val animated = uiAnimationsEnabled()
    val desktopScrim = inlineDesktop || desktopDialogProperties != null
    val awaitWindow = remember {
        externalVisibility == null && animated && !inlineDesktop && desktopDialogProperties != null
    }
    val visibility = externalVisibility ?: remember {
        MutableTransitionState(!animated).apply { targetState = !awaitWindow }
    }
    var dismissRequested by remember { mutableStateOf(false) }
    val currentOnDismissRequest by rememberUpdatedState(onDismissRequest)
    val currentOnDismissStarted by rememberUpdatedState(onDismissStarted)
    val currentEnableDismiss by rememberUpdatedState(enableDismiss)
    val modalFocus = remember { FocusRequester() }
    val escapeScope = rememberCoroutineScope()

    val helper = remember {
        AnimatedTransitionDialogHelper {
            if (!dismissRequested) {
                if (inlineDesktop) modalFocus.requestFocus()
                dismissRequested = true
                visibility.targetState = false
                currentOnDismissStarted()
            }
        }
    }
    // 只在退出时让宿主订阅子窗口的完成状态，避免入场开始和结束都刷新底层菜单。
    // 即使调用方没有立即复位 visible，也不能留下看不见、仍吞掉输入的窗口。
    if (dismissRequested && visibility.isIdle && !visibility.currentState) {
        LaunchedEffect(Unit) { currentOnDismissRequest() }
        return
    }

    // 忙碌和退场期间仍独占返回，避免下一次 Esc 关闭底层页面。
    val requestDismiss = {
        if (currentEnableDismiss && !dismissRequested) helper.triggerAnimatedDismiss()
    }
    BackHandler(true, requestDismiss)
    if (inlineDesktop) {
        LaunchedEffect(Unit) { modalFocus.requestFocus() }
    }

    val dialogSurface: @Composable () -> Unit = {
        // WINDOW 有独立的帧时钟。创建窗口时直接把目标设为 true，会在首次显示时跳到终态。
        // 由子窗口的首帧启动；在此之前已关闭的弹窗不能被迟到的回调重新打开。
        if (awaitWindow) {
            LaunchedEffect(Unit) {
                withFrameNanos { if (!dismissRequested) visibility.targetState = true }
            }
        }
        val transition = rememberTransition(visibility, label = "Dialog")
        Box(
            modifier = if (desktopScrim) Modifier.fillMaxSize() else Modifier,
            contentAlignment = contentAlignment,
        ) {
            if (desktopScrim) {
                val opacity = if (animated) transition.animateFloat(
                    transitionSpec = { if (targetState) motion.fadeInSpec else motion.fadeOutSpec },
                    label = "DialogScrim",
                ) { if (it) 1f else 0f } else null
                val dim = if (inlineDesktop) 0.55f else 0.6f
                Box(
                    Modifier.matchParentSize()
                        .drawBehind {
                            val progress = opacity?.value ?: if (dismissRequested) 0f else 1f
                            drawRect(Color.Black, alpha = dim * progress)
                        }
                        .pointerInput(Unit) { detectTapGestures { requestDismiss() } },
                )
            }
            CompositionLocalProvider(LocalDialogInteractive provides !dismissRequested) {
                val interactive by rememberUpdatedState(!dismissRequested)
                Box(
                    contentAlignment = contentAlignment,
                    modifier = Modifier
                        .onPreviewKeyEvent { !interactive }
                        .focusProperties { canFocus = interactive }
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    if (!interactive) event.changes.forEach { it.consume() }
                                }
                            }
                        },
                ) {
                    transition.AnimatedVisibility(
                        visible = { it },
                        enter = if (animated) motion.enter else EnterTransition.None,
                        exit = if (animated) motion.exit else ExitTransition.None,
                    ) {
                        BackHandlerScope(enabled = { !dismissRequested }) {
                            content(helper)
                        }
                    }
                }
            }
        }
    }

    if (inlineDesktop) {
        // 仅限整窗根容器；普通/嵌套弹窗必须继续使用原生窗口以覆盖浏览器。
        Box(
            Modifier.fillMaxSize()
                .zIndex(DESKTOP_INLINE_DIALOG_Z_INDEX)
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup()
                .desktopEscapeToBackDispatcher(escapeScope)
                .onPreviewKeyEvent { dismissRequested }
                .focusRequester(modalFocus)
                .focusable(),
        ) {
            dialogSurface()
        }
    } else {
        Dialog(
            onDismissRequest = requestDismiss,
            properties = desktopDialogProperties ?: DialogProperties(usePlatformDefaultWidth = false),
            content = dialogSurface,
        )
    }
}


class AnimatedTransitionDialogHelper(
    private val onDismiss: () -> Unit
) {

    fun triggerAnimatedDismiss() {
        onDismiss()
    }
}

/** 保留扩展已经编译使用的原签名。 */
@Composable
fun AnimatedAlertDialog(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    enableDismiss: Boolean = true,
    content: @Composable (dismiss: () -> Unit) -> Unit,
) = AnimatedAlertDialog(visible, onDismissRequest, enableDismiss, inlineDesktop = false, content)

@Composable
fun AnimatedAlertDialog(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    enableDismiss: Boolean = true,
    inlineDesktop: Boolean,
    content: @Composable (dismiss: () -> Unit) -> Unit
) = AnimatedAlertDialog(
    visible, onDismissRequest, enableDismiss, inlineDesktop, onDismissStarted = {}, content,
)

/** Keeps dismissal cleanup immediate while the dialog remains composed for its exit animation. */
@Composable
fun AnimatedAlertDialog(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    enableDismiss: Boolean = true,
    inlineDesktop: Boolean,
    onDismissStarted: () -> Unit,
    content: @Composable (dismiss: () -> Unit) -> Unit,
) {
    if (visible && LocalDialogInteractive.current) {
        AnimatedTransitionDialog(
            onDismissRequest = onDismissRequest,
            enableDismiss = enableDismiss,
            inlineDesktop = inlineDesktop,
            onDismissStarted = onDismissStarted,
        ) { animatedTransitionDialogHelper ->
            content(animatedTransitionDialogHelper::triggerAnimatedDismiss)
        }
    }
}

@Composable
internal fun AnimatedAlertDialogWithMotion(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    motion: DialogMotion,
    enableDismiss: Boolean = true,
    inlineDesktop: Boolean = false,
    onDismissStarted: () -> Unit = {},
    content: @Composable (dismiss: () -> Unit) -> Unit,
) {
    if (visible && LocalDialogInteractive.current) {
        AnimatedTransitionDialogInternal(
            onDismissRequest = onDismissRequest,
            enableDismiss = enableDismiss,
            inlineDesktop = inlineDesktop,
            onDismissStarted = onDismissStarted,
            motion = motion,
        ) { animatedTransitionDialogHelper ->
            content(animatedTransitionDialogHelper::triggerAnimatedDismiss)
        }
    }
}
