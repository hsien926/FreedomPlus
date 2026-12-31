package io.github.fplus.core.hook

import android.annotation.SuppressLint
import android.os.Bundle
import android.widget.TextView
import com.freegang.extension.contentView
import com.freegang.extension.firstOrNull
import com.freegang.extension.postDelayedRunning
import com.ss.android.ugc.aweme.emoji.similaremoji.EmojiDetailDialogNew
import com.ss.android.ugc.aweme.emoji.store.view.EmojiBottomSheetDialog
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.EmojiSceneResolver
import io.github.fplus.core.hook.logic.SaveEmojiLogic
import io.github.fplus.core.hook.logic.EmojiSourceSnapshot
import io.github.xpler.core.hookClass
import io.github.xpler.core.lparam
import io.github.xpler.core.XplerLog
import java.util.WeakHashMap

class HEmojiDetailDialogNew : BaseHook() {
    private val config get() = ConfigV1.get()

    private data class Snapshot(val urls: List<String>, val comment: Boolean)
    private val dialog_sources = WeakHashMap<Any, Snapshot>()

    private val diagnosed_scene_types = mutableSetOf<Class<*>>()

    private fun is_comment(options: Any): Boolean {
        val result = EmojiSceneResolver.resolve(options)
        if (result.diagnostic != null && synchronized(diagnosed_scene_types) {
                diagnosed_scene_types.add(options.javaClass)
            }) {
            XplerLog.d(result.diagnostic)
        }
        return result.comment == true
    }

    override fun setTargetClass(): Class<*> {
        return EmojiDetailDialogNew::class.java
    }

    @SuppressLint("SetTextI18n")
    override fun onInit() {

        lparam.hookClass(EmojiDetailDialogNew::class.java)
            .constructorAll {
                onAfter {
                    val options = args.firstOrNull() ?: return@onAfter
                    val dialog = thisObject ?: return@onAfter
                    synchronized(dialog_sources) {
                        dialog_sources[dialog] = Snapshot(EmojiSourceSnapshot.urls(options), is_comment(options))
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
                    val snapshot = synchronized(dialog_sources) { dialog_sources[emojiDialog] } ?: return@onAfter
                    emojiDialog.window?.contentView?.postDelayedRunning(500) {
                        if (snapshot.urls.isEmpty())
                            return@postDelayedRunning

                        it.firstOrNull(TextView::class.java) { v ->
                            "${v.text}".contains("添加表情")
                        }?.apply {
                            text = "添加表情 (长按保存)"
                            isHapticFeedbackEnabled = false
                            setOnLongClickListener {
                                SaveEmojiLogic(this@HEmojiDetailDialogNew, context, snapshot.urls,
                                    comment_animation = snapshot.comment)
                                true
                            }
                        }
                    }
                }
            }
    }

}
