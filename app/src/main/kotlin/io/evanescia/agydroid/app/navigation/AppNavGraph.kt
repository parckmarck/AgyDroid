package io.evanescia.agydroid.app.navigation

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import io.evanescia.agydroid.core.designsystem.RulerTickDivider
import io.evanescia.agydroid.core.runtime.RuntimeEnvManager
import io.evanescia.agydroid.feature.chat.ChatScreen
import io.evanescia.agydroid.feature.onboarding.OnboardingScreen
import io.evanescia.agydroid.feature.settings.SettingsScreen
import io.evanescia.agydroid.feature.terminal.TerminalScreen

object AppDestinations {
    const val ONBOARDING = "onboarding"
    const val CHAT = "chat"
    const val TERMINAL = "terminal"
    const val SETTINGS = "settings"
}

private data class TopLevelTab(val route: String, val label: String)

private val mainTabs = listOf(
    TopLevelTab(AppDestinations.CHAT, "对话"),
    TopLevelTab(AppDestinations.TERMINAL, "终端"),
    TopLevelTab(AppDestinations.SETTINGS, "设置"),
)

@Composable
fun AppNavGraph(runtimeEnvManager: RuntimeEnvManager) {
    val startDestination = remember(runtimeEnvManager) {
        if (runtimeEnvManager.isOnboardingSatisfied()) AppDestinations.CHAT else AppDestinations.ONBOARDING
    }
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val showBottomBar = currentRoute != null && currentRoute != AppDestinations.ONBOARDING

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (showBottomBar) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    RulerTickDivider(accentColor = EvanesciaPalette.SakuraPrimary)
                    NavigationBar(
                        containerColor = Color(0xFF170F22),
                        tonalElevation = 0.dp,
                    ) {
                        mainTabs.forEach { tab ->
                            val selected = currentRoute == tab.route
                            NavigationBarItem(
                                selected = selected,
                                onClick = {
                                    navController.navigate(tab.route) {
                                        popUpTo(AppDestinations.CHAT) {
                                            saveState = true
                                        }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                },
                                icon = {
                                    EvanesciaNavIcon(
                                        route = tab.route,
                                        selected = selected,
                                    )
                                },
                                label = {
                                    Text(
                                        text = tab.label,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    )
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = EvanesciaPalette.ArbiterGoldBright,
                                    selectedTextColor = EvanesciaPalette.SakuraSoft,
                                    indicatorColor = EvanesciaPalette.SakuraContainer,
                                    unselectedIconColor = EvanesciaPalette.BlossomMutedText.copy(alpha = 0.72f),
                                    unselectedTextColor = EvanesciaPalette.BlossomMutedText.copy(alpha = 0.72f),
                                ),
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = startDestination,
            modifier = Modifier.padding(innerPadding),
        ) {
            composable(AppDestinations.ONBOARDING) {
                OnboardingScreen(
                    runtimeEnvManager = runtimeEnvManager,
                    onOnboardingCompleted = {
                        navController.navigate(AppDestinations.CHAT) {
                            popUpTo(AppDestinations.ONBOARDING) { inclusive = true }
                        }
                    },
                )
            }
            composable(AppDestinations.CHAT) {
                ChatScreen(runtimeEnvManager = runtimeEnvManager)
            }
            composable(AppDestinations.TERMINAL) {
                TerminalScreen(runtimeEnvManager = runtimeEnvManager)
            }
            composable(AppDestinations.SETTINGS) {
                SettingsScreen(
                    runtimeEnvManager = runtimeEnvManager,
                    onNavigateToOnboarding = {
                        navController.navigate(AppDestinations.ONBOARDING) {
                            popUpTo(AppDestinations.CHAT) { inclusive = true }
                            launchSingleTop = true
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun EvanesciaNavIcon(
    route: String,
    selected: Boolean,
) {
    val tint = if (selected) EvanesciaPalette.SakuraPrimary else EvanesciaPalette.BlossomMutedText.copy(alpha = 0.75f)
    val accent = if (selected) EvanesciaPalette.ArbiterGoldBright else tint
    Canvas(modifier = Modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        when (route) {
            AppDestinations.CHAT -> {
                // Fox-ear silhouette crest
                val leftEar = Path().apply {
                    moveTo(w * 0.16f, h * 0.18f)
                    lineTo(w * 0.44f, h * 0.48f)
                    lineTo(w * 0.22f, h * 0.62f)
                    close()
                }
                val rightEar = Path().apply {
                    moveTo(w * 0.84f, h * 0.18f)
                    lineTo(w * 0.78f, h * 0.62f)
                    lineTo(w * 0.56f, h * 0.48f)
                    close()
                }
                drawPath(leftEar, color = tint)
                drawPath(rightEar, color = tint)
                drawCircle(
                    color = accent,
                    radius = w * 0.13f,
                    center = Offset(w * 0.5f, h * 0.72f),
                )
            }

            AppDestinations.TERMINAL -> {
                // Ruler-Blade prompt `>_`
                drawLine(
                    color = tint,
                    start = Offset(w * 0.18f, h * 0.26f),
                    end = Offset(w * 0.48f, h * 0.52f),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = tint,
                    start = Offset(w * 0.48f, h * 0.52f),
                    end = Offset(w * 0.18f, h * 0.78f),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = accent,
                    start = Offset(w * 0.54f, h * 0.78f),
                    end = Offset(w * 0.86f, h * 0.78f),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }

            else -> {
                // Illusory Moon ring + 4-point Elation star
                drawCircle(
                    color = tint,
                    radius = w * 0.40f,
                    center = Offset(w * 0.5f, h * 0.5f),
                    style = Stroke(width = 1.6.dp.toPx()),
                )
                val star = Path().apply {
                    moveTo(w * 0.5f, h * 0.22f)
                    lineTo(w * 0.57f, h * 0.43f)
                    lineTo(w * 0.78f, h * 0.5f)
                    lineTo(w * 0.57f, h * 0.57f)
                    lineTo(w * 0.5f, h * 0.78f)
                    lineTo(w * 0.43f, h * 0.57f)
                    lineTo(w * 0.22f, h * 0.5f)
                    lineTo(w * 0.43f, h * 0.43f)
                    close()
                }
                drawPath(star, color = accent)
            }
        }
    }
}
