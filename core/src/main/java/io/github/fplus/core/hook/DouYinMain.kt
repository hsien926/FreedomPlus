package io.github.fplus.core.hook

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Bundle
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
import io.github.fplus.core.helper.ModuleSettingHelper
import io.github.fplus.core.helper.TimerExitHelper
import io.github.fplus.core.hook.logic.ClipboardLogic
import io.github.fplus.plugin.injectRes
import io.github.fplus.plugin.proxy.v1.PluginBridge
import io.github.xpler.core.XplerHelper
import io.github.xpler.core.XplerLog
import io.github.xpler.core.XplerModule
import io.github.xpler.xapi.XC_MethodHook
import io.github.xpler.xapi.XposedBridge
import io.github.xpler.xapi.XposedHelpers
import java.io.File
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

        // 宿主类 hooks 的已安装标记：多批次延迟挂载时避免重复注册，
        // 同时允许构造失败（宿主类/DexKit 结果尚未就绪）的 Hook 在后续批次重试。
        private val installed_host_hooks = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        // installHostHooks 批次计数（用于日志区分首轮与补挂轮次）
        private val install_batch = java.util.concurrent.atomic.AtomicInteger(0)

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

        /** 宿主主页（模块设置跳转的落点） */
        private const val MAIN_ACTIVITY_NAME = "com.ss.android.ugc.aweme.main.MainActivity"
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
            XplerLog.i("[DouYinMain] init-step 1/5: exportNative")
            exportNative(app)

            // 插件化注入
            XplerLog.i("[DouYinMain] init-step 2/5: PluginBridge/injectRes")
            PluginBridge.init(app, "com.ss.android.ugc.aweme.setting.ui.AboutActivity")
            XplerLog.i("[DouYinMain] init-step 2.1/5: PluginBridge 完成")
            injectRes(app.resources)
            XplerLog.i("[DouYinMain] init-step 2.2/5: injectRes 完成")

            // 模块设置跳转必须在 MainActivity.onCreate 之前就位：
            // 从模块 App 点「模块设置」时抖音可能刚被冷启动，此时 installHostHooks（60s 后）
            // 还没挂上 HMainActivity，只会看到抖音主界面/关于页。这里在 Application.onCreate
            // 阶段先补一个只负责该跳转的早期 Hook，正常期仍由 HMainActivity 接管（标记消费，
            // 不会重复跳转）。
            installEarlyModuleSettingHook()
            XplerLog.i("[DouYinMain] init-step 2.3/5: 早期设置入口完成")

            // 全局Application
            KAppUtils.setApplication(app)
            KActivityUtils.register(app)
            XplerLog.i("[DouYinMain] init-step 2.4/5: Application 工具完成")

            // 日志工具
            XplerLog.setTag("Freedom+")
            KLogCat.init(app)
            KLogCat.setTag("Freedom+")
            XplerLog.i("[DouYinMain] init-step 2.5/5: 日志工具完成")
            // KLogCat.silence() //静默

            // 分享链接下载：进程内全局剪贴板监听，只在前台生效。
            // 原先由各页面在 onResume/onPause 注册注销，分享面板压住宿主页面或未挂 Hook
            // 的页面（搜索等）都会漏触发，图文作品复制链接后没有任何反应。
            XplerLog.i("[DouYinMain] 注册全局分享下载监听")
            runCatching { ClipboardLogic.register(app) }.onFailure { XplerLog.e(it) }
            XplerLog.i("[DouYinMain] init-step 2.6/5: 剪贴板监听完成")

            // 全局异常捕获工具
            val intent = Intent()
            val className = "${Constant.modulePackage}.activity.ErrorActivity"
            intent.setClassName(Constant.modulePackage, className)
            KAppCrashUtils.init(app, "抖音异常退出!", intent)
            XplerLog.i("[DouYinMain] init-step 2.7/5: 崩溃容错完成")

            // 高刷功能独立于抖音混淆类与 DexKit 结果。
            XplerLog.i("[DouYinMain] init-step 3/5: 高刷")
            HHighRefreshRate(app).install()

            // 定时退出
            XplerLog.i("[DouYinMain] init-step 4/5: 定时退出")
            initTimedShutdown(app)

            // search and hook
            XplerLog.i("[DouYinMain] init-step 5/5: DexkitBuilder")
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
                    // 逐条分步日志：定位初始化在哪个 hook 构造上卡住
                    // （41.x 实测出现过初始化阻塞在 searchBefore 内部的情况）
                    val steps: List<Pair<String, () -> Unit>> = listOf(
                        "HPhoneWindow" to { HPhoneWindow() },
                        "HActivity" to { HActivity() },
                        // 主界面 Hook 尽早挂载：顶部/底部导航、沉浸与直播页处理都依赖
                        // 宿主的 onCreate/onResume，晚于宿主首轮回调时本轮不生效。
                        "HMainActivity" to { HMainActivity() },
                        "HLandscapeFeedActivity" to { HLandscapeFeedActivity() },
                        "HLivePlayActivity" to { HLivePlayActivity() },
                        "HDisallowInterceptRelativeLayout" to { HDisallowInterceptRelativeLayout() },
                        "HMainTabStripScrollView" to { HMainTabStripScrollView() },
                        "HFlippableViewPager" to { HFlippableViewPager() },
                        "HPlayerController" to { HPlayerController() },
                        "HPenetrateTouchRelativeLayout" to { HPenetrateTouchRelativeLayout() },
                        "HInteractStickerParent" to { HInteractStickerParent() },
                        "HGifEmojiDetailActivity" to { HGifEmojiDetailActivity() },
                        "HEmojiDetailDialog" to { HEmojiDetailDialog() },
                        "HDialog" to { HDialog() },
                        // 长按菜单同样尽早挂载：长按下载/隐藏入口依赖它
                        "HLongPressLayout" to { HLongPressLayout() },
                        // 语音下载放在 searchBefore 最后挂载：类名直查不依赖 DexKit 结果，
                        // 启动后 1 秒内即可用，不再等 DexKit 扫描完（约 60-90s）。
                        // 放在最后是为了不与前面的宿主类 hook 争抢安装时机。
                        "HCommentAudio" to { HCommentAudio() },
                    )
                    for ((name, block) in steps) {
                        XplerLog.i("[DouYinMain] searchBefore: $name")
                        installHostHook(name) { block() }
                    }
                    XplerLog.i("[DouYinMain] searchBefore 全部完成")
                },
                searchAfter = {
                    // DexKit 搜索结束后立即进入挂载窗口：首批 1 秒后挂载，保证
                    // 分享下载/崩溃容错/评论语音等功能在启动数秒内可用。
                    // 后续批次只补挂上一批构造失败的 Hook（宿主类或 DexKit 结果
                    // 尚未就绪），已成功的由 installed_host_hooks 去重，不会重复注册。
                    // 使用异步消息，避免被抖音启动期的同步屏障阻塞。
                    val hookHandler = android.os.Handler(android.os.Looper.getMainLooper())
                    for (delay in longArrayOf(1000L, 3000L, 8000L, 20000L, 45000L, 60000L)) {
                        val msg = android.os.Message.obtain(hookHandler) {
                            installHostHooks()
                        }
                        msg.isAsynchronous = true
                        hookHandler.sendMessageDelayed(msg, delay)
                    }
                }
            )
            XplerLog.i("[DouYinMain] init-step 5/5: DexkitBuilder 完成")

        }.onFailure {
            XplerLog.e(it)
            XplerLog.i("[DouYinMain] init-step 失败: ${it.javaClass.name}: ${it.message}")
            KToastUtils.show(app, "Freedom+ Error: ${it.message}")
        }
    }

    /**
     * 宿主类 hooks 统一注册（由 searchAfter 的多批次异步消息调用）。
     *
     * 首批在 DexKit 搜索结束后约 1 秒执行，保证功能在启动数秒内可用；
     * 后续批次仅补挂构造失败的 Hook，已成功的通过 [installHostHook] 去重。
     */
    private fun installHostHooks() {
        val batch = install_batch.incrementAndGet()
        XplerLog.i("[DouYinMain] installHostHooks 批次#$batch 开始挂载宿主类 hooks")
        // 每个 Hook 独立兜底：抖音 41.x 的类持续迁移/删除（如 DetailActivity、VerticalViewPager
        // 在部分机型/版本不可见），单个 Hook 在构造阶段抛异常时不能中断后续功能的挂载，
        // 否则排在后面的入口（如评论区语音下载）会被整体跳过。
        // HMainActivity / HLongPressLayout / HCommentAudio 已在 searchBefore 早期挂载，
        // 这里不再重复注册（[installHostHook] 幂等，调用会被直接跳过）。

        installHostHook("HCrashTolerance") { HCrashTolerance() }
        installHostHook("HSideBarNestedScrollView") { HSideBarNestedScrollView() }
        installHostHook("HCornerExtensionsPopupWindow") { HCornerExtensionsPopupWindow() }
        installHostHook("HMainBottomTabView") { HMainBottomTabView() }
        installHostHook("HMainBottomPhotoTab") { HMainBottomPhotoTab() }
        installHostHook("HCommentListPageFragment") { HCommentListPageFragment() }
        installHostHook("HCommentFeedFragment") { HCommentFeedFragment() }
        // 评论区语音下载已在 searchBefore 阶段早期挂载；此处仅作失败兜底重试
        installHostHook("HCommentAudio") { HCommentAudio() }
        installHostHook("HConversationFragment") { HConversationFragment() }
        installHostHook("HSeekBarSpeedModeBottomMask") { HSeekBarSpeedModeBottomMask() }
        installHostHook("HVideoViewHolder") { HVideoViewHolder() }
        installHostHook("HFeedPlayerView") { HFeedPlayerView() }
        installHostHook("HFeedAvatarPresenter") { HFeedAvatarPresenter() }
        // 底部渐变压暗层只由 HMainActivity 的布局监听在「直播页」上临时抹掉，
        // 不能全局 hook：普通视频页要靠它衬左下角文案，抹了会显得控件发虚。
        // 直播页把「讲解中」底栏上移一条 tab 高度，避免压在选项卡上
        installHostHook("HLivePlayerView") { HLivePlayerView() }
        installHostHook("HHomeTopTabTouch") { HHomeTopTabTouch() }
        installHostHook("HAbstractFeedAdapter") { HAbstractFeedAdapter() }
        installHostHook("HVerticalViewPager") { HVerticalViewPager() }
        installHostHook("HDetailPageFragment") { HDetailPageFragment() }
        installHostHook("HEmojiDetailDialogNew") { HEmojiDetailDialogNew() }
        installHostHook("HEmojiPopupWindow") { HEmojiPopupWindow() }
        installHostHook("HBottomCtrlBar") { HBottomCtrlBar() }
        installHostHook("HMessage") { HMessage() }
        installHostHook("HChatListRecyclerViewAdapter") { HChatListRecyclerViewAdapter() }
        installHostHook("HChatListRecyclerViewAdapterNew") { HChatListRecyclerViewAdapterNew() }
        installHostHook("HChatListRecalledHint") { HChatListRecalledHint() }
        // Feed list sanitizing (whole-table path only, depends on DexKit abstractFeedAdapterClazz)
        installHostHook("HFeedAdFilter") { HFeedAdFilter() }
        // Feed source filtering (runs inside the response callback, before the adapter)
        installHostHook("HFeedSourceFilter") { HFeedSourceFilter() }
        // 主 feed 数据流探针（诊断，默认关闭）
        installHostHook("HFeedBindProbe") { HFeedBindProbe() }
        // 运行时 View 树探针（诊断，默认关闭；用于定位 bottomCtrlBar 等静态无法收敛的控件）
        installHostHook("HViewTreeDump") { HViewTreeDump() }
        // 底 bar（相关搜索 / 上升热点）背景透明：挂 FeedCommonBottomBarPresenter 宿主
        installHostHook("HBottomBarBackground") { HBottomBarBackground() }
        // 地点等锚点卡片底色透明：直接拦 RoundedLinearLayout 的背景设置，避免先露底再变透明
        installHostHook("HAnchorBackground") { HAnchorBackground() }
        // 广告拦截：不依赖 DexKit 结果，放最后执行
        installHostHook("HAdBlock") { HAdBlock() }
    }

    /**
     * 宿主类 Hook 的单次安装保护。
     *
     * - 已成功安装的 Hook 直接跳过，避免多批次挂载产生双份回调；
     * - 构造失败（宿主类或 DexKit 结果尚未就绪）时移除标记，由后续批次自动重试。
     */
    private fun installHostHook(name: String, block: () -> Unit) {
        if (!installed_host_hooks.add(name)) return
        runCatching(block).onFailure {
            installed_host_hooks.remove(name)
            XplerLog.e("[DouYinMain] Hook 挂载失败: $name, ${it.javaClass.name}: ${it.message}")
        }
    }

    /**
     * 早期挂载「模块设置」跳转 Hook。
     *
     * 只做 [ModuleSettingHelper.handleLaunchExtra] 这一件事，不承担其它宿主 UI Hook，
     * 因此可以安全地在启动早期挂载；与 HMainActivity 的同类 Hook 通过消费
     * `startModuleSetting` 标记保证幂等。
     */
    private fun installEarlyModuleSettingHook() {
        runCatching {
            val main_activity = Class.forName(MAIN_ACTIVITY_NAME, false, hostApplication?.classLoader)
            val onCreate = XposedHelpers.findMethodExact(main_activity, "onCreate", Bundle::class.java)
            XposedBridge.hookMethod(onCreate, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    runCatching { ModuleSettingHelper.handleLaunchExtra(activity, null) }
                        .onFailure { XplerLog.e(it) }
                }
            })
            runCatching {
                val onNewIntent =
                    XposedHelpers.findMethodExact(main_activity, "onNewIntent", Intent::class.java)
                XposedBridge.hookMethod(onNewIntent, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        val intent = param.args.getOrNull(0) as? Intent
                        runCatching { ModuleSettingHelper.handleLaunchExtra(activity, intent) }
                            .onFailure { XplerLog.e(it) }
                    }
                })
            }.onFailure { XplerLog.e(it) }
            XplerLog.i("[DouYinMain] 模块设置跳转 Hook 已提前挂载")
        }.onFailure {
            XplerLog.e("[DouYinMain] 模块设置跳转 Hook 挂载失败: ${it.javaClass.name}: ${it.message}")
        }
    }

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    private fun exportNative(app: Application) {
        val libDir = ConfigV1.getConfigDir(app).child("lib").need()
        val moduleApk = XplerModule.modulePath
        check(moduleApk.isNotEmpty()) { "模块 APK 路径为空，无法释放原生库" }

        val zipFile = ZipFile(moduleApk)
        val abi: String
        try {
            // 按设备真实 ABI 选择库目录，兼容 arm64 / armv7 / x86_64 / x86（模拟器）。
            // 旧实现只按 VMRuntime 位数在 arm64/armv7 间二选一：x86 模拟器，以及
            // Android 17 / 定制 ROM 收紧隐藏 API 导致位数误判时，会选到错误 ABI 而
            // 让 System.load 直接失败，模块初始化随之中断。
            abi = selectNativeAbi(zipFile)
                ?: throw IllegalStateException(
                    "模块 APK 内没有匹配当前进程的原生库，设备 ABI=${Build.SUPPORTED_ABIS.joinToString()}"
                )
            XplerLog.i(
                "[DouYinMain] native abi=$abi is64Bit=${KAppUtils.is64BitDalvik()} " +
                    "sdk=${Build.VERSION.SDK_INT}"
            )

            // 16 KB 页兼容：模块升级后 APK 内的 .so 会被替换，仅判断文件是否存在会继续复用
            // 旧版（4 KB 对齐）库，导致在 16 KB 页设备上加载失败。这里按文件大小差异判断，
            // 本地副本与 APK 内不一致时重新提取。
            extractNativeLib(zipFile, "lib/$abi/libdexkit.so", libDir.child("libdexkit.so"))
            extractNativeLib(zipFile, "lib/$abi/libmmkv.so", libDir.child("libmmkv.so"))
        } finally {
            zipFile.close()
        }

        System.load(libDir.child("libdexkit.so").absolutePath)
        ConfigV1.initialize(app) { _ ->
            System.load(libDir.child("libmmkv.so").absolutePath)
        }
    }

    /**
     * 选择 APK 内可用的原生库 ABI。
     *
     * 先按当前进程位数过滤，再按 [Build.SUPPORTED_ABIS] 顺序取第一个同时包含
     * libdexkit.so 与 libmmkv.so 的目录，避免在 x86 模拟器或 32 位兼容进程上
     * 误选 64 位库导致加载失败。
     */
    private fun selectNativeAbi(zipFile: ZipFile): String? {
        val is64Bit = KAppUtils.is64BitDalvik()
        val supported = Build.SUPPORTED_ABIS.toList()
        val abi64 = Build.SUPPORTED_64_BIT_ABIS.toSet()
        val ordered = supported.filter { (it in abi64) == is64Bit } + supported
        val candidates = ordered + listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        return candidates.distinct().firstOrNull { abi ->
            zipFile.getEntry("lib/$abi/libdexkit.so") != null &&
                zipFile.getEntry("lib/$abi/libmmkv.so") != null
        }
    }

    /**
     * 将 APK 内的原生库释放到模块私有目录。
     *
     * 先写临时文件再原子改名，避免抖音多进程并发初始化时把目标 .so 覆盖成半截文件。
     */
    private fun extractNativeLib(zipFile: ZipFile, entryName: String, target: File) {
        val entry = zipFile.getEntry(entryName)
            ?: throw IllegalStateException("模块 APK 缺少原生库: $entryName")
        if (target.exists() && target.length() == entry.size) return

        val parent = target.parentFile
            ?: throw IllegalStateException("原生库目录无效: $target")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("无法创建原生库目录: $parent")
        }

        val temp = File(parent, "${target.name}.tmp.${android.os.Process.myPid()}")
        try {
            zipFile.getInputStream(entry).use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            }
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
            }
        } finally {
            if (temp.exists()) temp.delete()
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