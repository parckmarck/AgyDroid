package io.evanescia.agydroid.core.designsystem

import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Color palette and geometric shape tokens inspired by **绯英 (Evanescia)** from
 * *Honkai: Star Rail* — the pink-haired fox-eared Arbiter of the Illusory Moon Game in
 * Planarcadia wielding the Ruler-Blade (尺刀) amidst falling crimson sakura petals (落英).
 */
object EvanesciaPalette {
    // Base Obsidian-Plum & Uniform Charcoal
    val NightPlumBg = Color(0xFF110B18)
    val VelvetSurface = Color(0xFF191124)
    val TwilightCard = Color(0xFF211730)
    val MistSurfaceVariant = Color(0xFF2B1E3D)

    // Crimson-Sakura Primary (绯樱 / 落英绯)
    val SakuraPrimary = Color(0xFFFF6B9D)
    val SakuraVivid = Color(0xFFF24480)
    val SakuraSoft = Color(0xFFFFA8C6)
    val OnSakuraDark = Color(0xFF290614)
    val SakuraContainer = Color(0xFF4A1831)
    val OnSakuraContainer = Color(0xFFFFDCE8)

    // Illusory Moon Violet Secondary (幻月紫)
    val MoonViolet = Color(0xFFB983FF)
    val MoonVioletContainer = Color(0xFF2D1E47)
    val OnMoonVioletContainer = Color(0xFFEDDCFF)

    // Arbiter Gold Accent (裁定鎏金 / 欢愉星辉)
    val ArbiterGold = Color(0xFFF5C76B)
    val ArbiterGoldBright = Color(0xFFFFE29E)
    val ArbiterGoldContainer = Color(0xFF3D2C12)
    val OnArbiterGoldContainer = Color(0xFFFFE8BE)

    // Text & Hairline Borders
    val FrostText = Color(0xFFFFF4F8)
    val BlossomMutedText = Color(0xFFD7C0CE)
    val BladeOutline = Color(0xFF754E69)
    val BladeOutlineSubtle = Color(0xFF3E2940)

    // Danger / High-Risk Verdict
    val VerdictCrimson = Color(0xFFFF5874)
    val VerdictCrimsonContainer = Color(0xFF521322)
    val OnVerdictCrimsonContainer = Color(0xFFFFD9DF)
}

private val EvanesciaColorScheme = darkColorScheme(
    primary = EvanesciaPalette.SakuraPrimary,
    onPrimary = EvanesciaPalette.OnSakuraDark,
    primaryContainer = EvanesciaPalette.SakuraContainer,
    onPrimaryContainer = EvanesciaPalette.OnSakuraContainer,
    secondary = EvanesciaPalette.MoonViolet,
    onSecondary = Color(0xFF200A3D),
    secondaryContainer = EvanesciaPalette.MoonVioletContainer,
    onSecondaryContainer = EvanesciaPalette.OnMoonVioletContainer,
    tertiary = EvanesciaPalette.ArbiterGold,
    onTertiary = Color(0xFF2B1B02),
    tertiaryContainer = EvanesciaPalette.ArbiterGoldContainer,
    onTertiaryContainer = EvanesciaPalette.OnArbiterGoldContainer,
    background = EvanesciaPalette.NightPlumBg,
    onBackground = EvanesciaPalette.FrostText,
    surface = EvanesciaPalette.VelvetSurface,
    onSurface = EvanesciaPalette.FrostText,
    surfaceVariant = EvanesciaPalette.MistSurfaceVariant,
    onSurfaceVariant = EvanesciaPalette.BlossomMutedText,
    outline = EvanesciaPalette.BladeOutline,
    outlineVariant = EvanesciaPalette.BladeOutlineSubtle,
    error = EvanesciaPalette.VerdictCrimson,
    onError = Color(0xFF2D030B),
    errorContainer = EvanesciaPalette.VerdictCrimsonContainer,
    onErrorContainer = EvanesciaPalette.OnVerdictCrimsonContainer,
)

/**
 * Asymmetric chamfered blade silhouettes echoing HSR menus & Evanescia's Ruler-Blade (尺刀).
 */
val EvanesciaShapes = Shapes(
    extraSmall = CutCornerShape(topStart = 6.dp, topEnd = 2.dp, bottomEnd = 6.dp, bottomStart = 2.dp),
    small = CutCornerShape(topStart = 9.dp, topEnd = 2.dp, bottomEnd = 9.dp, bottomStart = 2.dp),
    medium = CutCornerShape(topStart = 13.dp, topEnd = 3.dp, bottomEnd = 13.dp, bottomStart = 3.dp),
    large = CutCornerShape(topStart = 16.dp, topEnd = 4.dp, bottomEnd = 16.dp, bottomStart = 4.dp),
    extraLarge = CutCornerShape(topStart = 20.dp, topEnd = 4.dp, bottomEnd = 20.dp, bottomStart = 4.dp),
)

private val EvanesciaTypography = Typography(
    headlineMedium = TextStyle(
        fontSize = 25.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.6.sp,
    ),
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.5.sp,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.3.sp,
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.2.sp,
    ),
    labelLarge = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.4.sp,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.3.sp,
    ),
)

@Composable
fun EvanesciaTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = EvanesciaColorScheme,
        shapes = EvanesciaShapes,
        typography = EvanesciaTypography,
        content = content,
    )
}
