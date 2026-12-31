package io.github.fplus.core.hook

import android.annotation.SuppressLint
import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Process
import android.system.Os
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
import io.github.fplus.core.helper.NativeLibraryCache
import io.github.fplus.core.helper.TimerExitHelper
import io.github.fplus.core.hook.logic.gif.NativeEmojiPalette
import io.github.fplus.plugin.injectRes
import io.github.fplus.plugin.proxy.v1.PluginBridge
import io.github.xpler.core.XplerLog
import io.github.xpler.core.XplerModule
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

class DouYinMain(private val app: Application) {
    companion object {
        var timerExitHelper: TimerExitHelper? = null
        var freeExitHelper: TimerExitHelper? = null
    }

    init {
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
                // 33 -> 34：重启入口限定 static void Context，排除实例方法造成的多匹配。
                // 34 -> 35：音乐唱片 GL getter 纳入共享定位和缓存。
                // 35 -> 36：longPressEvent 改为跨版本动态接口定位 + 多级回退（修复 38.6.0 等版本失配）。
                version = 36,
                searchBefore = {
                    HPhoneWindow()
                    HActivity()
                    HMainActivity()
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
                    HCrashTolerance()
                    HAdFeedAigcLayoutGuard()
                    HSideBarNestedScrollView()
                    HCornerExtensionsPopupWindow()
                    HMainBottomTabView()
                    HMainBottomPhotoTab()
                    HCommentListPageFragment()
                    HCommentFeedFragment()
                    HCommentAudio()
                    HConversationFragment()
                    HSeekBarSpeedModeBottomMask()
                    HLongPressLayout()
                    HVideoViewHolder()
                    // 音乐唱片半透明修复及独立转动偏好，默认保留宿主转动行为。
                    HMusicPlateControl()
                    HFeedPlayerView()
                    HFeedAvatarPresenter()
                    // 底部渐变压暗层只由 HMainActivity 的布局监听在「直播页」上临时抹掉，
                    // 不能全局 hook：普通视频页要靠它衬左下角文案，抹了会显得控件发虚。
                    // 直播页把「讲解中」底栏上移一条 tab 高度，避免压在选项卡上
                    HLivePlayerView()
                    HHomeTopTabTouch()
                    HAbstractFeedAdapter()
                    HVerticalViewPager()
                    HDetailPageFragment()
                    HEmojiDetailDialogNew()
                    HEmojiPopupWindow()
                    HBottomCtrlBar()
                    HMessage()
                    HChatListRecyclerViewAdapter()
                    HChatListRecyclerViewAdapterNew()
                    HChatListRecalledHint()
                    // Feed list sanitizing (whole-table path only, depends on DexKit abstractFeedAdapterClazz)
                    HFeedAdFilter()
                    // Feed source filtering (runs inside the response callback, before the adapter)
                    HFeedSourceFilter()
                    // 主 feed 数据流探针（诊断，默认关闭）
                    HFeedBindProbe()
                    // 运行时 View 树探针（诊断，默认关闭；用于定位 bottomCtrlBar 等静态无法收敛的控件）
                    HViewTreeDump()
                    // 底 bar（相关搜索 / 上升热点）背景透明：挂 FeedCommonBottomBarPresenter 及 FeedSearchBaseBarPresenter 宿主
                    HBottomBarBackground()
                    // 地点等锚点卡片底色透明：直接拦 RoundedLinearLayout 的背景设置，避免先露底再变透明
                    HAnchorBackground()
                    // 广告拦截：不依赖 DexKit 结果，放最后执行
                    HAdBlock()
                }
            )

        }.onFailure {
            XplerLog.e(it)
            KToastUtils.show(app, "Freedom+ Error: ${it.message}")
        }
    }

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    private fun exportNative(app: Application) {
        val libDir = ConfigV1.getConfigDir(app).child("lib").need()
        val libDexkit = libDir.child("libdexkit.so")
        val libMmkv = libDir.child("libmmkv.so")
        val libEmoji = libDir.child("libfreedom_emoji.so")
        ZipFile(XplerModule.modulePath).use { zip ->
            val processAbis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
            val abi = processAbis.firstOrNull { candidate ->
                zip.getEntry("lib/$candidate/libdexkit.so") != null &&
                    zip.getEntry("lib/$candidate/libmmkv.so") != null &&
                    zip.getEntry("lib/$candidate/libfreedom_emoji.so") != null
            } ?: error("模块未包含当前进程的原生库：${processAbis.joinToString()}")
            for (target in listOf(libDexkit, libMmkv, libEmoji)) {
                val entry = checkNotNull(zip.getEntry("lib/$abi/${target.name}"))
                if (NativeLibraryCache.matches(target, entry.size, entry.crc)) continue
                val temporary = File.createTempFile(".${target.name}-", ".part", libDir)
                try {
                    FileOutputStream(temporary).use { output ->
                        zip.getInputStream(entry).use { it.copyTo(output) }
                        output.fd.sync()
                    }
                    check(NativeLibraryCache.matches(temporary, entry.size, entry.crc)) { "原生库提取校验失败" }
                    // 同目录原子替换；已映射旧库的其它进程仍保留原 inode，不截断其内容。
                    Os.rename(temporary.absolutePath, target.absolutePath)
                } finally {
                    temporary.delete()
                }
            }
        }

        System.load(libDexkit.absolutePath)
        check(NativeEmojiPalette.load(libEmoji.absolutePath)) { "表情原生调色板初始化失败" }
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
