// Kotlin · AudioUrlCache.kt · Android 7+ / Xposed · 评论语音 vid 与播放地址缓存
package io.github.fplus.core.helper

import com.freegang.ktutils.log.KLogCat

/**
 * 评论区语音下载的数据缓存层。
 *
 * 抖音评论语音（CommentAudioStruct）里只有 `vid`，没有直链；真实地址要在
 * TTVideoEngine 为 vid 换流（VOD GetPlayInfo）之后才出现。因此这里维护：
 *  1. [knownVids]：所有「引擎被明确喂过的 vid」（来自 setVideoID hook 与换流模型自身），
 *     作为 vid 候选的准入白名单，避免把解密种子之类的字符串误认成 vid；
 *  2. [urlMap]：vid → 直链 的 LRU 缓存（容量 [MAX_SIZE]），换流完成后写入，
 *     下载时按 vid 命中；未命中说明该语音尚未被播放/预取过，提示用户先播放一次。
 *
 * 所有方法都加锁：换流结果与 UI 点击可能来自不同线程。
 */
object AudioUrlCache {
    private const val TAG = "HCommentAudio"

    /** 缓存上限：一条语音直链约几百字节，64 条远小于评论面板一次会话的语音数 */
    private const val MAX_SIZE = 64

    /** 判定 vid 的最短长度（抖音 vid 形如 v0d00fg10000cxxxxxx，实际长度远大于 12） */
    private const val MIN_VID_LENGTH = 12

    /** 已知的 vid 集合（setVideoID 与换流模型喂进来的都算） */
    private val knownVids = mutableSetOf<String>()

    /** vid → 直链 LRU 缓存 */
    private val urlMap = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean {
            return size > MAX_SIZE
        }
    }

    /** 最近一次「用户点播的语音 vid」与时间戳：媒体层拿到的直链按它归属 */
    private var pendingVid: String? = null
    private var pendingAt = 0L

    /** 点播窗口：用户点开语音后这段时间内出现的媒体 URL 视为该语音的直链 */
    private const val PLAY_WINDOW_MS = 20_000L

    /**
     * 记录一次「用户点了这个语音气泡」。
     *
     * 41.3.0 的语音播放不走 TTVideoEngine/VideoModel（实测这两个类的方法完全不回调），
     * 直链只能从播放器本身拿到；而播放器不知道 vid，所以用「最近点播的 vid」做归属。
     */
    @Synchronized
    fun markPlayRequest(vid: String?) {
        if (vid.isNullOrBlank()) return
        pendingVid = vid
        pendingAt = android.os.SystemClock.elapsedRealtime()
        KLogCat.tagI(TAG, "记录点播 vid=$vid")
    }

    /** 媒体层拿到直链时调用：落在点播窗口内则归属到 [pendingVid] */
    @Synchronized
    fun putUrlForPending(url: String): Boolean {
        val vid = pendingVid ?: return false
        if (android.os.SystemClock.elapsedRealtime() - pendingAt > PLAY_WINDOW_MS) return false
        if (!url.startsWith("http")) return false
        urlMap[vid] = url
        KLogCat.tagI(TAG, "语音地址已缓存(媒体层) vid=$vid")
        return true
    }

    /** 记录引擎收到的 vid（TTVideoEngine.setVideoID hook 调用） */
    @Synchronized
    fun noteVid(vid: String?) {
        if (vid.isNullOrBlank() || vid.length < MIN_VID_LENGTH) return
        knownVids.add(vid)
        // 容量兜底：knownVids 只保留最近 256 个，防止长会话无限膨胀
        if (knownVids.size > 256) {
            knownVids.remove(knownVids.first())
        }
    }

    /** 判断字符串是否可能是 vid（以 v 开头的长字母数字串，且不包含路径分隔符） */
    @Synchronized
    fun looksLikeVid(value: String): Boolean {
        if (value.length < MIN_VID_LENGTH || value.length > 128) return false
        if (!value.startsWith("v")) return false
        return value.all { it.isLetterOrDigit() }
    }

    /** 换流模型给出的 vid 候选（VideoModel.getVideoID 的返回值），与白名单取交集 */
    @Synchronized
    fun bindModelVid(vid: String): Boolean {
        val trusted = knownVids.contains(vid) || looksLikeVid(vid)
        if (trusted) noteVid(vid)
        return trusted
    }

    /** 写入 vid → 直链 */
    @Synchronized
    fun putUrl(vid: String?, url: String) {
        if (vid.isNullOrBlank() || url.isBlank()) return
        if (!url.startsWith("http")) return
        urlMap[vid] = url
        KLogCat.tagI(TAG, "语音地址已缓存 vid=$vid")
    }

    /** 按 vid 取直链，未命中返回 null */
    @Synchronized
    fun getUrl(vid: String): String? {
        return urlMap[vid]
    }
}
