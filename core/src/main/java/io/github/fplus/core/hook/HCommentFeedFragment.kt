// Kotlin · HCommentFeedFragment.kt · Android 7+ / Xposed · 评论图片与附带视频保存
package io.github.fplus.core.hook

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.updateMargins
import androidx.core.view.updatePadding
import com.freegang.extension.asOrNull
import com.freegang.extension.dip2px
import com.freegang.ktutils.log.KLogCat
import com.ss.android.ugc.aweme.feed.model.Aweme
import com.ss.ugc.aweme.ImageUrlStruct
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.CommentImageState
import io.github.fplus.core.helper.CommentImageStateStore
import io.github.fplus.core.helper.CommentBrowserSnapshot
import io.github.fplus.core.helper.CommentMedia
import io.github.fplus.core.helper.CommentMediaResolver
import io.github.fplus.core.helper.HookInstallGuard
import io.github.fplus.core.hook.logic.CommentMotionSaveLogic
import io.github.fplus.core.hook.logic.SaveCommentNewLogic
import io.github.fplus.core.hook.logic.animatedVideoUrlList
import io.github.fplus.core.hook.logic.watermarkFreeImageUrlList
import io.github.fplus.drawable.selectorDrawable
import io.github.fplus.drawable.shapeDrawable
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.EmptyHook
import io.github.xpler.core.hookClass
import io.github.xpler.core.lparam
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.lang.reflect.Field

class HCommentFeedFragment : BaseHook() {
    private val config get() = ConfigV1.get()
    private val states = CommentImageStateStore()
    private val browsers = WeakHashMap<ViewGroup, WeakReference<Any>>()
    private data class LegacyBinding(val holder: WeakReference<Any>, val field: Field)
    private val legacy_bindings = WeakHashMap<Any, LegacyBinding>()
    private var modern_observer = false
    private val page_text_pattern = Regex("^\\s*\\d+\\s*[/／].*$")

    override fun setTargetClass(): Class<*> = EmptyHook::class.java

    override fun onInit() {
        // 三个注册单独保护；可选页码类消失不会阻断图片观察和保存按钮。
        install_hook("图片观察") { install_image_observer() }
        install_hook("保存按钮") { install_save_button() }
        install_hook("页码增强") { install_page_observer() }
    }

    private fun install_hook(name: String, block: () -> Unit) {
        HookInstallGuard.install(name, { label, error ->
            KLogCat.tagI("HCommentFeedFragment", "$label 注册失败: ${error.javaClass.simpleName}")
            XplerLog.e(error)
        }, block)
    }

    private fun install_image_observer() {
        val observer = runCatching {
            Class.forName("com.ss.android.ugc.aweme.commentfeed.CommentFeedFragmentObserver", false, lparam.classLoader)
        }.getOrNull()
        if (observer == null || observer.declaredMethods.none { it.parameterTypes.contentEquals(arrayOf(Aweme::class.java)) }) {
            KLogCat.tagI("HCommentFeedFragment", "适配器=共享媒体容器，现代观察入口不可用")
            return
        }
        lparam.hookClass(observer)
            .methodAllByParamTypes(Aweme::class.java) {
                onAfter {
                    val aweme = args[0]?.asOrNull<Aweme>()
                    val owner = find_browser_owner(thisObject)
                    val target = owner ?: browsers.entries.filter { it.key.isShown }.singleOrNull()?.value?.get()
                    if (target != null) {
                        bind_media(target, aweme)
                    } else {
                        KLogCat.tagI("HCommentFeedFragment", "媒体来源未定位，跳过歧义事件")
                    }
                }
            }
        modern_observer = true
        KLogCat.tagI("HCommentFeedFragment", "适配器=现代观察器，入口已安装")
    }

    private fun bind_media(owner: Any, aweme: Aweme?) {
                    val comment = aweme?.let { CommentMediaResolver.named_value(it, "commentFeedOuterComment") }
                    val comment_images = comment?.let { CommentMediaResolver.named_value(it, "imageList") as? List<*> }
                        ?.filterNotNull()?.filterIsInstance<Any>()?.takeIf { it.isNotEmpty() }
                    val raw_images: List<Any> = comment_images
                        ?: (aweme?.let { CommentMediaResolver.named_value(it, "images") as? List<*> }
                            ?.filterNotNull()?.filterIsInstance<Any>() ?: emptyList())
                    val images = raw_images.map { image ->
                        // ImageUrlStruct 走无水印优先级（watermark_free_download_url_list → url_list）；
                        // CommentImageStruct 仍由通用解析器优先取 origin_url 原图。
                        val still = if (image is ImageUrlStruct) {
                            image.watermarkFreeImageUrlList()
                        } else {
                            CommentMediaResolver.image_urls(image)
                        }
                        if (image is ImageUrlStruct) {
                            val legacy_video = runCatching { image.animatedVideoUrlList() }.getOrDefault(emptyList())
                            CommentMedia(still, legacy_video)
                        } else CommentMedia(still, motion = CommentMediaResolver.comment_motion(image))
                    }
                    val comment_id = if (comment != null) {
                        (CommentMediaResolver.named_value(comment, "cid") as? String)?.takeIf { it.isNotBlank() }
                            ?: "comment@${System.identityHashCode(comment)}"
                    } else runCatching { aweme?.aid }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: "aweme@${System.identityHashCode(aweme)}"
                    states.for_owner(owner).bind(comment_id, images)
                    KLogCat.tagI("HCommentFeedFragment", "图片数=${images.size}, 已定位浏览器=true")
    }

    private fun install_page_observer() {
        lparam.hookClass("com.ss.android.ugc.aweme.commentfeed.uimodule.fragment.CommentFeedTopPagerNumberPresenter")
            .methodAllByParamTypes(String::class.java) {
                onAfter {
                    val owner = find_browser_owner(thisObject) ?: return@onAfter
                    states.for_owner(owner).update_page(args[0] as? String)
                }
            }
    }

    private fun install_save_button() {
        lparam.hookClass("com.ss.android.ugc.aweme.commentfeed.uimodule.fragment.CommentFeedTopUIModule")
            .constructorAll {
                onAfter {
                    val top_view = args[0]?.asOrNull<ViewGroup>() ?: return@onAfter
                    // 构造器直接传入浏览器：用与图片观察器相同的 Fragment 实例作为键。
                    val owner_ref = args.getOrNull(1)?.takeIf(::is_browser_fragment)?.let { WeakReference(it) }
                    if (owner_ref != null) browsers[top_view] = owner_ref else browsers.remove(top_view)
                    if (!modern_observer) {
                        val owner = owner_ref?.get()
                        if (owner != null) {
                            // 旧实现把共享 holder 交给 TopUIModule；按唯一 Aweme 字段识别，保存时实时读取。
                            val candidates = args.filterNotNull().filterNot {
                                it is View || it is Context || it === owner || it is Number || it is CharSequence
                            }
                            val binding = CommentBrowserSnapshot.resolve(candidates, Aweme::class.java)
                            if (binding != null) legacy_bindings[owner] = LegacyBinding(WeakReference(binding.holder), binding.field)
                            else legacy_bindings.remove(owner)
                            KLogCat.tagI("HCommentFeedFragment", "共享媒体容器识别=${binding != null}")
                        }
                    }
                    if ((0 until top_view.childCount).any { top_view.getChildAt(it).tag == "fplus-comment-save" }) return@onAfter
                    val params = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        gravity = Gravity.CLIP_VERTICAL or Gravity.END
                        updateMargins(right = 8.dip2px(), top = 8.dip2px())
                    }
                    top_view.addView(TextView(top_view.context).apply {
                        tag = "fplus-comment-save"
                        text = "保存"
                        textSize = 18f
                        setTextColor(Color.WHITE)
                        updatePadding(left = 24.dip2px(), right = 24.dip2px(), top = 8.dip2px(), bottom = 8.dip2px())
                        background = selectorDrawable {
                            normal = shapeDrawable { corner(8f); solid("#FFEDA664") }
                            pressed = shapeDrawable { corner(8f); solid("#FFBD8B59") }
                        }
                        setOnClickListener { save_current_media(owner_ref?.get(), top_view, context) }
                    }, params)
                }
            }
    }

    private fun save_current_media(owner: Any?, view: ViewGroup, context: Context) {
        if (owner == null) {
            showToast(context, "未定位评论图片浏览器")
            return
        }
        if (!modern_observer) {
            val binding = legacy_bindings[owner]
            val holder = binding?.holder?.get()
            val aweme = if (holder != null) CommentBrowserSnapshot.current(holder, binding.field, Aweme::class.java) as? Aweme else null
            // null 也清空旧状态，禁止在关闭、切换或加载期间借用上一次图片。
            bind_media(owner, aweme)
        }
        val state = states.existing_for_owner(owner)
        if (state == null || state.image_count == 0) {
            showToast(context, "未获取到图片信息")
            return
        }
        val pages = visible_page_texts(view)
        if (!modern_observer && state.image_count > 1) {
            val holder = legacy_bindings[owner]?.holder?.get()
            val preview = holder != null && CommentMediaResolver.fields_of(holder).any { field ->
                val params = CommentMediaResolver.value_of(holder, field) ?: return@any false
                params.javaClass.name.startsWith("X.") && CommentMediaResolver.fields_of(params).any {
                    it.type == String::class.java && CommentMediaResolver.value_of(params, it) == "preview_image_comment"
                }
            }
            if (preview || CommentImageState.parse_page(pages.distinct().singleOrNull(), state.image_count) == null) {
                KLogCat.tagI("HCommentFeedFragment", "旧版多图页码未能唯一确认，拒绝猜测当前页")
                showToast(context, "未确认当前图片页码，请停稳后再保存")
                return
            }
        }
        val media = state.select_for_save(pages)
        if (media == null) {
            showToast(context, "未确认当前实况图片页码，请停稳后再保存")
            return
        }
        if (media.motion != null) {
            CommentMotionSaveLogic.save(this, context, media)
            return
        }
        SaveCommentNewLogic.onSaveCommentImage(this, context, media.image_urls)
        if (config.isLivePhotoVideo && media.video_urls.isNotEmpty()) {
            SaveCommentNewLogic.onSaveCommentVideo(this, context, media.video_urls)
        }
    }

    private fun visible_page_texts(root: View): List<String> {
        val queue = ArrayDeque<View>()
        val texts = mutableListOf<String>()
        queue.add(root)
        var inspected = 0
        while (queue.isNotEmpty() && inspected++ < 256) {
            val view = queue.removeFirst()
            if (!view.isShown) continue
            if (view is TextView) {
                val text = view.text?.toString().orEmpty()
                if (page_text_pattern.matches(text)) texts += text
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) queue.add(view.getChildAt(index))
        }
        return texts
    }

    private fun is_browser_fragment(value: Any): Boolean {
        var type: Class<*>? = value.javaClass
        while (type != null) {
            if (type.name == "com.ss.android.ugc.aweme.commentfeed.CommentFeedFragment") return true
            type = type.superclass
        }
        return false
    }

    private fun find_browser_owner(source: Any?): Any? {
        if (source == null) return null
        val queue = ArrayDeque<Pair<Any, Int>>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        queue.add(source to 0)
        while (queue.isNotEmpty() && visited.size < 128) {
            val (value, depth) = queue.removeFirst()
            if (!visited.add(value)) continue
            if (is_browser_fragment(value)) return value
            if (depth >= 3 || value is View || value is Context || value is Collection<*> || value is Map<*, *> ||
                value is CharSequence || value is Number || value is Boolean || value is Aweme) continue
            for (field in CommentMediaResolver.fields_of(value).take(64)) {
                if (field.type.isPrimitive) continue
                CommentMediaResolver.value_of(value, field)?.let { queue.add(it to depth + 1) }
            }
        }
        return null
    }
}
