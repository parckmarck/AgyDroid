package io.evanescia.agydroid.core.runtime

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure-Kotlin ELF64 header and `PT_LOAD` segment alignment inspector.
 * Verifies `EM_AARCH64` (183) and checks `p_align >= 0x4000` (16 KB) for Android 15/16 16KB page kernels.
 */
object ElfAlignmentInspector {
    const val EM_AARCH64: Int = 183
    const val PAGE_SIZE_4KB: Long = 4096L
    const val PAGE_SIZE_16KB: Long = 16384L

    private const val ELFCLASS64: Int = 2
    private const val ELFDATA2LSB: Int = 1
    private const val PT_LOAD: Int = 1

    data class ElfAlignmentReport(
        val fileName: String,
        val isElf64LittleEndian: Boolean,
        val machine: Int,
        val loadSegmentAlignments: List<Long>,
    ) {
        val isArm64: Boolean get() = isElf64LittleEndian && machine == EM_AARCH64
        val minLoadAlignment: Long get() = loadSegmentAlignments.minOrNull() ?: 0L
        val is16KbPageAligned: Boolean get() = isArm64 && minLoadAlignment >= PAGE_SIZE_16KB

        fun isCompatibleWithKernelPageSize(kernelPageSizeBytes: Long): Boolean {
            if (!isArm64 || loadSegmentAlignments.isEmpty()) return false
            return minLoadAlignment >= kernelPageSizeBytes
        }
    }

    fun inspect(file: File): ElfAlignmentReport {
        require(file.isFile) { "ELF file does not exist: ${file.path}" }
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 64L) {
                return ElfAlignmentReport(file.name, false, -1, emptyList())
            }
            val headerBytes = ByteArray(64)
            raf.readFully(headerBytes)
            if (headerBytes[0] != 0x7F.toByte() ||
                headerBytes[1] != 'E'.code.toByte() ||
                headerBytes[2] != 'L'.code.toByte() ||
                headerBytes[3] != 'F'.code.toByte()
            ) {
                return ElfAlignmentReport(file.name, false, -1, emptyList())
            }

            val elfClass = headerBytes[4].toInt() and 0xFF
            val elfData = headerBytes[5].toInt() and 0xFF
            if (elfClass != ELFCLASS64 || elfData != ELFDATA2LSB) {
                return ElfAlignmentReport(file.name, false, -1, emptyList())
            }

            val hdr = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
            val machine = hdr.getShort(18).toInt() and 0xFFFF
            val phOff = hdr.getLong(32)
            val phEntSize = hdr.getShort(54).toInt() and 0xFFFF
            val phNum = hdr.getShort(56).toInt() and 0xFFFF

            if (phOff <= 0L || phEntSize < 56 || phNum <= 0 || phOff + phEntSize.toLong() * phNum > raf.length()) {
                return ElfAlignmentReport(file.name, true, machine, emptyList())
            }

            val alignments = mutableListOf<Long>()
            val entryBuf = ByteArray(phEntSize)
            for (i in 0 until phNum) {
                raf.seek(phOff + i.toLong() * phEntSize)
                raf.readFully(entryBuf)
                val ph = ByteBuffer.wrap(entryBuf).order(ByteOrder.LITTLE_ENDIAN)
                val pType = ph.getInt(0)
                if (pType == PT_LOAD) {
                    val pAlign = ph.getLong(48)
                    alignments.add(pAlign)
                }
            }

            return ElfAlignmentReport(
                fileName = file.name,
                isElf64LittleEndian = true,
                machine = machine,
                loadSegmentAlignments = alignments,
            )
        }
    }
}
