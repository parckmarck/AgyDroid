package io.evanescia.agydroid.core.designsystem

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private data class PetalSpec(
    val startXFrac: Float,
    val startYFrac: Float,
    val driftXFrac: Float,
    val driftYFrac: Float,
    val sizeDp: Float,
    val baseRotationDeg: Float,
    val spinDeg: Float,
    val alpha: Float,
    val useGoldTint: Boolean = false,
)

private val SplashPetals = listOf(
    PetalSpec(0.18f, 0.22f, 0.22f, 0.34f, 11f, 15f, 150f, 0.85f),
    PetalSpec(0.32f, 0.14f, 0.26f, 0.42f, 8.5f, 55f, 210f, 0.72f),
    PetalSpec(0.76f, 0.16f, -0.18f, 0.38f, 12f, 110f, -180f, 0.88f),
    PetalSpec(0.86f, 0.28f, -0.24f, 0.36f, 9f, 40f, 165f, 0.76f),
    PetalSpec(0.14f, 0.52f, 0.28f, 0.26f, 10f, 95f, 140f, 0.80f),
    PetalSpec(0.64f, 0.24f, 0.14f, 0.44f, 7.5f, 170f, 240f, 0.70f, useGoldTint = true),
    PetalSpec(0.45f, 0.18f, 0.16f, 0.48f, 10.5f, 25f, -160f, 0.82f),
    PetalSpec(0.24f, 0.68f, 0.22f, 0.20f, 8f, 130f, 190f, 0.68f),
    PetalSpec(0.78f, 0.58f, -0.20f, 0.26f, 11.5f, 75f, -145f, 0.84f),
    PetalSpec(0.54f, 0.36f, -0.15f, 0.35f, 7f, 200f, 220f, 0.75f, useGoldTint = true),
    PetalSpec(0.10f, 0.36f, 0.30f, 0.32f, 9.5f, 60f, 175f, 0.74f),
    PetalSpec(0.90f, 0.44f, -0.26f, 0.30f, 8.5f, 145f, -200f, 0.78f),
)

/**
 * Full-screen animated **绯英 (Evanescia)** splash sequence:
 * 1. Rotating Phantasmagoria moon-astrolabe with 36 ruler-graduation ticks & twin fox-ear emblem;
 * 2. Diagonal Ruler-Blade (尺刀) slash arc sweeping across the crest with etched ruler notches;
 * 3. Cascading notched 5-petal crimson-sakura blossoms & golden starlight motes;
 * 4. Smooth dissolve into the main workspace (or instant skip on tap).
 */
@Composable
fun EvanesciaSplashOverlay(
    onFinished: () -> Unit,
    durationMs: Int = 2_100,
) {
    val emblemProgress = remember { Animatable(0f) }
    val slashProgress = remember { Animatable(0f) }
    val petalProgress = remember { Animatable(0f) }
    val textAlpha = remember { Animatable(0f) }
    val exitAlpha = remember { Animatable(1f) }

    val infinite = rememberInfiniteTransition(label = "splashAstrolabe")
    val ringRotation by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(16_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "ringRot",
    )

    LaunchedEffect(Unit) {
        coroutineScope {
            launch {
                emblemProgress.animateTo(1f, tween(420, easing = FastOutSlowInEasing))
            }
            launch {
                delay(80L)
                slashProgress.animateTo(1f, tween(560, easing = FastOutSlowInEasing))
            }
            launch {
                delay(60L)
                petalProgress.animateTo(1f, tween(durationMs - 150, easing = LinearEasing))
            }
            launch {
                delay(220L)
                textAlpha.animateTo(1f, tween(420, easing = FastOutSlowInEasing))
            }
        }
        exitAlpha.animateTo(0f, tween(260, easing = FastOutSlowInEasing))
        onFinished()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = exitAlpha.value }
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        Color(0xFF241333),
                        Color(0xFF150C21),
                        EvanesciaPalette.NightPlumBg,
                    ),
                ),
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onFinished,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width * 0.5f
            val cy = size.height * 0.43f
            val baseR = size.minDimension * 0.25f * (0.72f + 0.28f * emblemProgress.value)

            // 1. Ambient Sakura & Moon-Violet Halo
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        EvanesciaPalette.SakuraPrimary.copy(alpha = 0.28f * emblemProgress.value),
                        EvanesciaPalette.MoonViolet.copy(alpha = 0.12f * emblemProgress.value),
                        Color.Transparent,
                    ),
                    center = Offset(cx, cy),
                    radius = baseR * 1.9f,
                ),
                center = Offset(cx, cy),
                radius = baseR * 1.9f,
            )

            // 2. Rotating Illusory Moon Astrolabe with 36 Ruler Graduations
            rotate(degrees = ringRotation, pivot = Offset(cx, cy)) {
                drawCircle(
                    color = EvanesciaPalette.ArbiterGold.copy(alpha = 0.45f * emblemProgress.value),
                    center = Offset(cx, cy),
                    radius = baseR,
                    style = Stroke(width = 1.4.dp.toPx()),
                )
                drawCircle(
                    color = EvanesciaPalette.MoonViolet.copy(alpha = 0.32f * emblemProgress.value),
                    center = Offset(cx, cy),
                    radius = baseR * 0.82f,
                    style = Stroke(width = 1.dp.toPx()),
                )
                for (deg in 0 until 360 step 10) {
                    val rad = deg * (PI / 180.0)
                    val major = deg % 30 == 0
                    val inner = if (major) baseR * 0.88f else baseR * 0.94f
                    val outer = if (major) baseR * 1.06f else baseR * 1.01f
                    val sx = cx + (cos(rad) * inner).toFloat()
                    val sy = cy + (sin(rad) * inner).toFloat()
                    val ex = cx + (cos(rad) * outer).toFloat()
                    val ey = cy + (sin(rad) * outer).toFloat()
                    drawLine(
                        color = if (major) {
                            EvanesciaPalette.ArbiterGoldBright.copy(alpha = 0.65f * emblemProgress.value)
                        } else {
                            EvanesciaPalette.SakuraSoft.copy(alpha = 0.35f * emblemProgress.value)
                        },
                        start = Offset(sx, sy),
                        end = Offset(ex, ey),
                        strokeWidth = if (major) 1.6.dp.toPx() else 1.dp.toPx(),
                    )
                }
            }

            // 3. Evanescia Fox-Ear Crest Silhouette at Emblem Top
            if (emblemProgress.value > 0.05f) {
                val earAlpha = emblemProgress.value
                val earSpan = baseR * 0.56f
                val leftEar = Path().apply {
                    moveTo(cx - earSpan, cy - baseR * 0.72f)
                    lineTo(cx - earSpan * 0.25f, cy - baseR * 0.26f)
                    lineTo(cx - earSpan * 0.80f, cy - baseR * 0.10f)
                    close()
                }
                val rightEar = Path().apply {
                    moveTo(cx + earSpan, cy - baseR * 0.72f)
                    lineTo(cx + earSpan * 0.80f, cy - baseR * 0.10f)
                    lineTo(cx + earSpan * 0.25f, cy - baseR * 0.26f)
                    close()
                }
                drawPath(leftEar, color = EvanesciaPalette.SakuraPrimary.copy(alpha = 0.90f * earAlpha))
                drawPath(rightEar, color = EvanesciaPalette.SakuraPrimary.copy(alpha = 0.90f * earAlpha))
            }

            // 4. Diagonal Ruler-Blade Slash (尺刀一闪)
            val s = slashProgress.value
            if (s > 0.01f) {
                val startPt = Offset(cx - baseR * 1.25f, cy + baseR * 1.05f)
                val targetEnd = Offset(cx + baseR * 1.28f, cy - baseR * 1.08f)
                val curEnd = Offset(
                    x = startPt.x + (targetEnd.x - startPt.x) * s,
                    y = startPt.y + (targetEnd.y - startPt.y) * s,
                )
                // Outer crimson-sakura glow slash
                drawLine(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            Color.Transparent,
                            EvanesciaPalette.SakuraVivid.copy(alpha = 0.75f),
                            EvanesciaPalette.ArbiterGoldBright,
                        ),
                        start = startPt,
                        end = curEnd,
                    ),
                    start = startPt,
                    end = curEnd,
                    strokeWidth = 8.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                // Crisp frost-white inner katana edge
                drawLine(
                    color = EvanesciaPalette.FrostText,
                    start = startPt,
                    end = curEnd,
                    strokeWidth = 2.4.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                // Ruler graduation notches along the slash line
                val dx = curEnd.x - startPt.x
                val dy = curEnd.y - startPt.y
                val tickCount = (14 * s).toInt()
                for (i in 2..tickCount) {
                    val frac = i / 15f
                    val px = startPt.x + dx * frac
                    val py = startPt.y + dy * frac
                    val notchLen = if (i % 3 == 0) 9.dp.toPx() else 5.dp.toPx()
                    drawLine(
                        color = EvanesciaPalette.ArbiterGoldBright.copy(alpha = 0.85f),
                        start = Offset(px, py),
                        end = Offset(px + notchLen * 0.65f, py + notchLen * 0.75f),
                        strokeWidth = 1.3.dp.toPx(),
                    )
                }

                // 4-point golden starlight flash at the tip of the Ruler-Blade
                drawFourPointStar(
                    center = curEnd,
                    radius = 13.dp.toPx(),
                    color = EvanesciaPalette.ArbiterGoldBright,
                )
            }

            // 5. Drifting Notched Crimson-Sakura Petals (落英纷飞)
            val p = petalProgress.value
            SplashPetals.forEach { spec ->
                val px = (spec.startXFrac + spec.driftXFrac * p) * size.width
                val py = (spec.startYFrac + spec.driftYFrac * p) * size.height
                val r = spec.sizeDp.dp.toPx()
                val col = if (spec.useGoldTint) {
                    EvanesciaPalette.ArbiterGold.copy(alpha = spec.alpha * emblemProgress.value)
                } else {
                    EvanesciaPalette.SakuraPrimary.copy(alpha = spec.alpha * emblemProgress.value)
                }
                rotate(degrees = spec.baseRotationDeg + spec.spinDeg * p, pivot = Offset(px, py)) {
                    val petal = Path().apply {
                        moveTo(px, py + r)
                        cubicTo(px - r * 0.9f, py + r * 0.3f, px - r * 0.75f, py - r * 0.8f, px - r * 0.2f, py - r)
                        lineTo(px, py - r * 0.62f)
                        lineTo(px + r * 0.2f, py - r)
                        cubicTo(px + r * 0.75f, py - r * 0.8f, px + r * 0.9f, py + r * 0.3f, px, py + r)
                        close()
                    }
                    drawPath(petal, color = col)
                }
            }
        }

        // Bottom / Lower-Center Title & Signature Quote Reveal
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 28.dp, vertical = 72.dp)
                .graphicsLayer {
                    alpha = textAlpha.value
                    translationY = (1f - textAlpha.value) * 24f
                },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "✦  EVANESCIA  |  PHANTASMAGORIA  ✦",
                color = EvanesciaPalette.ArbiterGold,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 2.2.sp,
            )
            Text(
                text = "AgyDroid  绯英终端",
                color = EvanesciaPalette.FrostText,
                style = MaterialTheme.typography.headlineMedium,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "「一把尺刀裁定正邪，落英刹那亦见真章」",
                color = EvanesciaPalette.SakuraSoft,
                style = MaterialTheme.typography.bodySmall,
                letterSpacing = 0.8.sp,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "轻触屏幕跳过开屏演出",
                color = EvanesciaPalette.BlossomMutedText.copy(alpha = 0.58f),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawFourPointStar(
    center: Offset,
    radius: Float,
    color: Color,
) {
    val inner = radius * 0.24f
    val star = Path().apply {
        moveTo(center.x, center.y - radius)
        lineTo(center.x + inner, center.y - inner)
        lineTo(center.x + radius, center.y)
        lineTo(center.x + inner, center.y + inner)
        lineTo(center.x, center.y + radius)
        lineTo(center.x - inner, center.y + inner)
        lineTo(center.x - radius, center.y)
        lineTo(center.x - inner, center.y - inner)
        close()
    }
    drawPath(star, color = color)
}
