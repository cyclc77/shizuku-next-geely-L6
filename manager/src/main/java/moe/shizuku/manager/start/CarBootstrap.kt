package moe.shizuku.manager.start

import android.content.Context
import moe.shizuku.manager.utils.Diag
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

/**
 * 银河 L6 车机版 —— 首次授权后（Shizuku server 已经跑起来）的一次性「自我加固」。
 *
 * 只做一次（SharedPreferences 里记 done）。借助 Shizuku 自己的 server 权限（ADB shell = 2000
 * 或 root = 0）执行一批开机自启前置动作：
 *  - 给自己授予 WRITE_SECURE_SETTINGS（之后 app 能写 Settings.Global.ADB_ENABLED 做 toggle）
 *  - 加入电池优化白名单 + appops 前后台白名单（系统不容易杀）
 *  - 把 persist.adb.tcp.port / service.adb.tcp.port / service.adb.listen_addrs 设成 5555
 *  - 用 su 0 把 /system/xbin/su 复制到 /data/local/tmp/shizuku_su（CarAdbPrep 会优先试它）
 *  - 重启 adbd，让 5555 有机会监听
 *
 * 触发点：WatchdogService 的 RUNNING 状态回调 / 30 秒恢复循环 / 进程启动。
 */
object CarBootstrap {
    private const val TAG = "CarBootstrap"
    private const val PREFS = "car_bootstrap"
    private const val KEY_DONE = "done_v1"
    private const val PKG = "moe.shizuku.privileged.api"

    @Volatile
    private var running = false

    fun ensure(context: Context) {
        if (running) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.getBoolean(KEY_DONE, false)) return
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) return
        running = true
        thread(name = "CarBootstrap") {
            try {
                if (runBootstrap()) {
                    sp.edit().putBoolean(KEY_DONE, true).apply()
                    Diag.info(TAG, "bootstrap done")
                }
            } catch (t: Throwable) {
                Diag.warn(TAG, "bootstrap failed", t)
            } finally {
                running = false
            }
        }
    }

    private fun runBootstrap(): Boolean {
        val script = "pm grant $PKG android.permission.WRITE_SECURE_SETTINGS; " +
            "cmd deviceidle whitelist +$PKG; " +
            "cmd appops set $PKG RUN_IN_BACKGROUND allow; " +
            "cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow; " +
            "settings put global adb_enabled 1; " +
            "setprop persist.adb.tcp.port 5555; " +
            "setprop service.adb.tcp.port 5555; " +
            "setprop service.adb.listen_addrs tcp:localhost:5555; " +
            "cp /system/xbin/su /data/local/tmp/shizuku_su 2>/dev/null; " +
            "chmod 755 /data/local/tmp/shizuku_su 2>/dev/null; " +
            "setprop ctl.restart adbd"
        val out = execAsShizuku(arrayOf("su", "0", "sh", "-c", script))
        Diag.info(TAG, "bootstrap shell: ${out?.trim()?.take(2000)}")
        // 车机 su 是否能让 app 自己拿到 root：把副本 su 跑一次 id
        val test = execAsShizuku(
            arrayOf(
                "su", "0", "sh", "-c",
                "cp /system/xbin/su /data/local/tmp/shizuku_su; chmod 755 /data/local/tmp/shizuku_su; "
                    + "/data/local/tmp/shizuku_su 0 id 2>&1 | head -1"
            )
        )
        Diag.info(TAG, "shizuku_su test: ${test?.trim()}")
        return out != null
    }

    /** 反射 Shizuku.newProcess（API 里是 private static），以 server 的 uid 执行命令。 */
    private fun execAsShizuku(cmd: Array<String>): String? {
        return runCatching {
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            m.isAccessible = true
            val proc = m.invoke(null, cmd, null, null) as Process
            val sb = StringBuilder()
            val t = Thread {
                runCatching {
                    proc.inputStream.bufferedReader().use { sb.append(it.readText()) }
                }
            }
            t.start()
            t.join(15_000)
            if (proc.isAlive) proc.destroy()
            sb.toString()
        }.getOrElse {
            Diag.warn(TAG, "execAsShizuku failed: ${it.javaClass.simpleName}: ${it.message}")
            null
        }
    }
}
