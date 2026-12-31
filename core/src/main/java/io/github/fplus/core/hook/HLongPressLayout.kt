// Kotlin · HLongPressLayout.kt · Android API 24 / Xposed · 按 View 隔离触摸会话
package io.github.fplus.core.hook

import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.children
import androidx.core.view.isVisible
import com.freegang.extension.asOrNull
import com.freegang.extension.findFieldGetValue
import com.freegang.extension.forEachWhereChild
import com.freegang.extension.forEachWhereParent
import com.freegang.extension.screenSize
import com.freegang.ktutils.log.KLogCat
import com.freegang.ktutils.other.KAutomationUtils
import com.freegang.ktutils.view.KViewUtils
import com.ss.android.ugc.aweme.feed.model.Aweme
import com.ss.android.ugc.aweme.feed.ui.PenetrateTouchRelativeLayout
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.DexkitBuilder
import io.github.fplus.core.helper.LongPressAction
import io.github.fplus.core.helper.LongPressListenerMethods
import io.github.fplus.core.helper.LongPressPolicy
import io.github.fplus.core.helper.ModuleSettingHelper
import io.github.fplus.core.helper.TapGestureState
import io.github.fplus.core.helper.VideoGestureScope
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import io.github.fplus.core.hook.logic.DownloadLogic
import io.github.fplus.core.hook.logic.cityInfo
import io.github.fplus.core.hook.logic.createDate
import io.github.xpler.core.XplerLog
import io.github.xpler.core.hookBlockRunning
import io.github.xpler.core.lparam
import io.github.xpler.core.methodHook
import io.github.xpler.core.proxy.MethodParam
import io.github.xpler.core.thisViewOrNull


class HLongPressLayout : BaseHook() {
    companion object {
        /**
         * 用类名比较替代代理类的 `is`/`as`。
         * aweme 的代理类是 compileOnly（不打进 APK），运行时类由抖音提供；
         * 若该类在目标版本不存在，`is`/`as` 会抛 NoClassDefFoundError。
         * 且这些代码多跑在主线程 post 回调里，无人捕获，会直接打崩抖音。
         */
        private const val PENETRATE_TOUCH_RELATIVE_LAYOUT =
            "com.ss.android.ugc.aweme.feed.ui.PenetrateTouchRelativeLayout"

        /** 视频项根容器，同样只按类名比较：直接引用 `::class.java` 在缺类版本上会抛 NoClassDefFoundError */
        private const val VIDEO_VIEW_HOLDER_ROOT_VIEW =
            "com.ss.android.ugc.aweme.ad.feed.VideoViewHolderRootView"

        private const val TAG = "HLongPressLayout"

        /** 评论按钮的 contentDescription，按「严 → 宽」排列，命中即用 */
        private val COMMENT_BUTTON_DESCRIPTIONS = listOf(
            Regex("评论(.*?)，按钮"),
            Regex("评论.*按钮"),
        )
        private val COLLECT_BUTTON_DESCRIPTIONS = listOf(Regex("收藏(.*?)，按钮"))
        private val SHARE_BUTTON_DESCRIPTIONS = listOf(Regex("分享(.*?)，按钮"))
    }

    /**
     * 双击命中后对「第二次手势」的处理方式。
     *
     * 抖音的原生双击点赞在 `LongPressLayout` 的触摸流程内部触发，与 [android.view.GestureDetector]
     * 一致：**第二次 ACTION_DOWN 就已经成立**，所以在 `@OnAfter` 的第二次 UP 才判定是拦不住的。
     *
     * 关键词：抖音把「只收到一次完整抬手」当成单击 → 暂停播放；而它只有在收到下一次
     * ACTION_DOWN 时才会撤掉这个「待确认的单击」。因此：
     *
     * - [SwallowPolicy.REBOUND_DOWN]（保持播放）：把第二次 DOWN 的横坐标挪到屏幕另一端再放行 ——
     *   抖音据此撤掉待确认的单击（**不暂停**），又因为位置对不上不会判定为双击（**不点赞**）；
     *   随后的 MOVE/UP 仍然吞掉，免得它又补一次单击确认。
     * - [SwallowPolicy.SWALLOW_ALL]（暂停播放）：整体吞掉，抖音就把前面那一下当单击，顺带暂停。
     */
    private enum class SwallowPolicy { REBOUND_DOWN, SWALLOW_ALL }

    private val config
        get() = ConfigV1.get()

    private val LONG_PRESS_TIME = ViewConfiguration.getLongPressTimeout()
    private val DOUBLE_TAP_TIME = ViewConfiguration.getDoubleTapTimeout()

    private class ViewState(timeout: Long) {
        val tap = TapGestureState(timeout)
        var long_press: Runnable? = null
        var policy: SwallowPolicy? = null
        var injecting = false
        var rebound_event: MotionEvent? = null
        var rebound_dx = 0f
        var source_logged = false
        var down_time = 0L
        var down_x = 0f
        var down_y = 0f
        var down_raw_x = -1f
        var down_raw_y = -1f
        var gesture_aweme: Aweme? = null
        var native_blocked = false
    }

    private val states = WeakHashMap<View, ViewState>()
    private val hookedListenerClasses = mutableSetOf<String>()
    private val runtimeProbedViewClasses = mutableSetOf<String>()
    private val runtimeMatchedViewClasses = mutableSetOf<String>()
    private val callbackLoggedClasses = mutableSetOf<String>()
    private val detach_listener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            states.remove(view)?.let { cancelLongPress(it); it.tap.cancel() }
            view.removeOnAttachStateChangeListener(this)
        }
    }
    private var aweme: Aweme? = null

    override fun setTargetClass(): Class<*> = findClass("com.ss.android.ugc.aweme.feed.ui.LongPressLayout")

    @OnBefore("onTouchEvent")
    fun onTouchEventBefore(params: MethodParam, event: MotionEvent) {
        hookBlockRunning(params) {
            val view = thisViewOrNull ?: return@hookBlockRunning
            val state = states.getOrPut(view) {
                view.addOnAttachStateChangeListener(detach_listener)
                ViewState(LONG_PRESS_TIME.toLong())
            }
            if (state.injecting) return@hookBlockRunning
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> onGestureDown(params, view, state, event)
                MotionEvent.ACTION_MOVE -> {
                    if (state.tap.move(event.x, event.y, ViewConfiguration.get(view.context).scaledTouchSlop)) {
                        cancelLongPress(state)
                    }
                    if (state.policy != null) params.setResult(true)
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                    state.tap.multiple()
                    cancelLongPress(state)
                    if (state.policy != null) params.setResult(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cancelLongPress(state)
                    state.tap.finish(event.eventTime, event.actionMasked == MotionEvent.ACTION_CANCEL)
                    if (state.policy != null) params.setResult(true)
                    state.policy = null
                    state.native_blocked = false
                }
            }
        }.onFailure { XplerLog.e(it) }
    }

    @OnAfter("onTouchEvent")
    fun onTouchEventAfter(params: MethodParam, event: MotionEvent) {
        hookBlockRunning(params) {
            val view = thisViewOrNull ?: return@hookBlockRunning
            val state = states[view] ?: return@hookBlockRunning
            if (state.injecting || state.rebound_event !== event) return@hookBlockRunning
            val dx = state.rebound_dx
            state.rebound_event = null
            state.rebound_dx = 0f
            // 不污染父容器继续使用的原始 MotionEvent；宿主已用副本记录第二次 DOWN。
            event.offsetLocation(-dx, 0f)
            // 第二次 DOWN 撤掉首击确认后立即 CANCEL，关闭宿主长按和 pressed 状态。
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            state.injecting = true
            try { view.onTouchEvent(cancel) } finally { cancel.recycle(); state.injecting = false }
            if (!params.hasThrowable) params.setResult(true)
        }.onFailure { XplerLog.e(it) }
    }

    private fun onGestureDown(params: MethodParam, view: View, state: ViewState, event: MotionEvent) {
        // 另一个 View 收到新手势时，旧 View 的延时长按不能继续生效。
        states.entries.toList().forEach { (other_view, other_state) ->
            cancelLongPress(other_state)
            if (other_view !== view) other_state.tap.cancel()
        }
        state.policy = null
        val video_gesture = isVideoGesture(view)
        if (!state.source_logged) {
            state.source_logged = true
            KLogCat.tagI(TAG, "长按来源: video=$video_gesture, size=${view.width}x${view.height}")
        }
        // 评论行也使用 LongPressLayout；类名和局部坐标不能代表视频播放区。
        // 评论面板收起后，宿主的 CommentNestedLayout 可能短暂保留可见登记；
        // 这里已经通过 ViewHolder 根容器确认是视频手势，不能再用全局面板状态阻断视频入口。
        // 评论行本身不会命中 video_gesture，因此仍然放行其原生长按行为。
        if (!video_gesture) {
            state.tap.cancel()
            return
        }
        // 校验实际挂载在视频 LongPressLayout 上的监听器，避免 DexKit 命中非实际回调类时漏掉真实监听。
        ensureListenerHookedFromView(view)
        state.down_time = event.downTime
        state.down_x = event.x
        state.down_y = event.y
        state.down_raw_x = event.rawX
        state.down_raw_y = event.rawY
        state.gesture_aweme = null
        state.native_blocked = false
        val configuration = ViewConfiguration.get(view.context)
        val media_id = currentMediaId()
        val candidate = state.tap.begin(event.eventTime, event.x, event.y,
            DOUBLE_TAP_TIME.toLong(), configuration.scaledDoubleTapSlop, media_id)
        if (candidate && config.isDoubleClickType && config.doubleClickType == 1 && !HDetailPageFragment.isComment) {
            val keep_paused = !HPlayerController.isPlaying
            val policy = if (config.doubleClickPauseVideo && !keep_paused) SwallowPolicy.SWALLOW_ALL else SwallowPolicy.REBOUND_DOWN
            // 太窄的容器无法在内部构造足够远的 DOWN，未知布局直接保留原生响应。
            if ((policy == SwallowPolicy.SWALLOW_ALL || view.width > configuration.scaledDoubleTapSlop * 2 + 2) &&
                hasCommentButton(view)) {
                state.tap.consume()
                state.policy = policy
                val generation = state.tap.generation
                val weak_view = WeakReference(view)
                handler.post {
                    val target = weak_view.get()
                    if (target != null && target.isAttachedToWindow && target.isShown &&
                        states[target] === state && state.tap.generation == generation && currentMediaId() == media_id) {
                        openCommentPanel(target)
                    }
                }
                if (policy == SwallowPolicy.SWALLOW_ALL) {
                    params.setResult(true)
                } else {
                    val target_x = if (event.x < view.width / 2f) view.width - 1f else 1f
                    state.rebound_dx = target_x - event.x
                    state.rebound_event = event
                    event.offsetLocation(state.rebound_dx, 0f)
                }
                return
            }
        }
        val generation = state.tap.generation
        val weak_view = WeakReference(view)
        val runnable = Runnable {
            val target = weak_view.get()
            if (target != null && target.isAttachedToWindow && target.isShown && state.tap.active &&
                !state.tap.moved && state.tap.generation == generation && currentMediaId() == media_id) {
                state.tap.long_press()
                onLongPress(target, state)
            }
        }
        state.long_press = runnable
        handler.postDelayed(runnable, LONG_PRESS_TIME.toLong())
    }

    private fun currentMediaId(): String? = HPlayerController.playingAid?.takeIf { it.isNotBlank() }
        ?: runCatching { HVideoViewHolder.aweme?.aid }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun hasCommentButton(view: View): Boolean {
        val nearest = resolveHolderRoot(view, allowRootFallback = false)
        val root = nearest ?: view.rootView
        var count = 0
        root.forEachWhereChild {
            val rect = android.graphics.Rect()
            if (it.isShown && it.isEnabled && it.getGlobalVisibleRect(rect) &&
                COMMENT_BUTTON_DESCRIPTIONS.any { pattern -> it.contentDescription?.contains(pattern) == true }) count++
            false
        }
        // 窗口级兜底只在唯一可见评论入口时使用，防止误开预加载视频。
        return if (nearest != null) count > 0 else count == 1
    }

    private fun openCommentPanel(view: View) {
        try {
            if (!hasCommentButton(view)) return
            val root = resolveHolderRoot(view, allowRootFallback = true) ?: return
            if (!onClickView(root, targetContents = COMMENT_BUTTON_DESCRIPTIONS, skipClickThrottle = true)) {
                KLogCat.tagW(TAG, "打开评论失败: 未找到可点击入口")
            }
        } catch (error: Exception) { XplerLog.e(error) }
    }

    private fun resolveHolderRoot(view: View, allowRootFallback: Boolean): View? {
        var holder: View? = null
        view.forEachWhereParent { parent ->
            if (parent.javaClass.name == VIDEO_VIEW_HOLDER_ROOT_VIEW) { holder = parent; true } else false
        }
        return holder ?: if (allowRootFallback) view.rootView else null
    }

    private fun isVideoGesture(view: View): Boolean = VideoGestureScope.isVideo(
        generateSequence(view) { it.parent as? View }.map { it.javaClass.name }
    )

    private fun activeVideoGestureState(): ViewState? = states.entries.firstOrNull { (view, state) ->
        state.tap.active && state.long_press != null && isVideoGesture(view)
    }?.value

    private fun resolveLongPressAction(x: Float, y: Float): LongPressAction {
        val topAction = LongPressAction.fromCode(
            config.longPressTopAction,
            LongPressPolicy.DEFAULT_TOP_ACTION,
        )
        val bottomAction = LongPressAction.fromCode(
            config.longPressBottomAction,
            LongPressPolicy.DEFAULT_BOTTOM_ACTION,
        )
        return LongPressPolicy.resolveAction(
            enabled = config.isCustomLongPress,
            topAction = topAction,
            bottomAction = bottomAction,
            x = x,
            y = y,
            width = screenSize.width,
            height = screenSize.height,
        )
    }

    private fun cancelLongPress(state: ViewState) {
        state.long_press?.let { handler.removeCallbacks(it) }
        state.long_press = null
    }

    private fun sendSyntheticCancel(view: View, state: ViewState) {
        val now = android.os.SystemClock.uptimeMillis()
        val downTime = if (state.down_time > 0L) state.down_time else now
        val cancel = MotionEvent.obtain(downTime, now, MotionEvent.ACTION_CANCEL, state.down_x, state.down_y, 0)
        state.injecting = true
        try {
            view.onTouchEvent(cancel)
        } finally {
            cancel.recycle()
            state.injecting = false
        }
    }

    private fun onLongPress(view: View, state: ViewState) {
        // DOWN 后评论可能才完成展开，延时入口必须再次检查。
        if (!isVideoGesture(view)) return

        val x = if (state.down_raw_x >= 0f) state.down_raw_x else state.down_x
        val y = if (state.down_raw_y >= 0f) state.down_raw_y else state.down_y
        val action = resolveLongPressAction(x, y)

        // 即使 DexKit 已挂接某个类，只要本次手势尚未确认拦住原生回调，仍补发 ACTION_CANCEL 兜底取消尚未触发的原生定时器。
        // PR19 中 onInit() 异常恰巧让该兜底始终生效；1.6.5 修复初始化后仅看 hookedListenerClasses.isEmpty() 会导致 38.6.0 跳过兜底。
        if (LongPressPolicy.shouldBlockNative(action) && !state.native_blocked) {
            sendSyntheticCancel(view, state)
        }

        when (action) {
            LongPressAction.MODULE_SETTING -> {
                ModuleSettingHelper.open(view.context)
            }

            LongPressAction.PLUGIN_MENU -> {
                aweme = state.gesture_aweme ?: HVideoViewHolder.aweme
                val holderRootView = resolveHolderRoot(view, allowRootFallback = false) as? ViewGroup ?: return
                showOptionsMenu(holderRootView)
            }

            LongPressAction.NATIVE_MENU, LongPressAction.DISABLED -> Unit
        }
    }

    private fun showOptionsMenu(view: ViewGroup) {
        if (HDetailPageFragment.isComment) return

        val items = getChoiceItems(view).toTypedArray()
        showChoiceDialog(
            context = view.context,
            title = "Freedom+",
            items = items,
            onChoice = { _, item, _ ->
                onChoiceSelected(view, item)
            }
        )
    }

    private fun getChoiceItems(view: View): List<String> {
        val items = mutableListOf("评论", "收藏", "分享")

        if (config.isDownload) {
            items.add("下载")
        }

        if (config.isNeatMode) {
            items.add(0, if (!config.neatModeState) "清爽模式" else "普通模式")
        }

        // if (config.isVideoFilter) {
        //     items.add("过滤统计")
        // }

        items.add("视频信息")

        if (!config.isDisablePlugin) {
            items.add("模块设置")
        }
        return items
    }

    private fun onChoiceSelected(view: View, item: CharSequence) {
        when (item) {
            "清爽模式", "普通模式" -> {
                config.neatModeState = !config.neatModeState
                toggleView(view, !config.neatModeState)
                showToast(view.context, if (config.neatModeState) "清爽模式" else "普通模式")
            }

            "评论" -> {
                onClickView(view, targetContents = COMMENT_BUTTON_DESCRIPTIONS)
            }

            "收藏" -> {
                onClickView(view, targetContents = COLLECT_BUTTON_DESCRIPTIONS)
            }

            "分享" -> {
                onClickView(view, targetContents = SHARE_BUTTON_DESCRIPTIONS)
            }

            "下载" -> {
                DownloadLogic(
                    hook = this@HLongPressLayout,
                    context = view.context,
                    aweme = aweme ?: HVideoViewHolder.aweme,
                )
            }

            "视频信息" -> {
                singleLaunchMain("$item") {
                    val targetAweme = aweme ?: HVideoViewHolder.aweme
                    val msg = "视频属地: ${targetAweme?.cityInfo()}\n发布时间: ${targetAweme?.createDate()}".trim()
                    showMessageDialog(
                        context = view.context,
                        title = "视频信息",
                        content = msg,
                        singleButton = true,
                    )
                }
            }

            "过滤统计" -> {
                val builder = StringBuilder()
                if (HVerticalViewPager.filterLiveCount > 0) {
                    builder.append("直播过滤: ")
                        .append(HVerticalViewPager.filterLiveCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterImageCount > 0) {
                    builder.append("图文过滤: ")
                        .append(HVerticalViewPager.filterImageCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterAdCount > 0) {
                    builder.append("广告过滤: ")
                        .append(HVerticalViewPager.filterAdCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterLongVideoCount > 0) {
                    builder.append("长视频过滤: ")
                        .append(HVerticalViewPager.filterLongVideoCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterRecommendedCardsCount > 0) {
                    builder.append("推荐卡片过滤: ")
                        .append(HVerticalViewPager.filterRecommendedCardsCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterRecommendedMerchantsCount > 0) {
                    builder.append("推荐商家过滤: ")
                        .append(HVerticalViewPager.filterRecommendedMerchantsCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterEmptyDescCount > 0) {
                    builder.append("空文案过滤: ")
                        .append(HVerticalViewPager.filterEmptyDescCount)
                        .append("\n")
                }
                if (HVerticalViewPager.filterOtherCount > 0) {
                    builder.append("关键字过滤: ").append(HVerticalViewPager.filterOtherCount)
                }
                val msg = builder.toString().trim()
                if (msg.isEmpty()) {
                    showToast(view.context, "未过滤视频")
                } else {
                    showToast(view.context, msg)
                }
            }

            "模块设置" -> {
                ModuleSettingHelper.open(view.context)
            }
        }
    }

    private fun toggleView(view: View, visible: Boolean) {
        // VideoViewHolderRootView extends ViewGroup，改用系统类型，避免引用代理类
        val viewHolderRootView = view as? ViewGroup ?: return
        val monitorScrollFrameLayout = viewHolderRootView.children.lastOrNull {
            it.javaClass.name.contains("MonitorScrollFrameLayout")
        }?.asOrNull<ViewGroup>()

        // 清爽模式
        monitorScrollFrameLayout?.children?.forEach {
            if (it.javaClass.name == PENETRATE_TOUCH_RELATIVE_LAYOUT) {
                it.isVisible = visible
            }
        }

        HMainActivity.toggleView(visible)
    }

    /**
     * 在 [parent] 子树里找到目标控件并触发点击。
     *
     * @param targetContents contentDescription 匹配规则，可给多条（严 → 宽）
     * @param skipClickThrottle 跳过 200ms 防抖。双击路径必须跳过，否则连点两下时
     *        第二下会被当成快速点击吃掉（38.6.0 上表现为「点了没反应」）
     * @return 是否已经点击了某个控件
     */
    private fun onClickView(
        parent: View,
        targetView: Class<out View>? = null,
        targetText: Regex = Regex(""),
        targetHint: Regex = Regex(""),
        targetContents: List<Regex> = emptyList(),
        skipClickThrottle: Boolean = false,
    ): Boolean {
        var clicked = false
        parent.forEachWhereChild {
            if (clicked)
                return@forEachWhereChild true

            var needClick = false
            if (it is TextView) {
                needClick = "${it.text}".containsNotEmpty(targetText)
                needClick = needClick || "${it.hint}".containsNotEmpty(targetHint)
            }
            val contentDescription = "${it.contentDescription}"
            needClick = needClick || targetContents.any { content -> contentDescription.containsNotEmpty(content) }
            needClick = needClick || (targetView?.isInstance(it) ?: false)
            if (!needClick || !it.isShown)
                return@forEachWhereChild false

            // 是否具有点击事件
            val onClickListener = KViewUtils.getOnClickListener(it)
            if (onClickListener != null) {
                if (skipClickThrottle || !KViewUtils.isFastClick(200L)) {
                    onClickListener.onClick(it)
                    clicked = true
                }
                return@forEachWhereChild clicked
            }

            // 模拟手势
            val location = IntArray(2) { 0 }
            it.getLocationOnScreen(location)
            if (location[1] > 0 && location[1] < screenSize.height) { // 是否在屏幕内
                location[0] = location[0] + it.width / 2
                location[1] = location[1] + it.height / 2
                if (skipClickThrottle || !KViewUtils.isFastClick(200)) {
                    KAutomationUtils.simulateClickByView(it, location[0].toFloat(), location[1].toFloat())
                    clicked = true
                }
                return@forEachWhereChild clicked
            }
            false
        }
        return clicked
    }

    private fun CharSequence.containsNotEmpty(regex: Regex): Boolean {
        if (regex.pattern.isEmpty()) return false
        return contains(regex)
    }

    private fun isCandidateHostClassName(name: String): Boolean {
        return !name.startsWith("android.") &&
            !name.startsWith("androidx.") &&
            !name.startsWith("java.") &&
            !name.startsWith("javax.") &&
            !name.startsWith("kotlin.")
    }

    private fun hasFloatPairVoidMethod(clazz: Class<*>): Boolean {
        return runCatching {
            LongPressListenerMethods.hasCallback(clazz)
        }.getOrDefault(false)
    }

    private fun hasAwemeField(clazz: Class<*>): Boolean {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            val found = runCatching {
                current!!.declaredFields.any { it.type.name == "com.ss.android.ugc.aweme.feed.model.Aweme" }
            }.getOrDefault(false)
            if (found) return true
            current = current.superclass
        }
        return false
    }

    private fun ensureListenerHookedFromView(view: View) {
        val viewClassName = view.javaClass.name
        if (viewClassName in runtimeMatchedViewClasses) return

        var sawNonNullListener = false
        var matchedRuntimeListener = false
        runCatching {
            var current: Class<*>? = view.javaClass
            while (current != null && current != View::class.java && current != Any::class.java) {
                current.declaredFields.forEach { field ->
                    val fieldType = field.type
                    if (fieldType.isPrimitive || fieldType.isArray || !isCandidateHostClassName(fieldType.name)) {
                        return@forEach
                    }
                    if (!fieldType.isInterface || !hasFloatPairVoidMethod(fieldType)) {
                        return@forEach
                    }
                    field.isAccessible = true
                    val listener = runCatching { field.get(view) }.getOrNull() ?: return@forEach
                    sawNonNullListener = true
                    val listenerClass = listener.javaClass
                    val hasNamedMethod = runCatching {
                        listenerClass.declaredMethods.any { it.name == "onLongPressAwemeSure" }
                    }.getOrDefault(false)
                    if (hasAwemeField(listenerClass) || hasNamedMethod) {
                        matchedRuntimeListener = true
                        hookLongPressListenerClass(listenerClass, "runtime:${field.name}")
                    }
                }
                current = current.superclass
            }
        }.onFailure {
            KLogCat.tagW(TAG, "运行时定位长按监听失败: ${it.message}")
        }

        if (matchedRuntimeListener) {
            runtimeMatchedViewClasses.add(viewClassName)
            return
        }

        // 同一 View 类的不同实例可能稍后才持有正确监听器；仅去重日志，不永久放弃探测。
        if (hookedListenerClasses.isEmpty() && sawNonNullListener && runtimeProbedViewClasses.add(viewClassName)) {
            KLogCat.tagW(TAG, "未能通过 DexKit 或运行时字段定位长按监听类，将使用 ACTION_CANCEL 兜底")
        }
    }

    private fun hookLongPressListenerClass(clazz: Class<*>, source: String) {
        synchronized(hookedListenerClasses) {
            if (!hookedListenerClasses.add(clazz.name)) return
        }
        val targets = runCatching {
            LongPressListenerMethods.callbacks(clazz)
        }.getOrDefault(emptyList())

        if (targets.isEmpty()) {
            synchronized(hookedListenerClasses) { hookedListenerClasses.remove(clazz.name) }
            KLogCat.tagW(TAG, "长按监听类[$source] ${clazz.name} 未找到 (float,float)->void 方法")
            return
        }

        KLogCat.tagI(TAG, "已挂接长按监听[$source]: ${clazz.name} (${targets.joinToString { it.name }})")
        targets.forEach { method ->
            methodHook(method) {
                onBefore {
                    // 回调没有 View 参数，只拦截当前仍有效的视频手势；评论行回调放行。
                    val activeState = activeVideoGestureState() ?: return@onBefore

                    // 优先使用 ACTION_DOWN 记录的 raw 坐标，确保与 onLongPress 上下半屏判定完全一致。
                    // 先完成拦截判定与 setResultVoid()，避免反射读取 Aweme 异常导致漏拦。
                    val argX = (args.getOrNull(0) as? Float) ?: activeState.down_x
                    val argY = (args.getOrNull(1) as? Float) ?: activeState.down_y
                    val x = if (activeState.down_raw_x >= 0f) activeState.down_raw_x else argX
                    val y = if (activeState.down_raw_y >= 0f) activeState.down_raw_y else argY
                    val action = resolveLongPressAction(x, y)
                    val blocked = LongPressPolicy.shouldBlockNative(action)

                    if (blocked) {
                        activeState.native_blocked = true
                        setResultVoid()
                    }
                    if (callbackLoggedClasses.add(clazz.name)) {
                        KLogCat.tagI(TAG, "长按回调[$source] ${clazz.name}.${method.name}: action=$action, blocked=$blocked")
                    }

                    val resolvedAweme = runCatching {
                        thisObject?.findFieldGetValue<Aweme> { type(Aweme::class.java) }
                    }.getOrNull() ?: HVideoViewHolder.aweme
                    activeState.gesture_aweme = resolvedAweme
                    aweme = resolvedAweme
                }
            }
        }
    }

    init {
        // HookEntity 在父构造期间调用 onInit，此时 BaseHook.handler 也尚未初始化。
        // 子类 init 位于所有实例字段之后，才能安全使用 handler 和监听类集合。
        runCatching {
            DexkitBuilder.longPressEventClazz?.also {
                hookLongPressListenerClass(it, "dexkit")
            }
        }.onFailure { XplerLog.e(it) }
    }
}
