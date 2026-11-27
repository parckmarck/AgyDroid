package io.evanescia.agydroid.core.runtime

import android.annotation.SuppressLint
import java.io.File

/**
 * Centralized runtime path layout under `/data/data/io.evanescia.agydroid`.
 */
data class RuntimePaths(
    val appDataDir: File,
    val nativeLibraryDir: String,
) {
    val cacheDir: File get() = File(appDataDir, "cache")
    val aptArchivesPartialDir: File get() = File(cacheDir, "apt/archives/partial")

    val filesDir: File get() = File(appDataDir, "files")
    val termuxCompatRootDir: File get() = File(filesDir, "termux-root")
    val usrDir: File get() = File(filesDir, "usr")
    val usrStagingDir: File get() = File(filesDir, "usr.staging")
    val usrOldDir: File get() = File(filesDir, "usr.old")
    val usrTmpDir: File get() = File(usrDir, "tmp")
    val bootstrapVersionFile: File get() = File(usrDir, ".bootstrap_version")
    val resolvConfFile: File get() = File(usrDir, "etc/resolv.conf")
    val usrCertPemFile: File get() = File(usrDir, "etc/tls/cert.pem")

    val homeDir: File get() = File(filesDir, "home")
    val defaultWorkspaceDir: File get() = File(homeDir, "workspace")
    val geminiDir: File get() = File(homeDir, ".gemini")
    val cliSettingsFile: File get() = File(geminiDir, "antigravity-cli/settings.json")
    val acpLogFile: File get() = File(geminiDir, "antigravity-cli/log/acp.log")
    val acpLoginLogFile: File get() = File(geminiDir, "antigravity-cli/log/acp-login.log")

    val binDir: File get() = File(filesDir, "bin")
    val agyBinary: File get() = File(binDir, "agy")
    val agyBackupBinary: File get() = File(binDir, "agy.bak")

    val tmpStagingDir: File get() = File(filesDir, "tmp")
    val shimsDir: File get() = File(filesDir, "shims")
    val prootLaunchShim: File get() = File(shimsDir, "proot-launch")
    val xdgOpenShim: File get() = File(shimsDir, "xdg-open")
    val termuxOpenUrlShim: File get() = File(shimsDir, "termux-open-url")
    val agyShim: File get() = File(shimsDir, "agy")

    val loaderLibDir: File get() = File(filesDir, "loader-lib")
    val loaderLibTalloc2: File get() = File(loaderLibDir, "libtalloc.so.2")
    val loaderLibShmem: File get() = File(loaderLibDir, "libandroid-shmem.so")

    val runDir: File get() = File(filesDir, "run")
    val activeAcpStreamingMarker: File get() = File(runDir, "acp-streaming.lock")
    val agyDynamicCliEnvFile: File get() = File(runDir, "agy-cli.env")

    val libprootBinary: File get() = File(nativeLibraryDir, "libproot.so")
    val libprootLoaderBinary: File get() = File(nativeLibraryDir, "libproot-loader.so")
    val libtallocNativeSo: File get() = File(nativeLibraryDir, "libtalloc.so")
    val libandroidShmemNativeSo: File get() = File(nativeLibraryDir, "libandroid-shmem.so")

    @SuppressLint("SdCardPath") // Virtualized Termux target paths mapped inside proot, not host storage paths
    companion object {
        const val TERMUX_DATA_ROOT = "/data/data/com.termux"
        const val TERMUX_USER0_ROOT = "/data/user/0/com.termux"
        const val TERMUX_CACHE = "/data/data/com.termux/cache"
        const val TERMUX_PREFIX = "/data/data/com.termux/files/usr"
        const val TERMUX_HOME = "/data/data/com.termux/files/home"

        val SHIM_NAMES: List<String> = listOf(
            "proot-launch",
            "xdg-open",
            "termux-open-url",
            "termux-open",
            "agy",
        )

        fun fromAppDataDir(appDataDir: File, nativeLibraryDir: String): RuntimePaths =
            RuntimePaths(appDataDir = appDataDir, nativeLibraryDir = nativeLibraryDir)
    }
}
