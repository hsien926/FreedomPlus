// Kotlin · XC_LoadPackage.kt · libxposed API 102 兼容层
package io.github.xpler.xapi

import android.content.pm.ApplicationInfo

/**
 * 旧 `de.robv.android.xposed.callbacks.XC_LoadPackage` 的等价结构。
 *
 * 由 [io.github.xpler.XplerEntrance.onPackageLoaded] 用 libxposed 的
 * `PackageLoadedParam` 构造，字段保持可写，兼容既有「按进程名反向修正包名」的逻辑。
 */
class XC_LoadPackage {

    class LoadPackageParam(
        var packageName: String,
        var processName: String,
        var classLoader: ClassLoader,
        var appInfo: ApplicationInfo,
        var isFirstApplication: Boolean,
    )
}
