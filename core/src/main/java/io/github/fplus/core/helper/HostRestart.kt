// Kotlin · HostRestart.kt · Android 7+ / Xposed · 宿主重启（由模块主进程执行）
package io.github.fplus.core.helper

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Process
import androidx.core.content.ContextCompat
import com.freegang.ktutils.log.KLogCat
import io.github.xpler.core.XplerLog
import java.io.File

/**
 * 宿主（抖音）重启。
 *
 * 设置页运行在宿主的插件进程里，它自己结束进程并不等于宿主被重启——实测只有
 * 「从最近任务划掉」后设置才生效，说明主进程没有被真正结束。
 * 所以重启改由模块在**宿主主进程**执行：
 * 设置页只发一条同应用广播，主进程收到后排好拉起闹钟，再结束宿主全部进程。
 *
 * 只处理宿主包内的进程，模块 App 在独立进程，不受影响。
 */
object HostRestart {
    private const val ACTION = "io.github.fplus.action.RESTART_HOST"
    private const val TAG = "Restart"

    /** 拉起闹钟延迟，留出进程退出时间 */
    private const val RELAUNCH_DELAY_MS = 800L

    private var registered = false

    /** 只在宿主主进程调用；重复调用幂等 */
    fun register(app: Application) {
        if (registered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                restart(context.applicationContext)
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                app,
                receiver,
                IntentFilter(ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            registered = true
            KLogCat.tagI(TAG, "宿主重启监听已注册(主进程)")
        }.onFailure { XplerLog.e(it) }
    }

    /** 设置页调用：请求模块在主进程重启宿主 */
    fun request(context: Context) {
        runCatching {
            context.sendBroadcast(Intent(ACTION).setPackage(context.packageName))
            KLogCat.tagI(TAG, "已请求模块重启宿主")
        }.onFailure { XplerLog.e(it) }
    }

    private fun restart(app: Context) {
        val package_name = app.packageName
        val launch = runCatching {
            app.packageManager.getLaunchIntentForPackage(package_name)
        }.getOrNull()
        if (launch == null) {
            KLogCat.tagW(TAG, "未找到宿主启动入口: $package_name")
            return
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

        // 先排好拉起闹钟，再结束进程：进程退出后由系统重新启动抖音
        val scheduled = runCatching {
            val pending = PendingIntent.getActivity(
                app,
                0,
                launch,
                PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val alarm = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val trigger = System.currentTimeMillis() + RELAUNCH_DELAY_MS
            val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarm.canScheduleExactAlarms()
            if (exact) {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC, trigger, pending)
            } else {
                alarm.set(AlarmManager.RTC, trigger, pending)
            }
        }.isSuccess
        if (!scheduled) {
            // 闹钟排不上时退回直接拉起，至少保证抖音能回来
            runCatching { app.startActivity(launch) }
        }

        val my_pid = Process.myPid()
        val host_pids = hostProcessIds(app, package_name)
        KLogCat.tagI(
            TAG,
            "重启宿主 $package_name: myPid=$my_pid 全部进程=$host_pids alarm=$scheduled",
        )
        host_pids.filter { it != my_pid }.forEach { runCatching { Process.killProcess(it) } }
        Process.killProcess(my_pid)
    }

    /**
     * 宿主包内的全部进程。
     *
     * `runningAppProcesses` 在部分机型只返回调用者自身，补一次 /proc 扫描
     * （同 UID 进程可见）确保主进程与子进程都能被结束。
     */
    private fun hostProcessIds(context: Context, package_name: String): List<Int> {
        val pids = linkedSetOf<Int>()

        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.runningAppProcesses.orEmpty().forEach { info ->
                if (isHostProcess(info.processName, package_name)) pids += info.pid
            }
        }.onFailure { XplerLog.e(it) }

        runCatching {
            File("/proc").listFiles().orEmpty().forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                val cmdline = runCatching {
                    File(dir, "cmdline").readText().trim('\u0000', '\n', ' ')
                }.getOrNull() ?: return@forEach
                if (isHostProcess(cmdline, package_name)) pids += pid
            }
        }.onFailure { XplerLog.e(it) }

        return pids.toList()
    }

    private fun isHostProcess(name: String?, package_name: String): Boolean {
        return name == package_name || name?.startsWith("$package_name:") == true
    }
}
