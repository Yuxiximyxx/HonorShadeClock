package io.github.yuxiximyxx.shadeclock

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import dev.chrisbanes.haze.HazeProgressive
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 顶栏采样源：设置页骨架把「内容层」（滚动列）录进 [LayerBackdrop]
 * 后经此提供给顶栏玻璃钮。钮在录制层之外（Scaffold 顶栏），采样
 * 不包含任何玻璃层本身（规范 §6.2 红线）；为 null 时钮走非采样
 * 磨砂路径。v2.0.44 随顶栏规范化引入，配方与虎扑 TopBarGlassButton
 * 同源（同一玻璃语言：透镜常驻满格 + 按压增幅、高光 0.85、内阴影
 * 与投影随按压进度）。
 */
val LocalContentBackdrop = staticCompositionLocalOf<LayerBackdrop?> { null }

/**
 * 顶栏渐进模糊带（规范 §6.6，v2.0.44）：单个 haze 层，一条
 * verticalGradient 在带内 1→0 走完；带高 = 状态栏 + 标题区
 * （由 Scaffold 的 innerPadding 顶距给出），带外为零、无衰减
 * 尾；blurRadius 24dp、表面色 tint 0.32。强度由滚动驱动（调用
 * 方按滚动量 ÷ 标题区高度给 [progress]）：静止在顶部时整层不
 * 挂载、头部内容全锐利，滚上去才渐显——与星际 0.5.32 的新实现
 * 同口径。带不是玻璃层、不计两层上限；模糊源只有内容层，顶
 * 栏标题与玻璃钮画在带之上、不进模糊源。
 */
@Composable
fun TopProgressiveBlurBand(
    height: Dp,
    progress: Float,
    hazeState: HazeState,
    modifier: Modifier = Modifier,
) {
    val scheme = MiuixTheme.colorScheme
    val style = HazeStyle(
        backgroundColor = scheme.surface.copy(alpha = 0f),
        tints = listOf(HazeTint(scheme.surface.copy(alpha = 0.32f))),
        blurRadius = 24.dp,
    )
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .graphicsLayer { alpha = progress.coerceIn(0f, 1f) }
            .hazeEffect(state = hazeState, style = style) {
                progressive = HazeProgressive.verticalGradient(
                    startIntensity = 1f,
                    endIntensity = 0f,
                )
            },
    )
}

/**
 * 顶栏玻璃返回钮（规范 §6.1 / §7.3，v2.0.44）：钮体 48dp、图标
 * 24dp，落在 SmallTopAppBar 的 navigationIcon 槽位（与此前普通
 * IconButton 同一落点，标题排版与钮位零漂移）。
 *
 * - 采样可达（[LocalContentBackdrop] 非空）：真采样液态玻璃——
 *   只上透镜（常驻满格 24/24 + 色散，按压再增幅 +10/+14×p，
 *   与悬浮底栏药丸同一公式）、高光常驻 0.85、内阴影/投影随
 *   按压进度走；薄 veil 保图标对比。
 * - 采样不可达：非采样玻璃质感（§6.2）——磨砂渐变填充 + 高光
 *   渐变描边 + 投影，不做实色圆盘。
 * - 拖拽形变只作用于玻璃底板层（press/position 弹簧 ζ0.5/k300，
 *   原地绽放 1+4dp/高×p + 方向性拉伸封顶 4dp/高、无位移），
 *   图标是独立画在玻璃之上的静止层，拖拽全程零变化（与药丸
 *   「可见行画在药丸之上」同一原则）。位移超 touchSlop 视为
 *   拖动、不触发点击；无障碍 onClick 语义保留。
 */
@Composable
fun GlassBackButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GlassTopBarButton(
        icon = MiuixIcons.Back,
        contentDescription = "返回",
        onClick = onClick,
        modifier = modifier,
    )
}

@Composable
private fun GlassTopBarButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    backdrop: LayerBackdrop? = LocalContentBackdrop.current,
) {
    val scheme = MiuixTheme.colorScheme
    val dark = scheme.surfaceContainer.red < 0.5f
    val tint = scheme.onBackground
    val layoutDirection = LocalLayoutDirection.current

    val scope = rememberCoroutineScope()
    val press = remember { Animatable(0f) }
    val drag = remember { Animatable(Offset.Zero, Offset.VectorConverter) }

    val gesture = if (enabled) {
        Modifier.pointerInput(onClick) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                scope.launch {
                    press.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = 300f))
                }
                var dragged = false
                var canceled = false
                var released = false
                val slop = viewConfiguration.touchSlop
                while (!released) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val dx = change.position.x - down.position.x
                    val dy = change.position.y - down.position.y
                    if (dx * dx + dy * dy > slop * slop) dragged = true
                    scope.launch { drag.snapTo(Offset(dx, dy)) }
                    if (change.changedToUp()) {
                        released = true
                    } else if (!change.pressed && change.previousPressed) {
                        released = true
                        canceled = true
                    }
                }
                scope.launch {
                    press.animateTo(0f, spring(dampingRatio = 0.5f, stiffness = 300f))
                }
                scope.launch {
                    drag.animateTo(
                        Offset.Zero,
                        spring(dampingRatio = 0.5f, stiffness = 300f),
                    )
                }
                if (!canceled && !dragged) onClick()
            }
        }
    } else {
        Modifier
    }

    // 形变只喂玻璃底板层：整体绽放 + 沿拖动主导方向拉伸，锚定
    // 钮体中心原地发生、不带位移；图标层不参与（见下方静止层）。
    val deform: androidx.compose.ui.graphics.GraphicsLayerScope.() -> Unit = {
        val p = press.value
        val o = drag.value
        val hPx = size.height.coerceAtLeast(1f)
        val hDp = hPx.toDp()
        val bloom = 1f + (4.dp / hDp) * p
        val stretch = (max(abs(o.x), abs(o.y)) / hPx)
            .coerceIn(0f, 1f) * (4.dp / hDp) * p
        if (abs(o.x) >= abs(o.y)) {
            scaleX = bloom + stretch
            scaleY = bloom - stretch * 0.5f
        } else {
            scaleY = bloom + stretch
            scaleX = bloom - stretch * 0.5f
        }
    }

    Box(
        modifier = modifier
            .size(48.dp)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (enabled) onClick { onClick(); true }
            }
            .then(gesture),
        contentAlignment = Alignment.Center,
    ) {
        if (backdrop != null) {
            val veil = scheme.surface.copy(alpha = 0.20f)
            val rim = if (dark) {
                Color.White.copy(alpha = 0.16f)
            } else {
                Color.White.copy(alpha = 0.55f)
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .drawBackdrop(
                        backdrop = backdrop,
                        shape = { CircleShape },
                        effects = {
                            val p = press.value
                            lens(
                                refractionHeight = minOf(
                                    24.dp.toPx() + 10.dp.toPx() * p,
                                    size.minDimension / 2f,
                                ),
                                refractionAmount = minOf(
                                    24.dp.toPx() + 14.dp.toPx() * p,
                                    size.minDimension,
                                ),
                                chromaticAberration = true,
                            )
                        },
                        highlight = { Highlight(alpha = 0.85f) },
                        shadow = { Shadow(alpha = 0.25f + 0.75f * press.value) },
                        innerShadow = {
                            InnerShadow(
                                radius = 8.dp * (0.5f + 0.5f * press.value),
                                alpha = 0.5f + 0.5f * press.value,
                            )
                        },
                        layerBlock = deform,
                        onDrawSurface = {
                            drawRect(veil, alpha = 1f - 0.3f * press.value)
                        },
                    )
                    .border(1.dp, rim, CircleShape)
                    .clip(CircleShape),
            )
        } else {
            val fill = Brush.verticalGradient(
                listOf(
                    scheme.surfaceContainer.copy(alpha = if (dark) 0.58f else 0.52f),
                    scheme.surfaceContainer.copy(alpha = if (dark) 0.78f else 0.74f),
                ),
            )
            val rimBrush = Brush.verticalGradient(
                listOf(
                    if (dark) Color.White.copy(alpha = 0.30f)
                    else Color.White.copy(alpha = 0.90f),
                    if (dark) Color.White.copy(alpha = 0.08f)
                    else Color.Black.copy(alpha = 0.10f),
                ),
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer(deform)
                    .shadow(6.dp, CircleShape, clip = false)
                    .background(fill, CircleShape)
                    .border(1.dp, rimBrush, CircleShape)
                    .clip(CircleShape),
            )
        }
        // 图标静止层：独立于玻璃底板，不挂任何读 press/drag 的
        // 变换——拖拽全程图标位置与形状零变化。
        Box(
            Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (enabled) tint else tint.copy(alpha = 0.4f),
                modifier = Modifier
                    .size(24.dp)
                    .graphicsLayer {
                        if (layoutDirection == LayoutDirection.Rtl) scaleX = -1f
                    },
            )
        }
    }
}
