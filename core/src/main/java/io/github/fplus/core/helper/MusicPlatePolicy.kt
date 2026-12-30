// Kotlin · MusicPlatePolicy.kt · JVM 11 / Android API 24+ · 音乐唱片控制策略
package io.github.fplus.core.helper

internal object MusicPlatePolicy {
    // 新装和升级均保留宿主的转动行为；MMKV 中已有的显式选择不作迁移覆盖。
    const val DEFAULT_RESTORE_ROTATION = true

    fun shouldDisableGl(isTranslucent: Boolean, restoreRotation: Boolean): Boolean =
        isTranslucent || !restoreRotation

    fun shouldFreezeRotation(restoreRotation: Boolean): Boolean = !restoreRotation
}
