package io.evanescia.agydroid.core.runtime

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Manages legacy `/sdcard` storage permissions (`targetSdk = 28` across Android 9–16),
 * active workspace resolution (`files/home/workspace` vs `/sdcard/AgyWorkspace`),
 * destructive workspace reset (only after explicit secondary user confirmation, strictly
 * WITHOUT following symlinks), and Android 12+ / 13+ system settings navigation.
 */
object StorageWorkspaceHelper {
    @SuppressLint("SdCardPath")
    const val VIRTUAL_SDCARD_WORKSPACE_PATH = "/sdcard/AgyWorkspace"
    const val SDCARD_WORKSPACE_FOLDER_NAME = "AgyWorkspace"

    val LEGACY_STORAGE_PERMISSIONS: Array<String> = arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
    )

    data class WorkspaceCleanupResult(
        val deletedEntries: Int,
        val workspacePath: String,
    )

    fun hasExternalStoragePermission(context: Context): Boolean =
        LEGACY_STORAGE_PERMISSIONS.all { perm ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }

    fun resolveEffectiveMountSdcard(
        context: Context,
        secretStore: RuntimeSecretStore,
    ): Boolean = secretStore.mountSdcardEnabled && hasExternalStoragePermission(context)

    @Suppress("DEPRECATION")
    fun resolveHostSdcardRoot(): File =
        runCatching { Environment.getExternalStorageDirectory() }
            .getOrNull()
            ?.takeIf { it.path.isNotBlank() }
            ?: File("/storage/emulated/0")

    fun resolveEffectiveWorkspaceHostDir(
        context: Context,
        paths: RuntimePaths,
        secretStore: RuntimeSecretStore,
    ): File {
        if (secretStore.useSdcardWorkspace && resolveEffectiveMountSdcard(context, secretStore)) {
            val sdDir = File(resolveHostSdcardRoot(), SDCARD_WORKSPACE_FOLDER_NAME)
            val ready = runCatching { sdDir.mkdirs() || sdDir.isDirectory }.getOrDefault(false)
            if (ready && sdDir.canWrite()) {
                return sdDir
            }
        }
        paths.defaultWorkspaceDir.mkdirs()
        return paths.defaultWorkspaceDir
    }

    /**
     * Deletes user files inside the private `files/home/workspace` directory and clears conversation
     * history directories under `files/home/.gemini` while preserving `files/usr`, `files/bin/agy`,
     * active login credentials, and ALL external targets pointed to by symbolic links.
     *
     * Security invariants:
     * 1. Verifies `files/home`, `files/home/workspace`, and `files/home/.gemini` ancestor chains
     *    are real directories inside `paths.filesDir` (`NOFOLLOW_LINKS`).
     * 2. Uses `Files.walkFileTree` WITHOUT `FileVisitOption.FOLLOW_LINKS` so directory symlinks
     *    are unlinked as links without ever deleting files in their target directories.
     */
    fun clearPrivateWorkspaceAndConversationHistory(paths: RuntimePaths): WorkspaceCleanupResult {
        Files.createDirectories(paths.filesDir.toPath())
        val appFilesReal = paths.filesDir.toPath().toRealPath(LinkOption.NOFOLLOW_LINKS)

        val homePath = paths.homeDir.toPath()
        if (Files.isSymbolicLink(homePath)) {
            throw SecurityException("拒绝清理：检测到应用 home 目录异常为软链接 ($homePath)")
        }
        if (Files.exists(homePath, LinkOption.NOFOLLOW_LINKS)) {
            val homeReal = homePath.toRealPath(LinkOption.NOFOLLOW_LINKS)
            if (!homeReal.startsWith(appFilesReal) || homeReal == appFilesReal) {
                throw SecurityException("拒绝清理：home 路径越界 ($homeReal)")
            }
        }

        var count = 0
        val workspacePath = paths.defaultWorkspaceDir.toPath()
        if (Files.isSymbolicLink(workspacePath)) {
            if (Files.deleteIfExists(workspacePath)) {
                count++
            }
            Files.createDirectories(workspacePath)
        } else if (Files.isDirectory(workspacePath, LinkOption.NOFOLLOW_LINKS)) {
            val wsReal = workspacePath.toRealPath(LinkOption.NOFOLLOW_LINKS)
            if (!wsReal.startsWith(appFilesReal) || wsReal == appFilesReal) {
                throw SecurityException("拒绝清理：工作区路径不在应用私有目录内 ($wsReal)")
            }
            Files.newDirectoryStream(workspacePath).use { children ->
                for (child in children) {
                    deleteTreeNoFollowLinks(child, allowedAncestor = wsReal)
                    count++
                }
            }
        } else {
            if (Files.exists(workspacePath, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(workspacePath)
                count++
            }
            Files.createDirectories(workspacePath)
        }

        val geminiPath = paths.geminiDir.toPath()
        if (Files.isSymbolicLink(geminiPath)) {
            throw SecurityException("拒绝清理：检测到 .gemini 目录异常为软链接 ($geminiPath)")
        }
        if (Files.isDirectory(geminiPath, LinkOption.NOFOLLOW_LINKS)) {
            val geminiReal = geminiPath.toRealPath(LinkOption.NOFOLLOW_LINKS)
            if (!geminiReal.startsWith(appFilesReal) || geminiReal == appFilesReal) {
                throw SecurityException("拒绝清理：.gemini 路径不在应用私有目录内 ($geminiReal)")
            }
            for (dirName in listOf("conversations", "history", "tmp", "checkpoints")) {
                val histPath = geminiPath.resolve(dirName)
                if (Files.exists(histPath, LinkOption.NOFOLLOW_LINKS)) {
                    deleteTreeNoFollowLinks(histPath, allowedAncestor = geminiReal)
                    count++
                }
            }
        }

        return WorkspaceCleanupResult(
            deletedEntries = count,
            workspacePath = paths.defaultWorkspaceDir.path,
        )
    }

    internal fun deleteTreeNoFollowLinks(
        target: Path,
        allowedAncestor: Path,
    ) {
        if (Files.isSymbolicLink(target)) {
            Files.deleteIfExists(target)
            return
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return
        }
        Files.walkFileTree(
            target,
            emptySet(), // Strictly do NOT follow symbolic links
            Int.MAX_VALUE,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink || Files.isSymbolicLink(dir)) {
                        Files.deleteIfExists(dir)
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    val dirReal = dir.toRealPath(LinkOption.NOFOLLOW_LINKS)
                    if (!dirReal.startsWith(allowedAncestor)) {
                        throw SecurityException("清理遍历越界已阻断：$dirReal 不属于 $allowedAncestor")
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    fun openDeveloperOptionsSettings(context: Context): Boolean {
        val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        if (runCatching { context.startActivity(devIntent) }.isSuccess) {
            return true
        }
        val settingsIntent = Intent(Settings.ACTION_SETTINGS).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return runCatching { context.startActivity(settingsIntent) }.isSuccess
    }
}
