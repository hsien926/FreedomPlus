// Kotlin · HCommentAudio.kt · Android 7+ / Xposed · 评论区语音消息下载
package io.github.fplus.core.hook

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.LinearLayout
import com.freegang.extension.dip2px
import com.freegang.ktutils.log.KLogCat
import de.robv.android.xposed.XposedHelpers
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
 * 评论语音（CommentAudioStruct）里只有 `vid`，没有直链；真实地址要等 TTVideoEngine
 * 为 vid 换流之后才出现在内存里。因此本 Hook 分两条线：
 *
 * 1. **地址采集**：勾住 `TTVideoEngine.setVideoID` 记录引擎收到的 vid；
 *    再勾住 `com.ss.ttvideoengine.model.VideoModel` 的全部方法，从返回值里
 *    按「内容」识别 vid 与 http 直链（41.3.0 该类方法名已混淆，按名匹配不可靠），
 *    在同一个模型实例上把两者关联成 vid → URL，写入 [AudioUrlCache]。
 *    播放与预取都会经过这条链路，因此「先播放一次再下载」即可命中。
 *
 * 2. **下载入口**：
 *      - **40.x 及更早**（原生评论列表）：勾住语音气泡 `CommentCellAudioView`，
 *        绑定时从参数反射取 vid 并在气泡右缘注入 [VoiceDownloadIconView]，
 *        `dispatchTouchEvent` 里做长按判定直接下载；
 *      - **41.3.0**：评论区已 Compose 化（KMP），语音气泡不再是原生 View，
 *        气泡内注入不可行。改为在长按评论弹出的原生抽屉
 *        （`CommentLongPressDialogFragment`，「收藏 / 语音转成文字」面板）里
 *        插入同级的「保存语音」按钮，点击即下载当前语音。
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

        /** 语音气泡宿主类全名（40.x 原生列表；强制初始化与重挂使用） */
        private const val AUDIO_CLASS_NAME = "com.ss.android.ugc.aweme.comment.audiocomment.ui.CommentCellAudioView"

        /** 评论区所在的作品详情页全名（抽屉按钮注入的轮询锚点） */
        private const val DETAIL_ACTIVITY_NAME = "com.ss.android.ugc.aweme.detail.ui.DetailActivity"

        /** 长按抽屉 Fragment 全名（41.3.0「收藏 / 语音转成文字」面板载体） */
        private const val DRAWER_FRAGMENT_NAME = "com.ss.android.ugc.aweme.comment.ui.longpress.CommentLongPressDialogFragment"

        /** 视为长按的最短停留时间，沿用系统阈值（默认 400ms），与项目其它长按逻辑一致 */
        private val LONG_PRESS_TIME = ViewConfiguration.getLongPressTimeout()
    }

    private val config get() = ConfigV1.get()

    /** 语音气泡 → vid（WeakHashMap：View 被回收后映射自动消失） */
    private val audioVids = WeakHashMap<View, String>()

    /** 长按手势的 DOWN 记录 */
    private class DownInfo(val time: Long, val x: Float, val y: Float)
    private val downInfos = WeakHashMap<View, DownInfo>()

    /** 换流模型实例 → 该实例上最新出现的 vid 候选 */
    private val modelVids = WeakHashMap<Any, String>()

    /** 语音气泡方法 hooks 是否已挂载（重挂的幂等保护） */
    private val view_hooks_mounted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 抽屉「保存语音」按钮是否已插入（按 Dialog 实例去重） */
    private val inserted_dialogs = WeakHashMap<android.app.Dialog, Boolean>()

    override fun setTargetClass(): Class<*> {
        // 语音下载归属「表情包/评论区媒体保存」开关；开关关闭时整体跳过
        if (!config.isEmojiDownload) return NoneHook::class.java
        // 目标类定位失败（未来版本类名迁移）仅跳过气泡 hook，
        // 抽屉入口与地址采集不依赖它，由 onInit 内部继续兜底
        return DexkitBuilder.commentCellAudioViewClazz ?: NoneHook::class.java
    }

    override fun onInit() {
        KLogCat.tagI(TAG, "语音下载已注册, target=${targetClass.name}")
        XplerLog.i("[HCommentAudio] 语音下载已注册, target=${targetClass.name}")
        install_url_collector()
        if (targetClass != NoneHook::class.java) {
            install_view_hooks()
        }
        install_detail_launch_retry()
        install_longpress_drawer_entry()
        install_drawer_scanner()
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
        for (name in setOf("setVideoID", "setVideoId")) {
            val target = engineClazz.declaredMethods.firstOrNull { it.name == name } ?: continue
            lparam.hookClass(engineClazz).method(target) {
                onBefore {
                    hookBlockRunning(this) {
                        AudioUrlCache.noteVid(args.firstOrNull() as? String)
                    }.onFailure { XplerLog.e(it) }
                }
            }
            KLogCat.tagI(TAG, "setVideoID hook 已挂载: $name")
        }

        // ② 换流结果：VideoModel 的方法名在 41.3.0 已混淆（LIZ/LJFF 等），改为 hook 全部
        //    方法、按返回值内容识别；vid 与 URL 通常在同一个模型实例上先后出现，天然抗并发。
        val videoModelClazz = DexkitBuilder.videoModelClazz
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

    // ---------------------------------------------------------------- //
    //  下载入口 ①：40.x 原生气泡的绑定 / 图标 / 长按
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
                            KLogCat.tagI(TAG, "语音已绑定 vid=$vid")
                            XplerLog.i("[HCommentAudio] 语音已绑定 vid=$vid")
                            attach_download_icon(view)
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
    }

    /** 长按判定：DOWN 记录，UP 时按系统长按阈值 + 触摸位移过滤滚动/进度拖动；命中后消费事件，避免原生长按菜单同时弹出 */
    private fun handle_touch(params: MethodParam, view: View, motion: MotionEvent) {
        when (motion.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downInfos[view] = DownInfo(System.currentTimeMillis(), motion.rawX, motion.rawY)
            }
            MotionEvent.ACTION_UP -> {
                val down = downInfos.remove(view) ?: return
                val elapsed = System.currentTimeMillis() - down.time
                val slop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
                val dx = Math.abs(motion.rawX - down.x)
                val dy = Math.abs(motion.rawY - down.y)
                if (elapsed < LONG_PRESS_TIME || dx > slop || dy > slop) return

                val vid = audioVids[view]
                if (vid == null) {
                    // 数据未就绪（如刚复用的气泡），放行原生行为
                    return
                }
                KLogCat.tagI(TAG, "长按下载触发 vid=$vid")
                XplerLog.i("[HCommentAudio] 长按下载触发 vid=$vid")
                start_download(view, vid)
                // 消费本次分发：下载是长按手势的专属响应，原生长按菜单不再弹出
                params.setResult(true)
            }
            MotionEvent.ACTION_CANCEL -> downInfos.remove(view)
        }
    }

    /** 反射读取语音数据里的 vid：优先 getter（41.x 未混淆），退回扫描声明字段 */
    private fun read_vid(audio: Any): String? {
        val byGetter = runCatching {
            audio.javaClass.getMethod("getVid").invoke(audio) as? String
        }.getOrNull()
        if (!byGetter.isNullOrBlank()) return byGetter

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

    /** 在语音气泡（FrameLayout 容器）右缘注入下载图标徽章 */
    private fun attach_download_icon(view: View) {
        if (view !is android.widget.FrameLayout) return
        // 图标只注入一次；View 复用换数据时 tag 已存在则跳过
        if (view.findViewWithTag<VoiceDownloadIconView>(VoiceDownloadIconView.viewTag) != null) return

        // 挂在外层 FrameLayout 而非气泡 LinearLayout：宿主在播放/宽度变化时会
        // 重建气泡内容（清空 LinearLayout 子 View），外层不受影响，图标得以常驻。
        // 视觉上呈为气泡右缘的小徽章，点击热区独立，不干扰原生播放手势。
        val icon = VoiceDownloadIconView(view.context)
        val margin = VoiceDownloadIconView.ICON_MARGIN_DP.dip2px()
        view.addView(icon, android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            marginEnd = margin
        })
        icon.setOnClickListener {
            val vid = audioVids[view] ?: return@setOnClickListener
            XplerLog.i("[HCommentAudio] 图标点击下载 vid=$vid")
            start_download(view, vid)
        }
        KLogCat.tagI(TAG, "下载图标已注入")
        XplerLog.i("[HCommentAudio] 下载图标已注入")
    }

    // ---------------------------------------------------------------- //
    //  下载入口 ②：41.3.0 长按抽屉的「保存语音」按钮
    // ---------------------------------------------------------------- //

    /**
     * 长按抽屉入口。
     *
     * 41.3.0 评论区已 Compose 化（KMP），语音气泡不再是原生 View，气泡内注入不可行；
     * 而长按评论弹出的「收藏 / 语音转成文字」抽屉是原生 View
     * （CommentLongPressDialogFragment + DialogPanel 渲染）。
     *
     * 双路接入：
     *  a. 在该抽屉 Fragment 的 onStart 上挂 Xposed hook（引擎 hook 正常的环境下
     *     即时生效）；挂载前先强制初始化目标类，提升部分引擎的命中率；
     *  b. [install_drawer_scanner] 轮询兜底：通过宿主 FragmentManager 公开 API
     *     （普通反射，不依赖引擎 hook）感知抽屉打开并插入按钮。
     */
    private fun install_longpress_drawer_entry() {
        // 挂载前强制初始化目标类：把类状态从「仅加载」提升为「已初始化」
        val drawerClazz = runCatching {
            Class.forName(DRAWER_FRAGMENT_NAME, true, lparam.classLoader)
        }.getOrNull() ?: run {
            XplerLog.i("[HCommentAudio] 长按抽屉 Fragment 未找到, 抽屉入口降级")
            null
        } ?: return

        mount_drawer_hook(drawerClazz)
        install_drawer_scanner()
    }

    /** 抽屉 onStart 是否已挂载（重挂幂等保护） */
    private var drawer_hook_mounted = false

    private fun mount_drawer_hook(drawerClazz: Class<*>) {
        if (drawer_hook_mounted) return
        var mounted = false
        for (target in drawerClazz.declaredMethods) {
            if (target.name != "onStart") continue
            runCatching {
                target.isAccessible = true
                io.github.xpler.core.methodHook(target) {
                    onAfter {
                        hookBlockRunning(this) {
                            val fragment = thisObject as? androidx.fragment.app.Fragment ?: return@hookBlockRunning
                            val dialog = (thisObject as? androidx.fragment.app.DialogFragment)?.dialog
                                ?: return@hookBlockRunning

                            // 面板由 kiwi QUI 异步渲染，延迟重试插入
                            val handler = android.os.Handler(android.os.Looper.getMainLooper())
                            var attempt = 0
                            val retry = object : Runnable {
                                override fun run() {
                                    attempt++
                                    val done = runCatching { try_insert_for_fragment(fragment) }.getOrDefault(false)
                                    if (done) return
                                    if (attempt < 12) handler.postDelayed(this, 300)
                                }
                            }
                            handler.postDelayed(retry, 350)
                        }.onFailure { XplerLog.e(it) }
                    }
                }
                mounted = true
            }.onFailure {
                XplerLog.e(it)
            }
            break
        }
        if (mounted) drawer_hook_mounted = true
        XplerLog.i("[HCommentAudio] 长按抽屉入口挂载=$mounted")
    }

    /**
     * 抽屉扫描器（不依赖 hook 的兜底）。
     *
     * 部分引擎环境（Vector legacy + 抖音 41.x）下，Xposed hook 会「挂载成功但回调
     * 不触发」。本扫描器只用普通 API：详情页活跃期间在主线程低频轮询，
     * 通过宿主 FragmentManager 公开 API 感知抽屉 Fragment 打开，
     * 再反射取其 Dialog 的 decorView，插入「保存语音」按钮。
     */
    private fun install_drawer_scanner() {
        // 直接使用 DouYinMain 传入的宿主 Application（模块同步初始化阶段
        // ActivityThread.currentApplication 尚为 null，必须用保存的引用）
        val app = DouYinMain.hostApplication ?: run {
            return
        }

        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var scanRunnable: Runnable? = null
        var detailActive = false

        fun startScan(activity: Activity) {
            if (scanRunnable != null) return
            val runnable = object : Runnable {
                override fun run() {
                    if (!detailActive || activity.isDestroyed || activity.isFinishing) {
                        scanRunnable = null
                        return
                    }
                    runCatching { scan_detail_page(activity) }.onFailure { XplerLog.e(it) }
                    handler.postDelayed(this, 1500)
                }
            }
            scanRunnable = runnable
            handler.post(runnable)
        }

        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (activity.javaClass.name != DETAIL_ACTIVITY_NAME) return
                detailActive = true
                startScan(activity)
            }

            override fun onActivityPaused(activity: Activity) {
                if (activity.javaClass.name == DETAIL_ACTIVITY_NAME) {
                    detailActive = false
                    scanRunnable?.let { handler.removeCallbacks(it) }
                    scanRunnable = null
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** 单次扫描：检测长按抽屉是否打开，打开则插入「保存语音」按钮 */
    private fun scan_detail_page(activity: Activity) {
        // 路径 1：宿主 FragmentManager.fragments（公开 API；部分宿主基类可能不继承
        // androidx FragmentActivity，失败时走路径 2）
        val fragments = runCatching {
            val fsm = activity.javaClass.getMethod("getSupportFragmentManager").invoke(activity)
            fsm.javaClass.getMethod("getFragments").invoke(fsm) as? List<*>
        }.getOrNull() ?: run {
            null
        }
        if (fragments != null) {
            for (fragment in fragments) {
                val frag = fragment ?: continue
                if (frag.javaClass.name != DRAWER_FRAGMENT_NAME) continue
                if (try_insert_for_fragment(frag)) return
            }
        }

        // 路径 2：WindowManagerGlobal.mViews（普通反射读字段）遍历进程内所有窗口根，
        // 找长按抽屉的 DialogPanel 实例——不依赖任何 hook 回调，也不依赖宿主 Activity 基类
        if (try_window_views_path()) return
    }

    /** 路径 2：遍历进程内窗口根，找到抽屉 DialogPanel 后插入按钮 */
    private fun try_window_views_path(): Boolean {
        val roots = runCatching {
            val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
            wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as? List<*>
        }.getOrNull() ?: run {
            return false
        }

        for (rootView in roots) {
            val root = rootView as? View ?: continue
            val panel = find_view_of_type(
                root,
                "com.ss.android.ugc.aweme.sharer.panelmodel.base.DialogPanel",
            ) ?: continue

            if (find_text_view_by_text(panel, "保存语音") != null) return true
            val starTextView = find_text_view_by_text(panel, "收藏") ?: continue

            // DialogPanel 持有面板 Model（字段 g = PanelModel），下钻取当前语音 vid
            val panelModel = find_first_by_type_suffix(panel, "PanelModel") ?: continue
            val audio = find_comment_audio(panelModel) ?: continue
            val vid = read_vid(audio) ?: continue

            if (insert_save_row(panel, starTextView, vid)) {
                XplerLog.i("[HCommentAudio] 抽屉「保存语音」已插入（window 路径） vid=$vid")
                return true
            }
        }
        return false

    }

    /** 在 View 树中按类全名查找第一个匹配的 View 实例 */
    private fun find_view_of_type(root: View, className: String): View? {
        if (root.javaClass.name == className) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                find_view_of_type(root.getChildAt(index), className)?.let { return it }
            }
        }
        return null
    }

    /**
     * 对单个长按抽屉 Fragment 尝试插入「保存语音」按钮。
     * 返回 true 表示该抽屉已处理（插入成功/已有按钮/无语音数据无需插入）；
     * 返回 false 表示面板尚未就绪，调用方可重试。
     */
    private fun try_insert_for_fragment(frag: Any): Boolean {
        // Dialog → decorView（反射：宿主与模块的 Fragment 类型不同源）
        val dialog = runCatching {
            frag.javaClass.getMethod("getDialog").invoke(frag) as? android.app.Dialog
        }.getOrNull() ?: return false
        if (inserted_dialogs[dialog] == true) return true

        val decor = dialog.window?.decorView ?: return false
        if (find_text_view_by_text(decor, "保存语音") != null) {
            inserted_dialogs[dialog] = true
            return true
        }
        val starTextView = find_text_view_by_text(decor, "收藏") ?: return false

        // 当前长按评论的语音数据：从抽屉 Fragment 的字段树反射下钻
        val panelModel = find_first_by_type_suffix(frag, "PanelModel") ?: return false
        val audio = find_comment_audio(panelModel) ?: return true
        val vid = read_vid(audio) ?: return false

        val inserted = insert_save_row(decor, starTextView, vid)
        if (inserted) {
            inserted_dialogs[dialog] = true
            XplerLog.i("[HCommentAudio] 抽屉「保存语音」已插入 vid=$vid")
            return true
        }
        return false
    }

    /** 在「收藏」行下方插入「保存语音」按钮行（样式复制自收藏行），返回是否成功 */
    private fun insert_save_row(decor: View, starTextView: android.widget.TextView, vid: String): Boolean {
        if (starTextView.parent !is ViewGroup) return false
        val starRow = starTextView.parent as ViewGroup
        val starRowParent = starRow.parent as? ViewGroup ?: return false

        val context = starTextView.context
        val saveTextView = android.widget.TextView(context).apply {
            text = "保存语音"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, starTextView.textSize)
            setTextColor(starTextView.currentTextColor)
            includeFontPadding = starTextView.includeFontPadding
            setPadding(
                starTextView.paddingLeft, starTextView.paddingTop,
                starTextView.paddingRight, starTextView.paddingBottom,
            )
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(
                starRow.paddingLeft, starRow.paddingTop,
                starRow.paddingRight, starRow.paddingBottom,
            )
        }
        row.addView(saveTextView, starTextView.layoutParams)

        val insertIndex = starRowParent.indexOfChild(starRow) + 1
        starRowParent.addView(row, insertIndex, starRow.layoutParams)

        row.setOnClickListener {
            XplerLog.i("[HCommentAudio] 抽屉「保存语音」点击 vid=$vid")
            row.setOnClickListener(null)
            start_download(saveTextView, vid)
        }
        return true
    }

    /** 在 View 树中按文字查找可见 TextView */
    private fun find_text_view_by_text(root: View, text: String): android.widget.TextView? {
        if (root is android.widget.TextView && root.text?.toString() == text && root.width > 0) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                find_text_view_by_text(root.getChildAt(index), text)?.let { return it }
            }
        }
        return null
    }

    /** 从对象图按类型后缀找第一个匹配实例（限深限广，防止大对象爆炸） */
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

    /** 从任意对象出发广度优先下钻，找到评论语音数据（CommentAudioStruct） */
    private fun find_comment_audio(root: Any): Any? {
        val queue = ArrayDeque<Any>()
        val seen: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        queue.addLast(root)
        var round = 0
        while (queue.isNotEmpty() && round < 4) {
            repeat(queue.size) {
                val obj = queue.removeFirst()
                if (!seen.add(obj)) return@repeat
                for (field in obj.javaClass.declaredFields.take(64)) {
                    if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                    field.isAccessible = true
                    val value = runCatching { field.get(obj) }.getOrNull() ?: return@repeat
                    if (value.javaClass.name == AUDIO_STRUCT_NAME) return value
                    val isLeaf = value is String || value is Number || value is Boolean ||
                        value is View || value is android.content.Context || value is Collection<*> || value is Map<*, *>
                    if (!isLeaf && queue.size < 96) queue.addLast(value)
                }
            }
            round++
        }
        return null
    }

    // ---------------------------------------------------------------- //
    //  重挂兜底：作品页启动时补充挂载（引擎覆盖/早期挂载丢失的场景）
    // ---------------------------------------------------------------- //

    private fun install_detail_launch_retry() {
        io.github.fplus.plugin.proxy.v1.PluginBridge.onceActivityLaunched(DETAIL_ACTIVITY_NAME) {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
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

    /** 触发保存：无缓存地址时引导先播放一次；去重与失败提示由 SaveAudioLogic 负责 */
    private fun start_download(view: View, vid: String) {
        val url = AudioUrlCache.getUrl(vid)
        if (url == null) {
            XplerLog.i("[HCommentAudio] 缓存未命中, 引导先播放 vid=$vid")
            showToast(view.context, "请先播放一次该语音, 再保存")
            return
        }
        XplerLog.i("[HCommentAudio] 开始保存 vid=$vid")
        // 默认保存路径与视频/图片/音乐一致：`Download/Freedom/audio`，文件名 voice_<时间戳>
        SaveAudioLogic(this, view.context, url, "voice_${System.currentTimeMillis() / 1000}")
    }
}
