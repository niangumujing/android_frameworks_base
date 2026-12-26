/*
 * Copyright (C) 2026 The Android Open Source Project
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
package android.window;

import android.animation.ValueAnimator;
import android.annotation.Nullable;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.animation.LinearInterpolator;

import com.android.internal.R;

import java.lang.ref.SoftReference;

/**
 * Udon OS v4 starting-window backdrop:
 * - Pure spotless solid base color from below the centered app icon all the way to the top edge.
 * - Hand-illustrated bottom-only mirror-lotus shallow water stage seamlessly feathered into the base.
 * - Fixed-scale front-facing Zixiao walking in place at bottom center with real-time water
 *   reflection, gentle footstep ripples, and a 3D spinning amethyst-cyan star crystal tossed from
 *   her right hand; transitions cleanly into Frame 7 to launch the app icon to screen center.
 */
final class UdonSplashBackdropDrawable extends Drawable {
    static final int NONE = 0;
    static final int DARK = 1;
    static final int LIGHT = 2;
    // Live starting window in Shell starts the walk/crystal loop; copied client views stay static.
    static final float PLAY_ENTRANCE = -1f;

    private static final int SHEET_COLS = 4;
    private static final int SHEET_ROWS = 2;
    private static final int FRAME_STAND = 6;
    private static final int FRAME_TOSS = 7;

    // Exact uniform upper base colors sampled from top of udon_splash_stage_light / dark.
    private static final int LIGHT_BASE_COLOR = 0xfff9f8fd;
    private static final int DARK_BASE_COLOR = 0xff39355a;

    private static final float CHAR_HEIGHT_DP = 190f;
    private static final float CHAR_COMPACT_HEIGHT_DP = 116f;
    private static final float FOOT_MARGIN_DP = 76f;
    private static final float FOOT_COMPACT_MARGIN_DP = 32f;
    private static final float MIN_COMPACT_WINDOW_HEIGHT_DP = 520f;
    private static final float MIN_CHAR_WINDOW_HEIGHT_DP = 360f;
    private static final float MIN_CHAR_WINDOW_WIDTH_DP = 220f;

    private static final float CYCLE_MS = 860f;
    // Start right as she enters Frame 1 flick so fast launches immediately feel alive.
    private static final float INITIAL_PHASE_OFFSET_MS = 145f;
    private static final float CRYSTAL_LAUNCH_PHASE = 0.18f;
    private static final float CRYSTAL_CATCH_PHASE = 0.72f;
    private static final float CRYSTAL_RADIUS_DP = 8.4f;
    private static final float CRYSTAL_COMPACT_RADIUS_DP = 5.8f;
    private static final float CRYSTAL_ARC_HEIGHT_DP = 56f;
    private static final float CRYSTAL_COMPACT_ARC_HEIGHT_DP = 34f;

    // Normalized 352x480 portrait tiles: foot baseline at 466/480, body height 412/480.
    private static final float TILE_FOOT_RATIO = 466f / 480f;
    private static final float TILE_CHARACTER_RATIO = 412f / 480f;
    private static final float TILE_ASPECT_W_OVER_H = 352f / 480f;

    // Measured viewer's-left (her anatomical right hand) anchors inside normalized 352x480 tile.
    private static final float HAND_READY_DX = -0.321f;
    private static final float HAND_READY_DY = 0.481f;
    private static final float HAND_FLICK_DX = -0.310f;
    private static final float HAND_FLICK_DY = 0.637f;
    private static final float HAND_CATCH_DX = -0.318f;
    private static final float HAND_CATCH_DY = 0.465f;
    private static final float HAND_TOSS_DX = -0.344f;
    private static final float HAND_TOSS_DY = 0.883f;

    private static final Object sBitmapLock = new Object();
    @Nullable
    private static SoftReference<Bitmap> sSpriteSheetRef;
    @Nullable
    private static SoftReference<Bitmap> sStageLightRef;
    @Nullable
    private static SoftReference<Bitmap> sStageDarkRef;

    private final int mMode;
    private final boolean mLight;
    private final float mDensity;
    private final int mBaseColor;
    private final int mShadowColor;
    private final int mRippleColor;

    @Nullable
    private final Bitmap mSpriteSheet;
    @Nullable
    private final Bitmap mStageBitmap;

    private final Paint mBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Paint mSpritePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint mReflectionPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint mFxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mAuraPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mFacetPath = new Path();
    private final Rect mSrcRect = new Rect();
    private final RectF mDstRect = new RectF();
    private final RectF mStageDstRect = new RectF();
    private final RectF mShadowRect = new RectF();
    private final RectF mRippleRect = new RectF();

    @Nullable
    private Shader mCrystalAuraShader;
    private float mCrystalAuraRadiusPx;
    private int mAlpha = 255;
    private boolean mCompactMode;
    private boolean mCompactFallback;

    // Walk / crystal animation state
    private boolean mWalkStarted;
    private long mStartUptimeMs;
    private float mElapsedMs;
    private boolean mPositionFrozen;
    @Nullable
    private ValueAnimator mLoopAnimator;

    // Exit toss state
    private boolean mExitActive;
    private float mExitTossProgress;
    private float mExitVanishProgress;
    private float mFrozenCrystalX;
    private float mFrozenCrystalY;
    private float mFrozenCrystalCos = 0.85f;
    private boolean mHasFrozenCrystalPos;

    UdonSplashBackdropDrawable(Context context, int mode, float density, float stateMarker) {
        mMode = mode;
        mLight = mode == LIGHT;
        mDensity = density;
        mBaseColor = mLight ? LIGHT_BASE_COLOR : DARK_BASE_COLOR;
        mShadowColor = mLight ? 0x2854608a : 0x520e0e26;
        mRippleColor = mLight ? 0xffffffff : 0xffbce8ff;

        mSpriteSheet = loadCachedBitmap(context, R.drawable.udon_splash_chibi_walk, 0);
        mStageBitmap = loadCachedBitmap(
                context,
                mLight ? R.drawable.udon_splash_stage_light : R.drawable.udon_splash_stage_dark,
                mLight ? 1 : 2);

        mWalkStarted = stateMarker != PLAY_ENTRANCE;
        if (mWalkStarted) {
            // Copied client splash view shows a static calm front standing frame.
            mElapsedMs = 0f;
            mPositionFrozen = true;
        }
    }

    @Nullable
    private static Bitmap loadCachedBitmap(Context context, int resId, int slot) {
        synchronized (sBitmapLock) {
            final SoftReference<Bitmap> ref = slot == 0 ? sSpriteSheetRef
                    : (slot == 1 ? sStageLightRef : sStageDarkRef);
            final Bitmap cached = ref != null ? ref.get() : null;
            if (cached != null && !cached.isRecycled()) {
                return cached;
            }
            final BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inScaled = false;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            final Bitmap decoded = BitmapFactory.decodeResource(
                    context.getResources(), resId, opts);
            if (decoded != null) {
                final SoftReference<Bitmap> nextRef = new SoftReference<>(decoded);
                if (slot == 0) {
                    sSpriteSheetRef = nextRef;
                } else if (slot == 1) {
                    sStageLightRef = nextRef;
                } else {
                    sStageDarkRef = nextRef;
                }
            }
            return decoded;
        }
    }

    int getMode() {
        return mMode;
    }

    int getBaseColor() {
        return mBaseColor;
    }

    float getStateMarker() {
        return 1f;
    }

    boolean isCompactFallback() {
        return mCompactFallback || mSpriteSheet == null || mSpriteSheet.isRecycled();
    }

    void startWalkLoop() {
        if (mWalkStarted || mExitActive || isCompactFallback()) {
            return;
        }
        mWalkStarted = true;
        mStartUptimeMs = SystemClock.uptimeMillis();
        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(1000L);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(animation -> {
            mElapsedMs = SystemClock.uptimeMillis() - mStartUptimeMs;
            invalidateSelf();
        });
        mLoopAnimator = animator;
        animator.start();
    }

    void stopWalkLoop() {
        mWalkStarted = true;
        if (mLoopAnimator != null) {
            mLoopAnimator.cancel();
            mLoopAnimator = null;
        }
        freezeCurrentPosition();
    }

    /** Switches Zixiao into the joyful Frame 7 launch-toss pose and returns fingertip coordinates. */
    void prepareExitToss(float[] outOriginXY) {
        stopWalkLoop();
        mExitActive = true;
        mExitTossProgress = 0f;
        mExitVanishProgress = 0f;

        final Rect bounds = getBounds();
        if (bounds.isEmpty() || isCompactFallback()) {
            outOriginXY[0] = bounds.exactCenterX();
            outOriginXY[1] = bounds.exactCenterY();
            invalidateSelf();
            return;
        }

        final float centerX = bounds.exactCenterX();
        final float tileH = computeTileHeightPx();
        final float tileW = tileH * TILE_ASPECT_W_OVER_H;
        final float footY = computeFootY(bounds);
        // Launch app icon directly from her raised right-hand (viewer's-left) fingertips in Frame 7.
        outOriginXY[0] = centerX + tileW * HAND_TOSS_DX;
        outOriginXY[1] = footY - tileH * HAND_TOSS_DY;
        invalidateSelf();
    }

    void updateExitToss(float tossProgress, float vanishProgress) {
        mExitActive = true;
        mExitTossProgress = clamp01(tossProgress);
        mExitVanishProgress = clamp01(vanishProgress);
        invalidateSelf();
    }

    private void freezeCurrentPosition() {
        if (mPositionFrozen) {
            return;
        }
        final Rect bounds = getBounds();
        if (!bounds.isEmpty()) {
            final float centerX = bounds.exactCenterX();
            final float tileH = computeTileHeightPx();
            final float footY = computeFootY(bounds);
            final float cyclePhase = ((mElapsedMs + INITIAL_PHASE_OFFSET_MS) % CYCLE_MS) / CYCLE_MS;
            mFrozenCrystalCos = computeCrystalPosition(centerX, footY, tileH, cyclePhase);
            mHasFrozenCrystalPos = true;
        }
        mPositionFrozen = true;
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        if (bounds.isEmpty()) {
            return;
        }
        final float widthDp = bounds.width() / mDensity;
        final float heightDp = bounds.height() / mDensity;
        mCompactFallback = heightDp < MIN_CHAR_WINDOW_HEIGHT_DP
                || widthDp < MIN_CHAR_WINDOW_WIDTH_DP;
        mCompactMode = !mCompactFallback && heightDp < MIN_COMPACT_WINDOW_HEIGHT_DP;

        updateStageDestRect(bounds);
        ensureCrystalAuraShader();
    }

    private void updateStageDestRect(Rect bounds) {
        final Bitmap stage = mStageBitmap;
        if (stage == null || stage.isRecycled()) {
            mStageDstRect.setEmpty();
            return;
        }
        final float bmpAspect = stage.getHeight() / (float) Math.max(1, stage.getWidth());
        final float maxStageH = bounds.height() * (mCompactMode ? 0.36f : 0.42f);
        float drawW = bounds.width();
        float drawH = drawW * bmpAspect;
        if (drawH > maxStageH) {
            drawH = maxStageH;
            drawW = Math.max(bounds.width(), drawH / Math.max(0.01f, bmpAspect));
        }
        final float left = bounds.exactCenterX() - drawW * 0.5f;
        mStageDstRect.set(left, bounds.bottom - drawH, left + drawW, bounds.bottom);
    }

    private void ensureCrystalAuraShader() {
        final float radius = (mCompactMode ? CRYSTAL_COMPACT_RADIUS_DP : CRYSTAL_RADIUS_DP)
                * mDensity;
        final float auraR = radius * 1.95f;
        if (mCrystalAuraShader != null && Math.abs(mCrystalAuraRadiusPx - auraR) < 0.5f) {
            return;
        }
        mCrystalAuraRadiusPx = auraR;
        final int innerCol = mLight ? 0x589ae8ff : 0x7098c2ff;
        final int midCol = mLight ? 0x26b49eff : 0x36b096ff;
        mCrystalAuraShader = new RadialGradient(
                0f, 0f, Math.max(1f, auraR),
                new int[] {innerCol, midCol, 0x00b096ff},
                new float[] {0f, 0.55f, 1f},
                Shader.TileMode.CLAMP);
    }

    @Override
    public void draw(Canvas canvas) {
        final Rect bounds = getBounds();
        if (bounds.isEmpty() || mAlpha == 0) {
            return;
        }
        final int saveCount = mAlpha == 255 ? canvas.save() : canvas.saveLayerAlpha(
                bounds.left, bounds.top, bounds.right, bounds.bottom, mAlpha);

        // 1. 100% pure spotless solid background across entire screen (zero upper background).
        mBgPaint.setStyle(Paint.Style.FILL);
        mBgPaint.setShader(null);
        mBgPaint.setColor(mBaseColor);
        canvas.drawRect(bounds, mBgPaint);

        if (!isCompactFallback()) {
            // 2. Bottom-only hand-illustrated mirror-lotus water stage seamlessly feathered into base.
            final Bitmap stage = mStageBitmap;
            if (stage != null && !stage.isRecycled() && !mStageDstRect.isEmpty()) {
                mSpritePaint.setAlpha(255);
                canvas.drawBitmap(stage, null, mStageDstRect, mSpritePaint);
            }
            // 3. Front-walking Zixiao, water ripples, reflection, and spinning star crystal.
            drawCharacterAndCrystal(canvas, bounds);
        }

        canvas.restoreToCount(saveCount);
    }

    private void drawCharacterAndCrystal(Canvas canvas, Rect bounds) {
        final Bitmap sheet = mSpriteSheet;
        if (sheet == null || sheet.isRecycled()) {
            return;
        }
        final float tileH = computeTileHeightPx();
        final float tileW = tileH * TILE_ASPECT_W_OVER_H;
        final float footY = computeFootY(bounds);
        final float centerX = bounds.exactCenterX();

        final int frameIndex;
        final float cyclePhase = ((mElapsedMs + INITIAL_PHASE_OFFSET_MS) % CYCLE_MS) / CYCLE_MS;
        float bobY = 0f;
        float popScaleX = 1f;
        float popScaleY = 1f;
        float charOpacity = 1f;

        if (mExitActive) {
            frameIndex = FRAME_TOSS;
            final float popU = clamp01(mExitTossProgress / 0.35f);
            final float popWave = (float) Math.sin(popU * Math.PI);
            popScaleY = 1f + 0.018f * popWave;
            popScaleX = 1f - 0.008f * popWave;
            bobY = -1.2f * mDensity * popWave;
            charOpacity = 1f - clamp01(mExitVanishProgress * 1.15f);
        } else if (mPositionFrozen) {
            frameIndex = FRAME_STAND;
        } else {
            frameIndex = selectWalkFrame(cyclePhase);
            // Smooth cosine vertical glide synchronized with left/right steps.
            bobY = -1.3f * mDensity * 0.5f * (1f - (float) Math.cos(cyclePhase * 4.0 * Math.PI));
        }

        if (charOpacity <= 0.01f) {
            return;
        }

        // Source rect for the selected frame inside the 4x2 lossless sprite sheet.
        final int cellW = sheet.getWidth() / SHEET_COLS;
        final int cellH = sheet.getHeight() / SHEET_ROWS;
        final int col = frameIndex % SHEET_COLS;
        final int row = frameIndex / SHEET_COLS;
        mSrcRect.set(col * cellW, row * cellH, (col + 1) * cellW, (row + 1) * cellH);

        // 1. Subtle expanding footstep water ripples synced to alternating left/right steps.
        if (!mExitActive && !mPositionFrozen) {
            drawFootstepRipples(canvas, centerX, footY, tileW, tileH, cyclePhase, charOpacity);
        }

        // 2. Real-time vertically flipped glassy water reflection beneath her feet.
        drawWaterReflection(canvas, bounds, sheet, centerX, footY, bobY, tileW, tileH,
                popScaleX, popScaleY, charOpacity);

        // 3. Soft elliptical water contact shadow right under shoes.
        final float shadowHalfW = tileW * (0.21f - 0.012f * (-bobY / Math.max(1f, 3f * mDensity)));
        final float shadowHalfH = tileH * 0.018f;
        mShadowRect.set(centerX - shadowHalfW, footY - shadowHalfH,
                centerX + shadowHalfW, footY + shadowHalfH);
        mFxPaint.setStyle(Paint.Style.FILL);
        mFxPaint.setShader(null);
        mFxPaint.setColor(mShadowColor);
        mFxPaint.setAlpha(Math.round(Color.alpha(mShadowColor) * charOpacity));
        canvas.drawOval(mShadowRect, mFxPaint);

        // 4. Draw front-facing Zixiao anchored cleanly at (centerX, footY + bobY).
        final float drawBottom = footY + bobY + tileH * (1f - TILE_FOOT_RATIO);
        final float drawTop = drawBottom - tileH;
        mDstRect.set(-tileW * 0.5f, drawTop - footY, tileW * 0.5f, drawBottom - footY);

        final int charSave = canvas.save();
        canvas.translate(centerX, footY);
        canvas.scale(popScaleX, popScaleY);
        mSpritePaint.setAlpha(Math.round(255f * charOpacity));
        canvas.drawBitmap(sheet, mSrcRect, mDstRect, mSpritePaint);
        canvas.restoreToCount(charSave);

        // 5. Draw 3D rotating Amethyst-Cyan Star Crystal during waiting phase; fade cleanly on exit.
        if (mExitActive) {
            final float crystalFade = 1f - clamp01(mExitTossProgress / 0.30f);
            if (crystalFade > 0.02f && mHasFrozenCrystalPos) {
                final float driftY = -12f * mDensity * (1f - crystalFade);
                drawStarCrystal(canvas, mFrozenCrystalX, mFrozenCrystalY + driftY,
                        mFrozenCrystalCos, crystalFade);
            }
        } else if (!mPositionFrozen) {
            final float spinCos = computeCrystalPosition(centerX, footY + bobY, tileH, cyclePhase);
            drawStarCrystal(canvas, mFrozenCrystalX, mFrozenCrystalY, spinCos, 1f);
        }
    }

    private void drawFootstepRipples(Canvas canvas, float centerX, float footY,
            float tileW, float tileH, float cyclePhase, float opacity) {
        mFxPaint.setStyle(Paint.Style.STROKE);
        mFxPaint.setShader(null);
        mFxPaint.setStrokeWidth(1.05f * mDensity);
        mFxPaint.setColor(mRippleColor);
        final float maxAlpha = mLight ? 92f : 108f;

        for (int stepIdx = 0; stepIdx < 2; stepIdx++) {
            float stepU = (cyclePhase * 2f - stepIdx) % 1f;
            if (stepU < 0f) {
                stepU += 1f;
            }
            // Alternate slightly right (left foot) and left (right foot) for realistic water steps.
            final float footOffX = stepIdx == 0 ? (tileW * 0.055f) : (-tileW * 0.055f);
            final float ryCenter = footY + stepU * 11f * mDensity;
            final float rx = tileW * (0.14f + 0.33f * stepU);
            final float ry = tileH * (0.013f + 0.026f * stepU);
            final float fade = (float) Math.pow(1f - stepU, 1.5);
            final int alpha = Math.round(maxAlpha * fade * opacity);
            if (alpha > 2) {
                mFxPaint.setAlpha(alpha);
                mRippleRect.set(centerX + footOffX - rx, ryCenter - ry,
                        centerX + footOffX + rx, ryCenter + ry);
                canvas.drawOval(mRippleRect, mFxPaint);
            }
        }
    }

    private void drawWaterReflection(Canvas canvas, Rect bounds, Bitmap sheet,
            float centerX, float footY, float bobY, float tileW, float tileH,
            float popScaleX, float popScaleY, float opacity) {
        final float availBottom = bounds.bottom - footY;
        if (availBottom <= 6f) {
            return;
        }
        // Two soft depth bands beneath her shoes so reflection fades organically into the water
        // without any offscreen bitmap allocations at 120fps.
        final float drawBottom = footY + bobY + tileH * (1f - TILE_FOOT_RATIO);
        final float drawTop = drawBottom - tileH;
        mDstRect.set(-tileW * 0.5f, drawTop - footY, tileW * 0.5f, drawBottom - footY);

        final float reflHeight = Math.min(availBottom, tileH * 0.36f);
        final float midSplit = footY + reflHeight * 0.45f;
        final float nearAlpha = (mLight ? 52f : 64f) * opacity;
        final float farAlpha = (mLight ? 24f : 30f) * opacity;

        // Band 1: crisp near-feet water reflection
        int save = canvas.save();
        canvas.clipRect(bounds.left, footY + 1f, bounds.right, midSplit);
        canvas.translate(centerX, footY + 1f);
        canvas.scale(popScaleX, -0.58f * popScaleY);
        mReflectionPaint.setAlpha(Math.round(nearAlpha));
        canvas.drawBitmap(sheet, mSrcRect, mDstRect, mReflectionPaint);
        canvas.restoreToCount(save);

        // Band 2: softer fading lower water reflection
        save = canvas.save();
        canvas.clipRect(bounds.left, midSplit, bounds.right, footY + reflHeight);
        canvas.translate(centerX, footY + 1f);
        canvas.scale(popScaleX, -0.58f * popScaleY);
        mReflectionPaint.setAlpha(Math.round(farAlpha));
        canvas.drawBitmap(sheet, mSrcRect, mDstRect, mReflectionPaint);
        canvas.restoreToCount(save);
    }

    private float computeCrystalPosition(float centerX, float footY, float tileH,
            float cyclePhase) {
        final float tileW = tileH * TILE_ASPECT_W_OVER_H;
        final float arcHeightPx = (mCompactMode ? CRYSTAL_COMPACT_ARC_HEIGHT_DP
                : CRYSTAL_ARC_HEIGHT_DP) * mDensity;
        final float readyX = centerX + tileW * HAND_READY_DX;
        final float readyY = footY - tileH * HAND_READY_DY;
        final float flickX = centerX + tileW * HAND_FLICK_DX;
        final float flickY = footY - tileH * HAND_FLICK_DY;
        final float catchX = centerX + tileW * HAND_CATCH_DX;
        final float catchY = footY - tileH * HAND_CATCH_DY;

        if (cyclePhase < CRYSTAL_LAUNCH_PHASE) {
            final float u = cyclePhase / CRYSTAL_LAUNCH_PHASE;
            mFrozenCrystalX = lerp(readyX, flickX, u);
            mFrozenCrystalY = lerp(readyY, flickY, u) - 4f * mDensity;
            return 0.86f;
        } else if (cyclePhase <= CRYSTAL_CATCH_PHASE) {
            final float u = (cyclePhase - CRYSTAL_LAUNCH_PHASE)
                    / (CRYSTAL_CATCH_PHASE - CRYSTAL_LAUNCH_PHASE);
            final float gentleDrift = -3.0f * mDensity * (float) Math.sin(u * Math.PI);
            mFrozenCrystalX = lerp(flickX, catchX, u) + gentleDrift;
            mFrozenCrystalY = lerp(flickY, catchY, u) - 4f * arcHeightPx * u * (1f - u);
            // 2.5 smooth 3D rotations around vertical axis during arc.
            return (float) Math.cos(u * 2.5 * 2.0 * Math.PI);
        } else {
            final float settleU = (cyclePhase - CRYSTAL_CATCH_PHASE) / (1f - CRYSTAL_CATCH_PHASE);
            final float dip = 2.5f * mDensity * (float) Math.sin(settleU * Math.PI);
            mFrozenCrystalX = lerp(catchX, readyX, settleU);
            mFrozenCrystalY = lerp(catchY, readyY, settleU) + dip - 3f * mDensity;
            return 0.84f;
        }
    }

    /** Draws the faceted 3D rotating Amethyst-Cyan Star Crystal Diamond (Option D). */
    private void drawStarCrystal(Canvas canvas, float cx, float cy, float spinCos, float opacity) {
        final float r = (mCompactMode ? CRYSTAL_COMPACT_RADIUS_DP : CRYSTAL_RADIUS_DP) * mDensity;
        final float absCos = Math.abs(spinCos);
        final float rx = r * (0.44f + 0.40f * absCos);
        final float ry = r * 1.28f;
        final float midX = rx * 0.30f * spinCos;
        final float midY = -ry * 0.06f;

        final int save = canvas.save();
        canvas.translate(cx, cy);
        // Subtle elegant sway tilt synced to crystal rotation
        canvas.rotate(6.5f * spinCos);

        // 1. Soft luminous lavender-cyan radial crystal aura
        ensureCrystalAuraShader();
        if (mCrystalAuraShader != null) {
            mAuraPaint.setStyle(Paint.Style.FILL);
            mAuraPaint.setShader(mCrystalAuraShader);
            mAuraPaint.setAlpha(Math.round(255f * opacity));
            canvas.drawCircle(0f, 0f, mCrystalAuraRadiusPx, mAuraPaint);
        }

        // 2. Four shaded crystal facets (smoothly shift light side as spinCos changes sign)
        final boolean rightLit = spinCos >= 0f;
        final int topLeftCol = rightLit ? 0xffeefaff : 0xffa6ecff;
        final int topRightCol = rightLit ? 0xff91e8ff : 0xffeefaff;
        final int botLeftCol = rightLit ? 0xffb098ff : 0xff7c72dc;
        final int botRightCol = rightLit ? 0xff746cd6 : 0xffb8a0ff;

        final int facetAlpha = Math.round(246f * opacity);
        drawFacet(canvas, 0f, -ry, -rx, 0f, midX, midY, topLeftCol, facetAlpha);
        drawFacet(canvas, 0f, -ry, midX, midY, rx, 0f, topRightCol, facetAlpha);
        drawFacet(canvas, -rx, 0f, 0f, ry, midX, midY, botLeftCol, facetAlpha);
        drawFacet(canvas, midX, midY, 0f, ry, rx, 0f, botRightCol, facetAlpha);

        // 3. Crisp specular crystal outline & inner ridge lines
        mFxPaint.setStyle(Paint.Style.STROKE);
        mFxPaint.setShader(null);
        mFxPaint.setStrokeJoin(Paint.Join.ROUND);
        mFxPaint.setStrokeCap(Paint.Cap.ROUND);
        mFxPaint.setColor(0xffffffff);

        mFacetPath.reset();
        mFacetPath.moveTo(0f, -ry);
        mFacetPath.lineTo(-rx, 0f);
        mFacetPath.lineTo(0f, ry);
        mFacetPath.lineTo(rx, 0f);
        mFacetPath.close();
        mFxPaint.setStrokeWidth(0.95f * mDensity);
        mFxPaint.setAlpha(Math.round(220f * opacity));
        canvas.drawPath(mFacetPath, mFxPaint);

        mFxPaint.setStrokeWidth(0.75f * mDensity);
        mFxPaint.setAlpha(Math.round(185f * opacity));
        canvas.drawLine(0f, -ry, midX, midY, mFxPaint);
        canvas.drawLine(midX, midY, 0f, ry, mFxPaint);
        canvas.drawLine(-rx, 0f, midX, midY, mFxPaint);
        canvas.drawLine(midX, midY, rx, 0f, mFxPaint);

        // 4. Delicate twinkling 4-point specular glint on upper facet
        final float glintStrength = 0.45f + 0.55f * absCos;
        final float gx = -rx * 0.30f;
        final float gy = -ry * 0.40f;
        final float gl = r * 0.34f * glintStrength;
        mFxPaint.setStrokeWidth(0.85f * mDensity);
        mFxPaint.setAlpha(Math.round(235f * opacity * glintStrength));
        canvas.drawLine(gx - gl, gy, gx + gl, gy, mFxPaint);
        canvas.drawLine(gx, gy - gl, gx, gy + gl, mFxPaint);

        canvas.restoreToCount(save);
    }

    private void drawFacet(Canvas canvas, float x0, float y0, float x1, float y1,
            float x2, float y2, int color, int alpha) {
        mFacetPath.reset();
        mFacetPath.moveTo(x0, y0);
        mFacetPath.lineTo(x1, y1);
        mFacetPath.lineTo(x2, y2);
        mFacetPath.close();
        mFxPaint.setStyle(Paint.Style.FILL);
        mFxPaint.setShader(null);
        mFxPaint.setColor(color);
        mFxPaint.setAlpha(alpha);
        canvas.drawPath(mFacetPath, mFxPaint);
    }

    private static int selectWalkFrame(float cyclePhase) {
        final int idx = (int) (cyclePhase * 6f);
        return idx >= 6 ? 5 : (idx < 0 ? 0 : idx);
    }

    private float computeTileHeightPx() {
        final float charHeightDp = mCompactMode ? CHAR_COMPACT_HEIGHT_DP : CHAR_HEIGHT_DP;
        return (charHeightDp * mDensity) / TILE_CHARACTER_RATIO;
    }

    private float computeFootY(Rect bounds) {
        final float marginDp = mCompactMode ? FOOT_COMPACT_MARGIN_DP : FOOT_MARGIN_DP;
        final float target = bounds.bottom - marginDp * mDensity;
        // Guard on shorter split-screen windows so feet stay nicely in lower third.
        return Math.max(bounds.top + bounds.height() * 0.84f, target);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    @Override
    public void setAlpha(int alpha) {
        if (mAlpha != alpha) {
            mAlpha = alpha;
            invalidateSelf();
        }
    }

    @Override
    public int getAlpha() {
        return mAlpha;
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter filter) {
        mBgPaint.setColorFilter(filter);
        mSpritePaint.setColorFilter(filter);
        mReflectionPaint.setColorFilter(filter);
        mFxPaint.setColorFilter(filter);
        mAuraPaint.setColorFilter(filter);
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return mAlpha == 255 && mBgPaint.getColorFilter() == null
                ? PixelFormat.OPAQUE : PixelFormat.TRANSLUCENT;
    }
}
