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

import static android.app.WindowConfiguration.ACTIVITY_TYPE_STANDARD;
import static android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM;
import static android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;
import static android.app.WindowConfiguration.WINDOWING_MODE_PINNED;
import static android.content.pm.PackageManager.FEATURE_PC;
import static android.provider.Settings.Global.DEVELOPMENT_FORCE_DESKTOP_MODE_ON_EXTERNAL_DISPLAYS;
import static android.view.WindowManager.TRANSIT_CHANGE;

import static com.android.wm.shell.windowdecor.DragPositioningCallbackUtility.getInputMethodFromMotionEvent;

import android.annotation.NonNull;
import android.app.ActivityManager.RunningTaskInfo;
import android.app.ActivityTaskManager;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.Region;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.RemoteException;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.ArraySet;
import android.util.Log;
import android.util.SparseArray;
import android.view.Choreographer;
import android.view.Display;
import android.view.HapticFeedbackConstants;
import android.view.ISystemGestureExclusionListener;
import android.view.IWindowManager;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.SurfaceControlViewHost;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.WindowlessWindowManager;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.window.DisplayAreaInfo;
import android.window.WindowContainerToken;
import android.window.WindowContainerTransaction;

import androidx.annotation.Nullable;

import com.android.internal.jank.InteractionJankMonitor;
import com.android.wm.shell.R;
import com.android.wm.shell.RootTaskDisplayAreaOrganizer;
import com.android.wm.shell.ShellTaskOrganizer;
import com.android.wm.shell.common.DisplayController;
import com.android.wm.shell.common.DisplayLayout;
import com.android.wm.shell.common.ShellExecutor;
import com.android.wm.shell.common.SyncTransactionQueue;
import com.android.wm.shell.freeform.FreeformTaskTransitionStarter;
import com.android.wm.shell.shared.FocusTransitionListener;
import com.android.wm.shell.shared.annotations.ShellBackgroundThread;
import com.android.wm.shell.shared.annotations.ShellMainThread;
import com.android.wm.shell.shared.desktopmode.DesktopConfig;
import com.android.wm.shell.shared.desktopmode.DesktopState;
import com.android.wm.shell.splitscreen.SplitScreenController;
import com.android.wm.shell.sysui.ShellInit;
import com.android.wm.shell.transition.FocusTransitionObserver;
import com.android.wm.shell.transition.Transitions;
import com.android.wm.shell.windowdecor.common.viewhost.WindowDecorViewHost;
import com.android.wm.shell.windowdecor.common.viewhost.WindowDecorViewHostSupplier;
import com.android.wm.shell.windowdecor.extension.TaskInfoKt;

/**
 * View model for the window decoration with a caption and shadows. Works with
 * {@link CaptionWindowDecoration}.
 */
public class CaptionWindowDecorViewModel implements WindowDecorViewModel, FocusTransitionListener {
    private static final String TAG = "CaptionWindowDecorViewModel";

    private final ShellTaskOrganizer mTaskOrganizer;
    private final IWindowManager mWindowManager;
    private final Context mContext;
    private final Handler mMainHandler;
    private final @ShellBackgroundThread ShellExecutor mBgExecutor;
    private final ShellExecutor mMainExecutor;
    private final Choreographer mMainChoreographer;
    private final DisplayController mDisplayController;
    private final RootTaskDisplayAreaOrganizer mRootTaskDisplayAreaOrganizer;
    private final SyncTransactionQueue mSyncQueue;
    private final Transitions mTransitions;
    private final Region mExclusionRegion = Region.obtain();
    private final InputManager mInputManager;
    private final WindowDecorViewHostSupplier<WindowDecorViewHost> mWindowDecorViewHostSupplier;
    private final DesktopConfig mDesktopConfig;
    private final DesktopState mDesktopState;
    private TaskOperations mTaskOperations;
    private FocusTransitionObserver mFocusTransitionObserver;

    /**
     * Whether to pilfer the next motion event to send cancellations to the windows below.
     * Useful when the caption window is spy and the gesture should be handled by the system
     * instead of by the app for their custom header content.
     */
    private boolean mShouldPilferCaptionEvents;

    private final SparseArray<WindowDecorationWrapper> mWindowDecorByTaskId = new SparseArray<>();
    private final ArraySet<Integer> mPendingFullscreenResetTaskIds = new ArraySet<>();
    private final MaximizePreviewOverlay mMaximizePreview = new MaximizePreviewOverlay();

    private final ISystemGestureExclusionListener mGestureExclusionListener =
            new ISystemGestureExclusionListener.Stub() {
                @Override
                public void onSystemGestureExclusionChanged(int displayId,
                        Region systemGestureExclusion, Region systemGestureExclusionUnrestricted) {
                    if (mContext.getDisplayId() != displayId) {
                        return;
                    }
                    mMainExecutor.execute(() -> {
                        mExclusionRegion.set(systemGestureExclusion);
                        onExclusionRegionChanged(displayId, mExclusionRegion);
                    });
                }
            };

    private final WindowDecorationWrapper.Factory mWindowDecorationWrapperFactory =
            new WindowDecorationWrapper.Factory();
    private final InteractionJankMonitor mInteractionJankMonitor;

    public CaptionWindowDecorViewModel(
            Context context,
            Handler mainHandler,
            @ShellMainThread ShellExecutor shellExecutor,
            @ShellBackgroundThread ShellExecutor bgExecutor,
            Choreographer mainChoreographer,
            IWindowManager windowManager,
            ShellInit shellInit,
            ShellTaskOrganizer taskOrganizer,
            DisplayController displayController,
            RootTaskDisplayAreaOrganizer rootTaskDisplayAreaOrganizer,
            SyncTransactionQueue syncQueue,
            Transitions transitions,
            FocusTransitionObserver focusTransitionObserver,
            WindowDecorViewHostSupplier<WindowDecorViewHost> windowDecorViewHostSupplier,
            DesktopState desktopState,
            DesktopConfig desktopConfig,
            InteractionJankMonitor interactionJankMonitor) {
        mContext = context;
        mMainExecutor = shellExecutor;
        mMainHandler = mainHandler;
        mBgExecutor = bgExecutor;
        mWindowManager = windowManager;
        mMainChoreographer = mainChoreographer;
        mTaskOrganizer = taskOrganizer;
        mDisplayController = displayController;
        mRootTaskDisplayAreaOrganizer = rootTaskDisplayAreaOrganizer;
        mSyncQueue = syncQueue;
        mTransitions = transitions;
        mFocusTransitionObserver = focusTransitionObserver;
        mWindowDecorViewHostSupplier = windowDecorViewHostSupplier;
        mInputManager = mContext.getSystemService(InputManager.class);
        mDesktopState = desktopState;
        mDesktopConfig = desktopConfig;
        mInteractionJankMonitor = interactionJankMonitor;

        shellInit.addInitCallback(this::onInit, this);
    }

    private void onInit() {
        try {
            mWindowManager.registerSystemGestureExclusionListener(mGestureExclusionListener,
                    mContext.getDisplayId());
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to register window manager callbacks", e);
        }
        mFocusTransitionObserver.setLocalFocusTransitionListener(this, mMainExecutor);
    }

    @Override
    public void onFocusedTaskChanged(RunningTaskInfo taskInfo, boolean isFocusedOnDisplay,
            boolean isFocusedGlobally) {
        final WindowDecorationWrapper decor = mWindowDecorByTaskId.get(taskInfo.taskId);
        if (decor != null) {
            decor.relayout(decor.getTaskInfo(), isFocusedGlobally, decor.getExclusionRegion());
        }
    }

    @Override
    public void setFreeformTaskTransitionStarter(FreeformTaskTransitionStarter transitionStarter) {
        mTaskOperations = new TaskOperations(transitionStarter, mContext);
    }

    @Override
    public void setSplitScreenController(SplitScreenController splitScreenController) {}

    @Override
    public boolean onTaskOpening(
            RunningTaskInfo taskInfo,
            SurfaceControl taskSurface,
            SurfaceControl.Transaction startT,
            SurfaceControl.Transaction finishT) {
        if (!shouldShowWindowDecor(taskInfo)) return false;
        createWindowDecoration(taskInfo, taskSurface, startT, finishT);
        return true;
    }

    @Override
    public void onTaskInfoChanged(RunningTaskInfo taskInfo) {
        final WindowDecorationWrapper decoration = mWindowDecorByTaskId.get(taskInfo.taskId);

        if (decoration == null) return;

        if (!shouldShowWindowDecor(taskInfo)) {
            if (taskInfo.getWindowingMode() == WINDOWING_MODE_FULLSCREEN) {
                mPendingFullscreenResetTaskIds.add(taskInfo.taskId);
            }
            destroyWindowDecoration(taskInfo);
            return;
        }

        // Pass the current global focus status to avoid updates outside of a ShellTransition.
        decoration.relayout(
                taskInfo, decoration.getHasGlobalFocus(), decoration.getExclusionRegion());
    }

    @Override
    public void onTaskVanished(RunningTaskInfo taskInfo) {
        // A task vanishing doesn't necessarily mean the task was closed, it could also mean its
        // windowing mode changed. We're only interested in closing tasks so checking whether
        // its info still exists in the task organizer is one way to disambiguate.
        final boolean closed = mTaskOrganizer.getRunningTaskInfo(taskInfo.taskId) == null;
        if (closed) {
            mPendingFullscreenResetTaskIds.remove(taskInfo.taskId);
            // Destroying the window decoration is usually handled when a TRANSIT_CLOSE transition
            // changes happen, but there are certain cases in which closing tasks aren't included
            // in transitions, such as when a non-visible task is closed. See b/296921167.
            // Destroy the decoration here in case the lack of transition missed it.
            destroyWindowDecoration(taskInfo);
        }
    }

    @Override
    public void onTaskChanging(
            RunningTaskInfo taskInfo,
            SurfaceControl taskSurface,
            SurfaceControl.Transaction startT,
            SurfaceControl.Transaction finishT) {
        final WindowDecorationWrapper decoration = mWindowDecorByTaskId.get(taskInfo.taskId);

        if (!shouldShowWindowDecor(taskInfo)) {
            if (mMaximizePreview.isForTask(taskInfo.taskId)) {
                mMaximizePreview.hide(/* animate= */ false);
            }
            final boolean hadDecoration =
                    decoration != null || mPendingFullscreenResetTaskIds.remove(taskInfo.taskId);
            if (decoration != null) {
                destroyWindowDecoration(taskInfo);
            }
            if (hadDecoration && taskInfo.getWindowingMode() == WINDOWING_MODE_FULLSCREEN
                    && taskSurface != null && taskSurface.isValid()) {
                startT.setCornerRadius(taskSurface, 0f)
                        .setShadowRadius(taskSurface, 0f)
                        .setWindowCrop(taskSurface, null);
                finishT.setCornerRadius(taskSurface, 0f)
                        .setShadowRadius(taskSurface, 0f)
                        .setWindowCrop(taskSurface, null)
                        .setPosition(taskSurface, 0, 0);
            }
            return;
        }

        if (decoration == null) {
            createWindowDecoration(taskInfo, taskSurface, startT, finishT);
        } else {
            decoration.relayout(taskInfo, startT, finishT, false /* applyStartTransactionOnDraw */,
                    false /* setTaskCropAndPosition */,
                    mFocusTransitionObserver.hasGlobalFocus(taskInfo), mExclusionRegion,
                    /* inSyncWithTransition= */ true, taskSurface);
        }
    }

    @Override
    public void onTaskClosing(
            RunningTaskInfo taskInfo,
            SurfaceControl.Transaction startT,
            SurfaceControl.Transaction finishT) {
        final WindowDecorationWrapper decoration = mWindowDecorByTaskId.get(taskInfo.taskId);
        if (decoration == null) return;

        decoration.relayout(taskInfo, startT, finishT, false /* applyStartTransactionOnDraw */,
                false /* setTaskCropAndPosition */,
                mFocusTransitionObserver.hasGlobalFocus(taskInfo), mExclusionRegion,
                /* inSyncWithTransition= */ true, /* taskSurface */ null);
    }

    @Override
    public void destroyWindowDecoration(RunningTaskInfo taskInfo) {
        if (mMaximizePreview.isForTask(taskInfo.taskId)) {
            mMaximizePreview.hide(/* animate= */ false);
        }
        final WindowDecorationWrapper decoration =
                mWindowDecorByTaskId.removeReturnOld(taskInfo.taskId);
        if (decoration == null) return;

        decoration.close();
    }

    private void onExclusionRegionChanged(int displayId, @NonNull Region exclusionRegion) {
        final int decorCount = mWindowDecorByTaskId.size();
        for (int i = 0; i < decorCount; i++) {
            final WindowDecorationWrapper decoration = mWindowDecorByTaskId.valueAt(i);
            if (decoration.getTaskInfo().displayId != displayId) continue;
            decoration.onExclusionRegionChanged(exclusionRegion);
        }
    }

    private boolean shouldShowWindowDecor(RunningTaskInfo taskInfo) {
        if (mDisplayController.getDisplay(taskInfo.displayId) == null) {
            // If DisplayController doesn't have it tracked, it could be a private/managed display.
            return false;
        }
        if (taskInfo.getWindowingMode() == WINDOWING_MODE_FREEFORM) {
            return true;
        }
        if (taskInfo.getWindowingMode() == WINDOWING_MODE_PINNED) {
            return false;
        }
        if (taskInfo.getActivityType() != ACTIVITY_TYPE_STANDARD) {
            return false;
        }
        final DisplayAreaInfo rootDisplayAreaInfo =
                mRootTaskDisplayAreaOrganizer.getDisplayAreaInfo(taskInfo.displayId);
        if (rootDisplayAreaInfo != null) {
            return rootDisplayAreaInfo.configuration.windowConfiguration.getWindowingMode()
                    == WINDOWING_MODE_FREEFORM;
        }

        // It is possible that the rootDisplayAreaInfo is null when a task appears soon enough after
        // a new display shows up, because TDA may appear after task appears in WM shell. Instead of
        // fixing the synchronization issues, let's use other signals to "guess" the answer. It is
        // OK in this context because no other captions other than the legacy developer option
        // freeform and Kingyo/CF PC may use this class. WM shell should have full control over the
        // condition where captions should show up in all new cases such as desktop mode, for which
        // we should use different window decor view models. Ultimately Kingyo/CF PC may need to
        // spin up their own window decor view model when they start to care about multiple
        // displays.
        if (isPc()) {
            return true;
        }
        return taskInfo.displayId != Display.DEFAULT_DISPLAY
                && forcesDesktopModeOnExternalDisplays();
    }

    private void createWindowDecoration(
            RunningTaskInfo taskInfo,
            SurfaceControl taskSurface,
            SurfaceControl.Transaction startT,
            SurfaceControl.Transaction finishT) {
        final WindowDecorationWrapper oldDecoration = mWindowDecorByTaskId.get(taskInfo.taskId);
        if (oldDecoration != null) {
            // close the old decoration if it exists to avoid two window decorations being added
            oldDecoration.close();
        }
        final WindowDecorationWrapper windowDecoration = mWindowDecorationWrapperFactory
                .fromCaptionDecoration(new CaptionWindowDecoration(
                        mContext,
                        mContext.createContextAsUser(UserHandle.of(taskInfo.userId),
                                0 /* flags */),
                        mDisplayController,
                        mTaskOrganizer,
                        taskInfo,
                        taskSurface,
                        mMainHandler,
                        mTransitions,
                        mMainExecutor,
                        mBgExecutor,
                        mMainChoreographer,
                        mSyncQueue,
                        mWindowDecorViewHostSupplier,
                        mDesktopConfig)
                );
        mWindowDecorByTaskId.put(taskInfo.taskId, windowDecoration);

        final FluidResizeTaskPositioner taskPositioner =
                new FluidResizeTaskPositioner(mTaskOrganizer, mTransitions, windowDecoration,
                        mDisplayController, mDesktopState, mInteractionJankMonitor, mMainHandler);
        final CaptionTouchEventListener touchEventListener =
                new CaptionTouchEventListener(taskInfo, taskPositioner);
        windowDecoration.setCaptionListeners(touchEventListener, touchEventListener,
                /* onLongClickListener= */ null, /* onGenericMotionListener= */ null);
        windowDecoration.setDragPositioningCallback(taskPositioner);
        windowDecoration.setTaskDragResizer(taskPositioner);
        windowDecoration.relayout(taskInfo, startT, finishT,
                false /* applyStartTransactionOnDraw */, false /* setTaskCropAndPosition */,
                mFocusTransitionObserver.hasGlobalFocus(taskInfo), mExclusionRegion,
                /* inSyncWithTransition= */ true, taskSurface);
    }

    private void maximizeTask(@Nullable RunningTaskInfo taskInfo) {
        if (taskInfo == null || mTaskOperations == null) {
            return;
        }
        final DisplayAreaInfo rootDisplayAreaInfo =
                mRootTaskDisplayAreaOrganizer.getDisplayAreaInfo(taskInfo.displayId);
        if (rootDisplayAreaInfo == null) {
            return;
        }
        mTaskOperations.maximizeTask(taskInfo,
                rootDisplayAreaInfo.configuration.windowConfiguration.getWindowingMode());
    }

    private class CaptionTouchEventListener implements
            View.OnClickListener,
            WindowDecorLinearLayout.GestureInterceptor,
            DragDetector.MotionEventHandler {

        private static final long DOUBLE_TAP_TIMEOUT_MS = 280L;

        private final int mTaskId;
        private final WindowContainerToken mTaskToken;
        private final DragPositioningCallback mDragPositioningCallback;
        private final DragDetector mDragDetector;
        private final int mDisplayId;
        private final int mTouchSlop;
        private final int mTopMaximizeHotZonePx;
        private final int mTopMaximizeExitHysteresisPx;

        private int mDragPointerId = -1;
        private boolean mIsDragging;
        private boolean mInMaximizeHotZone;
        private long mLastTapUpTimeMs;
        private float mLastTapUpRawX;
        private float mLastTapUpRawY;
        private boolean mPendingDoubleTap;

        private final Runnable mPendingSingleTapRunnable;

        private CaptionTouchEventListener(
                RunningTaskInfo taskInfo,
                DragPositioningCallback dragPositioningCallback) {
            mTaskId = taskInfo.taskId;
            mTaskToken = taskInfo.token;
            mDragPositioningCallback = dragPositioningCallback;
            mTouchSlop = ViewConfiguration.get(mContext).getScaledTouchSlop();
            mTopMaximizeHotZonePx = mContext.getResources().getDimensionPixelSize(
                    R.dimen.freeform_drag_maximize_hot_zone_height);
            mTopMaximizeExitHysteresisPx = Math.round(
                    6f * mContext.getResources().getDisplayMetrics().density);
            mDragDetector = new DragDetector(this, 0 /* holdToDragMinDurationMs */, mTouchSlop);
            mDisplayId = taskInfo.displayId;
            mPendingSingleTapRunnable = () -> {
                final WindowDecorationWrapper decoration = mWindowDecorByTaskId.get(mTaskId);
                if (decoration == null || !decoration.isDotHandleEnabled() || mIsDragging) {
                    return;
                }
                final RunningTaskInfo latestTaskInfo = mTaskOrganizer.getRunningTaskInfo(mTaskId);
                if (latestTaskInfo == null || !latestTaskInfo.isFreeform()) {
                    return;
                }
                if (!decoration.isHandleMenuOpen()) {
                    decoration.toggleHandleMenu();
                }
            };
        }

        private void cancelPendingTapState() {
            mMainHandler.removeCallbacks(mPendingSingleTapRunnable);
            mPendingDoubleTap = false;
            mLastTapUpTimeMs = 0L;
        }

        private boolean isWithinDoubleTapSlop(float rawX, float rawY) {
            final float dx = rawX - mLastTapUpRawX;
            final float dy = rawY - mLastTapUpRawY;
            return Math.hypot(dx, dy) <= mTouchSlop;
        }

        private boolean isWithinDoubleTapWindow(long eventTimeMs, float rawX, float rawY) {
            if (mLastTapUpTimeMs <= 0L) {
                return false;
            }
            final long dt = eventTimeMs - mLastTapUpTimeMs;
            return dt >= 0L && dt <= DOUBLE_TAP_TIMEOUT_MS && isWithinDoubleTapSlop(rawX, rawY);
        }

        private void updateMaximizeHotZone(
                @Nullable View v,
                @NonNull RunningTaskInfo taskInfo,
                @NonNull WindowDecorationWrapper decoration,
                float rawY) {
            if (!mInMaximizeHotZone) {
                if (rawY <= mTopMaximizeHotZonePx) {
                    mInMaximizeHotZone = true;
                    if (v != null) {
                        v.performHapticFeedback(HapticFeedbackConstants.GESTURE_START);
                    }
                    mMaximizePreview.show(taskInfo, decoration.getTaskSurface());
                }
            } else if (rawY > mTopMaximizeHotZonePx + mTopMaximizeExitHysteresisPx) {
                mInMaximizeHotZone = false;
                mMaximizePreview.hide(/* animate= */ true);
            }
        }

        @Override
        public void onClick(View v) {
            final int id = v.getId();
            if (id == R.id.close_window) {
                mTaskOperations.closeTask(mTaskToken);
            } else if (id == R.id.back_button) {
                mTaskOperations.injectBackKey(mDisplayId);
            } else if (id == R.id.minimize_window) {
                // This minimize button uses the same effect for any minimization. The last argument
                // doesn't matter.
                mTaskOperations.minimizeTask(mTaskToken, mTaskId, /* isLastTask= */ false);
            } else if (id == R.id.maximize_window) {
                maximizeTask(mTaskOrganizer.getRunningTaskInfo(mTaskId));
            }
        }

        @Override
        public boolean onInterceptTouchEvent(ViewGroup v, MotionEvent e) {
            return false;
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            if (v.getId() != R.id.caption) {
                return false;
            }
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                final RunningTaskInfo taskInfo = mTaskOrganizer.getRunningTaskInfo(mTaskId);
                if (taskInfo != null && !mFocusTransitionObserver.hasGlobalFocus(taskInfo)) {
                    final WindowContainerTransaction wct = new WindowContainerTransaction();
                    wct.reorder(mTaskToken, true /* onTop */, true /* includingParents */);
                    mSyncQueue.queue(wct);
                }
            }
            final WindowDecorationWrapper decoration = mWindowDecorByTaskId.get(mTaskId);
            if (decoration == null) {
                return false;
            }

            final int actionMasked = e.getActionMasked();
            final boolean isDown = actionMasked == MotionEvent.ACTION_DOWN;
            final boolean isUpOrCancel = actionMasked == MotionEvent.ACTION_CANCEL
                    || actionMasked == MotionEvent.ACTION_UP;
            if (isDown) {
                final boolean downInCustomizableCaptionRegion =
                        decoration.checkTouchEventInCustomizableRegion(e);
                final boolean downInExclusionRegion = mExclusionRegion.contains(
                        (int) e.getRawX(), (int) e.getRawY());
                final boolean isTransparentCaption =
                        TaskInfoKt.isTransparentCaptionBarAppearance(decoration.getTaskInfo());
                // MotionEvent's coordinates are relative to view, we want location in window
                // to offset position relative to caption as a whole.
                int[] viewLocation = new int[2];
                v.getLocationInWindow(viewLocation);
                final boolean isResizeEvent = decoration.shouldResizeListenerHandleEvent(e,
                        new Point(viewLocation[0], viewLocation[1]));
                // The caption window may be a spy window when the caption background is
                // transparent, which means events will fall through to the app window. Make
                // sure to cancel these events if they do not happen in the intersection of the
                // customizable region and what the app reported as exclusion areas, because
                // the drag-move or other caption gestures should take priority outside those
                // regions.
                mShouldPilferCaptionEvents = !(downInCustomizableCaptionRegion
                        && downInExclusionRegion && isTransparentCaption) && !isResizeEvent;
            }

            if (!mShouldPilferCaptionEvents) {
                // The event will be handled by a window below or pilfered by resize handler.
                return false;
            }
            // Otherwise pilfer so that windows below receive cancellations for this gesture, and
            // continue normal handling as a caption gesture.
            if (mInputManager != null && v.getViewRootImpl() != null) {
                // TODO(b/352127475): Only pilfer once per gesture
                mInputManager.pilferPointers(v.getViewRootImpl().getInputToken());
            }
            if (isUpOrCancel) {
                // Gesture is finished, reset state.
                mShouldPilferCaptionEvents = false;
            }
            return mDragDetector.onMotionEvent(v, e);
        }

        /**
         * @param e {@link MotionEvent} to process
         * @return {@code true} if a drag is happening; or {@code false} if it is not
         */
        @Override
        public boolean handleMotionEvent(@Nullable View v, MotionEvent e) {
            final RunningTaskInfo taskInfo = mTaskOrganizer.getRunningTaskInfo(mTaskId);
            if (taskInfo == null || taskInfo.getWindowingMode() == WINDOWING_MODE_FULLSCREEN) {
                mInMaximizeHotZone = false;
                if (mMaximizePreview.isForTask(mTaskId)) {
                    mMaximizePreview.hide(/* animate= */ false);
                }
                return false;
            }
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    mDragPointerId = e.getPointerId(0);
                    final float rawX = e.getRawX(0);
                    final float rawY = e.getRawY(0);
                    final WindowDecorationWrapper decoration = mWindowDecorByTaskId.get(mTaskId);
                    final boolean isDotHandle = decoration != null && decoration.isDotHandleEnabled();
                    mPendingDoubleTap = isDotHandle
                            && isWithinDoubleTapWindow(e.getEventTime(), rawX, rawY);
                    if (mPendingDoubleTap) {
                        mMainHandler.removeCallbacks(mPendingSingleTapRunnable);
                    }
                    mDragPositioningCallback.onDragPositioningStart(
                            0 /* ctrlType */, e.getDisplayId(), rawX, rawY,
                            getInputMethodFromMotionEvent(e));
                    mIsDragging = false;
                    mInMaximizeHotZone = false;
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (e.findPointerIndex(mDragPointerId) == -1) {
                        mDragPointerId = e.getPointerId(0);
                    }
                    final WindowDecorationWrapper decoration = mWindowDecorByTaskId.get(mTaskId);
                    // If a decor's resize drag zone is active, don't also try to reposition it.
                    if (decoration == null || decoration.isHandlingDragResize()) break;
                    cancelPendingTapState();
                    if (decoration.isHandleMenuOpen()) {
                        decoration.closeHandleMenu();
                    }
                    final int dragPointerIdx = e.findPointerIndex(mDragPointerId);
                    final float rawX = e.getRawX(dragPointerIdx);
                    final float rawY = e.getRawY(dragPointerIdx);
                    mDragPositioningCallback.onDragPositioningMove(
                            e.getDisplayId(), rawX, rawY);
                    mIsDragging = true;
                    if (decoration.isDotHandleEnabled()) {
                        updateMaximizeHotZone(v, taskInfo, decoration, rawY);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (e.findPointerIndex(mDragPointerId) == -1) {
                        mDragPointerId = e.getPointerId(0);
                    }
                    final int dragPointerIdx = e.findPointerIndex(mDragPointerId);
                    final boolean isActionUp = e.getActionMasked() == MotionEvent.ACTION_UP;
                    final boolean wasDragging = mIsDragging;
                    final boolean wasInMaximizeHotZone = mInMaximizeHotZone;
                    mIsDragging = false;
                    mInMaximizeHotZone = false;
                    final WindowDecorationWrapper decoration = mWindowDecorByTaskId.get(mTaskId);
                    if (wasDragging) {
                        cancelPendingTapState();
                        final Rect newTaskBounds = mDragPositioningCallback.onDragPositioningEnd(
                                e.getDisplayId(),
                                e.getRawX(dragPointerIdx), e.getRawY(dragPointerIdx));
                        if (mMaximizePreview.isForTask(mTaskId)) {
                            mMaximizePreview.hide(/* animate= */ false);
                        }
                        if (isActionUp && wasInMaximizeHotZone) {
                            if (decoration != null && decoration.isHandleMenuOpen()) {
                                decoration.closeHandleMenu();
                            }
                            maximizeTask(taskInfo);
                            return true;
                        }
                        if (decoration != null) {
                            DragPositioningCallbackUtility.snapTaskBoundsIfNecessary(newTaskBounds,
                                    decoration.getValidDragArea());
                        }
                        if (!newTaskBounds.equals(
                                taskInfo.configuration.windowConfiguration.getBounds())) {
                            final WindowContainerTransaction wct =
                                    new WindowContainerTransaction();
                            wct.setBounds(taskInfo.token, newTaskBounds);
                            mTransitions.startTransition(TRANSIT_CHANGE, wct, null);
                        } else if (decoration != null) {
                            final SurfaceControl.Transaction t = new SurfaceControl.Transaction();
                            t.setPosition(decoration.getTaskSurface(),
                                    newTaskBounds.left, newTaskBounds.top);
                            t.apply();
                        }
                    } else {
                        if (mMaximizePreview.isForTask(mTaskId)) {
                            mMaximizePreview.hide(/* animate= */ false);
                        }
                        if (!isActionUp) {
                            cancelPendingTapState();
                            return true;
                        }
                        if (decoration != null && decoration.isDotHandleEnabled()) {
                            final float rawX = e.getRawX(dragPointerIdx);
                            final float rawY = e.getRawY(dragPointerIdx);
                            final long upTime = e.getEventTime();
                            if (mPendingDoubleTap && isWithinDoubleTapSlop(rawX, rawY)) {
                                cancelPendingTapState();
                                decoration.closeHandleMenu();
                                if (v != null) {
                                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                                }
                                maximizeTask(taskInfo);
                            } else if (decoration.isHandleMenuOpen()) {
                                mMainHandler.removeCallbacks(mPendingSingleTapRunnable);
                                mPendingDoubleTap = false;
                                mLastTapUpTimeMs = upTime;
                                mLastTapUpRawX = rawX;
                                mLastTapUpRawY = rawY;
                                if (v != null) {
                                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                                }
                                decoration.toggleHandleMenu();
                            } else {
                                mPendingDoubleTap = false;
                                mLastTapUpTimeMs = upTime;
                                mLastTapUpRawX = rawX;
                                mLastTapUpRawY = rawY;
                                if (v != null) {
                                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                                }
                                mMainHandler.removeCallbacks(mPendingSingleTapRunnable);
                                mMainHandler.postDelayed(
                                        mPendingSingleTapRunnable, DOUBLE_TAP_TIMEOUT_MS);
                            }
                        }
                    }
                    return true;
                }
            }
            return true;
        }
    }

    /**
     * Manages a lightweight translucent rounded fullscreen preview outline behind the dragged
     * freeform task when dragging its handle into the top screen maximize hot-zone.
     */
    private final class MaximizePreviewOverlay {
        private static final long SHOW_ANIM_MS = 160L;
        private static final long HIDE_ANIM_MS = 120L;
        private final Interpolator mShowInterpolator = new PathInterpolator(0.2f, 0f, 0f, 1f);
        private final Interpolator mHideInterpolator = new PathInterpolator(0.4f, 0f, 1f, 1f);

        @Nullable private SurfaceControl mLeash;
        @Nullable private SurfaceControlViewHost mViewHost;
        @Nullable private View mPreviewView;
        private int mTaskId = ActivityTaskManager.INVALID_TASK_ID;

        @Nullable private SurfaceControl mClosingLeash;
        @Nullable private SurfaceControlViewHost mClosingViewHost;
        @Nullable private View mClosingPreviewView;
        private int mClosingTaskId = ActivityTaskManager.INVALID_TASK_ID;

        boolean isForTask(int taskId) {
            return mTaskId == taskId || mClosingTaskId == taskId;
        }

        void show(@NonNull RunningTaskInfo taskInfo, @Nullable SurfaceControl taskSurface) {
            if (mLeash != null && mTaskId == taskInfo.taskId) {
                return;
            }
            hide(/* animate= */ false);
            if (taskSurface == null || !taskSurface.isValid()) {
                return;
            }
            final Display display = mDisplayController.getDisplay(taskInfo.displayId);
            final DisplayLayout layout = mDisplayController.getDisplayLayout(taskInfo.displayId);
            if (display == null || layout == null
                    || mRootTaskDisplayAreaOrganizer.getDisplayAreaInfo(taskInfo.displayId) == null) {
                return;
            }
            final int screenW = layout.width();
            final int screenH = layout.height();
            if (screenW <= 0 || screenH <= 0) {
                return;
            }
            final SurfaceControl.Builder builder = new SurfaceControl.Builder()
                    .setName("FreeformMaximizePreview of Task=" + taskInfo.taskId)
                    .setContainerLayer()
                    .setCallsite("CaptionWindowDecorViewModel.showMaximizePreview");
            mRootTaskDisplayAreaOrganizer.attachToDisplayArea(taskInfo.displayId, builder);
            final SurfaceControl leash = builder.build();
            if (!leash.isValid()) {
                return;
            }
            final Context displayContext =
                    mDisplayController.getDisplayContext(taskInfo.displayId);
            final Context previewContext = displayContext != null ? displayContext : mContext;
            final View previewView = new View(previewContext);
            previewView.setBackgroundResource(R.drawable.freeform_maximize_preview_bg);
            previewView.setAlpha(0f);
            previewView.setScaleX(0.95f);
            previewView.setScaleY(0.95f);
            previewView.setPivotX(screenW / 2f);
            previewView.setPivotY(0f);

            final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    screenW,
                    screenH,
                    WindowManager.LayoutParams.TYPE_APPLICATION,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSPARENT);
            lp.setTitle("FreeformMaximizePreview of Task=" + taskInfo.taskId);
            lp.setTrustedOverlay();
            lp.inputFeatures |= WindowManager.LayoutParams.INPUT_FEATURE_NO_INPUT_CHANNEL;

            final SurfaceControlViewHost viewHost;
            try {
                final WindowlessWindowManager wwm = new WindowlessWindowManager(
                        previewContext.getResources().getConfiguration(), leash,
                        /* hostInputTransferToken= */ null);
                viewHost = new SurfaceControlViewHost(
                        previewContext, display, wwm, "FreeformMaximizePreview");
                viewHost.setView(previewView, lp);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to create maximize preview overlay", t);
                try (SurfaceControl.Transaction cleanupT = new SurfaceControl.Transaction()) {
                    cleanupT.remove(leash).apply();
                }
                return;
            }

            try (SurfaceControl.Transaction showT = new SurfaceControl.Transaction()) {
                showT.setPosition(leash, 0, 0)
                        .setWindowCrop(leash, screenW, screenH)
                        .setRelativeLayer(leash, taskSurface, -1)
                        .show(leash)
                        .apply();
            }

            mLeash = leash;
            mViewHost = viewHost;
            mPreviewView = previewView;
            mTaskId = taskInfo.taskId;

            previewView.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(SHOW_ANIM_MS)
                    .setInterpolator(mShowInterpolator)
                    .start();
        }

        void hide(boolean animate) {
            if (!animate) {
                releaseClosingImmediate();
                releaseActiveImmediate();
                return;
            }
            if (mLeash == null || mViewHost == null || mPreviewView == null) {
                releaseActiveImmediate();
                return;
            }
            releaseClosingImmediate();
            final SurfaceControl closingLeash = mLeash;
            final SurfaceControlViewHost closingHost = mViewHost;
            final View closingView = mPreviewView;
            final int closingTaskId = mTaskId;
            mLeash = null;
            mViewHost = null;
            mPreviewView = null;
            mTaskId = ActivityTaskManager.INVALID_TASK_ID;

            mClosingLeash = closingLeash;
            mClosingViewHost = closingHost;
            mClosingPreviewView = closingView;
            mClosingTaskId = closingTaskId;

            closingView.animate().cancel();
            closingView.animate()
                    .alpha(0f)
                    .scaleX(0.96f)
                    .scaleY(0.96f)
                    .setDuration(HIDE_ANIM_MS)
                    .setInterpolator(mHideInterpolator)
                    .withEndAction(() -> {
                        if (mClosingLeash == closingLeash) {
                            releaseClosingImmediate();
                        }
                    })
                    .start();
        }

        private void releaseActiveImmediate() {
            final View view = mPreviewView;
            final SurfaceControlViewHost host = mViewHost;
            final SurfaceControl leash = mLeash;
            mPreviewView = null;
            mViewHost = null;
            mLeash = null;
            mTaskId = ActivityTaskManager.INVALID_TASK_ID;
            releaseResources(view, host, leash);
        }

        private void releaseClosingImmediate() {
            final View view = mClosingPreviewView;
            final SurfaceControlViewHost host = mClosingViewHost;
            final SurfaceControl leash = mClosingLeash;
            mClosingPreviewView = null;
            mClosingViewHost = null;
            mClosingLeash = null;
            mClosingTaskId = ActivityTaskManager.INVALID_TASK_ID;
            releaseResources(view, host, leash);
        }

        private void releaseResources(
                @Nullable View view,
                @Nullable SurfaceControlViewHost host,
                @Nullable SurfaceControl leash) {
            if (view != null) {
                view.animate().cancel();
            }
            if (host != null) {
                try {
                    host.release();
                } catch (Throwable ignored) {
                    // Ignore already released host.
                }
            }
            if (leash != null && leash.isValid()) {
                try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
                    t.remove(leash).apply();
                }
            }
        }
    }

    /**
     * Returns if this device is a PC.
     */
    private boolean isPc() {
        return mContext.getPackageManager().hasSystemFeature(FEATURE_PC);
    }

    private boolean forcesDesktopModeOnExternalDisplays() {
        final ContentResolver resolver = mContext.getContentResolver();
        return Settings.Global.getInt(resolver,
                DEVELOPMENT_FORCE_DESKTOP_MODE_ON_EXTERNAL_DISPLAYS, 0) != 0;
    }
}
