package io.github.fplus.core.config

import android.content.Context
import android.os.Environment
import com.freegang.extension.child
import com.freegang.extension.getStringOrDefault
import com.freegang.extension.parseJSON
import com.freegang.extension.storageRootFile
import com.tencent.mmkv.MMKV
import com.tencent.mmkv.MMKV.LibLoader
import io.github.webdav.WebDav
import io.github.fplus.core.helper.HighRefreshConfigClient
import io.github.fplus.core.helper.LongPressAction
import io.github.fplus.core.helper.LongPressPolicy
import io.github.fplus.core.helper.MusicPlatePolicy
import org.json.JSONObject
import java.io.File

class ConfigV1 private constructor() {
    data class Version(
        var versionName: String = "", // 版本名称
        var versionCode: Long = 0L, // 版本代码
        var dyVersionName: String = "", // 抖音版本名称
        var dyVersionCode: Long = 0L, // 抖音版本代码
    )

    companion object {
        private const val KEY_VIDEO_OPTION_BAR_KEYWORDS = "videoOptionBarFilterKeywords"
        private const val DEFAULT_VIDEO_OPTION_BAR_KEYWORDS = "拍同款，玩同款，推荐"
        private const val KEY_VIDEO_OPTION_BAR_KEYWORDS_MIGRATED = "videoOptionBarFilterKeywordsMigratedV2"
        private const val KEY_VIDEO_OPTION_BAR_KEYWORDS_MIGRATED_V3 = "videoOptionBarFilterKeywordsMigratedV3"
        private const val KEY_VIDEO_OPTION_BAR_KEYWORDS_MIGRATED_V4 = "videoOptionBarFilterKeywordsMigratedV4"
        private const val KEY_LONG_PRESS_MIGRATED = "longPressActionsMigratedV1"
        private const val KEY_LONG_PRESS_NEW_ENABLED = "isCustomLongPress"
        private const val KEY_LONG_PRESS_NEW_TOP = "longPressTopAction"
        private const val KEY_LONG_PRESS_NEW_BOTTOM = "longPressBottomAction"

        private val mmkv by lazy { MMKV.defaultMMKV() }

        private val config by lazy { ConfigV1() }

        @Volatile
        private var high_refresh_context: Context? = null

        private val high_refresh_lock = Any()
        private const val high_refresh_pending_key = "isHighRefreshRate.pendingSync"

        fun getFreedomDir(context: Context): File {
            return context.applicationContext.storageRootFile
                .child(Environment.DIRECTORY_DOWNLOADS)
                .child("Freedom")
        }

        fun getConfigDir(context: Context): File {
            // return getFreedomDir(context).child(".config")
            return context.filesDir.child("fplus")
        }

        fun initialize(context: Context, libLoader: LibLoader? = null) {
            MMKV.initialize(context, getConfigDir(context).absolutePath, libLoader)
            migrateLongPressConfigIfNeeded()
            high_refresh_context = context.applicationContext
        }

        fun clear(context: Context) {
            mmkv.clearAll()
            // clear 后按首次启动语义重建长按默认键，避免旧键迁移逻辑在下一次访问时产生歧义。
            initializeLongPressConfigIfNeeded()
            get().isHighRefreshRate = false
            getFreedomDir(context).deleteRecursively()
        }

        private fun migrateLongPressConfigIfNeeded() {
            if (mmkv.getBoolean(KEY_LONG_PRESS_MIGRATED, false)) return
            initializeLongPressConfigIfNeeded()
        }

        private fun initializeLongPressConfigIfNeeded() {
            val hasAnyNewConfig = mmkv.contains(KEY_LONG_PRESS_NEW_ENABLED) ||
                mmkv.contains(KEY_LONG_PRESS_NEW_TOP) ||
                mmkv.contains(KEY_LONG_PRESS_NEW_BOTTOM)
            val hasLegacyConfig = mmkv.contains("isLongPressSetting") ||
                mmkv.contains("isNeatMode") ||
                mmkv.contains("longPressMode")

            val legacy = if (hasLegacyConfig) {
                LongPressPolicy.LegacyConfig(
                    isLongPressSetting = mmkv.getBoolean("isLongPressSetting", true),
                    isNeatMode = mmkv.getBoolean("isNeatMode", false),
                    longPressMode = mmkv.getBoolean("longPressMode", false),
                )
            } else {
                null
            }
            val migrated = LongPressPolicy.migrateLegacyConfig(legacy, hasAnyNewConfig)
            if (migrated != null) {
                mmkv.putBoolean(KEY_LONG_PRESS_NEW_ENABLED, migrated.enabled)
                mmkv.putInt(KEY_LONG_PRESS_NEW_TOP, migrated.topAction.code)
                mmkv.putInt(KEY_LONG_PRESS_NEW_BOTTOM, migrated.bottomAction.code)
            } else if (!hasAnyNewConfig) {
                mmkv.putBoolean(KEY_LONG_PRESS_NEW_ENABLED, LongPressPolicy.DEFAULT_ENABLED)
                mmkv.putInt(KEY_LONG_PRESS_NEW_TOP, LongPressPolicy.DEFAULT_TOP_ACTION.code)
                mmkv.putInt(KEY_LONG_PRESS_NEW_BOTTOM, LongPressPolicy.DEFAULT_BOTTOM_ACTION.code)
            }
            mmkv.putBoolean(KEY_LONG_PRESS_MIGRATED, true)
        }

        fun get() = config
    }

    /// 视频/图文/音乐下载
    var isDownload: Boolean = false
        get() {
            field = mmkv.getBoolean("isDownload", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isDownload", value)
            field = value
        }

    /// 按视频创作者单独创建文件夹
    var ownerDir: Boolean = false
        get() {
            field = mmkv.getBoolean("ownerDir", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("ownerDir", value)
            field = value
        }

    /// 通知栏下载
    var notificationDownload: Boolean = false
        get() {
            field = mmkv.getBoolean("notificationDownload", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("notificationDownload", value)
            field = value
        }

    /// 实况/动图保存视频（关：只存静态图；开：存其短视频）
    var isLivePhotoVideo: Boolean = false
        get() {
            field = mmkv.getBoolean("isLivePhotoVideo", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isLivePhotoVideo", value)
            field = value
        }

    /// 复制链接时弹出下载
    var copyLinkDownload: Boolean = false
        get() {
            field = mmkv.getBoolean("copyLinkDownload", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("copyLinkDownload", value)
            field = value
        }

    /// 视频编码 [Auto, H265, H264]
    var videoCoding: String = "H265"
        get() {
            field = mmkv.getString("videoCoding", "H265")!!
            return field
        }
        set(value) {
            mmkv.putString("videoCoding", value)
            field = value
        }

    /// 表情包/评论区视频、图片保存
    var isEmojiDownload: Boolean = false
        get() {
            field = mmkv.getBoolean("isEmojiDownload", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isEmojiDownload", value)
            field = value
        }

    /// 震动反馈
    var vibrate: Boolean = false
        get() {
            field = mmkv.getBoolean("vibrate", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("vibrate", value)
            field = value
        }

    /// 下载动图格式（跟随源 / GIF / MP4），存的是 `EmojiAnimateFormat.label`
    var emojiAnimateFormat: String = EmojiAnimateFormat.SOURCE.label
        get() {
            field = mmkv.getString(
                "emojiAnimateFormat",
                EmojiAnimateFormat.SOURCE.label
            ) ?: EmojiAnimateFormat.SOURCE.label
            return field
        }
        set(value) {
            val normalized = EmojiAnimateFormat.fromLabel(value).label
            mmkv.putString("emojiAnimateFormat", normalized)
            field = normalized
        }

    /// 首页控件半透明
    var isTranslucent: Boolean = false
        get() {
            field = mmkv.getBoolean("isTranslucent", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isTranslucent", value)
            field = value
        }

    /// 首页控件透明度 [顶部导航, 视频控件, 视频控件右侧, 底部导航]
    var translucentValue: List<Int> = listOf(50, 50, 50, 50)
        get() {
            field = mmkv.getString("translucentValue", "50, 50, 50, 50")!!
                .split(",")
                .map { it.trim().toInt() }

            return if (field.size == 3) {
                listOf(field[0], field[1], field[1], field[2])
            } else {
                field
            }
        }
        set(value) {
            mmkv.putString("translucentValue", value.joinToString())
            field = value
        }

    /// 双击屏幕响应类型
    var isDoubleClickType: Boolean = false
        get() {
            field = mmkv.getBoolean("isDoubleClickType", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isDoubleClickType", value)
            field = value
        }

    /// 双击响应类型: 1=打开评论, 2=点赞视频
    var doubleClickType: Int = 2
        get() {
            field = mmkv.getInt("doubleClickType", 2)
            return field
        }
        set(value) {
            mmkv.putInt("doubleClickType", value)
            field = value
        }

    /// 双击打开评论区后暂停播放（false=继续播放，默认）
    var doubleClickPauseVideo: Boolean = false
        get() {
            field = mmkv.getBoolean("doubleClickPauseVideo", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("doubleClickPauseVideo", value)
            field = value
        }

    /// 视频时长超过10分钟提示
    var isLongtimeVideoToast: Boolean = false
        get() {
            field = mmkv.getBoolean("isLongtimeVideoToast", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isLongtimeVideoToast", value)
            field = value
        }

    /// 隐藏顶部tab
    var isHideTopTab: Boolean = false
        get() {
            field = mmkv.getBoolean("isHideTopTab", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isHideTopTab", value)
            field = value
        }

    /// 隐藏顶部tab包含的关键字, 逗号隔开
    var hideTopTabKeywords: String = "经验, 探索, 商城"
        get() {
            field = mmkv.getString("hideTopTabKeywords", "经验, 探索, 商城")!!
            return field
        }
        set(value) {
            mmkv.putString("hideTopTabKeywords", value)
            field = value
        }

    /// 隐藏底部tab
    var isHideBottomTab: Boolean = false
        get() {
            field = mmkv.getBoolean("isHideBottomTab", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isHideBottomTab", value)
            field = value
        }

    /// 隐藏底部tab包含的关键字, 逗号隔开
    var hideBottomTabKeywords: String = "商城, 朋友, 消息"
        get() {
            field = mmkv.getString("hideBottomTabKeywords", "商城, 朋友, 消息")!!
            return field
        }
        set(value) {
            mmkv.putString("hideBottomTabKeywords", value)
            field = value
        }

    /// 隐藏底部加号按钮
    var isHidePhotoButton: Boolean = false
        get() {
            field = mmkv.getBoolean("issHidePhotoButton", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("issHidePhotoButton", value)
            field = value
        }

    /// 底部加号按钮拍摄按钮状态: 0=显示占位按钮[允许拍摄]; 1=显示占位按钮[不允许拍摄]; 2=隐藏占位按钮[不显示]
    var photoButtonType: Int = 2
        get() {
            field = mmkv.getInt("photoButtonType", 2)
            return field
        }
        set(value) {
            mmkv.putInt("photoButtonType", value)
            field = value
        }

    /// 手势误触复确认
    var isPreventAccidentalTouch: Boolean = false
        get() {
            field = mmkv.getBoolean("isPreventAccidentalTouch", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isPreventAccidentalTouch", value)
            field = value
        }

    /// 视频左右两侧控制栏
    var isVideoOptionBarFilter: Boolean = false
        get() {
            field = mmkv.getBoolean("isVideoOptionBarFilter", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isVideoOptionBarFilter", value)
            field = value
        }

    /// 左右两侧控制栏类型关键字
    val videoOptionBarFilterTypes =
        setOf("头像", "喜欢", "评论", "收藏", "分享", "拍同款", "玩同款", "推荐", "音乐")

    /// 左右两侧控制栏隐藏关键字
    var videoOptionBarFilterKeywords: String = DEFAULT_VIDEO_OPTION_BAR_KEYWORDS
        get() {
            field = migrateVideoOptionBarFilterKeywords(
                mmkv.getString(KEY_VIDEO_OPTION_BAR_KEYWORDS, DEFAULT_VIDEO_OPTION_BAR_KEYWORDS)!!
            )
            return field
        }
        set(value) {
            mmkv.putString(KEY_VIDEO_OPTION_BAR_KEYWORDS, value)
            field = value
        }

    /**
     * 一次性迁移老关键字。
     *
     * 现版抖音已经没有「少推荐」，同一位置改叫「玩同款」，所以把残留的「少推荐」丢掉、
     * 补上「玩同款」。只跑一次（写标记），之后完全尊重用户自己填的值；用户清空则保持为空。
     */
    private fun migrateVideoOptionBarFilterKeywords(raw: String): String {
        return migrateVideoOptionBarFilterKeywordsV4(
            migrateVideoOptionBarFilterKeywordsV3(migrateVideoOptionBarFilterKeywordsV2(raw))
        )
    }

    /**
     * 第三步迁移：「点击推荐」→「推荐」。
     *
     * 标签行内的匹配已放宽为「包含」，所以一个「推荐」就能同时覆盖「点击推荐」与
     * 「共 1392 人推荐」；把老关键字里的「点击推荐」换成「推荐」，避免同一行只掉一半。
     * 同样只跑一次，之后尊重用户填写。
     */
    private fun migrateVideoOptionBarFilterKeywordsV4(raw: String): String {
        if (mmkv.getBoolean(KEY_VIDEO_OPTION_BAR_KEYWORDS_MIGRATED_V4, false)) {
            return raw
        }
        mmkv.putBoolean(KEY_VIDEO_OPTION_BAR_KEYWORDS_MIGRATED_V4, true)

        if (raw.isBlank()) {
            return raw
        }

        val tokens = raw.split(',', '，')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it == "点击推荐") "推荐" else it }
            .distinct()

        val migrated = tokens.joinToString("，")
        if (migrated != raw) {
            mmkv.putString(KEY_VIDEO_OPTION_BAR_KEYWORDS, migrated)
        }
        return migrated
    }

    private fun migrateVideoOptionBarFilterKeywordsV2(raw: String): String {
        if (mmkv.getBoolean(KEY_VIDEO_OPTION_BAR_KEYWORDS_MIGRATED, false)) {
            return raw
        }

        if (raw.isBlank()) {
            mmkv.putBoolean(KEY_VIDEO_OPTION_BAR_KEYWORDS_MIGRATED, true)
            return raw
        }

        val tokens = raw.split(',', '，')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "少推荐" }
            .toMutableList()
        if ("玩同款" !in tokens) {
            tokens.add("玩同款")
        }

        val migrated = tokens.joinToString("，")
        mmkv.putString(KEY_VIDEO_OPTION_BAR_KEYWORDS, migrated)
        mmkv.putBoolean(KEY_VIDEO_OPTION_BAR_KEYWORDS_MIGRATED, true)
        return migrated
    }

    /**
     * 第二步迁移：补上「点击推荐」。
     *
     * 上一步只补了「玩同款」，从老默认值（少推荐，拍同款）迁过来的用户，关键字里就少了
     * 左栏简介标签行那颗「点击推荐」。同样只跑一次，之后尊重用户填写。
     */
    private fun migrateVideoOptionBarFilterKeywordsV3(raw: String): String {
        if (mmkv.getBoolean(KEY_VIDEO_OPTION_BAR_KEYWORDS_MIGRATED_V3, false)) {
            return raw
        }
        mmkv.putBoolean(KEY_VIDEO_OPTION_BAR_KEYWORDS_MIGRATED_V3, true)

        if (raw.isBlank()) {
            return raw
        }

        val tokens = raw.split(',', '，')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        if (tokens.none { it == "点击推荐" || it == "推荐" }) {
            tokens.add("点击推荐")
        }

        val migrated = tokens.joinToString("，")
        if (migrated != raw) {
            mmkv.putString(KEY_VIDEO_OPTION_BAR_KEYWORDS, migrated)
        }
        return migrated
    }

    /// 视频过滤
    var isVideoFilter: Boolean = false
        get() {
            field = mmkv.getBoolean("isVideoFilter", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isVideoFilter", value)
            field = value
        }

    /// 视频类型关键字
    val videoFilterTypes = setOf("直播", "广告", "图文", "长视频", "推荐卡片", "推荐商家", "空文案")

    /// 视频过滤关键字
    var videoFilterKeywords: String = "直播, #生日, 广告, 买, 优惠"
        get() {
            field = mmkv.getString("videoFilterKeywords", "直播, #生日, 广告, 买, 优惠")!!
            return field
        }
        set(value) {
            mmkv.putString("videoFilterKeywords", value)
            field = value
        }

    /// 弹窗过滤
    var isDialogFilter: Boolean = false
        get() {
            field = mmkv.getBoolean("isDialogFilter", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isDialogFilter", value)
            field = value
        }

    /// 弹窗关闭提示
    var dialogDismissTips: Boolean = false
        get() {
            field = mmkv.getBoolean("dialogDismissTips", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("dialogDismissTips", value)
            field = value
        }

    /// 弹窗过滤关键字
    var dialogFilterKeywords: String = "现在安装, 立即升级"
        get() {
            field = mmkv.getString("dialogFilterKeywords", "现在安装, 立即升级")!!
            return field
        }
        set(value) {
            mmkv.putString("dialogFilterKeywords", value)
            field = value
        }

    /// 清爽模式
    var isNeatMode: Boolean = false
        get() {
            field = mmkv.getBoolean("isNeatMode", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isNeatMode", value)
            field = value
        }

    /// 自动连播
    var isAutoPlay: Boolean = false
        get() {
            field = mmkv.getBoolean("isAutoPlay", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isAutoPlay", value)
            field = value
        }

    /// 首页添加连播按钮
    var addAutoPlayButton: Boolean = false
        get() {
            field = mmkv.getBoolean("addAutoPlayButton", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("addAutoPlayButton", value)
            field = value
        }

    /// 启动时默认开启连播
    var defaultAutoPlay: Boolean = false
        get() {
            field = mmkv.getBoolean("defaultAutoPlay", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("defaultAutoPlay", value)
            field = value
        }

    /// 当前是否处于清爽模式
    var neatModeState: Boolean = false
        get() {
            field = mmkv.getBoolean("neatModeState", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("neatModeState", value)
            field = value
        }

    /// 清爽模式弹窗响应模式 true上半, false下半
    var longPressMode: Boolean = false
        get() {
            field = mmkv.getBoolean("longPressMode", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("longPressMode", value)
            field = value
        }

    /// 长按屏幕上半部分唤起模块设置（旧开关保留兼容）
    var isLongPressSetting: Boolean = true
        get() {
            field = mmkv.getBoolean("isLongPressSetting", true)
            return field
        }
        set(value) {
            mmkv.putBoolean("isLongPressSetting", value)
            field = value
        }

    /// 是否启用自定义视频长按区域分工（关闭则全屏保留抖音原生菜单）
    var isCustomLongPress: Boolean = LongPressPolicy.DEFAULT_ENABLED
        get() {
            field = mmkv.getBoolean("isCustomLongPress", LongPressPolicy.DEFAULT_ENABLED)
            return field
        }
        set(value) {
            mmkv.putBoolean("isCustomLongPress", value)
            field = value
        }

    /// 视频上半屏长按动作: 0=禁用, 1=插件菜单面板, 2=打开模块设置, 3=抖音原生菜单
    var longPressTopAction: Int = LongPressPolicy.DEFAULT_TOP_ACTION.code
        get() {
            field = mmkv.getInt("longPressTopAction", LongPressPolicy.DEFAULT_TOP_ACTION.code)
            return field
        }
        set(value) {
            val normalized = LongPressAction.fromCode(value, LongPressPolicy.DEFAULT_TOP_ACTION).code
            mmkv.putInt("longPressTopAction", normalized)
            field = normalized
        }

    /// 视频下半屏长按动作: 0=禁用, 1=插件菜单面板, 2=打开模块设置, 3=抖音原生菜单
    var longPressBottomAction: Int = LongPressPolicy.DEFAULT_BOTTOM_ACTION.code
        get() {
            field = mmkv.getInt("longPressBottomAction", LongPressPolicy.DEFAULT_BOTTOM_ACTION.code)
            return field
        }
        set(value) {
            val normalized = LongPressAction.fromCode(value, LongPressPolicy.DEFAULT_BOTTOM_ACTION).code
            mmkv.putInt("longPressBottomAction", normalized)
            field = normalized
        }

    /// 移除悬浮挑战/评论贴纸
    var isRemoveSticker: Boolean = false
        get() {
            field = mmkv.getBoolean("isRemoveSticker", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isRemoveSticker", value)
            field = value
        }

    /// 移除底部播放控制栏
    var isRemoveBottomCtrlBar: Boolean = false
        get() {
            field = mmkv.getBoolean("isRemoveBottomCtrlBar", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isRemoveBottomCtrlBar", value)
            field = value
        }

    /// 消息防撤回
    var isPreventRecalled: Boolean = false
        get() {
            field = mmkv.getBoolean("isPreventRecalled", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isPreventRecalled", value)
            field = value
        }

    /// 撤回其他设置
    var preventRecalledOtherSetting: List<Boolean> = listOf(false)
        get() {
            field = mmkv.getString("preventRecalledOtherSetting", "false")!!
                .split(",")
                .map { it.trim().toBoolean() }
            return field
        }
        set(value) {
            mmkv.putString("preventRecalledOtherSetting", value.joinToString())
            field = value
        }

    /// 同一个高刷开关控制应用侧与系统侧；应用侧Hook仍在重启抖音后注册。
    var isHighRefreshRate: Boolean = false
        get() = synchronized(high_refresh_lock) {
            val legacy = mmkv.getBoolean("isHighRefreshRate", false)
            if (mmkv.getBoolean(high_refresh_pending_key, false)) {
                if (HighRefreshConfigClient.write_enabled(high_refresh_context, legacy)) {
                    mmkv.removeValueForKey(high_refresh_pending_key)
                } else {
                    field = legacy
                    return@synchronized legacy
                }
            }
            val shared = HighRefreshConfigClient.read_enabled(high_refresh_context, legacy) ?: legacy
            if (shared != legacy) mmkv.putBoolean("isHighRefreshRate", shared)
            field = shared
            shared
        }
        set(value) {
            synchronized(high_refresh_lock) {
                mmkv.putBoolean("isHighRefreshRate", value)
                mmkv.putBoolean(high_refresh_pending_key, true)
                field = value
                if (HighRefreshConfigClient.write_enabled(high_refresh_context, value)) {
                    mmkv.removeValueForKey(high_refresh_pending_key)
                }
            }
        }

    /// 全屏沉浸式
    var isImmersive: Boolean = false
        get() {
            return mmkv.getBoolean("immersive", false)
        }
        set(value) {
            mmkv.putBoolean("immersive", value)
            field = value
        }

    /// 音乐唱片转动独立于全屏沉浸；默认保持宿主行为，已有显式选择保持不变。
    var isRestoreMusicPlateRotation: Boolean = MusicPlatePolicy.DEFAULT_RESTORE_ROTATION
        get() {
            return mmkv.getBoolean("restoreMusicPlateRotation", MusicPlatePolicy.DEFAULT_RESTORE_ROTATION)
        }
        set(value) {
            mmkv.putBoolean("restoreMusicPlateRotation", value)
            field = value
        }

    /// 底 bar（相关搜索 / 上升热点）保持不透明。默认 false = 透明
    var isRelatedSearchOpaque: Boolean = false
        get() {
            return mmkv.getBoolean("relatedSearchOpaque", false)
        }
        set(value) {
            mmkv.putBoolean("relatedSearchOpaque", value)
            field = value
        }

    /// 地点等「锚点」标签（RoundedLinearLayout）保持不透明。默认 false = 透明
    var isLocationAnchorOpaque: Boolean = false
        get() {
            return mmkv.getBoolean("locationAnchorOpaque", false)
        }
        set(value) {
            mmkv.putBoolean("locationAnchorOpaque", value)
            field = value
        }

    // 系统隐藏项(状态栏、导航栏)
    var systemControllerValue: List<Boolean> = listOf(false, false)
        get() {
            field = mmkv.getString("systemControllerValue", "false, false")!!
                .split(",")
                .map { it.trim().toBoolean() }
            return field
        }
        set(value) {
            mmkv.putString("systemControllerValue", value.joinToString())
            field = value
        }

    // 评论区颜色模式
    var isCommentColorMode: Boolean = false
        get() {
            return mmkv.getBoolean("isCommentColorMode", false)
        }
        set(value) {
            mmkv.putBoolean("isCommentColorMode", value)
            field = value
        }

    // 评论区颜色模式 [0: 浅色模式、1: 深色模式、2: 跟随系统]
    var commentColorMode: Int = 0
        get() {
            return mmkv.getInt("commentColorMode", 0)
        }
        set(value) {
            mmkv.putInt("commentColorMode", value)
            field = value
        }

    /// 是否开启WebDav
    var isWebDav: Boolean = false
        get() {
            field = mmkv.getBoolean("isWebDav", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isWebDav", value)
            field = value
        }

    /// WebDav 配置
    var webDavConfig: WebDav.Config = WebDav.Config()
        get() {
            return WebDav.Config(
                mmkv.getString("webDavHost", "")!!,
                mmkv.getString("webDavUsername", "")!!,
                mmkv.getString("webDavPassword", "")!!,
            )
        }
        set(value) {
            field = value
            mmkv.putString("webDavHost", field.host)
            mmkv.putString("webDavUsername", field.username)
            mmkv.putString("webDavPassword", field.password)
        }

    /// WebDav 历史
    val webDavConfigList: List<WebDav.Config>
        get() {
            val set = mmkv.getStringSet("webDavHistory", emptySet())!!
            return set.map {
                val json = it.parseJSON()
                WebDav.Config(
                    host = json.getStringOrDefault("host"),
                    username = json.getStringOrDefault("username"),
                    password = json.getStringOrDefault("password"),
                )
            }
        }

    ///
    fun addWebDavConfig(config: WebDav.Config) {
        val set = mmkv.getStringSet("webDavHistory", mutableSetOf())!!
        set.add(config.toJson())
        mmkv.putStringSet("webDavHistory", set)
    }

    ///
    fun removeWebDavConfig(config: WebDav.Config) {
        val set = mmkv.getStringSet("webDavHistory", mutableSetOf())!!
        set.remove(config.toJson())
        mmkv.putStringSet("webDavHistory", set)
    }

    /// 定时退出
    var isTimedExit: Boolean = false
        get() {
            field = mmkv.getBoolean("isTimedExit", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isTimedExit", value)
            field = value
        }

    /// 定时退出 [运行时间, 空闲时间]
    var timedShutdownValue: List<Int> = listOf(10, 3)
        get() {
            field = mmkv.getString("timedShutdownValue", "10, 3")!!
                .split(",")
                .map { it.trim().toInt() }
            return field
        }
        set(value) {
            mmkv.putString("timedShutdownValue", value.joinToString())
            field = value
        }

    /// 保留应用后台
    var keepAppBackend: Boolean = false
        get() {
            field = mmkv.getBoolean("keepAppBackend", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("keepAppBackend", value)
            field = value
        }

    /// 崩溃容错
    var isCrashTolerance: Boolean = false
        get() {
            field = mmkv.getBoolean("isCrashTolerance", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isCrashTolerance", value)
            field = value
        }

    /// 去插件化
    var isDisablePlugin: Boolean = false
        get() {
            field = mmkv.getBoolean("isDisablePlugin", false)
            return field
        }
        set(value) {
            mmkv.putBoolean("isDisablePlugin", value)
            field = value
        }

    /// 版本信息
    var versionConfig: ConfigV1.Version = ConfigV1.Version()
        get() {
            return Version(
                mmkv.getString("versionName", "")!!,
                mmkv.getLong("versionCode", 0L),
                mmkv.getString("dyVersionName", "")!!,
                mmkv.getLong("dyVersionCode", 0L),
            )
        }
        set(value) {
            field = value
            mmkv.putString("versionName", value.versionName)
            mmkv.putLong("versionCode", value.versionCode)
            mmkv.putString("dyVersionName", value.dyVersionName)
            mmkv.putLong("dyVersionCode", value.dyVersionCode)
        }

    var is32BitTips: Boolean = true
        get() {
            field = mmkv.getBoolean("is32BitTips", true)
            return field
        }
        set(value) {
            field = value
            mmkv.putBoolean("is32BitTips", value)
        }

    var dexkitCache: JSONObject = JSONObject()
        get() {
            return mmkv.getString("dexkitCache", "")!!.parseJSON()
        }
        set(value) {
            field = value
            mmkv.putString("dexkitCache", value.toString())
        }

    /// 广告拦截总开关（HAdBlock），默认开启
    var isAdBlock: Boolean = true
        get() {
            field = mmkv.getBoolean("isAdBlock", true)
            return field
        }
        set(value) {
            mmkv.putBoolean("isAdBlock", value)
            field = value
        }
}
