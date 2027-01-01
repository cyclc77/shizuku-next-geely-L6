package moe.shizuku.manager.start

import android.os.SystemClock
import android.os.SystemProperties
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import moe.shizuku.manager.ShizukuApplication
import moe.shizuku.manager.adb.AdbStarter
import moe.shizuku.manager.utils.Diag

/**
 * 银河 L6 车机专用 —— 用本机 su 把 adbd 的 IPv4 loopback 监听打开。
 *
 * 完整的 ADB TCP 准备流程：
 *  1. 确保 Settings.Global.ADB_ENABLED（开发者选项 / USB 调试）为 1
 *  2. setprop service.adb.tcp.port / persist.adb.tcp.port；setprop service.adb.listen_addrs
 *  3. setprop ctl.restart adbd，失败回退 stop adbd; sleep 1; start adbd
 *  4. 等 8 秒验证 127.0.0.1:<port> 能连
 *  5. 还不通 → toggle ADB_ENABLED 0→1（最后手段），再等 12 秒
 *
 * 说明：
 *  - Android 11 的 adbd 对 `tcp:5555` 建的是 AF_INET6 :: 的 socket，而 Shizuku 的 classic port
 *    探测连的是 127.0.0.1（IPv4），所以用 `tcp:localhost:<port>`。
 *  - service.* 属性每次开机被 init 清空，所以每次 start 前都要重设。
 *  - su 走 ProcessBuilder（不走 libsu）：L6 的 su 是 `su 0 <cmd>` 风格，libsu 的 isRooted()
 *    一直 false（No root shell）。优先用 /data/local/tmp/shizuku_su（CarBootstrap 复制的副本）。
 */
object CarAdbPrep {
    private const val TAG = "CarAdbPrep"
    private const val LISTEN_ADDRS = "service.adb.listen_addrs"
    private const val TCP_PORT = "service.adb.tcp.port"
    private const val PERSIST_TCP_PORT = "persist.adb.tcp.port"
    private const val WAIT_AFTER_RESTART_MS = 8_000L
    private const val WAIT_AFTER_TOGGLE_MS = 12_000L
    private const val WAIT_STEP_MS = 300L
    private val SU_PATHS = listOf(
        "/data/local/tmp/shizuku_su", "/system/xbin/su", "/system/bin/su", "su"
    )

    fun listenAddrsFor(port: Int): String = "tcp:localhost:$port"

    /**
     * 保证 [port] 在 127.0.0.1 上有一条 IPv4 loopback 监听；已经在听就什么都不做。
     *
     * 返回 true 表示此刻 127.0.0.1:[port] 能连上（后续的 classic port 路径就能走到）。
     */
    suspend fun ensure(port: Int): Boolean = withContext(Dispatchers.IO) {
        if (port <= 0) return@withContext false
        if (AdbStarter.isPortListening(port)) {
            Diag.info(TAG, "127.0.0.1:$port already listening; nothing to do")
            return@withContext true
        }

        // 第 1 步：确保 adb_enabled = 1（需要 WRITE_SECURE_SETTINGS，没有就记日志跳过）
        ensureAdbEnabled()

        // 第 2–4 步：端口属性 + 重启 adbd
        val wanted = listenAddrsFor(port)
        val cmd = "setprop $TCP_PORT $port; setprop $PERSIST_TCP_PORT $port; " +
            "setprop $LISTEN_ADDRS $wanted; " +
            "getprop $LISTEN_ADDRS; getprop $TCP_PORT"
        val exit = runSu(cmd)
        Diag.info(
            TAG,
            "su setup -> exit=$exit listen_addrs='${SystemProperties.get(LISTEN_ADDRS, "")}' tcp_port=" +
                SystemProperties.get(TCP_PORT, "")
        )
        if (exit == 0) {
            val restart = runSu("setprop ctl.restart adbd")
            Diag.info(TAG, "ctl.restart adbd -> exit=$restart")
            if (restart != 0) {
                Diag.info(TAG, "restart failed, falling back to stop/start adbd")
                runSu("stop adbd; sleep 1; start adbd")
            }
            if (waitFor(port, WAIT_AFTER_RESTART_MS)) {
                Diag.info(TAG, "127.0.0.1:$port is listening after adbd restart")
                return@withContext true
            }
        }

        // 第 5 步：toggle ADB_ENABLED
        if (toggleAdbEnabled()) {
            if (waitFor(port, WAIT_AFTER_TOGGLE_MS)) {
                Diag.info(TAG, "127.0.0.1:$port is listening after adb_enabled toggle")
                return@withContext true
            }
        }
        Diag.warn(TAG, "127.0.0.1:$port still not listening (all fallbacks tried)")
        false
    }

    private fun contextOrNull(): android.content.Context? =
        runCatching { ShizukuApplication.appContext }.getOrNull()

    private fun ensureAdbEnabled() {
        val ctx = contextOrNull() ?: return
        val enabled = runCatching {
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, -1)
        }.getOrDefault(-1)
        Diag.info(TAG, "adb_enabled=$enabled")
        if (enabled != 1) {
            runCatching {
                Settings.Global.putInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 1)
                Diag.info(TAG, "adb_enabled set to 1")
            }.onFailure {
                Diag.warn(
                    TAG,
                    "cannot set adb_enabled (need WRITE_SECURE_SETTINGS): ${it.javaClass.simpleName}"
                )
            }
        }
    }

    private fun toggleAdbEnabled(): Boolean {
        val ctx = contextOrNull() ?: return false
        return runCatching {
            Settings.Global.putInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0)
            Thread.sleep(2_000)
            Settings.Global.putInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 1)
            Thread.sleep(2_000)
            Diag.info(TAG, "toggled adb_enabled 0 -> 1")
            true
        }.getOrElse {
            Diag.warn(
                TAG,
                "cannot toggle adb_enabled (need WRITE_SECURE_SETTINGS): ${it.javaClass.simpleName}"
            )
            false
        }
    }

    private suspend fun waitFor(port: Int, totalMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + totalMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (AdbStarter.isPortListening(port)) return true
            delay(WAIT_STEP_MS)
        }
        return AdbStarter.isPortListening(port)
    }

    /** 以 L6 的 su 语法 (`su 0 <cmd>`) 执行，返回退出码；全失败返回 null。 */
    private fun runSu(command: String): Int? {
        for (path in SU_PATHS) {
            try {
                val p = ProcessBuilder(path, "0", "sh", "-c", command)
                    .redirectErrorStream(true)
                    .start()
                p.outputStream.close()
                val out = p.inputStream.bufferedReader().use { it.readText() }
                if (!p.waitFor(5, TimeUnit.SECONDS)) {
                    p.destroy()
                    Diag.warn(TAG, "su[$path] timed out")
                    continue
                }
                if (out.isNotBlank()) Diag.info(TAG, "su[$path] out: ${out.trim()}")
                if (p.exitValue() == 0) return 0
                Diag.warn(TAG, "su[$path] exit=${p.exitValue()}")
            } catch (e: Exception) {
                Diag.warn(TAG, "su[$path] failed: ${e.javaClass.simpleName} ${e.message}")
            }
        }
        return null
    }
}
