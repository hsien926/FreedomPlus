package io.github.fplus.core.hook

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
 * 首页控件半透明对右下角音乐唱片生效。
 *
 * 抖音开启 is_run_plate_animation_directly 实验（PlayerSettingCenter 中读取
 * isRunPlateAnimationDirectly\$delegate 的无参 boolean getter）时，播放中的唱片封面由
 * GL 唱片助手通过 RotatePlateAnimation 命令交给播放器直接画进视频画面层，原生
 * MusicCoverView 被设为 INVISIBLE，外层 View.alpha 控制不到这块画面；暂停后 GL 停止、
 * 原生封面恢复可见（位于右侧栏 alpha 容器内），所以暂停时半透明正常。
 *
 * 这里仅在「首页控件半透明」开启时把该 getter 的返回值改为 false，让宿主回退到原生
 * MusicCoverView 封面与 ValueAnimator 旋转路径，播放和暂停都复用现有 alpha 控制。
 * 不修改 DexkitBuilder 的共享 matcher，因此无需递增缓存 version。
 */
class HMusicPlateTranslucent : BaseHook() {
    companion object {
        private const val SETTING_CENTER = "com.ss.android.ugc.playerkit.exp.PlayerSettingCenter"
        private const val GL_PLATE_FIELD = "isRunPlateAnimationDirectly\$delegate"
    }

    override fun setTargetClass(): Class<*> = NoneHook::class.java

    private val loggedOverride = AtomicBoolean(false)

    init {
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
                    XplerLog.e("MusicPlate: 定位 GL 唱片直出开关方法失败，匹配数=${methods.size}")
                    return@use null
                }
                methods[0].getMethodInstance(lparam.classLoader)
            } ?: return@runCatching

            XposedBridge.hookMethod(target, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!ConfigV1.get().isTranslucent) return@runCatching
                        param.result = false
                        if (loggedOverride.compareAndSet(false, true)) {
                            XplerLog.i("MusicPlate: 半透明开启，已关闭 GL 唱片直出，回退原生 MusicCoverView")
                        }
                    }.onFailure { XplerLog.e(it) }
                }
            })
            XplerLog.i("MusicPlate: 已挂载 GL 唱片直出开关 ${target.declaringClass.simpleName}#${target.name}")
        }.onFailure {
            XplerLog.e(it)
        }
    }
}
