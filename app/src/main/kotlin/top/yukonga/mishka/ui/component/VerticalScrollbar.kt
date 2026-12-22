package top.yukonga.mishka.ui.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// 与编辑配置页（scripta CodeEditor 的 ScrollbarOverlay）同款：只画 thumb 不画轨道，贴右缘
// 4dp、宽 5dp、最小高 48dp、半透明中性灰（深浅底通用）；滚动时淡入（100ms），
// 静止 1.2s 后淡出（300ms）——编辑器「沿触发显示、到点隐去」的状态机。
private val THUMB_WIDTH = 5.dp
private val THUMB_EDGE_MARGIN = 4.dp
private val THUMB_MIN_HEIGHT = 48.dp
private val THUMB_COLOR = Color(0x66808080)
private const val FADE_IN_MS = 100
private const val FADE_IDLE_MS = 1_200
private const val FADE_OUT_MS = 300

/**
 * 给可上下滑动的区域在右缘画一条编辑配置页同款滚动条：只有 thumb、没有轨道；
 * 内容没溢出时不画，滚动中可见、停手 1.2s 后淡出。只是绘制提示，不拦截手势；
 * 放在 `verticalScroll` 之前或 LazyColumn 的 modifier 链里即可（画在滚动内容之上、
 * 且不随内容一起滚动）。
 */
@Composable
fun Modifier.verticalScrollbar(state: ScrollState): Modifier {
    val alpha = rememberScrollbarThumbAlpha(state.isScrollInProgress)
    return drawWithContent {
        drawContent()
        if (state.maxValue <= 0 || state.maxValue == Int.MAX_VALUE) return@drawWithContent
        drawScrollbarThumb(
            viewportHeight = size.height,
            contentHeight = size.height + state.maxValue.toFloat(),
            scrollPx = state.value.toFloat(),
            alpha = alpha.value,
        )
    }
}

/**
 * `Column` 等普通滚动容器的一行写法：内部记住 [ScrollState] 并同时挂上滚动与右侧滚动条。
 * 只适合不需要从外部驱动滚动状态的场景；拖拽排序等要拿状态的容器仍用带 state 的两个版本。
 *
 * 滚动内容右侧统一留 [SCROLLBAR_GUTTER] 间隔：滑块贴在容器最右缘，行尾的删除 / 编辑
 * 按钮让到间隔左侧，不再被滑块压住（需要外部驱动状态的容器同样按这个间隔留白）。
 */
@Composable
fun Modifier.verticalScrollWithScrollbar(): Modifier {
    val state = rememberScrollState()
    return this.verticalScrollbar(state).verticalScroll(state).padding(end = SCROLLBAR_GUTTER)
}

/** 滚动条占用的右侧间隔：带行尾按钮的滚动内容应让出这段宽度，避免与滑块重叠。 */
val SCROLLBAR_GUTTER = 8.dp

/** [LazyListState] 版：用可见项的平均高度估算总高度，列表项高度不一致时滑块位置是近似值。 */
@Composable
fun Modifier.verticalScrollbar(state: LazyListState): Modifier {
    val alpha = rememberScrollbarThumbAlpha(state.isScrollInProgress)
    return drawWithContent {
        drawContent()
        val layoutInfo = state.layoutInfo
        val visibleItems = layoutInfo.visibleItemsInfo
        if (visibleItems.isEmpty() || layoutInfo.totalItemsCount <= 0) return@drawWithContent
        val viewportHeight = (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset).toFloat()
        if (viewportHeight <= 0f) return@drawWithContent
        val visibleHeight = visibleItems.sumOf { it.size }.toFloat()
        if (visibleHeight <= 0f) return@drawWithContent
        val averageItemHeight = visibleHeight / visibleItems.size
        if (averageItemHeight <= 0f) return@drawWithContent
        val contentHeight = averageItemHeight * layoutInfo.totalItemsCount
        if (contentHeight <= viewportHeight) return@drawWithContent
        val first = visibleItems.first()
        val scrolled = (first.index * averageItemHeight - first.offset).coerceAtLeast(0f)
        drawScrollbarThumb(
            viewportHeight = viewportHeight,
            contentHeight = contentHeight,
            scrollPx = scrolled,
            alpha = alpha.value,
        )
    }
}

/** [LazyGridState] 版：与 [LazyListState] 版同一算法，按可见网格项的平均高度估算总高度。 */
@Composable
fun Modifier.verticalScrollbar(state: LazyGridState): Modifier {
    val alpha = rememberScrollbarThumbAlpha(state.isScrollInProgress)
    return drawWithContent {
        drawContent()
        val layoutInfo = state.layoutInfo
        val visibleItems = layoutInfo.visibleItemsInfo
        if (visibleItems.isEmpty() || layoutInfo.totalItemsCount <= 0) return@drawWithContent
        val viewportHeight = (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset).toFloat()
        if (viewportHeight <= 0f) return@drawWithContent
        val visibleHeight = visibleItems.sumOf { it.size.height }.toFloat()
        if (visibleHeight <= 0f) return@drawWithContent
        val lines = layoutInfo.visibleItemsInfo.map { it.row }.distinct().size.coerceAtLeast(1)
        val averageLineHeight = visibleHeight / lines
        if (averageLineHeight <= 0f) return@drawWithContent
        // 网格总行数按「总项数 / 可见列数」向上取整估算
        val totalLines = visibleItems.first().let {
            val columns = visibleItems.groupBy { item -> item.row }.maxOfOrNull { group -> group.value.size } ?: 1
            (layoutInfo.totalItemsCount + columns - 1) / columns
        }
        if (totalLines <= 0) return@drawWithContent
        val contentHeight = averageLineHeight * totalLines
        if (contentHeight <= viewportHeight) return@drawWithContent
        val first = visibleItems.first()
        val scrolled = (first.row * averageLineHeight - first.offset.y).coerceAtLeast(0f)
        drawScrollbarThumb(
            viewportHeight = viewportHeight,
            contentHeight = contentHeight,
            scrollPx = scrolled,
            alpha = alpha.value,
        )
    }
}

/**
 * 滚动条显隐状态机（编辑器同款时序）：滚动中 100ms 淡入，停手 1.2s 后 300ms 淡出。
 * 只在滚动起停时重组（读 [scrolling]），淡入淡出过程读 [Animatable.value] 走绘制阶段，
 * 不触发重组。
 */
@Composable
private fun rememberScrollbarThumbAlpha(scrolling: Boolean): Animatable<Float, AnimationVector1D> {
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(scrolling) {
        if (scrolling) {
            alpha.animateTo(1f, tween(FADE_IN_MS))
        } else {
            delay(FADE_IDLE_MS.toLong())
            alpha.animateTo(0f, tween(FADE_OUT_MS))
        }
    }
    return alpha
}

/** 编辑器同款 thumb 几何：比例高按 [THUMB_MIN_HEIGHT] 托底，贴右缘 [THUMB_EDGE_MARGIN]。 */
private fun DrawScope.drawScrollbarThumb(
    viewportHeight: Float,
    contentHeight: Float,
    scrollPx: Float,
    alpha: Float,
) {
    if (alpha <= 0f || viewportHeight <= 0f || contentHeight <= viewportHeight) return
    val thumbHeight = (viewportHeight * viewportHeight / contentHeight)
        .coerceAtLeast(THUMB_MIN_HEIGHT.toPx())
        .coerceAtMost(viewportHeight)
    if (viewportHeight - thumbHeight <= 0f) return
    val progress = (scrollPx / (contentHeight - viewportHeight)).coerceIn(0f, 1f)
    val thumbTop = (viewportHeight - thumbHeight) * progress
    val width = THUMB_WIDTH.toPx()
    drawRoundRect(
        color = THUMB_COLOR,
        topLeft = Offset(size.width - width - THUMB_EDGE_MARGIN.toPx(), thumbTop),
        size = Size(width, thumbHeight),
        cornerRadius = CornerRadius(width / 2f, width / 2f),
        alpha = alpha,
    )
}
