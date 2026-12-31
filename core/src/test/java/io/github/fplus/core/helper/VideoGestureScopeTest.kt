// Kotlin · VideoGestureScopeTest.kt · JUnit 4 / JVM 11 · 评论收起与局部手势边界
package io.github.fplus.core.helper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoGestureScopeTest {
    private val video = "com.ss.android.ugc.aweme.ad.feed.VideoViewHolderRootView"
    private val panel = "com.ss.android.ugc.aweme.comment.widget.CommentNestedLayout"
    private val touch = "com.ss.android.ugc.aweme.feed.ui.LongPressLayout"

    @Test fun video_gesture_remains_valid_after_comments_close() {
        assertTrue(VideoGestureScope.isVideo(sequenceOf(touch, video)))
    }

    @Test fun unrelated_visible_panel_is_not_a_global_gate() {
        // 输入仅为当前触摸节点父链，别处保留的面板不能改变结果。
        assertTrue(VideoGestureScope.isVideo(sequenceOf(touch, "android.widget.FrameLayout", video)))
    }

    @Test fun comment_inside_video_holder_is_rejected() {
        assertFalse(VideoGestureScope.isVideo(sequenceOf(touch, panel, video)))
    }

    @Test fun nested_video_below_comment_is_also_rejected() {
        assertFalse(VideoGestureScope.isVideo(sequenceOf(touch, video, panel)))
    }

    @Test fun comment_and_unknown_page_are_not_video() {
        assertFalse(VideoGestureScope.isVideo(sequenceOf(touch, panel)))
        assertFalse(VideoGestureScope.isVideo(sequenceOf(touch, "android.widget.FrameLayout")))
    }
}
