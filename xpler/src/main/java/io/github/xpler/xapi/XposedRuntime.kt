// Kotlin · XposedRuntime.kt · libxposed API 102 · 运行时上下文
package io.github.xpler.xapi

import android.util.Log
import io.github.libxposed.api.XposedInterface

/**
 * 现代 libxposed API 的运行时上下文。
 *
 * 框架在模块入口 `onModuleLoaded` 之前完成 `attachFramework`，所以这里只需要保存
 * [XposedInterface] 的引用；兼容层（[XposedBridge]、[XposedHelpers]）全部基于该引用实现，
 * 运行期不再依赖 `de.robv.android.xposed.*` 任何类。
 */
object XposedRuntime {
    private const val FALLBACK_TAG = "XplerBridge"

    @Volatile
    private var attachedApi: XposedInterface? = null

    /** 当前进程名（`onModuleLoaded` 时确定，等价于旧 API 的 `LoadPackageParam.processName`）。 */
    @Volatile
    var processName: String = ""
        private set

    /** 框架名称，等价于旧 API 中反射 `XposedBridge.TAG` 得到的识别结果。 */
    @Volatile
    var frameworkName: String = "Unknown"
        private set

    @Volatile
    var frameworkVersion: String = ""
        private set

    /** 框架实现的 libxposed API 版本，等价于旧 API 的 `XposedBridge.getXposedVersion()`。 */
    @Volatile
    var apiVersion: Int = -1
        private set

    val isAttached: Boolean
        get() = attachedApi != null

    val api: XposedInterface
        get() = attachedApi ?: throw IllegalStateException(
            "libxposed API 尚未注入：不能在 onModuleLoaded 之前或模块应用外部调用 hook",
        )

    fun attach(api: XposedInterface, processName: String) {
        attachedApi = api
        this.processName = processName.ifEmpty { currentProcessName() }
        frameworkName = runCatching { api.frameworkName }.getOrNull().orEmpty().ifEmpty { "Unknown" }
        frameworkVersion = runCatching { api.frameworkVersion }.getOrNull().orEmpty()
        apiVersion = runCatching { api.apiVersion }.getOrDefault(-1)
    }

    fun log(priority: Int, tag: String, message: String) {
        val api = attachedApi
        if (api == null) {
            Log.println(priority, tag, message)
            return
        }
        runCatching { api.log(priority, tag, message) }
            .onFailure { Log.println(priority, tag, message) }
    }

    fun log(priority: Int, tag: String, message: String, throwable: Throwable) {
        val api = attachedApi
        if (api == null) {
            Log.println(priority, tag, "$message\n${Log.getStackTraceString(throwable)}")
            return
        }
        runCatching { api.log(priority, tag, message, throwable) }
            .onFailure { Log.println(priority, tag, "$message\n${Log.getStackTraceString(throwable)}") }
    }

    /**
     * 兜底进程名。
     *
     * 优先读 `/proc/self/cmdline`：不依赖隐藏 API，Android 7 到 Android 17 以及各厂商
     * 定制 ROM 下都稳定可用；`ActivityThread.currentProcessName()` 仅作为最后兜底，
     * 避免新系统收紧隐藏 API 后拿不到进程名而导致作用域判断全部失效。
     */
    private fun currentProcessName(): String {
        runCatching {
            val bytes = java.io.File("/proc/self/cmdline").readBytes()
            val end = bytes.indexOf(0).let { if (it < 0) bytes.size else it }
            return String(bytes, 0, end, Charsets.UTF_8).trim()
        }
        return runCatching {
            val activityThread = Class.forName("android.app.ActivityThread")
            activityThread.getDeclaredMethod("currentProcessName")
                .apply { isAccessible = true }
                .invoke(null) as? String
        }.getOrNull().orEmpty()
    }
}
