/*
 * Copyright (C) 2023 The Android Open Source Project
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

package com.android.wm.shell.windowdecor;

import static android.view.MotionEvent.ACTION_CANCEL;
import static android.view.MotionEvent.ACTION_DOWN;
import static android.view.MotionEvent.ACTION_UP;

import static com.android.wm.shell.windowdecor.DragResizeWindowGeometry.getFineResizeCornerSize;
import static com.android.wm.shell.windowdecor.DragResizeWindowGeometry.getLargeResizeCornerSize;
import static com.android.wm.shell.windowdecor.DragResizeWindowGeometry.getResizeEdgeHandleSize;
import static com.android.wm.shell.windowdecor.DragResizeWindowGeometry.getResizeHandleEdgeInset;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.ActivityManager.RunningTaskInfo;
import android.app.WindowConfiguration;
import android.app.WindowConfiguration.WindowingMode;
import android.content.ContentResolver;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Insets;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Region;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Size;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Display;
import android.view.HapticFeedbackConstants;
import android.view.InputEvent;
import android.view.InputEventReceiver;
import android.view.InputMonitor;
import android.view.InsetsSource;
import android.view.InsetsState;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewOutlineProvider;
import android.view.ViewRootImpl;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowManagerGlobal;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.ImageButton;
import android.window.SurfaceSyncGroup;
import android.window.WindowContainerTransaction;

import com.android.internal.annotations.VisibleForTesting;
import com.android.internal.graphics.ColorUtils;
import com.android.internal.graphics.drawable.BackgroundBlurDrawable;
import com.android.wm.shell.R;
import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.DisplayController;
import com.android.wm.shell.common.DisplayLayout;
import com.android.wm.shell.common.ShellExecutor;
import com.android.wm.shell.common.SyncTransactionQueue;
import com.android.wm.shell.shared.annotations.ShellBackgroundThread;
import com.android.wm.shell.shared.annotations.ShellMainThread;
import com.android.wm.shell.shared.desktopmode.DesktopConfig;
import com.android.wm.shell.transition.Transitions;
import com.android.wm.shell.windowdecor.additionalviewcontainer.AdditionalViewHostViewContainer;
import com.android.wm.shell.windowdecor.caption.OccludingElement;
import com.android.wm.shell.windowdecor.common.viewhost.WindowDecorViewHost;
import com.android.wm.shell.windowdecor.common.viewhost.WindowDecorViewHostSupplier;
import com.android.wm.shell.windowdecor.extension.TaskInfoKt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Defines visuals and behaviors of a window decoration of a caption bar and shadows. It works with
 * {@link CaptionWindowDecorViewModel}. The caption bar contains a back button, minimize button,
 * maximize button and close button.
 */
public class CaptionWindowDecoration extends WindowDecoration<WindowDecorLinearLayout> {
    private final Handler mHandler;
    private final @NonNull Transitions mTransitions;
    private final @ShellMainThread ShellExecutor mMainExecutor;
    private final Choreographer mChoreographer;
    private final SyncTransactionQueue mSyncQueue;
    private final DesktopConfig mDesktopConfig;

    private View.OnClickListener mOnCaptionButtonClickListener;
    private View.OnTouchListener mOnCaptionTouchListener;
    private DragPositioningCallback mDragPositioningCallback;
    private DragResizeInputListener mDragResizeListener;

    /**
     * Whether we're receiving a gesture received from {@link DragResizeInputListener} started in
     * the root view.
     */
    private boolean mInjectingGestureOfInterest = false;

    private static final String SETTING_FREEFORM_PROPORTIONAL_PACKAGES =
            "udon_freeform_proportional_packages";
    private static final long HANDLE_MENU_OPEN_ANIM_MS = 160L;
    private static final long HANDLE_MENU_CLOSE_ANIM_MS = 140L;
    private static final Interpolator HANDLE_MENU_OPEN_INTERPOLATOR =
            new PathInterpolator(0.2f, 0f, 0f, 1f);
    private static final Interpolator HANDLE_MENU_CLOSE_INTERPOLATOR =
            new PathInterpolator(0.4f, 0f, 1f, 1f);

    private RelayoutParams mRelayoutParams = new RelayoutParams();
    private final RelayoutResult<WindowDecorLinearLayout> mResult =
            new RelayoutResult<>();
    private int mLastCaptionColor = Color.TRANSPARENT;
    @Nullable private AdditionalViewHostViewContainer mHandleMenu;
    @Nullable private AdditionalViewHostViewContainer mClosingHandleMenu;
    private int mHandleMenuTaskWidth = -1;
    private final Rect mHandleMenuBoundsInTask = new Rect();
    @Nullable private InputMonitor mMenuInputMonitor;
    @Nullable private InputEventReceiver mMenuInputEventReceiver;
    @Nullable private BackgroundBlurDrawable mMenuBlurDrawable;
    @Nullable private View mMenuBlurView;
    @Nullable private WindowManager mMenuBlurWindowManager;
    @Nullable private Consumer<Boolean> mMenuBlurEnabledListener;
    private boolean mCrossWindowBlurEnabled;
    @Nullable private BackgroundBlurDrawable mPillBlurDrawable;
    @Nullable private View mPillBlurView;
    @Nullable private WindowManager mPillBlurWindowManager;
    @Nullable private Consumer<Boolean> mPillBlurEnabledListener;
    private boolean mPillCrossWindowBlurEnabled;

    CaptionWindowDecoration(
            Context context,
            @NonNull Context userContext,
            DisplayController displayController,
            ShellTaskOrganizer taskOrganizer,
            RunningTaskInfo taskInfo,
            SurfaceControl taskSurface,
            Handler handler,
            @NonNull Transitions transitions,
            @ShellMainThread ShellExecutor mainExecutor,
            @ShellBackgroundThread ShellExecutor bgExecutor,
            Choreographer choreographer,
            SyncTransactionQueue syncQueue,
            @NonNull WindowDecorViewHostSupplier<WindowDecorViewHost> windowDecorViewHostSupplier,
            DesktopConfig desktopConfig) {
        super(context, handler, transitions, userContext, displayController, taskOrganizer,
                taskInfo, taskSurface, windowDecorViewHostSupplier, bgExecutor);
        mHandler = handler;
        mTransitions = transitions;
        mMainExecutor = mainExecutor;
        mChoreographer = choreographer;
        mSyncQueue = syncQueue;
        mDesktopConfig = desktopConfig;
    }

    void setCaptionListeners(
            View.OnClickListener onCaptionButtonClickListener,
            View.OnTouchListener onCaptionTouchListener) {
        mOnCaptionButtonClickListener = onCaptionButtonClickListener;
        mOnCaptionTouchListener = onCaptionTouchListener;
    }

    void setDragPositioningCallback(DragPositioningCallback dragPositioningCallback) {
        mDragPositioningCallback = dragPositioningCallback;
    }

    boolean isDotHandleEnabled() {
        return mContext.getResources().getBoolean(R.bool.config_freeformUseDotHandle);
    }

    @NonNull
    Rect calculateValidDragArea() {
        final Context displayContext = mDisplayController.getDisplayContext(mTaskInfo.displayId);
        if (displayContext == null) return new Rect();
        final int taskWidth = mTaskInfo.configuration.windowConfiguration.getBounds().width();
        final DisplayLayout layout = mDisplayController.getDisplayLayout(mTaskInfo.displayId);
        final int displayWidth = layout.width();
        final Rect stableBounds = new Rect();
        layout.getStableBounds(stableBounds);
        final InsetsState insetsState = mDisplayController.getInsetsState(mTaskInfo.displayId);
        if (insetsState != null) {
            for (int i = insetsState.sourceSize() - 1; i >= 0; i--) {
                final InsetsSource source = insetsState.sourceAt(i);
                if (source.getType() == WindowInsets.Type.statusBars() && source.isVisible()) {
                    final Rect frame = source.getFrame();
                    if (!frame.isEmpty() && frame.top == 0 && frame.bottom > stableBounds.top) {
                        stableBounds.top = frame.bottom;
                    }
                }
            }
        }
        if (isDotHandleEnabled()) {
            final int handleWidth = loadDimensionPixelSize(mContext.getResources(),
                    R.dimen.freeform_handle_width);
            final int handleHeight = loadDimensionPixelSize(mContext.getResources(),
                    R.dimen.freeform_handle_height);
            final int halfOverflow = Math.max(0, (taskWidth - handleWidth) / 2);
            final int minX = -halfOverflow;
            final int maxX = displayWidth - taskWidth + halfOverflow;
            return new Rect(
                    minX,
                    stableBounds.top,
                    Math.max(minX, maxX),
                    stableBounds.bottom - handleHeight);
        }

        final int leftButtonsWidth = loadDimensionPixelSize(mContext.getResources(),
                R.dimen.caption_left_buttons_width);

        // On a smaller screen, don't require as much empty space on screen, as offscreen
        // drags will be restricted too much.
        final int requiredEmptySpaceId = displayContext
                .getResources().getConfiguration().smallestScreenWidthDp >= 600
                ? R.dimen.freeform_required_visible_empty_space_in_header :
                R.dimen.small_screen_required_visible_empty_space_in_header;
        final int requiredEmptySpace = loadDimensionPixelSize(mContext.getResources(),
                requiredEmptySpaceId);

        final int rightButtonsWidth = loadDimensionPixelSize(mContext.getResources(),
                R.dimen.caption_right_buttons_width);
        return new Rect(
                determineMinX(leftButtonsWidth, rightButtonsWidth, requiredEmptySpace,
                        taskWidth),
                stableBounds.top,
                determineMaxX(leftButtonsWidth, rightButtonsWidth, requiredEmptySpace, taskWidth,
                        displayWidth),
                determineMaxY(requiredEmptySpace, stableBounds));
    }


    /**
     * Determine the lowest x coordinate of a freeform task. Used for restricting drag inputs.
     */
    private int determineMinX(int leftButtonsWidth, int rightButtonsWidth, int requiredEmptySpace,
            int taskWidth) {
        // Do not let apps with < 48dp empty header space go off the left edge at all.
        if (leftButtonsWidth + rightButtonsWidth + requiredEmptySpace > taskWidth) {
            return 0;
        }
        return -taskWidth + requiredEmptySpace + rightButtonsWidth;
    }

    /**
     * Determine the highest x coordinate of a freeform task. Used for restricting drag inputs.
     */
    private int determineMaxX(int leftButtonsWidth, int rightButtonsWidth, int requiredEmptySpace,
            int taskWidth, int displayWidth) {
        // Do not let apps with < 48dp empty header space go off the right edge at all.
        if (leftButtonsWidth + rightButtonsWidth + requiredEmptySpace > taskWidth) {
            return displayWidth - taskWidth;
        }
        return displayWidth - requiredEmptySpace - leftButtonsWidth;
    }

    /**
     * Determine the highest y coordinate of a freeform task. Used for restricting drag inputs.
     */
    private int determineMaxY(int requiredEmptySpace, Rect stableBounds) {
        return stableBounds.bottom - requiredEmptySpace;
    }

    @Override
    void relayout(RunningTaskInfo taskInfo, boolean hasGlobalFocus,
            @NonNull Region displayExclusionRegion) {
        final SurfaceControl.Transaction t = new SurfaceControl.Transaction();
        // The crop and position of the task should only be set when a task is fluid resizing. In
        // all other cases, it is expected that the transition handler positions and crops the task
        // in order to allow the handler time to animate before the task before the final
        // position and crop are set.
        final boolean shouldSetTaskVisibilityPositionAndCrop =
                mTaskDragResizer.isResizingOrAnimating();
        // Use |applyStartTransactionOnDraw| so that the transaction (that applies task crop) is
        // synced with the buffer transaction (that draws the View). Both will be shown on screen
        // at the same, whereas applying them independently causes flickering. See b/270202228.
        relayout(taskInfo, t, t, true /* applyStartTransactionOnDraw */,
                shouldSetTaskVisibilityPositionAndCrop, hasGlobalFocus, displayExclusionRegion,
                /* inSyncWithTransition= */ false);
        if (mResult.mRootView == null) {
            t.apply();
        }
    }

    @VisibleForTesting
    static void updateRelayoutParams(
            RelayoutParams relayoutParams,
            @NonNull Context context,
            ActivityManager.RunningTaskInfo taskInfo,
            boolean applyStartTransactionOnDraw,
            boolean shouldSetTaskVisibilityPositionAndCrop,
            boolean isStatusBarVisible,
            boolean isKeyguardVisibleAndOccluded,
            InsetsState displayInsetsState,
            boolean hasGlobalFocus,
            @NonNull Region globalExclusionRegion,
            boolean shouldSetBackground,
            boolean inSyncWithTransition) {
        final boolean isFreeform = taskInfo.isFreeform();
        final boolean useDotHandle = isFreeform
                && context.getResources().getBoolean(R.bool.config_freeformUseDotHandle);

        relayoutParams.reset();
        relayoutParams.mRunningTaskInfo = taskInfo;
        if (useDotHandle) {
            relayoutParams.mLayoutResId = R.layout.freeform_handle_decor;
            relayoutParams.mCaptionHeightCalculator = (ctx, display) ->
                    loadDimensionPixelSize(ctx.getResources(), R.dimen.freeform_handle_height);
            relayoutParams.mCaptionWidthId = R.dimen.freeform_handle_width;
            relayoutParams.mIsInsetSource = false;
            relayoutParams.mIsCaptionVisible = true;
            relayoutParams.mOccludingElementsCalculator = () -> List.of();
        } else {
            relayoutParams.mLayoutResId = R.layout.caption_window_decor;
            relayoutParams.mCaptionHeightCalculator = getCaptionHeightCalculator();
            relayoutParams.mIsCaptionVisible = isFreeform
                    || (isStatusBarVisible && !isKeyguardVisibleAndOccluded);
            if (TaskInfoKt.isTransparentCaptionBarAppearance(taskInfo)) {
                // If the app is requesting to customize the caption bar, allow input to fall
                // through to the windows below so that the app can respond to input events on
                // their custom content.
                relayoutParams.mInputFeatures |= WindowManager.LayoutParams.INPUT_FEATURE_SPY;
            }
            relayoutParams.mOccludingElementsCalculator = () -> List.of(
                    // First, the left-aligned section (back button).
                    new OccludingElement(context.getResources()
                            .getDimensionPixelSize(R.dimen.caption_left_buttons_width),
                            OccludingElement.Alignment.START),
                    // Then, the right-aligned section (minimize, maximize and close buttons).
                    new OccludingElement(context.getResources()
                            .getDimensionPixelSize(R.dimen.caption_right_buttons_width),
                            OccludingElement.Alignment.END)
            );
        }
        relayoutParams.mShadowRadiusId = hasGlobalFocus
                ? R.dimen.freeform_decor_shadow_focused_thickness
                : R.dimen.freeform_decor_shadow_unfocused_thickness;
        if (isFreeform) {
            relayoutParams.mCornerRadiusId = R.dimen.freeform_decor_corner_radius;
        }
        relayoutParams.mApplyStartTransactionOnDraw = applyStartTransactionOnDraw;
        relayoutParams.mSetTaskVisibilityPositionAndCrop = shouldSetTaskVisibilityPositionAndCrop;
        relayoutParams.mDisplayExclusionRegion.set(globalExclusionRegion);
        relayoutParams.mInSyncWithTransition = inSyncWithTransition;
        relayoutParams.mHasGlobalFocus = hasGlobalFocus;

        relayoutParams.mCaptionTopPadding = getTopPadding(relayoutParams,
                taskInfo.getConfiguration().windowConfiguration.getBounds(), displayInsetsState);
        // Set opaque background for all freeform tasks to prevent freeform tasks below
        // from being visible if freeform task window above is translucent.
        // Otherwise if fluid resize is enabled, add a background to freeform tasks.
        relayoutParams.mShouldSetBackground = shouldSetBackground;
    }

    @SuppressLint("MissingPermission")
    void relayout(RunningTaskInfo taskInfo,
            SurfaceControl.Transaction startT, SurfaceControl.Transaction finishT,
            boolean applyStartTransactionOnDraw, boolean shouldSetTaskVisibilityPositionAndCrop,
            boolean hasGlobalFocus,
            @NonNull Region globalExclusionRegion, boolean inSyncWithTransition) {

        final boolean wasFocused = mHasGlobalFocus;
        final boolean isFreeform = taskInfo.isFreeform();
        final boolean useDotHandle = isFreeform && isDotHandleEnabled();
        final WindowDecorLinearLayout oldRootView = mResult.mRootView;
        final SurfaceControl oldDecorationSurface = mDecorationContainerSurface;
        final WindowContainerTransaction wct = new WindowContainerTransaction();

        // Do not paint mTaskSurface solid black via mShouldSetBackground here: CaptionWindowDecoration
        // runs with DefaultTransitionHandler where TRANSIT_OPEN does not crop the task container on
        // the start transaction, causing an uncropped black color layer to flash fullscreen behind
        // the floating window.
        updateRelayoutParams(mRelayoutParams, mContext, taskInfo, applyStartTransactionOnDraw,
                shouldSetTaskVisibilityPositionAndCrop, mIsStatusBarVisible,
                mIsKeyguardVisibleAndOccluded,
                mDisplayController.getInsetsState(taskInfo.displayId), hasGlobalFocus,
                globalExclusionRegion, false /* shouldSetBackground */,
                inSyncWithTransition);

        relayout(mRelayoutParams, startT, finishT, wct, oldRootView, getLeash(), mResult);
        // After this line, mTaskInfo is up-to-date and should be used instead of taskInfo

        mBgExecutor.execute(() -> mTaskOrganizer.applyTransaction(wct));

        if (mResult.mRootView == null) {
            // This means something blocks the window decor from showing, e.g. the task is hidden.
            // Nothing is set up in this case including the decoration surface.
            cleanupHandlePillBlur();
            closeHandleMenu();
            return;
        }
        if ((wasFocused && !mHasGlobalFocus) || !isFreeform
                || (mHandleMenu != null && mHandleMenuTaskWidth != mResult.mWidth)) {
            closeHandleMenu();
        }
        if (oldRootView != mResult.mRootView) {
            cleanupHandlePillBlur();
            setupRootView();
            if (!useDotHandle && Color.alpha(mLastCaptionColor) == 0xFF) {
                setCaptionColor(mLastCaptionColor);
            }
        }
        if (useDotHandle) {
            final View pill = mResult.mRootView.findViewById(R.id.freeform_handle_pill);
            if (pill != null) {
                pill.setAlpha(mHasGlobalFocus ? 1.0f : 0.72f);
            }
        }

        bindData(mResult.mRootView, taskInfo);

        final boolean isDragResizeable = isFreeform
                && (taskInfo.isResizeable || shouldPreserveAspectRatioOnResize());
        if (!isDragResizeable) {
            // Non-freeform tasks are not drag resizeable and thus the drag resize listener can be
            // closed.
            closeDragResizeListener();
            return;
        }

        if (oldDecorationSurface != mDecorationContainerSurface || mDragResizeListener == null) {
            closeDragResizeListener();
            mDragResizeListener = new DragResizeInputListener(
                    mContext,
                    WindowManagerGlobal.getWindowSession(),
                    mMainExecutor,
                    mBgExecutor,
                    mTaskInfo,
                    mHandler,
                    mChoreographer,
                    mDisplay.getDisplayId(),
                    mDecorationContainerSurface,
                    mDragPositioningCallback,
                    mSurfaceControlBuilderSupplier,
                    mSurfaceControlTransactionSupplier,
                    mDisplayController,
                    event -> {
                        final boolean isDown = event.getAction() == ACTION_DOWN;
                        final boolean isUpOrCancel =
                                event.getAction() == ACTION_UP
                                        || event.getAction() == ACTION_CANCEL;
                        final float x = event.getX();
                        final float y = event.getY();
                        final View rootView = mResult.mRootView;
                        if (rootView == null) {
                            return;
                        }
                        final float captionLeft = mResult.mCaptionX;
                        final float captionTop = mResult.mCaptionY;
                        event.offsetLocation(-captionLeft, -captionTop);
                        if (isDown) {
                            mInjectingGestureOfInterest = x >= captionLeft
                                    && y >= captionTop
                                    && x < captionLeft + rootView.getWidth()
                                    && y < captionTop + rootView.getHeight();
                        }
                        if (mInjectingGestureOfInterest) {
                            rootView.dispatchTouchEvent(event);
                        }
                        if (isUpOrCancel) {
                            mInjectingGestureOfInterest = false;
                        }
                        event.offsetLocation(captionLeft, captionTop);
                    });
        }
        final DragResizeInputListener newListener = mDragResizeListener;
        final int touchSlop = ViewConfiguration.get(mResult.mRootView.getContext())
                .getScaledTouchSlop();
        final Resources res = mResult.mRootView.getResources();
        final int cornerRadius = mResult.mCornerRadius > 0 ? mResult.mCornerRadius : 0;
        final DragResizeWindowGeometry newGeometry = new DragResizeWindowGeometry(
                cornerRadius,
                new Size(mResult.mWidth, mResult.mHeight),
                getResizeEdgeHandleSize(res),
                getResizeHandleEdgeInset(res), getFineResizeCornerSize(res),
                getLargeResizeCornerSize(res),
                useDotHandle ? DragResizeWindowGeometry.DisabledEdge.TOP
                        : DragResizeWindowGeometry.DisabledEdge.NONE);
        newListener.addInitializedCallback(() -> {
            if (mDragResizeListener != null) {
                mDragResizeListener.setGeometry(newGeometry, touchSlop);
            }
        });
    }

    /**
     * Sets up listeners when a new root view is created.
     */
    private void setupRootView() {
        final View caption = mResult.mRootView.findViewById(R.id.caption);
        caption.setOnTouchListener(mOnCaptionTouchListener);
        final View close = caption.findViewById(R.id.close_window);
        if (close != null) {
            close.setOnClickListener(mOnCaptionButtonClickListener);
        }
        final View back = caption.findViewById(R.id.back_button);
        if (back != null) {
            back.setOnClickListener(mOnCaptionButtonClickListener);
        }
        final View minimize = caption.findViewById(R.id.minimize_window);
        if (minimize != null) {
            minimize.setOnClickListener(mOnCaptionButtonClickListener);
        }
        final View maximize = caption.findViewById(R.id.maximize_window);
        if (maximize != null) {
            maximize.setOnClickListener(mOnCaptionButtonClickListener);
        }
        if (isDotHandleEnabled()) {
            final View pill = caption.findViewById(R.id.freeform_handle_pill);
            if (pill != null) {
                styleHandlePill(pill);
            }
        }
    }

    private void styleHandlePill(@NonNull View pill) {
        if (mDecorWindowContext == null) {
            return;
        }
        final Resources res = mDecorWindowContext.getResources();
        final float cornerRadiusPx = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_pill_corner_radius);
        pill.setOutlineProvider(createCapsuleOutlineProvider(cornerRadiusPx));
        pill.setOutlineAmbientShadowColor(
                mDecorWindowContext.getColor(R.color.freeform_handle_pill_shadow_ambient));
        pill.setOutlineSpotShadowColor(
                mDecorWindowContext.getColor(R.color.freeform_handle_pill_shadow_spot));
        attachHandlePillBlur(pill);
    }

    private void attachHandlePillBlur(@NonNull View pillView) {
        pillView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
                setupHandlePillBlur(v);
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                if (mPillBlurView == v) {
                    cleanupHandlePillBlur();
                }
            }
        });
        if (pillView.isAttachedToWindow()) {
            setupHandlePillBlur(pillView);
        } else {
            applyHandlePillGlassBackground(pillView);
        }
    }

    private void setupHandlePillBlur(@NonNull View pillView) {
        if (mResult.mRootView == null
                || mResult.mRootView.findViewById(R.id.freeform_handle_pill) != pillView
                || mDecorWindowContext == null) {
            return;
        }
        cleanupHandlePillBlur();
        WindowManager wm = mDecorWindowContext.getSystemService(WindowManager.class);
        if (wm == null) {
            wm = mContext.getSystemService(WindowManager.class);
        }
        mPillCrossWindowBlurEnabled = wm != null && wm.isCrossWindowBlurEnabled();
        final Resources res = mDecorWindowContext.getResources();
        final float cornerRadiusPx = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_pill_corner_radius);
        final int blurRadiusPx = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_pill_blur_radius);
        mPillBlurView = pillView;
        final ViewRootImpl viewRoot = pillView.getViewRootImpl();
        if (viewRoot != null) {
            try {
                final BackgroundBlurDrawable blur = viewRoot.createBackgroundBlurDrawable();
                if (blur != null) {
                    blur.setCornerRadius(cornerRadiusPx);
                    blur.setBlurRadius(mPillCrossWindowBlurEnabled ? blurRadiusPx : 0);
                    mPillBlurDrawable = blur;
                }
            } catch (Throwable ignored) {
                mPillBlurDrawable = null;
            }
        }
        if (wm != null) {
            final Consumer<Boolean> listener = enabled -> {
                mPillCrossWindowBlurEnabled = Boolean.TRUE.equals(enabled);
                if (mResult.mRootView != null
                        && mResult.mRootView.findViewById(R.id.freeform_handle_pill) == pillView) {
                    applyHandlePillGlassBackground(pillView);
                }
            };
            try {
                wm.addCrossWindowBlurEnabledListener(mMainExecutor, listener);
                mPillBlurWindowManager = wm;
                mPillBlurEnabledListener = listener;
            } catch (Throwable ignored) {
                mPillBlurWindowManager = null;
                mPillBlurEnabledListener = null;
            }
        }
        applyHandlePillGlassBackground(pillView);
    }

    private void applyHandlePillGlassBackground(@NonNull View pillView) {
        if (mDecorWindowContext == null) {
            return;
        }
        final Resources res = mDecorWindowContext.getResources();
        final float cornerRadiusPx = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_pill_corner_radius);
        final int blurRadiusPx = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_pill_blur_radius);
        final boolean useLiveBlur = mPillCrossWindowBlurEnabled && mPillBlurDrawable != null;
        final boolean isNight = isNightMode(mDecorWindowContext);
        final int fillColor = resolveTranslucentGlassColor(
                mDecorWindowContext, R.color.freeform_handle_pill_surface, useLiveBlur,
                /* isPill= */ true);
        final float rimWidthPx = 1.0f * res.getDisplayMetrics().density;
        final GlassSurfaceDrawable glassOverlay = createGlassSurfaceDrawable(
                mDecorWindowContext, fillColor, cornerRadiusPx, rimWidthPx, isNight);
        if (useLiveBlur) {
            mPillBlurDrawable.setBlurRadius(blurRadiusPx);
            pillView.setBackground(
                    new LayerDrawable(new Drawable[] { mPillBlurDrawable, glassOverlay }));
        } else {
            if (mPillBlurDrawable != null) {
                mPillBlurDrawable.setBlurRadius(0);
            }
            pillView.setBackground(glassOverlay);
        }
    }

    private void cleanupHandlePillBlur() {
        mPillBlurView = null;
        if (mPillBlurWindowManager != null && mPillBlurEnabledListener != null) {
            try {
                mPillBlurWindowManager.removeCrossWindowBlurEnabledListener(
                        mPillBlurEnabledListener);
            } catch (Throwable ignored) {
                // Ignore if already unregistered or unavailable in tests.
            }
        }
        mPillBlurWindowManager = null;
        mPillBlurEnabledListener = null;
        if (mPillBlurDrawable != null) {
            mPillBlurDrawable.setBlurRadius(0);
            mPillBlurDrawable = null;
        }
    }

    private void bindData(View rootView, RunningTaskInfo taskInfo) {
        if (isDotHandleEnabled() && taskInfo.isFreeform()) {
            return;
        }
        // Set up the tint first so that the drawable can be stylized when loaded.
        setupCaptionColor(taskInfo);

        final View maximize = rootView.findViewById(R.id.maximize_window);
        if (maximize != null) {
            final boolean isFullscreen =
                    taskInfo.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_FULLSCREEN;
            maximize.setBackgroundResource(isFullscreen ? R.drawable.decor_restore_button_dark
                    : R.drawable.decor_maximize_button_dark);
        }
    }

    private void setupCaptionColor(RunningTaskInfo taskInfo) {
        if (isDotHandleEnabled()) {
            return;
        }
        if (TaskInfoKt.isTransparentCaptionBarAppearance(taskInfo)) {
            setCaptionColor(Color.TRANSPARENT);
        } else {
            setCaptionColor(resolveOpaqueCaptionColor(taskInfo));
        }
    }

    private int resolveOpaqueCaptionColor(RunningTaskInfo taskInfo) {
        if (taskInfo.taskDescription != null) {
            final int statusBarColor = taskInfo.taskDescription.getStatusBarColor();
            if (Color.alpha(statusBarColor) == 0xFF) {
                return statusBarColor;
            }
            final int backgroundColor = taskInfo.taskDescription.getBackgroundColor();
            if (Color.alpha(backgroundColor) == 0xFF) {
                return backgroundColor;
            }
            final int primaryColor = taskInfo.taskDescription.getPrimaryColor();
            if (Color.alpha(primaryColor) == 0xFF) {
                return primaryColor;
            }
        }
        final boolean isNightMode = (taskInfo.configuration.uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        return isNightMode ? 0xFF1F1F1F : 0xFFF2F2F7;
    }

    private void setCaptionColor(int captionColor) {
        if (isDotHandleEnabled()) {
            return;
        }
        final int opaqueColor = captionColor == Color.TRANSPARENT
                ? Color.TRANSPARENT : (captionColor | 0xFF000000);
        mLastCaptionColor = opaqueColor;
        if (mResult.mRootView == null) {
            return;
        }

        final View caption = mResult.mRootView.findViewById(R.id.caption);
        if (!(caption.getBackground() instanceof GradientDrawable)) {
            return;
        }
        final GradientDrawable captionDrawable = (GradientDrawable) caption.getBackground();
        captionDrawable.setColor(opaqueColor);

        final int buttonTintColorRes =
                Color.valueOf(opaqueColor).luminance() < 0.5
                        ? R.color.decor_button_light_color
                        : R.color.decor_button_dark_color;
        final ColorStateList buttonTintColor =
                caption.getResources().getColorStateList(buttonTintColorRes, null /* theme */);

        final View back = caption.findViewById(R.id.back_button);
        if (back != null) {
            back.setBackgroundTintList(buttonTintColor);
        }

        final View minimize = caption.findViewById(R.id.minimize_window);
        if (minimize != null) {
            minimize.setBackgroundTintList(buttonTintColor);
        }

        final View maximize = caption.findViewById(R.id.maximize_window);
        if (maximize != null) {
            maximize.setBackgroundTintList(buttonTintColor);
        }

        final View close = caption.findViewById(R.id.close_window);
        if (close != null) {
            close.setBackgroundTintList(buttonTintColor);
        }
    }

    boolean isHandleMenuOpen() {
        return mHandleMenu != null;
    }

    void toggleHandleMenu() {
        if (mHandleMenu != null) {
            closeHandleMenu(/* animate= */ true);
        } else {
            openHandleMenu();
        }
    }

    void openHandleMenu() {
        if (!isDotHandleEnabled() || mResult.mRootView == null
                || mDecorationContainerSurface == null || mDecorWindowContext == null) {
            return;
        }
        closeHandleMenuImmediate();
        final Resources res = mDecorWindowContext.getResources();
        final boolean showProportionalBtn = isProportionalScalingFeatureSupported();
        final int menuWidthDimenId = showProportionalBtn
                ? R.dimen.freeform_handle_menu_width
                : R.dimen.freeform_handle_menu_width_compact;
        final int maxPillWidth = Math.max(1, mResult.mWidth - 16);
        final int pillWidth = Math.min(
                loadDimensionPixelSize(res, menuWidthDimenId), maxPillWidth);
        final int pillHeight = loadDimensionPixelSize(res, R.dimen.freeform_handle_menu_height);
        final int pillX = Math.max(0, (mResult.mWidth - pillWidth) / 2);
        final int pillY = loadDimensionPixelSize(res, R.dimen.freeform_handle_menu_top_margin);

        // Pad the SurfaceControlViewHost container so the floating pill's elevation shadow
        // never clips against window bounds while remaining inside mDecorationContainerSurface.
        final int desiredPadH = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_menu_shadow_pad_h);
        final int desiredPadTop = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_menu_shadow_pad_top);
        final int desiredPadBottom = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_menu_shadow_pad_bottom);
        final int maxAvailPadH = Math.max(
                0, Math.min(pillX, mResult.mWidth - (pillX + pillWidth)));
        final int padH = Math.min(desiredPadH, maxAvailPadH);
        final int padTop = Math.min(desiredPadTop, pillY);
        final int padBottom = Math.min(
                desiredPadBottom, Math.max(0, mResult.mHeight - (pillY + pillHeight)));
        final int hostX = pillX - padH;
        final int hostY = pillY - padTop;
        final int hostWidth = pillWidth + padH * 2;
        final int hostHeight = pillHeight + padTop + padBottom;

        final SurfaceSyncGroup ssg = new SurfaceSyncGroup("FreeformHandleMenu");
        final SurfaceControl.Transaction t = mSurfaceControlTransactionSupplier.get();
        mHandleMenu = addWindow(R.layout.freeform_handle_menu, "HandleMenu", t, ssg,
                hostX, hostY, hostWidth, hostHeight);
        mHandleMenuTaskWidth = mResult.mWidth;
        mHandleMenuBoundsInTask.set(pillX, pillY, pillX + pillWidth, pillY + pillHeight);
        ssg.addTransaction(t);
        ssg.markSyncReady();

        final InputManager inputManager = mContext.getSystemService(InputManager.class);
        if (inputManager != null) {
            mMenuInputMonitor = inputManager.monitorGestureInput(
                    "freeform-handle-menu-" + mTaskInfo.taskId, mDisplay.getDisplayId());
            if (mMenuInputMonitor != null) {
                mMenuInputEventReceiver = new InputEventReceiver(
                        mMenuInputMonitor.getInputChannel(), mHandler.getLooper()) {
                    @Override
                    public void onInputEvent(InputEvent event) {
                        boolean handled = false;
                        boolean shouldClose = false;
                        if (event instanceof MotionEvent) {
                            handled = true;
                            final MotionEvent ev = (MotionEvent) event;
                            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                                shouldClose = isTouchOutsideHandleAndMenu(ev);
                            }
                        }
                        finishInputEvent(event, handled);
                        if (shouldClose) {
                            closeHandleMenu(/* animate= */ true);
                        }
                    }
                };
            }
        }

        final View rootView = mHandleMenu.getView();
        if (rootView == null) {
            return;
        }
        rootView.setPadding(padH, padTop, padH, padBottom);
        final View pillView = getHandleMenuPillView(mHandleMenu);
        if (pillView == null) {
            return;
        }
        final float cornerRadiusPx = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_menu_corner_radius);
        pillView.setOutlineProvider(createCapsuleOutlineProvider(cornerRadiusPx));
        pillView.setOutlineAmbientShadowColor(
                mDecorWindowContext.getColor(R.color.freeform_handle_menu_shadow_ambient));
        pillView.setOutlineSpotShadowColor(
                mDecorWindowContext.getColor(R.color.freeform_handle_menu_shadow_spot));
        attachHandleMenuBlur(pillView);

        final View.OnClickListener immediateActionClick = v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            closeHandleMenuImmediate();
            if (mOnCaptionButtonClickListener != null) {
                mOnCaptionButtonClickListener.onClick(v);
            }
        };
        final View back = pillView.findViewById(R.id.back_button);
        if (back != null) {
            back.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                closeHandleMenu(/* animate= */ true);
                if (mOnCaptionButtonClickListener != null) {
                    mOnCaptionButtonClickListener.onClick(v);
                }
            });
        }
        final ImageButton proportionalBtn =
                pillView.findViewById(R.id.toggle_proportional_scaling);
        if (proportionalBtn != null) {
            if (!showProportionalBtn) {
                proportionalBtn.setVisibility(View.GONE);
            } else {
                proportionalBtn.setVisibility(View.VISIBLE);
                updateProportionalButtonState(proportionalBtn, isProportionalScalingActive());
                proportionalBtn.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    final boolean enabled = toggleProportionalScalingForTask();
                    updateProportionalButtonState(proportionalBtn, enabled);
                    closeHandleMenu(/* animate= */ true);
                });
            }
        }
        final View minimize = pillView.findViewById(R.id.minimize_window);
        if (minimize != null) minimize.setOnClickListener(immediateActionClick);
        final View maximize = pillView.findViewById(R.id.maximize_window);
        if (maximize != null) maximize.setOnClickListener(immediateActionClick);
        final View close = pillView.findViewById(R.id.close_window);
        if (close != null) close.setOnClickListener(immediateActionClick);

        final float slideOffsetPx = 4f * res.getDisplayMetrics().density;
        pillView.animate().cancel();
        pillView.setAlpha(0f);
        pillView.setScaleX(0.86f);
        pillView.setScaleY(0.82f);
        pillView.setTranslationY(-slideOffsetPx);
        pillView.setPivotX(pillWidth / 2f);
        pillView.setPivotY(0f);
        pillView.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .translationY(0f)
                .setDuration(HANDLE_MENU_OPEN_ANIM_MS)
                .setInterpolator(HANDLE_MENU_OPEN_INTERPOLATOR)
                .start();
    }

    @Nullable
    private View getHandleMenuPillView(@Nullable AdditionalViewHostViewContainer container) {
        if (container == null) {
            return null;
        }
        final View rootView = container.getView();
        if (rootView == null) {
            return null;
        }
        final View pill = rootView.findViewById(R.id.freeform_handle_menu);
        return pill != null ? pill : rootView;
    }

    private static ViewOutlineProvider createCapsuleOutlineProvider(float cornerRadiusPx) {
        return new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                final float maxRadius = Math.min(view.getWidth(), view.getHeight()) * 0.5f;
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                        Math.min(cornerRadiusPx, maxRadius));
                outline.setAlpha(1.0f);
            }
        };
    }

    private static GlassSurfaceDrawable createGlassSurfaceDrawable(
            @NonNull Context context,
            int fillColor,
            float cornerRadiusPx,
            float rimWidthPx,
            boolean isNight) {
        final int sheenTop = context.getColor(R.color.freeform_handle_sheen_top);
        final int sheenMid = context.getColor(R.color.freeform_handle_sheen_mid);
        final int sheenBottom = context.getColor(R.color.freeform_handle_sheen_bottom);
        final int rimTop = context.getColor(R.color.freeform_handle_rim_top);
        final int rimBottom = context.getColor(R.color.freeform_handle_rim_bottom);
        return new GlassSurfaceDrawable(
                fillColor, cornerRadiusPx, rimWidthPx, isNight,
                sheenTop, sheenMid, sheenBottom, rimTop, rimBottom);
    }

    private static boolean isNightMode(@NonNull Context context) {
        return (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private void attachHandleMenuBlur(@NonNull View pillView) {
        pillView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
                setupHandleMenuBlur(v);
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                if (mMenuBlurView == v) {
                    cleanupHandleMenuBlur();
                }
            }
        });
        if (pillView.isAttachedToWindow()) {
            setupHandleMenuBlur(pillView);
        } else {
            applyHandleMenuGlassBackground(pillView);
        }
    }

    private void setupHandleMenuBlur(@NonNull View pillView) {
        if (mHandleMenu == null || getHandleMenuPillView(mHandleMenu) != pillView
                || mDecorWindowContext == null) {
            return;
        }
        cleanupHandleMenuBlur();
        WindowManager wm = mDecorWindowContext.getSystemService(WindowManager.class);
        if (wm == null) {
            wm = mContext.getSystemService(WindowManager.class);
        }
        mCrossWindowBlurEnabled = wm != null && wm.isCrossWindowBlurEnabled();
        final Resources res = mDecorWindowContext.getResources();
        final float cornerRadiusPx = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_menu_corner_radius);
        final int blurRadiusPx = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_menu_blur_radius);
        mMenuBlurView = pillView;
        final ViewRootImpl viewRoot = pillView.getViewRootImpl();
        if (viewRoot != null) {
            try {
                final BackgroundBlurDrawable blur = viewRoot.createBackgroundBlurDrawable();
                if (blur != null) {
                    blur.setCornerRadius(cornerRadiusPx);
                    blur.setBlurRadius(mCrossWindowBlurEnabled ? blurRadiusPx : 0);
                    mMenuBlurDrawable = blur;
                }
            } catch (Throwable ignored) {
                mMenuBlurDrawable = null;
            }
        }
        if (wm != null) {
            final Consumer<Boolean> listener = enabled -> {
                mCrossWindowBlurEnabled = Boolean.TRUE.equals(enabled);
                if (mHandleMenu != null && getHandleMenuPillView(mHandleMenu) == pillView) {
                    applyHandleMenuGlassBackground(pillView);
                }
            };
            try {
                wm.addCrossWindowBlurEnabledListener(mMainExecutor, listener);
                mMenuBlurWindowManager = wm;
                mMenuBlurEnabledListener = listener;
            } catch (Throwable ignored) {
                mMenuBlurWindowManager = null;
                mMenuBlurEnabledListener = null;
            }
        }
        applyHandleMenuGlassBackground(pillView);
    }

    private void applyHandleMenuGlassBackground(@NonNull View pillView) {
        if (mDecorWindowContext == null) {
            return;
        }
        final Resources res = mDecorWindowContext.getResources();
        final float cornerRadiusPx = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_menu_corner_radius);
        final int blurRadiusPx = loadDimensionPixelSize(
                res, R.dimen.freeform_handle_menu_blur_radius);
        final boolean useLiveBlur = mCrossWindowBlurEnabled && mMenuBlurDrawable != null;
        final boolean isNight = isNightMode(mDecorWindowContext);
        final int fillColor = resolveTranslucentGlassColor(
                mDecorWindowContext, R.color.freeform_handle_menu_surface, useLiveBlur,
                /* isPill= */ false);
        final float rimWidthPx = 1.25f * res.getDisplayMetrics().density;
        final GlassSurfaceDrawable glassOverlay = createGlassSurfaceDrawable(
                mDecorWindowContext, fillColor, cornerRadiusPx, rimWidthPx, isNight);
        if (useLiveBlur) {
            mMenuBlurDrawable.setBlurRadius(blurRadiusPx);
            pillView.setBackground(
                    new LayerDrawable(new Drawable[] { mMenuBlurDrawable, glassOverlay }));
        } else {
            if (mMenuBlurDrawable != null) {
                mMenuBlurDrawable.setBlurRadius(0);
            }
            pillView.setBackground(glassOverlay);
        }
    }

    private int resolveTranslucentGlassColor(
            @NonNull Context context, int surfaceColorRes, boolean blurEnabled, boolean isPill) {
        final boolean isNight = isNightMode(context);
        final int targetAlpha;
        if (blurEnabled) {
            // Light: ~25–27% see-through glass; Dark: ~21–23% smoky glass so blurred content
            // underneath remains recognizably visible through the frosted surface.
            targetAlpha = isNight ? (isPill ? 0x3A : 0x36) : (isPill ? 0x45 : 0x40);
        } else {
            // Clean high-contrast fallback when cross-window blur is disabled.
            targetAlpha = isNight ? (isPill ? 0xBA : 0xDB) : (isPill ? 0xC4 : 0xE0);
        }
        try {
            final Resources res = context.getResources();
            final Resources.Theme theme = context.getTheme();
            final int surfaceOpaque = ColorUtils.setAlphaComponent(
                    res.getColor(surfaceColorRes, theme), 0xFF);
            final int accentTint = res.getColor(com.android.internal.R.color.shade_panel_fg, theme);
            final int harmonized = ColorUtils.compositeColors(accentTint, surfaceOpaque);
            return ColorUtils.setAlphaComponent(harmonized, targetAlpha);
        } catch (Throwable ignored) {
            return ColorUtils.setAlphaComponent(
                    context.getColor(surfaceColorRes), targetAlpha);
        }
    }

    private void cleanupHandleMenuBlur() {
        mMenuBlurView = null;
        if (mMenuBlurWindowManager != null && mMenuBlurEnabledListener != null) {
            try {
                mMenuBlurWindowManager.removeCrossWindowBlurEnabledListener(
                        mMenuBlurEnabledListener);
            } catch (Throwable ignored) {
                // Ignore if already unregistered or unavailable in tests.
            }
        }
        mMenuBlurWindowManager = null;
        mMenuBlurEnabledListener = null;
        if (mMenuBlurDrawable != null) {
            mMenuBlurDrawable.setBlurRadius(0);
            mMenuBlurDrawable = null;
        }
    }

    private boolean isProportionalScalingFeatureSupported() {
        try {
            return mContext.getResources().getBoolean(
                    com.android.internal.R.bool.config_freeformProportionalScaling);
        } catch (Throwable ignored) {
            return mContext.getResources().getBoolean(
                    R.bool.config_freeformResizePreserveAspectRatio);
        }
    }

    @Nullable
    private String resolveTaskPackageName(@Nullable RunningTaskInfo taskInfo) {
        if (taskInfo == null) {
            return null;
        }
        if (taskInfo.realActivity != null) {
            return taskInfo.realActivity.getPackageName();
        }
        if (taskInfo.baseActivity != null) {
            return taskInfo.baseActivity.getPackageName();
        }
        if (taskInfo.topActivity != null) {
            return taskInfo.topActivity.getPackageName();
        }
        return null;
    }

    @NonNull
    private Set<String> readProportionalPackages(int userId) {
        final Set<String> packages = new HashSet<>();
        final ContentResolver resolver = mContext.getContentResolver();
        if (resolver == null) {
            return packages;
        }
        String raw = null;
        try {
            raw = Settings.Secure.getStringForUser(
                    resolver, SETTING_FREEFORM_PROPORTIONAL_PACKAGES, userId);
        } catch (Throwable ignored) {
            try {
                raw = Settings.Secure.getString(
                        resolver, SETTING_FREEFORM_PROPORTIONAL_PACKAGES);
            } catch (Throwable ignored2) {
                return packages;
            }
        }
        if (!TextUtils.isEmpty(raw)) {
            for (String token : raw.split(",")) {
                final String pkg = token.trim();
                if (!pkg.isEmpty()) {
                    packages.add(pkg);
                }
            }
        }
        return packages;
    }

    private boolean isProportionalScalingActive() {
        if (mTaskInfo == null) {
            return false;
        }
        final String pkg = resolveTaskPackageName(mTaskInfo);
        if (TextUtils.isEmpty(pkg)) {
            return false;
        }
        return readProportionalPackages(mTaskInfo.userId).contains(pkg);
    }

    private void updateProportionalButtonState(
            @NonNull ImageButton button, boolean isProportional) {
        if (mDecorWindowContext == null) {
            return;
        }
        button.setSelected(isProportional);
        if (isProportional) {
            button.setBackgroundResource(R.drawable.freeform_handle_active_btn_bg);
            button.setImageTintList(
                    mDecorWindowContext.getColorStateList(R.color.freeform_handle_active_icon_tint));
            button.setContentDescription(mDecorWindowContext.getString(
                    R.string.freeform_handle_proportional_scaling_on));
        } else {
            final TypedValue outValue = new TypedValue();
            if (mDecorWindowContext.getTheme().resolveAttribute(
                    android.R.attr.selectableItemBackgroundBorderless, outValue, true)
                    && outValue.resourceId != 0) {
                button.setBackgroundResource(outValue.resourceId);
            } else {
                button.setBackground(null);
            }
            button.setImageTintList(
                    mDecorWindowContext.getColorStateList(R.color.freeform_handle_icon_tint));
            button.setContentDescription(mDecorWindowContext.getString(
                    R.string.freeform_handle_proportional_scaling_off));
        }
    }

    private boolean toggleProportionalScalingForTask() {
        final RunningTaskInfo latestTaskInfo = mTaskInfo != null
                ? mTaskOrganizer.getRunningTaskInfo(mTaskInfo.taskId) : null;
        final RunningTaskInfo taskInfo = latestTaskInfo != null ? latestTaskInfo : mTaskInfo;
        final String pkg = resolveTaskPackageName(taskInfo);
        if (taskInfo == null || TextUtils.isEmpty(pkg)) {
            return false;
        }
        final int userId = taskInfo.userId;
        final Set<String> packages = readProportionalPackages(userId);
        final boolean enableProportional = !packages.contains(pkg);
        if (enableProportional) {
            packages.add(pkg);
        } else {
            packages.remove(pkg);
        }
        final List<String> sorted = new ArrayList<>(packages);
        Collections.sort(sorted);
        final String joined = TextUtils.join(",", sorted);
        final ContentResolver resolver = mContext.getContentResolver();
        if (resolver != null) {
            try {
                Settings.Secure.putStringForUser(
                        resolver, SETTING_FREEFORM_PROPORTIONAL_PACKAGES, joined, userId);
            } catch (Throwable ignored) {
                try {
                    Settings.Secure.putString(
                            resolver, SETTING_FREEFORM_PROPORTIONAL_PACKAGES, joined);
                } catch (Throwable ignored2) {
                    return !enableProportional;
                }
            }
        }
        refreshTaskBoundsForScalingToggle(taskInfo, enableProportional);
        return enableProportional;
    }

    private void refreshTaskBoundsForScalingToggle(
            @NonNull RunningTaskInfo taskInfo, boolean enableProportional) {
        final Rect currentBounds = new Rect(
                taskInfo.configuration.windowConfiguration.getBounds());
        if (currentBounds.isEmpty() || taskInfo.token == null) {
            return;
        }
        final Rect targetBounds = new Rect(currentBounds);
        if (enableProportional) {
            fitBoundsToDisplayAspectRatio(taskInfo, targetBounds);
        }
        final WindowContainerTransaction wct = new WindowContainerTransaction();
        wct.setBounds(taskInfo.token, targetBounds);
        if (!targetBounds.equals(currentBounds)) {
            mTransitions.startTransition(WindowManager.TRANSIT_CHANGE, wct, null);
        } else {
            mTaskOrganizer.applyTransaction(wct);
        }
    }

    private void fitBoundsToDisplayAspectRatio(
            @NonNull RunningTaskInfo taskInfo, @NonNull Rect bounds) {
        final DisplayLayout layout = mDisplayController.getDisplayLayout(taskInfo.displayId);
        if (layout == null || layout.width() <= 0 || layout.height() <= 0) {
            return;
        }
        final int displayShort = Math.min(layout.width(), layout.height());
        final int displayLong = Math.max(layout.width(), layout.height());
        final int orientation = taskInfo.configuration.orientation;
        final boolean isLandscape = orientation == Configuration.ORIENTATION_LANDSCAPE
                || (orientation == Configuration.ORIENTATION_UNDEFINED
                        && bounds.width() > bounds.height());
        final float targetAspect = isLandscape
                ? ((float) displayLong / displayShort)
                : ((float) displayShort / displayLong);
        final float currentAspect = (float) bounds.width() / Math.max(1, bounds.height());
        if (Math.abs(currentAspect - targetAspect) / targetAspect <= 0.03f) {
            return;
        }
        final Rect stableBounds = new Rect();
        layout.getStableBounds(stableBounds);
        final InsetsState insetsState = mDisplayController.getInsetsState(taskInfo.displayId);
        if (insetsState != null) {
            for (int i = insetsState.sourceSize() - 1; i >= 0; i--) {
                final InsetsSource source = insetsState.sourceAt(i);
                if (source.getType() == WindowInsets.Type.statusBars() && source.isVisible()) {
                    final Rect frame = source.getFrame();
                    if (!frame.isEmpty() && frame.top == 0 && frame.bottom > stableBounds.top) {
                        stableBounds.top = frame.bottom;
                    }
                }
            }
        }
        final int maxW = Math.max(1, stableBounds.width());
        final int maxH = Math.max(1, stableBounds.height());
        int targetH = Math.min(bounds.height(), maxH);
        int targetW = Math.round(targetH * targetAspect);
        if (targetW > maxW) {
            targetW = maxW;
            targetH = Math.round(targetW / targetAspect);
        }
        final int minW = Math.max(1, (int) getProportionalMinWidth());
        final int minH = Math.max(1, (int) getProportionalMinHeight());
        if (targetW < minW) {
            targetW = minW;
            targetH = Math.round(targetW / targetAspect);
        }
        if (targetH < minH) {
            targetH = minH;
            targetW = Math.round(targetH * targetAspect);
        }
        targetW = Math.max(1, Math.min(targetW, maxW));
        targetH = Math.max(1, Math.min(targetH, maxH));
        final int centerX = bounds.centerX();
        final int centerY = bounds.centerY();
        int left = centerX - targetW / 2;
        int top = centerY - targetH / 2;
        left = Math.max(stableBounds.left, Math.min(left, stableBounds.right - targetW));
        top = Math.max(stableBounds.top, Math.min(top, stableBounds.bottom - targetH));
        bounds.set(left, top, left + targetW, top + targetH);
    }

    private boolean isTouchOutsideHandleAndMenu(MotionEvent ev) {
        if (mHandleMenu == null || mTaskInfo == null) {
            return false;
        }
        final Rect taskBounds = mTaskInfo.configuration.windowConfiguration.getBounds();
        final float localX = ev.getX() - taskBounds.left;
        final float localY = ev.getY() - taskBounds.top;
        if (localX >= mHandleMenuBoundsInTask.left && localX <= mHandleMenuBoundsInTask.right
                && localY >= mHandleMenuBoundsInTask.top
                && localY <= mHandleMenuBoundsInTask.bottom) {
            return false;
        }
        final int handleW = loadDimensionPixelSize(mContext.getResources(),
                R.dimen.freeform_handle_width);
        final int handleH = loadDimensionPixelSize(mContext.getResources(),
                R.dimen.freeform_handle_height);
        final int handleLeft = Math.max(0, (taskBounds.width() - handleW) / 2);
        if (localX >= handleLeft && localX <= handleLeft + handleW
                && localY >= 0 && localY <= handleH) {
            return false;
        }
        return true;
    }

    void closeHandleMenu() {
        closeHandleMenuImmediate();
    }

    void closeHandleMenu(boolean animate) {
        disposeMenuInputMonitor();
        mHandleMenuBoundsInTask.setEmpty();
        if (!animate) {
            closeHandleMenuImmediate();
            return;
        }
        if (mHandleMenu == null) {
            return;
        }
        releaseClosingHandleMenu();
        final AdditionalViewHostViewContainer closingMenu = mHandleMenu;
        mHandleMenu = null;
        mHandleMenuTaskWidth = -1;
        final View pillView = getHandleMenuPillView(closingMenu);
        if (pillView == null) {
            cleanupHandleMenuBlur();
            closingMenu.releaseView();
            return;
        }
        mClosingHandleMenu = closingMenu;
        final float slideOffsetPx = 4f * mContext.getResources().getDisplayMetrics().density;
        pillView.animate().cancel();
        pillView.animate()
                .alpha(0f)
                .scaleX(0.88f)
                .scaleY(0.84f)
                .translationY(-slideOffsetPx)
                .setDuration(HANDLE_MENU_CLOSE_ANIM_MS)
                .setInterpolator(HANDLE_MENU_CLOSE_INTERPOLATOR)
                .withEndAction(() -> {
                    if (mClosingHandleMenu == closingMenu) {
                        releaseClosingHandleMenu();
                    }
                })
                .start();
    }

    private void closeHandleMenuImmediate() {
        disposeMenuInputMonitor();
        mHandleMenuBoundsInTask.setEmpty();
        releaseClosingHandleMenu();
        if (mHandleMenu == null) {
            return;
        }
        final AdditionalViewHostViewContainer menu = mHandleMenu;
        mHandleMenu = null;
        mHandleMenuTaskWidth = -1;
        final View pillView = getHandleMenuPillView(menu);
        if (pillView != null) {
            pillView.animate().cancel();
        }
        cleanupHandleMenuBlur();
        menu.releaseView();
    }

    private void releaseClosingHandleMenu() {
        if (mClosingHandleMenu == null) {
            return;
        }
        final AdditionalViewHostViewContainer closing = mClosingHandleMenu;
        mClosingHandleMenu = null;
        final View pillView = getHandleMenuPillView(closing);
        if (pillView != null) {
            pillView.animate().cancel();
        }
        cleanupHandleMenuBlur();
        closing.releaseView();
    }

    private void disposeMenuInputMonitor() {
        if (mMenuInputEventReceiver != null) {
            mMenuInputEventReceiver.dispose();
            mMenuInputEventReceiver = null;
        }
        if (mMenuInputMonitor != null) {
            mMenuInputMonitor.dispose();
            mMenuInputMonitor = null;
        }
    }

    boolean isHandlingDragResize() {
        return mDragResizeListener != null && mDragResizeListener.isHandlingDragResize();
    }

    private void closeDragResizeListener() {
        if (mDragResizeListener == null) {
            return;
        }
        mDragResizeListener.close();
        mDragResizeListener = null;
    }

    private static int getTopPadding(RelayoutParams params, Rect taskBounds,
            InsetsState insetsState) {
        if (!params.mRunningTaskInfo.isFreeform()) {
            Insets systemDecor = insetsState.calculateInsets(taskBounds, taskBounds,
                    WindowInsets.Type.systemBars() & ~WindowInsets.Type.captionBar(),
                    false /* ignoreVisibility */);
            return systemDecor.top;
        } else {
            return 0;
        }
    }

    /**
     * Checks whether the touch event falls inside the customizable caption region.
     */
    boolean checkTouchEventInCustomizableRegion(MotionEvent ev) {
        return mResult.mCustomizableCaptionRegion.contains((int) ev.getRawX(), (int) ev.getRawY());
    }

    boolean shouldResizeListenerHandleEvent(@NonNull MotionEvent e, @NonNull Point offset) {
        return mDragResizeListener != null && mDragResizeListener.shouldHandleEvent(e, offset);
    }

    @Override
    public void close() {
        cleanupHandlePillBlur();
        closeHandleMenu();
        closeDragResizeListener();
        super.close();
    }

    @Override
    int getResizeCaptionHeight() {
        if (isDotHandleEnabled()) {
            return 0;
        }
        return isWindowCaptionVisible() ? mResult.mCaptionHeight : 0;
    }

    @Override
    int getCaptionHeight(@WindowingMode int windowingMode) {
        return getCaptionHeightCalculator().apply(mContext, mDisplay);
    }

    private static BiFunction<Context, Display, Integer> getCaptionHeightCalculator() {
        return (ctx, display) -> loadDimensionPixelSize(ctx.getResources(),
                R.dimen.freeform_decor_caption_height);
    }

    @Override
    int getCaptionViewId() {
        return R.id.caption;
    }

    /**
     * Liquid-glass optical surface drawable rendering a translucent Monet-tinted body, a vertical
     * top-to-bottom specular glass sheen, an inner upper crystal highlight, and a directional
     * luminous rim stroke around rounded capsule corners.
     */
    private static final class GlassSurfaceDrawable extends Drawable {
        private static final float[] SHEEN_STOPS = new float[] { 0f, 0.28f, 0.56f, 1f };
        private static final float[] RIM_STOPS = new float[] { 0f, 0.36f, 0.74f, 1f };
        private static final float[] INNER_HIGHLIGHT_STOPS = new float[] { 0f, 0.30f, 1f };

        private final float mCornerRadiusPx;
        private final float mRimWidthPx;
        private final boolean mIsNight;
        private final int mBaseFillAlpha;
        private final int mSheenTop;
        private final int mSheenMid;
        private final int mSheenBottom;
        private final int mRimTop;
        private final int mRimBottom;
        private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mSheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mInnerHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mBodyRect = new RectF();
        private final RectF mRimRect = new RectF();
        private final RectF mInnerRect = new RectF();

        GlassSurfaceDrawable(
                int fillColor,
                float cornerRadiusPx,
                float rimWidthPx,
                boolean isNight,
                int sheenTop,
                int sheenMid,
                int sheenBottom,
                int rimTop,
                int rimBottom) {
            mCornerRadiusPx = cornerRadiusPx;
            mRimWidthPx = Math.max(1f, rimWidthPx);
            mIsNight = isNight;
            mBaseFillAlpha = Color.alpha(fillColor);
            mSheenTop = sheenTop;
            mSheenMid = sheenMid;
            mSheenBottom = sheenBottom;
            mRimTop = rimTop;
            mRimBottom = rimBottom;

            mFillPaint.setStyle(Paint.Style.FILL);
            mFillPaint.setColor(fillColor);

            mSheenPaint.setStyle(Paint.Style.FILL);

            mRimPaint.setStyle(Paint.Style.STROKE);
            mRimPaint.setStrokeWidth(mRimWidthPx);

            mInnerHighlightPaint.setStyle(Paint.Style.STROKE);
            mInnerHighlightPaint.setStrokeWidth(Math.max(1f, mRimWidthPx * 0.65f));
        }

        @Override
        protected void onBoundsChange(@NonNull Rect bounds) {
            super.onBoundsChange(bounds);
            final float w = bounds.width();
            final float h = bounds.height();
            if (w <= 0f || h <= 0f) {
                return;
            }
            mBodyRect.set(bounds);
            final float halfRim = mRimWidthPx * 0.5f;
            mRimRect.set(
                    bounds.left + halfRim,
                    bounds.top + halfRim,
                    bounds.right - halfRim,
                    bounds.bottom - halfRim);
            final float innerInset = mRimWidthPx * 1.15f;
            mInnerRect.set(
                    bounds.left + innerInset,
                    bounds.top + innerInset,
                    bounds.right - innerInset,
                    bounds.bottom - innerInset);

            final int[] sheenColors = new int[] {
                    mSheenTop, mSheenMid, Color.TRANSPARENT, mSheenBottom
            };
            mSheenPaint.setShader(new LinearGradient(
                    0f, bounds.top, 0f, bounds.bottom,
                    sheenColors, SHEEN_STOPS, Shader.TileMode.CLAMP));

            final int[] rimColors = mIsNight
                    ? new int[] { mRimTop, 0x2EFFFFFF, 0x14FFFFFF, mRimBottom }
                    : new int[] { mRimTop, 0x66FFFFFF, 0x22000000, mRimBottom };
            mRimPaint.setShader(new LinearGradient(
                    0f, bounds.top, 0f, bounds.bottom,
                    rimColors, RIM_STOPS, Shader.TileMode.CLAMP));

            final int[] innerColors = mIsNight
                    ? new int[] { 0x24FFFFFF, Color.TRANSPARENT, Color.TRANSPARENT }
                    : new int[] { 0x52FFFFFF, Color.TRANSPARENT, Color.TRANSPARENT };
            mInnerHighlightPaint.setShader(new LinearGradient(
                    0f, bounds.top, 0f, bounds.bottom,
                    innerColors, INNER_HIGHLIGHT_STOPS, Shader.TileMode.CLAMP));
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            if (mBodyRect.isEmpty()) {
                return;
            }
            final float maxRadius = Math.min(mBodyRect.width(), mBodyRect.height()) * 0.5f;
            final float radius = Math.min(mCornerRadiusPx, maxRadius);
            canvas.drawRoundRect(mBodyRect, radius, radius, mFillPaint);
            canvas.drawRoundRect(mBodyRect, radius, radius, mSheenPaint);
            final float innerRadius = Math.max(0f, radius - mRimWidthPx);
            if (!mInnerRect.isEmpty() && mInnerRect.width() > 0f && mInnerRect.height() > 0f) {
                canvas.drawRoundRect(mInnerRect, innerRadius, innerRadius, mInnerHighlightPaint);
            }
            final float rimRadius = Math.max(0f, radius - mRimWidthPx * 0.5f);
            canvas.drawRoundRect(mRimRect, rimRadius, rimRadius, mRimPaint);
        }

        @Override
        public void getOutline(@NonNull Outline outline) {
            final Rect b = getBounds();
            if (b.isEmpty()) {
                return;
            }
            final float maxRadius = Math.min(b.width(), b.height()) * 0.5f;
            outline.setRoundRect(b, Math.min(mCornerRadiusPx, maxRadius));
            outline.setAlpha(1.0f);
        }

        @Override
        public void setAlpha(int alpha) {
            mFillPaint.setAlpha((mBaseFillAlpha * alpha) / 255);
            mSheenPaint.setAlpha(alpha);
            mRimPaint.setAlpha(alpha);
            mInnerHighlightPaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            mFillPaint.setColorFilter(colorFilter);
            mSheenPaint.setColorFilter(colorFilter);
            mRimPaint.setColorFilter(colorFilter);
            mInnerHighlightPaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
