package moe.shizuku.manager.start

import android.content.Context
import moe.shizuku.manager.utils.Diag
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 银河 L6/L7（8155）车机 ROOT 启动 —— telnet 通道（v5）。
 *
 * 实测发现：L6 出厂预置一个 root 身份的 telnet 调试服务
 *   /system/etc/init/busybox-telnetd.rc:
 *     service busybox-telnetd /system/bin/busybox telnetd -F -l /system/bin/sh
 *         class core / user root
 * 监听 IPv6 回环 ::1:23（IPv4 127.0.0.1 不通），无密码，连上即 root shell
 * （SELinux 上下文 u:r:busybox:s0）。app 进程被允许连接（run-as 实测 uid=0）。
 *
 * 本类在 Shizuku app 自己的进程里连 ::1:23，拿到 root shell 后后台拉起 shizuku_server。
 *
 * ★ 安全边界：本类只在 app 进程内建立一条到本机回环 telnet 的 TCP 连接，
 *   通过它执行「启动 shizuku_server」命令。不修改车机任何系统文件、设置、属性，
 *   不 remount、不 disable-verity、不碰 /system /vendor。telnetd 是车机自带服务，
 *   我们只是连接它，不创建/修改它。
 */
object CarTelnetRoot {
    private const val TAG = "CarTelnetRoot"
    private const val HOST = "::1"
    private const val PORT = 23
    private const val CONNECT_TIMEOUT_MS = 4000
    private const val READ_TIMEOUT_MS = 3000

    // telnet 协议常量
    private const val IAC = 0xFF
    private const val DONT = 0xFE
    private const val DO = 0xFD
    private const val WONT = 0xFC
    private const val WILL = 0xFB
    private const val SB = 0xFA
    private const val SE = 0xF0

    /** 尝试经 telnet 拿 root 并后台拉起 shizuku_server。返回是否确认 server 起来。
     *  带重试：telnetd 单连接，前一会话刚关闭时新连接可能读到空，故 id 验证失败重试。 */
    fun tryStart(context: Context): Boolean {
        val lib = context.applicationInfo.nativeLibraryDir + "/libshizuku.so"
        val apk = context.applicationInfo.sourceDir
        for (attempt in 0 until 3) {
            val ok = runCatching {
                newSession().use { s ->
                    // 1) 确认 root（读空则本次失败，外层重试）
                    val idOut = s.exec("id")
                    if (!idOut.contains("uid=0")) {
                        Diag.warn(TAG, "telnet not root (attempt $attempt): ${idOut.takeLast(120)}")
                        return@use false
                    }
                    Diag.info(TAG, "telnet root confirmed (uid=0)")

                    // 2) 已在跑就不重复起
                    if (extractPid(s.exec("pidof shizuku_server")) != null) {
                        Diag.info(TAG, "server already running")
                        return@use true
                    }

                    // 3) 后台拉起 server（setsid+nohup 脱离会话）。
                    //    启动命令单独发、不带 printf 标记：长复合命令在 busybox 行编辑/回显下
                    //    会被破坏，故只发命令本身，发完 drain 掉回显即可（server 在后台起）。
                    s.sendRaw("setsid nohup '$lib' --apk='$apk' >/data/local/tmp/shz_telnet.log 2>&1 < /dev/null &")
                    Thread.sleep(1500)
                    s.drainQuiet()

                    // 4) 轮询 pidof 等 server 起来（最多 ~10s）
                    var pid: Int? = null
                    for (i in 0 until 10) {
                        Thread.sleep(1000)
                        pid = extractPid(s.exec("pidof shizuku_server"))
                        if (pid != null) break
                    }
                    if (pid != null) {
                        Diag.info(TAG, "server started via telnet, pid=$pid")
                        true
                    } else {
                        Diag.warn(TAG, "server did not appear after telnet launch; log tail:")
                        Diag.warn(TAG, s.exec("tail -n 5 /data/local/tmp/shz_telnet.log").takeLast(300))
                        false
                    }
                }
            }.getOrElse {
                Diag.warn(TAG, "telnet failed (attempt $attempt): ${it.javaClass.simpleName} ${it.message}")
                false
            }
            if (ok) return true
            Thread.sleep(600) // 给 telnetd 时间释放前一连接
        }
        return false
    }

    /** 仅探测 telnet root 是否可用（不起 server），用于状态展示。 */
    fun probe(): Boolean = runCatching {
        newSession().use { it.exec("id").contains("uid=0") }
    }.getOrDefault(false)

    /** 从 pidof 输出提取首个纯数字 pid（排除命令回显行）。 */
    private fun extractPid(out: String): Int? {
        for (line in out.lines()) {
            val t = line.trim()
            if (t.matches(Regex("\\d+(\\s+\\d+)*"))) {
                return t.split(Regex("\\s+")).first().toIntOrNull()
            }
        }
        return null
    }

    private fun newSession(): TelnetSession {
        val sock = Socket()
        sock.connect(InetSocketAddress(InetAddress.getByName(HOST), PORT), CONNECT_TIMEOUT_MS)
        sock.soTimeout = READ_TIMEOUT_MS
        return TelnetSession(sock)
    }

    /**
     * 一条 telnet 会话。用「唯一标记」界定每条命令的输出：
     * 发 `cmd; echo __MARK_n__`，读到标记即知命令结束，标记之前的去掉回显就是输出。
     * IAC 协商用逐字节状态机处理，跨 TCP 包也正确。
     */
    private class TelnetSession(val sock: Socket) : AutoCloseable {
        private val ins: InputStream = sock.getInputStream()
        private val outs: OutputStream = sock.getOutputStream()
        private var markSeq = 0
        private val decoder = IacDecoder(outs)

        init {
            // 读掉初始 banner / 协商 / 首个提示符（最多 2.5s）
            drain(2500)
        }

        fun exec(cmd: String): String {
            val mark = "__SHZ_MARK_${markSeq++}__"
            // 用 printf 避免 echo 对特殊字符的解释；标记单独一行
            send("$cmd; printf '\\n$mark\\n'\n")
            val raw = readUntilMark(mark, 6000)
            // 去掉命令回显行与标记行，保留中间输出
            return raw.lines()
                .filter { !it.contains(mark) && !it.contains("printf") && it.trim() != cmd.trim() }
                .joinToString("\n")
                .trim()
        }

        private fun send(s: String) {
            outs.write(s.toByteArray(Charsets.UTF_8)); outs.flush()
        }

        /** 只发命令本身（不带标记），用于不需要读输出的长命令如后台启动 server。 */
        fun sendRaw(cmd: String) {
            send("$cmd\n")
        }

        /** 短读排空回显（不依赖标记），用于 sendRaw 之后清理终端缓冲。 */
        fun drainQuiet() {
            val buf = ByteArray(2048)
            sock.soTimeout = 300
            try {
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    decoder.feed(buf, n)
                }
            } catch (_: Exception) {}
            sock.soTimeout = READ_TIMEOUT_MS
        }

        /** 读到出现 mark 为止；返回累计可打印文本。超时则返回已读部分。
         *  读到标记后再短读一次，确保标记前的命令输出在分包时也被收全。 */
        private fun readUntilMark(mark: String, timeoutMs: Long): String {
            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < deadline) {
                val n = try { ins.read(buf) } catch (_: Exception) { -1 }
                if (n <= 0) continue
                val clean = decoder.feed(buf, n)
                sb.append(clean)
                if (sb.contains(mark)) {
                    // 标记已到：再短读一次收齐可能分包的输出/提示符
                    sock.soTimeout = 200
                    try { val m = ins.read(buf); if (m > 0) sb.append(decoder.feed(buf, m)) } catch (_: Exception) {}
                    sock.soTimeout = READ_TIMEOUT_MS
                    break
                }
            }
            return sb.toString()
        }

        /** 排空初始输出直到提示符或超时（不依赖标记）。 */
        private fun drain(timeoutMs: Long) {
            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(2048)
            val sb = StringBuilder()
            while (System.currentTimeMillis() < deadline) {
                val n = try { ins.read(buf) } catch (_: Exception) { -1 }
                if (n <= 0) { if (sb.contains(":/ #")) break else continue }
                sb.append(decoder.feed(buf, n))
                if (sb.contains(":/ #")) {
                    // 提示符后再短读一次确保协商处理完
                    sock.soTimeout = 300
                    try { val m = ins.read(buf); if (m > 0) decoder.feed(buf, m) } catch (_: Exception) {}
                    sock.soTimeout = READ_TIMEOUT_MS
                    break
                }
            }
        }

        override fun close() {
            runCatching { send("exit\n") }
            runCatching { sock.close() }
        }
    }

    /**
     * telnet IAC 逐字节状态机：剥离协商序列，对 DO/DONT 回 WONT、WILL/WONT 回 DONT，
     * 跳过 SB...SE。返回可打印文本。跨包安全（状态保存在实例里）。
     */
    private class IacDecoder(val outs: OutputStream) {
        private var state = 0 // 0=普通 1=见IAC 2=见DO/DONT/WILL/WONT待opt 3=SB子协商 4=SB内见IAC
        private var pendingCmd = 0

        fun feed(buf: ByteArray, n: Int): String {
            val sb = StringBuilder()
            for (i in 0 until n) {
                val b = buf[i].toInt() and 0xFF
                when (state) {
                    0 -> when (b) {
                        IAC -> state = 1
                        else -> if (b >= 0x20 || b == 0x0A || b == 0x0D) sb.append(b.toChar())
                    }
                    1 -> when (b) {
                        IAC -> { sb.append(0xFF.toChar()); state = 0 } // 转义的 0xFF
                        DO, DONT, WILL, WONT -> { pendingCmd = b; state = 2 }
                        SB -> state = 3
                        else -> state = 0 // 其它两字节命令，忽略
                    }
                    2 -> {
                        val reply = if (pendingCmd == DO || pendingCmd == DONT) WONT else DONT
                        runCatching {
                            outs.write(byteArrayOf(IAC.toByte(), reply.toByte(), b.toByte())); outs.flush()
                        }
                        state = 0
                    }
                    3 -> if (b == IAC) state = 4
                    4 -> state = if (b == SE) 0 else 3
                }
            }
            return sb.toString()
        }
    }
}
