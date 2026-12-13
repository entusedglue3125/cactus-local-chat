package com.cactus.localchat.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.cactus.localchat.ui.theme.CactusColors
import com.cactus.localchat.ui.theme.CactusMotion

/**
 * Draws a crisp 1px specular border around [shape] with an accented top highlight
 * (`rgba(255, 255, 255, 0.08)` by default) so elevated monochrome surfaces have depth
 * without heavy drop shadows or render-pass blur overhead.
 */
fun Modifier.specularCardBorder(
    shape: Shape = RoundedCornerShape(14.dp),
    topHighlightAlpha: Float = 0.08f,
    sideAlpha: Float = 0.04f,
    strokeWidth: Dp = 1.dp,
): Modifier = drawWithContent {
    drawContent()
    val strokePx = strokeWidth.toPx()
    val brush = Brush.verticalGradient(
        0.0f to Color.White.copy(alpha = topHighlightAlpha),
        0.35f to Color.White.copy(alpha = sideAlpha),
        1.0f to Color.White.copy(alpha = sideAlpha * 0.6f),
    )
    when (val outline = shape.createOutline(size, layoutDirection, this)) {
        is Outline.Rounded -> {
            val radius = outline.roundRect.topLeftCornerRadius
            drawRoundRect(
                brush = brush,
                cornerRadius = CornerRadius(radius.x, radius.y),
                style = Stroke(width = strokePx),
            )
        }
        is Outline.Rectangle -> {
            drawRect(
                brush = brush,
                style = Stroke(width = strokePx),
            )
        }
        is Outline.Generic -> {
            drawPath(
                path = outline.path,
                brush = brush,
                style = Stroke(width = strokePx),
            )
        }
    }
}

/**
 * Scales down to [pressedScale] (`0.96x`) via GPU-composited `graphicsLayer` with
 * damped spring physics and triggers a subtle light haptic tap on press.
 */
fun Modifier.tactileSquish(
    interactionSource: InteractionSource,
    pressedScale: Float = CactusMotion.PressedScale,
    enableHaptic: Boolean = true,
): Modifier = composed {
    val isPressed by interactionSource.collectIsPressedAsState()
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(isPressed, enableHaptic) {
        if (isPressed && enableHaptic) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }
    val scale by animateFloatAsState(
        targetValue = if (isPressed) pressedScale else 1f,
        animationSpec = CactusMotion.uiSpring(),
        label = "tactile_squish_scale",
    )
    graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Odometer-style vertical rolling digit counter for live `tok/s`, `TTFT`, thermal, and RAM
 * telemetry. Child characters clear accessibility semantics and expose [text] at the container
 * level so screen readers and UI tests match the full telemetry string cleanly.
 */
@Composable
fun OdometerText(
    text: String,
    style: TextStyle = MaterialTheme.typography.labelMedium,
    color: Color = style.color,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.semantics(mergeDescendants = false) {
            this.text = AnnotatedString(text)
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        text.forEachIndexed { index, ch ->
            if (ch.isDigit()) {
                AnimatedContent(
                    targetState = ch,
                    transitionSpec = {
                        val goingUp = targetState >= initialState
                        val enter = slideInVertically(
                            animationSpec = tween(durationMillis = 160),
                            initialOffsetY = { if (goingUp) it / 2 else -it / 2 },
                        ) + fadeIn(animationSpec = tween(durationMillis = 120))
                        val exit = slideOutVertically(
                            animationSpec = tween(durationMillis = 140),
                            targetOffsetY = { if (goingUp) -it / 2 else it / 2 },
                        ) + fadeOut(animationSpec = tween(durationMillis = 100))
                        (enter togetherWith exit).using(SizeTransform(clip = false))
                    },
                    label = "odometer_digit_$index",
                ) { digit ->
                    Text(
                        text = digit.toString(),
                        style = style,
                        color = color,
                        maxLines = 1,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            } else {
                Text(
                    text = ch.toString(),
                    style = style,
                    color = color,
                    maxLines = 1,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }
    }
}

/**
 * Pre-first-token breathing indicator displayed during prompt prefill before token 1 arrives.
 * Uses only GPU-composited `graphicsLayer` alpha/scale pulsing and hairline translation.
 */
@Composable
fun BreathingInferenceIndicator(
    label: String = "Prefilling context...",
    modifier: Modifier = Modifier,
) {
    val infiniteTransition = rememberInfiniteTransition(label = "breathing_prefill")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "breathing_dot_pulse",
    )
    val shimmerFraction by infiniteTransition.animateFloat(
        initialValue = -0.3f,
        targetValue = 1.3f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1350, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "prefill_shimmer",
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .graphicsLayer {
                        alpha = pulse
                        val s = 0.85f + 0.25f * pulse
                        scaleX = s
                        scaleY = s
                    }
                    .clip(CircleShape)
                    .background(CactusColors.Primary),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = CactusColors.OnSurfaceVariant,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth(0.55f)
                .height(2.dp)
                .clip(RoundedCornerShape(1.dp))
                .background(CactusColors.Outline.copy(alpha = 0.5f))
                .drawWithContent {
                    drawContent()
                    val bandWidth = size.width * 0.42f
                    val startX = shimmerFraction * size.width - bandWidth * 0.5f
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(
                                Color.Transparent,
                                CactusColors.Primary.copy(alpha = 0.55f),
                                Color.Transparent,
                            ),
                            startX = startX,
                            endX = startX + bandWidth,
                        ),
                    )
                },
        )
    }
}

/**
 * Token-by-token 80ms opacity fade (0 -> 1) + subtle 3px vertical lift on newly streamed text
 * segments while keeping previously completed lines completely stationary.
 */
@Composable
fun StreamingChunkFadeText(
    content: String,
    isStreaming: Boolean,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = CactusColors.OnBackground,
    modifier: Modifier = Modifier,
) {
    val liftPx = with(LocalDensity.current) { 3.dp.toPx() }
    val prevLenState = remember { androidx.compose.runtime.mutableIntStateOf(content.length) }
    val chunkStart = remember(content, isStreaming) {
        if (!isStreaming) {
            content.length
        } else {
            val prev = prevLenState.intValue.coerceIn(0, content.length)
            prevLenState.intValue = content.length
            prev
        }
    }
    val chunkAlpha = remember { Animatable(1f) }
    val chunkOffsetY = remember { Animatable(0f) }

    LaunchedEffect(content.length, isStreaming) {
        if (isStreaming && content.isNotEmpty()) {
            chunkAlpha.snapTo(0f)
            chunkAlpha.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = CactusMotion.TokenFadeMs),
            )
        } else {
            chunkAlpha.snapTo(1f)
        }
    }

    LaunchedEffect(content.length, isStreaming) {
        if (isStreaming && content.isNotEmpty()) {
            chunkOffsetY.snapTo(liftPx)
            chunkOffsetY.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = CactusMotion.TokenFadeMs),
            )
        } else {
            chunkOffsetY.snapTo(0f)
        }
    }

    if (!isStreaming) {
        Text(
            text = content,
            style = style,
            color = color,
            modifier = modifier,
        )
    } else {
        val lastBreak = content.lastIndexOf('\n')
        val staticBlock = if (lastBreak >= 0) content.substring(0, lastBreak) else ""
        val activeLineStart = if (lastBreak >= 0) lastBreak + 1 else 0
        val activeLine = content.substring(activeLineStart)
        val localSplit = (chunkStart - activeLineStart).coerceIn(0, activeLine.length)

        Column(modifier = modifier) {
            if (staticBlock.isNotEmpty()) {
                Text(
                    text = staticBlock,
                    style = style,
                    color = color,
                )
            }
            if (activeLine.isNotEmpty()) {
                val inkText = buildAnnotatedString {
                    if (localSplit > 0) {
                        append(activeLine.substring(0, localSplit))
                    }
                    if (localSplit < activeLine.length) {
                        withStyle(SpanStyle(color = color.copy(alpha = chunkAlpha.value))) {
                            append(activeLine.substring(localSplit))
                        }
                    }
                }
                Text(
                    text = inkText,
                    style = style,
                    color = color,
                    modifier = Modifier.graphicsLayer {
                        translationY = chunkOffsetY.value
                    },
                )
            }
        }
    }
}

/**
 * Elastic continuous progress bar with subtle directional shimmer for weight warm-up into RAM.
 */
@Composable
fun ElasticModelLoadBar(
    label: String,
    progress: Float? = null,
    modifier: Modifier = Modifier,
) {
    val infiniteTransition = rememberInfiniteTransition(label = "model_load_shimmer")
    val sweep by infiniteTransition.animateFloat(
        initialValue = -0.35f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "model_load_sweep",
    )
    val animatedFill by animateFloatAsState(
        targetValue = progress?.coerceIn(0.05f, 1f) ?: 0.72f,
        animationSpec = spring(
            dampingRatio = CactusMotion.SpringDampingRatio,
            stiffness = CactusMotion.SpringStiffness,
        ),
        label = "elastic_load_fill",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(CactusColors.Surface)
            .specularCardBorder(RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = CactusColors.OnBackground,
            )
            if (progress != null) {
                Text(
                    text = "${(progress * 100f).toInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = CactusColors.OnSurfaceVariant,
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(CactusColors.SurfaceElevated),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(animatedFill)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(CactusColors.Primary.copy(alpha = 0.85f))
                    .drawWithContent {
                        drawContent()
                        val w = size.width * 0.45f
                        val x = sweep * size.width - w * 0.5f
                        drawRect(
                            brush = Brush.horizontalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    Color.White.copy(alpha = 0.5f),
                                    Color.Transparent,
                                ),
                                startX = x,
                                endX = x + w,
                            ),
                        )
                    },
            )
        }
    }
}
