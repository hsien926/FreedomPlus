package io.github.fplus.core.hook

import android.graphics.Color
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.children
import com.freegang.extension.isDarkMode
import com.freegang.extension.postRunning
import io.github.fplus.core.R
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.databinding.SideFreedomSettingBinding
import io.github.fplus.core.helper.DexkitBuilder
import io.github.fplus.core.helper.ModuleSettingHelper
import io.github.fplus.plugin.injectRes
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.NoneHook
import io.github.xpler.core.hookBlockRunning
import io.github.xpler.core.proxy.MethodParam
import io.github.xpler.core.thisViewGroup

class HSideBarNestedScrollView : BaseHook() {

    override fun setTargetClass(): Class<*> {
        return DexkitBuilder.sideBarNestedScrollViewClazz ?: NoneHook::class.java
    }

    @OnAfter("onTouchEvent")
    fun onTouchEventAfter(params: MethodParam, event: MotionEvent) {
        hookBlockRunning(params) {
            when (event.action) {
                MotionEvent.ACTION_UP -> {
                    insertSettingView(thisViewGroup)
                }
            }
        }.onFailure {
            XplerLog.e(it)
        }
    }

    // @OnAfter("onAttachedToWindow")
    fun onAttachedToWindowAfter(params: MethodParam) {
        hookBlockRunning(params) {
            if (thisViewGroup.context.packageName.contains("lite")) {
                thisViewGroup.postRunning { insertSettingView(it) }
            } else {
                thisViewGroup.postRunning { insertSettingView(it) }
            }
        }.onFailure {
            XplerLog.e(it)
        }
    }

    private fun insertSettingView(viewGroup: ViewGroup) {
        viewGroup.postRunning {
            val onlyChild = it.getChildAt(0) as ViewGroup
            if (onlyChild.children.lastOrNull()?.contentDescription == "扩展功能") return@postRunning

            injectRes(viewGroup.context.resources)
            val binding = SideFreedomSettingBinding.inflate(LayoutInflater.from(viewGroup.context), viewGroup, false)
            binding.root.contentDescription = "扩展功能"

            val backgroundRes: Int
            val iconColorRes: Int
            val textColorRes: Int
            if (viewGroup.context.isDarkMode) {
                backgroundRes = R.drawable.side_item_background_night
                iconColorRes = R.drawable.ic_freedom_night
                textColorRes = Color.parseColor("#E6FFFFFF")
            } else {
                backgroundRes = R.drawable.dialog_background
                iconColorRes = R.drawable.ic_freedom
                textColorRes = Color.parseColor("#FF161823")
            }

            binding.freedomSettingContainer.background = AppCompatResources.getDrawable(viewGroup.context, backgroundRes)
            binding.freedomSettingText.setTextColor(textColorRes)
            binding.freedomSettingIcon.background = AppCompatResources.getDrawable(viewGroup.context, iconColorRes)
            binding.freedomSettingTitle.text = String.format("%s", "Freedom+")
            binding.freedomSettingTitle.setTextColor(textColorRes)
            binding.freedomSetting.setOnClickListener { view ->
                // 统一走模块设置入口：内部会先重挂插件代理（ensureHooked），
                // 避免宿主启动后期覆盖 mInstrumentation 后点进来变成 stub（抖音关于页）
                ModuleSettingHelper.open(view.context)
            }
            onlyChild.addView(binding.root)
        }
    }
}