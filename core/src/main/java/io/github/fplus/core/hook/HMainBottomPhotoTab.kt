package io.github.fplus.core.hook

import android.content.Context
import android.view.View
import android.widget.ImageView
import androidx.core.view.isVisible
import com.freegang.extension.forEachChild
import com.freegang.ktutils.app.KToastUtils
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.DexkitBuilder
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.NoneHook
import io.github.xpler.core.hookBlockRunning
import io.github.xpler.core.proxy.MethodParam
import io.github.xpler.core.thisView


class HMainBottomPhotoTab : BaseHook() {
    companion object {
        /**
         * 拍摄按钮（底部加号）的 tab 类型。
         *
         * 41.5.0 的 MPFBottomTabComponent 用 "PUBLISH" 标识发布入口：底部每个 tab 都是
         * BottomTab(FrameLayout) 实例，只能靠 getTabType() 区分。旧实现按
         * contentDescription 匹配「拍摄/道具」，而发布按钮没有文字、41.x 不再下发该描述，
         * 于是永远匹配不到，加号一直存在。
         */
        private const val PUBLISH_TAB = "PUBLISH"
    }

    val config get() = ConfigV1.get()

    override fun setTargetClass(): Class<*> {
        return DexkitBuilder.mainBottomPhotoTabClazz ?: NoneHook::class.java
    }

    /**
     * BottomTab 构造完成回调。
     *
     * 每个底部 tab 创建时都会走到这里，是识别拍摄按钮最可靠的时机：部分版本不会
     * 调用带 int 参数的刷新方法，只靠 [currentIndexAfter] 会漏掉首次创建。
     */
    @OnConstructorAfter
    fun constructorAfter(params: MethodParam, context: Context, tabType: String, flag: Boolean) {
        hookBlockRunning(params) {
            applyPhotoButton(thisView)
        }.onFailure {
            XplerLog.e(it)
        }
    }

    /** tab 刷新回调（保留原有逻辑）：带单个 int 参数的方法执行后重新应用一次，保证状态不回退 */
    @OnAfter
    fun currentIndexAfter(params: MethodParam, int: Int) {
        hookBlockRunning(params) {
            applyPhotoButton(thisView)
        }.onFailure {
            XplerLog.e(it)
        }
    }

    /**
     * 拍摄按钮处理入口。
     *
     * 构造阶段子 View 还没 inflate 完，统一 post 到下一次消息再执行；
     * 本方法可重复调用，宿主后续刷新时也会再次校正状态。
     */
    private fun applyPhotoButton(view: View) {
        if (!config.isHidePhotoButton) {
            return
        }
        if (!isPublishTab(view)) {
            return
        }

        view.post {
            runCatching { applyPhotoButtonNow(view) }.onFailure { XplerLog.e(it) }
        }
    }

    private fun applyPhotoButtonNow(view: View) {
        // 执行期间用户可能已经改了开关，这里再确认一次
        if (!config.isHidePhotoButton || !isPublishTab(view)) {
            return
        }

        // 移除按钮：整个拍摄按钮不显示
        if (config.photoButtonType == 2) {
            view.isVisible = false
            return
        }

        // 占位按钮：去掉内部图标（加号），保留按钮本身
        view.forEachChild { child ->
            if (child is ImageView) {
                child.setImageDrawable(null)
                child.background = null
                child.foreground = null
            }
        }

        // 允许拍摄：按钮可见，点击继续交给抖音原生处理
        if (config.photoButtonType == 0) {
            view.isVisible = true
            return
        }

        // 禁止拍摄：拦截点击与长按
        view.setOnClickListener {
            KToastUtils.show(view.context, "已禁止拍摄")
        }
        view.setOnLongClickListener {
            KToastUtils.show(view.context, "已禁止拍摄")
            true
        }
    }

    /**
     * 是否为拍摄按钮 tab。
     *
     * 通过反射读取宿主 BottomTab.getTabType()，避免把宿主类引入本模块的编译期引用。
     */
    private fun isPublishTab(view: View): Boolean {
        return runCatching {
            val get_tab_type = view.javaClass.getMethod("getTabType")
            PUBLISH_TAB == get_tab_type.invoke(view)
        }.getOrDefault(false)
    }
}
