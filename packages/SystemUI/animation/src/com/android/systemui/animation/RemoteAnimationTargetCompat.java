/*
 * Copyright (C) 2024 The Android Open Source Project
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

package com.android.systemui.animation;

import android.app.ActivityManager;
import android.app.WindowConfiguration;
import android.graphics.Rect;
import android.util.ArrayMap;
import android.view.RemoteAnimationTarget;
import android.view.SurfaceControl;
import android.view.WindowManager;
import android.window.TransitionInfo;
import android.window.TransitionInfo.Change;

import com.android.wm.shell.shared.TransitionUtil;

import java.util.ArrayList;
import java.util.function.Predicate;

/**
 * Some utility methods for creating {@link RemoteAnimationTarget} instances.
 */
public class RemoteAnimationTargetCompat {

    /**
     * Represents a TransitionInfo object as an array of old-style app targets
     *
     * @param leashMap Temporary map of change leash -> launcher leash. Is an output, so should be
     *                 populated by this function. If null, it is ignored.
     */
    public static RemoteAnimationTarget[] wrapApps(TransitionInfo info,
            SurfaceControl.Transaction t, ArrayMap<SurfaceControl, SurfaceControl> leashMap) {
        // LeafTaskFilter is order-dependent, so the same object needs to be used for all Change
        // objects. That's why it's constructed here and captured by the lambda instead of building
        // a new one ad hoc every time.
        TransitionUtil.LeafTaskFilter taskFilter = new TransitionUtil.LeafTaskFilter(info);
        return wrap(info, t, leashMap, (change) -> {
            // Intra-task activity -> activity transitions should be categorized as apps.
            if (change.getActivityComponent() != null) return true;
            return taskFilter.test(change);
        });
    }

    /**
     * Represents a TransitionInfo object as an array of old-style non-app targets
     *
     * @param wallpapers If true, this will return wallpaper targets; otherwise it returns
     *                   non-wallpaper targets.
     * @param leashMap Temporary map of change leash -> launcher leash. Is an output, so should be
     *                 populated by this function. If null, it is ignored.
     */
    public static RemoteAnimationTarget[] wrapNonApps(TransitionInfo info, boolean wallpapers,
            SurfaceControl.Transaction t, ArrayMap<SurfaceControl, SurfaceControl> leashMap) {
        return wrap(info, t, leashMap, (change) -> {
            // Intra-task activity -> activity transitions should be categorized as apps.
            if (change.getActivityComponent() != null) return false;
            return wallpapers
                    ? TransitionUtil.isWallpaper(change) : TransitionUtil.isNonApp(change);
        });
    }

    private static RemoteAnimationTarget[] wrap(TransitionInfo info,
            SurfaceControl.Transaction t, ArrayMap<SurfaceControl, SurfaceControl> leashMap,
            Predicate<Change> filter) {
        final ArrayList<RemoteAnimationTarget> out = new ArrayList<>();
        for (int i = 0; i < info.getChanges().size(); i++) {
            TransitionInfo.Change change = info.getChanges().get(i);
            if (TransitionUtil.isStationary(change)) continue;
            if (filter.test(change)) {
                RemoteAnimationTarget target = TransitionUtil.newTarget(
                        change, info.getChanges().size() - i, info, t, leashMap);
                if (isFreeformToFullscreenLaunch(info, change)) {
                    final Rect endBounds = change.getEndAbsBounds();
                    final int rootIdx = TransitionUtil.rootIndexFor(change, info);
                    t.setPosition(target.leash,
                            endBounds.left - info.getRoot(rootIdx).getOffset().x,
                            endBounds.top - info.getRoot(rootIdx).getOffset().y);
                    t.setAlpha(target.leash, 0f);
                    final RemoteAnimationTarget openingTarget = new RemoteAnimationTarget(
                            target.taskId,
                            RemoteAnimationTarget.MODE_OPENING,
                            target.leash,
                            target.isTranslucent,
                            target.clipRect,
                            target.contentInsets,
                            target.prefixOrderIndex,
                            target.position,
                            target.localBounds,
                            target.screenSpaceBounds,
                            target.windowConfiguration,
                            target.isNotInRecents,
                            target.startLeash,
                            new Rect(endBounds),
                            target.taskInfo,
                            target.allowEnterPip,
                            target.windowType);
                    openingTarget.setWillShowImeOnTarget(
                            (change.getFlags() & TransitionInfo.FLAG_WILL_IME_SHOWN) != 0);
                    openingTarget.setRotationChange(
                            change.getEndRotation() - change.getStartRotation());
                    openingTarget.backgroundColor = target.backgroundColor;
                    target = openingTarget;
                }
                out.add(target);
            }
        }
        return out.toArray(new RemoteAnimationTarget[out.size()]);
    }

    /**
     * When a visible freeform floating window is launched into fullscreen (e.g. tapped from
     * Recents), WM Core reports its change mode as {@link WindowManager#TRANSIT_CHANGE} because it
     * stayed visible. Treat it as {@link RemoteAnimationTarget#MODE_OPENING} with fullscreen
     * startBounds so Launcher's launch animator smoothly zooms it from the card instead of leaving
     * its leash frozen at the old freeform offset.
     */
    private static boolean isFreeformToFullscreenLaunch(
            TransitionInfo info, TransitionInfo.Change change) {
        if (!TransitionUtil.isOpeningType(info.getType())) {
            return false;
        }
        if (change.getMode() != WindowManager.TRANSIT_CHANGE) {
            return false;
        }
        final ActivityManager.RunningTaskInfo taskInfo = change.getTaskInfo();
        if (taskInfo == null
                || taskInfo.getActivityType() != WindowConfiguration.ACTIVITY_TYPE_STANDARD) {
            return false;
        }
        return taskInfo.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_FULLSCREEN
                && !change.getStartAbsBounds().equals(change.getEndAbsBounds());
    }
}
