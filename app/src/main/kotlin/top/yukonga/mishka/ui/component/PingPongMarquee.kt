package top.yukonga.mishka.ui.component

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Text
import kotlin.math.roundToInt

/** 溢出阈值（px）：mihomo_box 同款——差 2px 以内算放得下，不滚。 */
private const val OVERFLOW_EPSILON_PX = 2f

/** 滚动末尾留白：滚到底不贴边，对应 mihomo_box 的「溢出宽度 + 10px」。 */
private val TAIL_GAP = 10.dp

/**
 * 速度基准（dp/s）：单程时长 = clamp(溢出距离 / 28, 3.5s, 12s)。与 mihomo_box 的
 * `measureMarqueeText` 同一公式——速度大致恒定，位移越远滚得越久，长文本不闪、短文本不呆滞。
 */
private const val MARQUEE_SPEED_DP_PER_S = 28f
private const val MARQUEE_DURATION_MIN_S = 3.5f
private const val MARQUEE_DURATION_MAX_S = 12f
private const val MARQUEE_DURATION_DEFAULT_MS = 6_000

/**
 * [pingPongMarquee] 的度量状态：由 [rememberMarqueeState] 创建，把 Text 的 `onTextLayout`
 * 接到 [onTextLayout] 上即可。只在真实溢出时产生位移，放得下的文本不挂动画（对应
 * mihomo_box 只给挂了 `is-overflow` 的节点开动画的策略）。
 */
@Stable
class MarqueeState internal constructor(
    private val density: Density,
    private val textMeasurer: TextMeasurer,
) {

    /** 单程滚动位移（px，含末尾留白）；0 = 不滚 */
    var shiftPx by mutableIntStateOf(0)
        private set

    /** 单程时长（ms），随溢出距离变化保持恒速 */
    var durationMs by mutableIntStateOf(MARQUEE_DURATION_DEFAULT_MS)
        private set

    /** 是否溢出需要滚动 */
    val active: Boolean get() = shiftPx > 0

    internal fun onTextLayout(result: TextLayoutResult) {
        // 多行文本不参与（当前所有跑马灯都是单行）；放得下则撤掉位移
        if (result.lineCount > 1 || !result.hasVisualOverflow) {
            if (shiftPx != 0) shiftPx = 0
            return
        }
        val containerWidth = result.size.width
        if (containerWidth <= 0) return
        // 完整宽度必须无界重测：溢出布局上 getHorizontalPosition(text.length) 返回的是被夹到
        // 容器宽的值，位移会算成 0 / 算小——动画不启动或滚不到位，尾部直接缺字。layoutInput.style
        // 就是本次布局真正用的样式，用同一个 TextMeasurer 无界量一次，量到的才是真实文本宽。
        val fullWidth = textMeasurer.measure(
            text = result.layoutInput.text,
            style = result.layoutInput.style,
            constraints = Constraints(maxWidth = Constraints.Infinity),
            overflow = TextOverflow.Clip,
            softWrap = false,
            maxLines = 1,
        ).size.width
        val distancePx = fullWidth - containerWidth
        if (distancePx <= OVERFLOW_EPSILON_PX) {
            if (shiftPx != 0) shiftPx = 0
            return
        }
        val distanceDp = distancePx / density.density
        val newDurationMs = ((distanceDp / MARQUEE_SPEED_DP_PER_S)
            .coerceIn(MARQUEE_DURATION_MIN_S, MARQUEE_DURATION_MAX_S) * 1000)
            .roundToInt()
        val newShiftPx = (distancePx + with(density) { TAIL_GAP.toPx() }).roundToInt()
        if (shiftPx != newShiftPx) shiftPx = newShiftPx
        if (durationMs != newDurationMs) durationMs = newDurationMs
    }
}

/** 记住一份 [MarqueeState]，配合 [pingPongMarquee] 使用。 */
@Composable
fun rememberMarqueeState(): MarqueeState {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    return remember(density, textMeasurer) { MarqueeState(density, textMeasurer) }
}

/**
 * mihomo_box 同款长文本 ping-pong 滚动：文字在「原位 ↔ 原位−位移」之间 ease-in-out 来回平移、
 * 到头折返（区别于 `basicMarquee` 的单向卷动、到头瞬移回起点）。位移 = 溢出宽度 + 10px 留白，
 * 单程时长按恒速公式随距离缩放；RTL 下向反方向平移以露出被裁掉的尾部。
 *
 * [state] 不活跃（文字放得下）时原样返回，不挂任何动画——短文本不会拖慢列表滚动。
 *
 * @param initialDelayMillis 挂载后到开始滚动的等待，给异步落位的文本（如节点地址）留出稳定时间。
 */
@Composable
fun Modifier.pingPongMarquee(state: MarqueeState, initialDelayMillis: Int = 0): Modifier {
    if (!state.active) return this
    val shiftPx = state.shiftPx
    val durationMs = state.durationMs
    val sign = if (LocalLayoutDirection.current == LayoutDirection.Ltr) -1f else 1f
    var started by remember(initialDelayMillis) { mutableStateOf(initialDelayMillis <= 0) }
    LaunchedEffect(initialDelayMillis) {
        if (!started) {
            delay(initialDelayMillis.toLong())
            started = true
        }
    }
    if (!started) return this
    val transition = rememberInfiniteTransition(label = "pingPongMarquee")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = durationMs, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pingPongMarqueeProgress",
    )
    return graphicsLayer { translationX = sign * shiftPx * progress }
}

/**
 * 带 ping-pong 跑马灯的单行文字：放得下原样显示，溢出后左右来回滚动。
 *
 * `overflow` 按 [MarqueeState.active] 切换：滚动中用 `Clip`（省略号会把要滚的字在布局期就裁掉），
 * 未激活时退回 `Ellipsis`——即便度量失败也只会看到省略号，绝不会无声缺字。
 */
@Composable
fun PingPongMarqueeText(
    text: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    color: Color = Color.Unspecified,
    fontFamily: FontFamily? = null,
    initialDelayMillis: Int = 0,
) {
    val state = rememberMarqueeState()
    Text(
        text = text,
        modifier = modifier.then(Modifier.pingPongMarquee(state, initialDelayMillis)),
        fontSize = fontSize,
        fontWeight = fontWeight,
        color = color,
        fontFamily = fontFamily,
        maxLines = 1,
        softWrap = false,
        overflow = if (state.active) TextOverflow.Clip else TextOverflow.Ellipsis,
        onTextLayout = { state.onTextLayout(it) },
    )
}
