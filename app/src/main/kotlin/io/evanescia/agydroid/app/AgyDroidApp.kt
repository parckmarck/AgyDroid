package io.evanescia.agydroid.app

import android.app.Application
import io.evanescia.agydroid.app.service.AgySessionService
import io.evanescia.agydroid.core.runtime.RuntimeEnvManager
import io.evanescia.agydroid.core.runtime.RuntimePaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class AgyDroidApp : Application() {
    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var runtimePaths: RuntimePaths
        private set

    lateinit var runtimeEnvManager: RuntimeEnvManager
        private set

    override fun onCreate() {
        super.onCreate()
        runtimePaths = RuntimePaths.fromAppDataDir(
            appDataDir = filesDir.parentFile ?: filesDir,
            nativeLibraryDir = applicationInfo.nativeLibraryDir,
        )
        runtimeEnvManager = RuntimeEnvManager(
            context = this,
            paths = runtimePaths,
        )
        runtimeEnvManager.acpSessionController.foregroundBridge =
            AgySessionService.createBridge(this)
    }
}
