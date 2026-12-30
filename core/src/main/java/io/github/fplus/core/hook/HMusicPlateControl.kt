package io.github.fplus.core.hook

import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.NoneHook
import io.github.xpler.core.lparam
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.matchers.FieldMatcher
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
 * 2. 暂停唱片转动：原生路径使用 ValueAnimator 对音乐封面外层容器
 *    MusicCoverContainerLayout 调用 View.setRotation(角度) 实现旋转。
 *    新增「恢复右下角音乐唱片转动」开关默认关闭，即默认拦截该容器的 setRotation 使其静止；
 *    开启开关时不干预旋转，恢复宿主原始旋转行为。同时在暂停转动期间也会把上面的 GL 开关
 *    压成 false，避免宿主在视频层里继续画旋转唱片。
 *
 * 两个开关都按调用实时读取 ConfigV1，切换后无需重启；不修改共享 DexKit 缓存。
 */
class HMusicPlateControl : BaseHook() {
    companion object {
        private const val SETTING_CENTER = "com.ss.android.ugc.playerkit.exp.PlayerSettingCenter"
        private const val GL_PLATE_FIELD = "isRunPlateAnimationDirectly\$delegate"
        private const val COVER_CONTAINER_SUFFIX = "MusicCoverContainerLayout"
    }

    override fun setTargetClass(): Class<*> = NoneHook::class.java

    private val loggedGlOff = AtomicBoolean(false)
    private val loggedRotationPaused = AtomicBoolean(false)

    init {
        hookGlPlateSwitch()
        hookCoverRotation()
    }

    private fun hookGlPlateSwitch() {
        runCatching {
            val target = DexKitBridge.create(lparam.appInfo.sourceDir).use { bridge ->
                val methods = bridge.findMethod {
                    matcher {
                        declaredClass = SETTING_CENTER
                        returnType = "boolean"
                        paramCount = 0
                        addUsingField(FieldMatcher().apply { name = GL_PLATE_FIELD })
                    }
                }.toList()
                if (methods.size != 1) {
                    XplerLog.e("MusicPlate: 定位 GL 唱片直出开关方法失败，匹配数=" + methods.size)
                    return@use null
                }
                methods[0].getMethodInstance(lparam.classLoader)
            } ?: return@runCatching

            XposedBridge.hookMethod(target, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val config = ConfigV1.get()
                        // 仅在「半透明开启」或「暂停转动（恢复开关关闭）」时关闭 GL 直出；
                        // 恢复转动且未开半透明时保持宿主原始行为。
                        if (config.isRestoreMusicPlateRotation && !config.isTranslucent) return@runCatching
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
            val floatType = Float::class.javaPrimitiveType ?: return@runCatching
            val setRotation = View::class.java.getDeclaredMethod("setRotation", floatType)
            XposedBridge.hookMethod(setRotation, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        val view = param.thisObject as? View ?: return@runCatching
                        if (!view.javaClass.name.endsWith(COVER_CONTAINER_SUFFIX)) return@runCatching
                        if (ConfigV1.get().isRestoreMusicPlateRotation) return@runCatching
                        // 跳过原始 setRotation，封面停留在当前角度；动画仍在跑但不会触发重绘。
                        param.result = null
                        if (loggedRotationPaused.compareAndSet(false, true)) {
                            XplerLog.i("MusicPlate: 唱片转动已暂停（可在全屏沉浸中开启「恢复右下角音乐唱片转动」）")
                        }
                    }.onFailure { XplerLog.e(it) }
                }
            })
        }.onFailure {
            XplerLog.e(it)
        }
    }
}
