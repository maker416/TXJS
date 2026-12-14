/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.widget

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.rwpp.core.LoadingContext
import io.github.rwpp.game.mod.Mod
import io.github.rwpp.game.mod.ProtectedRwmodCandidate
import io.github.rwpp.game.mod.ProtectedRwmodDetector
import io.github.rwpp.i18n.I18nType
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.internalModDir
import io.github.rwpp.modDir
import io.github.rwpp.net.ConnectionFailure
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

var loadingMessage by mutableStateOf("")

/** 本次重载将要加载的加固模组显示名；空列表表示无需提示。 */
var loadingProtectedModNames by mutableStateOf<List<String>>(emptyList())

fun refreshProtectedModLoadHint(
    engineMods: List<Mod>,
    enabledByFileName: Map<String, Boolean>?,
) {
    loadingProtectedModNames = ProtectedRwmodDetector.displayNamesOfEnabled(
        engineMods,
        enabledByFileName,
        listOf(File(modDir), File(internalModDir)),
    )
}

fun protectedModLoadHintNames(
    candidates: List<ProtectedRwmodCandidate>,
    enabledByFileName: Map<String, Boolean>?,
): List<String> = ProtectedRwmodDetector.displayNamesOfEnabledCandidates(
    candidates,
    enabledByFileName,
    listOf(File(modDir), File(internalModDir)),
)

fun setProtectedModLoadHint(names: List<String>) {
    loadingProtectedModNames = names
}

/** 启动阶段尚无引擎模组列表时，按磁盘上的 `.rwmod` 扫描加固包。 */
fun refreshProtectedModLoadHintFromDisk() {
    loadingProtectedModNames = ProtectedRwmodDetector.displayNamesOfEnabled(
        emptyList(),
        null,
        listOf(File(modDir), File(internalModDir)),
    )
}

fun clearProtectedModLoadHint() {
    loadingProtectedModNames = emptyList()
}

/** 引擎加载进度（`Loading units - 123 (name)`），供重载弹窗与房内「正在应用模组」条共用。 */
data class EngineLoadProgress(
    val stage: String,
    val count: Int,
    val detail: String?,
)

fun parseEngineLoadProgress(text: String): EngineLoadProgress? {
    val structured = text.toStructuredLoadingMessage() ?: return null
    val count = structured.count.toIntOrNull() ?: return null
    return EngineLoadProgress(structured.stage, count, structured.detail)
}

/** 把引擎对话框的 title/message 拼成 [parseEngineLoadProgress] 能识别的单行。 */
fun composeEngineLoadingMessage(title: String, detail: String): String {
    val head = title.trim()
    val tail = detail.trim()
    if (tail.isBlank()) return head
    if (head.isBlank()) return tail
    if (parseEngineLoadProgress(tail) != null) return tail
    if (parseEngineLoadProgress(head) != null) return head
    if (head.startsWith("Loading ", ignoreCase = true) && tail.firstOrNull()?.isDigit() == true) {
        return "$head - $tail"
    }
    return tail
}

internal data class StructuredLoadingMessage(
    val stage: String,
    val count: String,
    val detail: String?
)

/** 保留已编译扩展使用的原签名；普通及嵌套加载弹层继续使用原生窗口。 */
@Composable
fun LoadingView(
    visible: Boolean,
    onLoaded: () -> Unit,
    enableAnimation: Boolean = true,
    cancellable: Boolean = false,
    showProtectedModHint: Boolean = false,
    showMemoryUsage: Boolean = false,
    /** 仅加载成功时调用，用于收起外层 `visible`；失败保留提示，null 等待外部状态关闭。 */
    onLoadingFinished: () -> Unit = {},
    failureContent: (@Composable (ConnectionFailure, () -> Unit) -> Unit)? = null,
    externalFailure: ConnectionFailure? = null,
    loadContent: suspend LoadingContext.() -> Boolean?
) = LoadingView(
    visible = visible,
    onLoaded = onLoaded,
    enableAnimation = enableAnimation,
    cancellable = cancellable,
    showProtectedModHint = showProtectedModHint,
    showMemoryUsage = showMemoryUsage,
    onLoadingFinished = onLoadingFinished,
    failureContent = failureContent,
    externalFailure = externalFailure,
    inlineDesktop = false,
    loadContent = loadContent,
)

/**
 * 整窗根容器下的桌面重载提示使用内联遮罩。
 * 游戏线程长时间解析模组时不泵 Win32 消息，此时新建原生 Dialog 的 pShow 会阻塞 EDT。
 */
@Composable
fun LoadingView(
    visible: Boolean,
    onLoaded: () -> Unit,
    enableAnimation: Boolean = true,
    cancellable: Boolean = false,
    showProtectedModHint: Boolean = false,
    showMemoryUsage: Boolean = false,
    onLoadingFinished: () -> Unit = {},
    failureContent: (@Composable (ConnectionFailure, () -> Unit) -> Unit)? = null,
    externalFailure: ConnectionFailure? = null,
    waitingContent: (@Composable (() -> Unit) -> Unit)? = null,
    inlineDesktop: Boolean,
    loadContent: suspend LoadingContext.() -> Boolean?
) {
    // 必须持有可取消的 Job：关闭对话框时立刻 cancel，避免退出动画期间后台仍跑完
    // preJoinSync / directJoinServer 导致「取消后仍进房」。
    var loadJob by remember { mutableStateOf<Job?>(null) }
    val activeAttempt = remember { AtomicReference<AtomicBoolean?>(null) }

    fun cancelLoadIfRunning() {
        activeAttempt.getAndSet(null)?.set(false)
        loadJob?.cancel()
        loadJob = null
    }

    AnimatedAlertDialog(
        visible,
        onDismissRequest = {
            cancelLoadIfRunning()
            onLoaded()
        },
        enableDismiss = cancellable,
        inlineDesktop = inlineDesktop,
        onDismissStarted = ::cancelLoadIfRunning,
    ) { dismiss ->
        var cancel by remember { mutableStateOf(false) }
        var localFailure by remember { mutableStateOf<ConnectionFailure?>(null) }
        val callbackScope = rememberCoroutineScope()
        val attempt = remember { AtomicBoolean(true) }
        val currentVisible by rememberUpdatedState(visible)

        DisposableEffect(Unit) {
            activeAttempt.set(attempt)
            onDispose {
                attempt.set(false)
                activeAttempt.compareAndSet(attempt, null)
            }
        }

        fun dismissAndCancel() {
            cancelLoadIfRunning()
            dismiss()
        }

        LaunchedEffect(Unit) {
            val context = object : LoadingContext {
                override fun message(str: String) {
                    callbackScope.launch(Dispatchers.Main.immediate) {
                        if (attempt.get() && currentVisible) loadingMessage = str
                    }
                }

                override fun failure(failure: ConnectionFailure) {
                    callbackScope.launch(Dispatchers.Main.immediate) {
                        if (attempt.get() && currentVisible) localFailure = failure
                    }
                }
            }
            val job = launch(Dispatchers.IO) {
                try {
                    val result = loadContent(context)
                    withContext(Dispatchers.Main.immediate) {
                        if (!attempt.get() || !currentVisible) return@withContext
                        when (result) {
                            true -> {
                                attempt.set(false)
                                loadingMessage = ""
                                onLoadingFinished()
                                dismiss()
                            }
                            false -> cancel = true
                            null -> Unit
                        }
                    }
                } catch (_: CancellationException) {
                    // 用户关闭对话框或组合销毁：中止后续进房/开房逻辑。
                }
            }
            loadJob = job
            job.join()
        }

        val failure = localFailure ?: externalFailure
        if (cancel && failure != null && failureContent != null) {
            failureContent(failure, ::dismissAndCancel)
        } else if (!cancel && waitingContent != null) {
            waitingContent(::dismissAndCancel)
        } else BorderCard(
            modifier = Modifier
                .fillMaxWidth(0.72f)
                .widthIn(min = 300.dp, max = 500.dp)
                .wrapContentHeight(),
            backgroundColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                // 可取消时点关闭必须走 dismissAndCancel，在退出动画开始前就掐断 IO 协程
                if (cancellable || cancel) {
                    ExitButton(::dismissAndCancel)
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 22.dp, vertical = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.Start
                ) {
                    val text = loadingMessage.ifBlank {
                        if (cancel) "Loading failed" else "Loading..."
                    }
                    val structuredMessage = remember(text) { text.toStructuredLoadingMessage() }

                    if (structuredMessage != null && !cancel) {
                        StructuredLoadingContent(
                            message = structuredMessage,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = if (cancellable) 36.dp else 0.dp)
                        )
                    } else {
                        Text(
                            text,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(end = if (cancellable || cancel) 36.dp else 0.dp),
                            color = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = "tnum"
                            ),
                            textAlign = TextAlign.Start,
                            minLines = 2,
                            maxLines = if (cancel) Int.MAX_VALUE else 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (showMemoryUsage) {
                        MemoryUsagePanel(compact = true)
                    }

                    if (showProtectedModHint && !cancel) {
                        ProtectedModLoadNotice(loadingText = text)
                    }

                    if (enableAnimation && !cancel) {
                        UiLinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceContainer
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun StructuredLoadingContent(
    message: StructuredLoadingMessage,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier
                .width(4.dp)
                .height(48.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.primary)
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                message.stageLabel(),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Text(
                message.detail ?: message.stage,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                minLines = 2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        Text(
            message.count,
            modifier = Modifier
                .widthIn(min = 58.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f))
                .padding(horizontal = 10.dp, vertical = 7.dp),
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum"
            ),
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Clip
        )
    }
}

internal fun String.toStructuredLoadingMessage(): StructuredLoadingMessage? {
    val text = trim()
    if (!text.startsWith("Loading ", ignoreCase = true)) return null

    val separator = " - "
    val separatorIndex = text.indexOf(separator)
    if (separatorIndex < 0) return null

    val stage = text.substring("Loading ".length, separatorIndex).trim()
    if (stage.isBlank()) return null

    val countAndDetail = text.substring(separatorIndex + separator.length).trim()
    val count = countAndDetail.takeWhile { it.isDigit() }
    if (count.isBlank()) return null

    val detail = countAndDetail
        .drop(count.length)
        .trim()
        .removeSurrounding("(", ")")
        .trim()
        .takeIf { it.isNotBlank() }

    return StructuredLoadingMessage(stage, count, detail)
}

@Composable
fun ProtectedModLoadNotice(
    loadingText: String,
    darkSplash: Boolean = false,
) = ProtectedModLoadNotice(loadingText, loadingProtectedModNames, darkSplash)

@Composable
internal fun ProtectedModLoadNotice(
    loadingText: String,
    names: List<String>,
    darkSplash: Boolean = false,
) {
    if (names.isEmpty()) return

    val current = names.firstOrNull { it.matchesProtectedModName(loadingText) }
    val message = if (current != null || names.size == 1) {
        readI18n("mod.protectedLoadHint", I18nType.RWPP, current ?: names.first())
    } else {
        readI18n("mod.protectedLoadHintMany", I18nType.RWPP, names.joinToString(", "))
    }

    val containerColor = if (darkSplash) {
        Color(0xCC3D3428)
    } else {
        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.72f)
    }
    val borderColor = if (darkSplash) {
        Color(0xB3E6A85C)
    } else {
        MaterialTheme.colorScheme.tertiary.copy(alpha = 0.42f)
    }
    val contentColor = if (darkSplash) {
        Color(0xFFFFF1DC)
    } else {
        MaterialTheme.colorScheme.onTertiaryContainer
    }
    val iconColor = if (darkSplash) {
        Color(0xFFE6A85C)
    } else {
        MaterialTheme.colorScheme.tertiary
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                Icons.Default.Info,
                contentDescription = null,
                modifier = Modifier.size(18.dp).padding(top = 1.dp),
                tint = iconColor
            )
            Text(
                message,
                color = contentColor,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                textAlign = TextAlign.Start,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun String.matchesProtectedModName(loadingText: String): Boolean {
    if (isBlank() || loadingText.isBlank()) return false
    if (loadingText.contains(this, ignoreCase = true)) return true
    val head = substringBefore('|').trim()
    return head.length >= 2 && loadingText.contains(head, ignoreCase = true)
}

internal fun StructuredLoadingMessage.stageLabel(): String {
    return when (stage.lowercase()) {
        "units" -> readI18n("mod.loadingUnits")
        "mod", "mods" -> readI18n("mod.loadingMods")
        else -> readI18n("mod.loadingStage", I18nType.RWPP, stage)
    }
}
