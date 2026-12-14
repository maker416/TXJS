/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.widget

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rwpp.core.MemoryUsage
import io.github.rwpp.i18n.I18nType
import io.github.rwpp.i18n.readI18n
import kotlin.math.roundToInt

private val reloadMotion = DialogMotion(
    fadeInSpec = tween(180, easing = LinearOutSlowInEasing),
    enter = slideInVertically(tween(310, easing = LinearOutSlowInEasing)) { it / 16 } +
        scaleIn(tween(310, easing = LinearOutSlowInEasing), initialScale = 0.96f),
    fadeOutSpec = tween(140),
    exit = scaleOut(tween(140), targetScale = 0.98f),
)

/** 完成由引擎事件驱动。保留同一转场直到淡出结束，连续重载可直接反向入场。 */
@Composable
fun ModReloadDialog(visible: Boolean, inlineDesktop: Boolean) {
    val animated = uiAnimationsEnabled()
    val visibility = remember(animated) { MutableTransitionState(!animated && visible) }
    visibility.targetState = visible
    if (!visible && (!animated || (visibility.isIdle && !visibility.currentState))) return
    if (!LocalDialogInteractive.current) return

    AnimatedTransitionDialogInternal(
        onDismissRequest = {},
        enableDismiss = false,
        contentAlignment = Alignment.Center,
        inlineDesktop = inlineDesktop,
        motion = reloadMotion,
        externalVisibility = visibility,
    ) {
        // 引擎在发出结束事件后立即清空加固名单，淡出时保留本轮提示以免卡片跳动。
        val names = loadingProtectedModNames
        var lastNames by remember { mutableStateOf(names) }
        if (visible) SideEffect { lastNames = names }
        val usage by memoryUsageSamples.collectAsState()
        ModReloadCard(loadingMessage, usage, if (visible) names else lastNames)
    }
}

@Composable
internal fun ModReloadCard(
    message: String,
    usage: MemoryUsage?,
    protectedNames: List<String> = emptyList(),
) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.background.luminance() < 0.5f
    val base = (if (dark) Color.Black else Color.White).copy(alpha = 0.60f).compositeOver(scheme.background)
    val accent = lerp(scheme.primary, scheme.onSurface, if (dark) 0.19f else 0.32f)
    val rim = remember(accent, scheme.onSurface) {
        Brush.linearGradient(
            listOf(accent.copy(alpha = 0.48f), scheme.onSurface.copy(alpha = 0.13f), accent.copy(alpha = 0.20f)),
        )
    }
    Surface(
        modifier = Modifier.padding(12.dp).widthIn(max = 568.dp).fillMaxWidth().testTag("mod-reload"),
        color = base,
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(1.dp, rim),
        shadowElevation = 16.dp,
    ) {
        BoxWithConstraints {
            val textWidth = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
            val compact = textWidth < 440.dp
            val summaryColumns = when {
                textWidth < 330.dp -> 1
                textWidth < 540.dp -> 2
                else -> 3
            }
            val inset = if (compact) 18.dp else 24.dp
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ReloadHeader(message, compact, accent)
                Column(
                    Modifier.padding(horizontal = inset).padding(top = 18.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    ReloadMemory(usage, compact, summaryColumns, accent)
                    ProtectedModLoadNotice(message, protectedNames)
                }
            }
        }
    }
}

@Composable
private fun ReloadHeader(message: String, compact: Boolean, accent: Color) {
    val progress = remember(message) { message.toStructuredLoadingMessage() }
    val stage = progress?.stageLabel() ?: readI18n("mod.reloading")
    val detail = if (progress == null) message.trim() else progress.detail.orEmpty()
    val scheme = MaterialTheme.colorScheme
    val phase = if (uiAnimationsEnabled()) {
        rememberInfiniteTransition(label = "Mod reload").animateFloat(
            initialValue = 0f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2400, easing = LinearEasing)),
            label = "Assembling layers",
        )
    } else null

    Row(
        modifier = Modifier.fillMaxWidth().drawWithCache {
            val glow = Brush.radialGradient(
                listOf(accent.copy(alpha = 0.16f), accent.copy(alpha = 0f)),
                center = Offset(60.dp.toPx(), size.height * 0.45f),
                radius = 220.dp.toPx(),
            )
            onDrawBehind { drawRect(glow) }
        }.padding(horizontal = if (compact) 14.dp else 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 18.dp),
    ) {
        ReloadLayers(accent, phase, Modifier.size(if (compact) 64.dp else 92.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stage, modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.headlineLarge,
                    fontSize = if (compact) 17.sp else 21.sp,
                    fontWeight = FontWeight.SemiBold, color = scheme.onSurface,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                if (progress != null) {
                    if (!compact) {
                        Text(
                            readI18n("mod.loadedCount"), style = MaterialTheme.typography.labelMedium,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        progress.count, color = accent,
                        style = MaterialTheme.typography.headlineLarge.copy(fontFeatureSettings = "tnum"),
                        fontSize = if (compact) 21.sp else 28.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
            if (detail.isNotBlank()) {
                Text(
                    detail, style = MaterialTheme.typography.bodyMedium, lineHeight = 19.sp,
                    color = scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    ReloadTrace(accent, phase)
}

// 保留采样前后的布局，未知的内存数据不绘制为 0%。
@Composable
private fun ReloadMemory(usage: MemoryUsage?, compact: Boolean, summaryColumns: Int, accent: Color) {
    val scheme = MaterialTheme.colorScheme
    val heap = usage?.heapUsageFraction
    val physical = usage?.physicalUsageFraction
    val unknown = readI18n("memory.unavailable")
    val heapColor = when {
        heap == null || heap < 0.8f -> accent
        heap >= 0.9f -> scheme.error
        else -> scheme.tertiary
    }
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(32.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        maxItemsInEachRow = if (compact) 1 else 2,
    ) {
        ReloadMeter(
            readI18n("memory.heapLabel"), usage?.heapUsedBytes, usage?.heapMaxBytes,
            heap, heapColor, Modifier.weight(1f),
        )
        ReloadMeter(
            readI18n("memory.physicalLabel"), usage?.physicalUsedBytes, usage?.totalPhysicalBytes,
            physical, lerp(accent, scheme.onSurface, 0.48f), Modifier.weight(1f),
        )
    }

    val caption = MaterialTheme.typography.bodySmall.copy(
        fontFeatureSettings = "tnum", color = scheme.onSurfaceVariant,
    )
    if (usage == null) {
        Text(readI18n("memory.sampling"), style = caption)
    } else {
        val resident = usage.processResidentBytes?.let(::formatMemoryBytes) ?: unknown
        val free = usage.availablePhysicalBytes?.takeIf { physical != null }?.let(::formatMemoryBytes)
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 32.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            maxItemsInEachRow = summaryColumns,
        ) {
            Text(readI18n("memory.residentLabel", I18nType.RWPP, resident), Modifier.weight(1f), style = caption)
            Text(readI18n("memory.availableLabel", I18nType.RWPP, free ?: unknown), Modifier.weight(1f), style = caption)
            usage.nativeHeapBytes?.let {
                Text(
                    readI18n("memory.nativeHeap", I18nType.RWPP, formatMemoryBytes(it)),
                    Modifier.weight(1f), style = caption,
                )
            }
        }
    }
    if (heap != null && heap >= 0.8f) {
        Text(
            readI18n(if (heap >= 0.9f) "memory.critical" else "memory.elevated"),
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold,
            color = heapColor,
        )
    }
}

@Composable
private fun ReloadMeter(
    title: String,
    used: Long?,
    total: Long?,
    fraction: Float?,
    color: Color,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val numberStyle = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
    val unknown = readI18n("memory.unavailable")
    val progress = animateUiFloatAsState(fraction ?: 0f, tween(300), label = title)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title, Modifier.weight(1f), color = scheme.onSurface,
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                fraction?.let { "${(it * 100).roundToInt()}%" } ?: "—",
                color = color, style = numberStyle, fontWeight = FontWeight.SemiBold,
            )
        }
        Box(
            Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                .background(scheme.onSurface.copy(alpha = 0.10f))
                .then(if (fraction != null) Modifier.progressSemantics(fraction) else Modifier)
                .drawBehind {
                    if (fraction != null) drawRoundRect(
                        color, size = size.copy(width = size.width * progress.value),
                        cornerRadius = CornerRadius(size.height / 2),
                    )
                },
        )
        Text(
            "${used?.let(::formatMemoryBytes) ?: unknown} / ${total?.let(::formatMemoryBytes) ?: unknown}",
            modifier = Modifier.fillMaxWidth(),
            style = numberStyle, color = scheme.onSurfaceVariant,
        )
    }
}
