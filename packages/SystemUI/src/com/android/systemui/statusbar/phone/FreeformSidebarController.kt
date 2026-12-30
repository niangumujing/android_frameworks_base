/*
 * Copyright (C) 2026 Udon OS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.statusbar.phone

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.StatusBarManager
import android.app.WindowConfiguration
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import android.window.WindowContainerTransaction
import android.window.WindowOrganizer
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.android.app.displaylib.PerDisplayRepository
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.android.internal.policy.SystemBarUtils
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.display.dagger.SystemUIDisplaySubcomponent
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.res.R
import com.android.systemui.settings.UserTracker
import com.android.systemui.shade.ui.OpticalGlassCardDrawable
import com.android.systemui.shade.ui.ShadeColors
import com.android.systemui.shade.ui.ShadeGlassStyle
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.statusbar.policy.ConfigurationController
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.statusbar.window.StatusBarWindowStateController
import com.android.systemui.statusbar.window.StatusBarWindowStateListener
import com.android.wm.shell.shared.ShellTransitions
import com.android.wm.shell.transition.Transitions
import java.text.Collator
import java.util.concurrent.Executor
import java.util.function.Consumer
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Handles right-side status bar downward swipes to reveal a top-right frosted-glass dropdown card
 * of apps that can be launched directly into freeform / proportional floating windows.
 */
@SysUISingleton
class FreeformSidebarController
@Inject
constructor(
    private val context: Context,
    @Main private val mainExecutor: Executor,
    @Background private val bgExecutor: Executor,
    private val windowManager: WindowManager,
    private val perDisplaySubcomponentRepository: PerDisplayRepository<SystemUIDisplaySubcomponent>,
    private val statusBarStateController: StatusBarStateController,
    private val keyguardStateController: KeyguardStateController,
    configurationController: ConfigurationController,
    broadcastDispatcher: BroadcastDispatcher,
    private val userTracker: UserTracker,
    private val shellTransitions: ShellTransitions,
) {
    private enum class GestureState {
        IDLE,
        TRACKING,
        TRIGGERED,
        CANCELLED,
    }

    private data class AppEntry(
        val component: ComponentName,
        val label: CharSequence,
        val icon: Drawable,
        val isPinned: Boolean,
        val recentRank: Int,
    )

    private data class LoadedPanelData(
        val allApps: List<AppEntry>,
        val recentAndPinnedApps: List<AppEntry>,
        val foregroundFullscreenTask: ActivityManager.RunningTaskInfo?,
    )

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val touchSlop: Int
        get() = ViewConfiguration.get(context).scaledTouchSlop

    private var statusBarWindowStateController: StatusBarWindowStateController? = null

    // Anti-accidental-touch state: require the status bar to already be visible and settled
    // before a right-side downward swipe can open the floating-apps dropdown card.
    private var lastStatusBarState: Int = StatusBarManager.WINDOW_STATE_SHOWING
    private var lastStatusBarShownUptimeMs: Long = 0L

    private var gestureState: GestureState = GestureState.IDLE
    private var downRawX = 0f
    private var downRawY = 0f

    // Overlay UI state (main thread only)
    private var rootView: FrameLayout? = null
    private var scrimView: View? = null
    private var cardView: ViewGroup? = null
    private var titleView: TextView? = null
    private var floatCurrentBtn: TextView? = null
    private var gridContainerView: View? = null
    private var recyclerView: RecyclerView? = null
    private var emptyView: TextView? = null
    private var toggleAllBtn: TextView? = null
    private var blurDrawable: BackgroundBlurDrawable? = null
    private var cardGlassDrawable: OpticalGlassCardDrawable? = null
    private var adapter: AppGridAdapter? = null

    private var isShowing = false
    private var isDismissing = false
    private var showingAllApps = false
    private var loadGeneration = 0
    private var currentData: LoadedPanelData? = null
    private var crossWindowBlurEnabled = false

    private val blurEnabledListener = Consumer<Boolean> { enabled ->
        crossWindowBlurEnabled = enabled
        applyCardGlassBackground()
    }

    private val statusBarWindowStateListener = StatusBarWindowStateListener { state ->
        val prev = lastStatusBarState
        lastStatusBarState = state
        if (state == StatusBarManager.WINDOW_STATE_SHOWING) {
            if (prev != StatusBarManager.WINDOW_STATE_SHOWING) {
                lastStatusBarShownUptimeMs = SystemClock.elapsedRealtime()
            }
        } else {
            resetGesture()
        }
    }

    private val keyguardCallback =
        object : KeyguardStateController.Callback {
            override fun onKeyguardShowingChanged() {
                if (keyguardStateController.isShowing) {
                    resetGesture()
                    dismissPanel(animate = false)
                }
            }
        }

    private val statusBarStateListener =
        object : StatusBarStateController.StateListener {
            override fun onStateChanged(newState: Int) {
                if (newState != StatusBarState.SHADE) {
                    resetGesture()
                    dismissPanel(animate = false)
                }
            }

            override fun onDozingChanged(isDozing: Boolean) {
                if (isDozing) {
                    resetGesture()
                    dismissPanel(animate = false)
                }
            }
        }

    private val configListener =
        object : ConfigurationController.ConfigurationListener {
            override fun onConfigChanged(newConfig: Configuration?) {
                if (isShowing) {
                    dismissPanel(animate = false)
                }
            }

            override fun onThemeChanged() {
                if (isShowing) {
                    dismissPanel(animate = false)
                }
            }

            override fun onUiModeChanged() {
                if (isShowing) {
                    dismissPanel(animate = false)
                }
            }
        }

    private val systemEventReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_CLOSE_SYSTEM_DIALOGS,
                    Intent.ACTION_SCREEN_OFF -> {
                        resetGesture()
                        dismissPanel(animate = false)
                    }
                }
            }
        }

    init {
        ensureStatusBarWindowStateController()
        keyguardStateController.addCallback(keyguardCallback)
        statusBarStateController.addCallback(statusBarStateListener)
        configurationController.addCallback(configListener)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        broadcastDispatcher.registerReceiver(systemEventReceiver, filter, mainExecutor)
    }

    private fun ensureStatusBarWindowStateController(): StatusBarWindowStateController? {
        val existing = statusBarWindowStateController
        if (existing != null) {
            return existing
        }
        val controller =
            perDisplaySubcomponentRepository[Display.DEFAULT_DISPLAY]
                ?.statusBarWindowStateController
                ?: return null
        statusBarWindowStateController = controller
        val showing = controller.windowIsShowing()
        lastStatusBarState =
            if (showing) StatusBarManager.WINDOW_STATE_SHOWING
            else StatusBarManager.WINDOW_STATE_HIDDEN
        lastStatusBarShownUptimeMs = if (showing) 0L else Long.MAX_VALUE
        controller.addListener(statusBarWindowStateListener)
        return controller
    }

    /**
     * Intercepts deliberate downward swipes starting on the right side of the visible status bar.
     *
     * Returns true if this controller consumes the touch event (preventing shade expansion).
     */
    fun onStatusBarTouchEvent(
        statusBarView: View,
        event: MotionEvent,
        isShadeFullyCollapsed: Boolean,
        isShadeViewEnabled: Boolean,
        panelsEnabled: Boolean,
    ): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetGesture()
                if (!canStartRightPullGesture(
                        statusBarView,
                        event,
                        isShadeFullyCollapsed,
                        isShadeViewEnabled,
                        panelsEnabled,
                    )
                ) {
                    return false
                }
                gestureState = GestureState.TRACKING
                downRawX = event.rawX
                downRawY = event.rawY
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (gestureState != GestureState.IDLE) {
                    // Multi-touch cancels right-pull to avoid palm / two-finger false triggers.
                    gestureState = GestureState.CANCELLED
                    return true
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (gestureState == GestureState.IDLE) {
                    return false
                }
                if (gestureState == GestureState.TRACKING) {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val absDx = abs(dx)
                    val cancelSlop = max(touchSlop, dpToPx(12f))
                    val triggerDistance = max(touchSlop * 2, dpToPx(TRIGGER_SWIPE_DP))

                    if (dy < -cancelSlop || (absDx > cancelSlop && absDx > dy)) {
                        // Horizontal or upward swipe: cancel cleanly without opening shade or card.
                        gestureState = GestureState.CANCELLED
                    } else if (dy >= triggerDistance && dy > absDx * VERTICAL_DOMINANCE_RATIO) {
                        gestureState = GestureState.TRIGGERED
                        statusBarView.performHapticFeedback(HapticFeedbackConstants.GESTURE_START)
                        showPanel()
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                val handled = gestureState != GestureState.IDLE
                resetGesture()
                return handled
            }

            else -> return gestureState != GestureState.IDLE
        }
    }

    private fun canStartRightPullGesture(
        statusBarView: View,
        event: MotionEvent,
        isShadeFullyCollapsed: Boolean,
        isShadeViewEnabled: Boolean,
        panelsEnabled: Boolean,
    ): Boolean {
        if (isShowing || !isShadeFullyCollapsed || !isShadeViewEnabled || !panelsEnabled) {
            return false
        }
        // Anti-accidental-touch: status bar must already be showing and settled, never hidden.
        val sbWindowStateController = ensureStatusBarWindowStateController()
        if (sbWindowStateController != null && !sbWindowStateController.windowIsShowing()) {
            return false
        }
        if (lastStatusBarShownUptimeMs == Long.MAX_VALUE) {
            return false
        }
        val elapsedSinceShown = SystemClock.elapsedRealtime() - lastStatusBarShownUptimeMs
        if (elapsedSinceShown < STATUS_BAR_SETTLE_MS) {
            return false
        }
        // Only allow when unlocked on the normal shade state.
        if (statusBarStateController.state != StatusBarState.SHADE ||
            statusBarStateController.isDozing ||
            keyguardStateController.isShowing
        ) {
            return false
        }
        if (event.pointerCount != 1 || event.y < 1f) {
            return false
        }
        if (!isFreeformSupported()) {
            return false
        }
        val width = statusBarView.width
        if (width <= 0) {
            return false
        }
        val location = IntArray(2)
        statusBarView.getLocationOnScreen(location)
        val localX = event.rawX - location[0]
        val zoneWidth = width * RIGHT_TRIGGER_FRACTION
        return if (statusBarView.isLayoutRtl) {
            localX in 0f..zoneWidth
        } else {
            localX >= width - zoneWidth && localX <= width
        }
    }

    private fun isFreeformSupported(): Boolean {
        return Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.DEVELOPMENT_ENABLE_FREEFORM_WINDOWS_SUPPORT,
            0,
        ) != 0
    }

    private fun resetGesture() {
        gestureState = GestureState.IDLE
    }

    fun showPanel() {
        mainExecutor.execute {
            if (isShowing && !isDismissing) {
                return@execute
            }
            if (isDismissing) {
                removeOverlayImmediately()
            }
            showingAllApps = false
            createAndAttachOverlay()
            reloadAppsAsync()
        }
    }

    fun dismissPanel(animate: Boolean = true) {
        mainExecutor.execute {
            if (rootView == null) return@execute
            val card = cardView
            val scrim = scrimView
            if (!isShowing || isDismissing) {
                if (!animate) {
                    removeOverlayImmediately()
                }
                return@execute
            }
            if (!animate || card == null || scrim == null) {
                removeOverlayImmediately()
                return@execute
            }
            isDismissing = true
            card.animate().cancel()
            scrim.animate().cancel()
            card.pivotX = if (card.isLayoutRtl) 0f else card.width.toFloat()
            card.pivotY = 0f
            scrim.animate()
                .alpha(0f)
                .setDuration(DISMISS_ANIM_MS)
                .setInterpolator(DISMISS_INTERPOLATOR)
                .start()
            card.animate()
                .alpha(0f)
                .scaleX(0.92f)
                .scaleY(0.88f)
                .translationY(-dpToPx(20f).toFloat())
                .setDuration(DISMISS_ANIM_MS)
                .setInterpolator(DISMISS_INTERPOLATOR)
                .withEndAction {
                    removeOverlayImmediately()
                }
                .start()
        }
    }

    private fun createAndAttachOverlay() {
        val inflater = LayoutInflater.from(context)
        val inflated =
            inflater.inflate(R.layout.udon_freeform_sidebar_panel, null) as FrameLayout
        val root =
            object : FrameLayout(context) {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                            if (showingAllApps) {
                                showingAllApps = false
                                bindCurrentMode()
                            } else {
                                dismissPanel(animate = true)
                            }
                        }
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
            }.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                addView(
                    inflated,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }

        val scrim = inflated.requireViewById<View>(R.id.freeform_panel_scrim)
        val card = inflated.requireViewById<ViewGroup>(R.id.freeform_panel_card)
        val headerTitle = inflated.requireViewById<TextView>(R.id.freeform_panel_title)
        val floatBtn = inflated.requireViewById<TextView>(R.id.freeform_float_current_btn)
        val gridContainer = inflated.requireViewById<View>(R.id.freeform_grid_container)
        val recycler = inflated.requireViewById<RecyclerView>(R.id.freeform_apps_recycler)
        val empty = inflated.requireViewById<TextView>(R.id.freeform_empty_text)
        val toggleBtn = inflated.requireViewById<TextView>(R.id.freeform_toggle_all_btn)

        scrim.setBackgroundColor(0x24000000)
        val cardCornerRadiusPx =
            context.resources.getDimensionPixelSize(R.dimen.notification_scrim_corner_radius)
        val cardBlurRadiusPx =
            context.resources.getDimensionPixelSize(R.dimen.max_shade_window_blur_radius)
        cardGlassDrawable =
            OpticalGlassCardDrawable(
                cornerRadiusPx = cardCornerRadiusPx.toFloat(),
                strokeWidthPx = max(1f, context.resources.displayMetrics.density),
                isNightMode = ShadeGlassStyle.isNightMode(context),
            )

        // Position top-right dropdown card cleanly below the status bar.
        val metricsBounds = windowManager.currentWindowMetrics.bounds
        val statusBarHeight = SystemBarUtils.getStatusBarHeight(context)
        val horizontalMargin = dpToPx(12f)
        val cardWidth = min(dpToPx(CARD_WIDTH_DP), max(dpToPx(240f), metricsBounds.width() - horizontalMargin * 2))
        (card.layoutParams as FrameLayout.LayoutParams).apply {
            width = cardWidth
            gravity = Gravity.TOP or Gravity.END
            topMargin = statusBarHeight + dpToPx(8f)
            marginEnd = horizontalMargin
        }

        val gridAdapter = AppGridAdapter(
            onAppClick = { entry -> onAppClicked(entry) },
            onAppLongClick = { entry, anchor -> onAppLongClicked(entry, anchor) },
        )
        recycler.layoutManager = GridLayoutManager(context, GRID_SPAN_COUNT)
        recycler.adapter = gridAdapter
        recycler.itemAnimator = null

        scrim.setOnClickListener { dismissPanel(animate = true) }
        toggleBtn.setOnClickListener {
            showingAllApps = !showingAllApps
            bindCurrentMode()
        }
        floatBtn.setOnClickListener {
            val task = currentData?.foregroundFullscreenTask ?: return@setOnClickListener
            dismissPanel(animate = true)
            bgExecutor.execute { moveExistingTaskToFreeform(task) }
        }

        card.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    crossWindowBlurEnabled = windowManager.isCrossWindowBlurEnabled
                    windowManager.addCrossWindowBlurEnabledListener(blurEnabledListener)
                    blurDrawable = v.viewRootImpl?.createBackgroundBlurDrawable()?.apply {
                        setCornerRadius(cardCornerRadiusPx.toFloat())
                        setBlurRadius(if (crossWindowBlurEnabled) cardBlurRadiusPx else 0)
                    }
                    applyCardGlassBackground()
                }

                override fun onViewDetachedFromWindow(v: View) {
                    windowManager.removeCrossWindowBlurEnabledListener(blurEnabledListener)
                    blurDrawable?.setBlurRadius(0)
                    blurDrawable = null
                }
            }
        )

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            setTitle("UdonFreeformSidebar")
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }

        rootView = root
        scrimView = scrim
        cardView = card
        titleView = headerTitle
        floatCurrentBtn = floatBtn
        gridContainerView = gridContainer
        recyclerView = recycler
        emptyView = empty
        toggleAllBtn = toggleBtn
        adapter = gridAdapter
        isShowing = true
        isDismissing = false

        // Initialize frosted shade colors before attaching so there is no unstyled first frame.
        crossWindowBlurEnabled = windowManager.isCrossWindowBlurEnabled
        applyCardGlassBackground()

        // Prepare top-right dropdown unfurl animation.
        scrim.alpha = 0f
        card.alpha = 0f
        card.scaleX = 0.90f
        card.scaleY = 0.86f
        card.translationY = -dpToPx(28f).toFloat()

        try {
            windowManager.addView(root, lp)
            root.requestFocus()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add freeform dropdown overlay", e)
            removeOverlayImmediately()
            return
        }

        // Bind cached items immediately if available so the dropdown opens with zero flicker.
        if (currentData != null) {
            bindCurrentMode()
        }

        card.post {
            if (!isShowing || isDismissing || cardView !== card) return@post
            card.pivotX = if (card.isLayoutRtl) 0f else card.width.toFloat()
            card.pivotY = 0f
            scrim.animate()
                .alpha(1f)
                .setDuration(OPEN_SCRIM_ANIM_MS)
                .setInterpolator(OPEN_INTERPOLATOR)
                .start()
            card.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(OPEN_CARD_ANIM_MS)
                .setInterpolator(OPEN_INTERPOLATOR)
                .start()
        }
    }

    private fun applyCardGlassBackground() {
        val card = cardView ?: return
        val blur = blurDrawable
        val cardBlurRadiusPx =
            context.resources.getDimensionPixelSize(R.dimen.max_shade_window_blur_radius)
        val isNight = ShadeGlassStyle.isNightMode(context)
        val panelColor =
            if (crossWindowBlurEnabled) {
                ShadeGlassStyle.sidebarCardGlassColor(context)
            } else {
                ShadeColors.shadePanel(context, /* blurSupported= */ false, /* withScrim= */ true)
            }
        val glassOverlay =
            cardGlassDrawable?.apply {
                configure(
                    fillColor = panelColor,
                    nightMode = isNight,
                    opticalFinish = crossWindowBlurEnabled,
                )
            }

        if (crossWindowBlurEnabled && blur != null && glassOverlay != null) {
            blur.setBlurRadius(cardBlurRadiusPx)
            card.background = LayerDrawable(arrayOf(blur, glassOverlay))
        } else {
            blur?.setBlurRadius(0)
            if (glassOverlay != null) {
                card.background = glassOverlay
            } else {
                card.setBackgroundColor(panelColor)
            }
        }

        val surfaceCardColor =
            if (crossWindowBlurEnabled) {
                ShadeGlassStyle.sidebarInnerGlassColor(context)
            } else {
                context.getColor(com.android.internal.R.color.materialColorSurfaceContainer)
            }
        val innerStrokePx = max(1, (context.resources.displayMetrics.density * 0.8f + 0.5f).toInt())
        val innerRimColor = ShadeGlassStyle.glassInnerRimStrokeColor(context)

        gridContainerView?.let { container ->
            (container.background?.mutate() as? GradientDrawable)?.let { bg ->
                bg.setColor(surfaceCardColor)
                if (crossWindowBlurEnabled) {
                    bg.setStroke(innerStrokePx, innerRimColor)
                } else {
                    bg.setStroke(0, 0)
                }
                container.background = bg
            }
        }

        toggleAllBtn?.let { btn ->
            val ripple = btn.background?.mutate() as? RippleDrawable
            val bg = ripple?.findDrawableByLayerId(android.R.id.background) as? GradientDrawable
            if (ripple != null && bg != null) {
                bg.setColor(surfaceCardColor)
                if (crossWindowBlurEnabled) {
                    bg.setStroke(innerStrokePx, innerRimColor)
                } else {
                    bg.setStroke(0, 0)
                }
                btn.background = ripple
            }
        }
    }

    private fun removeOverlayImmediately() {
        val root = rootView
        rootView = null
        scrimView = null
        cardView = null
        titleView = null
        floatCurrentBtn = null
        gridContainerView = null
        recyclerView = null
        emptyView = null
        toggleAllBtn = null
        blurDrawable = null
        cardGlassDrawable = null
        adapter = null
        isShowing = false
        isDismissing = false
        if (root != null && root.isAttachedToWindow) {
            try {
                windowManager.removeViewImmediate(root)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to remove freeform dropdown overlay", e)
            }
        }
    }

    private fun reloadAppsAsync() {
        val gen = ++loadGeneration
        val userHandle = userTracker.userHandle
        val userId = userHandle.identifier
        bgExecutor.execute {
            val data = loadPanelData(userHandle, userId)
            mainExecutor.execute {
                if (gen != loadGeneration || !isShowing) return@execute
                currentData = data
                bindCurrentMode()
            }
        }
    }

    private fun bindCurrentMode() {
        val data = currentData ?: return
        val items = if (showingAllApps) data.allApps else data.recentAndPinnedApps

        titleView?.setText(
            if (showingAllApps) {
                R.string.udon_freeform_panel_all_apps_title
            } else {
                R.string.udon_freeform_panel_title
            }
        )
        toggleAllBtn?.setText(
            if (showingAllApps) {
                R.string.udon_freeform_panel_show_recent
            } else {
                R.string.udon_freeform_panel_show_all
            }
        )
        floatCurrentBtn?.visibility =
            if (data.foregroundFullscreenTask != null) View.VISIBLE else View.GONE

        adapter?.submitList(items)
        emptyView?.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        recyclerView?.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        if (items.isNotEmpty()) {
            updateRecyclerHeight(items.size)
            recyclerView?.scrollToPosition(0)
        }
    }

    private fun updateRecyclerHeight(itemCount: Int) {
        val recycler = recyclerView ?: return
        val metrics = windowManager.currentWindowMetrics
        val displayHeight = metrics.bounds.height()
        val statusBarHeight = SystemBarUtils.getStatusBarHeight(context)
        val navInset = metrics.windowInsets
            .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
        // Reserve room for header, footer, top margin, and bottom breathing space.
        val availableForGrid = max(dpToPx(140f), displayHeight - statusBarHeight - navInset - dpToPx(176f))
        val modeMaxHeight = dpToPx(if (showingAllApps) ALL_APPS_MAX_HEIGHT_DP else RECENT_MAX_HEIGHT_DP)
        val cappedMaxHeight = min(availableForGrid, modeMaxHeight)

        val rows = max(1, ceil(itemCount.toDouble() / GRID_SPAN_COUNT).toInt())
        val desiredHeight = rows * dpToPx(APP_ROW_HEIGHT_DP) + dpToPx(12f)
        val targetHeight = min(desiredHeight, cappedMaxHeight)

        val lp = recycler.layoutParams
        if (lp.height != targetHeight) {
            lp.height = targetHeight
            recycler.layoutParams = lp
        }
    }

    @SuppressLint("MissingPermission")
    private fun loadPanelData(userHandle: UserHandle, userId: Int): LoadedPanelData {
        val launcherApps = context.getSystemService(LauncherApps::class.java)
        val am = context.getSystemService(ActivityManager::class.java)
        val homePackage = resolveHomePackage()
        val pinnedList = readPinnedComponents(userId)
        val pinnedOrder = pinnedList.withIndex().associate { (index, value) -> value to index }

        // Build recency rank by package from live + recent tasks.
        val recentPackageRank = LinkedHashMap<String, Int>()
        var foregroundFullscreenTask: ActivityManager.RunningTaskInfo? = null
        val displayId = context.displayId

        if (am != null) {
            val runningTasks = try {
                am.getRunningTasks(MAX_RUNNING_TASKS)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query running tasks", e)
                emptyList()
            }
            for (task in runningTasks) {
                if (task.displayId != displayId || task.userId != userId) continue
                val pkg = task.baseActivity?.packageName ?: task.topActivity?.packageName ?: continue
                if (pkg == homePackage || pkg == context.packageName) continue
                if (foregroundFullscreenTask == null &&
                    task.isVisible &&
                    task.windowingMode == WindowConfiguration.WINDOWING_MODE_FULLSCREEN
                ) {
                    foregroundFullscreenTask = task
                }
                if (!recentPackageRank.containsKey(pkg)) {
                    recentPackageRank[pkg] = recentPackageRank.size
                }
            }

            val recentTasks = try {
                @Suppress("DEPRECATION")
                am.getRecentTasks(MAX_RECENT_TASKS, ActivityManager.RECENT_IGNORE_UNAVAILABLE)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to query recent tasks", e)
                emptyList()
            }
            for (info in recentTasks) {
                val baseIntent = info.baseIntent
                val pkg = baseIntent.component?.packageName
                    ?: baseIntent.`package`
                    ?: continue
                if (pkg == homePackage || pkg == context.packageName) continue
                if (!recentPackageRank.containsKey(pkg)) {
                    recentPackageRank[pkg] = recentPackageRank.size
                }
            }
        }

        val activities: List<LauncherActivityInfo> = try {
            launcherApps?.getActivityList(null, userHandle) ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query LauncherApps", e)
            emptyList()
        }

        val iconDensity = context.resources.displayMetrics.densityDpi
        val entries = ArrayList<AppEntry>(activities.size)
        val seenComponents = HashSet<ComponentName>(activities.size)
        for (info in activities) {
            val component = info.componentName
            val pkg = component.packageName
            if (pkg == homePackage || pkg == context.packageName) continue
            if (!seenComponents.add(component)) continue
            val flattened = component.flattenToShortString()
            val label = info.label?.takeIf { it.isNotBlank() } ?: pkg
            val icon = try {
                info.getBadgedIcon(iconDensity)
            } catch (e: Exception) {
                context.packageManager.defaultActivityIcon
            }
            val recentRank = recentPackageRank[pkg] ?: Int.MAX_VALUE
            entries.add(
                AppEntry(
                    component = component,
                    label = label,
                    icon = icon,
                    isPinned = pinnedOrder.containsKey(flattened),
                    recentRank = recentRank,
                )
            )
        }

        val collator = Collator.getInstance()
        val allSorted = entries.sortedWith(
            Comparator { a, b ->
                val pinA = pinnedOrder[a.component.flattenToShortString()] ?: Int.MAX_VALUE
                val pinB = pinnedOrder[b.component.flattenToShortString()] ?: Int.MAX_VALUE
                if (pinA != pinB) return@Comparator pinA.compareTo(pinB)
                if (a.recentRank != b.recentRank) return@Comparator a.recentRank.compareTo(b.recentRank)
                collator.compare(a.label.toString(), b.label.toString())
            }
        )

        // Default view: pinned favorites first, then recently used apps, padded to at least 8
        // launchable apps so the card always has useful options even after clearing recents.
        val recentAndPinned = ArrayList<AppEntry>()
        val added = HashSet<ComponentName>()
        for (entry in allSorted) {
            if (entry.isPinned || entry.recentRank != Int.MAX_VALUE) {
                if (added.add(entry.component)) {
                    recentAndPinned.add(entry)
                }
                if (recentAndPinned.size >= MAX_DEFAULT_ITEMS) break
            }
        }
        if (recentAndPinned.size < MIN_DEFAULT_ITEMS) {
            for (entry in allSorted) {
                if (added.add(entry.component)) {
                    recentAndPinned.add(entry)
                }
                if (recentAndPinned.size >= MIN_DEFAULT_ITEMS) break
            }
        }

        return LoadedPanelData(
            allApps = allSorted,
            recentAndPinnedApps = recentAndPinned,
            foregroundFullscreenTask = foregroundFullscreenTask,
        )
    }

    private fun resolveHomePackage(): String? {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return context.packageManager
            .resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo
            ?.packageName
    }

    private fun onAppClicked(entry: AppEntry) {
        val userHandle = userTracker.userHandle
        val userId = userHandle.identifier
        dismissPanel(animate = true)
        bgExecutor.execute {
            launchAppInFreeform(entry.component, userHandle, userId)
        }
    }

    private fun onAppLongClicked(entry: AppEntry, anchor: View) {
        anchor.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val userId = userTracker.userId
        val key = entry.component.flattenToShortString()
        val pinned = readPinnedComponents(userId).toMutableList()
        val nowPinned = if (pinned.contains(key)) {
            pinned.remove(key)
            false
        } else {
            pinned.add(key)
            true
        }
        writePinnedComponents(userId, pinned)
        val toastMsg = context.getString(
            if (nowPinned) R.string.udon_freeform_panel_pinned else R.string.udon_freeform_panel_unpinned,
            entry.label,
        )
        Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
        reloadAppsAsync()
    }

    @SuppressLint("MissingPermission")
    private fun launchAppInFreeform(
        component: ComponentName,
        userHandle: UserHandle,
        userId: Int,
    ) {
        val am = context.getSystemService(ActivityManager::class.java)
        val displayId = context.displayId
        val runningTask = am?.getRunningTasks(MAX_RUNNING_TASKS)?.firstOrNull { task ->
            task.displayId == displayId &&
                task.userId == userId &&
                task.activityType != WindowConfiguration.ACTIVITY_TYPE_HOME &&
                (task.baseActivity?.packageName == component.packageName ||
                    task.topActivity?.packageName == component.packageName)
        }

        if (runningTask != null) {
            if (moveExistingTaskToFreeform(runningTask)) {
                return
            }
        }

        try {
            val intent = Intent.makeMainActivity(component).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                )
            }
            val bounds = computeLaunchBounds(am, displayId)
            val options = ActivityOptions.makeBasic().apply {
                launchWindowingMode = WindowConfiguration.WINDOWING_MODE_FREEFORM
                launchBounds = bounds
                launchDisplayId = displayId
            }
            context.startActivityAsUser(intent, options.toBundle(), userHandle)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch $component in freeform", e)
            mainExecutor.execute {
                Toast.makeText(
                    context,
                    R.string.udon_freeform_panel_launch_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun moveExistingTaskToFreeform(task: ActivityManager.RunningTaskInfo): Boolean {
        return try {
            val am = context.getSystemService(ActivityManager::class.java)
            val wct = WindowContainerTransaction()
            if (task.windowingMode == WindowConfiguration.WINDOWING_MODE_MULTI_WINDOW) {
                wct.reparent(task.token, null, true)
            }
            if (task.windowingMode != WindowConfiguration.WINDOWING_MODE_FREEFORM) {
                wct.setWindowingMode(task.token, WindowConfiguration.WINDOWING_MODE_FREEFORM)
                wct.setBounds(task.token, computeLaunchBounds(am, task.displayId))
            }
            wct.reorder(task.token, true)
            if (Transitions.ENABLE_SHELL_TRANSITIONS) {
                val transitionType = if (task.isVisible) {
                    WindowManager.TRANSIT_CHANGE
                } else {
                    WindowManager.TRANSIT_TO_FRONT
                }
                shellTransitions.startTransition(transitionType, wct)
            } else {
                WindowOrganizer().applyTransaction(wct)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to move running task ${task.taskId} to freeform", e)
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun computeLaunchBounds(am: ActivityManager?, displayId: Int): Rect {
        val metrics = windowManager.currentWindowMetrics
        val fullBounds = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        val stable = Rect(
            fullBounds.left + insets.left,
            fullBounds.top + insets.top,
            fullBounds.right - insets.right,
            fullBounds.bottom - insets.bottom,
        )
        if (stable.isEmpty) {
            stable.set(fullBounds)
        }

        val isLandscapeDisplay = stable.width() > stable.height()
        val width = (stable.width() * if (isLandscapeDisplay) 0.50f else 0.58f).toInt()
        val height = (stable.height() * if (isLandscapeDisplay) 0.78f else 0.56f).toInt()
        var left = stable.left + (stable.width() - width) / 2
        var top = if (isLandscapeDisplay) {
            stable.top + (stable.height() - height) / 2
        } else {
            stable.top + dpToPx(44f)
        }

        // Slightly cascade if another visible freeform task sits at nearly the same top-left.
        val visibleFreeformBounds = am?.getRunningTasks(MAX_RUNNING_TASKS)
            ?.filter {
                it.displayId == displayId &&
                    it.isVisible &&
                    it.windowingMode == WindowConfiguration.WINDOWING_MODE_FREEFORM
            }
            ?.map { it.configuration.windowConfiguration.bounds }
            ?: emptyList()

        val cascadeStep = dpToPx(24f)
        val proximity = dpToPx(16f)
        for (step in 0 until 4) {
            val collides = visibleFreeformBounds.any { existing ->
                abs(existing.left - left) < proximity && abs(existing.top - top) < proximity
            }
            if (!collides) break
            left += cascadeStep
            top += cascadeStep
        }

        left = left.coerceIn(stable.left, max(stable.left, stable.right - width))
        top = top.coerceIn(stable.top, max(stable.top, stable.bottom - height))
        return Rect(left, top, left + width, top + height)
    }

    private fun readPinnedComponents(userId: Int): List<String> {
        val raw = prefs.getString(pinnedPrefKey(userId), null) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return raw.split(PIN_DELIMITER).filter { it.isNotBlank() }
    }

    private fun writePinnedComponents(userId: Int, components: List<String>) {
        prefs.edit()
            .putString(pinnedPrefKey(userId), components.joinToString(PIN_DELIMITER))
            .apply()
    }

    private fun pinnedPrefKey(userId: Int): String = "pinned_components_u$userId"

    private fun dpToPx(dp: Float): Int {
        return (dp * context.resources.displayMetrics.density + 0.5f).toInt()
    }

    private class AppGridAdapter(
        private val onAppClick: (AppEntry) -> Unit,
        private val onAppLongClick: (AppEntry, View) -> Unit,
    ) : RecyclerView.Adapter<AppGridAdapter.AppViewHolder>() {

        private var items: List<AppEntry> = emptyList()

        fun submitList(newItems: List<AppEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.udon_freeform_sidebar_app_item, parent, false)
            return AppViewHolder(view)
        }

        override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
            val entry = items[position]
            holder.icon.setImageDrawable(entry.icon)
            holder.label.text = entry.label
            holder.pinBadge.visibility = if (entry.isPinned) View.VISIBLE else View.GONE
            holder.itemView.setOnClickListener { onAppClick(entry) }
            holder.itemView.setOnLongClickListener { view ->
                onAppLongClick(entry, view)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        class AppViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val icon: ImageView = itemView.requireViewById(R.id.freeform_app_icon)
            val label: TextView = itemView.requireViewById(R.id.freeform_app_label)
            val pinBadge: View = itemView.requireViewById(R.id.freeform_app_pin_badge)
        }
    }

    companion object {
        private const val TAG = "FreeformSidebarCtrl"
        private const val PREFS_NAME = "udon_freeform_sidebar_prefs"
        private const val PIN_DELIMITER = "\n"

        // Rightmost 28% of the status bar triggers the floating-apps dropdown on downward swipe.
        private const val RIGHT_TRIGGER_FRACTION = 0.28f
        private const val STATUS_BAR_SETTLE_MS = 220L
        private const val TRIGGER_SWIPE_DP = 24f
        private const val VERTICAL_DOMINANCE_RATIO = 1.35f

        private const val GRID_SPAN_COUNT = 4
        private const val CARD_WIDTH_DP = 320f
        private const val APP_ROW_HEIGHT_DP = 82f
        private const val RECENT_MAX_HEIGHT_DP = 264f
        private const val ALL_APPS_MAX_HEIGHT_DP = 416f

        private const val MIN_DEFAULT_ITEMS = 8
        private const val MAX_DEFAULT_ITEMS = 16
        private const val MAX_RUNNING_TASKS = 32
        private const val MAX_RECENT_TASKS = 24

        private const val OPEN_CARD_ANIM_MS = 230L
        private const val OPEN_SCRIM_ANIM_MS = 180L
        private const val DISMISS_ANIM_MS = 150L
        private val OPEN_INTERPOLATOR = PathInterpolator(0.2f, 0.9f, 0.2f, 1f)
        private val DISMISS_INTERPOLATOR = PathInterpolator(0.4f, 0f, 1f, 1f)
    }
}
