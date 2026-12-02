// Kotlin · HCommentAudio.kt · Android 7+ / Xposed · 评论区语音消息下载
package io.github.fplus.core.hook

import android.app.Activity
import android.app.Application
import android.graphics.drawable.Drawable
import android.os.Bundle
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
 *        插入与「收藏」同级的「保存语音」条目，点击才下载；
 *        仅在纯语音评论（无图片/视频，即抽屉里没有「保存到相册」）时插入。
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

        /** 评论区所在的作品详情页全名（抽屉按钮注入的轮询锚点） */
        private const val DETAIL_ACTIVITY_NAME = "com.ss.android.ugc.aweme.detail.ui.DetailActivity"

        /** 长按抽屉 Fragment 全名（41.3.0「收藏 / 语音转成文字」面板载体） */
        private const val DRAWER_FRAGMENT_NAME = "com.ss.android.ugc.aweme.comment.ui.longpress.CommentLongPressDialogFragment"

        /** 视为长按的最短停留时间，沿用系统阈值（默认 400ms），与项目其它长按逻辑一致 */
        private val LONG_PRESS_TIME = ViewConfiguration.getLongPressTimeout()

        /** 语音气泡方法 hooks 是否已挂载（进程级幂等；xpler 在父类构造阶段回调 onInit，
         *  实例字段此时尚未初始化，因此幂等标志必须放在 companion） */
    /** AudioPlayer 引擎实例（语音播放器）：下载时可查 getCurrentPlayPath 直取宿主缓存文件 */
    private var audio_player_engine: java.lang.ref.WeakReference<Any>? = null

    private val view_hooks_mounted = java.util.concurrent.atomic.AtomicBoolean(false)

        /** 抽屉扫描器是否已注册（进程级幂等） */
        private val scanner_installed = java.util.concurrent.atomic.AtomicBoolean(false)

        /** 注入条目的标题文案 */
        private const val SAVE_ROW_TITLE = "保存语音"

        /** 「保存到相册」条目标题（图标解析的定位文案；该条目仅在带图评论的抽屉里渲染） */
        private const val SAVE_ALBUM_TITLE = "保存到相册"

        /** 「保存到相册」图标资源名（进程级缓存；任一路径解析成功后，任意场景可 getIdentifier 重建） */
        private var cached_icon_res_name: String? = null

        /** 「保存到相册」图标 Drawable 兜底缓存（资源名重建失败时使用） */
        private var cached_icon_drawable: Drawable? = null
    }

    private val config get() = ConfigV1.get()

    // 注意：xpler 的 HookEntity 在父类构造阶段就回调 onInit()，此时子类实例字段尚未完成
    // 初始化（WeakHashMap 等引用都是 null）。因此 onInit 及其直接调用链中只允许访问
    // companion 静态字段；以下集合仅在 hook / 扫描回调（构造完成后）使用，才可安全保留为实例字段。

    /** 语音气泡 → vid（WeakHashMap：View 被回收后映射自动消失） */
    private val audioVids = WeakHashMap<View, String>()

    /** 长按手势的 DOWN 记录 */
    private class DownInfo(val time: Long, val x: Float, val y: Float)
    private val downInfos = WeakHashMap<View, DownInfo>()

    /** 换流模型实例 → 该实例上最新出现的 vid 候选 */
    private val modelVids = WeakHashMap<Any, String>()

    /** 抽屉「保存语音」按钮是否已插入（按 Dialog 实例去重） */
    private val inserted_dialogs = WeakHashMap<android.app.Dialog, Boolean>()

    override fun setTargetClass(): Class<*> {
        // 语音下载归属「表情包/评论区媒体保存」开关；开关关闭时整体跳过
        val enabled = runCatching { config.isEmojiDownload }.getOrDefault(false)
        val audioClazz = DexkitBuilder.commentCellAudioViewClazz
        // 启动诊断日志：Android 17 等新环境下 HookEntity 会对 NoneHook 静默跳过 onInit，
        // 没有这条日志很难区分「开关关闭」与「类定位失败」。
        io.github.xpler.xapi.XposedBridge.log(
            "[HCommentAudio] setTargetClass enabled=$enabled, audioClazz=${audioClazz?.name}",
        )
        if (!enabled) return NoneHook::class.java
        // 目标类定位失败（未来版本类名迁移）仅跳过气泡 hook，
        // 抽屉入口与地址采集不依赖它，由 onInit 内部继续兜底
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
                            // 41.x 的语音数据自带 VOD 换流结果 JSON（video_list.main_url 直链），
                            // 绑定即缓存，无需先播放。
                            cache_struct_url(vid, audio)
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
                if (elapsed < LONG_PRESS_TIME || dx > slop || dy > slop) {
                    // 轻点 = 原生播放：记下 vid，20s 内媒体层拿到的直链归它
                    if (elapsed < LONG_PRESS_TIME && dx <= slop && dy <= slop) {
                        AudioUrlCache.markPlayRequest(audioVids[view])

                    }
                    return
                }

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
                            io.github.xpler.xapi.XposedBridge.log("[HCommentAudio] 抽屉 onStart 回调触发")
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
        // 两个调用点（抽屉入口内部 + onInit 末尾）只注册一次
        if (!scanner_installed.compareAndSet(false, true)) return
        // 直接使用 DouYinMain 传入的宿主 Application（模块同步初始化阶段
        // ActivityThread.currentApplication 尚为 null，必须用保存的引用）
        val app = DouYinMain.hostApplication ?: run {
            scanner_installed.set(false)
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

        // 模块初始化可能晚于详情页打开（宿主 hooks 延迟挂载），此时 onActivityResumed
        // 不会回放，扫描器永远不启动。这里主动从当前窗口根反查已打开的详情页并立即拉起扫描，
        // 保证「先开详情页、后完成初始化」的场景下长按入口同样可用。
        // 主动检测最多重试 10 次（2s 间隔），覆盖「详情页打开晚于模块初始化」的场景
        var detectAttempt = 0
        val detectRunnable = object : Runnable {
            override fun run() {
                if (detailActive) return
                detectAttempt++
                val activity = find_resumed_detail_activity()
                if (activity != null) {
                    detailActive = true
                    startScan(activity)
                    XplerLog.i("[HCommentAudio] 检测到已打开的详情页, 主动启动抽屉扫描")
                } else if (detectAttempt < 10) {
                    handler.postDelayed(this, 2000L)
                }
            }
        }
        handler.postDelayed(detectRunnable, 1500L)
    }

    /** 反查处于前台的详情页 Activity（不依赖生命周期回调） */
    private fun find_resumed_detail_activity(): Activity? {
        // 路径 1：ActivityThread.mActivities（长期稳定的框架字段，直接按 resumed 状态筛选）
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

        // 路径 2：窗口根的 Context 反查（部分 ROM 的 mActivities 结构不同）
        val roots = runCatching {
            val wmg = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getInstance").invoke(null)
            wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }
                .get(wmg) as? List<*>
        }.getOrNull() ?: return null

        for (item in roots) {
            val view = item as? View ?: continue
            var context: android.content.Context? = view.context
            while (context is android.content.ContextWrapper) {
                if (context is Activity) {
                    if (context.javaClass.name == DETAIL_ACTIVITY_NAME &&
                        !context.isFinishing && !context.isDestroyed
                    ) {
                        return context
                    }
                    break
                }
                context = context.baseContext
            }
        }
        return null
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

        // 路径 2：WindowManagerGlobal.mViews 遍历进程内所有窗口根。
        // 注意 DialogPanel 是 BottomSheetDialog（Dialog，含 QUIManager rootView），
        // 它本身并不在 View 树里，所以不能再按 DialogPanel 类型查找；
        // 改为定位抽屉里的原生 CommentLongPressItemView，反查其条目 Model
        // （CommentLongPressItemModel → 上下文 → Comment → CommentAudioStruct）。
        if (try_window_views_path()) return
    }

    /** 路径 2：遍历进程内窗口根，找到长按抽屉后插入按钮 */
    private fun try_window_views_path(): Boolean {
        val roots = runCatching {
            val wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
            wmg.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(wmg) as? List<*>
        }.getOrNull() ?: run {
            return false
        }

        for (rootView in roots) {
            val root = rootView as? View ?: continue
            if (find_text_view_by_text(root, SAVE_ROW_TITLE) != null) return true

            // 按宿主原生条目类型定位面板（不依赖「收藏」等易变文案）
            val anchorItem = find_first_long_press_item(root) ?: continue
            // 条目 View 的字段树中包含当前长按评论（Comment → CommentAudioStruct）
            val audio = find_comment_audio(anchorItem) ?: continue
            val vid = read_vid(audio) ?: continue
            // 纯语音判据：抽屉里出现「保存到相册」= 该评论带图/视频，不插入
            if (find_text_view_by_text(root, SAVE_ALBUM_TITLE) != null) continue

            if (handle_panel(root, anchorItem, vid, null)) {
                XplerLog.i("[HCommentAudio] 抽屉「保存语音」已插入（window 路径） vid=$vid")
                return true
            }
        }
        return false

    }

    /** 在 View 树中按类名后缀查找长按面板的原生条目（CommentLongPressItemView） */
    private fun find_first_long_press_item(root: View): View? {
        if (root.javaClass.name.endsWith("CommentLongPressItemView")) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                find_first_long_press_item(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    /**
     * 找条目里的「标题」TextView。
     *
     * 不能直接取第一个 TextView：抽屉条目左边是**图标字体**（DuxTextView + 自定义
     * typeface，文案是单个字形）；若把它当标题复刻，文字会变成乱码字形。
     * 优先按宿主资源名 `id/title` 定位，其次取文字最长的那个。
     */
    private fun find_first_text_view(root: View): android.widget.TextView? {
        val candidates = mutableListOf<android.widget.TextView>()
        collect_text_views(root, candidates)
        if (candidates.isEmpty()) return null

        candidates.firstOrNull { view ->
            runCatching {
                view.id != View.NO_ID &&
                    view.resources.getResourceEntryName(view.id) == "title"
            }.getOrDefault(false)
        }?.let { return it }

        return candidates.maxByOrNull { it.text?.length ?: 0 }
    }

    private fun collect_text_views(root: View, out: MutableList<android.widget.TextView>) {
        if (root is android.widget.TextView && !root.text.isNullOrBlank()) out.add(root)
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) collect_text_views(root.getChildAt(index), out)
        }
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
        val decor = dialog.window?.decorView ?: return false
        // 幂等靠「条目是否还在」判断：宿主动画/重排会重建面板子 View，
        // 注入行可能被冲掉，扫描器需要在下一轮补回来。
        if (find_text_view_by_text(decor, SAVE_ROW_TITLE) != null) {
            return true
        }
        // 按宿主原生条目类型定位（不依赖「收藏」文案：已收藏时文案会变成「取消收藏」）
        val anchorItem = find_first_long_press_item(decor) ?: return false

        // 面板条目尚未铺满时不做判断：图片评论的「保存到相册」与其它条目同批渲染，
        // 过早判断会把带图/视频评论误当成纯语音。
        if (count_long_press_items(decor) < 3) return false

        // 当前长按评论的语音数据：从抽屉 Fragment 的字段树反射下钻
        val panelModel = find_first_by_type_suffix(frag, "PanelModel") ?: return false
        val audio = find_comment_audio(panelModel) ?: return false
        val vid = read_vid(audio) ?: return false

        // 触发条件与「图片/视频评论出现保存到相册」一致：
        // 抽屉里已有「保存到相册」说明该评论带图片/视频，不再插入「保存语音」。
        if (find_text_view_by_text(decor, SAVE_ALBUM_TITLE) != null) {
            inserted_dialogs[dialog] = true
            XplerLog.i("[HCommentAudio] 带图/视频评论，跳过「保存语音」 vid=$vid")
            return true
        }

        if (handle_panel(decor, anchorItem, vid, panelModel)) {
            inserted_dialogs[dialog] = true
            XplerLog.i("[HCommentAudio] 抽屉「保存语音」已插入 vid=$vid")
            return true
        }
        return false
    }

    /**
     * 处理已就绪的长按面板：插入「保存语音」条目（显式入口，点击才下载）。
     * 面板本身保持原生交互（收藏/复制/举报等不受影响）。
     */
    private fun handle_panel(panelRoot: View, anchorItem: View, vid: String, modelHint: Any?): Boolean {
        return find_text_view_by_text(panelRoot, SAVE_ROW_TITLE) != null ||
            insert_save_row(panelRoot, anchorItem, vid, modelHint)
    }

    private fun parent_of(view: View): ViewGroup = view.parent as? ViewGroup
        ?: throw IllegalStateException("条目没有父容器")

    /** 统计当前抽屉里的原生条目数（用于判断面板是否已渲染完成） */
    private fun count_long_press_items(root: View): Int {
        var count = 0
        if (root.javaClass.name.endsWith("CommentLongPressItemView")) count++
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                count += count_long_press_items(root.getChildAt(index))
            }
        }
        return count
    }

    /**
     * 在长按面板插入「保存语音」条目（41.3.0 界面树实测结构）。
     *
     * 原生抽屉每组为 `LinearLayout(5yb)`，子元素按
     * `[条目外层 FrameLayout, 分隔线, 条目外层 FrameLayout, ...]` 排列；
     * 每个条目 = `CommentLongPressItemView` → `ConstraintLayout` →
     * `[FrameLayout{ SmartImageView(id/icon) }, DuxTextView(id/title), ...]`。
     *
     * 注入行完全复刻该结构（图标 + 标题 + 组末分隔线）：尺寸、边距、字号、
     * 配色、按压反馈全部取自锚点条目的实测值，不硬编码像素；
     * 图标使用宿主「保存到相册」条目的图标（见 [resolve_save_icon]）；
     * 插入位置为锚点条目（「收藏」）所在组的末尾，不打断原生相邻条目。
     */
    private fun insert_save_row(panelRoot: View, anchorItem: View, vid: String, modelHint: Any?): Boolean {
        // 锚点条目的外层包装与其所在组（条目 + 分隔线的直接父容器）
        val wrapper = anchorItem.parent as? ViewGroup ?: return false
        val titleView = find_first_text_view(anchorItem) ?: return false
        val context = titleView.context

        // —— 结构测量：全部取锚点条目实测值，天然适配 DPI 与版本差异 ——
        val itemLoc = IntArray(2)
        anchorItem.getLocationOnScreen(itemLoc)
        val iconView = find_image_view(anchorItem)
        var iconLeftOffset = 0
        var iconWidth = 0
        var iconHeight = 0
        var titleGap = 0
        var titleLeftOffset: Int
        if (iconView != null) {
            val iconLoc = IntArray(2)
            iconView.getLocationOnScreen(iconLoc)
            val titleLoc = IntArray(2)
            titleView.getLocationOnScreen(titleLoc)
            iconLeftOffset = iconLoc[0] - itemLoc[0]
            iconWidth = iconView.width
            iconHeight = iconView.height
            titleLeftOffset = titleLoc[0] - itemLoc[0]
            // 图标右缘到标题左缘的间距（实测 31px 量级，随版本实测取值）
            titleGap = titleLeftOffset - (iconLeftOffset + iconWidth)
        } else {
            val titleLoc = IntArray(2)
            titleView.getLocationOnScreen(titleLoc)
            titleLeftOffset = titleLoc[0] - itemLoc[0]
        }

        // —— 行结构：外层占位(FrameLayout，与条目外层同参) + 内容行(图标 + 标题) ——
        val rowWrapper = android.widget.FrameLayout(context)
        // 按压反馈与原生条目一致：复刻条目的背景与前景（ripple 属于前景）
        runCatching {
            rowWrapper.background = anchorItem.background
            rowWrapper.foreground = anchorItem.foreground
        }

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            // 内容起点与原生条目对齐：有图标对齐图标位，无图标对齐标题位
            setPadding(if (iconView != null) iconLeftOffset else titleLeftOffset, 0, 0, 0)
        }

        // 图标：宿主「保存到相册」条目的图标
        val icon = resolve_save_icon(panelRoot, modelHint, iconWidth)
        if (icon != null && iconWidth > 0 && iconHeight > 0) {
            val iconImageView = android.widget.ImageView(context).apply {
                setImageDrawable(icon)
                // 与原生条目图标一致：fitCenter，无 tint（宿主图标自带原色）
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }
            row.addView(iconImageView, LinearLayout.LayoutParams(iconWidth, iconHeight).apply {
                if (titleGap > 0) marginEnd = titleGap
            })
        }

        // 标题：样式逐项复刻锚点条目标题（字号/颜色/字重/行距/字距）
        val saveTextView = android.widget.TextView(context).apply {
            text = SAVE_ROW_TITLE
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, titleView.textSize)
            setTextColor(titleView.currentTextColor)
            typeface = titleView.typeface
            includeFontPadding = titleView.includeFontPadding
            setLineSpacing(titleView.lineSpacingExtra, titleView.lineSpacingMultiplier)
            letterSpacing = titleView.letterSpacing
        }
        row.addView(saveTextView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        rowWrapper.addView(row, android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        // 整行响应：触发当前评论语音的保存；重复点击由 SaveAudioLogic 的下载中去重兜底。
        // 行视图自身字段树不含评论模型，发出者昵称在插入阶段解析并随 tag 传递。
        val authorHint = resolve_author_nickname(anchorItem)
        rowWrapper.setOnClickListener {
            XplerLog.i("[HCommentAudio] 抽屉「保存语音」点击 vid=$vid")
            start_download(saveTextView, vid, rowWrapper.tag as? String ?: authorHint)
        }
        rowWrapper.tag = authorHint

        // —— 插入位置：锚点条目的外层包装之后（同一分组内，紧邻「收藏」） ——
        // 条目结构为 group → wrapper(FrameLayout) → CommentLongPressItemView；
        // 直接加到 item 的父容器会落到单个条目的包装里（渲染到列表最上方），
        // 必须加到 group 才是「同级条目」。
        val group = wrapper.parent as? ViewGroup ?: parent_of(wrapper)
        val insert_index = runCatching { group.indexOfChild(wrapper) + 1 }.getOrDefault(-1)
        val width = if (wrapper.width > 0) wrapper.width else ViewGroup.LayoutParams.MATCH_PARENT
        val height = if (wrapper.height > 0) wrapper.height else ViewGroup.LayoutParams.WRAP_CONTENT
        val src = wrapper.layoutParams
        // addView 的 LayoutParams 必须与父容器类型匹配，否则直接抛异常、插入静默失败
        val addParams: ViewGroup.LayoutParams = when (group) {
            is LinearLayout -> LinearLayout.LayoutParams(width, height).apply {
                setMargins(src?.let { (it as? ViewGroup.MarginLayoutParams)?.leftMargin } ?: 0,
                    src?.let { (it as? ViewGroup.MarginLayoutParams)?.topMargin } ?: 0,
                    src?.let { (it as? ViewGroup.MarginLayoutParams)?.rightMargin } ?: 0,
                    src?.let { (it as? ViewGroup.MarginLayoutParams)?.bottomMargin } ?: 0)
            }
            is android.widget.FrameLayout -> android.widget.FrameLayout.LayoutParams(width, height).apply {
                src?.let { (it as? ViewGroup.MarginLayoutParams)?.let { m -> setMargins(m.leftMargin, m.topMargin, m.rightMargin, m.bottomMargin) } }
            }
            else -> ViewGroup.LayoutParams(width, height)
        }
        group.addView(rowWrapper, if (insert_index > 0) insert_index else -1, addParams)

        XplerLog.i(
            "[HCommentAudio] 抽屉「保存语音」已插入 vid=$vid icon=${icon != null}, " +
                "iconRes=$cached_icon_res_name",
        )
        return true
    }

    // ---------------------------------------------------------------- //
    //  「保存到相册」图标解析（注入行的图标来源）
    // ---------------------------------------------------------------- //

    /**
     * 解析「保存语音」行使用的图标：宿主「保存到相册」条目的图标。
     *
     * 该条目只在长按带图评论时渲染进抽屉，但它的图标是宿主静态资源、
     * 数据层常驻，因此按三路解析，任一路成功即写入进程级缓存，
     * 之后语音评论等任意场景都能重建，不受「条目是否在场」限制：
     *  a. 当前面板已渲染「保存到相册」条目 → 从条目实例取 Drawable，
     *     并反射 framework 的 mResource 字段顺带记录资源名；
     *  b. 面板数据模型（PanelModel）下钻 → 找到标题为「保存到相册」的
     *     条目模型，按 drawable 类型校验其 Int 资源字段；
     *  c. 进程级缓存 → 资源名 getIdentifier 重建优先，其次 Drawable 实例。
     */
    private fun resolve_save_icon(panelRoot: View, modelHint: Any?, iconSizePx: Int = 0): Drawable? {
        // a. 已渲染条目：从实例直接提取（最准确，含主题态）
        find_item_view_by_title(panelRoot, SAVE_ALBUM_TITLE)?.let { item ->
            extract_album_icon(item)?.let { return it }
        }

        val context = find_first_text_view(panelRoot)?.context ?: return null

        // b. 数据模型下钻（不依赖条目渲染）
        probe_icon_res_name(modelHint, context)?.let { name ->
            drawable_by_res_name(context, name)?.let { return it }
        }

        // c. 缓存（进程内 + 磁盘）：资源名优先，其次 Drawable 实例
        load_cached_icon_name()?.let { name ->
            drawable_by_res_name(context, name)?.let { return it }
        }
        cached_icon_drawable?.let {
            return it.constantState?.newDrawable(context.resources, context.theme)?.mutate() ?: it
        }
        // d. 兜底：宿主「保存到相册」图标从未出现过时，用模块自绘的下载符号，
        //    保证条目不会缺图标；一旦捕获到宿主图标会自动替换。
        return module_fallback_icon(context, iconSizePx)
    }

    /** 模块自绘兜底图标（与语音气泡徽章同一图形）；[sizePx] 为宿主图标实测尺寸，0 表示按 24dp 推算 */
    private fun module_fallback_icon(context: android.content.Context, sizePx: Int): Drawable? {
        return runCatching {
            val size = if (sizePx > 0) sizePx else android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_DIP, 24f, context.resources.displayMetrics,
            ).toInt()
            val view = io.github.fplus.core.view.VoiceDownloadIconView(context)
            val bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, size, size)
            view.draw(canvas)
            android.graphics.drawable.BitmapDrawable(context.resources, bitmap)
        }.getOrNull()
    }

    /** 图标资源名的磁盘缓存（宿主图标只在该条目渲染时可见，捕获一次后长期复用） */
    private fun icon_name_file(): java.io.File? {
        val app = DouYinMain.hostApplication ?: return null
        return runCatching {
            java.io.File(ConfigV1.getConfigDir(app), "comment_audio_icon.txt")
        }.getOrNull()
    }

    private fun load_cached_icon_name(): String? {
        cached_icon_res_name?.let { return it }
        val name = runCatching {
            icon_name_file()?.takeIf { it.exists() }?.readText()?.trim()?.ifEmpty { null }
        }.getOrNull() ?: return null
        cached_icon_res_name = name
        return name
    }

    private fun save_cached_icon_name(name: String) {
        cached_icon_res_name = name
        runCatching { icon_name_file()?.writeText(name) }
    }

    /** 按标题文本定位原生抽屉条目（CommentLongPressItemView，限深 5 层防跨条目） */
    private fun find_item_view_by_title(root: View, title: String): View? {
        val titleView = find_text_view_by_text(root, title) ?: return null
        var cur: View? = titleView
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.javaClass.name.endsWith("CommentLongPressItemView")) return cur
            cur = cur.parent as? View
            depth++
        }
        return null
    }

    /** 在 View 子树中查找第一个 ImageView（宿主条目图标为 SmartImageView，继承 ImageView） */
    private fun find_image_view(root: View): android.widget.ImageView? {
        if (root is android.widget.ImageView) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                find_image_view(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    /** 从原生条目实例提取图标 Drawable，并尽可能记录资源名（framework mResource 字段） */
    private fun extract_album_icon(item: View): Drawable? {
        val iconView = find_image_view(item) ?: return null
        val drawable = iconView.drawable ?: return null
        // setImageResource 设置的图标：framework 在 mResource 字段留存 resId；
        // 记录资源名后即可在任意场景按名重建（混淆后的数字资源名同样可用）
        runCatching {
            val field = android.widget.ImageView::class.java.getDeclaredField("mResource")
            field.isAccessible = true
            val resId = field.getInt(iconView)
            if (resId != 0) {
                save_cached_icon_name(iconView.resources.getResourceEntryName(resId))
            }
        }
        cached_icon_drawable = drawable
        return drawable.constantState?.newDrawable(iconView.resources)?.mutate() ?: drawable
    }

    /** 按资源名从宿主 resources 重建 Drawable（资源名来自缓存或模型下钻） */
    private fun drawable_by_res_name(context: android.content.Context, name: String): Drawable? {
        val resId = runCatching {
            context.resources.getIdentifier(name, "drawable", context.packageName)
        }.getOrDefault(0)
        if (resId == 0) return null
        return runCatching {
            androidx.appcompat.content.res.AppCompatResources.getDrawable(context, resId)
        }.getOrNull()
    }

    /**
     * 从宿主面板数据模型下钻「保存到相册」条目的图标资源名。
     * 条目模型在数据层常驻（是否渲染由业务过滤），该路径不受渲染限制；
     * Int 资源字段先按应用资源段 0x7f... 粗筛，再用 getResourceTypeName
     * 校验确为 drawable，避免误拿 type/color 等普通整型。
     */
    private fun probe_icon_res_name(modelRoot: Any?, context: android.content.Context): String? {
        if (modelRoot == null) return null
        val queue = ArrayDeque<Any>()
        val seen: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        queue.addLast(modelRoot)
        var inspected = 0
        while (queue.isNotEmpty() && inspected < 160) {
            val obj = queue.removeFirst()
            if (!seen.add(obj)) continue
            inspected++

            // 展开：集合/Map 的元素 + 普通对象的声明字段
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

            var titleHit = false
            var drawableRes = 0
            for (value in values) {
                when (value) {
                    is String -> if (value == SAVE_ALBUM_TITLE) titleHit = true
                    is Int -> {
                        // 应用资源段粗筛 + drawable 类型校验（非资源整型在校验时抛异常被吞掉）
                        if (value > 0x7f000000 && value < 0x80000000 && drawableRes == 0) {
                            val isDrawable = runCatching {
                                context.resources.getResourceTypeName(value) == "drawable"
                            }.getOrDefault(false)
                            if (isDrawable) drawableRes = value
                        }
                    }
                    null -> {}
                    else -> {
                        val isLeaf = value is String || value is Number || value is Boolean ||
                            value is View || value is android.content.Context
                        if (!isLeaf && seen.size < 256) queue.addLast(value)
                    }
                }
            }
            if (titleHit && drawableRes != 0) {
                val name = runCatching { context.resources.getResourceEntryName(drawableRes) }.getOrNull()
                if (!name.isNullOrBlank()) {
                    save_cached_icon_name(name)
                    return name
                }
            }
        }
        return null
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
        while (queue.isNotEmpty() && round < 5) {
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
                    if (!isLeaf && seen.size < 256) queue.addLast(value)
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
    private fun resolve_author_nickname(root: Any): String? {
        val comment = find_by_exact_class(root, COMMENT_MODEL_NAME) ?: return null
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
    private fun build_voice_filename(view: View, authorHint: String?): String {
        val nickname = (authorHint ?: resolve_author_nickname(view))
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
        SaveAudioLogic(this, view.context, "cache:$vid", "voice_${System.currentTimeMillis() / 1000}", sourceFile = java.io.File(path))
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
        SaveAudioLogic(this, view.context, url, build_voice_filename(view, authorHint))
    }
}
