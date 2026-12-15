package io.evanescia.agydroid.core.device.driver

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import io.evanescia.agydroid.core.device.DeviceControlException
import io.evanescia.agydroid.core.device.DeviceController
import io.evanescia.agydroid.core.device.DisplayScaler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import java.nio.charset.StandardCharsets

/**
 * Shizuku V2 privileged device driver (`uid=2000` `shell` via Wireless Debugging/ADB or `uid=0` via Sui/Root).
 * Connects to [ShizukuShellUserService] via `Shizuku.bindUserService` and supports instant `< 500ms`
 * active child process termination on emergency halt.
 */
class ShizukuDriver(
    private val appPackageName: String = DEFAULT_HOST_PACKAGE,
    private val versionCode: Int = 1,
    private val apkPathProvider: () -> String? = { null },
    displayScaler: DisplayScaler = DisplayScaler(),
    transportOverride: CommandTransport? = null,
) : ShellCommandDriver(displayScaler = displayScaler, transportOverride = transportOverride) {

    constructor(
        context: Context,
        displayScaler: DisplayScaler = DisplayScaler(),
    ) : this(
        appPackageName = context.packageName,
        versionCode = 1,
        apkPathProvider = { context.applicationInfo?.sourceDir },
        displayScaler = displayScaler,
        transportOverride = null,
    )

    override val capability: DeviceController.BackendCapability =
        DeviceController.BackendCapability.SHIZUKU_FULL

    private val bindMutex = Mutex()

    @Volatile
    private var activeBinder: IBinder? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

    private val binderTransport: CommandTransport by lazy {
        object : CommandTransport {
            override suspend fun execute(
                script: String,
                stdinBytes: ByteArray?,
                timeoutMs: Long,
                maxStdoutBytes: Int,
            ): RawCommandResult = withContext(Dispatchers.IO) {
                val binder = ensureUserServiceBound()
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                val pfd: ParcelFileDescriptor = try {
                    data.writeInterfaceToken(ShizukuShellUserService.DESCRIPTOR)
                    data.writeString(script)
                    if (stdinBytes != null) {
                        data.writeInt(1)
                        data.writeByteArray(stdinBytes)
                    } else {
                        data.writeInt(0)
                    }
                    data.writeLong(timeoutMs)
                    data.writeInt(maxStdoutBytes)

                    val ok = binder.transact(ShizukuShellUserService.TRANSACTION_EXEC_STREAM, data, reply, 0)
                    if (!ok) {
                        throw DeviceControlException("SHIZUKU_IPC_FAILED", "Shizuku UserService transact returned false")
                    }
                    reply.readException()
                    val hasFd = reply.readInt() != 0
                    if (!hasFd) {
                        throw DeviceControlException("SHIZUKU_IPC_FAILED", "Shizuku UserService returned no stream pipe")
                    }
                    ParcelFileDescriptor.CREATOR.createFromParcel(reply)
                } finally {
                    data.recycle()
                    reply.recycle()
                }

                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { inp ->
                    val stdoutLen = ShizukuShellUserService.readExactInt(inp)
                        ?: return@use RawCommandResult(
                            exitCode = -1,
                            stdoutBytes = ByteArray(0),
                            stderrText = "Shizuku stream closed prematurely",
                            timedOut = true,
                        )
                    if (stdoutLen < 0 || stdoutLen > maxStdoutBytes) {
                        throw DeviceControlException("SHIZUKU_STREAM_OVERFLOW", "Stdout length $stdoutLen out of bounds")
                    }
                    val outBytes = ShizukuShellUserService.readExactBytes(inp, stdoutLen)
                    val exitCode = ShizukuShellUserService.readExactInt(inp) ?: -1
                    val statusBits = inp.read().coerceAtLeast(0)
                    val timedOutFlag = (statusBits and 1) != 0
                    val cancelledFlag = (statusBits and 2) != 0
                    val errLen = (ShizukuShellUserService.readExactInt(inp) ?: 0).coerceIn(0, 64 * 1024)
                    val errBytes = ShizukuShellUserService.readExactBytes(inp, errLen)
                    RawCommandResult(
                        exitCode = exitCode,
                        stdoutBytes = outBytes,
                        stderrText = String(errBytes, StandardCharsets.UTF_8),
                        timedOut = timedOutFlag,
                        cancelled = cancelledFlag,
                    )
                }
            }

            override suspend fun pasteUnicodeText(
                text: String,
                timeoutMs: Long,
            ): PasteResult = pasteViaHelper(
                text = text,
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

            override fun killActiveCommands(): Int {
                val binder = activeBinder ?: return 0
                check(binder.isBinderAlive) { "Shizuku cancellation binder is unavailable" }
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                return try {
                    data.writeInterfaceToken(ShizukuShellUserService.DESCRIPTOR)
                    check(binder.transact(ShizukuShellUserService.TRANSACTION_KILL_ALL, data, reply, 0)) {
                        "Shizuku cancellation request was rejected"
                    }
                    reply.readException()
                    reply.readInt()
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            }
        }
    }

    override fun requireTransport(): CommandTransport =
        transportOverride ?: binderTransport

    internal suspend fun pasteViaHelper(
        text: String,
        holdBeforePasteMs: Long = 0L,
        clipLabel: String = PrivilegedClipboardHelper.newTransientClipLabel(),
    ): PasteResult = withContext(Dispatchers.IO) {
        if (clipboardMutationBlocked) {
            throw DeviceControlException("CLIPBOARD_MUTATION_FORBIDDEN", "Clipboard writes are disabled in preserve mode")
        }
        val binder = ensureUserServiceBound()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ShizukuShellUserService.DESCRIPTOR)
            data.writeString(text)
            data.writeString(clipLabel)
            data.writeLong(holdBeforePasteMs)
            val ok = binder.transact(ShizukuShellUserService.TRANSACTION_PASTE_UNICODE, data, reply, 0)
            if (!ok) return@withContext PasteResult.FAILED
            reply.readException()
            when (PrivilegedClipboardHelper.PasteStatus.fromWireCode(reply.readInt())) {
                PrivilegedClipboardHelper.PasteStatus.SUCCESS -> PasteResult.SUCCESS
                PrivilegedClipboardHelper.PasteStatus.CANCELLED -> PasteResult.CANCELLED
                PrivilegedClipboardHelper.PasteStatus.FAILED -> PasteResult.FAILED
            }
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    override fun killAllActiveProcesses(): Int {
        val superKilled = super.killAllActiveProcesses()
        val remoteKilled = if (transportOverride == null) {
            binderTransport.killActiveCommands()
        } else {
            0
        }
        return superKilled + remoteKilled
    }

    fun isAvailableAndGranted(): Boolean = isShizukuReadyAndGranted()

    private suspend fun ensureUserServiceBound(): IBinder {
        activeBinder?.takeIf { it.isBinderAlive }?.let { return it }

        return bindMutex.withLock {
            activeBinder?.takeIf { it.isBinderAlive }?.let { return@withLock it }

            if (!isShizukuReadyAndGranted()) {
                throw DeviceControlException(
                    errorCode = "SHIZUKU_NOT_READY",
                    message = "Shizuku service is not running or permission has not been granted to AgyDroid",
                )
            }

            val deferred = CompletableDeferred<IBinder>()
            val args = buildUserServiceArgs()
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    if (service != null && service.isBinderAlive) {
                        activeBinder = service
                        deferred.complete(service)
                    } else {
                        deferred.completeExceptionally(
                            DeviceControlException("SHIZUKU_BIND_FAILED", "Received dead or null Shizuku UserService binder"),
                        )
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    activeBinder = null
                }
            }
            activeConnection = conn

            withContext(Dispatchers.Main.immediate) {
                Shizuku.bindUserService(args, conn)
            }

            withTimeout(6_000L) {
                deferred.await()
            }
        }
    }

    fun unbindQuietly() {
        val conn = activeConnection ?: return
        activeConnection = null
        activeBinder = null
        runCatching {
            val args = buildUserServiceArgs()
            Handler(Looper.getMainLooper()).post {
                runCatching { Shizuku.unbindUserService(args, conn, true) }
            }
        }
    }

    private fun buildUserServiceArgs(): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(
            ComponentName(appPackageName, ShizukuShellUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_ctrl")
            .version(versionCode)

    companion object {
        private const val DEFAULT_HOST_PACKAGE = "io.evanescia.agydroid"

        fun isShizukuBinderAlive(): Boolean =
            runCatching { Shizuku.pingBinder() }.getOrDefault(false)

        fun isShizukuReadyAndGranted(): Boolean =
            runCatching {
                Shizuku.pingBinder() && !Shizuku.isPreV11() &&
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)

        fun requestPermissionIfAlive(requestCode: Int = 5001): Boolean =
            runCatching {
                if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
                Shizuku.requestPermission(requestCode)
                true
            }.getOrDefault(false)
    }
}
