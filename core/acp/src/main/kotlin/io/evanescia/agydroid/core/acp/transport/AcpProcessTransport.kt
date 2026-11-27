package io.evanescia.agydroid.core.acp.transport

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class FrameTooLargeException(maxBytes: Int) :
    IllegalStateException("ACP NDJSON frame exceeded maximum allowed size of $maxBytes bytes")

class TransportClosedException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * Bounded UTF-8 NDJSON line transport (`16 MB` single-line ceiling) preventing host OOM on malformed
 * frames while strictly isolating `stderr` diagnostic logs from `stdout` JSON-RPC 2.0 traffic.
 */
class AcpProcessTransport(
    private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
) {
    fun readBoundedLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream(1024)
        var sawAnyByte = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (sawAnyByte) decodeTrimmedCr(buffer.toByteArray()) else null
            }
            sawAnyByte = true
            if (b == '\n'.code) {
                return decodeTrimmedCr(buffer.toByteArray())
            }
            if (buffer.size() >= maxFrameBytes) {
                throw FrameTooLargeException(maxFrameBytes)
            }
            buffer.write(b)
        }
    }

    /**
     * Wraps a live `stdin`/`stdout`/`stderr` stream triplet into a thread-safe [DuplexSession]
     * with bounded `stdout` framing and non-blocking `stderr` ring-buffer capture.
     */
    fun attachStreams(
        stdout: InputStream,
        stdin: OutputStream,
        stderr: InputStream? = null,
        stderrLineSanitizer: (String) -> String = { it },
        maxStderrLines: Int = 80,
        onCloseHook: (() -> Unit)? = null,
    ): DuplexSession =
        DuplexSession(
            transport = this,
            stdout = stdout,
            stdin = stdin,
            stderr = stderr,
            stderrLineSanitizer = stderrLineSanitizer,
            maxStderrLines = maxStderrLines,
            onCloseHook = onCloseHook,
        )

    private fun decodeTrimmedCr(bytes: ByteArray): String {
        val length = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
            bytes.size - 1
        } else {
            bytes.size
        }
        return String(bytes, 0, length, StandardCharsets.UTF_8)
    }

    class DuplexSession internal constructor(
        private val transport: AcpProcessTransport,
        private val stdout: InputStream,
        private val stdin: OutputStream,
        stderr: InputStream?,
        private val stderrLineSanitizer: (String) -> String,
        private val maxStderrLines: Int,
        private val onCloseHook: (() -> Unit)?,
    ) : Closeable {
        private val writeLock = Any()
        private val closed = AtomicBoolean(false)
        private val recentStderr = ArrayDeque<String>(maxStderrLines)

        init {
            if (stderr != null) {
                Thread(
                    {
                        runCatching {
                            stderr.bufferedReader(StandardCharsets.UTF_8).forEachLine { rawLine ->
                                val clean = stderrLineSanitizer(rawLine).trim()
                                if (clean.isNotEmpty()) {
                                    synchronized(recentStderr) {
                                        if (recentStderr.size >= maxStderrLines) {
                                            recentStderr.removeFirst()
                                        }
                                        recentStderr.addLast(clean)
                                    }
                                }
                            }
                        }
                    },
                    "agydroid-acp-stderr-drain",
                ).apply {
                    isDaemon = true
                    start()
                }
            }
        }

        fun readNextFrameLine(): String? = transport.readBoundedLine(stdout)

        fun writeFrameLine(jsonSingleLine: String) {
            if (closed.get()) {
                throw TransportClosedException("ACP transport is already closed")
            }
            val payload = (jsonSingleLine.trimEnd('\r', '\n') + "\n").toByteArray(StandardCharsets.UTF_8)
            synchronized(writeLock) {
                try {
                    stdin.write(payload)
                    stdin.flush()
                } catch (ioe: IOException) {
                    throw TransportClosedException("Failed writing JSON-RPC frame to ACP stdin", ioe)
                }
            }
        }

        fun recentStderrSummary(maxLines: Int = 15): String =
            synchronized(recentStderr) {
                recentStderr.takeLast(maxLines).joinToString("\n")
            }

        fun isClosed(): Boolean = closed.get()

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { stdin.close() }
            runCatching { stdout.close() }
            runCatching { onCloseHook?.invoke() }
        }
    }

    companion object {
        const val DEFAULT_MAX_FRAME_BYTES: Int = 16 * 1024 * 1024
    }
}
