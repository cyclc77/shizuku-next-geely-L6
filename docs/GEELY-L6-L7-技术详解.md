# 银河 L6/L7 车机 Shizuku 自启技术详解

本文记录「让 Shizuku 在吉利银河 L6（G733 / 8155 / FlymeAuto）上开机自启 + 保活」的完整探索过程：可行的路、走不通的路、以及最终实现的细节。供同平台车友与开发者参考。

## 1. 问题背景

Shizuku 官方启动方式在车机上的困境：

- **无线调试启动**：Android 11+ 的无线调试端口是随机 TLS 端口，且**每次重启都要重新配对启动**。银河 OS 的定制 adbd 甚至不开 TCP 监听（实测设 `service.adb.tcp.port=5555` + 重启 adbd 后 5555 仍不监听）。
- **ROOT 启动（su）**：L6 上 `/system/xbin/su` 存在（`-rwsr-x--- root shell`），但 **app 进程受 `no_new_privs` + SELinux 限制无法执行 su**（EACCES）。把 su 复制到可写目录加 setuid 位也没用（`setgid failed: Operation not permitted`）。
- **电脑 adb 启动**：每次重启都要接电脑，不实用。

目标：**首次授权后，重启全自动，不依赖电脑/Wi-Fi。**

## 2. 走不通的路（踩坑记录）

### 2.1 修改系统白名单 / init 钩子 —— 被 dm-verity 锁死

车机保活自启的「正规」思路是把应用写进系统启动白名单。实测：

- 常见的两个白名单配置文件 `/system/etc/geely_lifectl_start_list.xml`、`/system/etc/ecarx_str_policies.xml` 在 L6 上**不存在**（那是龙鹰/E02 平台的文件）。
- L6 真正的开机持久白名单是 `/system/etc/whiteListPersistentFilter.cfg`（格式 `order#packageName&action`）。
- **但是**：L6 是 system-as-root + dm-verity（`ro.boot.veritymode=enforcing`、`verifiedbootstate=green`），`/dev/block/dm-0 / ext4 ro`。`mount -o remount,rw /` 报 I/O error，`/system/bin/remount` 报 "No partitions to remount"。**运行时无法写 /system**。
- 要写系统文件必须先 `disable-verity` + 重启——高风险（影响 AVB 开机状态与 OTA），本项目**不采用**。

### 2.2 app 进程 su —— no_new_privs 限制

见上文。app 域（`untrusted_app`）无法通过任何 setuid 二进制提权。

### 2.3 外部小主机 adb 拉起 —— 可行但依赖额外设备

用一台常开的 Linux 小主机插车机 USB，开机后 `adb shell libshizuku.so` 拉起。可行，但依赖额外硬件，作为备选。

## 3. 可行的路：预置 root telnet 通道

### 3.1 侦察（只读）

```bash
# telnet 服务是否在跑
adb shell getprop init.svc.busybox-telnetd        # → running

# 服务定义（root 身份、开机自启）
adb shell cat /system/etc/init/busybox-telnetd.rc
# service busybox-telnetd /system/bin/busybox telnetd -F -l /system/bin/sh
#     class core
#     user root
#     group root

# 监听确认（注意是 IPv6）
adb shell su 0 cat /proc/net/tcp6 | grep ':0017'   # :::23 LISTEN uid=0
```

### 3.2 关键细节

- **只有 IPv6 `::1:23` 通，IPv4 `127.0.0.1:23` 不通**。只查 IPv4 会误判「没有 telnet」。
- 无密码，连上即 root shell，SELinux 上下文 `u:r:busybox:s0`。
- **app 进程（真实 `untrusted_app` 域）被 SELinux 允许连接该 telnet**。用 `run-as` 与真实应用双重验证均 `uid=0`。

```bash
adb shell "(echo id; sleep 1; echo exit) | busybox telnet ::1 23"
# :/ # id
# uid=0(root) gid=0(root) groups=0(root) context=u:r:busybox:s0
```

本通道为独立侦察与实现所得。

### 3.3 起 server

在 telnet root shell 里：

```sh
setsid nohup '<nativeLibraryDir>/libshizuku.so' --apk='<sourceDir>' \
    >/data/local/tmp/shz_telnet.log 2>&1 < /dev/null &
```

`setsid + nohup` 使 server 脱离 telnet 会话，ppid 变为 1，以 root 常驻。

## 4. 实现要点（CarTelnetRoot.kt）

在 Shizuku 应用进程内用 Kotlin `Socket` 实现 telnet 客户端：

1. **IAC 协商状态机**：逐字节处理 telnet 协商（`DO/DONT` 回 `WONT`、`WILL/WONT` 回 `DONT`、跳过 `SB...SE` 子协商、`IAC IAC` 转义），状态保存在实例里，**跨 TCP 包安全**。
2. **命令输出定界（标记法）**：短命令（`id`、`pidof`）发 `cmd; printf '\n__MARK_n__\n'`，读到唯一标记即知命令结束，过滤回显与标记行得到纯输出。读到标记后再短读一次，收齐分包输出。
3. **长命令单独发**：启动 server 的长复合命令**不带标记**直接发（`sendRaw`）——busybox telnetd 的行编辑/回显会破坏长复合命令的显示，但实际执行不受影响；发完 `drainQuiet` 排空回显即可。
4. **重试**：telnetd 单连接，前一会话刚关闭时新连接可能读到空，故整体带 3 次重试（间隔 600ms）。
5. **不要先 probe 再 tryStart**：两次连接会竞争导致读空。直接 `tryStart`（内部第一步即验证 root）。

### 接线

在 `ShizukuReceiverStarter.start()` 入口（清除手动停止标志后）起**独立线程**调 `CarTelnetRoot.tryStart()`——不阻塞主线程（广播 receiver 可能在主线程调 start），且无论用户选的启动方式是什么、无论是否 forced 都尝试。成功则 server 起来、状态机转 RUNNING；失败静默继续原有流程（不影响其它车型）。

开机链路：`BOOT_COMPLETED` / 车机唤醒广播 → `start()` → telnet 线程 → root server。保活链路：watchdog 检测 server 死亡 → `watchdog-restart` → 同一 telnet 路径复活。

## 5. 验证记录（银河 L6 实车）

### 开机自启（重启后）

```
+45.4s  Process started
+45.8s  Locked boot completed received
+63.8s  Boot completed received → Start requested by boot
+63.8s  Car telnet available; trying telnet root start (reason=boot)
+64.3s  CarTelnetRoot: telnet root confirmed (uid=0)
+67.3s  CarTelnetRoot: server started via telnet, pid=7889
+67.3s  Car telnet root start result=true
+73.2s  STOPPED -> RUNNING
```

`ps -ef`：`root 7889 1 ... shizuku_server`（root、ppid=1）。

### 保活（杀 server 后）

```
su 0 kill <pid>
ShizukuWatchdog: Server died: reporting it and starting it again
ShizukuManager: Start requested by watchdog-restart (forced=true)
CarTelnetRoot: server started via telnet, pid=8828
Car telnet root start result=true (reason=watchdog-restart)
```

### 本地协议测试

telnet 客户端核心逻辑（IAC 状态机、标记法、pidof 提取）有等价 Python 测试 + mock busybox telnetd，14 项断言全过（见开发记录）。

## 6. 其它平台适配提示

- 本方案依赖「预置 root telnet」这一**厂商调试后门**，不同车型/系统版本未必有。先按 §3.1 侦察。
- 若你的车机可 remount（非 dm-verity 锁死），也可走系统白名单路线（`whiteListPersistentFilter.cfg` 或龙鹰平台的 lifectl XML），但需 root + remount + 备份，且 OTA 可能覆盖。
- 若两者皆无，退路是外部设备 adb 拉起（§2.3）。

## 7. 安全与合规

- 利用厂商预置调试服务属于设备改装，可能影响保修/OTA/稳定性，后果自负。
- 本项目仅研究学习自用，不商用。驾驶中勿操作调试功能。
- 详见 README 免责声明。