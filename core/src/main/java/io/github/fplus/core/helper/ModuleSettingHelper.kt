// Kotlin · ModuleSettingHelper.kt · Android 7+ / Xposed · 模块设置入口
package io.github.fplus.core.helper

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.freegang.extension.isDarkMode
import com.freegang.ktutils.app.KAppUtils
import com.freegang.ktutils.app.KToastUtils
import io.github.fplus.Constant
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.ui.activity.FreedomSettingActivity
import io.github.fplus.plugin.proxy.v1.PluginBridge

/**
 * 模块设置入口。
 *
 * - 内嵌插件模式(默认): 拉起抖音进程内的 [FreedomSettingActivity];
 * - 去插件化模式([ConfigV1.isDisablePlugin] 为 true): 跳转独立模块 App 的 MainActivity。
 *
 * 侧滑栏入口、角落弹窗入口、长按上半入口共用这一套打开逻辑。
 */
object ModuleSettingHelper {
    private const val MODULE_MAIN_ACTIVITY = "io.github.fplus.activity.MainActivity"

    /** 模块 App 拉起模块设置时携带的标记（与 HomeActivity.toModuleSetting 对应） */
    const val EXTRA_START_MODULE_SETTING = "startModuleSetting"

    /**
     * 处理「模块 App → 模块设置」的启动标记。
     *
     * 抖音冷启动时 MainActivity 会在模块 Hook 就绪前创建，因此核心包初始化阶段就会挂一个
     * 早期 Hook；正常运行期由 [io.github.fplus.core.hook.HMainActivity] 的 onCreate /
     * onNewIntent 负责。两处共用本方法，靠消费标记保证只跳一次。
     *
     * @param sourceIntent onNewIntent 传入的新 Intent；onCreate 传 null，改读 Activity.intent
     * @return 是否命中并处理了设置跳转
     */
    fun handleLaunchExtra(activity: Activity, sourceIntent: Intent?): Boolean {
        val intent = sourceIntent ?: activity.intent ?: return false
        if (!intent.getBooleanExtra(EXTRA_START_MODULE_SETTING, false)) return false

        // 先消费标记，避免宿主复用 Intent / 多个入口重复处理
        intent.removeExtra(EXTRA_START_MODULE_SETTING)
        // 插件代理可能被宿主启动后期重写，启动设置页前确保代理在位
        PluginBridge.ensureHooked()
        val setting_intent = Intent(intent).apply {
            setClass(activity, FreedomSettingActivity::class.java)
            putExtra("isModuleStart", true)
            putExtra("isDark", activity.isDarkMode)
        }
        val options = ActivityOptions.makeCustomAnimation(
            activity,
            android.R.anim.slide_in_left,
            android.R.anim.slide_out_right,
        )
        activity.startActivity(setting_intent, options.toBundle())
        if (sourceIntent == null) {
            // onCreate 阶段：结束宿主页，避免设置页背后压着一个 MainActivity
            activity.finish()
        }
        return true
    }

    private val open_gate = MonotonicOpenGate()

    fun open(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { open(context) }
            return
        }
        // 插件代理可能被宿主启动后期重写的 mInstrumentation 覆盖，
        // 打开设置前先检查并重挂，避免设置页变成 stub（抖音关于页）
        PluginBridge.ensureHooked()
        val intent = Intent()
        if (ConfigV1.get().isDisablePlugin) {
            if (!KAppUtils.isAppInstalled(context, Constant.modulePackage)) {
                KToastUtils.show(context, "未安装Freedom+模块!")
                return
            }
            intent.setClassName(Constant.modulePackage, MODULE_MAIN_ACTIVITY)
        } else {
            intent.setClass(context, FreedomSettingActivity::class.java)
        }
        val now = SystemClock.elapsedRealtime()
        if (!open_gate.try_acquire(now)) return
        try {
            intent.putExtra("isDark", context.isDarkMode)
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val options = ActivityOptions.makeCustomAnimation(
                context, android.R.anim.slide_in_left, android.R.anim.slide_out_right,
            )
            context.startActivity(intent, options.toBundle())
            if (ConfigV1.get().isDisablePlugin) KToastUtils.show(context, "若设置未生效请尝试重启抖音!")
        } catch (error: Exception) {
            open_gate.release(now)
            throw error
        }
    }
}