# 第三方开源组件声明与源码获取说明（Third-Party Notices）

`AgyDroid`（包名 `io.evanescia.agydroid`）主工程依据 **GNU General Public License v3.0 or later (`GPL-3.0-or-later`)** 授权发布，详见仓库根目录 `LICENSE` 文件。

## 1. 合规边界声明

1. **绝不内置闭源 `agy` 可执行文件**：本仓库源码、构建缓存与发布的 APK 安装包均**不包含**专有的 Antigravity CLI (`agy`) 二进制文件。运行期所需的 `agy` 由用户在首次引导中知情同意后从官方渠道下载并校验哈希，或由用户自行本地导入。
2. **`proot` 信任边界声明**：内置 `proot` 仅用于 `/data/data/com.termux/files/usr` 用户态路径重映射以兼容 Termux 软件包生态，**不构成针对不受信任代码的安全沙盒**。
3. **16 KB 页大小兼容性边界声明**：APK 内随附的 `proot`、`libtalloc.so`、`libandroid-shmem.so` 已具备 `0x4000` (16 KB) `PT_LOAD` 段对齐；但上游 Maven 预编译件 `com.github.termux.termux-app:terminal-emulator:v0.118.1` 中的 `libtermux.so` 仍为 `0x1000` (4 KB) 段对齐。AgyDroid 在挂载内嵌终端视图与创建 PTY 会话前会主动检测内核页大小与 `libtermux.so` 段对齐，在 16 KB 页内核设备上主动禁用内嵌终端页并保留原生 ACP 对话能力（防崩降级，尚未将 `libtermux.so` 重编译为原生 16 KB 对齐）。

---

## 2. 运行时底座与原生组件（随 Release 归档完整对应源码与补丁）

根据 GPL-2.0 / GPL-3.0 / LGPL 许可证要求，每次通过 GitHub Releases 分发包含预编译运行时底座（`bootstrap-aarch64.zip`、`libproot.so`、`libtalloc.so`、`libandroid-shmem.so`、`libtermux.so`）的 APK 时，`scripts/archive-gpl-sources.sh` 与 `scripts/verify-and-archive-bootstrap-sources.py` 会以实际 `bootstrap-aarch64.zip` 内 `var/lib/dpkg/status` 的全部已安装软件包清单为输入，逐包核对版本、配方补丁与上游原始源码包（例如 GNU `bash 5.3.20` 对应 `bash-5.3.tar.gz` 及 `bash53-001..020` 共 20 个官方补丁、GNU `readline 8.3.6` 对应 `readline-8.3.tar.gz` 及 `readline83-001..006`、`coreutils 9.12`、`apt 2.8.4`、`dpkg 1.22.6` 等），在全部通过 `SHA-256` 校验后一并打包进 `agydroid-corresponding-gpl-sources.tar.gz`（其中 `libc++` 为 Android NDK r30 预编译的宽松 `NCSA` 许可组件，已在 `BOOTSTRAP_PACKAGES_INVENTORY.md` 单独注明），并承诺自发布之日起至少三年内提供同等源码获取途径。

| 组件名称 | 用途 | 许可证 | 上游项目地址 | 锁定配置位置 |
| :--- | :--- | :--- | :--- | :--- |
| **Termux Bootstrap (`aarch64`)** | 提供 `bash`、`coreutils`、`apt`、`dpkg` 等 83 个基础用户态软件包 | GPL-3.0 / GPL-2.0 / LGPL / BSD / MIT / NCSA 组合 | https://github.com/termux/termux-packages 及各上游源码站 | `config/upstream-assets.lock.env` 与 `config/bootstrap-packages-sources.lock.tsv` |
| **PRoot (`libproot.so`)** | 用户态路径虚拟化映射（无 `-0` 普通 UID 模式） | GPL-2.0-or-later | https://github.com/termux/proot | `config/upstream-assets.lock.env` |
| **talloc (`libtalloc.so`)** | `proot` 依赖的层级内存池库（独立置于 `files/loader-lib`） | LGPL-3.0-or-later | https://talloc.samba.org/ | `config/upstream-assets.lock.env` |
| **libandroid-shmem (`libandroid-shmem.so`)** | `proot` 依赖的 Android System V 共享内存兼容库（独立置于 `files/loader-lib`） | BSD-2-Clause | https://github.com/termux/libandroid-shmem | `config/upstream-assets.lock.env` |
| **Termux Terminal View & Emulator** | 内置终端模拟器视图与 PTY JNI 支持 (`libtermux.so`，4 KB 对齐) | Apache-2.0 / GPL-3.0 | https://github.com/termux/termux-app | `config/upstream-assets.lock.env` 与 `gradle/libs.versions.toml` |
| **Mozilla CA Bundle (`cacert.pem`)** | CLI 进程 TLS 根证书链 (`SSL_CERT_FILE`) | MPL-2.0 | https://curl.se/docs/caextract.html | `config/upstream-assets.lock.env` |

---

## 3. Kotlin / Android 库依赖声明

| 组件名称 | Maven 坐标组 | 许可证 |
| :--- | :--- | :--- |
| AndroidX Core / Lifecycle / Activity / Navigation / Browser / Security | `androidx.*` | Apache-2.0 |
| Jetpack Compose UI & Material 3 | `androidx.compose.*` | Apache-2.0 |
| Kotlin Stdlib / Coroutines / Serialization | `org.jetbrains.kotlinx:*` | Apache-2.0 |
| Ktor Client & CIO Embedded Server | `io.ktor:*` | Apache-2.0 |
| OkHttp | `com.squareup.okhttp3:okhttp` | Apache-2.0 |
| Shizuku API & Provider | `dev.rikka.shizuku:*` | Apache-2.0 |
