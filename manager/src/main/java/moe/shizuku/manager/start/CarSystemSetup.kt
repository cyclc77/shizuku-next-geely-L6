package moe.shizuku.manager.start

import android.content.Context
import moe.shizuku.manager.ShizukuApplication
import moe.shizuku.manager.utils.Diag
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

/**
 * 银河 L6/L7 车机「系统级保活」安装器（v4）。
 *
 * 把 Shizuku 写进车机系统的保活配置：
 *  1. /system/etc/geely_lifectl_start_list.xml —— 吉利 lifectl 开机启动列表，
 *     开机时系统按列表发 ACTION_KEEP_ALIVE 广播拉起本应用；
 *  2. /system/etc/ecarx_str_policies.xml —— 亿咖通 STR 保活白名单，深睡/内存清理不杀；
 *  3. /system/etc/init/shizuku_car.rc + /system/etc/shizuku_car/ —— init 开机钩子，
 *     以 root 直接拉起 shizuku_server（不依赖 app 进程能否 su），并带 root 守护进程保活。
 *
 * 所有写入都先备份到 /data/local/shizuku_car/backup，可一键恢复。
 * 执行通道：优先用已运行的 Shizuku server（root）反射 newProcess；否则尝试 su 0。
 * 需要用户明确同意（会 remount /system）。
 */
object CarSystemSetup {
    private const val TAG = "CarSystemSetup"
    const val PKG = "moe.shizuku.privileged.api"
    const val ACTION_KEEP_ALIVE = "$PKG.ACTION_KEEP_ALIVE"
    const val ACTION_CAR_SETUP = "$PKG.ACTION_CAR_SETUP"

    private const val LIFECTL = "/system/etc/geely_lifectl_start_list.xml"
    private const val STRPOL = "/system/etc/ecarx_str_policies.xml"
    // 银河 L6/L7（8155）真正的开机持久白名单：order#packageName&action
    private const val PERSIST_CFG = "/system/etc/whiteListPersistentFilter.cfg"
    private const val INITRC = "/system/etc/init/shizuku_car.rc"
    private const val CARDIR = "/system/etc/shizuku_car"
    private const val BACKUP = "/data/local/shizuku_car/backup"
    private const val STATE = "/data/local/shizuku_car"

    @Volatile private var running = false

    fun isRunning(): Boolean = running

    /** 安装/恢复入口。mode: "apply" | "restore" | "status"。返回日志文本。 */
    fun run(context: Context, mode: String): String {
        if (running) return "already running"
        running = true
        val sb = StringBuilder()
        try {
            val lib = context.applicationInfo.nativeLibraryDir + "/libshizuku.so"
            val apk = context.applicationInfo.sourceDir
            when (mode) {
                "apply" -> apply(sb, lib, apk)
                "restore" -> restore(sb)
                "status" -> status(sb)
                else -> sb.appendLine("unknown mode: $mode")
            }
        } catch (t: Throwable) {
            sb.appendLine("ERROR: ${t.javaClass.simpleName}: ${t.message}")
            Diag.warn(TAG, "run($mode) failed", t)
        } finally {
            running = false
        }
        val out = sb.toString()
        Diag.info(TAG, "run($mode):\n$out")
        return out
    }

    private fun apply(sb: StringBuilder, lib: String, apk: String) {
        sb.appendLine("== 银河车机保活安装 ==")
        // 0) 必须 root
        val uid = exec("id -u")?.trim()
        if (uid != "0") { sb.appendLine("需要 root（当前 uid=$uid）。请先用 adb 启动一次 Shizuku。"); return }

        // 1) remount
        sb.appendLine(exec("setenforce 0 2>/dev/null; getenforce") ?: "getenforce failed")
        exec("/system/bin/remount 2>/dev/null; mount -o remount,rw / 2>/dev/null; mount -o remount,rw /system 2>/dev/null")
        val wt = exec("touch /system/.shizuku_wt_$$ 2>/dev/null && rm -f /system/.shizuku_wt_$$ && echo WRITABLE")
        if (wt?.contains("WRITABLE") != true) { sb.appendLine("system 分区不可写，中止。"); return }
        sb.appendLine("system 可写")

        // 2) 备份
        exec("mkdir -p $BACKUP $STATE")
        exec("[ -f $PERSIST_CFG ] && cp -a $PERSIST_CFG $BACKUP/whiteListPersistentFilter.cfg.bak")
        exec("[ -f $LIFECTL ] && cp -a $LIFECTL $BACKUP/lifectl.xml.bak")
        exec("[ -f $STRPOL ] && cp -a $STRPOL $BACKUP/strpolicies.xml.bak")
        sb.appendLine("已备份到 $BACKUP")

        // 3) 银河 L6/L7（8155）开机持久白名单：order#packageName&action
        val cfg = exec("cat $PERSIST_CFG 2>/dev/null") ?: ""
        val cfgLine = "second#$PKG&$ACTION_KEEP_ALIVE"
        if (cfg.contains(PKG)) {
            sb.appendLine("持久白名单已含本应用，跳过")
        } else if (cfg.isNotEmpty()) {
            val patched = if (cfg.endsWith("\n")) cfg + cfgLine + "\n" else cfg + "\n" + cfgLine + "\n"
            writeRootFile(PERSIST_CFG, patched)
            exec("chmod 644 $PERSIST_CFG")
            sb.appendLine("持久白名单写入: " + (exec("grep -c '$PKG' $PERSIST_CFG") ?: "?"))
        } else {
            sb.appendLine("持久白名单文件不存在，跳过（$PERSIST_CFG）")
        }

        // 3b) lifectl 启动列表（龙鹰/E02 平台才有）
        val lf = exec("cat $LIFECTL 2>/dev/null") ?: ""
        if (lf.contains(ACTION_KEEP_ALIVE)) {
            sb.appendLine("lifectl 已含本应用，跳过")
        } else if (lf.contains("<services>")) {
            val entry = if (lf.contains("<option ")) {
                "        <option name=\"action\" value=\"$ACTION_KEEP_ALIVE\"/>\n" +
                "        <option name=\"order\" value=\"second\"/>\n" +
                "        <option name=\"other\" value=\"other\"/>"
            } else {
                "        <action>$ACTION_KEEP_ALIVE</action>\n" +
                "        <stage>2</stage>\n        <user>10</user>\n        <sticky>true</sticky>"
            }
            val patched = lf.replace("</services>", entry + "\n    </services>")
            writeRootFile(LIFECTL, patched)
            sb.appendLine("lifectl 写入: " + (exec("grep -c '$ACTION_KEEP_ALIVE' $LIFECTL") ?: "?"))
        } else {
            sb.appendLine("lifectl 文件不存在或格式异常，跳过（$LIFECTL）")
        }

        // 4) STR 保活白名单
        val sp = exec("cat $STRPOL 2>/dev/null") ?: ""
        if (sp.contains("package=\"$PKG\"")) {
            sb.appendLine("STR 白名单已含本应用，跳过")
        } else if (sp.contains("</whitelist>")) {
            val patched = sp.replace("</whitelist>", "    <item package=\"$PKG\" />\n    </whitelist>")
            writeRootFile(STRPOL, patched)
            sb.appendLine("STR 白名单写入: " + (exec("grep -c 'package=\"$PKG\"' $STRPOL") ?: "?"))
        } else {
            sb.appendLine("STR 白名单文件不存在或格式异常，跳过（$STRPOL）")
        }

        // 5) init 开机钩子 + root 守护
        exec("mkdir -p $CARDIR")
        val bootSh = bootScript(lib, apk)
        val guardSh = guardScript(lib, apk)
        writeRootFile("$CARDIR/car_boot.sh", bootSh)
        writeRootFile("$CARDIR/car_guard.sh", guardSh)
        exec("chmod 755 $CARDIR/car_boot.sh $CARDIR/car_guard.sh")
        val rc = initRc()
        writeRootFile(INITRC, rc)
        exec("chmod 644 $INITRC")
        sb.appendLine("init 钩子已装: $INITRC")

        // 6) 立即启动守护（本次开机就生效，不用等重启）
        exec("nohup sh $CARDIR/car_guard.sh >/dev/null 2>&1 &")
        sb.appendLine("root 守护已启动")

        exec("sync")
        sb.appendLine("== 安装完成，重启车机后开机自启生效 ==")
    }

    private fun restore(sb: StringBuilder) {
        sb.appendLine("== 恢复车机系统文件 ==")
        val uid = exec("id -u")?.trim()
        if (uid != "0") { sb.appendLine("需要 root"); return }
        exec("setenforce 0 2>/dev/null; /system/bin/remount 2>/dev/null; mount -o remount,rw /system 2>/dev/null")
        exec("[ -f $BACKUP/whiteListPersistentFilter.cfg.bak ] && cp -a $BACKUP/whiteListPersistentFilter.cfg.bak $PERSIST_CFG && chmod 644 $PERSIST_CFG")
        exec("[ -f $BACKUP/lifectl.xml.bak ] && cp -a $BACKUP/lifectl.xml.bak $LIFECTL && chmod 644 $LIFECTL")
        exec("[ -f $BACKUP/strpolicies.xml.bak ] && cp -a $BACKUP/strpolicies.xml.bak $STRPOL && chmod 644 $STRPOL")
        exec("rm -f $INITRC; rm -rf $CARDIR")
        exec("pkill -f car_guard.sh 2>/dev/null")
        exec("sync")
        sb.appendLine("已恢复备份并移除 init 钩子/守护。重启生效。")
    }

    private fun status(sb: StringBuilder) {
        sb.appendLine("uid=" + (exec("id -u") ?: "?"))
        sb.appendLine("持久白名单含本应用: " + (exec("grep -c '$PKG' $PERSIST_CFG 2>/dev/null") ?: "0"))
        sb.appendLine("lifectl 含本应用: " + (exec("grep -c '$ACTION_KEEP_ALIVE' $LIFECTL 2>/dev/null") ?: "0"))
        sb.appendLine("STR 白名单含本应用: " + (exec("grep -c 'package=\"$PKG\"' $STRPOL 2>/dev/null") ?: "0"))
        sb.appendLine("init 钩子: " + (exec("[ -f $INITRC ] && echo yes || echo no") ?: "?"))
        sb.appendLine("守护进程: " + (exec("pgrep -f car_guard.sh | head -1") ?: "none"))
        sb.appendLine("server: " + (exec("pgrep -f shizuku_server | head -1") ?: "none"))
    }

    private fun bootScript(lib: String, apk: String) = """#!/system/bin/sh
# Shizuku 车机开机启动（init 以 root 调用）
LIB="$lib"
APK="$apk"
# 等系统起来
i=0
while [ "${'$'}(getprop sys.boot_completed 2>/dev/null)" != "1" ] && [ ${'$'}i -lt 60 ]; do sleep 2; i=${'$'}((i+1)); done
# 已在跑就不重复起
if pidof shizuku_server >/dev/null 2>&1; then exit 0; fi
nohup "${'$'}LIB" --apk="${'$'}APK" >/dev/null 2>&1 &
# 顺带拉起守护
nohup sh /system/etc/shizuku_car/car_guard.sh >/dev/null 2>&1 &
exit 0
"""

    private fun guardScript(lib: String, apk: String) = """#!/system/bin/sh
# Shizuku root 守护：server 被杀时自动重启（仅 root 可跑）
LIB="$lib"
APK="$apk"
while true; do
  if ! pidof shizuku_server >/dev/null 2>&1; then
    nohup "${'$'}LIB" --apk="${'$'}APK" >/dev/null 2>&1 &
  fi
  sleep 10
done
"""

    private fun initRc() = """# Shizuku 车机开机自启（v4 自动生成）
service shizuku_car_boot /system/bin/sh /system/etc/shizuku_car/car_boot.sh
    class late_start
    user root
    group root shell
    oneshot
    seclabel u:r:su:s0

on property:sys.boot_completed=1
    start shizuku_car_boot
"""

    /** 通过 root 通道写文件：先写 /data/local/tmp 再 cp 过去（避免 heredoc 转义问题）。 */
    private fun writeRootFile(path: String, content: String) {
        val tmp = "/data/local/tmp/.shizuku_stage_" + System.currentTimeMillis()
        // 用 base64 传输避免 shell 转义
        val b64 = android.util.Base64.encodeToString(content.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        exec("echo '$b64' | base64 -d > $tmp")
        exec("cp $tmp $path && rm -f $tmp")
    }

    /** 以 root 执行 shell：优先 Shizuku server（反射 newProcess），回退 su 0。 */
    private fun exec(cmd: String): String? {
        // 1) Shizuku server
        if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            val r = runCatching {
                val m = Shizuku::class.java.getDeclaredMethod(
                    "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
                m.isAccessible = true
                val p = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as Process
                val sb = StringBuilder()
                val t = Thread { runCatching { p.inputStream.bufferedReader().use { sb.append(it.readText()) } } }
                t.start(); t.join(20_000)
                if (p.isAlive) p.destroy()
                sb.toString()
            }.getOrNull()
            if (r != null) return r
        }
        // 2) su 0（L6 busybox 风格）
        for (su in listOf("/system/xbin/su", "/system/bin/su", "su")) {
            val r = runCatching {
                val p = ProcessBuilder(su, "0", "sh", "-c", cmd).redirectErrorStream(true).start()
                p.outputStream.close()
                val out = p.inputStream.bufferedReader().use { it.readText() }
                if (!p.waitFor(20, TimeUnit.SECONDS)) { p.destroy(); return@runCatching null }
                if (p.exitValue() == 0) out else null
            }.getOrNull()
            if (r != null) return r
        }
        return null
    }
}
