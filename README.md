# Shizuku-Next Geely L6 车机版

**让吉利银河 L6（G733 / 高通 8155 / FlymeAuto）车机上的 Shizuku 实现「首次授权后，开机自启 + 保活 + 对外授权」，全程不修改车机系统分区。**

基于 [Shizuku-Next](https://github.com/rushiranpise/Shizuku-Next) 改造的车机专用分支。已在银河 L6 实车验证：重启后 Shizuku server 自动以 root 运行，被杀后看门狗自动复活，可正常向第三方应用授予 ADB shell 权限。

> ⚠️ 本项目为个人研究与学习用途的改装版本，非官方出品。刷机/改装有风险，使用后果自负。详见文末免责声明。

---

## 适用车型

| 车型 | 平台 | 状态 |
|---|---|---|
| 吉利银河 L6（G733） | 高通 8155 / FlymeAuto（银河 OS） | ✅ 实车验证通过 |
| 吉利银河 L7（同 8155 竖屏方案） | 高通 8155 / FlymeAuto | ⚠️ 理论兼容，未实车验证 |

**关键前提**：车机系统预置了 root 身份的 telnet 调试服务（`busybox-telnetd`，监听 IPv6 回环 `::1:23`，开机自启）。银河 L6 实测存在该服务。其它车型请先按[技术文档](docs/GEELY-L6-L7-技术详解.md)中的「侦察」一节确认。

## 核心特性

- **开机自启**：车机开机 → 系统广播 → 应用自动经 telnet 取得 root → 拉起 Shizuku server。无需电脑、无需 Wi-Fi、无需每次手动激活。
- **保活**：server 被杀后，看门狗（watchdog）自动经同一通道复活。
- **对外授权**：server 以 root（uid 0）运行，保留 Shizuku 原有的向第三方应用授权 ADB shell 的能力。
- **零系统侵入**：不 remount、不 disable-verity、不修改 `/system`、`/vendor` 任何文件与系统设置。只安装一个普通应用。

## 工作原理（一句话）

银河 L6 出厂预置了一个 **root 身份、无密码的 telnet 调试服务**（`/system/etc/init/busybox-telnetd.rc` 定义，`busybox telnetd -F -l /system/bin/sh`，user root，class core）。本分支在 Shizuku 应用进程内连接本机回环 `::1:23`，取得 root shell 后以 `setsid nohup` 拉起 `libshizuku.so`（Shizuku server），使其脱离会话、以 root 常驻。

本项目的实现为独立编写的 Kotlin telnet 客户端（含 IAC 协商状态机、命令标记定界、分包保护与重试）。

完整机制、踩坑记录与验证日志见 **[docs/GEELY-L6-L7-技术详解.md](docs/GEELY-L6-L7-技术详解.md)**。

## 快速开始

### 1. 获取 APK

从本仓库 Releases 下载，或自行[构建](#自行构建)。

### 2. 首次安装（需要一次外部 ADB）

车机需先开启 USB ADB（银河 L6 可拨号 `#*30617` 进工程模式开启），用电脑或甲壳虫 ADB 助手等工具连接后安装：

```bash
adb install -r shizuku-geely-L6.apk
```

> 若车机上已装有**官方签名**的 Shizuku，需先卸载（签名不同无法覆盖安装）：`adb uninstall moe.shizuku.privileged.api`。

### 3. 首次授权

安装后打开应用，或直接广播触发启动：

```bash
adb shell am broadcast -a moe.shizuku.privileged.api.START
```

应用会自动经 telnet 取得 root 并拉起 server。日志中出现：

```
CarTelnetRoot: telnet root confirmed (uid=0)
CarTelnetRoot: server started via telnet, pid=xxxx
ShizukuManager: Car telnet root start result=true
```

即成功。**此后重启车机不再需要任何外部操作**——开机广播会自动完成上述流程。

### 4. 验证

```bash
adb shell pidof shizuku_server        # 有 pid 即 server 在运行
adb shell ps -ef | grep shizuku_server # 用户应为 root，ppid 为 1
```

## 自行构建

需要 JDK 21 与 Android SDK（compileSdk 36）。**工程与工具链路径不要含中文**（JVM 会把中文路径解码成 `????` 导致构建失败）。

```bash
export JAVA_HOME=/path/to/jdk21
export ANDROID_HOME=/path/to/android-sdk
./gradlew :manager:assembleDebug
# 产物：manager/build/outputs/apk/debug/shizuku-v<版本>-debug.apk
```

debug 包使用调试签名。如需正式发布请自行配置签名（`manager/signing.properties`，勿提交）。

## 上游与参考

本项目站在以下开源项目的肩膀上，特此致谢并注明渊源：

### 代码上游（继承链）

1. **[RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku)** —— Shizuku 原版，Rikka 出品。让普通应用通过 ADB/root 权限调用系统 API 的开创性实现。
2. **[thedjchi/Shizuku](https://github.com/thedjchi/Shizuku)** —— Shizuku 的社区维护 fork。
3. **[rushiranpise/Shizuku-Next](https://github.com/rushiranpise/Shizuku-Next)** —— 在 thedjchi fork 基础上继续开发的 Shizuku-Next，**本项目的直接代码上游**。本仓库保留了其全部上游历史与 README（见 [README-upstream.md](README-upstream.md)）。

### 思路来源

- **思路来源**：[《打开你的ADB开关，竖屏版Flyme车机通用方法》](https://www.yuque.com/caicaicaicaihu/lynkco/rsngnbil0iw64qoq)（作者 凉雨，语雀「Lynk&Co 车机技术交流」）—— 车机安卓系统默认开启无密码 telnet，系统防火墙只阻挡 IPv4 访问、IPv6 不受限，因此可通过 IPv6 访问 telnet 获得 uid=0 的 root shell（telnet 以 uid=0 运行）。本项目基于该公开思路实现 Shizuku server 的自启动。
- **[Shizuku 官方文档](https://shizuku.rikka.app/zh-hans/guide/setup/)** —— 启动方式与授权机制说明。

### 许可证

本项目沿用上游 **Apache License 2.0**（见 [LICENSE](LICENSE)）。修改部分同样以 Apache-2.0 发布。上游版权声明保留不变。

## 免责声明

- 本项目仅供**个人学习、研究与自用**，不得用于商业用途。
- 利用车机预置调试服务取得 root 属于对设备的改装行为，**可能影响保修、OTA 升级或系统稳定性**，一切后果由使用者自行承担。
- 本项目不鼓励、不支持任何违反法律法规或车辆安全规范的行为。驾驶过程中请勿操作车机调试功能。
- 本项目与吉利汽车、亿咖通、RikkaApps、Shizuku-Next 均无隶属或授权关系。

## 本分支改动概览

相对上游 Shizuku-Next 的主要新增（均在 `manager/src/main/java/moe/shizuku/manager/`）：

| 文件 | 作用 |
|---|---|
| `start/CarTelnetRoot.kt` | 核心：app 内 telnet 客户端（IAC 状态机 + 标记定界 + 重试），经 `::1:23` 取 root 起 server |
| `start/CarRootStart.kt` | ROOT 启动入口：优先 telnet，su 兜底 |
| `receiver/CarKeepAliveReceiver.kt` | 车机保活/安装广播接收器 |
| `start/CarAdbPrep.kt` | ADB 准备（listen_addrs 等，历史方案保留） |
| `start/CarBootstrap.kt` | 首次授权后的自我加固（历史方案保留） |
| `start/CarSystemSetup.kt` | 系统白名单安装器（历史方案，L6 因 dm-verity 不适用，保留供其它平台参考） |
| `receiver/ShizukuReceiverStarter.kt` | 启动入口加 telnet 快速路径（独立线程，不阻塞主线程） |
| `receiver/BootCompleteReceiver.kt` 等 | 车机开机/唤醒广播适配 |

---

# English Version

## Shizuku-Next Geely L6 Car Edition

**Shizuku for the Geely Galaxy L6 (G733 / Qualcomm 8155 / FlymeAuto) head unit: auto-start on boot + keep-alive + granting permissions to other apps, after a one-time activation — without modifying any system partition.**

A car-specific fork of [Shizuku-Next](https://github.com/rushiranpise/Shizuku-Next), verified on a real Galaxy L6: after reboot the Shizuku server starts automatically as root; if killed, the watchdog revives it; third-party apps can be granted ADB-shell access as usual.

> ⚠️ Unofficial modification for personal research and learning. Modifying your head unit carries risks; use at your own responsibility. See the disclaimer below.

### Supported vehicles

| Model | Platform | Status |
|---|---|---|
| Geely Galaxy L6 (G733) | Qualcomm 8155 / FlymeAuto | ✅ Verified on real car |
| Geely Galaxy L7 (same 8155 vertical scheme) | Qualcomm 8155 / FlymeAuto | ⚠️ Theoretically compatible, unverified |

**Prerequisite**: the head unit ships with a root telnet debug service (`busybox-telnetd`, listening on IPv6 loopback `::1:23`, started at boot). Confirmed present on the Galaxy L6. For other models, follow the reconnaissance steps in the [technical notes](docs/GEELY-L6-L7-技术详解.md) first.

### Key features

- **Auto-start on boot**: boot broadcast → app obtains root via telnet → Shizuku server starts. No PC, no Wi-Fi, no manual re-activation after every reboot.
- **Keep-alive**: the watchdog revives the server through the same channel if it dies.
- **Granting permissions**: the server runs as root (uid 0) and keeps Shizuku's ability to grant ADB-shell access to third-party apps.
- **Zero system intrusion**: no remount, no disable-verity, no changes to `/system`, `/vendor`, or system settings. Just a normal app install.

### How it works (in one sentence)

The Galaxy L6 ships with a **passwordless, root-privileged telnet debug service** (defined in `/system/etc/init/busybox-telnetd.rc`: `busybox telnetd -F -l /system/bin/sh`, user root, class core). This fork connects to loopback `::1:23` from within the Shizuku app process, obtains a root shell, and launches `libshizuku.so` (the Shizuku server) with `setsid nohup` so it detaches from the session and persists as root.

Our implementation is an independently written Kotlin telnet client (IAC negotiation state machine, command-marker framing, split-packet protection, retries). Full mechanism, pitfalls and verification logs: **[docs/GEELY-L6-L7-技术详解.md](docs/GEELY-L6-L7-技术详解.md)** (Chinese).

### Quick start

1. **Get the APK** from Releases, or [build it yourself](#building).
2. **First install (one-time external ADB required)**: enable USB ADB on the head unit (Galaxy L6: dial `#*30617` for engineering mode), connect with a PC or an ADB assistant app, then:
   ```bash
   adb install -r shizuku-geely-L6.apk
   ```
   If an **officially signed** Shizuku is already installed, uninstall it first (different signature): `adb uninstall moe.shizuku.privileged.api`.
3. **First activation**: open the app, or trigger a start by broadcast:
   ```bash
   adb shell am broadcast -a moe.shizuku.privileged.api.START
   ```
   Success looks like this in the log:
   ```
   CarTelnetRoot: telnet root confirmed (uid=0)
   CarTelnetRoot: server started via telnet, pid=xxxx
   ShizukuManager: Car telnet root start result=true
   ```
   **After this, rebooting the car needs no external action at all** — the boot broadcast completes the flow automatically.
4. **Verify**:
   ```bash
   adb shell pidof shizuku_server          # a pid means the server runs
   adb shell ps -ef | grep shizuku_server  # user should be root, ppid 1
   ```

### Building

Requires JDK 21 and Android SDK (compileSdk 36). **Keep project and toolchain paths ASCII-only** (non-ASCII paths break the JVM path decoding).

```bash
export JAVA_HOME=/path/to/jdk21
export ANDROID_HOME=/path/to/android-sdk
./gradlew :manager:assembleDebug
# output: manager/build/outputs/apk/debug/shizuku-v<version>-debug.apk
```

Debug builds use the debug signature. Configure your own signing for release (`manager/signing.properties`, never committed).

### Upstream & references

**Code lineage (inheritance chain):**

1. **[RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku)** — the original Shizuku by Rikka.
2. **[thedjchi/Shizuku](https://github.com/thedjchi/Shizuku)** — community-maintained fork.
3. **[rushiranpise/Shizuku-Next](https://github.com/rushiranpise/Shizuku-Next)** — continues thedjchi's fork; **the direct code upstream of this project**. All upstream history and the original README are preserved ([README-upstream.md](README-upstream.md)).

**Idea source:**

- **Idea source**: [Open your ADB switch — generic method for portrait Flyme head units](https://www.yuque.com/caicaicaicaihu/lynkco/rsngnbil0iw64qoq) (by 凉雨, Yuque space "Lynk&Co 车机技术交流") — the head unit's Android system runs a password-less telnet service; the system firewall blocks IPv4 access but not IPv6, so the telnet shell (running as uid=0) can be reached over IPv6 to obtain root. This project builds on that public idea to auto-start the Shizuku server.
- **[Shizuku official guide](https://shizuku.rikka.app/guide/setup/)** — start methods and permission model.

**License:** Apache License 2.0, inherited from upstream (see [LICENSE](LICENSE)). Modifications are released under the same license; upstream copyright notices are preserved.

### Disclaimer

- For **personal learning, research and private use only**; no commercial use.
- Obtaining root through a factory debug service is a device modification that **may affect warranty, OTA updates or system stability**. All consequences are borne by the user.
- Nothing here encourages illegal activity or unsafe driving behavior. Do not operate debug functions while driving.
- This project is not affiliated with or endorsed by Geely, ECARX, RikkaApps or Shizuku-Next.