package io.evanescia.agydroid.core.device.driver

import io.evanescia.agydroid.core.device.DeviceController

class ShizukuDriver : ShellCommandDriver(), DeviceController {
    override val capability: DeviceController.BackendCapability =
        DeviceController.BackendCapability.SHIZUKU_FULL

    override suspend fun cancelActiveOperations(): Long {
        val startNs = System.nanoTime()
        killAllActiveProcesses()
        return (System.nanoTime() - startNs) / 1_000_000L
    }
}
