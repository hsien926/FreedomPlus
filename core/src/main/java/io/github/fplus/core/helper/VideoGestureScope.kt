// Kotlin · VideoGestureScope.kt · JVM 11 · 视频与评论触摸子树边界
package io.github.fplus.core.helper

internal object VideoGestureScope {
    private const val VIDEO_ROOT = "com.ss.android.ugc.aweme.ad.feed.VideoViewHolderRootView"
    private const val COMMENT_PANEL = "com.ss.android.ugc.aweme.comment.widget.CommentNestedLayout"

    fun isVideo(ancestorNames: Sequence<String>): Boolean {
        var hasVideoRoot = false
        for (name in ancestorNames) {
            // 即便宿主将评论面板嵌入视频项，评论子树也不得接管。
            if (name == COMMENT_PANEL) return false
            if (name == VIDEO_ROOT) hasVideoRoot = true
        }
        return hasVideoRoot
    }
}
