package moe.shizuku.manager.start

import android.content.Context
import moe.shizuku.manager.utils.Diag
import java.util.concurrent.TimeUnit

/**
 * 银河 L6 车机 ROOT 启动入口（v5）。
 *
 * 首选 [CarTelnetRoot]：L6 预置 root telnet 服务（::1:23，busybox 域），app 进程可连，
 * 实测 run-as 身份连上即 uid=0。该通道不碰系统分区。
 * su 0 仅作兜底（L6 上 app 受 no_new_privs 限制大概率 EACCES，其它车型可能可用）。
 */
object CarRootStart {
    private const val TAG = "CarRootStart"
    private val SU_PATHS = listOf("/system/xbin/su", "/system/bin/su", "su")

    /** 尝试后台拉起 shizuku_server。返回是否成功提交。
     *  v5：优先 telnet ::1:23（L6 预置 root 通道，app 可连，实测 uid0）；su 降为兜底。 */
    fun tryStart(context: Context): Boolean {
        // 1) telnet 通道（首选，已实证 app 身份可拿 root）
        if (CarTelnetRoot.tryStart(context)) {
            Diag.info(TAG, "server started via telnet ::1:23")
            return true
        }
        Diag.info(TAG, "telnet path unavailable, falling back to su")
        // 2) su 兜底（L6 上 app 大概率 EACCES，但其它车型可能可用）
        val lib = context.applicationInfo.nativeLibraryDir + "/libshizuku.so"
        val apk = context.applicationInfo.sourceDir
        val cmd = "nohup '$lib' --apk='$apk' >/dev/null 2>&1 &"
        for (su in SU_PATHS) {
            val ok = runCatching {
                val p = ProcessBuilder(su, "0", "sh", "-c", cmd)
                    .redirectErrorStream(true).start()
                p.outputStream.close()
                val out = p.inputStream.bufferedReader().use { it.readText() }
                if (!p.waitFor(8, TimeUnit.SECONDS)) { p.destroy(); return@runCatching false }
                if (out.isNotBlank()) Diag.info(TAG, "su[$su] out: ${out.trim()}")
                p.exitValue() == 0
            }.getOrElse {
                Diag.warn(TAG, "su[$su] failed: ${it.javaClass.simpleName} ${it.message}")
                false
            }
            if (ok) {
                Diag.info(TAG, "server launch submitted via $su")
                return true
            }
        }
        Diag.warn(TAG, "all su paths failed")
        return false
    }
}
