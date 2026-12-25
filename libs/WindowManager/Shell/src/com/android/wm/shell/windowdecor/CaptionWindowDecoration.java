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
import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.ActivityManager.RunningTaskInfo;
import android.app.WindowConfiguration;
import android.app.WindowConfiguration.WindowingMode;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.Region;
import android.graphics.drawable.GradientDrawable;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.util.Size;
import android.view.Choreographer;
import android.view.Display;
import android.view.InputEvent;
import android.view.InputEventReceiver;
import android.view.InputMonitor;
import android.view.InsetsSource;
import android.view.InsetsState;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowManagerGlobal;
import android.window.SurfaceSyncGroup;
import android.window.WindowContainerTransaction;

import com.android.internal.annotations.VisibleForTesting;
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

import java.util.List;
import java.util.function.BiFunction;

/**
 * Defines visuals and behaviors of a window decoration of a caption bar and shadows. It works with
 * {@link CaptionWindowDecorViewModel}. The caption bar contains a back button, minimize button,
 * maximize button and close button.
 */
public class CaptionWindowDecoration extends WindowDecoration<WindowDecorLinearLayout> {
    private final Handler mHandler;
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

    private RelayoutParams mRelayoutParams = new RelayoutParams();
    private final RelayoutResult<WindowDecorLinearLayout> mResult =
            new RelayoutResult<>();
    private int mLastCaptionColor = Color.TRANSPARENT;
    private AdditionalViewHostViewContainer mHandleMenu;
    private int mHandleMenuTaskWidth = -1;
    private final Rect mHandleMenuBoundsInTask = new Rect();
    private InputMonitor mMenuInputMonitor;
    private InputEventReceiver mMenuInputEventReceiver;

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
            closeHandleMenu();
            return;
        }
        if ((wasFocused && !mHasGlobalFocus) || !isFreeform
                || (mHandleMenu != null && mHandleMenuTaskWidth != mResult.mWidth)) {
            closeHandleMenu();
        }
        if (oldRootView != mResult.mRootView) {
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
            closeHandleMenu();
        } else {
            openHandleMenu();
        }
    }

    void openHandleMenu() {
        if (!isDotHandleEnabled() || mResult.mRootView == null
                || mDecorationContainerSurface == null || mDecorWindowContext == null) {
            return;
        }
        closeHandleMenu();
        final Resources res = mDecorWindowContext.getResources();
        final int maxMenuWidth = Math.max(1, mResult.mWidth - 16);
        final int menuWidth = Math.min(
                loadDimensionPixelSize(res, R.dimen.freeform_handle_menu_width), maxMenuWidth);
        final int menuHeight = loadDimensionPixelSize(res, R.dimen.freeform_handle_menu_height);
        final int menuX = Math.max(0, (mResult.mWidth - menuWidth) / 2);
        final int menuY = loadDimensionPixelSize(res, R.dimen.freeform_handle_menu_top_margin);

        final SurfaceSyncGroup ssg = new SurfaceSyncGroup("FreeformHandleMenu");
        final SurfaceControl.Transaction t = mSurfaceControlTransactionSupplier.get();
        mHandleMenu = addWindow(R.layout.freeform_handle_menu, "HandleMenu", t, ssg,
                menuX, menuY, menuWidth, menuHeight);
        mHandleMenuTaskWidth = mResult.mWidth;
        mHandleMenuBoundsInTask.set(menuX, menuY, menuX + menuWidth, menuY + menuHeight);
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
                            closeHandleMenu();
                        }
                    }
                };
            }
        }

        final View menuView = mHandleMenu.getView();
        if (menuView == null) {
            return;
        }
        final View.OnClickListener actionClick = v -> {
            closeHandleMenu();
            if (mOnCaptionButtonClickListener != null) {
                mOnCaptionButtonClickListener.onClick(v);
            }
        };
        final View back = menuView.findViewById(R.id.back_button);
        if (back != null) back.setOnClickListener(actionClick);
        final View minimize = menuView.findViewById(R.id.minimize_window);
        if (minimize != null) minimize.setOnClickListener(actionClick);
        final View maximize = menuView.findViewById(R.id.maximize_window);
        if (maximize != null) maximize.setOnClickListener(actionClick);
        final View close = menuView.findViewById(R.id.close_window);
        if (close != null) close.setOnClickListener(actionClick);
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
        if (mMenuInputEventReceiver != null) {
            mMenuInputEventReceiver.dispose();
            mMenuInputEventReceiver = null;
        }
        if (mMenuInputMonitor != null) {
            mMenuInputMonitor.dispose();
            mMenuInputMonitor = null;
        }
        mHandleMenuBoundsInTask.setEmpty();
        if (mHandleMenu == null) {
            return;
        }
        mHandleMenu.releaseView();
        mHandleMenu = null;
        mHandleMenuTaskWidth = -1;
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
}
