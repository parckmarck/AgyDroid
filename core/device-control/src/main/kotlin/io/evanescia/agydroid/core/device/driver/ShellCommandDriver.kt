package io.evanescia.agydroid.core.device.driver

import java.util.Collections

/**
 * Tracks active shell child processes (`input`, `screencap`, `uiautomator`) so emergency stop can
 * forcefully terminate in-flight blocking commands within `<= 500ms`.
 */
open class ShellCommandDriver {
    private val activeProcesses = Collections.synchronizedSet(mutableSetOf<Process>())

    protected fun registerActiveProcess(process: Process) {
        activeProcesses.add(process)
    }

    protected fun unregisterActiveProcess(process: Process) {
        activeProcesses.remove(process)
    }

    fun killAllActiveProcesses(): Int {
        val snapshot = synchronized(activeProcesses) {
            val copy = activeProcesses.toList()
            activeProcesses.clear()
            copy
        }
        snapshot.forEach { proc ->
            runCatching { proc.destroyForcibly() }
        }
        return snapshot.size
    }
}
