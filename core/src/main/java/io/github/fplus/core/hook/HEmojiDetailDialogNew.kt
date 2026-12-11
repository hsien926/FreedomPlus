package io.github.fplus.core.hook

import android.annotation.SuppressLint
import android.os.Bundle
import android.widget.TextView
import com.freegang.extension.contentView
import com.freegang.extension.findField
import com.freegang.extension.firstOrNull
import com.freegang.extension.postDelayedRunning
import com.ss.android.ugc.aweme.base.model.UrlModel
import com.ss.android.ugc.aweme.emoji.similaremoji.EmojiDetailDialogNew
import com.ss.android.ugc.aweme.emoji.store.view.EmojiBottomSheetDialog
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.hook.logic.SaveEmojiLogic
import io.github.xpler.core.hookClass
import io.github.xpler.core.lparam
import java.util.WeakHashMap

class HEmojiDetailDialogNew : BaseHook() {
    private val config get() = ConfigV1.get()

    private var urlList: List<String> = emptyList()
    private val comment_urls = WeakHashMap<Any, List<String>>()

    private fun is_comment(options: Any): Boolean = runCatching {
        // 抖音 41.3.0：EmojiDetailDialogNew 参数 LX/11En 的 LJJII 是评论/聊天场景枚举。
        val scene = options.javaClass.getDeclaredField("LJJII").apply { isAccessible = true }.get(options)
        (scene as? Enum<*>)?.name == "COMMENT"
    }.getOrDefault(false)

    override fun setTargetClass(): Class<*> {
        return EmojiDetailDialogNew::class.java
    }

    @SuppressLint("SetTextI18n")
    override fun onInit() {

        lparam.hookClass(EmojiDetailDialogNew::class.java)
            .constructorAll {
                onBefore {
                    if (args.isEmpty())
                        return@onBefore

                    // 同 HEmojiDetailDialog: 取第一个 urlList 非空的 UrlModel 字段, 列表为空不算取到.
                    urlList = urls_from(args[0])
                }
                onAfter {
                    val options = args.firstOrNull() ?: return@onAfter
                    val dialog = thisObject ?: return@onAfter
                    if (is_comment(options)) {
                        val urls = urls_from(options)
                        synchronized(comment_urls) { comment_urls[dialog] = urls }
                    }
                }
            }

        lparam.hookClass(EmojiBottomSheetDialog::class.java)
            .method("onCreate", Bundle::class.java) {
                onAfter {
                    if (!config.isEmojiDownload) return@onAfter

                    // 非 EmojiDetailDialogNew, 直接结束
                    if (!targetClass.isInstance(thisObject)) {
                        return@onAfter
                    }

                    val emojiDialog = thisObject as EmojiDetailDialogNew
                    val snapshot = synchronized(comment_urls) { comment_urls[emojiDialog] }
                    emojiDialog.window?.contentView?.postDelayedRunning(500) {
                        if ((snapshot ?: urlList).isEmpty())
                            return@postDelayedRunning

                        it.firstOrNull(TextView::class.java) { v ->
                            "${v.text}".contains("添加表情")
                        }?.apply {
                            text = "添加表情 (长按保存)"
                            isHapticFeedbackEnabled = false
                            setOnLongClickListener {
                                SaveEmojiLogic(this@HEmojiDetailDialogNew, context, snapshot ?: urlList,
                                    comment_animation = snapshot != null)
                                true
                            }
                        }
                    }
                }
            }
    }

    private fun urls_from(options: Any?): List<String> = options
        ?.findField { type(UrlModel::class.java) }
        ?.getValues(options)
        ?.filterIsInstance<UrlModel>()
        ?.firstNotNullOfOrNull { model -> model.urlList?.takeIf { it.isNotEmpty() } }
        ?.toList().orEmpty()
}