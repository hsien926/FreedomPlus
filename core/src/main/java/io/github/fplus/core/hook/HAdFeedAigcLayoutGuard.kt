package io.github.fplus.core.hook

import android.view.View
import com.freegang.ktutils.app.KAppUtils
import com.freegang.ktutils.log.KLogCat
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.hook.logic.AdFeedAigcLayoutGuard
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.NoneHook
import io.github.xpler.core.hookBlockRunning
import io.github.xpler.core.proxy.MethodParam

/**
 * 【AIGC 组件加载前布局检查】
 *
 * 40.3.0 实测：AIGC 组件按广告数据被选中，但转发布局缺少 oul/oog/g0w 等必需子 View，
 * 绑定后会抛 NPE。这里在 AdFeedComponentEnum.LIZ(provider) 进入缓存判定前检查
 * provider.getRootView()：布局缺容器/必需子 View 时仅把 AIGC 枚举判定短路为 false，
 * 不创建/绑定 AIGC 组件，其它组件与 ViewHolder 绑定流程继续。
 * @OnBefore 在 AbstractC1715880ulL.LIZ 之前执行，避免按 Aweme 缓存布局相关结果。
 */
class HAdFeedAigcLayoutGuard : BaseHook() {
    companion object {
        private const val TAG = "HAdFeedAigcLayoutGuard"
        private const val ENUM_CLASS = "com.ss.android.ugc.aweme.commercialize.feed.AdFeedComponentEnum"
        private const val AIGC_FIELD = "AIGC"
    }

    private var aigcEnum: Any? = null
    private var containerId: Int = 0
    private var requiredViewIds: Map<String, Int> = emptyMap()
    private var guardReady = false
    private var skipped = 0
    private var allowed = 0
    private var lastLogAt = 0L

    override fun setTargetClass(): Class<*> {
        val clazz = findClass(ENUM_CLASS)
        if (clazz == NoneHook::class.java) {
            KLogCat.tagI(TAG, "WARN target not found host=${hostVersionName()}")
            return clazz
        }
        resolveGuard(clazz)
        return clazz
    }

    override fun onInit() {
        if (guardReady) {
            KLogCat.tagI(
                TAG,
                "guard ready host=${hostVersionName()} container=0x${containerId.toString(16)} views=${requiredViewIds.size}",
            )
        }
    }

    @OnBefore("LIZ")
    fun onComponentSelectBefore(params: MethodParam) {
        hookBlockRunning(params) {
            if (!guardReady) return
            if (params.thisObject !== aigcEnum) return
            val provider = params.args.firstOrNull() ?: return
            val rootView = rootViewOf(provider) ?: return
            val probe = probe(rootView)
            if (AdFeedAigcLayoutGuard.shouldSkip(probe)) {
                setResult(false)
                skipped++
                logSkip(probe)
            } else {
                allowed++
                if (allowed == 1) {
                    KLogCat.tagI(TAG, "healthy AIGC layout allowed host=${hostVersionName()}")
                }
            }
        }.onFailure { XplerLog.e(it) }
    }

    private fun resolveGuard(enumClass: Class<*>) {
        runCatching {
            val enumValue = enumClass.getDeclaredField(AIGC_FIELD).apply { isAccessible = true }.get(null)
                ?: error("AIGC field is null")
            val app = hostApplication() ?: error("host application unavailable")
            val resolvedContainer = resolveId(app, AdFeedAigcLayoutGuard.CONTAINER_NAME)
            check(resolvedContainer != 0) { "missing container id: ${AdFeedAigcLayoutGuard.CONTAINER_NAME}" }
            val viewIds = LinkedHashMap<String, Int>()
            for (name in AdFeedAigcLayoutGuard.REQUIRED_VIEW_NAMES) {
                val id = resolveId(app, name)
                check(id != 0) { "missing view id: $name" }
                viewIds[name] = id
            }
            aigcEnum = enumValue
            containerId = resolvedContainer
            requiredViewIds = viewIds
            guardReady = true
            KLogCat.tagI(TAG, "resolved ids via resources")
        }.onFailure { error ->
            aigcEnum = null
            containerId = 0
            requiredViewIds = emptyMap()
            guardReady = false
            KLogCat.tagI(
                TAG,
                "WARN guard disabled (fail-open): ${error.javaClass.simpleName}: ${error.message} host=${hostVersionName()}",
            )
        }
    }

    /** 通过宿主资源表实际 entry 名解析 ID；解析失败返回 0，由上层 fail-open。 */
    private fun resolveId(app: android.app.Application, name: String): Int = runCatching {
        app.resources.getIdentifier(name, "id", app.packageName)
    }.getOrDefault(0)

    private fun hostApplication(): android.app.Application? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread")
        activityThread.getMethod("currentApplication").invoke(null) as? android.app.Application
    }.getOrNull()

    private fun rootViewOf(provider: Any): View? = runCatching {
        val method = provider.javaClass.getMethod("getRootView")
        method.invoke(provider) as? View
    }.getOrNull()

    private fun probe(rootView: View): AdFeedAigcLayoutGuard.LayoutProbe {
        val container = rootView.findViewById<View>(containerId)
            ?: return AdFeedAigcLayoutGuard.LayoutProbe(containerPresent = false, missingViews = emptyList())
        val missing = requiredViewIds.entries
            .filter { container.findViewById<View>(it.value) == null }
            .map { it.key }
        return AdFeedAigcLayoutGuard.LayoutProbe(containerPresent = true, missingViews = missing)
    }

    private fun logSkip(probe: AdFeedAigcLayoutGuard.LayoutProbe) {
        val now = System.currentTimeMillis()
        if (skipped != 1 && now - lastLogAt < 1000L) return
        lastLogAt = now
        val reason = if (!probe.containerPresent) {
            "container ${AdFeedAigcLayoutGuard.CONTAINER_NAME} missing"
        } else {
            "missing views=${probe.missingViews.joinToString(",")}"
        }
        KLogCat.tagI(TAG, "WARN skipped incompatible AIGC component 第${skipped}次 host=${hostVersionName()} $reason")
    }

    private fun hostVersionName(): String = runCatching {
        hostApplication()?.let { KAppUtils.getVersionName(it) } ?: "?"
    }.getOrDefault("?")
}