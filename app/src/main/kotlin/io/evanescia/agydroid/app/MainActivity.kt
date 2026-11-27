package io.evanescia.agydroid.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import io.evanescia.agydroid.BuildConfig
import io.evanescia.agydroid.app.navigation.AppNavGraph
import io.evanescia.agydroid.core.designsystem.EvanesciaSplashOverlay
import io.evanescia.agydroid.core.designsystem.EvanesciaTheme
import io.evanescia.agydroid.core.runtime.Phase2DiagnosticRunner
import io.evanescia.agydroid.feature.chat.Phase3DiagnosticRunner
import io.evanescia.agydroid.feature.terminal.Phase4DiagnosticRunner
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as AgyDroidApp
        ensureForegroundNotificationChannelForPrompt()

        if (BuildConfig.DEBUG && intent?.getBooleanExtra(EXTRA_PHASE1_AUTORUN, false) == true) {
            val runApt = intent?.getBooleanExtra(EXTRA_PHASE1_APT, false) == true
            lifecycleScope.launch {
                runCatching {
                    Log.i(TAG, "Starting Phase 1 automated runtime verification (runApt=$runApt)...")
                    val report = app.runtimeEnvManager.runPhase1Diagnostics(runNetworkAptTest = runApt)
                    val md = report.toMarkdownEvidence()
                    val reportFile = File(app.runtimePaths.runDir, "phase1-report.md")
                    reportFile.parentFile?.mkdirs()
                    reportFile.writeText(md)
                    md.lineSequence().forEach { line -> Log.i(TAG, line) }
                    if (report.aptPkgResult != null) {
                        Log.i(TAG, "APT_STDOUT: ${report.aptPkgResult!!.stdout.takeLast(800)}")
                        Log.i(TAG, "APT_STDERR: ${report.aptPkgResult!!.stderr.takeLast(800)}")
                    }
                    Log.i(TAG, "PHASE1_DONE exit_ok=${report.isNonRootUid && report.isLdLibraryPathClean}")
                }.onFailure { err ->
                    Log.e(TAG, "PHASE1_FAILED", err)
                }
            }
        }

        if (BuildConfig.DEBUG && intent?.getBooleanExtra(EXTRA_PHASE2_AUTORUN, false) == true) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val runLiveArm64 = intent?.getBooleanExtra(EXTRA_PHASE2_LIVE_ARM64, false) == true
            intent?.getStringExtra(EXTRA_PHASE2_PROXY)?.let { proxyExtra ->
                app.runtimeEnvManager.secretStore.httpProxyUrl = proxyExtra.takeIf { it.isNotBlank() }
            }
            lifecycleScope.launch {
                runCatching {
                    Log.i(TAG_PHASE2, "Starting Phase 2 automated verification (runLiveArm64=$runLiveArm64)...")
                    val runner = Phase2DiagnosticRunner(this@MainActivity, app.runtimeEnvManager)
                    val report = runner.runDiagnostics(runArm64LiveAgyChecks = runLiveArm64)
                    val md = report.toMarkdownEvidence()
                    val reportFile = File(app.runtimePaths.runDir, "phase2-report.md")
                    reportFile.parentFile?.mkdirs()
                    reportFile.writeText(md)
                    md.lineSequence().forEach { line -> Log.i(TAG_PHASE2, line) }
                    Log.i(TAG_PHASE2, "PHASE2_DONE all_core_ok=${report.allCoreChecksPassed}")
                }.onFailure { err ->
                    Log.e(TAG_PHASE2, "PHASE2_FAILED", err)
                }
            }
        }

        val debugStartRoute = if (BuildConfig.DEBUG) {
            intent?.getStringExtra(EXTRA_START_ROUTE)?.takeIf { it.isNotBlank() }
        } else {
            null
        }

        if (BuildConfig.DEBUG && intent?.getBooleanExtra(EXTRA_PHASE3_AUTORUN, false) == true) {
            val pausePermMs = intent?.getLongExtra(EXTRA_PHASE3_PERM_PAUSE_MS, 2_500L) ?: 2_500L
            val runLiveArm64 = intent?.getBooleanExtra(EXTRA_PHASE3_LIVE_ARM64, false) == true
            val keepAliveSec = intent?.getIntExtra(EXTRA_PHASE3_KEEPALIVE_SEC, 0) ?: 0
            app.applicationScope.launch {
                runCatching {
                    Log.i(TAG_PHASE3, "Starting Phase 3 interactive & keep-alive verification (keepAliveSec=$keepAliveSec)...")
                    val runner = Phase3DiagnosticRunner(applicationContext, app.runtimeEnvManager)
                    val report = runner.runInteractiveWalkthrough(
                        pauseOnPermissionMs = pausePermMs,
                        runArm64LiveAcpCheck = runLiveArm64,
                        screenOffKeepAliveSeconds = keepAliveSec,
                    )
                    val md = report.toMarkdownEvidence()
                    val reportFile = File(app.runtimePaths.runDir, "phase3-report.md")
                    reportFile.parentFile?.mkdirs()
                    reportFile.writeText(md)
                    md.lineSequence().forEach { line -> Log.i(TAG_PHASE3, line) }
                    Log.i(TAG_PHASE3, "PHASE3_DONE all_core_ok=${report.allCorePassed}")
                }.onFailure { err ->
                    Log.e(TAG_PHASE3, "PHASE3_FAILED", err)
                }
            }
        }

        if (BuildConfig.DEBUG && intent?.getBooleanExtra(EXTRA_PHASE4_AUTORUN, false) == true) {
            app.applicationScope.launch {
                runCatching {
                    Log.i(TAG_PHASE4, "Starting Phase 4 terminal, concurrency guard & settings verification...")
                    val runner = Phase4DiagnosticRunner(applicationContext, app.runtimeEnvManager)
                    val report = runner.runDiagnostics()
                    val md = report.toMarkdownEvidence()
                    val reportFile = File(app.runtimePaths.runDir, "phase4-report.md")
                    reportFile.parentFile?.mkdirs()
                    reportFile.writeText(md)
                    md.lineSequence().forEach { line -> Log.i(TAG_PHASE4, line) }
                    Log.i(TAG_PHASE4, "PHASE4_DONE all_core_ok=${report.allCorePassed}")
                }.onFailure { err ->
                    Log.e(TAG_PHASE4, "PHASE4_FAILED", err)
                }
            }
        }

        val hasDebugAutorun = BuildConfig.DEBUG && (
            intent?.getBooleanExtra(EXTRA_PHASE1_AUTORUN, false) == true ||
                intent?.getBooleanExtra(EXTRA_PHASE2_AUTORUN, false) == true ||
                intent?.getBooleanExtra(EXTRA_PHASE3_AUTORUN, false) == true ||
                intent?.getBooleanExtra(EXTRA_PHASE4_AUTORUN, false) == true
            )
        val forceSplash = BuildConfig.DEBUG && intent?.getBooleanExtra(EXTRA_FORCE_SPLASH, false) == true
        val splashDurationMs = if (BuildConfig.DEBUG) {
            intent?.getIntExtra(EXTRA_SPLASH_DURATION_MS, 2_100) ?: 2_100
        } else {
            2_100
        }

        setContent {
            EvanesciaTheme {
                var showSplash by rememberSaveable {
                    mutableStateOf(forceSplash || (!hasDebugAutorun && debugStartRoute == null))
                }
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        if (debugStartRoute != null) {
                            AppNavGraph(
                                runtimeEnvManager = app.runtimeEnvManager,
                                startDestination = debugStartRoute,
                            )
                        } else {
                            AppNavGraph(
                                runtimeEnvManager = app.runtimeEnvManager,
                            )
                        }

                        if (showSplash) {
                            EvanesciaSplashOverlay(
                                durationMs = splashDurationMs,
                                onFinished = { showSplash = false },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun ensureForegroundNotificationChannelForPrompt() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            io.evanescia.agydroid.app.service.AgySessionService.CHANNEL_ID,
            "AgyDroid 会话运行服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "保障锁屏期间 Antigravity ACP 对话流与工具执行不断流，并提供急停控制"
        }
        nm.createNotificationChannel(channel)
    }

    override fun onResume() {
        super.onResume()
        val app = application as AgyDroidApp
        lifecycleScope.launch {
            app.runtimeEnvManager.authManager.onHostActivityResumed()
        }
    }

    companion object {
        private const val TAG = "AgyPhase1"
        private const val TAG_PHASE2 = "AgyPhase2"
        private const val TAG_PHASE3 = "AgyPhase3"
        private const val TAG_PHASE4 = "AgyPhase4"
        const val EXTRA_START_ROUTE = "debug_start_route"
        const val EXTRA_PHASE1_AUTORUN = "phase1_autorun"
        const val EXTRA_PHASE1_APT = "phase1_apt"
        const val EXTRA_PHASE2_AUTORUN = "phase2_autorun"
        const val EXTRA_PHASE2_LIVE_ARM64 = "phase2_live_arm64"
        const val EXTRA_PHASE2_PROXY = "phase2_proxy"
        const val EXTRA_PHASE3_AUTORUN = "phase3_autorun"
        const val EXTRA_PHASE3_PERM_PAUSE_MS = "phase3_perm_pause_ms"
        const val EXTRA_PHASE3_LIVE_ARM64 = "phase3_live_arm64"
        const val EXTRA_PHASE3_KEEPALIVE_SEC = "phase3_keepalive_sec"
        const val EXTRA_PHASE4_AUTORUN = "phase4_autorun"
        const val EXTRA_FORCE_SPLASH = "force_splash"
        const val EXTRA_SPLASH_DURATION_MS = "splash_duration_ms"
    }
}
