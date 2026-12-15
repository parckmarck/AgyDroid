package io.evanescia.agydroid.app

import android.os.Bundle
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
import io.evanescia.agydroid.app.navigation.AppNavGraph
import io.evanescia.agydroid.app.service.AgySessionService
import io.evanescia.agydroid.core.designsystem.EvanesciaSplashOverlay
import io.evanescia.agydroid.core.designsystem.EvanesciaTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as AgyDroidApp
        AgySessionService.ensureNotificationChannel(this)

        setContent {
            EvanesciaTheme {
                var showSplash by rememberSaveable {
                    mutableStateOf(true)
                }
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        AppNavGraph(runtimeEnvManager = app.runtimeEnvManager)

                        if (showSplash) {
                            EvanesciaSplashOverlay(
                                onFinished = { showSplash = false },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val app = application as AgyDroidApp
        lifecycleScope.launch {
            app.runtimeEnvManager.authManager.onHostActivityResumed()
        }
    }
}
