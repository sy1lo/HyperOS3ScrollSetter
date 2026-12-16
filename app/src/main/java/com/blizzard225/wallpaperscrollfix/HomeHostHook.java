package com.blizzard225.wallpaperscrollfix;

import android.app.WallpaperManager;
import android.os.IBinder;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;

/**
 * Dispatches MiuiHome horizontal wallpaper offset updates directly on the UI thread instead of
 * hopping through {@code BackgroundThread.post(...)} for a {@code oneway} Binder IPC.
 *
 * <p>MiuiHome already invokes a {@code oneway} {@code IWindowSession.setWallpaperPosition} call via
 * {@link WallpaperManager#setWallpaperOffsets(IBinder, float, float)}; queuing it on a background
 * pool occasionally misses a vsync commit window and introduces stale field reads under rapid swiping.
 */
final class HomeHostHook {
    private static final String TAG = "HomeHostHook";
    private static final AtomicBoolean LOGGED_ACTIVE = new AtomicBoolean();
    private static final AtomicBoolean REPORTED_FAILURE = new AtomicBoolean();

    private static Field fLauncher;
    private static Field fWallpaperManager;
    private static Field fWpStepX;
    private static Field fWpStepY;
    private static Field fWpOffsetX;
    private static Field fWpOffsetY;
    private static Method mGetDesktopWallpaperManager;
    private static Method mCanWallpaperScrolled;

    private HomeHostHook() {
    }

    static void install(ClassLoader loader) {
        try {
            Class<?> draglayerClass = XH.findClass("com.miui.home.launcher.SuperDraglayer", loader);
            Method updateWallpaperOffset = XH.findMethodExact(draglayerClass, "updateWallpaperOffset");

            Class<?> baseLauncherClass = XH.findClass("com.miui.home.launcher.BaseLauncher", loader);
            Class<?> dwmClass = XH.findClass(
                    "com.miui.home.launcher.wallpaper.DesktopWallpaperManager", loader);

            fLauncher = findField(draglayerClass, "mLauncher");
            fWallpaperManager = findField(draglayerClass, "mWallpaperManager");
            fWpStepX = findField(draglayerClass, "mWpStepX");
            fWpStepY = findField(draglayerClass, "mWpStepY");
            fWpOffsetX = findField(draglayerClass, "mWpOffsetX");
            fWpOffsetY = findField(draglayerClass, "mWpOffsetY");

            mGetDesktopWallpaperManager = XH.findMethodExact(
                    baseLauncherClass, "getDesktopWallpaperManager");
            mCanWallpaperScrolled = XH.findMethodExact(dwmClass, "canWallpaperScrolled");

            if (fLauncher == null || fWallpaperManager == null || fWpStepX == null
                    || fWpStepY == null || fWpOffsetX == null || fWpOffsetY == null) {
                MainHook.log(TAG + ": required SuperDraglayer fields missing, skipping hook");
                return;
            }

            MainHook.xposed().hook(updateWallpaperOffset).intercept(HomeHostHook::onUpdateOffset);
            MainHook.log(TAG + ": installed");
        } catch (Throwable failure) {
            MainHook.log(TAG + ": install failed: " + failure);
        }
    }

    private static Object onUpdateOffset(XposedInterface.Chain chain) throws Throwable {
        try {
            Object self = chain.getThisObject();
            if (!(self instanceof View)) {
                return chain.proceed();
            }
            Object launcher = fLauncher.get(self);
            Object dwm = launcher != null ? mGetDesktopWallpaperManager.invoke(launcher) : null;
            if (dwm == null || !Boolean.TRUE.equals(mCanWallpaperScrolled.invoke(dwm))) {
                return null;
            }

            IBinder token = ((View) self).getWindowToken();
            if (token == null) {
                // Keep MiuiHome's built-in 50ms OffsetUpdater retry path while unattached.
                return chain.proceed();
            }

            Object wmObj = fWallpaperManager.get(self);
            if (!(wmObj instanceof WallpaperManager)) {
                return chain.proceed();
            }

            WallpaperManager wm = (WallpaperManager) wmObj;
            wm.setWallpaperOffsetSteps(fWpStepX.getFloat(self), fWpStepY.getFloat(self));
            wm.setWallpaperOffsets(token, fWpOffsetX.getFloat(self), fWpOffsetY.getFloat(self));
            if (LOGGED_ACTIVE.compareAndSet(false, true)) {
                MainHook.log(TAG + ": dispatching wallpaper offsets synchronously on UI thread");
            }
            return null;
        } catch (Throwable failure) {
            if (REPORTED_FAILURE.compareAndSet(false, true)) {
                MainHook.log(TAG + ": fallback to original after error: " + failure);
            }
            return chain.proceed();
        }
    }

    private static Field findField(Class<?> type, String name) {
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
}
