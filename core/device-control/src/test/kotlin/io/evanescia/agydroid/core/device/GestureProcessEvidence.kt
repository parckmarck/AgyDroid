package io.evanescia.agydroid.core.device

import io.evanescia.agydroid.core.device.driver.ShellCommandDriver.RawCommandResult

// Parse recorded process evidence without inspecting live device processes.
internal object GestureProcessEvidence {
    enum class KernelPidState {
        ALIVE,
        DEAD,
        UNKNOWN,
    }

    data class ProcEntrySnapshot(
        val pid: Long,
        val ppid: Long,
        val stateChar: Char,
        val argv: List<String>,
        val dispatchId: String? = null,
    )

    data class DispatchedGestureObservation(
        val probeSucceeded: Boolean,
        val trackedRootPids: List<Long>,
        val gestureExecutorPids: List<Long>,
        val correlatedDescendantPids: List<Long>,
        val expectedDispatchId: String? = null,
        val unattributedSameArgvPids: List<Long> = emptyList(),
    ) {
        val isSameDispatchProven: Boolean
            get() = probeSucceeded &&
                trackedRootPids.isNotEmpty() &&
                gestureExecutorPids.isNotEmpty()

        val allVerifiedPids: List<Long>
            get() = (gestureExecutorPids + correlatedDescendantPids + trackedRootPids).distinct()
    }

    private val SHELL_WRAPPER_BASENAMES = setOf("su", "sh", "mksh", "bash", "setsid", "toybox", "busybox")
    private val GESTURE_EXECUTOR_BASENAMES = setOf("input", "app_process", "app_process64", "app_process32")

    internal fun isGestureExecutorArgv(
        argv: List<String>,
        requiredTokens: List<String>,
    ): Boolean {
        val clean = argv.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.size < 2) return false
        val exeBasename = clean[0].substringAfterLast('/')
        if (exeBasename in SHELL_WRAPPER_BASENAMES) return false
        if (clean.any { it == "-c" }) return false
        val validExecutor = exeBasename in GESTURE_EXECUTOR_BASENAMES ||
            (exeBasename == "cmd" && clean[1] == "input") ||
            clean.any { it == "com.android.commands.input.Input" }
        if (!validExecutor) return false
        val tailArgs = clean.drop(1)
        return requiredTokens.all { req -> tailArgs.any { arg -> arg == req } }
    }

    internal fun parseProcStatStateAndPpid(rawStat: String): Pair<Char, Long>? {
        val closeParen = rawStat.lastIndexOf(')')
        if (closeParen < 0 || closeParen + 2 >= rawStat.length) return null
        val fields = rawStat.substring(closeParen + 2).trim().split(' ')
        val stateChar = fields.getOrNull(0)?.firstOrNull() ?: return null
        val ppid = fields.getOrNull(1)?.toLongOrNull() ?: return null
        return stateChar to ppid
    }

    internal fun evaluateKernelPidProbeResult(res: RawCommandResult): KernelPidState {
        if (res.timedOut || res.cancelled || res.exitCode != 0) {
            return KernelPidState.UNKNOWN
        }
        val line = res.stdoutText.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?: return KernelPidState.UNKNOWN
        if (line == "STATE:DEAD") return KernelPidState.DEAD
        if (line.startsWith("STATE:UNKNOWN")) return KernelPidState.UNKNOWN
        if (line.startsWith("STAT_RAW:")) {
            val statBody = line.removePrefix("STAT_RAW:")
            val (stateChar, _) = parseProcStatStateAndPpid(statBody) ?: return KernelPidState.UNKNOWN
            return when (stateChar) {
                'Z', 'X', 'x' -> KernelPidState.DEAD
                'R', 'S', 'D', 'T', 't', 'W', 'I' -> KernelPidState.ALIVE
                else -> KernelPidState.UNKNOWN
            }
        }
        return KernelPidState.UNKNOWN
    }

    internal fun parseDispatchedGestureObservation(
        rawScanStdout: String,
        trackedRootPids: List<Long>,
        requiredTokens: List<String>,
        expectedDispatchId: String? = null,
    ): DispatchedGestureObservation {
        val lines = rawScanStdout.lineSequence().toList()
        if (lines.none { it.trim() == "PROC_SCAN_OK" }) {
            return DispatchedGestureObservation(
                probeSucceeded = false,
                trackedRootPids = trackedRootPids,
                gestureExecutorPids = emptyList(),
                correlatedDescendantPids = emptyList(),
                expectedDispatchId = expectedDispatchId,
            )
        }
        val entries = ArrayList<ProcEntrySnapshot>()
        for (line in lines) {
            if (!line.startsWith("ENTRY\t")) continue
            val parts = line.split('\t', limit = 5)
            if (parts.size < 4) continue
            val pid = parts[1].trim().toLongOrNull()?.takeIf { it > 1L } ?: continue
            val (stateChar, ppid) = parseProcStatStateAndPpid(parts[2]) ?: continue
            if (stateChar == 'Z' || stateChar == 'X' || stateChar == 'x') continue
            val argv = parts[3].split('\u001F').filter { it.isNotEmpty() }
            if (argv.isEmpty()) continue
            val envDispatchId = parts.getOrNull(4)?.trim()?.takeIf { it.isNotEmpty() }
            entries.add(
                ProcEntrySnapshot(
                    pid = pid,
                    ppid = ppid,
                    stateChar = stateChar,
                    argv = argv,
                    dispatchId = envDispatchId,
                ),
            )
        }

        val childrenByParent = HashMap<Long, MutableList<Long>>()
        for (e in entries) {
            childrenByParent.getOrPut(e.ppid) { ArrayList(2) }.add(e.pid)
        }
        val descendantsOfTracked = LinkedHashSet<Long>()
        val queue = ArrayDeque<Long>()
        for (root in trackedRootPids) {
            queue.add(root)
        }
        val visited = HashSet<Long>()
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!visited.add(cur)) continue
            val kids = childrenByParent[cur] ?: continue
            for (kid in kids) {
                if (kid !in trackedRootPids) {
                    descendantsOfTracked.add(kid)
                }
                queue.add(kid)
            }
        }

        val cleanExpectedId = expectedDispatchId?.trim()?.takeIf { it.isNotEmpty() }
        val correlatedExecutors = ArrayList<Long>()
        val unattributedExecutors = ArrayList<Long>()

        for (e in entries) {
            if (!isGestureExecutorArgv(e.argv, requiredTokens)) continue
            val hasAncestryLink = e.pid in trackedRootPids || e.pid in descendantsOfTracked
            // The root registry is shared by concurrent operations, not scoped to a dispatch ID.
            val isPositivelyAttributed = if (cleanExpectedId != null) e.dispatchId == cleanExpectedId else hasAncestryLink
            if (isPositivelyAttributed) {
                correlatedExecutors.add(e.pid)
            } else {
                unattributedExecutors.add(e.pid)
            }
        }

        return DispatchedGestureObservation(
            probeSucceeded = true,
            trackedRootPids = trackedRootPids,
            gestureExecutorPids = correlatedExecutors.distinct(),
            correlatedDescendantPids = descendantsOfTracked.toList(),
            expectedDispatchId = cleanExpectedId,
            unattributedSameArgvPids = unattributedExecutors.distinct(),
        )
    }
}
