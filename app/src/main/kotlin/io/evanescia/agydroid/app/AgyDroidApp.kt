package io.evanescia.agydroid.app

import android.app.Application
import io.evanescia.agydroid.app.service.AgySessionService
import io.evanescia.agydroid.core.runtime.RuntimeEnvManager
import io.evanescia.agydroid.core.runtime.RuntimePaths

class AgyDroidApp : Application() {
    lateinit var runtimeEnvManager: RuntimeEnvManager
        private set

    override fun onCreate() {
        super.onCreate()
        val runtimePaths = RuntimePaths.fromAppDataDir(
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
