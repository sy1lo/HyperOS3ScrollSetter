package com.blizzard225.wallpaperscrollfix;

import android.graphics.Point;
import android.os.Build;
import android.view.SurfaceControl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;

/**
 * Synchronizes wallpaper surface position commits inside {@code system_server} to the active
 * display's vsync pipeline so ultra-wide wallpapers land on the exact same {@code SurfaceFlinger}
 * commit frame as {@code Launcher} buffers.
 *
 * <p>Calling an untimelined {@code Transaction.apply()} inside {@code setWallpaperOffset} (or
 * deferring to {@code android.anim}) leaves the wallpaper 1-2 frames ahead of {@code Launcher}'s
 * {@code BLASTBufferQueue} and causes alternating 0-update / 2-update jumps whenever binder arrival
 * crosses a {@code SurfaceFlinger::commit} boundary. Stamping {@code setDesiredPresentTimeNanos} to
 * match {@code Launcher}'s presentation timeline eliminates both phase drift and commit-boundary
 * bounces.
 */
final class WallpaperOffsetSmoothFix {
    private static final String TAG = "WallpaperOffsetSmoothFix";
    private static final float SCALE_EPSILON = 0.001f;
    private static final long DEFAULT_PERIOD_NS = 8_333_333L;
    private static final long EXPECTED_ARRIVAL_OFFSET_NS = 2_300_000L;
    private static final long SNAP_CENTER_NS = 2_700_000L;
    private static final AtomicBoolean LOGGED_ACTIVE = new AtomicBoolean();
    private static final AtomicBoolean REPORTED_FAILURE = new AtomicBoolean();
    private static final Object PHASE_LOCK = new Object();

    private static Method updateSurfacePosition;
    private static Method isGoneForLayout;
    private static Method hasLeash;
    private static Method getShown;
    private static Method isLayoutDeferred;
    private static Method isFrameSizeChangeReported;
    private static Method surfaceInsetsChanging;
    private static Method getDisplayContent;
    private static Method getDisplayInfo;
    private static Method setDesiredPresentTimeNanos;
    private static Method applyAsyncUnsafe;

    private static Field fIsWallpaper;
    private static Field fWallpaperScale;
    private static Field fSurfaceControl;
    private static Field fIsSurfacePositionPaused;
    private static Field fSurfaceAnimator;
    private static Field fWinAnimator;
    private static Field fWmService;
    private static Field fWindowPlacerLocked;
    private static Field fWindowFrames;
    private static Field fSurfaceResized;
    private static Field fLastSurfacePosition;
    private static Field fRenderFrameRate;
    private static Field fAppVsyncOffsetNanos;
    private static Field fPresentationDeadlineNanos;

    private static long anchorNs;
    private static long lastApplyNs;
    private static long lastK;
    private static int swipeCount;

    private WallpaperOffsetSmoothFix() {
    }

    static void install(ClassLoader loader) {
        try {
            Class<?> winStateClass = XH.findClass("com.android.server.wm.WindowState", loader);
            Method setWallpaperOffset = XH.findMethodExact(
                    winStateClass, "setWallpaperOffset", int.class, int.class, float.class);

            updateSurfacePosition = XH.findMethodExact(
                    winStateClass, "updateSurfacePosition", SurfaceControl.Transaction.class);
            isGoneForLayout = findMethodDeep(winStateClass, "isGoneForLayout");
            surfaceInsetsChanging = findMethodDeep(winStateClass, "surfaceInsetsChanging");
            getDisplayContent = findMethodDeep(winStateClass, "getDisplayContent");

            fIsWallpaper = findFieldDeep(winStateClass, "mIsWallpaper");
            fWallpaperScale = findFieldDeep(winStateClass, "mWallpaperScale");
            fSurfaceControl = findFieldDeep(winStateClass, "mSurfaceControl");
            fIsSurfacePositionPaused = findFieldDeep(winStateClass, "mIsSurfacePositionPaused");
            fSurfaceAnimator = findFieldDeep(winStateClass, "mSurfaceAnimator");
            fWinAnimator = findFieldDeep(winStateClass, "mWinAnimator");
            fWmService = findFieldDeep(winStateClass, "mWmService");
            fWindowFrames = findFieldDeep(winStateClass, "mWindowFrames");
            fSurfaceResized = findFieldDeep(winStateClass, "mSurfaceResized");
            fLastSurfacePosition = findFieldDeep(winStateClass, "mLastSurfacePosition");

            Class<?> surfaceAnimatorClass =
                    XH.findClass("com.android.server.wm.SurfaceAnimator", loader);
            hasLeash = findMethodDeep(surfaceAnimatorClass, "hasLeash");

            Class<?> winAnimatorClass =
                    XH.findClass("com.android.server.wm.WindowStateAnimator", loader);
            getShown = findMethodDeep(winAnimatorClass, "getShown");

            Class<?> placerClass =
                    XH.findClass("com.android.server.wm.WindowSurfacePlacer", loader);
            isLayoutDeferred = findMethodDeep(placerClass, "isLayoutDeferred");

            Class<?> wmClass = XH.findClass("com.android.server.wm.WindowManagerService", loader);
            fWindowPlacerLocked = findFieldDeep(wmClass, "mWindowPlacerLocked");

            Class<?> displayContentClass =
                    XH.findClass("com.android.server.wm.DisplayContent", loader);
            getDisplayInfo = findMethodDeep(displayContentClass, "getDisplayInfo");

            Class<?> displayInfoClass = Class.forName("android.view.DisplayInfo", false, loader);
            fRenderFrameRate = findFieldDeep(displayInfoClass, "renderFrameRate");
            fAppVsyncOffsetNanos = findFieldDeep(displayInfoClass, "appVsyncOffsetNanos");
            fPresentationDeadlineNanos =
                    findFieldDeep(displayInfoClass, "presentationDeadlineNanos");

            Class<?> framesClass = XH.findClass("com.android.server.wm.WindowFrames", loader);
            isFrameSizeChangeReported = findMethodDeep(framesClass, "isFrameSizeChangeReported");

            setDesiredPresentTimeNanos = XH.findMethodExactIfExists(
                    SurfaceControl.Transaction.class, "setDesiredPresentTimeNanos", long.class);
            applyAsyncUnsafe = XH.findMethodExactIfExists(
                    SurfaceControl.Transaction.class, "applyAsyncUnsafe");

            MainHook.xposed().hook(setWallpaperOffset).intercept(WallpaperOffsetSmoothFix::onSetOffset);
            MainHook.log(TAG + ": installed (desiredPresentTime="
                    + (setDesiredPresentTimeNanos != null)
                    + ", applyAsync=" + (applyAsyncUnsafe != null) + ")");
        } catch (Throwable failure) {
            MainHook.log(TAG + ": install failed: " + failure);
        }
    }

    private static Object onSetOffset(XposedInterface.Chain chain) throws Throwable {
        Object result = chain.proceed();
        if (!(result instanceof Boolean) || !((Boolean) result)) {
            return result;
        }
        try {
            Object win = chain.getThisObject();
            if (win == null || !isReadyForImmediateApply(win, (Float) chain.getArg(2))) {
                return result;
            }
            applySyncedPosition(win);
        } catch (Throwable failure) {
            if (REPORTED_FAILURE.compareAndSet(false, true)) {
                MainHook.log(TAG + ": immediate apply skipped after error: " + failure);
            }
        }
        return result;
    }

    private static boolean isReadyForImmediateApply(Object win, float argScale) throws Throwable {
        if (fIsWallpaper != null && !fIsWallpaper.getBoolean(win)) {
            return false;
        }
        float scale = fWallpaperScale != null ? fWallpaperScale.getFloat(win) : argScale;
        if (Math.abs(scale - 1.0f) >= SCALE_EPSILON) {
            return false;
        }
        Object scObj = fSurfaceControl != null ? fSurfaceControl.get(win) : null;
        if (!(scObj instanceof SurfaceControl) || !((SurfaceControl) scObj).isValid()) {
            return false;
        }
        if (fIsSurfacePositionPaused != null && fIsSurfacePositionPaused.getBoolean(win)) {
            return false;
        }
        if (fSurfaceResized != null && fSurfaceResized.getBoolean(win)) {
            return false;
        }
        if (isFrameSizeChanged(win)) {
            return false;
        }
        Object animator = fSurfaceAnimator != null ? fSurfaceAnimator.get(win) : null;
        if (animator != null && hasLeash != null && Boolean.TRUE.equals(hasLeash.invoke(animator))) {
            return false;
        }
        Object winAnimator = fWinAnimator != null ? fWinAnimator.get(win) : null;
        if (winAnimator == null || getShown == null || !Boolean.TRUE.equals(getShown.invoke(winAnimator))) {
            return false;
        }
        if (isLayoutDeferred != null && fWmService != null && fWindowPlacerLocked != null) {
            Object wm = fWmService.get(win);
            Object placer = wm != null ? fWindowPlacerLocked.get(wm) : null;
            if (placer != null && Boolean.TRUE.equals(isLayoutDeferred.invoke(placer))) {
                return false;
            }
        }
        return isGoneForLayout == null || !Boolean.TRUE.equals(isGoneForLayout.invoke(win));
    }

    private static boolean isFrameSizeChanged(Object win) throws Throwable {
        if (surfaceInsetsChanging != null
                && Boolean.TRUE.equals(surfaceInsetsChanging.invoke(win))) {
            return true;
        }
        if (fWindowFrames != null && isFrameSizeChangeReported != null) {
            Object frames = fWindowFrames.get(win);
            return frames != null && Boolean.TRUE.equals(isFrameSizeChangeReported.invoke(frames));
        }
        return false;
    }

    private static void applySyncedPosition(Object win) throws Throwable {
        Point lastPos = fLastSurfacePosition != null
                ? (Point) fLastSurfacePosition.get(win)
                : null;
        int prevX = lastPos != null ? lastPos.x : Integer.MIN_VALUE;
        int prevY = lastPos != null ? lastPos.y : Integer.MIN_VALUE;

        SurfaceControl.Transaction tx = new SurfaceControl.Transaction();
        try {
            updateSurfacePosition.invoke(win, tx);
            if (lastPos == null || lastPos.x != prevX || lastPos.y != prevY) {
                if (setDesiredPresentTimeNanos != null) {
                    long desiredNs = computeDesiredPresentTimeNanos(win, System.nanoTime());
                    setDesiredPresentTimeNanos.invoke(tx, desiredNs);
                }
                if (applyAsyncUnsafe != null) {
                    applyAsyncUnsafe.invoke(tx);
                } else {
                    tx.apply();
                }
                if (LOGGED_ACTIVE.compareAndSet(false, true)) {
                    MainHook.log(TAG + ": applying vsync-aligned wallpaper offset");
                }
            }
        } finally {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                tx.close();
            }
        }
    }

    private static long computeDesiredPresentTimeNanos(Object win, long nowNs) {
        long periodNs = DEFAULT_PERIOD_NS;
        long appVsyncOffsetNs = 3_100_000L;
        long presDeadlineNs = 11_300_000L;

        try {
            if (getDisplayContent != null && getDisplayInfo != null) {
                Object dc = getDisplayContent.invoke(win);
                Object di = dc != null ? getDisplayInfo.invoke(dc) : null;
                if (di != null) {
                    float fps = fRenderFrameRate != null ? fRenderFrameRate.getFloat(di) : 120.0f;
                    if (fps >= 24.0f && fps <= 240.0f) {
                        periodNs = Math.round(1_000_000_000.0 / fps);
                    }
                    if (fAppVsyncOffsetNanos != null) {
                        long v = fAppVsyncOffsetNanos.getLong(di);
                        if (v >= 0L && v < periodNs * 3L) {
                            appVsyncOffsetNs = v;
                        }
                    }
                    if (fPresentationDeadlineNanos != null) {
                        long d = fPresentationDeadlineNanos.getLong(di);
                        if (d > 0L && d < periodNs * 4L) {
                            presDeadlineNs = d;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall back to default 120Hz display timings.
        }

        // High-refresh pipelines (90/120Hz) keep appWorkDuration > 1 period + 1 triple-buffer step,
        // so Launcher presents at appVsyncOffset + 2*period + sfWorkDuration (~29.6ms at 120Hz).
        // Bias slightly earlier (-0.25*period) so both strict (D <= e) and windowed (D <= e + P/2)
        // SurfaceFlinger checks latch on the exact Launcher commit frame.
        long sfWorkNs = Math.max(periodNs, presDeadlineNs - 1_500_000L);
        long appPipePeriods = periodNs < 13_000_000L ? 2L : 1L;
        long desiredOffsetNs = appVsyncOffsetNs + appPipePeriods * periodNs + sfWorkNs - (periodNs / 4L);

        synchronized (PHASE_LOCK) {
            long idleGapNs = Math.max(40_000_000L, 4L * periodNs);
            if (lastApplyNs == 0L || (nowNs - lastApplyNs) > idleGapNs) {
                anchorNs = nowNs - EXPECTED_ARRIVAL_OFFSET_NS;
                lastK = 0L;
                swipeCount = 1;
            } else if (swipeCount == 1 && (nowNs - lastApplyNs) < (periodNs * 6L) / 10L) {
                // Re-anchor cleanly if touch-down triggered a Choreographer resync pair.
                anchorNs = nowNs - EXPECTED_ARRIVAL_OFFSET_NS;
                lastK = 0L;
                swipeCount = 2;
            } else {
                long k = Math.round((double) (nowNs - anchorNs - SNAP_CENTER_NS) / periodNs);
                if (k < lastK) {
                    k = lastK;
                }
                long latNs = nowNs - (anchorNs + k * periodNs);
                if (latNs < 1_500_000L) {
                    anchorNs += Math.max(-400_000L, (latNs - 1_500_000L) / 4L);
                } else if (latNs <= 3_500_000L) {
                    long nudge = (latNs - EXPECTED_ARRIVAL_OFFSET_NS) / 16L;
                    anchorNs += Math.max(-100_000L, Math.min(100_000L, nudge));
                }
                lastK = k;
                swipeCount++;
            }
            lastApplyNs = nowNs;
            return anchorNs + lastK * periodNs + desiredOffsetNs;
        }
    }

    private static Field findFieldDeep(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                // Walk superclass chain.
            }
        }
        return null;
    }

    private static Method findMethodDeep(Class<?> type, String name, Class<?>... params) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // Walk superclass chain.
            }
        }
        return null;
    }
}
