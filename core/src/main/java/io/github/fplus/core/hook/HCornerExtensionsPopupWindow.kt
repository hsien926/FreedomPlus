package io.github.fplus.core.hook

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.PopupWindow
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.children
import com.freegang.extension.postRunning
import io.github.fplus.core.R
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.databinding.PopupFreedomSettingBinding
import io.github.fplus.core.helper.DexkitBuilder
import io.github.fplus.core.helper.ModuleSettingHelper
import io.github.fplus.plugin.injectRes
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.NoneHook
import io.github.xpler.core.hookBlockRunning
import io.github.xpler.core.proxy.MethodParam

class HCornerExtensionsPopupWindow : BaseHook() {

    override fun setTargetClass(): Class<*> {
        return DexkitBuilder.cornerExtensionsPopupWindowClazz ?: NoneHook::class.java
    }

    @OnAfter
    fun methodAfter(params: MethodParam, boolean: Boolean) {
        hookBlockRunning(params) {
            if (!boolean)
                return

            val popupWindow = thisObject as PopupWindow
            popupWindow.contentView.postRunning {
                injectRes(it.context.resources)
                val icFreedom = AppCompatResources.getDrawable(it.context, R.drawable.ic_freedom)
                val binding = PopupFreedomSettingBinding.inflate(LayoutInflater.from(it.context))
                binding.freedomSettingTitle.text = String.format("%s", "Freedom+")
                binding.freedomSettingIcon.setImageDrawable(icFreedom)
                binding.freedomSettingContainer.setOnClickListener { view ->
                    // 统一走模块设置入口：内部会先重挂插件代理（ensureHooked），
                    // 避免宿主启动后期覆盖 mInstrumentation 后点进来变成 stub（抖音关于页）
                    ModuleSettingHelper.open(view.context)
                }

                val viewGroup = it as ViewGroup
                val last = viewGroup.children.last { child -> child is ViewGroup } as ViewGroup  // RoundedLinearLayout
                binding.freedomSettingContainer.background = last.children.first().background
                binding.root.contentDescription = "扩展功能"

                if (last.children.last().contentDescription != "扩展功能") {
                    last.addView(binding.root)
                }
            }
        }.onFailure {
            XplerLog.e(it)
        }
    }
}