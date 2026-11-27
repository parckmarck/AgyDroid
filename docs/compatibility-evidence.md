# 真机兼容性实测证据与报文归档（Compatibility Evidence）

本文档用于归档 `AgyDroid`（`io.evanescia.agydroid`）在各 Android 版本、ROM 与内核页大小环境下的实测证据链。严禁将单机观察直接外推为全局结论。

---

## 1. 基线状态总表

| 类别 | 验证项 | 当前状态 | 证据摘要 / 待办要求 |
| :--- | :--- | :--- | :--- |
| 二进制依赖 | `agy 1.5.17` / `1.5.18` 动态链接表 | **已验证** | 解释器 `/system/bin/linker64`，仅链接系统 `libc.so`、`libm.so`、`libdl.so`、`liblog.so`，无硬编码 `/data/data/com.termux` 依赖 |
| 二进制依赖 | `proot 5.1.107.102` 动态链接表 | **已验证** | `DT_NEEDED`: `libtalloc.so.2`、`libandroid-shmem.so`、`libc.so`；附加 `libexec/proot/loader` (`libproot-loader.so`)；通过宿主 `files/loader-lib` 软链成功加载，进入内部会话后经 `proot-launch` 清理 `LD_LIBRARY_PATH` |
| 更新端点 | 官方自动更新服务 | **已验证（防变）** | 实测清单端点 `https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json`（返回 `version`、`url`、`sha512`）；须保留临时下载哈希核验与本地导入兜底 |
| 页大小兼容 | `agy` + 内置底座 + `proot` **16KB Page Size** | **核心链路已验证（`libtermux.so` 待重编）** | `agy 1.5.18`（`android_arm64`）、`bootstrap-2026.11.15-r1+apt.android-7`（`bash`/`apt`/`dpkg`）及 `libproot.so`、`libproot-loader.so`、`libtalloc.so`、`libandroid-shmem.so` 经 `readelf -l -W` 实测 `PT_LOAD` `p_align` 全为 **`0x4000` (16KB)**；仅 JitPack `terminal-emulator:v0.118.1` 内置 `libtermux.so` 为 **`0x1000` (4KB)**，将在 Phase 4 使用 `-Wl,-z,max-page-size=16384` 重编替换后再对纯 16KB 页内核设备开放 |
| 真机共存与软件源 | 原生 ARM64 真机（Android 16）共存安装、`id -u`、`apt update`、`pkg install jq` | **已真机验证通过** | 在已安装官方 `com.termux` 的一加 12（Android 16 / `SDK_INT=36`）上共存安装，通过父级 `-b files/termux-root:/data/data/com.termux` 与 `-b cache:/data/data/com.termux/cache` 规避宿主 `0700` 目录权限冲突；`id -u` 返回 `10354`，`apt update` 与 `jq-1.8.2` 安装运行 `exitCode=0` |
| 模拟器边界 | `x86_64` 二进制转译模拟器 (Houdini) | **已验证（不支持）** | `libhoudini.so` 不支持 ARM64 `ptrace` 且对私有目录独立 ELF 触发 `0xdead101b` 中止；`RuntimeEnvManager` 按 `Build.SUPPORTED_ABIS[0]` 自动识别并提示须在原生 `arm64-v8a` 设备运行 |
| ACP 协议 | `agy` 握手、能力与登出 | **已真机验证通过** | `protocolVersion = 1`，返回 `promptCapabilities.image = true`、`sessionCapabilities.load`、`agentCapabilities.auth.logout` 与 4 种 `authMethods`（`oauth-personal`、`oauth-business`、`gemini-api-key`、`agent-platform`）；ACP 登出方法名为 `"logout"`（返回 `{}`）；`stderr` 含 `Initialized Android local timezone` 非 JSON 日志，已与 `stdout` 严格分流 |
| 非交互登录 | `agy acp --login` 无 TTY 行为 | **已真机验证通过** | 一加 12（Android 16）实测确认：`agy 1.5.18`（`android_arm64`）无须分配 PTY，在普通管道下 `800ms` 内直接输出 `https://accounts.google.com/o/oauth2/auth?...&redirect_uri=https%3A%2F%2Fantigravity.google%2Foauth-callback` PKCE 链接并通过 `stdin` 读取授权码或完整回调 URL；`AgyAuthManager` 已同时支持 `stdin` 授权码/官方回调直写与 `127.0.0.1:<port>` 本地回环重放 |
| 锁屏长任务保活 | `AgySessionService` + `WakeLock`（Android 15 模拟器 & 一加 12 ColorOS 16） | **已真机验证通过（含国产 ROM 边界）** | 修复 `stopSelfResult(startId)` 切换竞态；ColorOS 16 (`CN01`) 默认开启 Oplus WakeLock Proxy (`Proxy uid infos`) 会在息屏后代理回收 `PARTIAL_WAKE_LOCK` 并冻结 `cgroup`，开启「完全允许后台行为 + 允许通知」豁免后，锁屏 `Dozing` 连续 `180s`（`36/36` 批流式心跳）零冻结通过，完成后自动释放唤醒锁且零孤儿进程 |
| 分发渠道 | F-Droid 官方主仓库收录 | **待验证** | V1 主渠道锁定 GitHub Releases；F-Droid 优先评估自建源或 IzzyOnDroid |

---

## 2. 实测记录归档

### [2026-11-26] 一加 12（Android 16 / ColorOS 16）真机共存、无 `-0` `proot` 与 `apt`/`pkg` 全链路实测 — **通过**
- **测试机型与 ROM**：`OnePlus PJD110`（一加 12），ROM `PJD110_16.0.5.702(CN01)`
- **API 级别、内核与页大小**：`SDK_INT=36` (Android 16), `primaryAbi=arm64-v8a`, 内核 `6.1.141-android14-11-o-g5fdca6c82a74 aarch64`, `getconf PAGESIZE=4096`
- **共存环境**：手机已安装官方 `com.termux`（宿主存在属主为 Termux UID 的 `0700` 目录 `/data/data/com.termux`）
- **底座与 `proot` 版本**：
  - `bootstrap-2026.11.15-r1+apt.android-7` (`SHA-256: 388acf91cc247e7062d80cd8aa791fe72f360515fb78dc54ff45742120facae7`)
  - `proot 5.1.107.102` (`SHA-256: 10a394b585c2fc2b2c8502544f4e5f1be581dc8bfff79e8ba62f16207423e030`)
  - `libtalloc 2.5.0` (`SHA-256: 556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7`)
  - `libandroid-shmem 0.7` (`SHA-256: 0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c57ff6`)
- **完整启动命令（脱敏后）**：
  ```bash
  PROOT_TMP_DIR=/data/user/0/io.evanescia.agydroid/files/usr/tmp \
  PROOT_NO_SECCOMP=1 \
  PROOT_LOADER=<nativeLibraryDir>/libproot-loader.so \
  LD_LIBRARY_PATH=/data/user/0/io.evanescia.agydroid/files/loader-lib \
  <nativeLibraryDir>/libproot.so --link2symlink \
    -b /data/user/0/io.evanescia.agydroid/files/termux-root:/data/data/com.termux \
    -b /data/user/0/io.evanescia.agydroid/files/termux-root:/data/user/0/com.termux \
    -b /data/user/0/io.evanescia.agydroid/cache:/data/data/com.termux/cache \
    -b /data/user/0/io.evanescia.agydroid/files/usr:/data/data/com.termux/files/usr \
    -b /data/user/0/io.evanescia.agydroid/files/home:/data/data/com.termux/files/home \
    -b /data/user/0/io.evanescia.agydroid/files/usr/etc/resolv.conf:/etc/resolv.conf \
    -w /data/user/0/io.evanescia.agydroid/files/home/workspace \
    /data/user/0/io.evanescia.agydroid/files/shims/proot-launch \
    /data/data/com.termux/files/usr/bin/bash -lc "DEBIAN_FRONTEND=noninteractive apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y jq && jq --version"
  ```
- **关键实测结果**：
  1. **共存父目录与缓存关键修复**：当手机已装官方 `com.termux` 时，仅绑定 `/data/data/com.termux/files/usr` 会因父级 `/data/data/com.termux` 属主为 Termux (`0700`) 触发 `EACCES`；通过前置挂载 `-b files/termux-root:/data/data/com.termux` 与 `-b cache:/data/data/com.termux/cache`（含 `apt/archives/partial`）彻底解决共存隔离与 `.deb` 缓存写入问题。
  2. **第二阶段引导**：`termux-bootstrap-second-stage` 在 `android_build_version_sdk: '36'` 下自动完成 `coreutils`、`less`、`nano`、`termux-exec`、`util-linux` 的 `postinst` 脚本初始化。
  3. **`proot` 内 `id -u`**：返回 **`10354`**（非 0 普通应用 UID）。
  4. **`proot` 内 `LD_LIBRARY_PATH`**：`<empty>`（已由 `proot-launch` 彻底清理，不污染内部或 `/system/bin` 工具）。
  5. **软件包管理实测**：`apt 2.8.4 (aarch64)`、`pkg` 自动镜像测速、`apt-get update` 及安装 `oniguruma (6.9.10-1)` + `jq (1.8.2)` 全部以 `exitCode=0` 完成，`jq --version` 输出 **`jq-1.8.2`**。

---

### [2026-11-26] 官方 `agy 1.5.18` (`android_arm64`) 与运行时组件 ELF 16KB 页对齐实测 — **核心可执行文件全部 `0x4000` 对齐**
- **`agy` 样本信息**（仅在宿主 `/tmp` 临时校验后立即删除，未进入仓库或 APK）：
  - 清单来源：`https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json`
  - 版本号：`1.5.18`
  - 压缩包 `SHA-512`：`35f6ab7af69c007be493745d9fb778776b8360ac08640acd56aef5a5369b6b778dc6e7abd415c8eee3b42a75787944691408583c37c2425f5f3f3b0910691aeb`
  - 解压后 `antigravity` ELF 体积：`208,903,248` bytes（约 `199.2 MB`）
  - 解压后 `antigravity` ELF `SHA-256`：`d642bb762b7cf0ad10d0445b0e744206e73f3a79fd08cecfacd7890b7a95ff3e`
  - 动态链接表（`readelf -d`）：`INTERP = /system/bin/linker64`，`NEEDED = [liblog.so, libc.so, libm.so, libdl.so]`
  - 段对齐（`readelf -l -W`）：3 个 `PT_LOAD` 段 `Align` 全部为 **`0x4000` (16,384 bytes)**！
- **内置组件 `PT_LOAD` `p_align` 汇总**：
  - `agy 1.5.18` (`android_arm64`)：`['0x4000', '0x4000', '0x4000']`（16KB 对齐）
  - `libproot.so` / `libproot-loader.so` / `libtalloc.so` / `libandroid-shmem.so`：全部 `0x4000`（16KB 对齐）
  - `usr/bin/bash` / `usr/bin/apt` / `usr/bin/dpkg`：全部 `0x4000`（16KB 对齐）
  - `libtermux.so`（JitPack `terminal-emulator:v0.118.1`）：`['0x1000', '0x1000']`（4KB 对齐，待 Phase 4 重编替换）

---

### [2026-11-26] Android 15 (`emulator-5556`, `x86_64` + Houdini) 架构边界验证 — **自动识别阻断通过**
- **测试环境**：`Samsung SM-S9210` 模拟器镜像 (`SDK_INT=35`, `primaryAbi=x86_64`, `/system/bin/houdini64`)
- **结论**：底座原子解压与 `libproot.so --version` 动态链接正常，但 `libhoudini.so` 不支持模拟 ARM64 `ptrace` 且拦截私有目录独立 PIE 可执行文件（`0xdead101b`）；`RuntimeEnvManager` 已按 `Build.SUPPORTED_ABIS[0]` 自动识别非 `arm64-v8a` 主架构并在 250ms 内给出明确提示。

---

### [2026-11-26] Android 15 (`127.0.0.1:16416`, `SM-S9210`, `x86_64` + Houdini) Phase 2 模拟器实测 — **核心宿主链路与架构边界全部通过**
- **测试环境**：`Samsung SM-S9210` 模拟器镜像 (`SDK_INT=35`, `primaryAbi=x86_64`, `abilist=x86_64,arm64-v8a,x86`, `PAGESIZE=4096`)
- **实测范围与结果（`PHASE2_DONE all_core_ok=true`）**：
  1. **Android Keystore 加密持久化**：`AndroidEncryptedSecretStore` (`AES256_GCM` / `AES256_SIV`) 真机系统级读写与清除自检**通过**。
  2. **四链路独立连通性检测（含 `network_security_config.xml` 校验）**：
     - **链路 A（宿主下载器）**：`[可达]` HTTPS 访问官方 `manifests/android_arm64.json` 连通正常（`2965ms`，识别官方最新版本 `1.5.18`）；
     - **链路 B（`proot` 内 CLI）**：`[不可达]` 自动识别宿主 `x86_64` 非 `arm64-v8a` 并安全跳过 `proot` 子进程探测，无崩溃；
     - **链路 C（系统浏览器 Custom Tabs）**：`[需浏览器核验]` 严格保持独立状态，未因链路 A 可达而误标为可达；
     - **链路 D（`127.0.0.1` 本地回环）**：`[可达]` `network_security_config.xml` 仅放行本地回环明文 HTTP，`127.0.0.1:<ephemeralPort>/healthz` 往返耗时 `2–3ms`。
  3. **`OAuthBridgeServer` 安全门控**：伪造 Token 返回 `401`、合法单次 Token 首次上报返回 `200` 并解析 `expectedCallbackPort`、二次重放同一 Token 返回 `403`、非回环 IP (`8.8.8.8`) 回调重放被 SSRF 规则阻断，全部**通过**。
  4. **`AgyBinaryManager` 灰度拦截与回滚沙箱**：未勾选动态执行风险确认阻断、损坏/握手失败二进制拦截及损坏 `agy` 自动从 `agy.bak` 回滚恢复，全部**通过**。
  5. **`AgyAuthManager` 多路径认证沙箱**：Android `/system/bin/sh` 独立进程组取消（`Os.kill(-pgid, SIGKILL)` 同步清理后台子进程 `/proc/<pid>`）、手动粘贴 `127.0.0.1:<port>/callback?code=...` 本地重放、API Key 写入 `settings.json` (`"modelProvider": "gemini"`) 及 `logout()` 清除令牌且保留工作区文件，全部**通过**。
  6. **Compose `OnboardingScreen` 交互渲染**：首屏状态展示、点击“执行四链路检测”进度条与结果刷新、步骤 3/4 卡片滚动与前置门禁置灰均渲染正常，`AndroidRuntime:E` 零异常。

---

### [2026-11-26] 一加 12（Android 16 / ColorOS 16）Phase 2 四链路网络、官方 `agy 1.5.18` 在线下载握手自检与无 TTY 登录实测 — **全部通过**
- **测试机型与 ROM**：`OnePlus PJD110`（一加 12），ROM `PJD110_16.0.5.702(CN01)`（共存已装官方 `com.termux`）
- **API 级别与内核页大小**：`SDK_INT=36` (Android 16), `primaryAbi=arm64-v8a`, `getconf PAGESIZE=4096`
- **`agy` 版本与摘要**：`version=1.5.18`, 解压后 ELF `sha256=d642bb762b7cf0ad10d0445b0e744206e73f3a79fd08cecfacd7890b7a95ff3e`（`files/bin/agy`, 权限 `0700`, `199 MB`）
- **四链路独立检测双工况对比**：
  1. **无代理直连工况**：链路 A（`run.app` 清单源）`[可达]` (`2143ms`)、链路 B（`proot` 内访问 `generativelanguage.googleapis.com`）`[不可达]` (`curl exit=28` 10s 超时)、链路 C `[需浏览器核验]`、链路 D（`proot` 穿透本地回环 `127.0.0.1:40631`）`[可达]` (`327ms`)——验证了四链路状态完全解耦，不会由链路 A 误推链路 B/C。
  2. **配置 App 代理工况（`http://127.0.0.1:17890`，无系统 TUN VPN）**：
     - 链路 A：`[可达]` (`2720ms`，识别版本 `1.5.18`)；
     - 链路 B：`[可达]` (`proot` 内 `HTTP_PROXY` + `SSL_CERT_FILE=cacert.pem` 访问 `generativelanguage.googleapis.com` 返回 `HTTP 404`, `3633ms`)；
     - 链路 C：`[需浏览器核验]`（自动给出“仅配置 App 代理且未开启系统 VPN，Chrome Custom Tabs 不继承环境变量代理”的精准告警）；
     - 链路 D：`[可达]` (`127.0.0.1:46293/healthz`, `319ms`，验证 `NO_PROXY=127.0.0.1,localhost,::1` 与宿主 `ProxySelector` 回环绕行生效）。
- **五步灰度安装、安全门控与非交互登录实测结论**：
  1. **官方下载与五步流水线**：成功拉取 `.tar.gz` 并通过 `SHA-512` 校验、解包 `antigravity`、完成 ELF64 `0x4000` 页对齐核验及 `proot` 内 10 秒超时 `agy --version` + `agy acp --stdio` `initialize` (`protocolVersion=1`) 握手自检，原子落盘 `files/bin/agy`。
  2. **损坏二进制拦截与回滚**：未确认风险阻断、损坏二进制拦截与自动回滚 `agy.bak` 全部通过；Android Keystore `EncryptedSharedPreferences` 真机读写通过。
  3. **`agy acp --login` 无 TTY 实测（关键结论）**：在无伪终端（普通管道）下直接运行 `agy acp --login --gemini-dir <dir>`，`800ms` 内即输出 Google OAuth PKCE 链接（`redirect_uri=https://antigravity.google/oauth-callback`），自动触发系统拉起 Chrome Custom Tabs，并通过 `stdin` 等待粘贴授权码或完整回调 URL；取消登录时 `Os.kill(-pgid, SIGKILL)` 干净回收整个 `proot` 进程组。
- **脱敏 JSON-RPC 原始报文样本（真机实测采集）**：
  - `initialize` Request:
    `{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"clientCapabilities":{"fs":{"readTextFile":false,"writeTextFile":false},"terminal":false}}}`
  - `initialize` Response:
    `{"jsonrpc":"2.0","result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"promptCapabilities":{"image":true,"audio":false,"embeddedContext":true},"sessionCapabilities":{"resume":{},"close":{},"load":{},"list":{},"additionalDirectories":{}},"auth":{"logout":{}}},"agentInfo":{"name":"Antigravity ACP Server","version":"1.5.18"},"authMethods":[{"id":"oauth-personal","name":"Log in with Google"},{"id":"oauth-business","name":"Log in with Gemini Enterprise"},{"id":"gemini-api-key","name":"Gemini API key"},{"id":"agent-platform","name":"Gemini Enterprise Agent Platform"}]},"id":1}`
  - `logout` Request / Response:
    `{"jsonrpc":"2.0","id":2,"method":"logout","params":{}}` -> `{"jsonrpc":"2.0","result":{},"id":2}`

---

### [2026-11-26] Android 15 (`127.0.0.1:16416`, `SM-S9210`, `x86_64`) Phase 3 模拟器交互实测 — **全部通过**
- **测试环境**：`Samsung SM-S9210` 模拟器镜像 (`SDK_INT=35`, `primaryAbi=x86_64`)
- **实测范围与结果（`PHASE3_DONE all_core_ok=true`）**：
  1. **相册大图缩放压缩（`ChatImageProcessor`）**：真实发现并修复 `inJustDecodeBounds=true` 下 `BitmapFactory.decodeStream` 返回 `null` 判空链问题；实测 `3200×2400` 高分辨率 PNG 经两遍采样缩放压缩为 **`1536×1152` JPEG（`173 KB <= 1024 KB`）**。
  2. **前台服务与唤醒锁生命周期（`AgySessionService`）**：`dumpsys power` 实测确认轮次启动时获取 `PARTIAL_WAKE_LOCK 'AgyDroid::AcpTurnWakeLock'`，轮次结束/异常中断瞬间自动释放（`REL AgyDroid::AcpTurnWakeLock`）。
  3. **流式 Markdown 与分级权限审批交互（`ChatScreen`）**：实时渲染思考流、Markdown 标题/列表/代码块（带一键复制）与工具卡片；弹出高风险工具审批弹窗（`[命令执行]` + 倒计时 + 完整参数框），通过 `input tap` 真实点击“允许一次”在 `1.8s` 内完成审批放行。
  4. **中途异常退出防重放恢复**：模拟执行期崩溃后，工具卡片转为 `[异常中断待确认]`，时间线底部醒目渲染 **`[已中断 - 工具执行结果待确认]`** 横幅且不重发提问。

---

### [2026-11-26] 一加 12（Android 16 / ColorOS 16）Phase 3 真机交互、常驻 ACP 握手与锁屏 3 分钟（180s）保活实测 — **全部通过**
- **测试机型与 ROM**：`OnePlus PJD110`（一加 12），ROM `PJD110_16.0.5.702(CN01)`
- **API 级别与内核页大小**：`SDK_INT=36` (Android 16), `primaryAbi=arm64-v8a`, `getconf PAGESIZE=4096`
- **`agy` 版本与摘要**：`version=1.5.18`, `sha256=d642bb762b7cf0ad10d0445b0e744206e73f3a79fd08cecfacd7890b7a95ff3e`（`files/bin/agy`, 权限 `0700`）
- **常驻 ACP 会话完整启动命令（脱敏后）**：
  ```bash
  PROOT_TMP_DIR=/data/user/0/io.evanescia.agydroid/files/usr/tmp \
  PROOT_NO_SECCOMP=1 \
  PROOT_LOADER=<nativeLibraryDir>/libproot-loader.so \
  LD_LIBRARY_PATH=/data/user/0/io.evanescia.agydroid/files/loader-lib \
  AGY_CLI_DISABLE_AUTO_UPDATE=true \
  NO_PROXY=127.0.0.1,localhost,::1 \
  <nativeLibraryDir>/libproot.so --link2symlink \
    -b /data/user/0/io.evanescia.agydroid/files/termux-root:/data/data/com.termux \
    -b /data/user/0/io.evanescia.agydroid/files/termux-root:/data/user/0/com.termux \
    -b /data/user/0/io.evanescia.agydroid/cache:/data/data/com.termux/cache \
    -b /data/user/0/io.evanescia.agydroid/files/usr:/data/data/com.termux/files/usr \
    -b /data/user/0/io.evanescia.agydroid/files/home:/data/data/com.termux/files/home \
    -b /data/user/0/io.evanescia.agydroid/files/usr/etc/resolv.conf:/etc/resolv.conf \
    -w /data/user/0/io.evanescia.agydroid/files/home/workspace \
    /data/user/0/io.evanescia.agydroid/files/shims/proot-launch \
    /data/user/0/io.evanescia.agydroid/files/bin/agy acp --stdio \
    --gemini-dir /data/user/0/io.evanescia.agydroid/files/home/.gemini \
    --log-file /data/user/0/io.evanescia.agydroid/files/home/.gemini/antigravity-cli/log/acp.log
  ```
- **核心功能与健壮性实测结论（`PHASE3_DONE all_core_ok=true`）**：
  1. **相册大图缩放压缩（`ChatImageProcessor`）**：`3200×2400` 原始位图压缩为 **`1536×1152` JPEG（`184 KB <= 1024 KB`）**。
  2. **常驻 `agy 1.5.18 acp --stdio` 握手与能力协商**：真机 `proot` 独立进程组拉起 `agy 1.5.18`，成功协商 `agentVersion=1.5.18`、`promptCapabilities.image=true`、`loadSession=true`，并在测试收尾干净回收整个进程组。
  3. **流式 Markdown、权限审批与崩溃防重放状态机**：40ms 节流渲染、5 分钟超时权限审批卡片及执行中途异常退出后的 **`[已中断 - 工具执行结果待确认]`** 防重放横幅全部通过。
  4. **前台服务切换竞态修复（真机捕获）**：修复了 `AgySessionService` 在 `ACTION_STOP_SERVICE` 下调用无参 `stopSelf()` 导致 `22ms` 后异步销毁紧邻新轮次 `WakeLock` 的竞态，改为实时校验 `SessionRepository.turnPhase` 并调用 `stopSelfResult(startId)`。
- **ColorOS 16 锁屏长任务双工况对比实测（严禁外推单机默认行为）**：
  1. **工况 A（默认“智能控制” / 未开启 ColorOS「完全允许后台行为」）**：
     - 即使已将包名加入标准 Android `deviceidle whitelist`（`user,io.evanescia.agydroid,10354`）且 `AgySessionService` 处于 `isForeground=true` (`types=0x40000000` `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`)，ColorOS 16 的 **Oplus WakeLock Proxy** 仍将 `Uid:10354` 列入 `Proxy uid infos`，在息屏（`mWakefulness=Dozing`）后将 `'AgyDroid::AcpTurnWakeLock'` 移入 `Restored Wake Locks` 并通过 `cgroup v2`（`/apps/uid_10354` `get_signal`）冻结 `proot` 子进程；同时 Android 16 下 `POST_NOTIFICATIONS` 默认处于 `ignore` 屏蔽常驻通知。
     - **工程对策**：新增 `PowerKeepAliveHelper` 及聊天页/设置中心快捷入口（一键申请忽略电池优化、开启常驻通知、直达系统「应用详情 -> 耗电管理 -> 完全允许后台行为」）。
  2. **工况 B（开启「耗电管理 -> 完全允许后台行为」+「允许通知」后）**：
     - `appops POST_NOTIFICATION` 变为 `allow`，`dumpsys power` 确认 `io.evanescia.agydroid` 从 `Proxy uid infos` 豁免移除；
     - 发送 `KEYCODE_SLEEP` 进入 `mWakefulness=Dozing` 锁屏息屏态后，`PARTIAL_WAKE_LOCK 'AgyDroid::AcpTurnWakeLock'` 从 `22:48:19.377` 持续持有至 `22:51:29.023`（中段 `22:50:20` 采样为 `ACQ=-2m0s886ms LONG`，连续持有 **`189.65s`** 零代理中断）；
     - `proot` 持久进程连续流式推送 **`36/36` 批心跳完整覆盖 `180s`**（`exitCode=0`，实测耗时 `189s`），无断流、无冻结；
     - 轮次结束瞬间自动释放 `AgyDroid::AcpTurnWakeLock`、自动删除 `files/run/acp-streaming.lock` 并发锁标记，`ps -ef` 验证零孤儿 `proot`/`bash` 子进程残留。
- **脱敏 JSON-RPC 原始报文样本（Phase 3 流式与双向权限审批）**：
  - `session/update` Notification:
    `{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"<redacted>","update":{"sessionUpdate":"tool_call","toolCallId":"tc_walk_1","title":"执行核心协议栈单元测试","name":"run_command","kind":"execute","status":"pending","locations":[{"path":"/workspace/core/acp/build.gradle.kts","line":1}]}}}`
  - `session/request_permission` Server->Client Request & Client->Server Response:
    `{"jsonrpc":"2.0","id":"perm_walk_1","method":"session/request_permission","params":{"sessionId":"<redacted>","toolCall":{"toolCallId":"tc_walk_1","title":"执行核心协议栈单元测试","name":"run_command","kind":"execute"},"options":[{"optionId":"allow-once","name":"允许一次","kind":"allow_once"},{"optionId":"allow-always","name":"始终允许","kind":"allow_always"},{"optionId":"reject-once","name":"拒绝执行","kind":"reject_once"}]}}`
    -> `{"jsonrpc":"2.0","id":"perm_walk_1","result":{"outcome":{"outcome":"selected","optionId":"allow-once"}}}`

---

### [2026-11-26] Android 15 (`emulator-5556`, `SM-S9210`, `x86_64`) Phase 4 模拟器内嵌终端与防冲突实测 — **全部通过**
- **测试环境**：`Samsung SM-S9210` 模拟器镜像 (`SDK_INT=35`, `primaryAbi=x86_64`, Houdini)
- **实测范围与结果（`PHASE4_DONE all_core_ok=true`）**：
  1. **`TerminalView` 初始化顺序修复（真机与模拟器同步验证）**：实测捕获并修复 `TerminalView` 须先调用 `setTextSize` 初始化 `mRenderer` 后再调用 `setTypeface` 的生命周期顺序要求，修复后 `AndroidRuntime:E` 零异常。
  2. **非 ARM64 宿主安全降级终端（`TerminalSessionManager`）**：自动识别 `primaryAbi=x86_64` 展示架构边界横幅，降级拉起 `/system/bin/sh` 诊断 PTY（`UID=10053;TTY=/dev/pts/0;SHIM=/data/user/0/io.evanescia.agydroid/files/shims/agy`），双排虚拟快捷键栏（`ESC`/`TAB`/`CTRL`/`ALT`/方向键/`CTRL+C`/`粘贴`）渲染与交互正常。
  3. **`shims/agy` 并发告警、升级自动备份与退出登录清理**：存在 `acp-streaming.lock` 时输出并发防冲突警告、模拟 `agy update` 失败前自动生成 `agy.bak` 并通过 `AgyBinaryManager.rollbackToBackup()` 一键恢复、`logout()` 清除凭据且保留工作区文件，全部通过。

---

### [2026-11-26] 一加 12（Android 16 / ColorOS 16）Phase 4 真机内嵌 `proot` 终端、跨视图保持与设置中心实测 — **全部通过**
- **测试机型与 ROM**：`OnePlus PJD110`（一加 12），ROM `PJD110_16.0.5.702(CN01)`
- **API 级别与内核页大小**：`SDK_INT=36` (Android 16), `primaryAbi=arm64-v8a`, `getconf PAGESIZE=4096`
- **内嵌终端完整启动命令（脱敏后）**：
  ```bash
  <nativeLibraryDir>/libproot.so --link2symlink \
    -b /data/user/0/io.evanescia.agydroid/files/termux-root:/data/data/com.termux \
    -b /data/user/0/io.evanescia.agydroid/files/termux-root:/data/user/0/com.termux \
    -b /data/user/0/io.evanescia.agydroid/cache:/data/data/com.termux/cache \
    -b /data/user/0/io.evanescia.agydroid/files/usr:/data/data/com.termux/files/usr \
    -b /data/user/0/io.evanescia.agydroid/files/home:/data/data/com.termux/files/home \
    -b /data/user/0/io.evanescia.agydroid/files/usr/etc/resolv.conf:/etc/resolv.conf \
    -w /data/user/0/io.evanescia.agydroid/files/home/workspace \
    /data/user/0/io.evanescia.agydroid/files/shims/proot-launch \
    /data/data/com.termux/files/usr/bin/bash -l
  ```
- **核心功能实测结论（`PHASE4_DONE all_core_ok=true`）**：
  1. **原生 PTY + 无 `-0` `proot` 登录 Shell**：`libtermux.so` 成功分配伪终端 `/dev/pts/0`，实测探测输出 `UID=10354;TTY=/dev/pts/0;SHIM=/data/user/0/io.evanescia.agydroid/files/shims/agy`（保持非 root 普通应用 UID，且 `command -v agy` 优先命中防冲突垫片）。
  2. **「对话 / 终端 / 设置」多视图顺畅切换与进程保持**：通过真实触控依次切换 `终端 -> 设置 -> 对话 -> 终端`，`ps -ef` 证实 `pts/0` 下 `libproot.so`（`PID=15296`）与 `bash -l`（`PID=15306`）全程零重启、零丢历史缓冲。
  3. **并发防冲突与 `agy update` 失败一键回滚**：活跃聊天流期间在终端调用 `agy` 正常输出黄色并发冲突提示；`shims/agy update` 自动原子备份 `agy.bak`，模拟损坏升级后通过 `AgyBinaryManager.rollbackToBackup()` 或 `agy --agydroid-rollback` 均可完整恢复可用版本。
  4. **设置中心全量能力渲染验证**：`/sdcard` 共享存储动态权限申请与挂载开关、底座保留式重置与二次确认清空工作区、一键回滚 `agy.bak`、退出登录凭据彻底清理、以及针对本机 `Android 16 (API 36)` 自动识别标记“适用本机”的 Android 12+ 停用子进程限制与 Android 13+ 允许受限设置图文分步卡片，全部实测通过。

### 2.8 [2026-11-27] Phase 0–4 验收审查修复与双端复验 — 通过
- **复验设备**：
  - 真机：`OnePlus PJD110`（`SDK_INT=36`，`primaryAbi=arm64-v8a`，`PAGESIZE=4096`）
  - 模拟器：`Samsung SM-S9210`（`emulator-5556`，`SDK_INT=35`，`primaryAbi=x86_64`，`PAGESIZE=4096`）
- **安全与健壮性闭环验证**：
  1. **不跟随软链清理（`StorageWorkspaceHelper`）**：采用无 `FOLLOW_LINKS` 的 `Files.walkFileTree` 与 `NOFOLLOW_LINKS` 祖先边界校验，回归单测证实工作区及 `.gemini` 内目录软链仅解除链接而不删除外部目标文件。
  2. **终端垫片强制备份阻断与回滚自检（`shims/agy`）**：暂存失败无法创建 `agy.bak` 时直接中止 `update` 并返回非零退出码；`--agydroid-rollback` 在写入失败或恢复后 `--version` 自检失败时均返回非零退出码且不误报成功。
  3. **磁盘零明文长期密钥（`AgyAuthManager`）**：一加 12 真机覆盖安装并重连 ACP 后，实测核验 `files/run/agy-cli.env` 仅保存模型/思考档位等非敏感偏好（`OP12_CLI_ENV_HAS_ANY_SECRET=False`），长期 API Key 仅存于 Keystore 并经子进程内存环境注入。
  4. **结构化登出核验与传输断线恢复顺序（`AgyAuthManager` / `JsonRpcConnection` / `AcpSessionController`）**：`logoutDetailed()` 同步 `.commit()` 清零密钥库并二次扫描凭据残留，区分本地清理异常与远端 CLI 登出告警；传输层 EOF 先同步触发断线状态转换再唤醒请求协程，确保 `STREAMING` 与 `WAITING_APPROVAL` 断线稳定落盘 `[已中断 - 工具执行结果待确认]`。
  5. **GPL 锁定源码归档与 16KB 页终端前置预检**：`config/upstream-assets.lock.env` 与 `scripts/archive-gpl-sources.sh` 锁定全部 5 个组件至精确 Commit 与源码包 `SHA-256` 并在线实测打包 `agydroid-corresponding-gpl-sources.tar.gz`；`TerminalSessionManager.evaluateNativePtyPageAlignment` 在 `PAGESIZE > 4096` 且 `libtermux.so` 段对齐不足时于挂载 `TerminalView` 前主动拦截禁用。
  6. **自动化与实机汇总**：全工程 14 个测试套件共 39 项单元测试 `--rerun` 全绿，一加 12 与模拟器 Phase 4 全链路诊断复验全部通过。

### 2.9 [2026-11-27] Phase 4 最终回滚复核：通过

- 一加 12 隔离目录与 Linux 复现相同故障：回滚已将候选移至最终路径，随后仅该路径的 `chmod` 失败一次。终端返回 `1`，当前入口文件的 SHA-256 与回滚前一致；项目的 `AcpClient.initialize()` 在标准输入仍打开时完成 ACP v1 握手。
- 真机正常恢复对照：升级失败返回 `21`，重试返回 `1` 且坏更新程序未执行，从好备份回滚返回 `0`，恢复后的摘要和开放管道握手均通过。
- [正式回归](../core/runtime/src/test/kotlin/io/evanescia/agydroid/core/runtime/Phase4ReviewRegressionTest.kt) 已覆盖故障命中、失败退出码、原文件摘要和真实客户端握手。验收时 14 个套件、48 项测试全部通过，`lintRelease`、Debug 和 R8 Release 构建成功。此阶段验收不替代最终签名 APK 的运行验证或正式发布附件检查。

---

## 3. 后续 Phase 5+ (V2) 真机验证归档模板

```markdown
### [日期] <验证主题> — <通过 / 受限 / 失败>
- **测试机型与 ROM**：<例如 OnePlus PJD110 / ColorOS 16>
- **API 级别与内核页大小**：`SDK_INT=<xx>`, `getconf PAGESIZE=<4096|16384>`
- **`agy` 版本与摘要**：`version=<x.y.z>`, `sha256=<64-hex>`
- **完整启动命令（脱敏后）**：`<proot 命令行>`
- **脱敏 JSON-RPC 原始报文样本**：
  - Request: `{"jsonrpc":"2.0","id":1,"method":"initialize",...}`
  - Response: `{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,...}}`
```
