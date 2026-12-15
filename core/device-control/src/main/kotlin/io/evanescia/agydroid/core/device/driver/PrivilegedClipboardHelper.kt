package io.evanescia.agydroid.core.device.driver

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.IBinder
import android.os.PersistableBundle
import android.os.Process
import android.system.Os
import android.view.KeyEvent
import androidx.annotation.Keep
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Runs inside a privileged `app_process` (`Shizuku` `uid=2000` or `Root` `uid=0` dropped to `2000`)
 * to inject arbitrary UTF-8 / Chinese / CJK / multiline text reliably on Android 9–16 ROMs.
 *
 * Security & privacy invariants:
 * 1. Tags every transient `ClipData` with a unique per-operation label (`agydroid-transient:<uuid>`)
 *    and `ClipDescription.EXTRA_IS_SENSITIVE = true`;
 * 2. Coordinates cancellation and `/system/bin/input keyevent KEYCODE_PASTE` process creation under
 *    [PasteOperationHandle]'s mutual-exclusion lock so emergency stop (`KILL_ALL`) before dispatch
 *    guarantees **zero** subsequent `KEYCODE_PASTE` subprocesses are spawned;
 * 3. Scrubs **only** when the currently active clipboard item is positively read and its label matches
 *    the transient operation label — when clipboard read fails (`UNVERIFIED_READ_FAILED`), refuses to
 *    blindly clear user clipboard contents and reports an observable cleanup failure (`false` / exit `4`);
 * 5. Never dispatches `KEYCODE_ENTER` internally — optional trailing `ENTER` is gated separately
 *    by `ShellCommandDriver.inputText` after re-verifying window, session, and turn state.
 */
@Keep
object PrivilegedClipboardHelper {
    private const val SHELL_UID = 2000
    private const val SHELL_PACKAGE = "com.android.shell"
    const val TRANSIENT_LABEL_PREFIX = "agydroid-transient:"
    private const val ARG_LABEL_PREFIX = "--label="
    private const val ARG_SCRUB_LABEL_PREFIX = "--scrub-label="
    private const val ARG_HOLD_MS_PREFIX = "--hold-before-paste-ms="

    internal val DEFAULT_PASTE_KEY_COMMAND: List<String> = listOf(
        "/system/bin/input",
        "keyevent",
        KeyEvent.KEYCODE_PASTE.toString(),
    )

    enum class PasteStatus(val wireCode: Int) {
        FAILED(0),
        SUCCESS(1),
        CANCELLED(2),
        ;

        companion object {
            fun fromWireCode(code: Int): PasteStatus = when (code) {
                1 -> SUCCESS
                2 -> CANCELLED
                else -> FAILED
            }
        }
    }

    enum class ScrubResult(val scrubConfirmed: Boolean, val wireCode: Int) {
        CLEARED_MATCHING(scrubConfirmed = true, wireCode = 1),
        PRESERVED_UNRELATED_OR_EMPTY(scrubConfirmed = true, wireCode = 2),
        UNVERIFIED_READ_FAILED(scrubConfirmed = false, wireCode = 3),
        CLEAR_FAILED(scrubConfirmed = false, wireCode = 4),
        ;

        companion object {
            fun fromWireCode(code: Int): ScrubResult = entries.firstOrNull { it.wireCode == code } ?: CLEAR_FAILED
        }
    }

    interface ClipboardBackend {
        /**
         * Reads the active primary clipboard label.
         * Returns `(true, labelOrNullWhenEmpty)` when the read succeeded, or `(false, null)` when
         * clipboard state could not be read/verified.
         */
        fun readActiveClipLabel(): Pair<Boolean, String?>

        fun setPlainTextClip(label: String, text: String, sensitive: Boolean): Boolean

        fun clearPrimaryClip(): Boolean
    }

    /**
     * Mutual-exclusion handle binding an in-flight paste operation in `ShizukuShellUserService`
     * (or unit tests) so operation cancellation and `KEYCODE_PASTE` subprocess creation cannot race.
     */
    class PasteOperationHandle(
        val clipLabel: String = newTransientClipLabel(),
    ) {
        private val gateLock = Any()
        private val cancelLatch = CountDownLatch(1)
        private var cancelled = false
        private var workerThread: Thread? = null
        private var dispatchedEntry: ShellCommandDriver.TrackedProcessEntry? = null

        @Volatile
        internal var onBeforeDispatchHook: (() -> Unit)? = null

        fun attachCurrentThread() = synchronized(gateLock) {
            workerThread = Thread.currentThread()
            if (cancelled) {
                cancelLatch.countDown()
            }
        }

        fun detachCurrentThread() = synchronized(gateLock) {
            if (workerThread === Thread.currentThread()) {
                workerThread = null
            }
        }

        fun isCancelled(): Boolean = synchronized(gateLock) { cancelled }

        /**
         * Waits up to [holdMs] before dispatching `KEYCODE_PASTE`. Wakes immediately (`< 1ms`)
         * and returns `false` if [cancelAndExtractProcessEntry] is triggered or the thread is interrupted.
         */
        fun awaitHoldOrCancel(holdMs: Long): Boolean {
            if (isCancelled()) return false
            if (holdMs <= 0L) return !isCancelled()
            return try {
                val triggered = cancelLatch.await(holdMs, TimeUnit.MILLISECONDS)
                !triggered && !isCancelled()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        /**
         * Atomically checks `!cancelled`, starts the subprocess via [starter], and registers the
         * resulting [ShellCommandDriver.TrackedProcessEntry] in [processRegistry] under [gateLock].
         * If [cancelAndExtractProcessEntry] ran first, [starter] is NEVER called.
         */
        internal fun tryStartDispatchedProcess(
            processRegistry: MutableSet<ShellCommandDriver.TrackedProcessEntry>,
            starter: () -> java.lang.Process,
        ): ShellCommandDriver.TrackedProcessEntry? = synchronized(gateLock) {
            if (cancelled) {
                return null
            }
            val proc = starter()
            val entry = ShellCommandDriver.TrackedProcessEntry(proc)
            dispatchedEntry = entry
            processRegistry.add(entry)
            entry
        }

        /**
         * Marks this paste operation cancelled under [gateLock], wakes any pre-dispatch hold wait,
         * and returns `(wasNewlyCancelled, alreadyDispatchedProcessEntry)`.
         */
        internal fun cancelAndExtractProcessEntry(): Pair<Boolean, ShellCommandDriver.TrackedProcessEntry?> =
            synchronized(gateLock) {
                val newlyCancelled = !cancelled
                cancelled = true
                cancelLatch.countDown()
                workerThread?.interrupt()
                val entry = dispatchedEntry
                entry?.cancelled?.set(true)
                newlyCancelled to entry
            }
    }

    @Keep
    @JvmStatic
    fun main(args: Array<String>) {
        // Drop dedicated Root `app_process` (`uid=0`) to `shell` (`uid=2000`, `com.android.shell`),
        // because Android 10-16 `ClipboardService` checks `PackageManager.checkPermission(READ_CLIPBOARD_IN_BACKGROUND, pkg)`:
        // `"com.android.shell"` holds `READ_CLIPBOARD_IN_BACKGROUND` + `INJECT_EVENTS`, whereas `"root"` is not a package
        // and silently receives `null` on `getPrimaryClip` / `getPrimaryClipDescription`.
        if (Process.myUid() == 0) {
            // These calls change the whole helper process's credentials, not just its effective UID.
            @Suppress("DEPRECATION")
            try {
                Os.setgid(SHELL_UID)
                Os.setuid(SHELL_UID)
            } catch (_: android.system.ErrnoException) {
                kotlin.system.exitProcess(2)
            }
        }

        val scrubLabel = args
            .firstOrNull { it.startsWith(ARG_SCRUB_LABEL_PREFIX) }
            ?.removePrefix(ARG_SCRUB_LABEL_PREFIX)
            ?.trim()
        if (!scrubLabel.isNullOrEmpty()) {
            val res = scrubTransientClipDetailed(scrubLabel)
            val code = when (res) {
                ScrubResult.CLEARED_MATCHING, ScrubResult.PRESERVED_UNRELATED_OR_EMPTY -> 0
                ScrubResult.UNVERIFIED_READ_FAILED -> 4
                ScrubResult.CLEAR_FAILED -> 2
            }
            System.exit(code)
            return
        }

        val explicitLabel = args
            .firstOrNull { it.startsWith(ARG_LABEL_PREFIX) }
            ?.removePrefix(ARG_LABEL_PREFIX)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: newTransientClipLabel()

        val holdBeforePasteMs = args
            .firstOrNull { it.startsWith(ARG_HOLD_MS_PREFIX) }
            ?.removePrefix(ARG_HOLD_MS_PREFIX)
            ?.toLongOrNull()
            ?.coerceIn(0L, 10_000L)
            ?: 0L

        val text = System.`in`.bufferedReader(StandardCharsets.UTF_8).readText()
        if (text.isEmpty()) {
            System.exit(0)
            return
        }
        val status = pasteUnicodeTextInPrivilegedProcess(
            text = text,
            clipLabel = explicitLabel,
            processRegistry = null,
            holdBeforePasteMs = holdBeforePasteMs,
        )
        val exitCode = when (status) {
            PasteStatus.SUCCESS -> 0
            PasteStatus.CANCELLED -> 130
            PasteStatus.FAILED -> 2
        }
        System.exit(exitCode)
    }

    internal fun newTransientClipLabel(): String =
        "$TRANSIENT_LABEL_PREFIX${UUID.randomUUID()}"

    internal fun pasteUnicodeTextInPrivilegedProcess(
        text: String,
        clipLabel: String = newTransientClipLabel(),
        processRegistry: MutableSet<ShellCommandDriver.TrackedProcessEntry>? = null,
        holdBeforePasteMs: Long = 0L,
        operationHandle: PasteOperationHandle? = null,
        pasteCommand: List<String> = DEFAULT_PASTE_KEY_COMMAND,
        clipboardBackend: ClipboardBackend = SystemBinderClipboardBackend,
    ): PasteStatus {
        if (!clipLabel.startsWith(TRANSIENT_LABEL_PREFIX)) return PasteStatus.FAILED
        operationHandle?.attachCurrentThread()
        try {
            if (operationHandle?.isCancelled() == true) {
                return PasteStatus.CANCELLED
            }
            val clipSet = clipboardBackend.setPlainTextClip(label = clipLabel, text = text, sensitive = true)
            if (!clipSet) {
                return PasteStatus.FAILED
            }

            val effectiveRegistry = processRegistry
                ?: Collections.synchronizedSet(mutableSetOf<ShellCommandDriver.TrackedProcessEntry>())
            val cleanupHook = Thread {
                runCatching { scrubTransientClipDetailed(clipLabel, clipboardBackend) }
            }
            runCatching { Runtime.getRuntime().addShutdownHook(cleanupHook) }

            val scrubbed: Boolean
            try {
                if (operationHandle?.isCancelled() == true) {
                    return PasteStatus.CANCELLED
                }
                if (holdBeforePasteMs > 0L) {
                    if (operationHandle != null) {
                        if (!operationHandle.awaitHoldOrCancel(holdBeforePasteMs)) {
                            return PasteStatus.CANCELLED
                        }
                    } else {
                        try {
                            Thread.sleep(holdBeforePasteMs)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return PasteStatus.CANCELLED
                        }
                    }
                }

                operationHandle?.onBeforeDispatchHook?.invoke()
                if (operationHandle?.isCancelled() == true) {
                    return PasteStatus.CANCELLED
                }

                val pasteRes = ShellCommandDriver.execProcessTracked(
                    processRegistry = effectiveRegistry,
                    command = pasteCommand,
                    stdinBytes = null,
                    timeoutMs = 5_000L,
                    maxStdoutBytes = 4096,
                    processStarterGate = if (operationHandle != null) {
                        { starter -> operationHandle.tryStartDispatchedProcess(effectiveRegistry, starter) }
                    } else {
                        { starter ->
                            val proc = starter()
                            val entry = ShellCommandDriver.TrackedProcessEntry(proc)
                            effectiveRegistry.add(entry)
                            entry
                        }
                    },
                )
                if (pasteRes.cancelled || operationHandle?.isCancelled() == true) {
                    return PasteStatus.CANCELLED
                }
                if (pasteRes.timedOut || pasteRes.exitCode != 0) {
                    return PasteStatus.FAILED
                }
                try {
                    Thread.sleep(30L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            } finally {
                scrubbed = runCatching {
                    scrubTransientClipDetailed(clipLabel, clipboardBackend).scrubConfirmed
                }.getOrDefault(false)
                runCatching {
                    Runtime.getRuntime().removeShutdownHook(cleanupHook)
                }
            }
            return if (scrubbed) PasteStatus.SUCCESS else PasteStatus.FAILED
        } finally {
            operationHandle?.detachCurrentThread()
        }
    }

    /**
     * Clears primary clipboard **only** when the active clipboard item can be positively read and its
     * label equals [expectedLabel]. If reading fails (`UNVERIFIED_READ_FAILED`), refuses to clear or
     * overwrite so user clipboard data is never clobbered blindly.
     */
    internal fun scrubTransientClipDetailed(
        expectedLabel: String,
        clipboardBackend: ClipboardBackend = SystemBinderClipboardBackend,
    ): ScrubResult {
        val cleanExpected = expectedLabel.trim()
        if (!cleanExpected.startsWith(TRANSIENT_LABEL_PREFIX)) {
            return ScrubResult.PRESERVED_UNRELATED_OR_EMPTY
        }
        val (readOk, currentLabel) = clipboardBackend.readActiveClipLabel()
        if (!readOk) {
            return ScrubResult.UNVERIFIED_READ_FAILED
        }
        if (currentLabel == null || currentLabel != cleanExpected) {
            return ScrubResult.PRESERVED_UNRELATED_OR_EMPTY
        }
        return if (clipboardBackend.clearPrimaryClip()) {
            ScrubResult.CLEARED_MATCHING
        } else {
            ScrubResult.CLEAR_FAILED
        }
    }

    internal fun scrubTransientClipIfLabelMatches(
        expectedLabel: String,
        clipboardBackend: ClipboardBackend = SystemBinderClipboardBackend,
    ): Boolean = scrubTransientClipDetailed(expectedLabel, clipboardBackend).scrubConfirmed

    internal object SystemBinderClipboardBackend : ClipboardBackend {
        override fun readActiveClipLabel(): Pair<Boolean, String?> {
            val (callingPackages, userId) = resolvePrivilegedCallerIdentity()
            val (descReadOk, activeDesc) = getPrimaryClipDescriptionCompat(callingPackages, userId)
            if (descReadOk) {
                return if (activeDesc == null) {
                    true to null
                } else {
                    true to (activeDesc.label?.toString() ?: "")
                }
            }
            val (clipReadOk, activeClip) = getPrimaryClipCompat(callingPackages, userId)
            if (clipReadOk) {
                return if (activeClip == null || activeClip.itemCount <= 0) {
                    true to null
                } else {
                    true to (activeClip.description?.label?.toString() ?: "")
                }
            }
            return false to null
        }

        override fun setPlainTextClip(label: String, text: String, sensitive: Boolean): Boolean {
            val (callingPackages, userId) = resolvePrivilegedCallerIdentity()
            return setPrimaryClipCompat(
                clip = buildClipData(label = label, text = text, sensitive = sensitive),
                callingPackages = callingPackages,
                userId = userId,
            )
        }

        override fun clearPrimaryClip(): Boolean {
            val (callingPackages, userId) = resolvePrivilegedCallerIdentity()
            return clearPrimaryClipCompat(callingPackages, userId)
        }
    }

    private fun resolvePrivilegedCallerIdentity(): Pair<List<String>, Int> {
        val myUid = Process.myUid()
        val userId = myUid / 100_000
        val callingPackages = if (myUid == 0) {
            listOf("root", SHELL_PACKAGE, "android")
        } else {
            listOf(SHELL_PACKAGE)
        }
        return callingPackages to userId
    }

    private fun buildClipData(label: String, text: String, sensitive: Boolean): ClipData {
        val clip = ClipData.newPlainText(label, text)
        if (sensitive) {
            runCatching {
                val extras = PersistableBundle().apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    } else {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                }
                clip.description.extras = extras
            }
        }
        return clip
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun resolveClipboardInterface(): Any? = runCatching {
        val smClass = Class.forName("android.os.ServiceManager")
        val getService = smClass.getMethod("getService", String::class.java)
        val binder = getService.invoke(null, "clipboard") as? IBinder ?: return null
        val stubClass = Class.forName("android.content.IClipboard\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        asInterface.invoke(null, binder)
    }.getOrNull()

    private fun buildIClipboardMethodArgs(
        paramTypes: Array<Class<*>>,
        clip: ClipData?,
        callingPackage: String,
        userId: Int,
        booleanDefault: Boolean = true,
    ): Array<Any?>? {
        val args = arrayOfNulls<Any?>(paramTypes.size)
        var stringIdx = 0
        var intIdx = 0
        var sawClip = false
        for (i in paramTypes.indices) {
            val pt = paramTypes[i]
            args[i] = when {
                pt == ClipData::class.java -> {
                    if (clip == null) return null
                    sawClip = true
                    clip
                }
                pt == String::class.java -> {
                    if (stringIdx++ == 0) callingPackage else null
                }
                pt == Int::class.javaPrimitiveType -> {
                    // 1st int is userId, 2nd int (Android 14+) is deviceId (DEVICE_ID_DEFAULT = 0)
                    if (intIdx++ == 0) userId else 0
                }
                pt == Boolean::class.javaPrimitiveType -> booleanDefault
                !pt.isPrimitive -> null
                else -> return null
            }
        }
        if (clip != null && !sawClip) return null
        return args
    }

    private fun getPrimaryClipDescriptionCompat(
        callingPackages: List<String>,
        userId: Int,
    ): Pair<Boolean, ClipDescription?> {
        val iClipboard = resolveClipboardInterface() ?: return false to null
        val methods = iClipboard.javaClass.methods
            .filter { it.name == "getPrimaryClipDescription" }
            .sortedByDescending { it.parameterTypes.size }
        for (pkg in callingPackages) {
            for (method in methods) {
                val args = buildIClipboardMethodArgs(method.parameterTypes, null, pkg, userId) ?: continue
                val res = runCatching { method.invoke(iClipboard, *args) as? ClipDescription }
                if (res.isSuccess) {
                    return true to res.getOrNull()
                }
            }
        }
        return false to null
    }

    private fun getPrimaryClipCompat(
        callingPackages: List<String>,
        userId: Int,
    ): Pair<Boolean, ClipData?> {
        val iClipboard = resolveClipboardInterface() ?: return false to null
        val methods = iClipboard.javaClass.methods
            .filter { it.name == "getPrimaryClip" }
            .sortedByDescending { it.parameterTypes.size }
        for (pkg in callingPackages) {
            for (method in methods) {
                val args = buildIClipboardMethodArgs(method.parameterTypes, null, pkg, userId) ?: continue
                val res = runCatching { method.invoke(iClipboard, *args) as? ClipData }
                if (res.isSuccess) {
                    return true to res.getOrNull()
                }
            }
        }
        return false to null
    }

    private fun setPrimaryClipCompat(
        clip: ClipData,
        callingPackages: List<String>,
        userId: Int,
    ): Boolean {
        val iClipboard = resolveClipboardInterface() ?: return false
        val methods = iClipboard.javaClass.methods
            .filter { it.name == "setPrimaryClip" }
            .sortedByDescending { it.parameterTypes.size }
        for (pkg in callingPackages) {
            for (method in methods) {
                val args = buildIClipboardMethodArgs(method.parameterTypes, clip, pkg, userId, booleanDefault = true)
                    ?: continue
                val succeeded = runCatching {
                    method.invoke(iClipboard, *args)
                    true
                }.getOrDefault(false)
                if (succeeded) return true
            }
        }
        return false
    }

    private fun clearPrimaryClipCompat(
        callingPackages: List<String>,
        userId: Int,
    ): Boolean {
        val iClipboard = resolveClipboardInterface() ?: return false
        val clearMethods = iClipboard.javaClass.methods
            .filter { it.name == "clearPrimaryClip" }
            .sortedByDescending { it.parameterTypes.size }
        for (pkg in callingPackages) {
            for (method in clearMethods) {
                val args = buildIClipboardMethodArgs(method.parameterTypes, null, pkg, userId) ?: continue
                if (runCatching { method.invoke(iClipboard, *args); true }.getOrDefault(false)) {
                    return true
                }
            }
        }
        return setPrimaryClipCompat(
            buildClipData(TRANSIENT_LABEL_PREFIX + "cleared", "", sensitive = true),
            callingPackages,
            userId,
        )
    }

    private fun buildDalvikCachePreamble(): String =
        "mkdir -p /data/local/tmp/dalvik-cache 2>/dev/null; chmod 0777 /data/local/tmp/dalvik-cache 2>/dev/null; export ANDROID_DATA=/data/local/tmp; "

    internal fun buildPasteAppProcessScript(
        apkPath: String,
        clipLabel: String,
        holdBeforePasteMs: Long = 0L,
    ): String {
        val escapedApk = apkPath.replace("'", "'\\''")
        val escapedLabel = clipLabel.replace("'", "'\\''")
        val helperClass = PrivilegedClipboardHelper::class.java.name
        val holdArg = if (holdBeforePasteMs > 0L) " $ARG_HOLD_MS_PREFIX$holdBeforePasteMs" else ""
        return "${buildDalvikCachePreamble()}CLASSPATH='$escapedApk' exec /system/bin/app_process /system/bin $helperClass $ARG_LABEL_PREFIX'$escapedLabel'$holdArg"
    }

    internal fun buildScrubLabelAppProcessScript(
        apkPath: String,
        clipLabel: String,
    ): String {
        val escapedApk = apkPath.replace("'", "'\\''")
        val escapedLabel = clipLabel.replace("'", "'\\''")
        val helperClass = PrivilegedClipboardHelper::class.java.name
        return "${buildDalvikCachePreamble()}CLASSPATH='$escapedApk' exec /system/bin/app_process /system/bin $helperClass $ARG_SCRUB_LABEL_PREFIX'$escapedLabel'"
    }
}
