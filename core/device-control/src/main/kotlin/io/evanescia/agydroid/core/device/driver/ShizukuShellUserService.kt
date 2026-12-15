package io.evanescia.agydroid.core.device.driver

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.Process
import androidx.annotation.Keep
import java.util.Collections

/**
 * Privileged Binder service instantiated inside Shizuku's `app_process` (`uid=2000` `shell` or
 * `uid=0` `root`) via `Shizuku.bindUserService`.
 *
 * Uses `ParcelFileDescriptor.createPipe()` for command `stdout` streaming so large in-memory
 * `screencap -p` PNG frames (`4–8 MB`) never trigger Android's `1 MB` Binder `TransactionTooLargeException`,
 * while keeping `100%` of screenshot and UI-tree bytes strictly in RAM.
 */
@Keep
class ShizukuShellUserService : Binder {
    private val activeProcesses = Collections.synchronizedSet(
        mutableSetOf<ShellCommandDriver.TrackedProcessEntry>(),
    )
    private val activeClipLabels = Collections.synchronizedSet(
        LinkedHashSet<String>(),
    )
    private val activePasteHandles = Collections.synchronizedSet(
        mutableSetOf<PrivilegedClipboardHelper.PasteOperationHandle>(),
    )

    @Keep
    constructor() : super()

    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    internal fun cancelAllPasteOperationsAndProcesses(
        clipboardBackend: PrivilegedClipboardHelper.ClipboardBackend = PrivilegedClipboardHelper.SystemBinderClipboardBackend,
    ): Int {
        val pasteHandlesSnapshot = synchronized(activePasteHandles) {
            activePasteHandles.toList()
        }
        var cancelledPasteOps = 0
        for (handle in pasteHandlesSnapshot) {
            val (newlyCancelled, dispatchedEntry) = handle.cancelAndExtractProcessEntry()
            if (newlyCancelled) {
                cancelledPasteOps += 1
            }
            if (dispatchedEntry != null) {
                activeProcesses.remove(dispatchedEntry)
                runCatching { dispatchedEntry.privilegedKillHook?.invoke(dispatchedEntry.process) }
                ShellCommandDriver.forceKillProcessAndGroup(dispatchedEntry.process)
            }
        }
        val killedProcesses = ShellCommandDriver.killTrackedLocalProcesses(activeProcesses)
        scrubAllActiveTransientClips(clipboardBackend)
        return cancelledPasteOps + killedProcesses
    }

    internal fun executePasteUnicodeOperation(
        text: String,
        requestedLabel: String = "",
        holdBeforePasteMs: Long = 0L,
        pasteCommand: List<String> = PrivilegedClipboardHelper.DEFAULT_PASTE_KEY_COMMAND,
        clipboardBackend: PrivilegedClipboardHelper.ClipboardBackend = PrivilegedClipboardHelper.SystemBinderClipboardBackend,
        onHandleRegisteredHook: ((PrivilegedClipboardHelper.PasteOperationHandle) -> Unit)? = null,
    ): PrivilegedClipboardHelper.PasteStatus {
        val clipLabel = requestedLabel.ifEmpty { PrivilegedClipboardHelper.newTransientClipLabel() }
        val handle = PrivilegedClipboardHelper.PasteOperationHandle(clipLabel = clipLabel)
        activeClipLabels.add(clipLabel)
        activePasteHandles.add(handle)
        return try {
            onHandleRegisteredHook?.invoke(handle)
            PrivilegedClipboardHelper.pasteUnicodeTextInPrivilegedProcess(
                text = text,
                clipLabel = clipLabel,
                processRegistry = activeProcesses,
                holdBeforePasteMs = holdBeforePasteMs,
                operationHandle = handle,
                pasteCommand = pasteCommand,
                clipboardBackend = clipboardBackend,
            )
        } finally {
            activePasteHandles.remove(handle)
            activeClipLabels.remove(clipLabel)
            runCatching {
                PrivilegedClipboardHelper.scrubTransientClipDetailed(clipLabel, clipboardBackend)
            }
        }
    }

    private fun scrubAllActiveTransientClips(
        clipboardBackend: PrivilegedClipboardHelper.ClipboardBackend = PrivilegedClipboardHelper.SystemBinderClipboardBackend,
    ) {
        val labels = synchronized(activeClipLabels) { activeClipLabels.toList() }
        for (lbl in labels) {
            runCatching { PrivilegedClipboardHelper.scrubTransientClipDetailed(lbl, clipboardBackend) }
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        return when (code) {
            USER_SERVICE_TRANSACTION_DESTROY -> {
                cancelAllPasteOperationsAndProcesses()
                reply?.writeNoException()
                true
            }

            TRANSACTION_PING -> {
                data.enforceInterface(DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeInt(Process.myUid())
                true
            }

            TRANSACTION_KILL_ALL -> {
                data.enforceInterface(DESCRIPTOR)
                val killed = cancelAllPasteOperationsAndProcesses()
                reply?.writeNoException()
                reply?.writeInt(killed)
                true
            }

            TRANSACTION_PASTE_UNICODE -> {
                data.enforceInterface(DESCRIPTOR)
                val text = data.readString().orEmpty()
                val requestedLabel = data.readString().orEmpty()
                val holdBeforePasteMs = data.readLong()
                val status = executePasteUnicodeOperation(
                    text = text,
                    requestedLabel = requestedLabel,
                    holdBeforePasteMs = holdBeforePasteMs,
                )
                reply?.writeNoException()
                reply?.writeInt(status.wireCode)
                true
            }

            TRANSACTION_EXEC_STREAM -> {
                data.enforceInterface(DESCRIPTOR)
                val script = data.readString().orEmpty()
                val hasStdin = data.readInt() != 0
                val stdinBytes = if (hasStdin) data.createByteArray() else null
                val timeoutMs = data.readLong()
                val maxStdoutBytes = data.readInt()

                val pipe = ParcelFileDescriptor.createPipe()
                val readEnd = pipe[0]
                val writeEnd = pipe[1]

                Thread(
                    {
                        try {
                            val cmd = buildSetsidShCommand(script)
                            val res = ShellCommandDriver.execProcessTracked(
                                processRegistry = activeProcesses,
                                command = cmd,
                                stdinBytes = stdinBytes,
                                timeoutMs = timeoutMs,
                                maxStdoutBytes = maxStdoutBytes,
                            )
                            ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { out ->
                                writeExactInt(out, res.stdoutBytes.size)
                                out.write(res.stdoutBytes)
                                val errBytes = res.stderrText.toByteArray(Charsets.UTF_8)
                                writeExactInt(out, res.exitCode)
                                val statusBits = (if (res.timedOut) 1 else 0) or (if (res.cancelled) 2 else 0)
                                out.write(statusBits)
                                writeExactInt(out, errBytes.size)
                                out.write(errBytes)
                                out.flush()
                            }
                        } catch (_: Throwable) {
                            runCatching { writeEnd.close() }
                        }
                    },
                    "agydroid-shizuku-exec",
                ).apply {
                    isDaemon = true
                    start()
                }

                reply?.writeNoException()
                if (reply != null) {
                    reply.writeInt(1)
                    readEnd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                }
                runCatching { readEnd.close() }
                true
            }

            else -> super.onTransact(code, data, reply, flags)
        }
    }

    companion object {
        const val DESCRIPTOR = "io.evanescia.agydroid.core.device.driver.IShizukuShellUserService"

        // Matches upstream `ShizukuApiConstants.USER_SERVICE_TRANSACTION_destroy` (`FIRST_CALL_TRANSACTION + 16777114 = 16777115`)
        const val USER_SERVICE_TRANSACTION_DESTROY = IBinder.FIRST_CALL_TRANSACTION + 16777114
        const val TRANSACTION_PING = IBinder.FIRST_CALL_TRANSACTION + 1
        const val TRANSACTION_EXEC_STREAM = IBinder.FIRST_CALL_TRANSACTION + 2
        const val TRANSACTION_PASTE_UNICODE = IBinder.FIRST_CALL_TRANSACTION + 3
        const val TRANSACTION_KILL_ALL = IBinder.FIRST_CALL_TRANSACTION + 4

        internal fun buildSetsidShCommand(script: String): List<String> =
            if (java.io.File("/system/bin/setsid").canExecute()) {
                listOf("/system/bin/setsid", "/system/bin/sh", "-c", script)
            } else {
                listOf("/system/bin/sh", "-c", script)
            }

        internal fun writeExactInt(out: java.io.OutputStream, v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }

        internal fun readExactInt(inp: java.io.InputStream): Int? {
            val b0 = inp.read()
            if (b0 < 0) return null
            val b1 = inp.read()
            val b2 = inp.read()
            val b3 = inp.read()
            if (b1 < 0 || b2 < 0 || b3 < 0) return null
            return ((b0 and 0xFF) shl 24) or
                ((b1 and 0xFF) shl 16) or
                ((b2 and 0xFF) shl 8) or
                (b3 and 0xFF)
        }

        internal fun readExactBytes(inp: java.io.InputStream, len: Int): ByteArray {
            if (len <= 0) return ByteArray(0)
            val buf = ByteArray(len)
            var off = 0
            while (off < len) {
                val n = inp.read(buf, off, len - off)
                if (n < 0) throw java.io.EOFException("Unexpected pipe EOF after $off/$len bytes")
                off += n
            }
            return buf
        }
    }
}
