// Kotlin · HostRestart.kt · Android 7+ / Xposed · 宿主重启（由设置页直接执行）
package io.github.fplus.core.helper

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Process
import com.freegang.ktutils.log.KLogCat
import io.github.fplus.Constant
import io.github.xpler.core.XplerLog
import java.io.File

/**
 * 宿主（抖音）重启。
 *
 * 不再结束宿主主进程：Android 10+（实测 MIUI）会拦截对已死进程的闹钟/后台拉起，
 * 出现「抖音被关闭但不会自动重开」。这里改为在设置页所在的前台进程内：
 * 1. 用 NEW_TASK|CLEAR_TASK 重建宿主主界面（前台启动，不受后台启动限制）；
 * 2. 结束宿主其它进程，尽量清掉旧状态；
 * 3. 主界面重建后各 Hook 重新读取配置，需要重启的设置即可生效。
 *
 * 只处理宿主包内的进程，模块 App 在独立进程，不受影响。
 */
object HostRestart {
    private const val TAG = "Restart"

    /** 设置页调用：重建宿主主界面并清理宿主其它进程 */
    fun request(context: Context) {
        runCatching { restart(context.applicationContext) }.onFailure { XplerLog.e(it) }
    }

    private fun restart(context: Context) {
        val package_name = hostPackageName(context)
        val launch = runCatching {
            context.packageManager.getLaunchIntentForPackage(package_name)
        }.getOrNull()
        if (launch == null) {
            KLogCat.tagW(TAG, "未找到宿主启动入口: $package_name")
            return
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

        // 设置页此刻在前台，直接重建主界面不受后台启动限制
        val launched = runCatching { context.startActivity(launch) }.isSuccess
        if (!launched) {
            KLogCat.tagW(TAG, "重建宿主主界面失败")
        }

        // 结束宿主其它进程，保留当前进程（自己结束自己会导致界面直接消失）
        val my_pid = Process.myPid()
        val other_pids = hostProcessIds(context, package_name).filter { it != my_pid }
        KLogCat.tagI(
            TAG,
            "重启宿主 $package_name: myPid=$my_pid 结束其它进程=$other_pids launched=$launched",
        )
        other_pids.forEach { runCatching { Process.killProcess(it) } }
    }

    /**
     * 宿主包名。
     *
     * 正常就是抖音；只有在极端情况下取不到宿主包（拿到模块自身包名）时才回退到
     * 已安装的宿主包，避免误把模块 App 结束掉。
     */
    private fun hostPackageName(context: Context): String {
        val current = context.packageName
        if (current != Constant.modulePackage) return current
        return Constant.scopes
            .map { it.packageName }
            .firstOrNull { runCatching { context.packageManager.getPackageInfo(it, 0) }.isSuccess }
            ?: current
    }

    /**
     * 宿主包内的全部进程。
     *
     * `runningAppProcesses` 在部分机型只返回调用者自身，补一次 /proc 扫描
     * （同 UID 进程可见）确保子进程也能被结束。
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
