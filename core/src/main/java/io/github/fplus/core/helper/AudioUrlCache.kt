// Kotlin · AudioUrlCache.kt · Android 7+ / Xposed · 评论语音 vid 与播放地址缓存
package io.github.fplus.core.helper

import com.freegang.ktutils.log.KLogCat
import java.io.File

/**
 * 评论区语音下载的数据缓存层。
 *
 * 41.3.0 的语音直链不走 TTVideoEngine 换流，而是宿主经 TTNet DataLoader 按
 * 缓存键原生拉取（Java 层拿不到 http URL），播放完成的音频完整落在宿主
 * 宿主 cache 目录 cachev2 下的 .mdl 文件（内容即 m4a 容器）。因此这里维护三层缓存：
 *  1. [urlMap]：vid → 直链（引擎 `setDirectURL` / 媒体层 `MediaPlayer.setDataSource`
 *     捕获，老版本可用）；
 *  2. [fileMap]：vid → 本地缓存文件路径（语音点播时从引擎 `getCurrentPlayPath`
 *     记录，下载时直接复制，无需网络）；
 *  3. [knownVids]：引擎被明确喂过的 vid 白名单，供换流模型候选准入。
 *
 * 所有方法都加锁：采集回调与 UI 点击可能来自不同线程。
 */
object AudioUrlCache {
    private const val TAG = "HCommentAudio"

    /** 直链缓存上限：一条直链约几百字节，64 条远小于评论面板一次会话的语音数 */
    private const val MAX_SIZE = 64

    /** 文件路径缓存上限：一条路径几十字节 */
    private const val MAX_FILE_SIZE = 16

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

    /** vid → 本地缓存文件路径 LRU（语音点播时记录的引擎播放文件） */
    private val fileMap = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean {
            return size > MAX_FILE_SIZE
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

    /** 是否处于点播窗口内（候选 URL 归属判定） */
    @Synchronized
    fun inPendingWindow(): Boolean {
        val vid = pendingVid ?: return false
        return android.os.SystemClock.elapsedRealtime() - pendingAt <= PLAY_WINDOW_MS
    }

    /** 当前点播的 vid（播放器 start 时机记录播放文件路径用） */
    @Synchronized
    fun peekPendingVid(): String? = pendingVid

    /** 当前点播 vid 对应的时间戳（毫秒，elapsedRealtime）；无点播返回 0 */
    @Synchronized
    fun peekPendingAt(): Long = if (pendingVid != null) pendingAt else 0L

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

    /** 语音点播时记录引擎播放文件路径（vid → 本地缓存文件） */
    @Synchronized
    fun putFilePath(vid: String?, path: String) {
        if (vid.isNullOrBlank() || path.isBlank()) return
        fileMap[vid] = path
        KLogCat.tagI(TAG, "语音缓存文件已记录 vid=$vid")
    }

    /** 按 vid 取本地缓存文件；文件已被宿主清理时视为未命中 */
    @Synchronized
    fun getFilePath(vid: String): String? {
        val path = fileMap[vid] ?: return null
        return if (File(path).exists()) path else null
    }
}
