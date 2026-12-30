package io.github.fplus.core.hook

import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.DexkitBuilder
import io.github.fplus.core.helper.MusicPlatePolicy
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.NoneHook
import io.github.xpler.core.lparam
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 首页右下角音乐唱片的两项总控：
 *
 * 1. 半透明修正：抖音在 is_run_plate_animation_directly 实验开启时，播放中的唱片封面会由
 *    GL 助手通过 RotatePlateAnimation 命令直接画进视频画面层，原生 MusicCoverView 被隐藏，
 *    外层 View.alpha 控制不到。此时把 PlayerSettingCenter 中读取
 *    isRunPlateAnimationDirectly$delegate 的无参 boolean getter 强制返回 false，
 *    让宿主回退到原生封面路径（按字段使用关系定位，不硬编码 40.3.0 的 Te() / 41.5.0 的 cg()）。
 *
 * 2. 固定唱片角度：默认跟随宿主转动，仅显式关闭「音乐唱片转动」并重启后才安装旋转拦截。
 *    此时禁用 GL 并冻结原生容器的旋转属性；宿主 ValueAnimator 的计时不被停止，不能据此宣称省电。
 *    未关闭转动时不挂钩框架 setRotation，避免让无关旋转承担默认过滤开销。
 *
 * getter 使用共享 DexKit 缓存。切换后重启抖音，保证 GL 助手和原生容器从同一配置初始化。
 */
class HMusicPlateControl : BaseHook() {
    companion object {
        private const val COVER_CONTAINER = "com.ss.android.ugc.aweme.feed.ui.musiccover.MusicCoverContainerLayout"
        private val installed = AtomicBoolean(false)
    }

    override fun setTargetClass(): Class<*> = NoneHook::class.java

    private val loggedGlOff = AtomicBoolean(false)
    private val loggedRotationPaused = AtomicBoolean(false)

    init {
        if (installed.compareAndSet(false, true)) {
            hookGlPlateSwitch()
            hookCoverRotation()
        }
    }

    private fun hookGlPlateSwitch() {
        runCatching {
            val methods = DexkitBuilder.musicPlateGlSwitchMethods
            val target = methods.singleOrNull() ?: run {
                XplerLog.e("MusicPlate: 定位 GL 唱片直出开关方法失败，匹配数=" + methods.size)
                return@runCatching
            }

            XposedBridge.hookMethod(target, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching callback@{
                        val config = ConfigV1.get()
                        // 仅在「半透明开启」或「暂停转动（恢复开关关闭）」时关闭 GL 直出；
                        // 恢复转动且未开半透明时保持宿主原始行为。
                        if (!MusicPlatePolicy.shouldDisableGl(config.isTranslucent, config.isRestoreMusicPlateRotation)) {
                            return@callback
                        }
                        param.result = false
                        if (loggedGlOff.compareAndSet(false, true)) {
                            XplerLog.i(
                                "MusicPlate: 已关闭 GL 唱片直出（半透明=" + config.isTranslucent +
                                    ", 恢复转动=" + config.isRestoreMusicPlateRotation + "）"
                            )
                        }
                    }.onFailure { XplerLog.e(it) }
                }
            })
            XplerLog.i("MusicPlate: 已挂载 GL 唱片直出开关 " + target.declaringClass.simpleName + "#" + target.name)
        }.onFailure {
            XplerLog.e(it)
        }
    }

    private fun hookCoverRotation() {
        runCatching {
            if (!MusicPlatePolicy.shouldFreezeRotation(ConfigV1.get().isRestoreMusicPlateRotation)) {
                XplerLog.i("MusicPlate: 跟随宿主转动，未安装旋转拦截")
                return@runCatching
            }
            val coverContainer = lparam.classLoader.loadClass(COVER_CONTAINER)
            val floatType = Float::class.javaPrimitiveType ?: return@runCatching
            val setRotation = View::class.java.getDeclaredMethod("setRotation", floatType)
            XposedBridge.hookMethod(setRotation, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching callback@{
                        val view = param.thisObject as? View ?: return@callback
                        if (!coverContainer.isInstance(view)) return@callback
                        // 跳过原始 setRotation，封面停留在当前角度；动画仍在跑但不会触发重绘。
                        param.result = null
                        if (loggedRotationPaused.compareAndSet(false, true)) {
                            XplerLog.i("MusicPlate: 已固定唱片角度（在「音乐唱片转动」中恢复，重启生效）")
                        }
                    }.onFailure { XplerLog.e(it) }
                }
            })
        }.onFailure {
            XplerLog.e(it)
        }
    }
}
