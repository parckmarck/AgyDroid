package io.evanescia.agydroid.core.runtime

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Spawns subprocesses in a dedicated session/process group (`setsid` when available) so
 * cancelling login or killing a timed-out `proot` invocation deterministically cleans up
 * the entire `-pgid` process tree without risking termination of the host Android app process
 * or leaking Android 12+ phantom processes.
 */
object ProcessGroupLauncher {
    class ManagedProcessGroup(
        val process: Process,
        val pid: Int?,
        val dedicatedProcessGroup: Boolean,
    ) {
        private val terminationStarted = java.util.concurrent.atomic.AtomicBoolean()
        fun isAlive(): Boolean = process.isAlive

        fun waitFor(timeoutMs: Long): Boolean =
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)

        /**
         * Terminates all descendants and the `-pgid` process group safely.
         */
        fun terminateProcessGroup(gracePeriodMs: Long = 150L) {
            if (!terminationStarted.compareAndSet(false, true)) return

            val rootPid = pid
            val descendants = if (rootPid != null && rootPid > 1) {
                collectDescendantPidsBottomUp(rootPid)
            } else {
                emptyList()
            }

            val hostPid = queryHostPid()
            val safePgid = rootPid?.takeIf { candidate ->
                dedicatedProcessGroup && candidate > 1 && (hostPid == null || candidate != hostPid)
            }

            if (gracePeriodMs > 0L) {
                runCatching { process.outputStream.close() }
                if (safePgid != null) sendPosixSignalToProcessGroup(pgid = safePgid, forceKill = false)
                runCatching { process.destroy() }
                runCatching { process.waitFor(gracePeriodMs, TimeUnit.MILLISECONDS) }
            }

            if (safePgid != null) {
                sendPosixSignalToProcessGroup(pgid = safePgid, forceKill = true)
            }
            // Also sweep any discovered /proc descendants bottom-up
            for (childPid in descendants) {
                if (hostPid == null || childPid != hostPid) {
                    sendPosixSignalToPid(childPid, forceKill = true)
                }
            }
            if (process.isAlive) {
                runCatching { process.destroyForcibly() }
                runCatching { process.waitFor(300, TimeUnit.MILLISECONDS) }
            }
        }
    }

    fun startInNewProcessGroup(
        command: List<String>,
        environment: Map<String, String>,
        workingDir: File,
        setsidBinaryCandidates: List<File> = defaultSetsidCandidates(),
    ): ManagedProcessGroup {
        require(command.isNotEmpty()) { "Command must not be empty" }
        workingDir.mkdirs()

        val setsidBin = setsidBinaryCandidates.firstOrNull { it.isFile && it.canExecute() }
        val finalCommand = if (setsidBin != null && command.first() != setsidBin.path) {
            buildList(command.size + 1) {
                add(setsidBin.path)
                addAll(command)
            }
        } else {
            command
        }

        val pb = ProcessBuilder(finalCommand).directory(workingDir)
        pb.environment().clear()
        pb.environment().putAll(environment)
        val process = pb.start()
        val childPid = extractProcessPid(process)

        return ManagedProcessGroup(
            process = process,
            pid = childPid,
            dedicatedProcessGroup = setsidBin != null && childPid != null && childPid > 1,
        )
    }

    internal fun extractProcessPid(process: Process): Int? {
        // 1. Try Java 9+ / Android API 33+ Process.pid() reflectively (Lint-safe on minSdk=28)
        runCatching {
            val pidMethod = Process::class.java.getMethod("pid")
            val value = (pidMethod.invoke(process) as? Number)?.toLong()
            if (value != null && value > 0L && value <= Int.MAX_VALUE) {
                return value.toInt()
            }
        }
        // 2. Fallback to UNIXProcess / ProcessImpl private `pid` field on Android API 28-32
        var cls: Class<*>? = process.javaClass
        while (cls != null && cls != Any::class.java) {
            val found = runCatching {
                val field = cls!!.getDeclaredField("pid")
                field.isAccessible = true
                (field.get(process) as? Number)?.toInt()
            }.getOrNull()
            if (found != null && found > 0) return found
            cls = cls.superclass
        }
        return null
    }

    private fun queryHostPid(): Int? {
        runCatching {
            val pid = Os.getpid()
            if (pid > 0) return pid
        }
        runCatching {
            val phClass = Class.forName("java.lang.ProcessHandle")
            val current = phClass.getMethod("current").invoke(null)
            val pid = (phClass.getMethod("pid").invoke(current) as? Number)?.toInt()
            if (pid != null && pid > 0) return pid
        }
        return null
    }

    private fun collectDescendantPidsBottomUp(rootPid: Int): List<Int> {
        val result = ArrayList<Int>()
        val visited = HashSet<Int>()

        fun dfs(currentPid: Int) {
            if (!visited.add(currentPid)) return
            val taskDir = File("/proc/$currentPid/task")
            val tids = taskDir.listFiles().orEmpty()
            for (tidDir in tids) {
                val childrenFile = File(tidDir, "children")
                val raw = runCatching { childrenFile.readText() }.getOrNull().orEmpty()
                raw.trim().split(Regex("\\s+"))
                    .mapNotNull { it.toIntOrNull() }
                    .filter { it > 1 }
                    .forEach { child -> dfs(child) }
            }
            if (currentPid != rootPid) {
                result.add(currentPid)
            }
        }

        runCatching { dfs(rootPid) }
        return result
    }

    private fun sendPosixSignalToProcessGroup(pgid: Int, forceKill: Boolean) {
        if (pgid <= 1) return
        val androidKilled = runCatching {
            val sig = if (forceKill) OsConstants.SIGKILL else OsConstants.SIGTERM
            Os.kill(-pgid, sig)
            true
        }.getOrDefault(false)

        if (!androidKilled) {
            val sigFlag = if (forceKill) "-KILL" else "-TERM"
            val killBin = listOf("/system/bin/kill", "/bin/kill", "/usr/bin/kill")
                .firstOrNull { File(it).canExecute() } ?: return
            runCatching {
                ProcessBuilder(killBin, sigFlag, "--", "-$pgid")
                    .start()
                    .waitFor(500L, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun sendPosixSignalToPid(pid: Int, forceKill: Boolean) {
        if (pid <= 1) return
        val androidKilled = runCatching {
            val sig = if (forceKill) OsConstants.SIGKILL else OsConstants.SIGTERM
            Os.kill(pid, sig)
            true
        }.getOrDefault(false)

        if (!androidKilled) {
            val sigFlag = if (forceKill) "-KILL" else "-TERM"
            val killBin = listOf("/system/bin/kill", "/bin/kill", "/usr/bin/kill")
                .firstOrNull { File(it).canExecute() } ?: return
            runCatching {
                ProcessBuilder(killBin, sigFlag, pid.toString())
                    .start()
                    .waitFor(500L, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun defaultSetsidCandidates(): List<File> = listOf(
        File("/system/bin/setsid"),
        File("/usr/bin/setsid"),
        File("/bin/setsid"),
    )
}
