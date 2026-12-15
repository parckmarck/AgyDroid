# 真机兼容性实测证据与报文归档（Compatibility Evidence）

本文档用于归档 `AgyDroid`（`io.evanescia.agydroid`）在各 Android 版本、ROM 与内核页大小环境下的实测证据链。严禁将单机观察直接外推为全局结论。

---

## 1. 基线状态总表

| 类别 | 验证项 | 当前状态 | 证据摘要 / 待办要求 |
| :--- | :--- | :--- | :--- |
| 二进制依赖 | `agy 1.5.17` / `1.5.18` 动态链接表 | **已验证** | 解释器 `/system/bin/linker64`，仅链接系统 `libc.so`、`libm.so`、`libdl.so`、`liblog.so`，无硬编码 `/data/data/com.termux` 依赖 |
| 二进制依赖 | `proot 5.1.107.102` 动态链接表 | **已验证** | `DT_NEEDED`: `libtalloc.so.2`、`libandroid-shmem.so`、`libc.so`；附加 `libexec/proot/loader` (`libproot-loader.so`)；通过宿主 `files/loader-lib` 软链成功加载，进入内部会话后经 `proot-launch` 清理 `LD_LIBRARY_PATH` |
| 更新端点 | 官方自动更新服务 | **已验证（防变）** | 实测清单端点 `https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json`（返回 `version`、`url`、`sha512`）；须保留临时下载哈希核验与本地导入兜底 |
| 页大小兼容 | `agy` + 内置底座 + `proot` **16KB Page Size** | **核心 ELF 对齐已验证；非整机验证** | `agy 1.5.18`、底座的 `bash`/`apt`/`dpkg` 及四个暂存的原生组件经 `readelf -l -W` 检查，`PT_LOAD` 的 `p_align` 均为 `0x4000`。内嵌终端的 `libtermux.so` 为 `0x1000`，在页对齐不足的设备上禁用 PTY。 |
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
  - `libandroid-shmem 0.7` (`.deb` SHA-256: `0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6`)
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
  - `libtermux.so`（JitPack `terminal-emulator:v0.118.1`）：`['0x1000', '0x1000']`（4KB 对齐，不满足 16 KB 页要求）

---

### [2026-11-26] Android 15 (`emulator-5556`, `x86_64` + Houdini) 架构边界验证 — **自动识别阻断通过**
- **测试环境**：`Samsung SM-S9210` 模拟器镜像 (`SDK_INT=35`, `primaryAbi=x86_64`, `/system/bin/houdini64`)
- **结论**：底座原子解压与 `libproot.so --version` 动态链接正常，但 `libhoudini.so` 不支持模拟 ARM64 `ptrace` 且拦截私有目录独立 PIE 可执行文件（`0xdead101b`）；`RuntimeEnvManager` 已按 `Build.SUPPORTED_ABIS[0]` 自动识别非 `arm64-v8a` 主架构并在 250ms 内给出明确提示。

---

### [2026-11-26] Android 15 (`127.0.0.1:16416`, `SM-S9210`, `x86_64` + Houdini) 模拟器实测 — **核心宿主链路与架构边界全部通过**
- **测试环境**：`Samsung SM-S9210` 模拟器镜像 (`SDK_INT=35`, `primaryAbi=x86_64`, `abilist=x86_64,arm64-v8a,x86`, `PAGESIZE=4096`)
- **实测范围与结果**：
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

### [2026-11-26] 一加 12（Android 16 / ColorOS 16）四链路网络、官方 `agy 1.5.18` 在线下载握手自检与无 TTY 登录实测 — **全部通过**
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

### [2026-11-26] Android 15 (`127.0.0.1:16416`, `SM-S9210`, `x86_64`) 模拟器交互实测 — **全部通过**
- **测试环境**：`Samsung SM-S9210` 模拟器镜像 (`SDK_INT=35`, `primaryAbi=x86_64`)
- **实测范围与结果**：
  1. **相册大图缩放压缩（`ChatImageProcessor`）**：真实发现并修复 `inJustDecodeBounds=true` 下 `BitmapFactory.decodeStream` 返回 `null` 判空链问题；实测 `3200×2400` 高分辨率 PNG 经两遍采样缩放压缩为 **`1536×1152` JPEG（`173 KB <= 1024 KB`）**。
  2. **前台服务与唤醒锁生命周期（`AgySessionService`）**：`dumpsys power` 实测确认轮次启动时获取 `PARTIAL_WAKE_LOCK 'AgyDroid::AcpTurnWakeLock'`，轮次结束/异常中断瞬间自动释放（`REL AgyDroid::AcpTurnWakeLock`）。
  3. **流式 Markdown 与分级权限审批交互（`ChatScreen`）**：实时渲染思考流、Markdown 标题/列表/代码块（带一键复制）与工具卡片；弹出高风险工具审批弹窗（`[命令执行]` + 倒计时 + 完整参数框），通过 `input tap` 真实点击“允许一次”在 `1.8s` 内完成审批放行。
  4. **中途异常退出防重放恢复**：模拟执行期崩溃后，工具卡片转为 `[异常中断待确认]`，时间线底部醒目渲染 **`[已中断 - 工具执行结果待确认]`** 横幅且不重发提问。

---

### [2026-11-26] 一加 12（Android 16 / ColorOS 16）真机交互、常驻 ACP 握手与锁屏 3 分钟（180s）保活实测 — **全部通过**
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
- **核心功能与健壮性实测结论**：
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
- **脱敏 JSON-RPC 原始报文样本（流式与双向权限审批）**：
  - `session/update` Notification:
    `{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"<redacted>","update":{"sessionUpdate":"tool_call","toolCallId":"tc_walk_1","title":"执行核心协议栈单元测试","name":"run_command","kind":"execute","status":"pending","locations":[{"path":"/workspace/core/acp/build.gradle.kts","line":1}]}}}`
  - `session/request_permission` Server->Client Request & Client->Server Response:
    `{"jsonrpc":"2.0","id":"perm_walk_1","method":"session/request_permission","params":{"sessionId":"<redacted>","toolCall":{"toolCallId":"tc_walk_1","title":"执行核心协议栈单元测试","name":"run_command","kind":"execute"},"options":[{"optionId":"allow-once","name":"允许一次","kind":"allow_once"},{"optionId":"allow-always","name":"始终允许","kind":"allow_always"},{"optionId":"reject-once","name":"拒绝执行","kind":"reject_once"}]}}`
    -> `{"jsonrpc":"2.0","id":"perm_walk_1","result":{"outcome":{"outcome":"selected","optionId":"allow-once"}}}`

---

### [2026-11-26] Android 15 (`emulator-5556`, `SM-S9210`, `x86_64`) 模拟器内嵌终端与防冲突实测 — **全部通过**
- **测试环境**：`Samsung SM-S9210` 模拟器镜像 (`SDK_INT=35`, `primaryAbi=x86_64`, Houdini)
- **实测范围与结果**：
  1. **`TerminalView` 初始化顺序修复（真机与模拟器同步验证）**：实测捕获并修复 `TerminalView` 须先调用 `setTextSize` 初始化 `mRenderer` 后再调用 `setTypeface` 的生命周期顺序要求，修复后 `AndroidRuntime:E` 零异常。
  2. **非 ARM64 宿主安全降级终端（`TerminalSessionManager`）**：自动识别 `primaryAbi=x86_64` 展示架构边界横幅，降级拉起 `/system/bin/sh` 诊断 PTY（`UID=10053;TTY=/dev/pts/0;SHIM=/data/user/0/io.evanescia.agydroid/files/shims/agy`），双排虚拟快捷键栏（`ESC`/`TAB`/`CTRL`/`ALT`/方向键/`CTRL+C`/`粘贴`）渲染与交互正常。
  3. **`shims/agy` 并发告警、升级自动备份与退出登录清理**：存在 `acp-streaming.lock` 时输出并发防冲突警告、模拟 `agy update` 失败前自动生成 `agy.bak` 并通过 `AgyBinaryManager.rollbackToBackup()` 一键恢复、`logout()` 清除凭据且保留工作区文件，全部通过。

---

### [2026-11-26] 一加 12（Android 16 / ColorOS 16）真机内嵌 `proot` 终端、跨视图保持与设置中心实测 — **全部通过**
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
- **核心功能实测结论**：
  1. **原生 PTY + 无 `-0` `proot` 登录 Shell**：`libtermux.so` 成功分配伪终端 `/dev/pts/0`，实测探测输出 `UID=10354;TTY=/dev/pts/0;SHIM=/data/user/0/io.evanescia.agydroid/files/shims/agy`（保持非 root 普通应用 UID，且 `command -v agy` 优先命中防冲突垫片）。
  2. **「对话 / 终端 / 设置」多视图顺畅切换与进程保持**：通过真实触控依次切换 `终端 -> 设置 -> 对话 -> 终端`，`ps -ef` 证实 `pts/0` 下 `libproot.so`（`PID=15296`）与 `bash -l`（`PID=15306`）全程零重启、零丢历史缓冲。
  3. **并发防冲突与 `agy update` 失败一键回滚**：活跃聊天流期间在终端调用 `agy` 正常输出黄色并发冲突提示；`shims/agy update` 自动原子备份 `agy.bak`，模拟损坏升级后通过 `AgyBinaryManager.rollbackToBackup()` 或 `agy --agydroid-rollback` 均可完整恢复可用版本。
  4. **设置中心全量能力渲染验证**：`/sdcard` 共享存储动态权限申请与挂载开关、底座保留式重置与二次确认清空工作区、一键回滚 `agy.bak`、退出登录凭据彻底清理、以及针对本机 `Android 16 (API 36)` 自动识别标记“适用本机”的 Android 12+ 停用子进程限制与 Android 13+ 允许受限设置图文分步卡片，全部实测通过。

### [2026-11-27] 一加 12：凭据与回滚

- 重连 ACP 后 `files/run/agy-cli.env` 未见长期密钥。`agy.bak` 备份失败时终端中止升级。
- 一加 12 隔离目录与 Linux 复现相同故障：回滚已将候选移至最终路径，随后仅该路径的 `chmod` 失败一次。终端返回 `1`，当前入口文件的 SHA-256 与回滚前一致；项目的 `AcpClient.initialize()` 在标准输入仍打开时完成 ACP v1 握手。
- 真机正常恢复对照：升级失败返回 `21`，重试返回 `1` 且坏更新程序未执行，从好备份回滚返回 `0`，恢复后的摘要和开放管道握手均通过。

## 3. 手机操控与急停

以下数据只对应所列日期、设备和构建。不同测量分别记录入口阻断、驱动取消与内核进程退出时间。

### [2026-11-30] Shizuku 与 Root

- 一加 12 `PJD110`（Android 16，ARM64，4 KB 页，旁路调试包）使用 Shizuku；MuMu `SM-S9210`（Android 15，4 KB 页）使用 Root。当次构建在未授权和只读模式下均未观察到 MCP 监听端口。
- **当前实现边界**：`DISABLED` 不监听；`OBSERVE_ONLY` 与 `FULL_CONTROL` 在 ACP 会话需要端点时才启动本地 MCP 监听。仅观察模式只允许读取，拒绝写操作。旧构建的监听记录不代表当前版本已复测。
- **端到端 MCP Streamable HTTP (`127.0.0.1`)、零落盘观测与安全门控实测**：
  - **纯内存截图与 Android 原生 `WEBP_LOSSY` 转码**：
    - 一加 12 真机（`SHIZUKU_FULL`，`ShizukuShellUserService` `ParcelFileDescriptor.createPipe()` 跨 Binder 流式传输原图，规避 `TransactionTooLargeException`）：`1080x2376 -> 291x640`（`maxLongEdgePx=640`，`webpBytes=9856`）与双会话并发隔离 `582x1280`（`maxLongEdgePx=1280`），全程不写 `/sdcard`。
    - Android 15 模拟器（`ROOT_FULL`）：`900x1600 -> 360x640`（`webpBytes=4586`）与双会话 `720x1280` 并发互不串扰。
  - **动态高频刷新屏幕 UI 树直采与防冻结保护（真机关键修复）**：
    - 真机发现 1：ColorOS 16 `Osense` 后台冻结器会在应用切入后台操控第三方界面时冻结未挂前台服务的进程（耗时飙升至 `189.6s`）；接入 `AgySessionService` 前台防冻结通知后，全套端到端实测总耗时降至 **`17.06s`**。
    - 真机发现 2：开启前台持续通知胶囊或处于 120Hz 连续动画界面时，AOSP `/system/bin/uiautomator dump` 内部 `waitForIdle(1000, 10000)` 会等待满 10s 后抛出 `TimeoutException` 并直接报错 `ERROR: could not get idle state.` 中止导出。新增 `PrivilegedUiTreeDumper`（经 `app_process` 加载 `/system/framework/uiautomator.jar`，采用有界 `waitForIdle(150, 600)` 捕获超时后直读活动窗口 `AccessibilityNodeInfo` 树并输出至 `/proc/self/fd/1`），在一加 12 持续前台通知状态下稳定秒级导出完整压缩 XML 树。
  - **中文剪贴板安全粘贴、敏感输入框拦截与切窗失效闭环**：
    - `PrivilegedClipboardHelper`（`EXTRA_IS_SENSITIVE = true` + 受控 `KEYCODE_PASTE` + `finally` 强制清空剪贴板）在真机与模拟器均成功注入中文测试串并通过实时 UI 树回读校验，执行后宿主读取剪贴板确认零残留；末尾可选 `ENTER` 独立二次校验会话/轮次与目标窗口。
    - 模拟器 `com.example.newsdemo` 实测点击 `password="true"` 输入框后调用 `device_input_text` 稳定拦截并返回 `[SENSITIVE_PASSWORD_FIELD]`；真机无焦点输入状态稳定返回 `[NO_FOCUSED_INPUT_FIELD]`。
    - 黑名单包（`me.weishu.kernelsu`、`moe.shizuku.privileged.api`、`io.evanescia.agydroid` 及 `.debug` 自身包名）全部返回 `[BLOCKED_PACKAGE]`；外部切窗（如跳转 `com.android.settings`）后旧观测租约下的点击请求立即被拦截并返回 `[TARGET_WINDOW_CHANGED]`。
- 该次急停采样未预先确认手势进程已启动。以下复测另行记录了派发与退出时间。

### [2026-12-02] Android 15 模拟器：Root

- **测试环境**：`Samsung SM-S9210`（MuMu Player 12，`127.0.0.1:16416`，`Android 15 / SDK_INT=35`，`PAGESIZE=4096`，`KernelSU 3.2.5` `ROOT_FULL`），测试包 `app-debug.apk` (`SHA-256: 93ed7d444779f2dfa7cb3558dab08f8dbf9f6af13c9f160f348a2b4706f28704`)，`app-debug-androidTest.apk` (`SHA-256: e5c0aacd0f4aca5ff192747f2d0eda6bc926f2da7267bb4880264fff7d9470bc`)，R8 Release 未签名构建包 `app-release-unsigned.apk` (`SHA-256: a075e54cbcbe66b22013e8073680fa41b8ca8243dd16e378390f401c2a92ec2d`)。
- **四项敏感窗口前台拒绝实测结果（全部在持有前序有效观测凭据的前提下直连本地 MCP HTTP 验证）**：
  1. **宿主窗口（`io.evanescia.agydroid/.app.MainActivity`）前台请求 `device_screenshot`**：拒绝返回 `[BLOCKED_PACKAGE]`，响应不含任何 `"type":"image"` 数据，`screencapDelta=0`（零截屏命令执行）；
  2. **宿主窗口（`io.evanescia.agydroid/.app.MainActivity`）前台请求 `device_tap`**：拒绝返回 `[BLOCKED_PACKAGE]`，`inputDelta=0`（零 `input` 命令派发），宿主窗口 `hostTouchDelta=0`（零 `MotionEvent` 触达）；
  3. **系统权限弹窗（`com.android.permissioncontroller/.../GrantPermissionsActivity`）前台请求 `device_screenshot`**：拒绝返回 `[BLOCKED_SYSTEM_WINDOW]`，响应不含任何 `"type":"image"` 数据，`screencapDelta=0`；
  4. **系统权限弹窗（`com.android.permissioncontroller/.../GrantPermissionsActivity`）前台请求 `device_tap`**：拒绝返回 `[BLOCKED_SYSTEM_WINDOW]`，`inputDelta=0`，目标运行时权限保持 `PERMISSION_DENIED`（`permStillDenied=true`）。
- **剪贴板观察者哨兵及正常/强杀双路径实测结果**：
  - 正向哨兵：`CLIPBOARD_OBSERVER_CANARY=VERIFIED readSucceeded=true`（证实观察者具备真实后台剪贴板读取权限）；
  - 正常中文粘贴：`CHINESE_PASTE_NORMAL_PATH=VERIFIED scenario=EXECUTED_NEWSDEMO postClipReadOk=true zeroResidue=true`；
  - 强杀中途补偿与用户剪贴保留：`CLIPBOARD_FORCE_KILL_COMPENSATION=VERIFIED backend=ROOT_FULL preKillObserved=true cancelMs=188 postKillReadOk=true zeroResidue=true userClipPreserved=true`（强杀前实测观测到临时剪贴项在系统剪贴板中存活，强杀及进程外补偿后确认为零残留，且非匹配标签不覆盖用户既有剪贴项）。
- **已派发 `touchscreen swipe` 内核 PID 急停实测结果**：
  - 请求 `durationMs=4500`（符合 `LocalMcpServer` `<= 5000ms` 上限），先经 `/proc` 探针确认 `touchscreen swipe` 真实子进程已启动运行（`dispatchWaitMs=50ms`，`dispatchedPids=6549,6564`），随后触发急停：
  - `guardTripMs=0ms`（`<= 50ms`）、`driverCancelMs=184ms`（`<= 500ms`）、`totalStopJoinMs=209ms`（`<= 500ms`）、内核 `/proc/<pid>/stat` 确认全部派发 PID 退出 `pidVerifiedDeadMs=412ms`（`<= 500ms`），总墙钟耗时 `swipeWallElapsedMs=2665ms < 4500ms`，返回错误码 `COMMAND_CANCELLED`。

### [2026-12-09] Android 15 模拟器：无障碍与 R8 冷启动

- `SM-S9210` 横屏首轮测得本地急停 `84ms`。下列构建复测时，窗口解析仅忽略明确折叠、零面积的输入法窗口。
- **环境与本次构建包 SHA-256**：`Samsung SM-S9210`（`127.0.0.1:16416`，Android 15 / `SDK_INT=35`，`1920x1080` 横屏，`KernelSU / su`）：
  - `app-debug.apk`：`037e49b9a98082e0e5611ced537867c078073f6077863648d5021b0784f80b9d`
  - `app-debug-androidTest.apk`：`b29ff2bd80d5684ba445960775d930694bcdd7f6042cb69f034b164343c377ef`
  - `app-release.apk`（临时签名验证包，测后已卸载）：`835cee0d59a5964f20d1e11e92db8d72b767e0805121cf80f140c8e5e640c1dc`
- **Root**：
  - 懒加载 MCP（含双密钥 `/mcp/{token}` + `Authorization: Bearer` 鉴权）与 WebP 转码通过；
  - 四项敏感前景窗口拒绝（宿主截图/点击 `[BLOCKED_PACKAGE]`、系统权限弹窗截图/点击 `[BLOCKED_SYSTEM_WINDOW]`）全部零派发通过；
  - 中文剪贴板哨兵、正常粘贴零残留（`CHINESE_PASTE_NORMAL_PATH=VERIFIED`）、强杀剪贴板补偿（`cancelMs=185`，`zeroResidue=true`，`userClipPreserved=true`）及密码框点击/跨密码框滑动拦截（`[SENSITIVE_PASSWORD_FIELD]`）全部通过；
  - 已派发 `4500ms` 滑动急停：`guardTripMs=0ms`、`driverCancelMs=184ms`、`totalStopJoinMs=243ms`、`pidVerifiedDeadMs=445ms <= 500ms`（`trackedRootPids=11556`、`gestureExecutorPids=11562` 全部核验为 `DEAD`）。
- **Bitmap 遮罩**：真实 ART/Skia `Bitmap` 掩码与 `WEBP_LOSSY` 编码通过。
- **无障碍**：Android 15 `AgyAccessibilityService` 绑定、自保护 `[BLOCKED_PACKAGE]`、悬浮急停球截图黑框涂黑（`1280x720` WebP `12102B`，球心 `RGB=(0,0,0)`）与点击拦截（`[OUT_OF_WINDOW_BOUNDS]`）、首段滑动生效后并发双驱动急停 **`83ms <= 500ms`**（`guardMs=0`，`mcpMs=0`，`driverKillMs=83`，`slaPass=true`）全部通过。
- **R8 收缩 `app-release.apk` 冷启动与无障碍绑定**：安装冷启动 `TotalTime=374ms`（`RELEASE_PID=12566`，零崩溃，Compose 引导页渲染正常），允许受限设置后 `AgyAccessibilityService` 实测绑定 `capabilities=161`（`Crashed services: {}`）。测试完成后已关闭无障碍并还原模拟器环境。

### [2026-12-13] SM-S9210 模拟器：宿主功能与 R8 启动

- **测试环境**：`Samsung SM-S9210`（`127.0.0.1:16416`，Android 15 / `SDK_INT=35`，`x86_64`，`1920x1080` 横屏）

- `BitmapMaskTest` 通过，耗时 `21ms`。底座解压 `3483` 个文件，执行了宿主下载器、CLI 进程、系统浏览器和本地回环四链路探测。
- 验证 AI 回复全文与代码块一键复制（`IS_SENSITIVE=false`）、长按选词及内嵌终端降级 PTY。
- 无障碍自保护返回 `[BLOCKED_PACKAGE]`。R8 构建冷启动 `343ms`，无障碍服务绑定后 `capabilities=161`。

本记录仅覆盖上述模拟器和当次构建，不替代原生 ARM64 真机对 `v1.0.0` 签名候选包的 ACP 握手、消息编解码与 OAuth 登录、退出最终验收。

### [2026-12-15] 一加 12：v1.0.0 正式签名 R8 Release

- **测试环境与构建摘要**：一加 12（`OnePlus PJD110`，Android 16 / ColorOS 16，`SDK 36`，`arm64-v8a`，与官方 `com.termux` 共存）；文案清理后重签构建 `AgyDroid-v1.0.0-arm64-v8a-release.apk`（`versionCode=2`、`versionName=1.0.0`，`SHA-256: 8a1c2ba4398bb14190e77c35fa3e6740c908e7fb8b9175affc5bc9e99b58c622`），冷启动 `495ms`（文案清理前同基线签名包冷启动 `461ms`），全程零崩溃。
- **原生对话**：在 ARM64 `proot` 内连接 `Antigravity ACP Server 1.5.18`，思考过程流式显示，Markdown 标题、列表和 Kotlin 代码块正常渲染；对话、终端与设置页均已核验新界面文案。
- **复制与选词**：复制 AI 回复全文和单个代码块后，ColorOS 16 输入法剪贴板条直接显示明文，粘贴内容可读、无遮罩；长按选词正常弹出系统「复制 / 全选」菜单。
- **内嵌终端**：原生 PTY 输出 `UID=10354`、`LD=[]`、`SHIM=/data/user/0/io.evanescia.agydroid/files/shims/agy`、`apt 2.8.4 (aarch64)`；跨页切换未重启终端。
- **自检**：版本栏显示纯版本号 `proot: 5.1.107.102`，7 个核心 ELF 对齐检查均为 `0x4000`；四链路报告以纯文本展示，A、B、D 可达，C 独立判断。

边界说明：ELF 对齐检查不等于在 16 KB 页设备上完成 PTY 实测；为保留机内原有登录态，本次真机未触发「退出登录」及有损回滚测试，也未在非 Root ColorOS 上绕过受限设置开启无障碍。
