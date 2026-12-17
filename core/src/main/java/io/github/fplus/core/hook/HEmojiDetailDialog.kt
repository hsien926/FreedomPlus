package io.github.fplus.core.hook

import android.annotation.SuppressLint
import android.os.Bundle
import android.widget.TextView
import com.freegang.extension.contentView
import com.freegang.extension.firstOrNull
import com.ss.android.ugc.aweme.emoji.store.view.EmojiBottomSheetDialog
import com.ss.android.ugc.aweme.emoji.views.EmojiDetailDialog
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.hook.logic.SaveEmojiLogic
import io.github.fplus.core.hook.logic.EmojiSourceSnapshot
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.CallMethods
import io.github.xpler.core.hookBlockRunning
import io.github.xpler.core.hookClass
import io.github.xpler.core.lparam
import io.github.xpler.core.proxy.MethodParam
import kotlinx.coroutines.delay
import java.util.WeakHashMap

class HEmojiDetailDialog : BaseHook(), CallMethods {
    private val config get() = ConfigV1.get()

    private val dialog_sources = WeakHashMap<Any, List<String>>()

    override fun setTargetClass(): Class<*> {
        return EmojiDetailDialog::class.java
    }

    @SuppressLint("SetTextI18n")
    override fun onInit() {
        lparam.hookClass(EmojiBottomSheetDialog::class.java)
            .method("onCreate", Bundle::class.java) {
                onAfter {
                    if (!config.isEmojiDownload) return@onAfter
                    if (!targetClass.isInstance(thisObject)) return@onAfter  // 非 EmojiDetailDialog, 直接结束

                    val emojiDialog = thisObject as EmojiDetailDialog
                    singleLaunchMain {
                        delay(500L)

                        val snapshot = synchronized(dialog_sources) { dialog_sources[emojiDialog] }.orEmpty()
                        if (snapshot.isEmpty())
                            return@singleLaunchMain

                        val contentView = emojiDialog.window?.contentView ?: return@singleLaunchMain
                        contentView
                            .firstOrNull(TextView::class.java) {
                                "${it.text}".contains("添加")
                            }
                            ?.apply {
                                text = "添加表情 (长按保存)"
                                isHapticFeedbackEnabled = false
                                setOnLongClickListener {
                                    SaveEmojiLogic(this@HEmojiDetailDialog, it.context, snapshot, comment_animation = true)
                                    true
                                }
                            }
                    }
                }
            }
    }

    override fun callOnBeforeMethods(params: MethodParam) {

    }

    override fun callOnAfterMethods(params: MethodParam) {
        hookBlockRunning(params) {
            if (!config.isEmojiDownload) return
            val dialog = thisObject ?: return
            val urls = EmojiSourceSnapshot.urls(dialog)
            if (urls.isNotEmpty()) synchronized(dialog_sources) { dialog_sources[dialog] = urls }
        }.onFailure {
            XplerLog.e(it)
        }
    }
}
