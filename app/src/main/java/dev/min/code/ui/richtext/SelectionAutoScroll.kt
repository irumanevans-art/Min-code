package dev.min.code.ui.richtext

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive

/** 当前子树是否已经处于外层统一 [AutoScrollSelectionContainer] 中，避免嵌套局部 SelectionContainer 割裂跨条选区。 */
internal val LocalInSelectionScope = staticCompositionLocalOf { false }

/**
 * 参与外层统一选区；独立使用（没有外层 [AutoScrollSelectionContainer]）时自动降级为局部 [SelectionContainer]。
 */
@Composable
internal fun SelectableScope(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (LocalInSelectionScope.current) {
        content()
    } else {
        SelectionContainer(modifier = modifier) {
            CompositionLocalProvider(LocalInSelectionScope provides true, content = content)
        }
    }
}

/** 选区安全可视区间 `[safeTop, safeBottom]`：扣掉上下悬浮栏并各向内留出边缘触发热区。 */
internal data class EdgeScrollBounds(
    val safeTop: Float,
    val safeBottom: Float,
    val effectiveZone: Float,
)

/**
 * 计算避开顶部/底部悬浮铬件后的选区自动滚动安全边界。
 *
 * 小屏、分屏或软键盘弹起时，单侧热区自动收敛至可用高度的 35%，保证上下热区永不重叠。
 */
internal fun computeSafeEdgeBounds(
    containerHeightPx: Float,
    topInsetPx: Float,
    bottomInsetPx: Float,
    edgeZonePx: Float,
): EdgeScrollBounds {
    if (containerHeightPx <= 0f) return EdgeScrollBounds(0f, 0f, 0f)
    val clampedTopInset = topInsetPx.coerceIn(0f, containerHeightPx * 0.45f)
    val clampedBottomInset = bottomInsetPx.coerceIn(0f, containerHeightPx * 0.45f)
    val usable = (containerHeightPx - clampedTopInset - clampedBottomInset).coerceAtLeast(0f)
    val effectiveZone = edgeZonePx.coerceIn(0f, usable * 0.35f)
    val safeTop = clampedTopInset + effectiveZone
    val safeBottom = (containerHeightPx - clampedBottomInset - effectiveZone).coerceAtLeast(safeTop)
    return EdgeScrollBounds(safeTop = safeTop, safeBottom = safeBottom, effectiveZone = effectiveZone)
}

/**
 * 根据指针 Y 坐标计算边缘自动滚动速度（px/s）。
 *
 * - 位于 `[safeTop, safeBottom]` 安全区内部返回 `0f`；
 * - 进入底部热区返回正值（内容向上滚，继续选中下方超屏文字）；
 * - 进入顶部热区返回负值（内容向下滚，继续选中上方超屏文字）；
 * - 越靠近外缘（或拖入底栏 / 屏外）速度按二次曲线从 18% 平滑递增至 100%，兼顾逐行精控与快速跨屏扫选。
 */
internal fun computeEdgeScrollVelocityPxPerSec(
    pointerY: Float,
    containerHeightPx: Float,
    topInsetPx: Float,
    bottomInsetPx: Float,
    edgeZonePx: Float,
    maxSpeedPxPerSec: Float,
): Float {
    if (containerHeightPx <= 0f || edgeZonePx <= 0f || maxSpeedPxPerSec <= 0f) return 0f
    val bounds = computeSafeEdgeBounds(containerHeightPx, topInsetPx, bottomInsetPx, edgeZonePx)
    if (bounds.effectiveZone <= 0f) return 0f
    return when {
        pointerY > bounds.safeBottom -> {
            val depth = ((pointerY - bounds.safeBottom) / bounds.effectiveZone).coerceIn(0f, 1.5f)
            val t = depth / 1.5f
            maxSpeedPxPerSec * (0.18f + 0.82f * t * t)
        }
        pointerY < bounds.safeTop -> {
            val depth = ((bounds.safeTop - pointerY) / bounds.effectiveZone).coerceIn(0f, 1.5f)
            val t = depth / 1.5f
            -maxSpeedPxPerSec * (0.18f + 0.82f * t * t)
        }
        else -> 0f
    }
}

/**
 * 面向选区拖拽的 [BringIntoViewSpec]：
 * - 让 Compose 1.12 内置的 `SelectionManager.bringDraggedPositionIntoView()` 感知悬浮顶栏/输入栏与边缘热区，
 *   拖水滴手柄或长按拖拽靠近底栏 64 dp 时立即开始滚屏，而不是等手指撞到物理屏幕底部才动；
 * - 使用短时线性动画避免连续拖拽时弹簧过冲抖动。
 */
@OptIn(ExperimentalFoundationApi::class)
internal class EdgeInsetBringIntoViewSpec(
    private val topInsetPx: () -> Float,
    private val bottomInsetPx: () -> Float,
    private val edgeZonePx: Float,
    private val onEdgeTriggered: ((direction: Int) -> Unit)? = null,
) : BringIntoViewSpec {

    override val scrollAnimationSpec: AnimationSpec<Float> =
        tween(durationMillis = 75, easing = LinearEasing)

    override fun calculateScrollDistance(
        offset: Float,
        size: Float,
        containerSize: Float,
    ): Float {
        if (containerSize <= 0f) return 0f
        val bounds = computeSafeEdgeBounds(
            containerHeightPx = containerSize,
            topInsetPx = topInsetPx(),
            bottomInsetPx = bottomInsetPx(),
            edgeZonePx = edgeZonePx,
        )
        val trailingEdge = offset + size
        return when {
            offset < bounds.safeTop && trailingEdge > bounds.safeBottom -> 0f
            trailingEdge > bounds.safeBottom -> {
                onEdgeTriggered?.invoke(1)
                trailingEdge - bounds.safeBottom
            }
            offset < bounds.safeTop -> {
                onEdgeTriggered?.invoke(-1)
                offset - bounds.safeTop
            }
            else -> 0f
        }
    }
}

/**
 * 支持「边缘自动滚动 + 跨条目/跨屏连选」的统一选区容器。
 *
 * 组合两层机制，覆盖 Android 两种选字手势：
 * 1. **水滴手柄拖拽**：通过 [LocalBringIntoViewSpec] 注入 [EdgeInsetBringIntoViewSpec]，配合 Compose Foundation
 *    自带的 `PinnableContainer` 钉住起止条目与 `bringDraggedPositionIntoView`，拖至上下悬浮栏边缘 64 dp 内即持续平滑滚屏；
 * 2. **长按后直接拖到屏幕底部/顶部不松手**：在 `PointerEventPass.Initial` 非侵入监听手指 Y 坐标，仅当本次触摸期间
 *    选区发生真实变化（绝不干扰正常单指滑屏）时启动按帧 `withFrameNanos` 持续滚屏，手指停在底边不动也会匀速/加速向上滚。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AutoScrollSelectionContainer(
    scrollableState: ScrollableState,
    modifier: Modifier = Modifier,
    topInsetPx: () -> Float = { 0f },
    bottomInsetPx: () -> Float = { 0f },
    edgeZone: Dp = 64.dp,
    maxSpeed: Dp = 840.dp,
    resetKey: Any? = Unit,
    onAutoScroll: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val edgeZonePx = with(density) { edgeZone.toPx() }
    val maxSpeedPxPerSec = with(density) { maxSpeed.toPx() }
    val latestTopInset by rememberUpdatedState(topInsetPx)
    val latestBottomInset by rememberUpdatedState(bottomInsetPx)
    val latestOnAutoScroll by rememberUpdatedState(onAutoScroll)

    val selectionState = remember { SelectionState() }
    LaunchedEffect(resetKey) {
        selectionState.clear()
    }

    var containerHeightPx by remember { mutableFloatStateOf(0f) }
    var pointerDown by remember { mutableStateOf(false) }
    var pointerY by remember { mutableFloatStateOf(Float.NaN) }
    var dragSelectionArmed by remember { mutableStateOf(false) }

    // 只有当「手指正按着」且「本次触摸期间选区真的发生变化」时才武装持续滚屏：
    // 这样即使屏幕上已有选区，用户单指正常上下划动列表也绝不会误触发边缘自动滚。
    LaunchedEffect(selectionState) {
        var previous = selectionState.selectedTexts
        snapshotFlow { selectionState.selectedTexts }.collect { current ->
            if (current != previous && current.isNotEmpty() && pointerDown) {
                dragSelectionArmed = true
            }
            if (current.isEmpty()) {
                dragSelectionArmed = false
            }
            previous = current
        }
    }

    // 长按选字并停在顶部/底部热区时，按屏幕刷新率连续调用 scrollBy 滚动容器
    LaunchedEffect(scrollableState, pointerDown, dragSelectionArmed, edgeZonePx, maxSpeedPxPerSec) {
        if (!pointerDown || !dragSelectionArmed) return@LaunchedEffect
        var lastFrameNanos = 0L
        var pendingDeltaPx = 0f
        while (isActive && pointerDown && dragSelectionArmed) {
            withFrameNanos { frameNanos ->
                val dtSec = if (lastFrameNanos == 0L) {
                    0f
                } else {
                    ((frameNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                }
                lastFrameNanos = frameNanos
                val y = pointerY
                pendingDeltaPx = if (dtSec > 0f && !y.isNaN()) {
                    computeEdgeScrollVelocityPxPerSec(
                        pointerY = y,
                        containerHeightPx = containerHeightPx,
                        topInsetPx = latestTopInset(),
                        bottomInsetPx = latestBottomInset(),
                        edgeZonePx = edgeZonePx,
                        maxSpeedPxPerSec = maxSpeedPxPerSec,
                    ) * dtSec
                } else {
                    0f
                }
            }
            val delta = pendingDeltaPx
            if (delta != 0f) {
                val canScroll = if (delta > 0f) scrollableState.canScrollForward else scrollableState.canScrollBackward
                if (canScroll) {
                    latestOnAutoScroll?.invoke()
                    scrollableState.scrollBy(delta)
                }
            }
        }
    }

    val bringIntoViewSpec = remember(edgeZonePx) {
        EdgeInsetBringIntoViewSpec(
            topInsetPx = { latestTopInset() },
            bottomInsetPx = { latestBottomInset() },
            edgeZonePx = edgeZonePx,
            onEdgeTriggered = {
                if (selectionState.selectedTexts.isNotEmpty()) {
                    latestOnAutoScroll?.invoke()
                    if (pointerDown) dragSelectionArmed = true
                }
            },
        )
    }

    SelectionContainer(
        state = selectionState,
        modifier = modifier
            .onSizeChanged { containerHeightPx = it.height.toFloat() }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val active = event.changes.firstOrNull { it.pressed }
                        if (active != null) {
                            if (!pointerDown) {
                                dragSelectionArmed = false
                            }
                            pointerDown = true
                            pointerY = active.position.y
                        } else {
                            pointerDown = false
                            pointerY = Float.NaN
                            dragSelectionArmed = false
                        }
                    }
                }
            },
    ) {
        CompositionLocalProvider(
            LocalInSelectionScope provides true,
            LocalBringIntoViewSpec provides bringIntoViewSpec,
            content = content,
        )
    }
}
