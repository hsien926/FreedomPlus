package io.github.fplus.core.config

/**
 * 「下载动图格式」选项。
 *
 * 持久化直接存 [label]（与 `videoCoding` 存 "Auto"/"H264"/"H265" 的做法一致），
 * 避免配置值到显示名之间多一层映射；改文案只动这里。
 *
 * 这些选项用于选择候选源。普通入口保存真实容器；评论表情会把已验证的 HEIF 多帧序列转为 GIF。
 */
enum class EmojiAnimateFormat(val label: String) {
    /** 优先选择原始候选源。 */
    SOURCE("跟随源"),

    /** 优先选择可见后缀为 GIF 的候选源，保存由实际文件类型决定。 */
    GIF("GIF"),

    /** 优先选择 MP4 候选源；不会把非 MP4 容器伪装成视频。 */
    MP4("MP4"),
    ;

    companion object {
        val labels: List<String> = values().map { it.label }

        fun fromLabel(value: String?): EmojiAnimateFormat =
            values().firstOrNull { it.label == value } ?: SOURCE
    }
}
