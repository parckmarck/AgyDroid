package io.evanescia.agydroid.core.device.driver

import android.content.Context
import io.evanescia.agydroid.core.device.DeviceControlException
import io.evanescia.agydroid.core.device.DeviceController
import io.evanescia.agydroid.core.device.DisplayScaler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Root (`su -c`) V2 privileged device driver supporting Magisk, KernelSU, and APatch.
 *
 * Security & cleanup invariants:
 * 1. Tracks every spawned `su` child process group and terminates `uid=0` groups via
 *    [killRootProcessGroupViaSu] so emergency stop aborts active commands in `<= 500ms`;
 * 2. Registers every transient clipboard label (`agydroid-transient:<uuid>`) in the surviving
 *    host process and runs out-of-process `--scrub-label=<uuid>` compensation whenever a paste
 *    subprocess is forcefully `SIGKILL`ed or cancelled, clearing **only** that transient clip item
 *    without touching unrelated user clipboard contents.
 */
class RootDriver(
    private val apkPathProvider: () -> String? = { null },
    private val suBinaryCandidates: List<String> = DEFAULT_SU_CANDIDATES,
    displayScaler: DisplayScaler = DisplayScaler(),
    transportOverride: CommandTransport? = null,
) : ShellCommandDriver(displayScaler = displayScaler, transportOverride = transportOverride) {

    constructor(
        context: Context,
        displayScaler: DisplayScaler = DisplayScaler(),
    ) : this(
        apkPathProvider = { context.applicationInfo?.sourceDir },
        displayScaler = displayScaler,
        transportOverride = null,
    )

    override val capability: DeviceController.BackendCapability =
        DeviceController.BackendCapability.ROOT_FULL

    @Volatile
    private var verifiedSuExecutable: String? = null

    private val activeTransientClipLabels: MutableSet<String> =
        Collections.synchronizedSet(LinkedHashSet())

    private val inFlightScrubFutures: ConcurrentHashMap<String, CompletableFuture<Boolean>> =
        ConcurrentHashMap()

    /**
     * Injectable out-of-process scrub executor (defaults to spawning a short-lived `su -c`
     * `PrivilegedClipboardHelper --scrub-label=<label>` process; overridable in JVM unit tests).
     */
    @Volatile
    internal var outOfProcessClipboardScrubber: ((suBinary: String, apkPath: String, clipLabel: String) -> Unit)? = null

    /**
     * Injectable command builder for `pasteUnicodeText` in JVM unit tests where Android `app_process`
     * is absent. When `null`, uses [PrivilegedClipboardHelper.buildPasteAppProcessScript].
     */
    @Volatile
    internal var pasteScriptBuilderOverride: ((apkPath: String, clipLabel: String, holdBeforePasteMs: Long) -> String)? = null

    fun hasCachedRootGrant(): Boolean = verifiedSuExecutable != null

    internal suspend fun pasteViaHelper(
        text: String,
        timeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
        holdBeforePasteMs: Long = 0L,
        clipLabel: String = PrivilegedClipboardHelper.newTransientClipLabel(),
    ): PasteResult {
        if (clipboardMutationBlocked) {
            throw DeviceControlException("CLIPBOARD_MUTATION_FORBIDDEN", "Clipboard writes are disabled in preserve mode")
        }
        val apkPath = apkPathProvider()?.takeIf { it.isNotBlank() && File(it).isFile }
            ?: return PasteResult.FAILED
        activeTransientClipLabels.add(clipLabel)
        var cleanInProcessExit = false
        return try {
            val script = pasteScriptBuilderOverride?.invoke(apkPath, clipLabel, holdBeforePasteMs)
                ?: PrivilegedClipboardHelper.buildPasteAppProcessScript(
                    apkPath = apkPath,
                    clipLabel = clipLabel,
                    holdBeforePasteMs = holdBeforePasteMs,
                )
            val res = requireTransport().execute(
                script = script,
                stdinBytes = text.toByteArray(StandardCharsets.UTF_8),
                timeoutMs = timeoutMs,
                maxStdoutBytes = 16 * 1024,
            )
            cleanInProcessExit = !res.cancelled && !res.timedOut && res.exitCode == 0
            when {
                res.cancelled || res.exitCode == 130 -> PasteResult.CANCELLED
                cleanInProcessExit -> PasteResult.SUCCESS
                else -> PasteResult.FAILED
            }
        } finally {
            withContext(NonCancellable) {
                activeTransientClipLabels.remove(clipLabel)
                if (!cleanInProcessExit) {
                    val scrubbedOk = withContext(Dispatchers.IO) {
                        val firstTry = runCatching {
                            launchOrGetAsyncScrubFuture(apkPath, clipLabel).get(2_500L, TimeUnit.MILLISECONDS)
                        }.getOrDefault(false)
                        if (firstTry) {
                            true
                        } else {
                            // Retry once synchronously if the first compensation raced with process teardown
                            executeOutOfProcessScrubSync(apkPath, clipLabel)
                        }
                    }
                    inFlightScrubFutures.remove(clipLabel)
                    if (!scrubbedOk) {
                        android.util.Log.w("RootDriver", "Temporary clipboard cleanup could not be confirmed")
                    }
                } else {
                    inFlightScrubFutures.remove(clipLabel)
                }
            }
        }
    }

    private val suTransport: CommandTransport by lazy {
        object : CommandTransport {
            override suspend fun execute(
                script: String,
                stdinBytes: ByteArray?,
                timeoutMs: Long,
                maxStdoutBytes: Int,
            ): RawCommandResult {
                val suBin = resolveSuBinary()
                val cmd = buildSuCommand(suBin, script)
                return executeLocalProcessCommand(
                    command = cmd,
                    stdinBytes = stdinBytes,
                    timeoutMs = timeoutMs,
                    maxStdoutBytes = maxStdoutBytes,
                    privilegedKillHook = { proc ->
                        killRootProcessGroupViaSu(suBin, proc)
                    },
                )
            }

            override suspend fun pasteUnicodeText(
                text: String,
                timeoutMs: Long,
            ): PasteResult = pasteViaHelper(
                text = text,
                timeoutMs = timeoutMs,
                holdBeforePasteMs = 0L,
            )

            override suspend fun dumpUiHierarchyXml(
                compact: Boolean,
                expectedPackage: String?,
                timeoutMs: Long,
                maxStdoutBytes: Int,
            ): RawCommandResult = executePrivilegedUiTreeDumpWithFallback(
                transport = this,
                apkPath = apkPathProvider(),
                compact = compact,
                expectedPackage = expectedPackage,
                timeoutMs = timeoutMs,
                maxStdoutBytes = maxStdoutBytes,
            )

            override fun killActiveCommands(): Int = 0
        }
    }

    override fun requireTransport(): CommandTransport =
        transportOverride ?: suTransport

    override fun killAllActiveProcesses(): Int {
        val pendingLabels = synchronized(activeTransientClipLabels) {
            activeTransientClipLabels.toSet()
        }
        // A failed child cancellation must not skip the independent clipboard cleanup.
        val killed = runCatching { super.killAllActiveProcesses() }
        if (pendingLabels.isNotEmpty()) {
            val apkPath = apkPathProvider()?.takeIf { it.isNotBlank() && File(it).isFile }
            if (apkPath != null) {
                // Kick off out-of-process `--scrub-label=<uuid>` asynchronously on a daemon thread so:
                // 1. `cancelActiveOperations()` returns in `< 100ms` without blocking on `app_process` startup;
                // 2. Even un-awaited paste coroutines still get scrubbed by the surviving controller;
                // 3. Awaited paste coroutines join the exact same future in `finally` before returning!
                synchronized(activeTransientClipLabels) {
                    for (label in pendingLabels) {
                        // The paste's finally may already have reaped its scrub while kill was waiting.
                        if (label in activeTransientClipLabels) launchOrGetAsyncScrubFuture(apkPath, label)
                    }
                }
            }
        }
        return killed.getOrThrow()
    }

    private fun launchOrGetAsyncScrubFuture(apkPath: String, clipLabel: String): CompletableFuture<Boolean> =
        inFlightScrubFutures.computeIfAbsent(clipLabel) {
            val fut = CompletableFuture<Boolean>()
            Thread(
                {
                    val ok = executeOutOfProcessScrubSync(apkPath, clipLabel)
                    fut.complete(ok)
                },
                "agydroid-root-clip-scrub",
            ).apply {
                isDaemon = true
                start()
            }
            fut
        }

    private fun executeOutOfProcessScrubSync(apkPath: String, clipLabel: String): Boolean {
        val custom = outOfProcessClipboardScrubber
        if (custom != null) {
            val suBin = verifiedSuExecutable ?: suBinaryCandidates.firstOrNull() ?: "su"
            return runCatching {
                custom.invoke(suBin, apkPath, clipLabel)
                true
            }.getOrDefault(false)
        }
        val suBin = runCatching { resolveSuBinary(timeoutMs = 1_500L) }.getOrNull() ?: return false
        val scrubScript = PrivilegedClipboardHelper.buildScrubLabelAppProcessScript(apkPath, clipLabel)
        return runCatching {
            val proc = ProcessBuilder(suBin, "-c", scrubScript).start()
            val exited = proc.waitFor(2_200L, TimeUnit.MILLISECONDS)
            if (!exited) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        }.getOrDefault(false)
    }

    suspend fun probeRootAccess(timeoutMs: Long = 3_500L): Boolean = withContext(Dispatchers.IO) {
        if (transportOverride != null) {
            return@withContext runCatching {
                val r = transportOverride.execute("id -u", timeoutMs = timeoutMs)
                !r.timedOut && r.exitCode == 0 && r.stdoutText.trim() == "0"
            }.getOrDefault(false)
        }
        runCatching {
            resolveSuBinary(timeoutMs = timeoutMs)
            true
        }.getOrDefault(false)
    }

    private fun resolveSuBinary(timeoutMs: Long = 3_500L): String {
        verifiedSuExecutable?.let { return it }
        for (candidate in suBinaryCandidates) {
            val ok = runCatching {
                val res = execProcessTracked(
                    processRegistry = Collections.synchronizedSet(mutableSetOf()),
                    command = buildSuCommand(candidate, "id -u"),
                    stdinBytes = null,
                    timeoutMs = timeoutMs,
                    maxStdoutBytes = 4096,
                )
                !res.timedOut && !res.cancelled && res.exitCode == 0 && res.stdoutText.trim() == "0"
            }.getOrDefault(false)
            if (ok) {
                verifiedSuExecutable = candidate
                return candidate
            }
        }
        throw DeviceControlException(
            errorCode = "ROOT_NOT_GRANTED",
            message = "Root access (`su -c`) is unavailable or has not been granted to io.evanescia.agydroid in Magisk/KernelSU/APatch",
        )
    }

    companion object {
        val DEFAULT_SU_CANDIDATES: List<String> = listOf(
            "su",
            "/system/bin/su",
            "/system/xbin/su",
            "/debug_ramdisk/su",
            "/sbin/su",
        )

        internal fun buildSuCommand(suBinary: String, script: String): List<String> =
            if (File("/system/bin/setsid").canExecute()) {
                listOf("/system/bin/setsid", suBinary, "-c", script)
            } else {
                listOf(suBinary, "-c", script)
            }

        /**
         * Terminates a `uid=0` process group spawned by `setsid su -c ...` from an unprivileged
         * Android app UID (`u0_a*`), where direct `Os.kill(-pgid, SIGKILL)` returns `EPERM`.
         */
        internal fun killRootProcessGroupViaSu(suBinary: String, proc: Process) {
            val pid = extractPidOrNull(proc)?.takeIf { it > 1L }
            if (pid == null) {
                check(!proc.isAlive) { "Cannot identify active Root process" }
                return
            }
            val killer = ProcessBuilder(
                suBinary,
                "-c",
                "kill -9 -$pid 2>/dev/null || kill -9 $pid 2>/dev/null",
            ).start()
            try {
                check(killer.waitFor(280L, TimeUnit.MILLISECONDS)) { "Root cancellation timed out" }
                check(killer.exitValue() == 0 || !proc.isAlive) { "Root cancellation failed" }
            } finally {
                if (killer.isAlive) killer.destroyForcibly()
            }
        }
    }
}
