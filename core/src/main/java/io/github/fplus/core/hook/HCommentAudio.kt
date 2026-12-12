// Kotlin · HCommentAudio.kt · Android 7+ / Xposed · 评论区语音消息下载
package io.github.fplus.core.hook

import android.app.Activity
import android.app.Application
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.LinearLayout
import com.freegang.extension.dip2px
import com.freegang.extension.pureFileName
import com.freegang.ktutils.log.KLogCat
import io.github.xpler.xapi.XposedHelpers
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.AudioUrlCache
import io.github.fplus.core.helper.DexkitBuilder
import io.github.fplus.core.hook.logic.SaveAudioLogic
import io.github.fplus.core.view.VoiceDownloadIconView
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.NoneHook
import io.github.xpler.core.findClass
import io.github.xpler.core.hookBlockRunning
import io.github.xpler.core.hookClass
import io.github.xpler.core.lparam
import io.github.xpler.core.proxy.MethodParam
import java.util.WeakHashMap

/**
 * 评论区语音消息下载入口。
 *
 * ## 背景
 * 评论语音（CommentAudioStruct）在 41.3.0 起自带 VOD 换流 JSON，绑定气泡时即可解析
 * 出直链（`video_list[0].main_url`），无需先播放；更早版本只有 `vid`，直链要等
 * TTVideoEngine 为 vid 换流之后才出现在内存里。实现按「绑定解析主线 + 换流采集兜底」组织：
 *
 * 1. **下载入口（绑定解析主线）**：勾住语音气泡 `CommentCellAudioView`，绑定时从
 *    参数反射取 vid、解析自带换流 JSON 的直链，并在气泡行右缘注入 [VoiceDownloadIconView]；
 *    点击图标或长按气泡（`dispatchTouchEvent` 长按判定）直接下载。
 *    41.3.0 起单元格还包含评论文本，图标经布局监听垂直对齐到气泡行，避免压到文本。
 *    （早期版本曾通过长按抽屉注入「保存语音」条目，已移除——气泡双入口
 *    （图标 / 长按）已稳定，抽屉注入存在布局偶然性且与原生交互重叠。）
 *
 * 2. **换流采集兜底**：勾住 `TTVideoEngine.setVideoID` 记录引擎收到的 vid；
 *    再勾住 `com.ss.ttvideoengine.model.VideoModel` 的全部方法，从返回值里
 *    按「内容」识别 vid 与 http 直链（41.3.0 该类方法名已混淆，按名匹配不可靠），
 *    在同一个模型实例上把两者关联成 vid → URL，写入 [AudioUrlCache]。
 *    播放与预取都会经过这条链路；绑定 JSON 缺失时按本线与宿主媒体缓存兜底。
 *
 * ## 版本适配策略
 * 类名按「未混淆直查 + DexKit 特征兜底」两路定位（见 DexkitBuilder）；绑定方法与
 * 换流模型的方法均按签名/内容匹配而非方法名；定位失败时对应入口整体跳过，
 * 不影响评论区其它交互。
 */
class HCommentAudio : BaseHook() {
    companion object {
        private const val TAG = "HCommentAudio"

        /** 宿主语音数据结构的全名（绑定方法参数、反射取 vid 都基于它） */
        private const val AUDIO_STRUCT_NAME = "com.ss.android.ugc.aweme.comment.model.CommentAudioStruct"

        /** 评论模型（含发出者 user），与语音结构体同属未混淆数据类 */
        private const val COMMENT_MODEL_NAME = "com.ss.android.ugc.aweme.comment.model.Comment"

        /** 语音气泡宿主类全名（40.x 原生列表；强制初始化与重挂使用） */
        private const val AUDIO_CLASS_NAME = "com.ss.android.ugc.aweme.comment.audiocomment.ui.CommentCellAudioView"

        /** TTVideoEngine 换流结果模型（SDK 未混淆；不依赖 DexKit 结果，启动早期即可直查） */
        private const val VIDEO_MODEL_NAME = "com.ss.ttvideoengine.model.VideoModel"

        /** 评论区所在的作品详情页全名（重挂兜底的轮询锚点） */
        private const val DETAIL_ACTIVITY_NAME = "com.ss.android.ugc.aweme.detail.ui.DetailActivity"

        /** 视为长按的最短停留时间，沿用系统阈值（默认 400ms），与项目其它长按逻辑一致 */
        private val LONG_PRESS_TIME = ViewConfiguration.getLongPressTimeout()

        /** 语音气泡方法 hooks 是否已挂载（进程级幂等；xpler 在父类构造阶段回调 onInit，
         *  实例字段此时尚未初始化，因此幂等标志必须放在 companion） */
        private val view_hooks_mounted = java.util.concurrent.atomic.AtomicBoolean(false)

        /** 2 秒补扫 ticker 是否已启动（进程级幂等；onInit 在父类构造期被调，不能依赖实例字段） */
        private val sweep_ticker_started = java.util.concurrent.atomic.AtomicBoolean(false)

        /** AudioPlayer 引擎实例（语音播放器）：下载时可查 getCurrentPlayPath 直取宿主缓存文件；
         *  hook 回调线程写入、下载路径读取，标 @Volatile 保证跨线程可见 */
        @Volatile
        private var audio_player_engine: java.lang.ref.WeakReference<Any>? = null
    }

    private val config get() = ConfigV1.get()

    // 注意：xpler 的 HookEntity 在父类构造阶段就回调 onInit()，此时子类实例字段尚未完成
    // 初始化（WeakHashMap 等引用都是 null）。因此 onInit 及其直接调用链中只允许访问
    // companion 静态字段；以下集合仅在 hook / 扫描回调（构造完成后）使用，才可安全保留为实例字段。

    /** 语音气泡 → vid（WeakHashMap：View 被回收后映射自动消失） */
    private val audioVids = WeakHashMap<View, String>()

    /** 语音气泡 → 下载徽章（每气泡独立图标；单元格内多图标共存） */
    private val icon_by_bubble = WeakHashMap<View, VoiceDownloadIconView>()

    /** 气泡 → 对齐动作：滚动/补扫时统一刷新，保证图标始终贴在气泡右缘 */
    private val icon_align_by_bubble = WeakHashMap<View, () -> Unit>()

    private fun align_all_icons() {
        icon_align_by_bubble.values.toList().forEach { runCatching { it() } }
    }

    /** 长按手势的 DOWN 记录 */
    private class DownInfo(val time: Long, val x: Float, val y: Float)
    private val downInfos = WeakHashMap<View, DownInfo>()

    /** 换流模型实例 → 该实例上最新出现的 vid 候选 */
    private val modelVids = WeakHashMap<Any, String>()

    override fun setTargetClass(): Class<*> {
        // 语音下载归属「表情包/评论区媒体保存」开关；开关关闭时整体跳过
        val enabled = runCatching { config.isEmojiDownload }.getOrDefault(false)
        // 优先按类名直查：该类在 41.x 未混淆，直查无需等待 DexKit 扫描，
        // 让语音下载与评论图片/实况一样在启动早期就能用；DexKit 结果仅作兜底。
        val audioClazz = runCatching { lparam.findClass(AUDIO_CLASS_NAME) }.getOrNull()
            ?: DexkitBuilder.commentCellAudioViewClazz
        // 启动诊断日志：Android 17 等新环境下 HookEntity 会对 NoneHook 静默跳过 onInit，
        // 没有这条日志很难区分「开关关闭」与「类定位失败」。
        io.github.xpler.xapi.XposedBridge.log(
            "[HCommentAudio] setTargetClass enabled=$enabled, audioClazz=${audioClazz?.name}",
        )
        if (!enabled) return NoneHook::class.java
        // 目标类定位失败（未来版本类名迁移）仅跳过气泡 hook，
        // 地址采集不依赖它，由 onInit 内部继续兜底
        return audioClazz ?: NoneHook::class.java
    }

    override fun onInit() {
        KLogCat.tagI(TAG, "语音下载已注册, target=${targetClass.name}")
        XplerLog.i("[HCommentAudio] 语音下载已注册, target=${targetClass.name}")
        install_url_collector()
        if (targetClass != NoneHook::class.java) {
            install_view_hooks()
        }
        install_detail_launch_retry()
        start_bubble_sweep_ticker()
    }

    /**
     * 周期性扫描当前窗口，为所有可见语音气泡补挂下载按钮。
     *
     * 宿主评论区可能在多种 Activity / 底部弹层中打开，且滚动时不一定触发
     * decor 布局；只靠 bind hook + 布局监听会漏挂（徽章时有时无）。
     * 这里每 2 秒扫一次当前前台窗口，发现没有按钮的气泡立即补上。
     */
    private fun start_bubble_sweep_ticker() {
        if (!sweep_ticker_started.compareAndSet(false, true)) return
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                runCatching {
                    val activity = com.freegang.ktutils.app.KActivityUtils.getActiveActivity()
                    val decor = activity?.window?.decorView
                    if (decor != null) {
                        sweep_bare_bubbles(decor)
                        align_all_icons()
                    }
                }.onFailure { XplerLog.e(it) }
                handler.postDelayed(this, 2000L)
            }
        }
        handler.postDelayed(tick, 1000L)
    }


    // ---------------------------------------------------------------- //
    //  地址采集：vid → 直链
    // ---------------------------------------------------------------- //

    private fun install_url_collector() {
        // ① 引擎收到的 vid：TTVideoEngine.setVideoID(String)（SDK 未混淆，方法名稳定；
        //    兼容 setVideoId 变体），先记入白名单，供 VideoModel 端做候选准入。
        val engineClazz = runCatching {
            lparam.findClass("com.ss.ttvideoengine.TTVideoEngine")
        }.getOrNull()
        if (engineClazz == null) {
            KLogCat.tagW(TAG, "TTVideoEngine 未找到, 语音地址采集降级")
            return
        }
        // a) AudioPlayer 实例捕获：41.3.0 语音由 tag 为 "AudioPlayer" 的引擎实例播放，
        //    直链经 TTNet DataLoader 原生通道进入（Java 层拿不到 http URL），
        //    下载时在该实例上查 getCurrentPlayPath 可直取宿主缓存文件（.mdl 即完整音频）。
        runCatching {
            val setTag = engineClazz.declaredMethods.firstOrNull {
                it.name == "setTag" && it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java
            }
            if (setTag != null) {
                lparam.hookClass(engineClazz).method(setTag) {
                    onBefore {
                        hookBlockRunning(this) {
                            if (args.firstOrNull() == "AudioPlayer") {
                                val instance = thisObject ?: return@hookBlockRunning
                                audio_player_engine = java.lang.ref.WeakReference(instance)
                                KLogCat.tagI(TAG, "已捕获 AudioPlayer 引擎实例")
                            }
                        }.onFailure { XplerLog.e(it) }
                    }
                }
            }
        }.onFailure { XplerLog.e(it) }

        // b) String 首参方法全量挂载（含 setVideoID / setDirectURL / setLocalURL 全部重载）：
        //    http 参数按点播窗口归属（老版本换流路径），其余记入 vid 白名单。
        val engine_methods = engineClazz.declaredMethods.filter {
            it.parameterTypes.firstOrNull() == String::class.java
        }
        for (target in engine_methods) {
            runCatching {
                lparam.hookClass(engineClazz).method(target) {
                    onBefore {
                        hookBlockRunning(this) {
                            val text = args.firstOrNull() as? String ?: return@hookBlockRunning
                            if (text.startsWith("http")) {
                                AudioUrlCache.putUrlForPending(text)
                            } else {
                                AudioUrlCache.noteVid(text)
                            }
                        }.onFailure { XplerLog.e(it) }
                    }
                }
            }.onFailure { XplerLog.e(it) }
        }
        KLogCat.tagI(TAG, "引擎 hook 挂载数=${engine_methods.size}")

        // c) 点播路径记录：AudioPlayer 引擎 start/play 后查 getCurrentPlayPath，
        //    归属到当前点播的 vid（播放文件即宿主 cachev2 下的缓存，可直接复制保存）。
        runCatching {
            val start_methods = engineClazz.declaredMethods.filter {
                it.name in setOf("start", "play", "prepare") && it.parameterTypes.isEmpty()
            }
            for (target in start_methods) {
                runCatching {
                    lparam.hookClass(engineClazz).method(target) {
                        onBefore {
                            hookBlockRunning(this) {
                                val vid = AudioUrlCache.peekPendingVid() ?: return@hookBlockRunning
                                val engine = thisObject ?: return@hookBlockRunning
                                // 只认 AudioPlayer 实例：feed 视频引擎的 start 不能污染映射
                                if (engine !== audio_player_engine?.get()) return@hookBlockRunning
                                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                                handler.postDelayed({
                                    runCatching {
                                        val path = engine.javaClass
                                            .getMethod("getCurrentPlayPath")
                                            .invoke(engine) as? String
                                        path ?: return@runCatching
                                        val file = java.io.File(path)
                                        if (file.exists() && file.length() > 1024) {
                                            AudioUrlCache.putFilePath(vid, path)
                                        }
                                    }
                                }, 800L)
                            }.onFailure { XplerLog.e(it) }
                        }
                    }
                }.onFailure { XplerLog.e(it) }
            }
        }.onFailure { XplerLog.e(it) }

        // 媒体层兜底：老版本评论语音走 MediaPlayer 时在此捕获直链，按「最近点播的 vid」归属。
        runCatching {
            val mediaPlayer = android.media.MediaPlayer::class.java
            for (target in mediaPlayer.declaredMethods.filter { it.name == "setDataSource" }) {
                runCatching {
                    target.isAccessible = true
                    io.github.xpler.core.methodHook(target) {
                        onBefore {
                            hookBlockRunning(this) {
                                val text = when (val arg = args.firstOrNull()) {
                                    is String -> arg
                                    is android.net.Uri -> arg.toString()
                                    else -> null
                                } ?: return@hookBlockRunning
                                if (AudioUrlCache.putUrlForPending(text)) {
                                    XplerLog.i("[HCommentAudio] 媒体层捕获语音直链")
                                }
                            }.onFailure { XplerLog.e(it) }
                        }
                    }
                }.onFailure { XplerLog.e(it) }
            }
        }.onFailure { XplerLog.e(it) }

        // ② 换流结果：VideoModel 的方法名在 41.3.0 已混淆（LIZ/LJFF 等），改为 hook 全部
        //    方法、按返回值内容识别；vid 与 URL 通常在同一个模型实例上先后出现，天然抗并发。
        //    SDK 类未混淆，按类名直查即可，不再等待 DexKit 扫描结果。
        val videoModelClazz = runCatching { lparam.findClass(VIDEO_MODEL_NAME) }.getOrNull()
            ?: DexkitBuilder.videoModelClazz
        if (videoModelClazz == null) {
            KLogCat.tagW(TAG, "VideoModel 未找到, 语音地址采集降级")
            return
        }
        // 逐方法独立挂载：单个方法 hook 失败不中断其它方法（某些引擎环境下
        // 已被内联/编译过的方法会挂载异常，不能让整批静默失效）
        var hooked = 0
        for (target in videoModelClazz.declaredMethods) {
            if (java.lang.reflect.Modifier.isAbstract(target.modifiers)) continue
            runCatching {
                target.isAccessible = true
                io.github.xpler.core.methodHook(target) {
                    onAfter {
                        hookBlockRunning(this) {
                            val value = result as? String ?: return@hookBlockRunning
                            if (value.isEmpty()) return@hookBlockRunning
                            val model = thisObject ?: return@hookBlockRunning

                            if (value.startsWith("http")) {
                                // 直链：与该模型此前记录的 vid 关联
                                val vid = modelVids[model] ?: return@hookBlockRunning
                                AudioUrlCache.putUrl(vid, value)
                            } else if (AudioUrlCache.bindModelVid(value)) {
                                // vid 候选（getVideoID 等的返回值），绑定到当前模型实例
                                modelVids[model] = value
                            }
                        }.onFailure { XplerLog.e(it) }
                    }
                }
                hooked++
            }.onFailure {
                XplerLog.e(it)
            }
        }
        XplerLog.i("[HCommentAudio] VideoModel hooks 挂载数=$hooked")
    }

    /** 已挂全局布局扫描的窗口 decor（弱引用，随 Activity 销毁自动释放） */
    private val swept_decors =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())

    /** 扫描节流：布局风暴（滚动/动画）下避免每帧全树遍历 */
    private var last_sweep_at = 0L

    /**
     * 挂全局布局扫描锚点。
     *
     * 评论面板可能在 Hook 挂载前就已打开（气泡已绑定、bind 不会再触发），
     * 这里在首个「挂载后绑定」的气泡上锚定 decor，此后窗口内任何布局变化
     * （滚动/动画/键盘）都会补扫「已绑定 vid 但没有图标」的气泡。
     */
    private fun ensure_bubble_sweep(view: View) {
        arm_bubble_sweep(view.rootView)
    }

    /** 在窗口 decor 上锚定补扫监听（幂等：同一 decor 只挂一次） */
    private fun arm_bubble_sweep(decor: View): Boolean {
        if (!swept_decors.add(decor)) return false
        val sweep = {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - last_sweep_at >= 300) {
                last_sweep_at = now
                sweep_bare_bubbles(decor)
            }
        }
        decor.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sweep() }
        // 评论列表滚动时时序上不会触发 decor 布局，必须监听滚动，
        // 否则新进入视口的语音气泡不会补挂下载按钮（时有时无的根因之一）。
        decor.viewTreeObserver.addOnScrollChangedListener {
            sweep()
            align_all_icons()
        }
        return true
    }

    /** 遍历窗口视图树，给「没有下载徽章」的语音气泡补齐绑定与图标 */
    private fun sweep_bare_bubbles(root: View) {
        runCatching {
            try_attach_bare_bubble(root)
            if (root is ViewGroup) {
                for (index in 0 until root.childCount) {
                    sweep_bare_bubbles(root.getChildAt(index))
                }
            }
        }
    }

    /**
     * 补齐单个裸气泡的 vid 与徽章。
     *
     * vid 三级来源：bind hook 已记录 → 视图对象图 BFS → 评论模型的
     * `commentAudio` 直取字段（41.x 的 Comment 直接持有语音结构体，
     * 部分回复单元格外层字段树 BFS 不可达，但 Comment 必达）。
     * 全部失败时安排延迟重试：宿主可能尚未把数据绑到该单元格。
     */
    private fun try_attach_bare_bubble(root: View): Boolean {
        if (root.javaClass.name != AUDIO_CLASS_NAME) return false
        if (root.findViewWithTag<VoiceDownloadIconView>(VoiceDownloadIconView.viewTag) != null) return true

        val audio = find_comment_audio(root)
        val vid = audioVids[root]
            ?: audio?.let { read_vid(it) }
            ?: find_struct_via_comment_ancestors(root)?.let { read_vid(it) }

        if (vid != null) {
            audioVids[root] = vid
            if (audio != null) cache_struct_url(vid, audio)
        }
        // 图标与 vid 解耦：每个语音气泡先挂下载按钮，点击时再解析 vid/直链。
        // 旧逻辑拿不到 vid 就不挂图标，导致部分气泡永远没有按钮（时有时无）。
        attach_download_icon(root)
        return true
    }

    /** 同一气泡最多重试 3 次（1.5s/3s/4.5s 递增间隔），覆盖宿主延迟填数 */
    private val sweep_retries = java.util.WeakHashMap<View, Int>()

    private fun schedule_bare_bubble_retry(view: View) {
        if (view.findViewWithTag<VoiceDownloadIconView>(VoiceDownloadIconView.viewTag) != null) return
        val count = sweep_retries[view] ?: 0
        if (count >= 5) return
        sweep_retries[view] = count + 1
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            runCatching {
                if (view.isAttachedToWindow) {
                    if (!try_attach_bare_bubble(view)) {
                        // 仍失败：再走一轮窗口扫描（Comment 兜底 + 重试调度）
                        sweep_bare_bubbles(view.rootView)
                    }
                }
            }
        }, 1500L * (count + 1))
    }

    /** BFS 查找评论模型（`Comment`，含 user 与 commentAudio 直取字段） */
    private fun find_comment_audio_model(root: Any): Any? {
        return find_by_exact_class(root, COMMENT_MODEL_NAME)
    }

    /** BFS 收集全部命中类名的对象（上限 [cap]，防大对象图拖垮） */
    private fun find_all_by_exact_class(root: Any, className: String, out: MutableList<Any>, cap: Int) {
        val queue = ArrayDeque<Any>()
        val seen: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        queue.addLast(root)
        var round = 0
        while (queue.isNotEmpty() && round < 9 && out.size < cap) {
            repeat(queue.size) {
                val obj = queue.removeFirst()
                if (!seen.add(obj)) return@repeat
                if (obj.javaClass.name == className && out.size < cap) out.add(obj)
                val values: List<Any?> = when (obj) {
                    is Map<*, *> -> obj.values.take(32)
                    is Collection<*> -> obj.take(32)
                    else -> obj.javaClass.declaredFields
                        .take(64)
                        .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
                        .mapNotNull { field ->
                            runCatching {
                                field.isAccessible = true
                                field.get(obj)
                            }.getOrNull()
                        }
                }
                for (value in values) {
                    if (value == null) continue
                    val isLeaf = value is String || value is Number || value is Boolean ||
                        value is View || value is android.content.Context
                    if (!isLeaf && seen.size < 512) queue.addLast(value)
                }
            }
            round++
        }
    }

    /**
     * 沿气泡的父容器链向上找评论单元格，再取其 `Comment.commentAudio` 直取字段。
     *
     * 气泡自身字段树 BFS 不可达结构体时（部分回复单元格外层不暴露数据源），
     * 这条路径是确定性的：评论模型必达，且 `commentAudio` 是未混淆的直取字段。
     */
    private fun find_struct_via_comment_ancestors(root: View): Any? {
        var hop = root.parent as? ViewGroup
        var closerToBubble: View? = null
        var hopCount = 0
        while (hop != null && hopCount < 7) {
            val ancestor: ViewGroup = hop

            // —— 结构化路径：评论列表是 RecyclerView，单元格数据在 Adapter/ViewHolder 上
            //    （视图字段树不持有）。气泡所属 cell = RecyclerView 的直接子 View。
            if (ancestor.javaClass.simpleName == "CommentRecyclerView" && closerToBubble != null) {
                val struct = struct_from_recycler_child(ancestor, closerToBubble)
                if (struct != null) return struct
            }

            val comment = runCatching { find_by_exact_class(ancestor, COMMENT_MODEL_NAME) }.getOrNull()
            if (comment != null) {
                val struct = runCatching {
                    comment.javaClass.declaredFields
                        .filter { it.type.name == AUDIO_STRUCT_NAME }
                        .mapNotNull { field ->
                            runCatching {
                                field.isAccessible = true
                                field.get(comment)
                            }.getOrNull()
                        }
                        .firstOrNull()
                }.getOrNull()
                if (struct != null) return struct
            }
            closerToBubble = ancestor
            hop = ancestor.parent as? ViewGroup
            hopCount++
        }
        return null
    }

    /**
     * RecyclerView 路径：cell → ViewHolder → getItem()（Adapter 绑定的评论模型）
     * → `commentAudio` 直取字段 → 语音结构体。
     */
    private fun struct_from_recycler_child(recycler: ViewGroup, cell: View): Any? {
        return runCatching {
            val getChildViewHolder = runCatching {
                var c: Class<*>? = recycler.javaClass
                var method: java.lang.reflect.Method? = null
                while (c != null && method == null) {
                    method = c.declaredMethods.firstOrNull { it.name == "getChildViewHolder" }
                    c = c.superclass
                }
                method
            }.getOrNull() ?: return null
            getChildViewHolder.isAccessible = true
            val holder = getChildViewHolder.invoke(recycler, cell) ?: return null
            // ViewHolder.getItem() 返回 Adapter 绑定的数据模型
            val item = holder.javaClass.methods
                .firstOrNull { it.name == "getItem" && it.parameterTypes.isEmpty() }
                ?.invoke(holder)
                ?: return null
            // 评论模型（自身或字段）→ commentAudio
            val candidates = buildList {
                add(item)
                item.javaClass.declaredFields
                    .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type != String::class.java }
                    .forEach { f ->
                        runCatching {
                            f.isAccessible = true
                            f.get(item)?.let { add(it) }
                        }
                    }
            }
            candidates.firstOrNull { it.javaClass.name == COMMENT_MODEL_NAME }?.let { comment ->
                comment.javaClass.declaredFields
                    .filter { it.type.name == AUDIO_STRUCT_NAME }
                    .mapNotNull { field ->
                        runCatching {
                            field.isAccessible = true
                            field.get(comment)
                        }.getOrNull()
                    }
                    .firstOrNull()
            }
        }.getOrNull()
    }

    // ---------------------------------------------------------------- //
    //  气泡绑定 / 下载徽章 / 长按直接下载
    // ---------------------------------------------------------------- //

    private fun install_view_hooks() {
        // 逐方法独立挂载：单个方法 hook 失败（如引擎对已编译方法的限制）不中断其它方法；
        // 挂载计数写入 LSPosed 日志，便于在宿主日志被接管的环境下确认挂载情况
        var hooked = 0
        for (target in targetClass.declaredMethods) {
            if (java.lang.reflect.Modifier.isAbstract(target.modifiers)) continue
            runCatching {
                target.isAccessible = true
                io.github.xpler.core.methodHook(target) {
                    onBefore {
                        hookBlockRunning(this) {
                            // 只处理触摸分发方法；目标类若未覆写该方法（老版本结构差异），
                            // 长按入口自然缺失，图标点击仍然可用
                            if (method.name != "dispatchTouchEvent") return@hookBlockRunning
                            val motion = args.firstOrNull() as? MotionEvent ?: return@hookBlockRunning
                            val view = thisObject as? View ?: return@hookBlockRunning
                            handle_touch(this, view, motion)
                        }.onFailure { XplerLog.e(it) }
                    }
                    onAfter {
                        hookBlockRunning(this) {
                            val view = thisObject as? View ?: return@hookBlockRunning

                            // 从本次方法参数里找语音数据（绑定方法签名跨版本可能微调，
                            // 按实例类型扫描比按方法名/参数序号匹配更耐变更）
                            val audio = args.firstOrNull {
                                it?.javaClass?.name == AUDIO_STRUCT_NAME
                            } ?: return@hookBlockRunning
                            val vid = read_vid(audio) ?: return@hookBlockRunning

                            audioVids[view] = vid
                            // 41.x 的语音数据自带 VOD 换流结果 JSON（video_list.main_url 直链），
                            // 绑定即缓存，无需先播放。
                            cache_struct_url(vid, audio)
                            KLogCat.tagI(TAG, "语音已绑定 vid=$vid")
                            XplerLog.i("[HCommentAudio] 语音已绑定 vid=$vid")
                            attach_download_icon(view)
                            ensure_bubble_sweep(view)
                        }.onFailure { XplerLog.e(it) }
                    }
                }
                hooked++
            }.onFailure {
                XplerLog.e(it)
            }
        }
        XplerLog.i("[HCommentAudio] 语音气泡 hooks 挂载数=$hooked")
        view_hooks_mounted.set(true)

        // 挂载完成即扫描：评论面板可能先于挂载打开（气泡已绑定但没赶上 hook
        // 时序，bind 不会再触发）。延迟 1s 等当前面板布局稳定后补挂图标，
        // 同时锚定 decor，此后窗口内任何布局变化都会持续补扫。
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            runCatching {
                // 不能只认 DetailActivity：41.4.0 的评论区可能在
                // DetailActivity / UltraDetailActivity / FlowPageActivity 等
                // 多种宿主页面中打开，限定类名会导致补扫永远不启动。
                val activity = com.freegang.ktutils.app.KActivityUtils.getActiveActivity()
                    ?: return@runCatching
                val decor = activity.window?.decorView ?: return@runCatching
                arm_bubble_sweep(decor)
                sweep_bare_bubbles(decor)
            }.onFailure { XplerLog.e(it) }
        }, 1000)
    }

    /** 反查当前前台的作品详情页（ActivityThread 优先，WindowManagerGlobal 兜底） */
    private fun find_resumed_detail_activity(): Activity? {
        val byActivityThread = runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val thread = atClass.getMethod("currentActivityThread").invoke(null)
            val activitiesField = atClass.getDeclaredField("mActivities").apply { isAccessible = true }
            val records = activitiesField.get(thread) as? Map<*, *>
            records?.values?.firstNotNullOfOrNull { record ->
                record ?: return@firstNotNullOfOrNull null
                val recordClass = record.javaClass
                val activity = recordClass.getDeclaredField("activity")
                    .apply { isAccessible = true }
                    .get(record) as? Activity
                    ?: return@firstNotNullOfOrNull null
                if (activity.javaClass.name != DETAIL_ACTIVITY_NAME) return@firstNotNullOfOrNull null
                val paused = runCatching {
                    recordClass.getDeclaredField("paused")
                        .apply { isAccessible = true }
                        .getBoolean(record)
                }.getOrDefault(false)
                activity.takeIf { !paused && !it.isFinishing && !it.isDestroyed }
            }
        }.getOrNull()
        if (byActivityThread != null) return byActivityThread

        return runCatching {
            val wmg = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getInstance").invoke(null)
            val views = wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }
                .get(wmg) as? List<*>
            views?.firstNotNullOfOrNull { root ->
                val context = (root as? View)?.context ?: return@firstNotNullOfOrNull null
                var act: Activity? = null
                var ctx: android.content.Context = context
                var hops = 0
                while (ctx is android.content.ContextWrapper && hops < 8) {
                    if (ctx is Activity) { act = ctx; break }
                    ctx = ctx.baseContext
                    hops++
                }
                act?.takeIf { it.javaClass.name == DETAIL_ACTIVITY_NAME && !it.isFinishing }
            }
        }.getOrNull()
    }


    /**
     * 语音气泡触摸逻辑（41.3.0 dispatchTouchEvent hook 与 41.4.0 OnTouchListener
     * 两条接入路径共用）；返回 true 表示本次触摸已被消费（长按已触发下载）。
     *
     * DOWN 记录，UP 时按系统长按阈值 + 触摸位移过滤滚动/进度拖动；命中后消费
     * 事件，避免原生长按菜单同时弹出；轻点（非长按）记录点播 vid 供直链归属。
     */
    private fun handle_voice_touch(view: View, motion: MotionEvent): Boolean {
        when (motion.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downInfos[view] = DownInfo(System.currentTimeMillis(), motion.rawX, motion.rawY)
            }
            MotionEvent.ACTION_UP -> {
                val down = downInfos.remove(view) ?: return false
                val elapsed = System.currentTimeMillis() - down.time
                val slop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
                val dx = Math.abs(motion.rawX - down.x)
                val dy = Math.abs(motion.rawY - down.y)
                if (elapsed < LONG_PRESS_TIME || dx > slop || dy > slop) {
                    // 轻点 = 原生播放：记下 vid，点播窗口内的直链/缓存归属它
                    if (elapsed < LONG_PRESS_TIME && dx <= slop && dy <= slop) {
                        AudioUrlCache.markPlayRequest(audioVids[view])
                    }
                    return false
                }

                val vid = audioVids[view]
                if (vid == null) {
                    // 数据未就绪（如刚复用的气泡），放行原生行为
                    return false
                }
                XplerLog.i("[HCommentAudio] 长按下载触发 vid=$vid")
                start_download(view, vid)
                return true
            }
            MotionEvent.ACTION_CANCEL -> downInfos.remove(view)
        }
        return false
    }

    /** dispatchTouchEvent hook 入口（41.3.0 等覆写了该方法的版本） */
    private fun handle_touch(params: MethodParam, view: View, motion: MotionEvent) {
        when (motion.actionMasked) {
            MotionEvent.ACTION_DOWN -> handle_voice_touch(view, motion)
            MotionEvent.ACTION_UP -> {
                if (handle_voice_touch(view, motion)) {
                    // 消费本次分发：下载是长按手势的专属响应，原生长按菜单不再弹出
                    params.setResult(true)
                }
            }
            MotionEvent.ACTION_CANCEL -> handle_voice_touch(view, motion)
        }
    }

    /** 反射读取语音数据里的 vid：优先 getter（41.x 未混淆），退回扫描声明字段 */
    private fun read_vid(audio: Any): String? {
        val byGetter = runCatching {
            audio.javaClass.getMethod("getVid").invoke(audio) as? String
        }.getOrNull()
        if (!byGetter.isNullOrBlank()) return byGetter

        // 字段名被混淆（a/b/d/g/i）时，按内容挑：形如 v0d00... 的长字母数字串
        for (field in audio.javaClass.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
            if (field.type != String::class.java) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(audio) as? String
            }.getOrNull() ?: continue
            if (AudioUrlCache.looksLikeVid(value)) return value
        }

        // 老版本可能是普通字段：沿继承链找名为「vid」的声明字段
        var type: Class<*>? = audio.javaClass
        while (type != null && type != Any::class.java) {
            val field = runCatching { type!!.getDeclaredField("vid") }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return runCatching { field.get(audio) as? String }.getOrNull()
            }
            type = type!!.superclass
        }
        return null
    }

    /**
     * 解析语音数据自带的换流结果并缓存直链。
     *
     * 41.3.0 起服务端在评论数据里直接下发 VOD 换流 JSON（字段形态：
     * \`{"status":10,...,"video_id":"v0d43...","video_list":[{"main_url":"https://...",
     * "backup_url":"https://...","video_meta":{"vtype":"m4a",...}}]}\`），
     * **绑定即有，无需先播放**。老版本无此 JSON 时保持空缓存，走原「先播放」链路。
     */
    private fun cache_struct_url(vid: String, audio: Any) {
        val content = runCatching {
            audio.javaClass.declaredFields
                .filter { it.type == String::class.java && !java.lang.reflect.Modifier.isStatic(it.modifiers) }
                .mapNotNull { f ->
                    runCatching {
                        f.isAccessible = true
                        f.get(audio) as? String
                    }.getOrNull()
                }
                .firstOrNull { it.contains("\"video_list\"") }
        }.getOrNull() ?: return

        val url = runCatching {
            val obj = org.json.JSONObject(content)
            val first = obj.optJSONArray("video_list")?.optJSONObject(0)
            first?.optString("main_url")?.takeIf { it.startsWith("http") }
                ?: first?.optString("backup_url")?.takeIf { it.startsWith("http") }
        }.getOrNull() ?: return

        AudioUrlCache.putUrl(vid, url)
        XplerLog.i("[HCommentAudio] 换流直链已缓存 vid=$vid")
    }

    /**
     * 在每个语音气泡右侧注入下载按钮。
     *
     * 关键点：图标挂在气泡的**父容器（评论单元格）**里，而不是评论面板外壳。
     * 单元格会随 RecyclerView 滚动/复用一起移动，所以图标天然跟随气泡，
     * 不再需要监听滚动去同步坐标；也不会因为挂到列表外壳而“位置固定不动”。
     * 图标带独立 id，宿主 ConstraintSet.clone 不会崩溃；被宿主差分刷新移除后，
     * 周期补扫（start_bubble_sweep_ticker）会重新补挂。
     */
    private fun attach_download_icon(view: View) {
        // 已存在且仍在视图树里才跳过；宿主重建单元格后旧图标会脱离视图树，
        // 必须重新注入，否则会出现「时而有时而无」。
        val previous = icon_by_bubble[view]
        if (previous != null) {
            if (previous.parent != null) return
            icon_by_bubble.remove(view)
        }
        if (view.findViewWithTag<VoiceDownloadIconView>(VoiceDownloadIconView.viewTag) != null) return

        val host = view.parent as? ViewGroup ?: return
        // 不能直接挂进 RecyclerView（无 ViewHolder 子 View 会在布局时崩溃）
        if (host.javaClass.name == "androidx.recyclerview.widget.RecyclerView") return

        val icon = VoiceDownloadIconView(view.context)
        val margin = VoiceDownloadIconView.ICON_MARGIN_DP.dip2px()
        runCatching {
            host.addView(icon)
        }.onFailure {
            XplerLog.i("[HCommentAudio] 图标注入失败: ${it.message}")
            return
        }
        icon_by_bubble[view] = icon

        // 气泡被回收/移出窗口时同步移除图标，避免单元格复用给普通文字评论后
        // 残留一个“下载按钮”（截图里文字评论下方出现图标的根因）。
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewDetachedFromWindow(v: View) {
                icon_align_by_bubble.remove(v)
                val stale = icon_by_bubble.remove(v) ?: return
                runCatching { (stale.parent as? ViewGroup)?.removeView(stale) }
            }

            override fun onViewAttachedToWindow(v: View) = Unit
        })

        // 定位到气泡右缘：icon 是单元格的子 View，随单元格一起滚动。
        // 用 icon.left/top 抵消宿主给它的初始布局位置，避免坐标叠加。
        val align: () -> Unit = {
            runCatching {
                if (!view.isAttachedToWindow || !icon.isAttachedToWindow) return@runCatching
                // 只给真正可见的气泡显示图标；滚出屏幕/被回收的单元格隐藏，
                // 避免图标残留在列表边缘（截图里左侧游离的下载按钮）。
                val visibleRect = android.graphics.Rect()
                val visible = view.isShown && view.getGlobalVisibleRect(visibleRect) &&
                    visibleRect.height() > 8
                if (!visible) {
                    icon.visibility = View.INVISIBLE
                    return@runCatching
                }
                icon.visibility = View.VISIBLE

                val bubbleLoc = IntArray(2)
                view.getLocationInWindow(bubbleLoc)
                val hostLoc = IntArray(2)
                host.getLocationInWindow(hostLoc)
                icon.x = (bubbleLoc[0] + view.width + margin - hostLoc[0] - icon.left).toFloat()
                icon.y = (bubbleLoc[1] + view.height / 2f - icon.height / 2f - hostLoc[1] - icon.top).toFloat()
            }
            Unit
        }
        icon_align_by_bubble[view] = align
        icon.visibility = View.INVISIBLE
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> align() }
        icon.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> align() }
        host.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> align() }
        icon.post { align() }

        icon.setOnClickListener {
            // 点击时再解析 vid：部分版本绑定阶段拿不到 CommentAudioStruct，
            // 但点击时对象图/祖先模型已经可用。
            val vid = audioVids[view]
                ?: find_comment_audio(view)?.let { read_vid(it) }
                ?: find_struct_via_comment_ancestors(view)?.let { read_vid(it) }
            if (vid == null) {
                runCatching { showToast(view.context, "请先播放语音") }
                return@setOnClickListener
            }
            audioVids[view] = vid
            XplerLog.i("[HCommentAudio] 图标点击下载 vid=$vid")
            start_download(view, vid)
        }

        // 长按直接下载的第二条接入路径：41.4.0 的 CommentCellAudioView 未覆写
        // dispatchTouchEvent，触摸 hook 不触发；以 OnTouchListener 链式接入
        //（保留宿主原监听），长按气泡本体即可下载。
        runCatching {
            val getListener = View::class.java.getDeclaredMethod("getOnTouchListener")
                .apply { isAccessible = true }
            val hostListener = getListener.invoke(view) as? View.OnTouchListener
            view.setOnTouchListener { v, event ->
                val consumed = runCatching { handle_voice_touch(view, event) }.getOrDefault(false)
                val upstream = runCatching { hostListener?.onTouch(v, event) }.getOrDefault(false) == true
                consumed || upstream
            }
        }.onFailure {
            XplerLog.i("[HCommentAudio] OnTouchListener 接入失败（长按直下降级）: ${it.message}")
        }
        KLogCat.tagI(TAG, "下载图标已注入")
        XplerLog.i("[HCommentAudio] 下载图标已注入")
    }

    private fun find_first_by_type_suffix(root: Any, suffix: String): Any? {
        val queue = ArrayDeque<Any>()
        val seen: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        queue.addLast(root)
        var inspected = 0
        while (queue.isNotEmpty() && inspected < 128) {
            val obj = queue.removeFirst()
            if (!seen.add(obj)) continue
            inspected++
            for (field in obj.javaClass.declaredFields.take(48)) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                field.isAccessible = true
                val value = runCatching { field.get(obj) }.getOrNull() ?: continue
                if (value.javaClass.name.endsWith(suffix)) return value
                val isLeaf = value is String || value is Number || value is Boolean ||
                    value is View || value is android.content.Context ||
                    value is Collection<*> || value is Map<*, *>
                if (!isLeaf && seen.size < 96) queue.addLast(value)
            }
        }
        return null
    }

    /**
     * 从任意对象出发广度优先下钻，找到评论语音数据（CommentAudioStruct）。
     *
     * 注意：PanelModel 的条目实际存放在 `Map<Presenter, ChannelModel>` 与 `List` 中，
     * 旧实现把集合整体当叶子跳过，导致永远找不到 CommentAudioStruct；
     * 这里展开集合元素（限量），同时对字段值按目标类型直接短路。
     */
    private fun find_comment_audio(root: Any): Any? {
        return find_by_exact_class(root, AUDIO_STRUCT_NAME)
    }

    /** 广度优先下钻对象图，返回首个运行时类名完全匹配的对象（限 5 轮 / 256 节点） */
    private fun find_by_exact_class(root: Any, className: String): Any? {
        if (root.javaClass.name == className) return root

        val queue = ArrayDeque<Any>()
        val seen: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        queue.addLast(root)
        var round = 0
        while (queue.isNotEmpty() && round < 9) {
            repeat(queue.size) {
                val obj = queue.removeFirst()
                if (!seen.add(obj)) return@repeat

                // 集合/Map 展开其元素；普通对象展开声明字段
                val values: List<Any?> = when (obj) {
                    is Map<*, *> -> obj.values.take(32)
                    is Collection<*> -> obj.take(32)
                    else -> obj.javaClass.declaredFields
                        .take(64)
                        .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
                        .mapNotNull { field ->
                            runCatching {
                                field.isAccessible = true
                                field.get(obj)
                            }.getOrNull()
                        }
                }

                for (value in values) {
                    if (value == null) continue
                    if (value.javaClass.name == className) return value
                    val isLeaf = value is String || value is Number || value is Boolean ||
                        value is View || value is android.content.Context
                    if (!isLeaf && seen.size < 512) queue.addLast(value)
                }
            }
            round++
        }
        return null
    }

    /**
     * 解析语音评论的发出者昵称：从气泡/抽屉条目出发下钻对象图找到评论模型，
     * 取其 user 字段（`profile.model.User`，未混淆）的 nickname，退回 uniqueId / shortId。
     */
    private fun resolve_author_nickname(root: Any, targetVid: String? = null): String? {
        // 收集可达的全部评论实例；指定 vid 时按 commentAudio.vid 精确匹配——
        // 面板里第一个可达的 Comment 可能是其它评论（如置顶/相邻评论），
        // 直接取首个会把文件名归到错误作者
        val comment = runCatching {
            val found = mutableListOf<Any>()
            find_all_by_exact_class(root, COMMENT_MODEL_NAME, found, cap = 24)
            if (targetVid == null) {
                found.firstOrNull()
            } else {
                // 严格归属：只认 commentAudio.vid 与目标一致的评论；
                // 匹配不上宁可返回 null（文件名退回纯时间戳），
                // 也绝不把别人的昵称张冠李戴
                found.firstOrNull { candidate ->
                    runCatching {
                        candidate.javaClass.declaredFields
                            .filter { it.type.name == AUDIO_STRUCT_NAME }
                            .mapNotNull { field ->
                                runCatching {
                                    field.isAccessible = true
                                    field.get(candidate)
                                }.getOrNull()
                            }
                            .firstOrNull()
                    }.getOrNull()?.let { audio -> read_vid(audio) } == targetVid
                }
            }
        }.getOrNull() ?: return null
        val user = runCatching {
            comment.javaClass.declaredFields
                .filter { it.type.name.endsWith("profile.model.User") }
                .mapNotNull { field ->
                    runCatching {
                        field.isAccessible = true
                        field.get(comment)
                    }.getOrNull()
                }
                .firstOrNull()
        }.getOrNull() ?: return null

        // 字段名未混淆（Gson 模型以 JSON 名命名），按优先级取展示名
        val preferences = listOf(
            setOf("nickname", "nick_name"),
            setOf("uniqueId", "unique_id"),
            setOf("shortId", "short_id"),
        )
        for (candidates in preferences) {
            val value = runCatching {
                user.javaClass.declaredFields
                    .filter { it.type == String::class.java && !java.lang.reflect.Modifier.isStatic(it.modifiers) }
                    .filter { it.name in candidates }
                    .mapNotNull { field ->
                        runCatching {
                            field.isAccessible = true
                            field.get(user) as? String
                        }.getOrNull()
                    }
                    .firstOrNull { !it.isNullOrBlank() }
            }.getOrNull()
            if (!value.isNullOrBlank()) return value
        }
        return null
    }

    /** 构建保存文件名：`昵称_voice_<时间戳>`，昵称缺失时退回 `voice_<时间戳>` */
    private fun build_voice_filename(view: View, vid: String, authorHint: String?): String {
        val nickname = (authorHint ?: resolve_author_nickname(view, vid))
            ?.pureFileName
            ?.trim()
            ?.take(24)
            .orEmpty()
        val timestamp = System.currentTimeMillis() / 1000
        return if (nickname.isEmpty()) "voice_$timestamp" else "${nickname}_voice_$timestamp"
    }

    // ---------------------------------------------------------------- //
    //  重挂兜底：作品页启动时补充挂载（引擎覆盖/早期挂载丢失的场景）
    // ---------------------------------------------------------------- //

    private fun install_detail_launch_retry() {
        io.github.fplus.plugin.proxy.v1.PluginBridge.onceActivityLaunched(DETAIL_ACTIVITY_NAME) {
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            // 详情页启动后多轮锚定补扫：徽章与点击下载不依赖 Xposed hook
            // （反射解析 + 视图注入），即使早期 hook 被启动优化窗口冲掉，
            // 该路径仍能秒级提供「气泡右缘徽章 + 点击下载」。
            for (delay in longArrayOf(2000L, 6000L, 12000L, 20000L, 30000L)) {
                handler.postDelayed({
                    runCatching {
                        val act = find_resumed_detail_activity()
                        act?.window?.decorView?.let { decor ->
                            val armed = arm_bubble_sweep(decor)
                        }
                    }.onFailure { XplerLog.e(it) }
                }, delay)
            }
            handler.postDelayed({
                runCatching {
                    // 强制初始化语音气泡类：从「仅加载」提升为「已初始化」
                    Class.forName(AUDIO_CLASS_NAME, true, lparam.classLoader)
                    if (!view_hooks_mounted.get()) {
                        install_view_hooks()
                    }
                }.onFailure { XplerLog.e(it) }
            }, 2000)
        }
    }

    /** 宿主 Application 获取（DouYinMain 初始化时保存的引用） */
    private fun currentApplication(): android.app.Application? {
        return DouYinMain.hostApplication
    }

    /** 触发保存：无缓存地址时短暂等待换流结果，仍未命中则引导先播放一次 */
    private fun start_download(view: View, vid: String, authorHint: String? = null) {
        // 三层解析：直链 → 已记录的本地缓存文件 → 引擎当前播放文件
        val url = AudioUrlCache.getUrl(vid)
        if (url != null) {
            do_download(view, vid, url, authorHint)
            return
        }
        val cached = AudioUrlCache.getFilePath(vid)
        if (cached != null) {
            save_local_file(view, vid, cached)
            return
        }
        // 面板出现通常早于语音换流完成，800ms 后再查一次，覆盖预加载稍晚的场景
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.postDelayed({
            runCatching {
                val retryUrl = AudioUrlCache.getUrl(vid)
                if (retryUrl != null) {
                    do_download(view, vid, retryUrl, authorHint)
                    return@runCatching
                }
                val retryFile = AudioUrlCache.getFilePath(vid)
                    ?: current_play_cache_file()
                    ?: newest_audio_cache_file(vid)
                if (retryFile != null) {
                    save_local_file(view, vid, retryFile)
                    return@runCatching
                }
                XplerLog.i("[HCommentAudio] 缓存未命中, 引导先播放 vid=$vid")
                showToast(view.context, "请先播放一次该语音, 再保存")
            }.onFailure {
                XplerLog.e(it)
                showToast(view.context, "保存语音失败: ${it.message ?: "未知错误"}")
            }
        }, 800L)
    }

    /** 本地缓存直取：宿主已下载完成的语音（.mdl 即完整音频容器）直接复制保存 */
    private fun save_local_file(view: View, vid: String, path: String) {
        XplerLog.i("[HCommentAudio] 本地缓存直取 vid=$vid")
        SaveAudioLogic(this, view.context, "cache:$vid", build_voice_filename(view, vid, null), sourceFile = java.io.File(path))
    }

    /** AudioPlayer 引擎当前播放的缓存文件；限最近 10 分钟内修改，避免取到久远的其它语音 */
    private fun current_play_cache_file(): String? {
        val engine = audio_player_engine?.get() ?: return null
        val path = runCatching {
            engine.javaClass.getMethod("getCurrentPlayPath").invoke(engine) as? String
        }.getOrNull() ?: return null
        val file = java.io.File(path)
        if (!file.exists() || file.length() < 1024) return null
        if (System.currentTimeMillis() - file.lastModified() > 10 * 60_000L) return null
        return path
    }

    /**
     * 宿主媒体缓存直取（41.3.0 终极兜底）。
     *
     * 语音播放完全走 TTNet 原生通道（Java 层拿不到 URL，引擎/播放器方法零回调），
     * 但音频字节首次播放时完整落在 \`cache/cachev2/<32位哈希>.mdl`（内容即 m4a/mp3
     * 容器，复播直接复用不再写盘）。这里扫描缓存中的音频容器，按修改时间取最新：
     * 「点播 → 下载」场景里它就是刚点播的这条语音。仅在点播 vid 与当前下载 vid
     * 一致时启用，避免把其它语音的缓存张冠李戴。
     */
    private fun newest_audio_cache_file(vid: String): String? {
        // 归属守卫：最近一次点播的必须是当前下载的这条语音
        if (AudioUrlCache.peekPendingVid() != vid) return null
        val app = DouYinMain.hostApplication ?: return null
        val cacheDir = runCatching { java.io.File(app.cacheDir, "cachev2") }.getOrNull()
        if (cacheDir?.isDirectory != true) return null
        val candidates = cacheDir.listFiles { file -> file.name.endsWith(".mdl") }
            ?.filter { it.length() > 1024 && is_audio_container(it) }
            ?.sortedByDescending { it.lastModified() }
            ?: return null
        val hit = candidates.firstOrNull() ?: return null
        return hit.absolutePath
    }

    /** 音频容器嗅探：M4A（ftyp 在第 4 字节）/ MP3（ID3 或帧同步） */
    private fun is_audio_container(file: java.io.File): Boolean = runCatching {
        file.inputStream().use { ins ->
            val head = ByteArray(16)
            val n = ins.read(head)
            if (n < 8) return@runCatching false
            val text = String(head, 0, n, Charsets.ISO_8859_1)
            text.regionMatches(4, "ftyp", 0, 4) ||
                text.startsWith("ID3") ||
                (head[0].toInt() == 0xFF && (head[1].toInt() and 0xE0) == 0xE0)
        }
    }.getOrDefault(false)

    private fun do_download(view: View, vid: String, url: String, authorHint: String? = null) {
        XplerLog.i("[HCommentAudio] 开始保存 vid=$vid")
        // 保存路径与视频/图片/音乐一致：`Download/Freedom/audio`，
        // 文件名 `昵称_voice_<时间戳>`（昵称解析失败时退回 voice_<时间戳>）
        SaveAudioLogic(this, view.context, url, build_voice_filename(view, vid, authorHint))
    }
}
