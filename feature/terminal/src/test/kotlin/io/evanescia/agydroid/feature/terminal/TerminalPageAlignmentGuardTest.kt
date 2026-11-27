package io.evanescia.agydroid.feature.terminal

import io.evanescia.agydroid.core.runtime.ElfAlignmentInspector
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TerminalPageAlignmentGuardTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildSyntheticArm64Elf(loadAlignBytes: Long): ByteArray {
        val buf = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        // ELF64 little-endian magic
        buf.put(0, 0x7F.toByte())
        buf.put(1, 'E'.code.toByte())
        buf.put(2, 'L'.code.toByte())
        buf.put(3, 'F'.code.toByte())
        buf.put(4, 2.toByte()) // ELFCLASS64
        buf.put(5, 1.toByte()) // ELFDATA2LSB
        buf.putShort(18, ElfAlignmentInspector.EM_AARCH64.toShort()) // e_machine = 183
        buf.putLong(32, 64L) // e_phoff = 64
        buf.putShort(54, 56.toShort()) // e_phentsize = 56
        buf.putShort(56, 1.toShort()) // e_phnum = 1

        // Single PT_LOAD program header at offset 64
        buf.putInt(64, 1) // p_type = PT_LOAD
        buf.putLong(64 + 48, loadAlignBytes) // p_align
        return buf.array()
    }

    @Test
    fun `proactively disables terminal before TerminalView mount on 16KB kernels when libtermux has 4KB alignment`() {
        val libDir4k = tempFolder.newFolder("native-4k")
        File(libDir4k, "libtermux.so").writeBytes(buildSyntheticArm64Elf(0x1000L))

        // 1. Allowed on 4KB page-size kernel
        assertNull(
            TerminalSessionManager.evaluateNativePtyPageAlignment(
                kernelPageSizeBytes = 4096L,
                primaryAbi = "arm64-v8a",
                nativeLibraryDir = libDir4k.absolutePath,
            ),
        )

        // 2. Proactively blocked on 16KB page-size kernel when extracted in nativeLibraryDir
        val blockedMsg = TerminalSessionManager.evaluateNativePtyPageAlignment(
            kernelPageSizeBytes = 16384L,
            primaryAbi = "arm64-v8a",
            nativeLibraryDir = libDir4k.absolutePath,
        )
        assertNotNull("Expected proactive 16KB block for 0x1000 libtermux.so", blockedMsg)
        assertTrue(blockedMsg!!.contains("0x1000"))
        assertTrue(blockedMsg.contains("16KB"))

        // 3. Proactively blocked on 16KB kernel even when unextracted inside APK zip (`extractNativeLibs=false`)
        val emptyNativeDir = tempFolder.newFolder("native-empty")
        val mockApk = File(tempFolder.root, "base.apk")
        ZipOutputStream(mockApk.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("lib/arm64-v8a/libtermux.so"))
            zos.write(buildSyntheticArm64Elf(0x1000L))
            zos.closeEntry()
        }
        val zipBlockedMsg = TerminalSessionManager.evaluateNativePtyPageAlignment(
            kernelPageSizeBytes = 16384L,
            primaryAbi = "arm64-v8a",
            nativeLibraryDir = emptyNativeDir.absolutePath,
            apkSourcePath = mockApk.absolutePath,
            tempDir = tempFolder.root,
        )
        assertNotNull(zipBlockedMsg)
        assertTrue(zipBlockedMsg!!.contains("0x1000"))

        // 4. Allowed on 16KB kernel once libtermux.so is compiled with 0x4000 PT_LOAD alignment
        val libDir16k = tempFolder.newFolder("native-16k")
        File(libDir16k, "libtermux.so").writeBytes(buildSyntheticArm64Elf(0x4000L))
        assertNull(
            TerminalSessionManager.evaluateNativePtyPageAlignment(
                kernelPageSizeBytes = 16384L,
                primaryAbi = "arm64-v8a",
                nativeLibraryDir = libDir16k.absolutePath,
            ),
        )
    }
}
