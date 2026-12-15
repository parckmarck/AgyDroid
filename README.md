# AgyDroid

面向 Android ARM64 设备的独立开源 Antigravity CLI (`agy`) 客户端。无需预先安装 Termux，内置原生 Jetpack Compose 聊天界面（对接 `agy acp --stdio`）与 Termux `terminal-view` 终端双视图。

## 核心工程基线

- **包名与模块命名空间**：`io.evanescia.agydroid`
- **开源许可证**：`GPL-3.0-or-later`（详见 [LICENSE](LICENSE) 与 [THIRD_PARTY_NOTICES.md](docs/THIRD_PARTY_NOTICES.md)）
- **SDK 与 ABI 策略**：仅 `arm64-v8a`；`compileSdk = 35`、`minSdk = 28`、`targetSdk = 28`（规避 Android 10+ 可写应用目录动态二进制 `W^X` 执行拦截）
- **合规红线**：仓库与 APK 绝不内置闭源 `agy` 二进制；首次启动在用户知情同意后在线下载校验或本地导入
- **信任边界声明**：`proot`（无 `-0` 普通 UID 模式）仅用于 `/data/data/com.termux/files/usr` 路径重映射，**不是安全隔离沙盒**

## 模块结构

- `:app` — Android 宿主组装模块（单 Activity 导航、前台保活服务 `AgySessionService`、资产垫片与 R8 规则）
- `:core:runtime` — 底座防越界原子安装、无 `-0` `proot` 命令构建、四链路网络探测、`agy` 灰度切换回滚、OAuth 本地桥接
- `:core:acp` — 纯 Kotlin ACP JSON-RPC 2.0 协议栈（16MB 有界行解码、未知字段容错、40ms 节流、崩溃中断“待确认”语义）
- `:core:mcp-host` — V2 宿主侧 MCP Streamable HTTP 服务与 `HostSecurityGuard` 独立安全门控/敏感包名黑名单
- `:core:device-control` — V2 统一设备操控路由（Shizuku / Root / 无障碍分级降级、`DisplayScaler` 坐标逆映射、急停球）
- `:core:designsystem`：共享 Compose 主题、启动画面与界面组件
- `:feature:onboarding` — 首次启动引导向导
- `:feature:chat`：流式回复、长按选词、复制 Markdown 全文或代码、分级审批
- `:feature:terminal` — 内嵌 `terminal-view` 终端与虚拟快捷键栏
- `:feature:settings` — 工作区授权、底座修复重置、`agy` 回滚与系统受限设置引导

## V2 与验证边界

手机操控默认关闭。开启后，原生聊天通过 ACP 会话下发本地 MCP 地址与 Bearer 凭据；宿主独立检查会话、当前提问、授权模式和敏感窗口。Shizuku / Root 不可用时可启用无障碍兜底：API 28–29 使用 UI 树，不提供无障碍截图；API 30+ 支持截图。侧载后可能需要手动允许受限设置。

悬浮球和通知栏急停先阻断新请求，再取消手势并终止活跃驱动进程，本地目标 `≤ 500ms`。ACP 取消与超时强杀另行计时。已派发的点击无法撤销。设备实测与 16 KB 页大小限制见[兼容性记录](docs/compatibility-evidence.md)。

## 构建与校验命令

首次从源码构建请使用 Linux 或 WSL，配置 JDK 17 与 Android SDK 35。开源运行时资产不提交到 Git，打包前先在仓库根目录执行和 CI 相同的准备步骤：

```bash
set -euo pipefail
for script in gradlew scripts/*.sh app/src/main/assets/shims/*; do sh -n "$script"; done
PYTHONPYCACHEPREFIX="${TMPDIR:-/tmp}/agydroid-pycache" python3 -m py_compile scripts/*.py
git ls-files -z | python3 scripts/verify-apk-release-gates.py --check-tracked-files
python3 -B -m unittest discover -s scripts -p 'test_release_gates.py'
REQUIRE_NATIVE_SO=true ./scripts/stage-runtime-assets.sh
./gradlew testDebugUnitTest
./gradlew lintRelease assembleDebug assembleRelease :app:compileDebugAndroidTestKotlin
python3 scripts/verify-apk-release-gates.py --expected-version-name 1.0.0 app/build/outputs/mapping/release/mapping.txt app/build/outputs/apk/{debug,release}/*.apk
```

上述命令会编译设备测试。连接设备后运行 `./gradlew :app:connectedDebugAndroidTest`，验证真实 Bitmap 遮罩和 WebP 编码。

发布前执行 `./scripts/archive-gpl-sources.sh` 生成对应源码归档和清单。仅推送 `v*` 标签会发布 GitHub Release；手动 `dry_run` 使用临时签名。未设置 `SIGNING_STORE_FILE`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD` 时，本地 Release 默认未签名。
