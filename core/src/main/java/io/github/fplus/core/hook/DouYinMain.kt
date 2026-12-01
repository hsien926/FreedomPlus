package io.github.fplus.core.hook

import android.annotation.SuppressLint
import android.app.Application
import android.content.Intent
import com.freegang.extension.child
import com.freegang.extension.need
import com.freegang.ktutils.app.KActivityUtils
import com.freegang.ktutils.app.KAppCrashUtils
import com.freegang.ktutils.app.KAppUtils
import com.freegang.ktutils.app.KToastUtils
import com.freegang.ktutils.log.KLogCat
import io.github.fplus.Constant
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.DexkitBuilder
import io.github.fplus.core.helper.TimerExitHelper
import io.github.fplus.plugin.injectRes
import io.github.fplus.plugin.proxy.v1.PluginBridge
import io.github.xpler.core.XplerHelper
import io.github.xpler.core.XplerLog
import io.github.xpler.core.XplerModule
import java.util.zip.ZipFile

class DouYinMain private constructor(private val app: Application) {
    companion object {
        var timerExitHelper: TimerExitHelper? = null
        var freeExitHelper: TimerExitHelper? = null

        /** 宿主 Application（模块初始化时赋值；供不经过 hook 的功能使用普通 API） */
        var hostApplication: Application? = null

        // 模块初始化幂等保护：Application hook 与延迟入口（首个 Activity）可能
        // 先后到达，保证 DouYinMain 只执行一次，避免重复 DexKit 搜索与重复 hook。
        private val initialized = java.util.concurrent.atomic.AtomicBoolean(false)

        // 宿主类 hooks 延迟挂载的幂等保护（searchAfter 双保险投递）
        private val search_after_installed = java.util.concurrent.atomic.AtomicBoolean(false)

        // 宿主 ClassLoader 就绪判定的候选类（任一可加载即视为就绪）。
        // attachBaseContext 阶段抖音的 DyMiraClassLoader 尚未挂载业务 dex（DexPathList 为空），
        // 此时初始化会因所有宿主类 ClassNotFound 而让模块整体失效。
        private val HOST_READY_CLASSES = arrayOf(
            "com.ss.android.ugc.aweme.app.host.AwemeHostApplication",
            "com.ss.android.ugc.aweme.detail.ui.DetailActivity",
            "com.ss.android.ugc.aweme.comment.model.CommentAudioStruct",
        )

        // 等待宿主 ClassLoader 就绪的重试计数（1.5s 一次，约 30s 封顶）
        private const val MAX_INIT_RETRY = 20
        private val initAttempts = java.util.concurrent.atomic.AtomicInteger(0)

        /** 宿主 ClassLoader 是否已挂载业务 dex */
        private fun isHostClassLoaderReady(app: Application): Boolean {
            return HOST_READY_CLASSES.any { name ->
                runCatching { Class.forName(name, false, app.classLoader) }.isSuccess
            }
        }

        fun ensureInit(app: Application) {
            if (initialized.get()) return
            // 未就绪时延迟重试，避免用空 ClassLoader 完成初始化后永久锁死
            if (!isHostClassLoaderReady(app) && initAttempts.incrementAndGet() <= MAX_INIT_RETRY) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    ensureInit(app)
                }, 1500L)
                return
            }
            if (!initialized.compareAndSet(false, true)) return
            DouYinMain(app)
        }
    }

    init {
        hostApplication = app
        // Android 17 + Vector legacy 环境下实测：handleLoadPackage 传入的 lp.classLoader
        // 可能被包装成模块自身的 ClassLoader（其 DexPathList 只含模块 APK），
        // 用它查找 DetailActivity / CommentCellAudioView 等宿主类会全部 ClassNotFound，
        // 进而导致所有 Hook（包括评论区语音下载）静默失效。
        // 宿主 Application 的 classLoader 始终指向抖音完整的 Dex 链，这里统一校正 xpler 全局参数；
        // 后续 DexKit 的 getInstance、HookEntity.findClass 都复用该引用。
        runCatching {
            val param = XplerHelper.lparam
            if (param.classLoader !== app.classLoader) {
                XplerLog.i("[DouYinMain] 校正宿主 ClassLoader: ${param.classLoader} -> ${app.classLoader}")
                param.classLoader = app.classLoader
            }
        }.onFailure {
            XplerLog.e(it)
        }
        // 同上环境：xpler 在 handleLoadPackage 阶段把「模块 ClassLoader 的 parent」替换成了
        // XplerClassloader(host=错误的 loader)。HookEntity 里以 `Xxx::class.java` 直接引用的
        // 宿主类（如 MainTabStripScrollView、EmojiDetailDialog）是编译期常量，必须由定义
        // Hook 的模块 ClassLoader 解析，仅修正 lparam.classLoader 无法覆盖这条路径。
        // 这里把模块 ClassLoader 的 parent 直接指回宿主 Application 的 ClassLoader，
        // 模块自身类仍由模块 Dex 负责加载（parent 找不到时会回落自身 findClass）。
        runCatching {
            val moduleLoader = DouYinMain::class.java.classLoader
            if (moduleLoader !== app.classLoader) {
                val parentField = ClassLoader::class.java.getDeclaredField("parent")
                parentField.isAccessible = true
                val currentParent = parentField.get(moduleLoader)
                if (currentParent !== app.classLoader) {
                    parentField.set(moduleLoader, app.classLoader)
                    XplerLog.i("[DouYinMain] 校正模块 ClassLoader parent: ${currentParent?.javaClass?.name} -> ${app.classLoader.javaClass.name}")
                }
            }
        }.onFailure {
            XplerLog.e(it)
        }
        runCatching {
            exportNative(app)

            // 插件化注入
            PluginBridge.init(app, "com.ss.android.ugc.aweme.setting.ui.AboutActivity")
            injectRes(app.resources)

            // 全局Application
            KAppUtils.setApplication(app)
            KActivityUtils.register(app)

            // 日志工具
            XplerLog.setTag("Freedom+")
            KLogCat.init(app)
            KLogCat.setTag("Freedom+")
            // KLogCat.silence() //静默

            // 全局异常捕获工具
            val intent = Intent()
            val className = "${Constant.modulePackage}.activity.ErrorActivity"
            intent.setClassName(Constant.modulePackage, className)
            KAppCrashUtils.init(app, "抖音异常退出!", intent)

            // 高刷功能独立于抖音混淆类与 DexKit 结果。
            HHighRefreshRate(app).install()

            // 定时退出
            initTimedShutdown(app)

            // search and hook
            DexkitBuilder.running(
                app = app,
                // 缓存版本号：改动 DexkitBuilder 里的任何 matcher 都必须递增它，
                // 否则会直接命中旧缓存（缓存里存的是上次搜索结果，含失败时的 "null"），
                // 表现为「改了 matcher 却毫无效果」。
                // 31 -> 32：40.6.0 适配（mainBottomTabView / 评论区三处）
                // 32 -> 33：40.6.0 适配（防撤回 / 表情包 / tabLanding / detailPage / feedAvatar
                //           / autoPlayController / longPressEvent）
                // 33 -> 34：新增评论区语音下载（commentCellAudioView / videoModel）
                // 34 -> 35：Android 17 下 DexKit 搜索结果为空，关键类改为直查兜底，
                //           同时缓存读取增加有效性校验，需强制重建一次缓存
                version = 35,
                searchBefore = {
                    HPhoneWindow()
                    HActivity()
                    // HMainActivity 移至 installHostHooks 延迟挂载：它的 onCreate hook 承担
                    // 「模块 App → 模块设置」跳转检测（startModuleSetting extra），
                    // 启动早期挂载会被冲掉导致设置入口失效
                    HDetailActivity()
                    HLandscapeFeedActivity()
                    HLivePlayActivity()
                    HDisallowInterceptRelativeLayout()
                    HMainTabStripScrollView()
                    HFlippableViewPager()
                    HPlayerController()
                    HPenetrateTouchRelativeLayout()
                    HInteractStickerParent()
                    HGifEmojiDetailActivity()
                    HEmojiDetailDialog()
                    HDialog()
                },
                searchAfter = {
                    // 延迟挂载：抖音启动高峰期（SafeModeV4 / 字节码优化窗口）会在主线程
                    // 做密集的类加载与编译，此阶段挂到宿主类上的 hook 可能被冲掉
                    //（实测：启动即挂载时语音/长按等功能时灵时不灵，而 DexKit 全量搜索
                    //  耗时的那一轮因挂载完成于启动稳定后而一直生效）。
                    //  因此把宿主类 hooks 延迟到主线程稳定后用**异步消息**挂载
                    // （异步消息不受启动期同步屏障阻塞）；双保险间隔投递，幂等只装一次。
                    val hookHandler = android.os.Handler(android.os.Looper.getMainLooper())
                    // 双保险间隔投递：实测挂载必须晚于抖音启动优化完成（约 40–55 秒），
                    // 过早挂载会被冲掉；两张异步消息分别对齐稳定窗口，幂等只装一次。
                    for (delay in longArrayOf(60000L, 75000L)) {
                        val msg = android.os.Message.obtain(hookHandler) {
                            if (search_after_installed.compareAndSet(false, true)) {
                                installHostHooks()
                            }
                        }
                        msg.isAsynchronous = true
                        hookHandler.sendMessageDelayed(msg, delay)
                    }
                }
            )

        }.onFailure {
            XplerLog.e(it)
            KToastUtils.show(app, "Freedom+ Error: ${it.message}")
        }
    }

    /**
     * 宿主类 hooks 统一注册（由 searchAfter 的延迟异步消息调用，幂等只执行一次）。
     * 延迟挂载的原因见 searchAfter 内注释：避开抖音启动高峰期，
     * 该窗口内挂到宿主类上的 hook 可能被字节码优化冲掉。
     */
    private fun installHostHooks() {
        // 每个 Hook 独立兜底：抖音 41.x 的类持续迁移/删除（如 DetailActivity、VerticalViewPager
        // 在部分机型/版本不可见），单个 Hook 在构造阶段抛异常时不能中断后续功能的挂载，
        // 否则排在后面的入口（如评论区语音下载）会被整体跳过。
        fun install(name: String, block: () -> Unit) {
            runCatching(block).onFailure {
                XplerLog.e("[DouYinMain] Hook 挂载失败: $name, ${it.javaClass.name}: ${it.message}")
            }
        }

        install("HCrashTolerance") { HCrashTolerance() }
        install("HMainActivity") { HMainActivity() }
        install("HSideBarNestedScrollView") { HSideBarNestedScrollView() }
        install("HCornerExtensionsPopupWindow") { HCornerExtensionsPopupWindow() }
        install("HMainBottomTabView") { HMainBottomTabView() }
        install("HMainBottomPhotoTab") { HMainBottomPhotoTab() }
        install("HCommentListPageFragment") { HCommentListPageFragment() }
        install("HCommentFeedFragment") { HCommentFeedFragment() }
        // 评论区语音下载（依赖 commentCellAudioView / videoModel 定位结果）
        install("HCommentAudio") { HCommentAudio() }
        install("HConversationFragment") { HConversationFragment() }
        install("HSeekBarSpeedModeBottomMask") { HSeekBarSpeedModeBottomMask() }
        install("HLongPressLayout") { HLongPressLayout() }
        install("HVideoViewHolder") { HVideoViewHolder() }
        install("HFeedPlayerView") { HFeedPlayerView() }
        install("HFeedAvatarPresenter") { HFeedAvatarPresenter() }
        // 底部渐变压暗层只由 HMainActivity 的布局监听在「直播页」上临时抹掉，
        // 不能全局 hook：普通视频页要靠它衬左下角文案，抹了会显得控件发虚。
        // 直播页把「讲解中」底栏上移一条 tab 高度，避免压在选项卡上
        install("HLivePlayerView") { HLivePlayerView() }
        install("HHomeTopTabTouch") { HHomeTopTabTouch() }
        install("HAbstractFeedAdapter") { HAbstractFeedAdapter() }
        install("HVerticalViewPager") { HVerticalViewPager() }
        install("HDetailPageFragment") { HDetailPageFragment() }
        install("HEmojiDetailDialogNew") { HEmojiDetailDialogNew() }
        install("HEmojiPopupWindow") { HEmojiPopupWindow() }
        install("HBottomCtrlBar") { HBottomCtrlBar() }
        install("HMessage") { HMessage() }
        install("HChatListRecyclerViewAdapter") { HChatListRecyclerViewAdapter() }
        install("HChatListRecyclerViewAdapterNew") { HChatListRecyclerViewAdapterNew() }
        install("HChatListRecalledHint") { HChatListRecalledHint() }
        // Feed list sanitizing (whole-table path only, depends on DexKit abstractFeedAdapterClazz)
        install("HFeedAdFilter") { HFeedAdFilter() }
        // Feed source filtering (runs inside the response callback, before the adapter)
        install("HFeedSourceFilter") { HFeedSourceFilter() }
        // 主 feed 数据流探针（诊断，默认关闭）
        install("HFeedBindProbe") { HFeedBindProbe() }
        // 运行时 View 树探针（诊断，默认关闭；用于定位 bottomCtrlBar 等静态无法收敛的控件）
        install("HViewTreeDump") { HViewTreeDump() }
        // 底 bar（相关搜索 / 上升热点）背景透明：挂 FeedCommonBottomBarPresenter 宿主
        install("HBottomBarBackground") { HBottomBarBackground() }
        // 地点等锚点卡片底色透明：直接拦 RoundedLinearLayout 的背景设置，避免先露底再变透明
        install("HAnchorBackground") { HAnchorBackground() }
        // 广告拦截：不依赖 DexKit 结果，放最后执行
        install("HAdBlock") { HAdBlock() }
    }

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    private fun exportNative(app: Application) {
        val abi = if (KAppUtils.is64BitDalvik()) "arm64-v8a" else "armeabi-v7a"
        val libDir = ConfigV1.getConfigDir(app).child("lib").need()
        val libDexkit = libDir.child("libdexkit.so")
        val libMmkv = libDir.child("libmmkv.so")

        if (!libDexkit.exists() || !libMmkv.exists()) {
            val dexkitSo = "lib/${abi}/libdexkit.so"
            val mmkbSo = "lib/${abi}/libmmkv.so"

            val zipFile = ZipFile(XplerModule.modulePath)
            zipFile.getInputStream(zipFile.getEntry(dexkitSo)).use { input ->
                libDexkit.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            zipFile.getInputStream(zipFile.getEntry(mmkbSo)).use { input ->
                libMmkv.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }

        System.load(libDexkit.absolutePath)
        ConfigV1.initialize(app) { _ ->
            System.load(libMmkv.absolutePath)
        }
    }

    @Synchronized
    private fun initTimedShutdown(app: Application) {
        val config = ConfigV1.get()
        if (!config.isTimedExit) {
            return
        }

        val timedExit = config.timedShutdownValue[0] * 60 * 1000L
        val freeExit = config.timedShutdownValue[1] * 60 * 1000L

        if (timedExit >= 60 * 1000L * 3) {
            timerExitHelper = TimerExitHelper(app, timedExit, config.keepAppBackend) {
                val second = it / 1000L
                if (second == 30L) {
                    KToastUtils.show(app, "抖音将在30秒后定时退出")
                }
                if (second <= 5) {
                    KToastUtils.show(app, "定时退出倒计时${second}s")
                }

                // KLogCat.d("定时退出进行中: ${second}s")
            }
        }

        if (freeExit >= 60 * 1000L * 3) {
            freeExitHelper = TimerExitHelper(app, freeExit, config.keepAppBackend) {
                val second = it / 1000L
                if (second == 30L) {
                    KToastUtils.show(app, "长时间无操作, 抖音将在30秒后空闲退出")
                }
                if (second <= 5) {
                    KToastUtils.show(app, "空闲退出倒计时${second}s")
                }

                // KLogCat.d("空闲退出进行中: ${second}s")
            }
        }
    }
}