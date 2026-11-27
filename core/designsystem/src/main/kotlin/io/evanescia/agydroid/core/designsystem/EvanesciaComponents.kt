package io.evanescia.agydroid.core.designsystem

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private val BladePrimaryShape = CutCornerShape(
    topStart = 11.dp,
    topEnd = 3.dp,
    bottomEnd = 11.dp,
    bottomStart = 3.dp,
)

private val BladeSecondaryShape = CutCornerShape(
    topStart = 9.dp,
    topEnd = 2.dp,
    bottomEnd = 9.dp,
    bottomStart = 2.dp,
)

/**
 * Primary action button styled after **绯英 (Evanescia)**'s Ruler-Blade (尺刀):
 * - Asymmetric HSR chamfered corners;
 * - Crimson-Sakura -> Vivid Rose gradient fill with Golden Tsuba hairline border;
 * - Miniature ruler graduation notches etched along the lower edge and a 4-point starlight accent;
 * - Crisp spring tactile scale response while preserving standard Compose `Button` semantics.
 */
@Composable
fun FeiyingBladeButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isDanger: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    content: @Composable RowScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed && enabled) 0.97f else 1f,
        animationSpec = spring(stiffness = 650f),
        label = "bladeBtnScale",
    )

    val fillBrush = when {
        !enabled -> Brush.horizontalGradient(
            listOf(Color(0xFF2B2038), Color(0xFF241B30)),
        )
        isDanger -> Brush.horizontalGradient(
            listOf(Color(0xFFE83E62), Color(0xFFB51E42)),
        )
        else -> Brush.horizontalGradient(
            listOf(
                EvanesciaPalette.SakuraSoft,
                EvanesciaPalette.SakuraPrimary,
                EvanesciaPalette.SakuraVivid,
            ),
        )
    }

    val borderBrush = when {
        !enabled -> Brush.horizontalGradient(
            listOf(Color(0xFF473659), Color(0xFF372847)),
        )
        isDanger -> Brush.horizontalGradient(
            listOf(EvanesciaPalette.ArbiterGold, EvanesciaPalette.VerdictCrimson),
        )
        else -> Brush.horizontalGradient(
            listOf(
                EvanesciaPalette.ArbiterGoldBright,
                EvanesciaPalette.SakuraSoft,
                EvanesciaPalette.ArbiterGold,
            ),
        )
    }

    val textColor = when {
        !enabled -> EvanesciaPalette.BlossomMutedText.copy(alpha = 0.48f)
        isDanger -> Color(0xFFFFF5F7)
        else -> EvanesciaPalette.OnSakuraDark
    }

    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        shape = BladePrimaryShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.Transparent,
            contentColor = textColor,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = textColor,
        ),
        contentPadding = PaddingValues(0.dp),
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .defaultMinSize(minHeight = 38.dp)
            .clip(BladePrimaryShape)
            .background(fillBrush, BladePrimaryShape)
            .border(1.dp, borderBrush, BladePrimaryShape)
            .drawWithContent {
                drawContent()
                // Etch subtle Ruler-Blade graduation ticks along the bottom-right spine
                val tickColor = if (enabled) {
                    if (isDanger) Color.White.copy(alpha = 0.28f) else Color(0xFF290614).copy(alpha = 0.25f)
                } else {
                    Color.White.copy(alpha = 0.08f)
                }
                val baseY = size.height - 2.dp.toPx()
                val step = 5.dp.toPx()
                for (idx in 0..4) {
                    val x = size.width - 14.dp.toPx() - idx * step
                    if (x > 16.dp.toPx()) {
                        val h = if (idx % 2 == 0) 4.dp.toPx() else 2.2.dp.toPx()
                        drawLine(
                            color = tickColor,
                            start = Offset(x, baseY),
                            end = Offset(x, baseY - h),
                            strokeWidth = 1.dp.toPx(),
                        )
                    }
                }
            },
    ) {
        CompositionLocalProvider(LocalContentColor provides textColor) {
            ProvideTextStyle(MaterialTheme.typography.labelLarge) {
                Row(
                    modifier = Modifier.padding(contentPadding),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "✦",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (enabled && !isDanger) {
                            Color(0xFF4A0A23)
                        } else {
                            textColor.copy(alpha = 0.8f)
                        },
                    )
                    content()
                }
            }
        }
    }
}

/**
 * Secondary / Ghost action button styled with Evanescia's twilight-plum glass fill,
 * asymmetric chamfered blade border, and corner tick notch.
 */
@Composable
fun FeiyingOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(horizontal = 13.dp, vertical = 6.dp),
    content: @Composable RowScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed && enabled) 0.97f else 1f,
        animationSpec = spring(stiffness = 650f),
        label = "bladeOutlineScale",
    )

    val borderBrush = when {
        !enabled -> Brush.horizontalGradient(
            listOf(Color(0xFF3E2C4D), Color(0xFF2F213B)),
        )
        highlighted -> Brush.horizontalGradient(
            listOf(EvanesciaPalette.ArbiterGold, EvanesciaPalette.SakuraPrimary),
        )
        else -> Brush.horizontalGradient(
            listOf(
                EvanesciaPalette.SakuraPrimary.copy(alpha = 0.72f),
                EvanesciaPalette.MoonViolet.copy(alpha = 0.58f),
            ),
        )
    }

    val containerColor = when {
        !enabled -> Color(0xFF1A1224).copy(alpha = 0.6f)
        highlighted -> EvanesciaPalette.SakuraContainer.copy(alpha = 0.75f)
        else -> EvanesciaPalette.TwilightCard.copy(alpha = 0.88f)
    }

    val contentColor = when {
        !enabled -> EvanesciaPalette.BlossomMutedText.copy(alpha = 0.42f)
        highlighted -> EvanesciaPalette.ArbiterGoldBright
        else -> EvanesciaPalette.SakuraSoft
    }

    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        shape = BladeSecondaryShape,
        border = BorderStroke(1.dp, borderBrush),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = containerColor,
            disabledContentColor = contentColor,
        ),
        contentPadding = contentPadding,
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .defaultMinSize(minHeight = 36.dp),
        content = content,
    )
}

/**
 * HSR Evanescia styled container card with subtle Ruler-Blade top tick trim and sakura-plum border.
 */
@Composable
fun FeiyingCard(
    modifier: Modifier = Modifier,
    accentColor: Color = EvanesciaPalette.SakuraPrimary,
    containerColor: Color = EvanesciaPalette.TwilightCard.copy(alpha = 0.92f),
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = MaterialTheme.shapes.medium
    Card(
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(
            width = 1.dp,
            brush = Brush.linearGradient(
                listOf(
                    accentColor.copy(alpha = 0.45f),
                    EvanesciaPalette.BladeOutlineSubtle,
                    EvanesciaPalette.ArbiterGold.copy(alpha = 0.25f),
                ),
            ),
        ),
        modifier = modifier,
    ) {
        // Subtle top ruler-graduation accent bar
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp),
        ) {
            drawRect(
                brush = Brush.horizontalGradient(
                    listOf(
                        accentColor.copy(alpha = 0.85f),
                        EvanesciaPalette.ArbiterGold.copy(alpha = 0.55f),
                        Color.Transparent,
                    ),
                ),
                size = size.copy(width = size.width * 0.52f),
            )
        }
        Column(content = content)
    }
}

/**
 * Precision Ruler-Blade graduation divider (尺刀刻度分割线).
 */
@Composable
fun RulerTickDivider(
    modifier: Modifier = Modifier,
    accentColor: Color = EvanesciaPalette.SakuraPrimary,
) {
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp),
    ) {
        drawLine(
            brush = Brush.horizontalGradient(
                listOf(
                    accentColor.copy(alpha = 0.55f),
                    EvanesciaPalette.ArbiterGold.copy(alpha = 0.45f),
                    EvanesciaPalette.MoonViolet.copy(alpha = 0.30f),
                    Color.Transparent,
                ),
            ),
            start = Offset(0f, 0f),
            end = Offset(size.width, 0f),
            strokeWidth = 1.dp.toPx(),
        )
        val step = 14.dp.toPx()
        var x = 8.dp.toPx()
        var idx = 0
        while (x < size.width * 0.72f) {
            val tickH = if (idx % 4 == 0) 5.dp.toPx() else 2.5.dp.toPx()
            val col = if (idx % 4 == 0) {
                EvanesciaPalette.ArbiterGold.copy(alpha = 0.55f)
            } else {
                accentColor.copy(alpha = 0.28f)
            }
            drawLine(
                color = col,
                start = Offset(x, 0f),
                end = Offset(x, tickH),
                strokeWidth = 1.dp.toPx(),
            )
            x += step
            idx++
        }
    }
}

/**
 * Screen backdrop painting subtle Phantasmagoria moon-rings & soft drifting sakura petals
 * behind screen content without hurting contrast or readability.
 */
@Composable
fun EvanesciaScreenBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        EvanesciaPalette.NightPlumBg,
                        Color(0xFF150E20),
                        EvanesciaPalette.NightPlumBg,
                    ),
                ),
            ),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width * 0.88f
            val cy = size.height * 0.08f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        EvanesciaPalette.SakuraPrimary.copy(alpha = 0.12f),
                        EvanesciaPalette.MoonViolet.copy(alpha = 0.05f),
                        Color.Transparent,
                    ),
                    center = Offset(cx, cy),
                    radius = size.minDimension * 0.55f,
                ),
                center = Offset(cx, cy),
                radius = size.minDimension * 0.55f,
            )
            drawCircle(
                color = EvanesciaPalette.ArbiterGold.copy(alpha = 0.09f),
                center = Offset(cx, cy),
                radius = size.minDimension * 0.26f,
                style = Stroke(width = 1.dp.toPx()),
            )
            // Subtle decorative sakura petal silhouettes in upper-right corner
            drawSakuraPetalSilhouette(
                center = Offset(size.width * 0.84f, size.height * 0.05f),
                radius = 9.dp.toPx(),
                color = EvanesciaPalette.SakuraPrimary.copy(alpha = 0.16f),
            )
            drawSakuraPetalSilhouette(
                center = Offset(size.width * 0.92f, size.height * 0.13f),
                radius = 6.5.dp.toPx(),
                color = EvanesciaPalette.SakuraSoft.copy(alpha = 0.13f),
            )
        }
        content()
    }
}

/**
 * Character crest header banner used on Onboarding & Settings.
 */
@Composable
fun EvanesciaCrestBanner(
    title: String,
    subtitle: String,
    badgeText: String = "EVANESCIA | 幻月裁定终端",
    modifier: Modifier = Modifier,
) {
    FeiyingCard(
        accentColor = EvanesciaPalette.ArbiterGold,
        containerColor = Color(0xFF241634),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "✦ $badgeText",
                style = MaterialTheme.typography.labelSmall,
                color = EvanesciaPalette.ArbiterGold,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                color = EvanesciaPalette.FrostText,
            )
            RulerTickDivider()
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = EvanesciaPalette.BlossomMutedText,
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSakuraPetalSilhouette(
    center: Offset,
    radius: Float,
    color: Color,
) {
    val p = Path().apply {
        moveTo(center.x, center.y + radius)
        cubicTo(
            center.x - radius * 0.9f,
            center.y + radius * 0.3f,
            center.x - radius * 0.7f,
            center.y - radius * 0.8f,
            center.x - radius * 0.18f,
            center.y - radius,
        )
        lineTo(center.x, center.y - radius * 0.65f)
        lineTo(center.x + radius * 0.18f, center.y - radius)
        cubicTo(
            center.x + radius * 0.7f,
            center.y - radius * 0.8f,
            center.x + radius * 0.9f,
            center.y + radius * 0.3f,
            center.x,
            center.y + radius,
        )
        close()
    }
    drawPath(p, color = color)
}
