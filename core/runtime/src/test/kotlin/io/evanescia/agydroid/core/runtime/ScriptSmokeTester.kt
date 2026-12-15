package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.acp.protocol.AcpMethods
import java.util.concurrent.TimeUnit

// JVM rollback fixtures use shell peers in place of the Android ARM64 executable.
internal fun scriptSmokeTester(paths: RuntimePaths, timeoutSeconds: Long = 10L) =
    AgyBinaryManager.BinarySmokeTester { candidate, _ ->
        fun start(vararg args: String) = ProcessGroupLauncher.startInNewProcessGroup(
            command = listOf("/bin/sh", candidate.absolutePath, *args),
            environment = mapOf("AGY_CLI_DISABLE_AUTO_UPDATE" to "true"),
            workingDir = paths.tmpStagingDir.apply { mkdirs() },
        )
        val version = start("--version")
        try {
            check(version.process.waitFor(timeoutSeconds, TimeUnit.SECONDS) && version.process.exitValue() == 0)
        } finally {
            version.terminateProcessGroup()
        }
        val group = start("acp", "--stdio")
        try {
            val result = AgyBinaryManager.executeStrictAcpInitializeHandshake(group, timeoutSeconds)
            group.process.outputStream.close()
            AgyBinaryManager.SmokeTestOutcome(
                result.protocolVersion == AcpMethods.SUPPORTED_PROTOCOL_VERSION &&
                    (!group.process.waitFor(2, TimeUnit.SECONDS) || group.process.exitValue() == 0),
            )
        } finally {
            group.terminateProcessGroup()
        }
    }
