package moe.shizuku.manager.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.start.CarSystemSetup
import moe.shizuku.manager.utils.Diag
import kotlin.concurrent.thread

/**
 * 银河车机保活广播（v4）。
 *
 * - [CarSystemSetup.ACTION_KEEP_ALIVE]：由 lifectl 开机启动列表 / 车机唤醒广播触发，拉起 Shizuku server。
 * - [CarSystemSetup.ACTION_CAR_SETUP]：安装/恢复/查询车机系统保活（extra "mode"=apply|restore|status）。
 *   用 adb am broadcast 触发，无需 UI；结果写入 shizuku-log。
 */
class CarKeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            CarSystemSetup.ACTION_KEEP_ALIVE -> {
                Diag.info(TAG, "Car KEEP_ALIVE received: ${intent.action}")
                if (ShizukuSettings.getManuallyStopped()) {
                    Diag.info(TAG, "KEEP_ALIVE skipped: manually stopped")
                    return
                }
                // 走统一启动入口（ROOT 方式 → CarRootStart / libsu）
                ShizukuReceiverStarter.start(context, reason = "car-keepalive")
            }
            CarSystemSetup.ACTION_CAR_SETUP -> {
                val mode = intent.getStringExtra("mode") ?: "status"
                Diag.info(TAG, "Car SETUP received: mode=$mode")
                val app = context.applicationContext
                thread(name = "CarSetup") {
                    val out = CarSystemSetup.run(app, mode)
                    Diag.info(TAG, "SETUP($mode) result:\n$out")
                }
            }
        }
    }

    companion object {
        private const val TAG = "CarKeepAlive"
    }
}
