package io.github.fplus.core.hook

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.freegang.extension.forEachChild
import com.ss.android.ugc.aweme.kiwi.model.QModel
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.BottomBarBackgroundScope
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.NoneHook
import io.github.xpler.core.hookBlockRunning
import io.github.xpler.core.hookClass
import io.github.xpler.core.lparam
import java.lang.reflect.Method

/**
 * 底 bar（相关搜索 / 上升热点等）背景透明。
 *
 * 38.6.0 的底 bar 是「槽位 + provider」结构：具体 provider 各不相同
 * （HotSpotYellowBarProvider / FeedBottomLongRelatedBarProvider …），
 * 背景统一由 FeedCommonBottomBarPresenter 刷。
 *
 * 40.3.0 起「相关搜索」改由 FeedSearchBaseBarPresenter 绑定（FeedNormalSearchBarModule /
 * FeedCommonPrioritySearchBarModule），背景来自布局本身，不再经过 FeedCommonBottomBarPresenter。
 *
 * 两条生效路径（真机验证）：
 * 1. presenter 回调后清一次 + 两拍延迟补清 —— 覆盖「上升热点」及 40.3.0 的相关搜索；
 * 2. 部分底 bar 会在清完之后继续调用 view.setBackgroundColor / setBackground 把背景刷回去，
 *    清背景永远追不上，所以同时拦截 View 的背景设置：凡是 presenter 传进来的 bar 视图
 *    （或其子树）内的宽条 View，一律强制透明。40.3.0 资源 id 名已混淆，不能按 id 名判断，
 *    这里用 presenter 传入的 View 对象身份做弱引用登记。
 */
class HBottomBarBackground : BaseHook() {
    companion object {
        private const val PRESENTER = "com.ss.android.ugc.aweme.feed.bottombar.FeedCommonBottomBarPresenter"
        private const val SEARCH_BAR_PRESENTER = "com.ss.android.ugc.aweme.feed.quick.presenter.FeedSearchBaseBarPresenter"

        /** 旧 Kiwi 底栏 presenter 基类：合集等底栏（FeedBottomMixPresenter 等）的绑定入口在其 LJJIL(QModel, View) 中 */
        private const val LEGACY_BAR_PRESENTER = "com.ss.android.ugc.aweme.feed.quick.presenter.FeedBottomBasePresenter"
        private const val BOTTOM_BAR_INFO = "BottomBarInfo"
        private const val BOTTOM_BAR_CONTAINER = "BottomBarContainer"
        private const val MAX_DEPTH = 16

        /** 向上清理的祖先层数 */
        private const val MAX_ANCESTOR_LEVELS = 6

        /** 祖先高度上限：超过这个高度说明已经到容器层，停止清理 */
        private const val MAX_ANCESTOR_HEIGHT_PX = 480

        /** 延迟补清的两拍（毫秒） */
        private val RETRY_DELAYS = longArrayOf(120L, 600L)
    }

    private val config get() = ConfigV1.get()

    /** 底栏子树与祖先背景分别登记，均只保留弱引用。 */
    private val background_scope = BottomBarBackgroundScope<View>()
    private val loggedLegacyPresenters = mutableSetOf<String>()

    override fun setTargetClass(): Class<*> {
        return findClass(PRESENTER)
    }

    init {
        hookPresenter()
        hookSearchBarPresenter()
        hookLegacyBarPresenter()
        hookBackgroundSetter()
    }

    private fun hookPresenter() {
        runCatching {
            val clazz = targetClass
            if (clazz.name == NoneHook::class.java.name) return@runCatching

            lparam.hookClass(clazz).methodAll {
                onAfter {
                    hookBlockRunning(this) {
                        val currentMethod = method as? Method ?: return@hookBlockRunning
                        if (currentMethod.parameterTypes.none {
                                it.name.endsWith(BOTTOM_BAR_INFO) || it.name.endsWith(BOTTOM_BAR_CONTAINER)
                            }) {
                            return@hookBlockRunning
                        }

                        val barView = args.firstOrNull { it is ViewGroup } as? ViewGroup
                            ?: args.firstOrNull { it is View } as? View
                            ?: return@hookBlockRunning

                        runOnMain { handleBarView(barView) }
                    }.onFailure {
                        XplerLog.e(it)
                    }
                }
            }
        }.onFailure {
            XplerLog.e(it)
        }
    }

    /**
     * 40.3.0 的相关搜索条由 FeedSearchBaseBarPresenter 绑定，不再走 FeedCommonBottomBarPresenter。
     * 绑定方法签名是 (QModel, View)：40.3.0 叫 LJJIL，38.6 叫 onAsyncBind，因此按参数类型而不是方法名匹配，
     * 避免后续版本混淆改名后再次失效。
     */
    private fun hookSearchBarPresenter() {
        runCatching {
            lparam.hookClass(SEARCH_BAR_PRESENTER)
                .methodAllByParamTypes(QModel::class.java, View::class.java) {
                    onAfter {
                        hookBlockRunning(this) {
                            val barView = args.firstOrNull { it is View } as? View
                                ?: return@hookBlockRunning
                            runOnMain { handleBarView(barView) }
                        }.onFailure { XplerLog.e(it) }
                    }
                }
        }.onFailure {
            XplerLog.e(it)
        }
    }

    /**
     * 40.3.0 的「合集」底栏由旧 Kiwi presenter（FeedBottomMixPresenter 继承 FeedBottomBasePresenter）呈现，
     * 基类绑定入口 LJJIL(QModel, View) 会主动给底栏根 View 刷 setBackgroundColor(#57292929)。
     * 按参数类型匹配绑定方法（不硬编码混淆名），绑定完成后立即清背景并压透明度。
     */
    private fun hookLegacyBarPresenter() {
        runCatching {
            lparam.hookClass(LEGACY_BAR_PRESENTER)
                .methodAllByParamTypes(QModel::class.java, View::class.java) {
                    onAfter {
                        hookBlockRunning(this) {
                            val barView = args.firstOrNull { it is View } as? View
                                ?: return@hookBlockRunning
                            val presenterName = thisObject?.javaClass?.name.orEmpty()
                            runOnMain {
                                handleBarView(barView)
                                // 每种旧底栏只记录一次，便于确认新版宿主实际命中；不保留 View 引用。
                                if (loggedLegacyPresenters.add(presenterName)) {
                                    val color = (barView.background as? ColorDrawable)?.color
                                    XplerLog.i("BottomBar: legacy=$presenterName, alpha=${barView.alpha}, " +
                                        "clear=${config.isImmersive && !config.isRelatedSearchOpaque}, background=$color")
                                }
                            }
                        }.onFailure { XplerLog.e(it) }
                    }
                }
        }.onFailure {
            XplerLog.e(it)
        }
    }

    /** FeedKtAsyncPresenter.asyncBind 在 HandlerThread 上回调，View 操作必须切回主线程 */
    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching(block).onFailure { XplerLog.e(it) }
        } else {
            handler.post {
                runCatching(block).onFailure { XplerLog.e(it) }
            }
        }
    }

    private fun handleBarView(barView: View) {
        background_scope.track_bar(barView)

        // 「视频控件」透明度：底 bar（相关搜索 / 上升热点）也算视频控件，
        // 否则左下角简介已半透明、只有这一行还是纯白。
        applyTranslucency(barView)

        if (!config.isImmersive || config.isRelatedSearchOpaque) {
            return
        }

        applyTransparent(barView)

        RETRY_DELAYS.forEach { delayMs ->
            barView.postDelayed({
                runCatching {
                    background_scope.track_bar(barView)
                    applyTranslucency(barView)
                    if (config.isImmersive && !config.isRelatedSearchOpaque) {
                        applyTransparent(barView)
                    }
                }.onFailure { XplerLog.e(it) }
            }, delayMs)
        }
    }

    /** 底 bar 的「视频控件」透明度（与左侧简介块一致） */
    private fun applyTranslucency(view: View) {
        if (!config.isTranslucent) return
        // 已经在简介块里的就别再压一次，否则 0.5 × 0.5 = 25%
        var node: View? = view.parent as? View
        var level = 0
        while (node != null && level < 8) {
            if (node.javaClass.name == "com.ss.android.ugc.aweme.feed.ui.AwemeIntroInfoLayout") return
            node = node.parent as? View
            level++
        }

        val alpha = config.translucentValue[1].coerceIn(0, 100) / 100f
        if (view.alpha != alpha) view.alpha = alpha
    }

    private fun hookBackgroundSetter() {
        runCatching {
            lparam.hookClass(View::class.java)
                .method("setBackgroundColor", "int") {
                    onBefore {
                        hookBlockRunning(this) {
                            val view = thisObject as? View ?: return@hookBlockRunning
                            if (!shouldForceTransparent(view)) return@hookBlockRunning
                            args[0] = Color.TRANSPARENT
                        }.onFailure { XplerLog.e(it) }
                    }
                }
                .method("setBackground", "android.graphics.drawable.Drawable") {
                    onBefore {
                        hookBlockRunning(this) {
                            val view = thisObject as? View ?: return@hookBlockRunning
                            if (!shouldForceTransparent(view)) return@hookBlockRunning
                            args[0] = null
                        }.onFailure { XplerLog.e(it) }
                    }
                }
        }.onFailure {
            XplerLog.e(it)
        }
    }

    /**
     * 只处理「宽条、且属于已登记的底 bar（presenter 传入的 View 或它的子树）」的 View。
     * 先做尺寸过滤，避免在 inflate 阶段对成百上千个 View 反复走父链。
     */
    private fun shouldForceTransparent(view: View): Boolean {
        if (!config.isImmersive || config.isRelatedSearchOpaque) return false
        if (view.height !in 60..220) return false
        if (view.width < view.resources.displayMetrics.widthPixels * 0.8f) return false

        return background_scope.contains(view) { it.parent as? View }
    }

    /** 清 bar 自身 + 子树 + 向上若干层祖先的背景 */
    private fun applyTransparent(barView: View) {
        clearBarBackground(barView, 0)
        clearAncestorBackgrounds(barView)
    }

    private fun clearBarBackground(view: View, depth: Int) {
        if (depth > MAX_DEPTH) return

        // 绝大多数节点本来就没有背景；重复 setBackground 会触发整条祖先链的无障碍/重绘通知，
        // 40.3.0 的相关搜索子树节点很多，主线程逐帧 bind 时这一开销会直接造成掉帧。
        val background = view.background
        val alreadyTransparent = background == null ||
            (background is ColorDrawable && background.color == Color.TRANSPARENT)
        if (!alreadyTransparent) {
            view.background = ColorDrawable(Color.TRANSPARENT)
        }

        if (view !is ViewGroup) return
        view.forEachChild { child ->
            clearBarBackground(child, depth + 1)
        }
    }

    /** 「相关搜索」的底纹画在 bar 的祖先上（container/daf 一层），这里向上清几层 */
    private fun clearAncestorBackgrounds(barView: View) {
        var parent = barView.parent
        var level = 0

        while (parent is ViewGroup && level < MAX_ANCESTOR_LEVELS) {
            val height = parent.height
            if (height > MAX_ANCESTOR_HEIGHT_PX) break
            if (height in 1..MAX_ANCESTOR_HEIGHT_PX) {
                background_scope.track_ancestor(parent)
                val background = parent.background
                val alreadyTransparent = background == null ||
                    (background is ColorDrawable && background.color == Color.TRANSPARENT)
                if (!alreadyTransparent) {
                    parent.background = ColorDrawable(Color.TRANSPARENT)
                }
            }
            parent = parent.parent
            level++
        }
    }
}
