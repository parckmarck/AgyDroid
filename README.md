# AgyDroid (`io.evanescia.agydroid`)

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
- `:feature:onboarding` — 首次启动引导向导
- `:feature:chat` — 原生流式聊天与分级审批 UI
- `:feature:terminal` — 内嵌 `terminal-view` 终端与虚拟快捷键栏
- `:feature:settings` — 工作区授权、底座修复重置、`agy` 回滚与系统受限设置引导

## 构建与校验命令

首次从源码构建请使用 Linux 或 WSL，配置 JDK 17 与 Android SDK 35。开源运行时资产不提交到 Git，打包前先在仓库根目录执行和 CI 相同的准备步骤：

```bash
REQUIRE_NATIVE_SO=true ./scripts/stage-runtime-assets.sh
```

```bash
# 运行核心协议栈、运行时与安全门控 JVM 单元测试
./gradlew :core:acp:testDebugUnitTest :core:runtime:testDebugUnitTest
./gradlew :core:mcp-host:testDebugUnitTest :core:device-control:testDebugUnitTest

# 运行 Lint 与 Debug / Release (含 R8 收缩) 双构建检查
./gradlew lintRelease assembleDebug assembleRelease
```
