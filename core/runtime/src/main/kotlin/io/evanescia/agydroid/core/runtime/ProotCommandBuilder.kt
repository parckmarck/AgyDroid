package io.evanescia.agydroid.core.runtime

import java.io.File

/**
 * Builds `proot` process invocations WITHOUT `-0` (preserving normal non-root app UID so Termux
 * `apt`/`pkg` works cleanly) and wraps inner commands with `shims/proot-launch` so host-only
 * `LD_LIBRARY_PATH` (`files/loader-lib`) and `PROOT_*` variables are scrubbed inside `bash`/`agy`.
 *
 * Security note: `proot` provides user-space path virtualization only, NOT security sandboxing.
 */
class ProotCommandBuilder(
    private val paths: RuntimePaths,
) {
    data class ProotInvocation(
        val command: List<String>,
        val environment: Map<String, String>,
        val workingDirectory: File,
    )

    fun buildAcpSessionCommand(
        workspaceDir: File = paths.defaultWorkspaceDir,
        mountSdcard: Boolean = false,
        oauthBridgePort: Int? = null,
        oauthBridgeToken: String? = null,
        httpProxy: String? = null,
        geminiApiKey: String? = null,
        googleGeminiBaseUrl: String? = null,
        preferredModel: String? = null,
        preferredEffort: String? = null,
        extraEnv: Map<String, String> = emptyMap(),
    ): ProotInvocation =
        buildExecCommand(
            innerArgs = listOf(
                paths.agyBinary.path,
                "acp",
                "--stdio",
                "--gemini-dir",
                paths.geminiDir.path,
                "--log-file",
                paths.acpLogFile.path,
            ),
            workspaceDir = workspaceDir,
            mountSdcard = mountSdcard,
            oauthBridgePort = oauthBridgePort,
            oauthBridgeToken = oauthBridgeToken,
            httpProxy = httpProxy,
            geminiApiKey = geminiApiKey,
            googleGeminiBaseUrl = googleGeminiBaseUrl,
            preferredModel = preferredModel,
            preferredEffort = preferredEffort,
            extraEnv = extraEnv,
        )

    fun buildAcpLoginCommand(
        oauthBridgePort: Int,
        oauthBridgeToken: String,
        httpProxy: String? = null,
        allocatePtyWithScript: Boolean = false,
    ): ProotInvocation {
        val rawLoginArgs = listOf(
            paths.agyBinary.path,
            "acp",
            "--login",
            "--gemini-dir",
            paths.geminiDir.path,
            "--log-file",
            paths.acpLoginLogFile.path,
        )
        val innerArgs = if (allocatePtyWithScript) {
            val escapedCmd = rawLoginArgs.joinToString(" ") { arg ->
                "'" + arg.replace("'", "'\"'\"'") + "'"
            }
            listOf(
                "${RuntimePaths.TERMUX_PREFIX}/bin/script",
                "-qefc",
                escapedCmd,
                "/dev/null",
            )
        } else {
            rawLoginArgs
        }
        return buildExecCommand(
            innerArgs = innerArgs,
            workspaceDir = paths.defaultWorkspaceDir,
            oauthBridgePort = oauthBridgePort,
            oauthBridgeToken = oauthBridgeToken,
            httpProxy = httpProxy,
            extraEnv = mapOf("AGY_CLI_DISABLE_AUTO_UPDATE" to "true"),
        )
    }

    fun buildShellSessionCommand(
        workspaceDir: File = paths.defaultWorkspaceDir,
        mountSdcard: Boolean = false,
        httpProxy: String? = null,
        geminiApiKey: String? = null,
        googleGeminiBaseUrl: String? = null,
        preferredModel: String? = null,
        preferredEffort: String? = null,
    ): ProotInvocation =
        buildExecCommand(
            innerArgs = listOf("${RuntimePaths.TERMUX_PREFIX}/bin/bash", "-l"),
            workspaceDir = workspaceDir,
            mountSdcard = mountSdcard,
            httpProxy = httpProxy,
            geminiApiKey = geminiApiKey,
            googleGeminiBaseUrl = googleGeminiBaseUrl,
            preferredModel = preferredModel,
            preferredEffort = preferredEffort,
        )

    fun buildExecCommand(
        innerArgs: List<String>,
        workspaceDir: File = paths.defaultWorkspaceDir,
        mountSdcard: Boolean = false,
        oauthBridgePort: Int? = null,
        oauthBridgeToken: String? = null,
        httpProxy: String? = null,
        geminiApiKey: String? = null,
        googleGeminiBaseUrl: String? = null,
        preferredModel: String? = null,
        preferredEffort: String? = null,
        extraEnv: Map<String, String> = emptyMap(),
    ): ProotInvocation {
        require(innerArgs.isNotEmpty()) { "innerArgs must not be empty" }

        val cmd = buildList {
            add(paths.libprootBinary.path)
            add("--link2symlink")
            // Map parent /data/data/com.termux & /data/user/0/com.termux to AgyDroid's own stub root
            // so coexistence with an installed official com.termux (mode 0700) never triggers EACCES.
            add("-b")
            add("${paths.termuxCompatRootDir.path}:${RuntimePaths.TERMUX_DATA_ROOT}")
            add("-b")
            add("${paths.termuxCompatRootDir.path}:${RuntimePaths.TERMUX_USER0_ROOT}")
            add("-b")
            add("${paths.cacheDir.path}:${RuntimePaths.TERMUX_CACHE}")
            add("-b")
            add("${paths.usrDir.path}:${RuntimePaths.TERMUX_PREFIX}")
            add("-b")
            add("${paths.homeDir.path}:${RuntimePaths.TERMUX_HOME}")
            add("-b")
            add("${paths.resolvConfFile.path}:/etc/resolv.conf")
            if (mountSdcard) {
                add("-b")
                add("/storage/emulated/0:/sdcard")
            }
            add("-w")
            add(workspaceDir.path)
            // Scrub LD_LIBRARY_PATH and PROOT_* before entering inner bash/apt/pkg/agy process
            add(paths.prootLaunchShim.path)
            addAll(innerArgs)
        }

        val env = buildMap {
            // Host-only variables consumed by libproot.so startup (scrubbed by proot-launch shim)
            put("PROOT_TMP_DIR", paths.usrTmpDir.path)
            put("PROOT_NO_SECCOMP", "1")
            put("PROOT_LOADER", paths.libprootLoaderBinary.path)
            put("LD_LIBRARY_PATH", paths.loaderLibDir.path)

            // Virtualized inner session environment
            put("HOME", paths.homeDir.path)
            put("PREFIX", RuntimePaths.TERMUX_PREFIX)
            put("AGY_APP_FILES_DIR", paths.filesDir.path)
            put(
                "PATH",
                "${paths.shimsDir.path}:${RuntimePaths.TERMUX_PREFIX}/bin:/system/bin",
            )
            put("TMPDIR", "${RuntimePaths.TERMUX_PREFIX}/tmp")
            put("SSL_CERT_FILE", "${RuntimePaths.TERMUX_PREFIX}/etc/tls/cert.pem")
            put("CURL_CA_BUNDLE", "${RuntimePaths.TERMUX_PREFIX}/etc/tls/cert.pem")
            put("TERM", "xterm-256color")
            put("LANG", "C.UTF-8")
            put("NO_PROXY", REQUIRED_NO_PROXY)
            put("no_proxy", REQUIRED_NO_PROXY)

            if (!httpProxy.isNullOrBlank()) {
                put("HTTP_PROXY", httpProxy)
                put("HTTPS_PROXY", httpProxy)
                put("http_proxy", httpProxy)
                put("https_proxy", httpProxy)
            }
            if (!geminiApiKey.isNullOrBlank()) {
                put("GEMINI_API_KEY", geminiApiKey)
            }
            if (!googleGeminiBaseUrl.isNullOrBlank()) {
                put("GOOGLE_GEMINI_BASE_URL", googleGeminiBaseUrl)
            }
            if (!preferredModel.isNullOrBlank()) {
                put("AGY_PREFERRED_MODEL", preferredModel)
            }
            if (!preferredEffort.isNullOrBlank()) {
                put("AGY_PREFERRED_EFFORT", preferredEffort)
            }
            if (oauthBridgePort != null && !oauthBridgeToken.isNullOrBlank()) {
                put("AGY_OAUTH_BRIDGE_PORT", oauthBridgePort.toString())
                put("AGY_OAUTH_BRIDGE_TOKEN", oauthBridgeToken)
            }
            putAll(extraEnv)
        }

        return ProotInvocation(
            command = cmd,
            environment = env,
            workingDirectory = workspaceDir,
        )
    }

    companion object {
        const val REQUIRED_NO_PROXY = "127.0.0.1,localhost,::1"
    }
}
