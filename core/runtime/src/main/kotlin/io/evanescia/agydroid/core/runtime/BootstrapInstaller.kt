package io.evanescia.agydroid.core.runtime

import android.os.StatFs
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

class InsufficientStorageException(
    val availableBytes: Long,
    val requiredBytes: Long,
) : IOException(
    "Insufficient internal storage for Termux bootstrap: available=${availableBytes / (1024 * 1024)}MB, required=${requiredBytes / (1024 * 1024)}MB",
)

/**
 * Atomic Termux bootstrap installer implementing:
 * 1. `StatFs` >= 500 MB free space gate;
 * 2. Zip Slip & `SYMLINKS.txt` boundary enforcement (allowing relative links inside `usr` and
 *    virtualized `/data/data/com.termux/files/usr/...` links whose targets stay inside `usr`);
 * 3. Unix permission restoration (`0700` executables & `usr/tmp`) + `cacert.pem` deployment;
 * 4. Crash-safe `usr.staging` -> `usr` atomic swap & user-data-preserving runtime reset.
 */
class BootstrapInstaller(
    private val paths: RuntimePaths,
    private val availableBytesProvider: (File) -> Long = { dir ->
        dir.mkdirs()
        StatFs(dir.path).availableBytes
    },
) {
    data class InstallSummary(
        val bootstrapVersion: String,
        val extractedFiles: Int,
        val createdSymlinks: Int,
        val skippedAlreadyCurrent: Boolean,
    )

    fun isInstalled(expectedVersion: String): Boolean {
        if (!paths.bootstrapVersionFile.isFile) return false
        val currentVersion = runCatching { paths.bootstrapVersionFile.readText().trim() }.getOrNull()
        val shPath = paths.usrDir.toPath().resolve("bin/sh")
        return currentVersion == expectedVersion && Files.exists(shPath, LinkOption.NOFOLLOW_LINKS)
    }

    /**
     * Installs the bootstrap archive if not yet installed or when version changed.
     */
    @Synchronized
    fun installIfNeeded(
        bootstrapVersion: String,
        openBootstrapZip: () -> InputStream,
        openCaCertPem: (() -> InputStream)? = null,
    ): InstallSummary {
        if (isInstalled(bootstrapVersion)) {
            return InstallSummary(
                bootstrapVersion = bootstrapVersion,
                extractedFiles = 0,
                createdSymlinks = 0,
                skippedAlreadyCurrent = true,
            )
        }
        return performAtomicInstall(
            bootstrapVersion = bootstrapVersion,
            openBootstrapZip = openBootstrapZip,
            openCaCertPem = openCaCertPem,
        )
    }

    /**
     * Rebuilds `files/usr` from scratch while strictly preserving `files/home` and `files/bin/agy`.
     */
    @Synchronized
    fun resetRuntimePreservingUserData(
        bootstrapVersion: String,
        openBootstrapZip: () -> InputStream,
        openCaCertPem: (() -> InputStream)? = null,
    ): InstallSummary =
        performAtomicInstall(
            bootstrapVersion = bootstrapVersion,
            openBootstrapZip = openBootstrapZip,
            openCaCertPem = openCaCertPem,
        )

    private fun performAtomicInstall(
        bootstrapVersion: String,
        openBootstrapZip: () -> InputStream,
        openCaCertPem: (() -> InputStream)?,
    ): InstallSummary {
        paths.filesDir.mkdirs()
        val freeBytes = availableBytesProvider(paths.filesDir)
        if (freeBytes < MIN_FREE_SPACE_BYTES) {
            throw InsufficientStorageException(availableBytes = freeBytes, requiredBytes = MIN_FREE_SPACE_BYTES)
        }

        val stagingDir = paths.usrStagingDir
        val oldDir = paths.usrOldDir
        val usrDir = paths.usrDir
        // Recover a process death between the two renames before discarding any staging files.
        if (!Files.exists(usrDir.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.isDirectory(oldDir.toPath(), LinkOption.NOFOLLOW_LINKS) && !oldDir.renameTo(usrDir)
        ) throw IOException("Failed restoring interrupted runtime swap")
        deleteTreeNoFollow(stagingDir)
        deleteTreeNoFollow(oldDir)
        stagingDir.mkdirs()

        paths.tmpStagingDir.mkdirs()
        val tempZipFile = File(paths.tmpStagingDir, "bootstrap-staging.zip")
        try {
            openBootstrapZip().use { input ->
                tempZipFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            val unixModes = readZipUnixModes(tempZipFile)
            var fileCount = 0
            var symlinksContent: String? = null

            ZipFile(tempZipFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry: ZipEntry = entries.nextElement()
                    val rawName = entry.name
                    if (rawName == SYMLINKS_MANIFEST_NAME || rawName == "./$SYMLINKS_MANIFEST_NAME") {
                        symlinksContent = zip.getInputStream(entry).bufferedReader(StandardCharsets.UTF_8).readText()
                        continue
                    }

                    val targetFile = resolveSafeTarget(stagingDir, rawName)
                    if (entry.isDirectory) {
                        targetFile.mkdirs()
                        continue
                    }

                    targetFile.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { entryIn ->
                        targetFile.outputStream().use { fileOut ->
                            entryIn.copyTo(fileOut)
                        }
                    }

                    val mode = unixModes[rawName] ?: defaultModeForPath(rawName)
                    applyUnixPermissions(targetFile, mode)
                    fileCount++
                }
            }

            val symlinkCount = if (!symlinksContent.isNullOrBlank()) {
                applySymlinksManifest(stagingDir, symlinksContent!!)
            } else {
                0
            }

            if (openCaCertPem != null) {
                val certDest = resolveSafeTarget(stagingDir, "etc/tls/cert.pem")
                certDest.parentFile?.mkdirs()
                openCaCertPem().use { certIn ->
                    certDest.outputStream().use { certOut ->
                        certIn.copyTo(certOut)
                    }
                }
                applyUnixPermissions(certDest, 0b110_100_100) // 0644
            }

            val usrTmp = resolveSafeTarget(stagingDir, "tmp")
            usrTmp.mkdirs()
            applyUnixPermissions(usrTmp, 0b111_000_000) // 0700

            val versionMarker = resolveSafeTarget(stagingDir, ".bootstrap_version")
            versionMarker.writeText(bootstrapVersion, StandardCharsets.UTF_8)

            // Atomic directory replacement without touching files/home or files/bin
            if (Files.exists(usrDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (!usrDir.renameTo(oldDir)) {
                    throw IOException("Failed moving existing usr directory to usr.old")
                }
            }
            if (!stagingDir.renameTo(usrDir)) {
                // Attempt rollback if rename failed
                if (Files.exists(oldDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    oldDir.renameTo(usrDir)
                }
                throw IOException("Failed atomically renaming usr.staging to usr")
            }
            deleteTreeNoFollow(oldDir)

            return InstallSummary(
                bootstrapVersion = bootstrapVersion,
                extractedFiles = fileCount,
                createdSymlinks = symlinkCount,
                skippedAlreadyCurrent = false,
            )
        } catch (t: Throwable) {
            deleteTreeNoFollow(stagingDir)
            throw t
        } finally {
            tempZipFile.delete()
        }
    }

    private fun applySymlinksManifest(stagingDir: File, manifestText: String): Int {
        var created = 0
        manifestText.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            val sepIdx = line.indexOf(SYMLINK_DELIMITER)
            if (sepIdx <= 0 || sepIdx >= line.length - 1) {
                throw SecurityException("Malformed SYMLINKS.txt line: $line")
            }
            val linkTarget = line.substring(0, sepIdx)
            val linkRelPath = line.substring(sepIdx + SYMLINK_DELIMITER.length).removePrefix("./")

            val linkFile = resolveSafeTarget(stagingDir, linkRelPath)
            validateSymlinkTarget(stagingDir, linkFile, linkTarget)

            linkFile.parentFile?.mkdirs()
            Files.deleteIfExists(linkFile.toPath())
            Files.createSymbolicLink(linkFile.toPath(), Paths.get(linkTarget))
            created++
        }
        return created
    }

    companion object {
        const val MIN_FREE_SPACE_BYTES: Long = 500L * 1024L * 1024L
        const val SYMLINKS_MANIFEST_NAME = "SYMLINKS.txt"
        const val SYMLINK_DELIMITER = "←"

        /**
         * Resolves [entryRelativePath] under [rootDir] and rejects any path escaping [rootDir].
         */
        fun resolveSafeTarget(rootDir: File, entryRelativePath: String): File {
            require(entryRelativePath.isNotBlank() && '\u0000' !in entryRelativePath) {
                "Invalid archive entry path"
            }
            if (entryRelativePath.startsWith("/")) {
                throw SecurityException("Blocked absolute archive entry path: $entryRelativePath")
            }
            val normalizedRoot: Path = rootDir.canonicalFile.toPath().normalize()
            // Resolve purely lexically against canonical root so intermediate symlinks are not traversed
            val candidate: Path = normalizedRoot.resolve(entryRelativePath).normalize()
            if (candidate != normalizedRoot && !candidate.startsWith(normalizedRoot)) {
                throw SecurityException("Blocked path traversal outside bootstrap root: $entryRelativePath")
            }
            return candidate.toFile()
        }

        /**
         * Validates that a symlink at [linkFile] pointing to [symlinkTarget] remains confined to [rootDir]
         * (either as a relative link within `usr`, or a virtualized `/data/data/com.termux/files/usr/...` link).
         */
        fun validateSymlinkTarget(rootDir: File, linkFile: File, symlinkTarget: String): File {
            require(symlinkTarget.isNotBlank() && '\u0000' !in symlinkTarget) {
                "Invalid symlink target"
            }
            val normalizedRoot: Path = rootDir.canonicalFile.toPath().normalize()
            val linkPath: Path = normalizedRoot.resolve(
                rootDir.canonicalFile.toPath().relativize(linkFile.absoluteFile.toPath().normalize()),
            ).normalize()
            if (!linkPath.startsWith(normalizedRoot)) {
                throw SecurityException("Symlink location escapes bootstrap root: ${linkFile.path}")
            }

            val resolvedHostPath: Path = if (symlinkTarget.startsWith("/")) {
                val allowedPrefix = RuntimePaths.TERMUX_PREFIX + "/"
                if (!symlinkTarget.startsWith(allowedPrefix)) {
                    throw SecurityException("Blocked non-Termux absolute symlink target: $symlinkTarget")
                }
                val relInsideUsr = symlinkTarget.removePrefix(allowedPrefix)
                normalizedRoot.resolve(relInsideUsr).normalize()
            } else {
                val parentPath = linkPath.parent ?: normalizedRoot
                parentPath.resolve(symlinkTarget).normalize()
            }

            if (resolvedHostPath != normalizedRoot && !resolvedHostPath.startsWith(normalizedRoot)) {
                throw SecurityException("Blocked symlink escaping bootstrap root: $symlinkTarget")
            }
            return resolvedHostPath.toFile()
        }

        /**
         * Deletes [dir] recursively WITHOUT following symbolic links.
         */
        fun deleteTreeNoFollow(dir: File) {
            val startPath = dir.toPath()
            if (!Files.exists(startPath, LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(
                startPath,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException?): FileVisitResult {
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(directory: Path, exc: IOException?): FileVisitResult {
                        Files.deleteIfExists(directory)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }

        private fun defaultModeForPath(entryName: String): Int {
            val clean = entryName.removePrefix("./")
            return if (
                clean.startsWith("bin/") ||
                clean.startsWith("libexec/") ||
                clean.startsWith("lib/apt/methods/") ||
                clean.startsWith("lib/dpkg/")
            ) {
                0b111_000_000 // 0700
            } else {
                0b110_000_000 // 0600
            }
        }

        private fun applyUnixPermissions(file: File, mode: Int) {
            val ownerRead = (mode and 0b100_000_000) != 0
            val ownerWrite = (mode and 0b010_000_000) != 0
            val ownerExec = (mode and 0b001_000_000) != 0
            runCatching {
                val permString = buildString(9) {
                    append(if (ownerRead) 'r' else '-')
                    append(if (ownerWrite) 'w' else '-')
                    append(if (ownerExec) 'x' else '-')
                    append("------")
                }
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(permString))
            }.onFailure {
                file.setReadable(ownerRead, true)
                file.setWritable(ownerWrite, true)
                file.setExecutable(ownerExec, true)
            }
        }

        /**
         * Reads Unix file permission bits from Zip Central Directory headers (`externalAttr ushr 16`).
         */
        internal fun readZipUnixModes(zipFile: File): Map<String, Int> {
            val modes = HashMap<String, Int>()
            runCatching {
                RandomAccessFile(zipFile, "r").use { raf ->
                    val len = raf.length()
                    val searchLen = minOf(len, 65557L).toInt()
                    val tail = ByteArray(searchLen)
                    raf.seek(len - searchLen)
                    raf.readFully(tail)

                    var eocdPos = -1
                    for (i in searchLen - 22 downTo 0) {
                        if (tail[i] == 0x50.toByte() &&
                            tail[i + 1] == 0x4B.toByte() &&
                            tail[i + 2] == 0x05.toByte() &&
                            tail[i + 3] == 0x06.toByte()
                        ) {
                            eocdPos = i
                            break
                        }
                    }
                    if (eocdPos < 0) return emptyMap()

                    val eocd = ByteBuffer.wrap(tail, eocdPos, 22).order(ByteOrder.LITTLE_ENDIAN)
                    val totalEntries = eocd.getShort(10).toInt() and 0xFFFF
                    val cdOffset = eocd.getInt(16).toLong() and 0xFFFFFFFFL

                    raf.seek(cdOffset)
                    val hdrBytes = ByteArray(46)
                    for (idx in 0 until totalEntries) {
                        raf.readFully(hdrBytes)
                        val hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN)
                        if (hdr.getInt(0) != 0x02014B50) break
                        val nameLen = hdr.getShort(28).toInt() and 0xFFFF
                        val extraLen = hdr.getShort(30).toInt() and 0xFFFF
                        val commentLen = hdr.getShort(32).toInt() and 0xFFFF
                        val externalAttr = hdr.getInt(38)
                        val unixMode = (externalAttr ushr 16) and 0x1FF

                        val nameBytes = ByteArray(nameLen)
                        raf.readFully(nameBytes)
                        val name = String(nameBytes, StandardCharsets.UTF_8)
                        if (unixMode != 0) {
                            modes[name] = unixMode
                        }
                        val skipBytes = extraLen + commentLen
                        if (skipBytes > 0) {
                            raf.seek(raf.filePointer + skipBytes)
                        }
                    }
                }
            }
            return modes
        }
    }
}
