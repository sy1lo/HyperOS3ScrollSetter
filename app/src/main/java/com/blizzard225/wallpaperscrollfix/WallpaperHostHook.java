package com.blizzard225.wallpaperscrollfix;

import android.content.Context;
import android.graphics.Rect;
import android.opengl.GLES20;
import android.os.Build;
import android.util.Size;
import android.view.WindowManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;

/**
 * com.miui.miwallpaper（壁纸 APP）宿主 Hook：
 *   OS3 分支——阻止强制关闭随屏滚动 + 防压暗 + 锁屏跟随滚动；
 *   OS4 分支——随屏滚动保活 + reportSurfaceSize 去钳制 + 防压暗 + 强制动态效果。
 *
 * 现代 API（102）：hook 走 {@code hook(Executable).intercept(Hooker)} 拦截器链——
 *   旧 beforeHookedMethod → proceed() 之前改参用 chain.proceed(newArgs)；
 *   旧 afterHookedMethod → proceed() 之后处理其返回值；
 *   旧 XC_MethodReplacement → 不调 proceed 直接返回；
 *   旧 XposedBridge.invokeOriginalMethod → chain.proceed()。
 */
class WallpaperHostHook {

    private static final String WALLPAPER_CTRL_CLASS =
            "com.miui.miwallpaper.manager.WallpaperServiceController";
    private static volatile float sLastDesktopXOffset = 0f;
    private static volatile boolean sLoggedScalePivot = false;
    private static volatile long sPreUnlockElapsedMs = 0L;
    private static volatile boolean sInPreUnlockCall = false;
    private static volatile boolean sPreUnlockAlphaFinished = false;
    private static volatile boolean sRemoteCbPending = false;

    private WallpaperHostHook() {
    }

    // ================================================================
    // com.miui.miwallpaper：阻止 OS3 强制关闭随屏滚动
    // ================================================================
    static void hookWallpaperPkg(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        MainHook.log("hooked into " + MainHook.WALLPAPER_PKG);

        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.miui.miwallpaper.utils.SystemBuildUtil", cl),
                    "isOs3AtLeast");
            xp.hook(m).intercept(chain -> false);
            MainHook.log("Hook isOs3AtLeast OK");
        } catch (Throwable t) {
            MainHook.logError("Hook isOs3AtLeast failed", t);
        }

        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.miui.miwallpaper.manager.MiuiWallpaperManager", cl),
                    "checkWallpaperScroll", Context.class);
            xp.hook(m).intercept(chain -> null);
            MainHook.log("Hook checkWallpaperScroll OK");
        } catch (Throwable t) {
            MainHook.logError("Hook checkWallpaperScroll failed", t);
        }

        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.miui.miwallpaper.MiWallpaperApplication", cl),
                    "onCreate");
            xp.hook(m).intercept(chain -> {
                Context context = (Context) chain.getThisObject();
                chain.proceed();
                android.provider.Settings.Secure.putInt(
                        context.getContentResolver(), MainHook.SCROLL_KEY, 1);
                MainHook.registerScrollObserver(context);
                MainHook.log("onCreate: forced scroll=1, forceEffect="
                        + MainHook.sForceEffectEnabled);
                return null;
            });
            MainHook.log("Hook MiWallpaperApplication.onCreate OK");
        } catch (Throwable t) {
            MainHook.logError("Hook MiWallpaperApplication.onCreate failed", t);
        }

        // 壁纸压暗 hook（1.9.0 起常开，无开关）：阻止 getIsDarkWallpaperColor 返回 true，
        // 使 shader 的 uDarken=0，transformColor 压暗失效，壁纸保持原色。
        try {
            Method m = XH.findMethodExact(
                    XH.findClass(WALLPAPER_CTRL_CLASS, cl),
                    "getIsDarkWallpaperColor", int.class);
            xp.hook(m).intercept(chain -> false);
            MainHook.log("Hook getIsDarkWallpaperColor OK");
        } catch (Throwable t) {
            MainHook.logError("Hook getIsDarkWallpaperColor failed", t);
        }

        // 壁纸压暗 hook：阻止 getWallpaperIsDark 返回 true
        try {
            Method m = XH.findMethodExact(
                    XH.findClass(WALLPAPER_CTRL_CLASS, cl),
                    "getWallpaperIsDark", int.class);
            xp.hook(m).intercept(chain -> false);
            MainHook.log("Hook getWallpaperIsDark OK");
        } catch (Throwable t) {
            MainHook.logError("Hook getWallpaperIsDark failed", t);
        }

        // 壁纸压暗 hook：AnimImageGLProgram.updateMaskLayerStatus(boolean, boolean)
        // 桌面/锁屏渲染都汇聚到这里，强制两参为 false（uDarken=0, uDarkMode=0），
        // 使 shader 恒走 fragColor = rgba 输出原色，一次 hook 全覆盖。
        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.miui.miwallpaper.opengl.ordinary.AnimImageGLProgram", cl),
                    "updateMaskLayerStatus", boolean.class, boolean.class);
            xp.hook(m).intercept(chain -> chain.proceed(new Object[]{false, false}));
            MainHook.log("Hook AnimImageGLProgram.updateMaskLayerStatus OK");
        } catch (Throwable t) {
            MainHook.logError("Hook AnimImageGLProgram.updateMaskLayerStatus failed", t);
        }

        // 强制桌面壁纸在锁屏上可见，使同图壁纸时锁屏跟随桌面滚动
        try {
            Method m = XH.findMethodExact(
                    XH.findClass(WALLPAPER_CTRL_CLASS, cl),
                    "setDesktopWallpaperShowWhenLocked", boolean.class);
            xp.hook(m).intercept(chain -> {
                boolean original = (Boolean) chain.getArg(0);
                if (!original) {
                    return chain.proceed(new Object[]{true});
                }
                return chain.proceed();
            });
            MainHook.log("Hook setDesktopWallpaperShowWhenLocked OK");
        } catch (Throwable t) {
            MainHook.logError("Hook setDesktopWallpaperShowWhenLocked failed", t);
        }

        // Allow our own lockscreen depth apply (effectId=20000) past packageSupportDepth whitelist
        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.miui.miwallpaper.utils.EffectUtils", cl),
                    "packageSupportDepth", String.class);
            xp.hook(m).intercept(chain -> {
                String pkg = (String) chain.getArg(0);
                if (LockscreenDepthApplier.sPendingDepthApply
                        || MainHook.WALLPAPER_PKG.equals(pkg)
                        || MainHook.SETTER_PKG.equals(pkg)) {
                    return true;
                }
                return chain.proceed();
            });
            MainHook.log("Hook EffectUtils.packageSupportDepth OK");
        } catch (Throwable t) {
            MainHook.logError("Hook EffectUtils.packageSupportDepth failed", t);
        }

        // Re-enable desktop unlock scale animation even when scroll-with-screen is on
        try {
            Method m = XH.findMethodExact(
                    XH.findClass(
                            "com.miui.miwallpaper.wallpaperservice.impl.desktop.DesktopImageEngineImpl",
                            cl),
                    "noNeedScaleAnim");
            xp.hook(m).intercept(chain -> false);
            MainHook.log("Hook DesktopImageEngineImpl.noNeedScaleAnim OK");
        } catch (Throwable t) {
            MainHook.logError("Hook DesktopImageEngineImpl.noNeedScaleAnim failed", t);
        }

        hookDesktopUnlockScalePivot(cl);
        hookFastLitUnlockReveal(cl);
        hookPreKickLitUnlock(cl);
        hookDesktopEglKeepAlive(cl);
    }

    /**
     * Keep DesktopImageEngineImpl's EGL context/surface and 5120x2772 texture/buffers alive
     * across screen locks (skips the 1s idle scheduleFinishRendering teardown). Eliminates
     * the 50-80ms recreate + texture re-upload + GraphicBuffer reallocation stall on unlock;
     * onWallpaperRedraw / onSurfaceRedrawNeeded / onEngineDestroyed still release EGL normally.
     */
    private static void hookDesktopEglKeepAlive(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        try {
            Class<?> baseEngine = XH.findClass(
                    "com.miui.miwallpaper.wallpaperservice.impl.ImageEngineImpl", cl);
            Class<?> desktopEngine = XH.findClass(
                    "com.miui.miwallpaper.wallpaperservice.impl.desktop.DesktopImageEngineImpl",
                    cl);
            Method mSchedule = XH.findMethodExact(
                    baseEngine, "scheduleFinishRendering", boolean.class);
            final boolean[] logged = {false};
            xp.hook(mSchedule).intercept(chain -> {
                if (desktopEngine.isInstance(chain.getThisObject())) {
                    if (!logged[0]) {
                        logged[0] = true;
                        MainHook.log("[DesktopEglKeepAlive]: kept desktop EGL across idle/lock");
                    }
                    return null;
                }
                return chain.proceed();
            });
            MainHook.log("Hook DesktopEglKeepAlive OK");
        } catch (Throwable t) {
            MainHook.logError("Hook DesktopEglKeepAlive failed", t);
        }
    }

    /**
     * On lit-screen unlock, ImageWallpaper becomes visible (+3~11ms after biometric auth,
     * ~20-30ms before Launcher.onResume), but SystemUI delays hideKeyguardWallpaper until
     * onTransitionReady (+41~58ms). Pre-kick hideKeyguardWallpaper(true, 1) as soon as
     * ImageWallpaper turns visible while keyguard is locked and screen is on, then suppress
     * the duplicate system call so scale/blur/fade never restart.
     */
    private static void hookPreKickLitUnlock(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        try {
            Class<?> wscCls = XH.findClass(WALLPAPER_CTRL_CLASS, cl);
            Method mGetInstance = XH.findMethodExact(wscCls, "getInstance");
            Method mIsLocked = XH.findMethodExact(wscCls, "isKeyguardLocked");
            Method mIsScreenOn = XH.findMethodExact(wscCls, "isScreenOn");
            Method mHide = XH.findMethodExact(wscCls, "hideKeyguardWallpaper",
                    boolean.class, int.class);
            Method mShow = XH.findMethodExact(wscCls, "showKeyguardWallpaper",
                    boolean.class, int.class);
            Method mRemoteDone = XH.findMethodExact(wscCls, "onRemoteAnimationFinished");

            Class<?> engineCls = XH.findClass(
                    "com.miui.miwallpaper.wallpaperservice.UniversalWallpaper$UniversalEngine", cl);
            Field fEngineService = findFieldRecursive(engineCls, "mEngineService");
            Method mOnVis = XH.findMethodExact(engineCls, "onVisibilityChanged", boolean.class);
            final String desktopEngineName =
                    "com.miui.miwallpaper.wallpaperservice.impl.desktop.DesktopImageEngineImpl";

            xp.hook(mOnVis).intercept(chain -> {
                Object ret = chain.proceed();
                try {
                    boolean visible = (Boolean) chain.getArg(0);
                    if (!visible) {
                        return ret;
                    }
                    Object svc = fEngineService.get(chain.getThisObject());
                    if (svc == null || !desktopEngineName.equals(svc.getClass().getName())) {
                        return ret;
                    }
                    Object wsc = mGetInstance.invoke(null);
                    if (wsc == null) {
                        return ret;
                    }
                    boolean locked = Boolean.TRUE.equals(mIsLocked.invoke(wsc));
                    boolean screenOn = Boolean.TRUE.equals(mIsScreenOn.invoke(wsc));
                    if (!locked || !screenOn) {
                        return ret;
                    }
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (sPreUnlockElapsedMs != 0L && now - sPreUnlockElapsedMs < 350L) {
                        return ret;
                    }
                    sPreUnlockElapsedMs = now;
                    sPreUnlockAlphaFinished = false;
                    sRemoteCbPending = false;
                    sInPreUnlockCall = true;
                    try {
                        MainHook.log("[PreUnlock]: kick hideKeyguardWallpaper(true, 1) on vis=true");
                        mHide.invoke(wsc, Boolean.TRUE, 1);
                    } finally {
                        sInPreUnlockCall = false;
                    }
                } catch (Throwable t) {
                    MainHook.logError("[PreUnlock]: onVisibilityChanged kick failed", t);
                }
                return ret;
            });

            xp.hook(mHide).intercept(chain -> {
                try {
                    if (!sInPreUnlockCall) {
                        boolean anim = (Boolean) chain.getArg(0);
                        int mode = (Integer) chain.getArg(1);
                        long preTs = sPreUnlockElapsedMs;
                        long now = android.os.SystemClock.elapsedRealtime();
                        if (anim && mode == 1 && preTs != 0L && now - preTs < 350L) {
                            if (sPreUnlockAlphaFinished) {
                                sPreUnlockElapsedMs = 0L;
                                sPreUnlockAlphaFinished = false;
                                sRemoteCbPending = false;
                                MainHook.log("[PreUnlock]: late dup -> onRemoteAnimationFinished");
                                mRemoteDone.invoke(chain.getThisObject());
                            } else {
                                sRemoteCbPending = true;
                                MainHook.log("[PreUnlock]: suppressed dup hideKeyguardWallpaper dt="
                                        + (now - preTs) + "ms");
                            }
                            return null;
                        }
                        sPreUnlockElapsedMs = 0L;
                        sPreUnlockAlphaFinished = false;
                        sRemoteCbPending = false;
                    }
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            });

            xp.hook(mShow).intercept(chain -> {
                sPreUnlockElapsedMs = 0L;
                sPreUnlockAlphaFinished = false;
                sRemoteCbPending = false;
                return chain.proceed();
            });

            Class<?> animCls = XH.findClass(
                    "com.miui.miwallpaper.animation.KeyguardUnlockIAnimationRenderer", cl);
            Method mAnimEnd = XH.findMethodExact(animCls, "onAnimationEndOrCancel");
            xp.hook(mAnimEnd).intercept(chain -> {
                if (sPreUnlockElapsedMs != 0L && !sRemoteCbPending) {
                    sPreUnlockAlphaFinished = true;
                }
                return chain.proceed();
            });
            MainHook.log("Hook PreKickLitUnlock OK");
        } catch (Throwable t) {
            MainHook.logError("Hook PreKickLitUnlock failed", t);
        }
    }

    /**
     * On lit-screen unlock with different lock/desktop wallpapers (e.g. lock pool),
     * KeyguardUnlockIAnimationRenderer fades the keyguard wallpaper out over 280/350ms
     * after Launcher has already started, hiding the start of the desktop unlock zoom.
     * Speed up only the mode=1 alpha fade so the desktop wallpaper reveals promptly.
     */
    private static void hookFastLitUnlockReveal(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        try {
            Class<?> animCls = XH.findClass(
                    "com.miui.miwallpaper.animation.KeyguardUnlockIAnimationRenderer", cl);
            Field fAlphaDuration = findFieldRecursive(animCls, "mAlphaDuration");
            Field fAlphaAnimator = findFieldRecursive(animCls, "mAlphaAnimator");
            final int targetDurationMs = 110;
            final android.view.animation.DecelerateInterpolator fastOut =
                    new android.view.animation.DecelerateInterpolator(2.0f);
            Method mUpdateDur = XH.findMethodExact(animCls, "updateAlphaAnimationDuration");
            xp.hook(mUpdateDur).intercept(chain -> {
                Object ret = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    fAlphaDuration.setInt(self, targetDurationMs);
                    Object animator = fAlphaAnimator.get(self);
                    if (animator instanceof android.animation.ValueAnimator) {
                        ((android.animation.ValueAnimator) animator).setInterpolator(fastOut);
                    }
                    MainHook.log("[UnlockReveal]: mode=1 alphaDuration=" + targetDurationMs + "ms");
                } catch (Throwable ignored) {
                }
                return ret;
            });
            MainHook.log("Hook KeyguardUnlockIAnimationRenderer.updateAlphaAnimationDuration OK");
        } catch (Throwable t) {
            MainHook.logError(
                    "Hook KeyguardUnlockIAnimationRenderer.updateAlphaAnimationDuration failed", t);
        }
    }

    /**
     * Keep unlock scale animation anchored at the current visible screen center instead of
     * the full super-wide surface center (prevents sideways slide on 3-page wallpapers).
     */
    private static void hookDesktopUnlockScalePivot(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        try {
            Method onOffsets = XH.findMethodExact(
                    XH.findClass(
                            "com.miui.miwallpaper.wallpaperservice.impl.desktop.DesktopImageEngineImpl",
                            cl),
                    "onOffsetsChanged",
                    float.class, float.class, float.class, float.class, int.class, int.class);
            xp.hook(onOffsets).intercept(chain -> {
                float xOffset = (Float) chain.getArg(0);
                if (Float.isFinite(xOffset)) {
                    sLastDesktopXOffset = Math.max(0f, Math.min(1f, xOffset));
                }
                return chain.proceed();
            });
            MainHook.log("Hook DesktopImageEngineImpl.onOffsetsChanged OK");
        } catch (Throwable t) {
            MainHook.logError("Hook DesktopImageEngineImpl.onOffsetsChanged failed", t);
        }

        try {
            Class<?> rendererCls = XH.findClass(
                    "com.miui.miwallpaper.container.openGL.DesktopAnimImageWallpaperRenderer", cl);
            Field fScaling = findFieldRecursive(rendererCls, "mWallpaperScaling");
            Field fReset = findFieldRecursive(rendererCls, "mIsResetScale");
            Field fScaleVal = findFieldRecursive(rendererCls, "mScaleValue");
            Field fSurfaceRect = findFieldRecursive(rendererCls, "mSurfaceSize");
            Field fContext = findFieldRecursive(rendererCls, "mContext");
            Method setViewport = XH.findMethodExact(rendererCls, "setGLViewport");
            xp.hook(setViewport).intercept(chain -> {
                try {
                    Object self = chain.getThisObject();
                    boolean scaling = fScaling.getBoolean(self);
                    boolean reset = fReset.getBoolean(self);
                    float scaleValue = fScaleVal.getFloat(self);
                    if (!scaling && !reset && scaleValue == 1.0f) {
                        sLoggedScalePivot = false;
                        return chain.proceed();
                    }
                    Rect rect = (Rect) fSurfaceRect.get(self);
                    Context ctx = (Context) fContext.get(self);
                    if (rect == null || ctx == null) {
                        return chain.proceed();
                    }
                    int w = rect.width();
                    int h = rect.height();
                    int screenW = currentDisplayWidth(ctx, w);
                    if (w <= screenW + 1) {
                        return chain.proceed();
                    }
                    if (reset) {
                        fReset.setBoolean(self, false);
                    }
                    float scale = (1.0f - scaleValue) + scaleValue * 1.2f;
                    float xOff = sLastDesktopXOffset;
                    float cx = xOff * (w - screenW) + screenW * 0.5f;
                    float cy = h * 0.5f;
                    int vx = Math.round(rect.left + cx * (1.0f - scale));
                    int vy = Math.round(rect.top + cy * (1.0f - scale));
                    int vw = Math.round(w * scale);
                    int vh = Math.round(h * scale);
                    GLES20.glViewport(vx, vy, vw, vh);
                    if (!sLoggedScalePivot) {
                        sLoggedScalePivot = true;
                        MainHook.log("[UnlockScale]: w=" + w + " h=" + h + " screenW=" + screenW
                                + " xOff=" + xOff + " scale=" + scale + " vx=" + vx + " vy=" + vy);
                    }
                    return null;
                } catch (Throwable t) {
                    return chain.proceed();
                }
            });
            MainHook.log("Hook DesktopAnimImageWallpaperRenderer.setGLViewport OK");
        } catch (Throwable t) {
            MainHook.logError("Hook DesktopAnimImageWallpaperRenderer.setGLViewport failed", t);
        }
    }

    private static Field findFieldRecursive(Class<?> cls, String name) throws NoSuchFieldException {
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name + " in " + cls.getName());
    }

    private static int currentDisplayWidth(Context context, int fallback) {
        try {
            WindowManager wm = context.getSystemService(WindowManager.class);
            if (wm != null && Build.VERSION.SDK_INT >= 30) {
                int w = wm.getMaximumWindowMetrics().getBounds().width();
                if (w > 0) {
                    return w;
                }
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    // ================================================================
    // wallpaperOS4 Hook（宿主设备=HyperOS4）
    // OS3 的部分 hook 目标在 OS4 中失效（isOs3AtLeast / checkWallpaperScroll /
    // setDesktopWallpaperShowWhenLocked），整套替换为：
    //   1. MiWallpaperApplication.onCreate：强制 scroll=1 + ContentObserver 写回，
    //      保证随屏滚动开关常开；
    //   2. SystemSettingUtils 单参 int 滚动写入：吞掉写 0，阻止随屏滚动被关闭
    //      （含双端设效果时 lambda$onWallpaperChanged 的强关路径）；
    //   3. reportSurfaceSize（桌面+锁屏渲染器）：去除 OS4 新增的 fMax≤1 钳制；
    //   4. 防压暗常开（见 hookOs4AntiDarken）；
    //   5. 增强/强制模式另启用锁屏效果的门控与流式渲染修复。
    // ================================================================
    static void hookWallpaperPkgOs4(ClassLoader cl, boolean hookLockscreenEffects) {
        XposedInterface xp = MainHook.xposed();
        MainHook.log("hooked into " + MainHook.WALLPAPER_PKG + " (HyperOS4 host)");

        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.miui.miwallpaper.MiWallpaperApplication", cl),
                    "onCreate");
            xp.hook(m).intercept(chain -> {
                chain.proceed();
                Context context = (Context) chain.getThisObject();
                android.provider.Settings.Secure.putInt(
                        context.getContentResolver(), MainHook.SCROLL_KEY, 1);
                MainHook.registerScrollObserver(context);
                MainHook.log("[OS4]: onCreate: forced scroll=1, forceEffect="
                        + MainHook.sForceEffectEnabled);
                return null;
            });
            MainHook.log("[OS4]: Hook MiWallpaperApplication.onCreate OK");
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook MiWallpaperApplication.onCreate failed", t);
        }

        // 随屏滚动保活：吞掉滚动写入 0（写 1 等其余写入不受影响）。
        // 滚动写入方法名跨构建漂移：7.1.3-ALPHA 上是 y(int)（单参，内部写
        // pref_key_wallpaper_screen_scrolled_span），旧构建是 x(int)；
        // 同名两参 x(int,boolean) 是 matting，单参查找不会误中。x/y 双名兼容，
        // 找到哪个挂哪个。
        hookScrollWriteGuard(cl, "y");
        hookScrollWriteGuard(cl, "x");

        hookScrollFlagInit(cl);

        hookOs4ReportSurfaceSize(cl,
                "com.miui.miwallpaper.container.openGL.DesktopAnimImageWallpaperRenderer", true);
        hookOs4ReportSurfaceSize(cl,
                "com.miui.miwallpaper.container.openGL.KeyguardAnimImageWallpaperRenderer", false);
        hookOs4AntiDarken(cl);
        // 磨砂/模糊半径高级设置：默认档也安装（半径覆盖与档位无关）
        BlurRadiusConfig.install(cl);
        if (hookLockscreenEffects) {
            hookOs4DefaultAnimGate(cl);
            if (MainHook.sEffectMode == MainHook.MODE_ENHANCED) {
                WallpaperEglKeepAlive.install(cl);
            }
            // 仅强制档生效的钩子（s() 豁免 / IS_HIGH_END_DEVICE / 流式混合几何）：
            // 安装期直接按档位门控；换档需重启壁纸进程，无需运行期二次判断
            if (MainHook.sForceEffectEnabled) {
                hookOs4ForceEffect(cl);
                hookStreamMixGeometry(cl);
            }
        }
        hookStreamScrollResize(cl);
        StreamingWallpaperScrollSize.install(cl);
        if (!hookLockscreenEffects) {
            MainHook.log("[OS4]: native lock-screen effect routing in default mode");
        }
    }

    // ================================================================
    // 流式引擎冷启动滚动 resize 补偿（强制模式重启后锁定的第二根因）：
    // surface 的滚动扩展（K=setFixedSize）只由 utils/f.java 的 case-6
    // （"desktopImageUpdate"，onWallpaperUpdate 派发）执行——图片引擎冷启动
    // 有该派发（实测 reportSurfaceSize 会触发），流式引擎冷启动没有
    // （reportSurfaceSize 全程未调用、surface 停在屏幕尺寸，WMS 无平移余量
    // → 滚动锁定；重设效果会触发 onWallpaperUpdate → case-6 → 恢复）。
    // 修复：hook StreamingImageEngineImpl.x(SurfaceHolder)（surface 就绪），
    // 在引擎工作线程上延迟复刻 case-6：H.reportSurfaceSize()（已被本模块
    // 替换为去钳制扩展版）→ 尺寸不同则 WallpaperServiceController.K() 重设。
    // 字段运行时名（jadx renamed-from）：k=SurfaceHolder、f=Handler、
    // q=WallpaperServiceController、H=DesktopAnimImageWallpaperRenderer。
    // ================================================================
    private static void hookStreamScrollResize(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        try {
            Class<?> engineClass = XH.findClass(
                    "com.miui.miwallpaper.wallpaperservice.impl.StreamingImageEngineImpl", cl);
            Method m = XH.findMethodExact(engineClass, "x", android.view.SurfaceHolder.class);
            xp.hook(m).intercept(chain -> {
                chain.proceed();
                try {
                    final Object engine = chain.getThisObject();
                    Object handlerObj = XH.getObjectField(engine, "f");
                    if (handlerObj instanceof android.os.Handler) {
                        final android.os.Handler handler = (android.os.Handler) handlerObj;
                        final int[] attempt = {0};
                        final Runnable[] retry = new Runnable[1];
                        retry[0] = () -> {
                            try {
                                if (resizeStreamSurface(engine)) {
                                    return; // 已扩展（或本就一致）
                                }
                                attempt[0]++;
                                if (attempt[0] < 4) {
                                    handler.postDelayed(retry[0], 800L);
                                }
                            } catch (Throwable t) {
                                MainHook.logError("[OS4]: stream scroll resize retry failed: " + t, t);
                            }
                        };
                        handler.postDelayed(retry[0], 800L);
                    }
                } catch (Throwable t) {
                    MainHook.logError("[OS4]: schedule stream scroll resize failed", t);
                }
                return null;
            });
            MainHook.log("[OS4]: Hook StreamingImageEngineImpl.x OK (scroll resize)");
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook StreamingImageEngineImpl.x failed", t);
        }
    }

    /** @return true=已按 reportSurfaceSize 尺寸重设（或尺寸本就一致，无需重试） */
    private static boolean resizeStreamSurface(Object engine) {
        Object holderObj = XH.getObjectField(engine, "k");
        if (!(holderObj instanceof android.view.SurfaceHolder)) {
            return false; // holder 未就绪，重试
        }
        android.view.SurfaceHolder holder = (android.view.SurfaceHolder) holderObj;
        Rect frame = holder.getSurfaceFrame();
        if (frame == null || frame.isEmpty()) {
            return false; // surface 未就绪，重试
        }
        Object renderer = XH.getObjectField(engine, "H");
        // 纹理未加载时 reportSurfaceSize 的替换实现会因缺纹理回退原版（屏幕尺寸），
        // 误判"已一致"——先确认纹理就绪再计算
        if (XH.getObjectField(renderer, "mTexture") == null) {
            return false; // 纹理未就绪，重试
        }
        Object sizeObj = XH.callMethod(renderer, "reportSurfaceSize");
        if (!(sizeObj instanceof Size)) {
            return true; // 无法计算（版本漂移），放弃但不重试
        }
        Size size = (Size) sizeObj;
        int w = Math.max(128, size.getWidth());
        int h = Math.max(128, size.getHeight());
        if (w == frame.width() && h == frame.height()) {
            MainHook.log("[OS4]: stream surface already " + w + "x" + h);
            return true;
        }
        Object controller = XH.getObjectField(engine, "q");
        Object ok = XH.callMethodExact(controller, "K",
                new Class[]{android.view.SurfaceHolder.class, int.class, int.class, String.class},
                new Object[]{holder, w, h, "wsStreamScrollResize"});
        MainHook.log("[OS4]: stream scroll resize " + frame.width() + "x" + frame.height()
                + " -> " + w + "x" + h + " K=" + ok);
        return Boolean.TRUE.equals(ok);
    }

    private static void hookScrollWriteGuard(ClassLoader cl, String name) {
        XposedInterface xp = MainHook.xposed();
        try {
            Method m = XH.findMethodExactIfExists(
                    XH.findClass("com.miui.miwallpaper.utils.SystemSettingUtils", cl),
                    name, int.class);
            if (m == null) {
                MainHook.log("[OS4]: scroll write " + name + "(int) not present, skip");
                return;
            }
            xp.hook(m).intercept(chain -> {
                if ((Integer) chain.getArg(0) == 0) {
                    MainHook.log("[OS4]: blocked SystemSettingUtils." + name + "(0)");
                    return null;
                }
                return chain.proceed();
            });
            MainHook.log("[OS4]: Hook SystemSettingUtils." + name + " guard OK");
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook SystemSettingUtils." + name + " guard failed", t);
        }
    }

    // ================================================================
    // 滚动标志冷启动初始化（强制模式重启后随屏滚动锁定的根治）：
    // DesktopAnimImageWallpaperRenderer 的 mEnableScroll（运行时字段名 "d"）
    // 是 volatile，构造后默认 false，只有效果变化 dispatch 才重写——
    //   - 图片引擎：utils/f.java case6（设置变化消息）重读 p()；
    //   - 流式引擎：StreamAnimImageWallpaperRenderer.d()（onWallpaperUpdate）
    //     写 f1900g.d = p()。
    // 冷启动（重启壁纸APP）两者都不触发 → 标志停在 false → surface 不按
    // 1.1× 扩展、偏移不应用 → 滚动锁定，直到用户重新应用一次效果。
    // 修复：构造后按滚动开关现状直接置 true（模块的随屏滚动强开保证
    // Settings 恒 1；本进程 Application.onCreate 已先于引擎写入）。
    // 覆盖普通图片引擎与流式包装的内层桌面渲染器（同一构造器）。
    // ================================================================
    private static void hookScrollFlagInit(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        try {
            Class<?> clazz = XH.findClass(
                    "com.miui.miwallpaper.container.openGL.DesktopAnimImageWallpaperRenderer", cl);
            java.lang.reflect.Field flag = clazz.getDeclaredField("d");
            flag.setAccessible(true);
            int hooked = 0;
            for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
                try {
                    xp.hook(ctor).intercept(chain -> {
                        chain.proceed();
                        try {
                            Object renderer = chain.getThisObject();
                            Context ctx = (Context) XH.getObjectField(renderer, "mContext");
                            int scroll = android.provider.Settings.Secure.getInt(
                                    ctx.getContentResolver(), MainHook.SCROLL_KEY, 1);
                            if (scroll == 1) {
                                flag.setBoolean(renderer, true);
                                MainHook.log("[OS4]: scroll flag init -> true");
                            }
                        } catch (Throwable t) {
                            MainHook.logError("[OS4]: scroll flag init failed: " + t, t);
                        }
                        return null; // 构造器 proceed 恒返回 null
                    });
                    hooked++;
                } catch (Throwable t) {
                    MainHook.logError("[OS4]: hook ctor failed (scroll flag): " + t, t);
                }
            }
            MainHook.log("[OS4]: Hook DesktopAnimImageWallpaperRenderer ctors OK x"
                    + hooked + " (scroll flag init)");
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook scroll flag init failed", t);
        }
    }

    // ================================================================
    // OS4 防压暗（按宿主壁纸引擎版本子路由）。压暗语义三代不变：
    //   uDarkMode（轻度 tint，来源旧 E(int)/新 F(int)：暗色开 && type≠DARK）
    //   uDarken（强压暗，来源旧 m(int)/新 n(int)←u(int) 缓存，依据 WallpaperColors 暗色 hint，
    //     HINT_SUPPORTS_DARK=1 → 壁纸自证暗色 → 不压暗）
    //   汇聚点 AnimImageGLProgram.updateMaskLayerStatus(boolean,boolean) 三代同签名。
    // 版本差异（wallpaperOS4_7.1.3-ALPHA 树实证）：
    //   OS4.0.4 系：m(int)/t(int)；
    //   7.1.3-ALPHA 系：m/t 消亡，E 并入 F(int)（:408 = darkMode && type≠DARK && B()），
    //     t 拆为 n(int)（:1096 读缓存）+ u(int)（:1211 算缓存），调用侧
    //     updateMaskLayerStatus(F(1), n(1))——F/n 语义相对 m/t 对调。
    // 1.9.0 起防压暗常开（取证结论：钩子只在 uDarken 本会为 true 时产生差异，
    // 常开=恒原色直出=功能本意），不再读取开关。
    // ================================================================
    private static void hookOs4AntiDarken(ClassLoader cl) {
        boolean hasFn = XH.findMethodExactIfExists(
                XH.findClass(WALLPAPER_CTRL_CLASS, cl), "F", int.class) != null
                && XH.findMethodExactIfExists(
                XH.findClass(WALLPAPER_CTRL_CLASS, cl), "n", int.class) != null;
        if (hasFn) {
            hookOs4AntiDarkenAlphaFn(cl);
        } else {
            MainHook.log("[OS4]: antiDarken: no F/n, maskLayer backup only");
        }
        hookMaskLayerStatusBackup(cl);
    }

    // 7.1.3-ALPHA 系：F(int)→uDarkMode、n(int)→uDarken，均恒 false（常开防压暗）
    private static void hookOs4AntiDarkenAlphaFn(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        try {
            Method m = XH.findMethodExact(
                    XH.findClass(WALLPAPER_CTRL_CLASS, cl), "F", int.class);
            xp.hook(m).intercept(chain -> false);
            MainHook.log("[OS4]: Hook WallpaperServiceController.F(int) OK (7.1.3-ALPHA)");
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook WallpaperServiceController.F(int) failed", t);
        }

        try {
            Method m = XH.findMethodExact(
                    XH.findClass(WALLPAPER_CTRL_CLASS, cl), "n", int.class);
            xp.hook(m).intercept(chain -> false);
            MainHook.log("[OS4]: Hook WallpaperServiceController.n(int) OK (7.1.3-ALPHA)");
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook WallpaperServiceController.n(int) failed", t);
        }
    }

    // 汇聚点保底：三代同签名，强制 uDarkMode=0、uDarken=0（常开防压暗）
    private static void hookMaskLayerStatusBackup(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.miui.miwallpaper.opengl.ordinary.AnimImageGLProgram", cl),
                    "updateMaskLayerStatus", boolean.class, boolean.class);
            xp.hook(m).intercept(chain -> chain.proceed(new Object[]{false, false}));
            MainHook.log("[OS4]: Hook AnimImageGLProgram.updateMaskLayerStatus OK");
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook AnimImageGLProgram.updateMaskLayerStatus failed", t);
        }
    }

    // ================================================================
    // OS4 强制动态效果（效果卡片"强制"单选，仅强制档安装）：
    // 档位在进程启动时读一次远程偏好，换档需重启壁纸进程生效
    // （APP 广播只写远程偏好与 Secure 镜像，不改本进程静态档位）。
    // WallpaperModePolicy 单独控制流式引擎和系统壁纸绑定。此处保留动效能力：
    //   1. SystemSettingUtils.s()（平板豁免，仅 yingtian）→ true：放行效果设置
    //      UI 与预览；
    //   2. BaseLinkProgramAnimator/BaseLinkAnimGLProgram 构造后把实例字段
    //      IS_HIGH_END_DEVICE 置 true（实例 final 构造器赋值可反射改；
    //      静态 final 的 f2545b 拦不到，不碰）——去掉 Folme 动画闸。
    // ================================================================
    private static void hookOs4ForceEffect(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        try {
            Method m = XH.findMethodExact(
                    XH.findClass("com.miui.miwallpaper.utils.SystemSettingUtils", cl), "s");
            xp.hook(m).intercept(chain -> Boolean.TRUE);
            MainHook.log("[OS4]: Hook SystemSettingUtils.s() OK (force-effect)");
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook SystemSettingUtils.s() failed", t);
        }

        hookHighEndDeviceCtor(cl, "com.miui.miwallpaper.linkAnima.BaseLinkProgramAnimator");
        hookHighEndDeviceCtor(cl, "com.miui.miwallpaper.linkAnima.BaseLinkAnimGLProgram");
    }

    // 挂全部构造器：proceed（父链构造）后按开关反射置 IS_HIGH_END_DEVICE=true。
    // final 实例字段构造后仍可经 setAccessible 修改；子类实例经 super() 进入同一钩子。
    private static void hookHighEndDeviceCtor(ClassLoader cl, String className) {
        XposedInterface xp = MainHook.xposed();
        try {
            Class<?> clazz = XH.findClass(className, cl);
            int hooked = 0;
            for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
                try {
                    xp.hook(ctor).intercept(chain -> {
                        chain.proceed();
                        try {
                            java.lang.reflect.Field f =
                                    clazz.getDeclaredField("IS_HIGH_END_DEVICE");
                            f.setAccessible(true);
                            f.setBoolean(chain.getThisObject(), true);
                        } catch (Throwable t) {
                            MainHook.logError(
                                    "[OS4]: set IS_HIGH_END_DEVICE failed: " + t, t);
                        }
                        return null; // 构造器 proceed 恒返回 null
                    });
                    hooked++;
                } catch (Throwable t) {
                    MainHook.logError("[OS4]: hook ctor failed (" + className + "): " + t, t);
                }
            }
            MainHook.log("[OS4]: Hook " + className + " ctors OK x" + hooked + " (force-effect)");
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook " + className + " ctors failed", t);
        }
    }

    // ================================================================
    // 图片引擎在亮屏时经 l() 启动锁屏效果动画（startGlassAnim 唯一调用点在
    // KeyguardImageEngineImpl.a），灭屏/收起锁屏/AOD 进入（k1.e.a）经同一
    // 判断取消动画，桌面 a0(int) 控制解锁联动动效。原生 l()= 高端芯片 &&
    // !IS_TABLET，平板因此拿不到任何动画。这里改为"纯作用域放行"：仅在
    // 上述引擎状态方法执行期内把 l() 视为 TRUE，方法外一律返回原生值——
    // 不区分设备形态/芯片档位。作用域外保持原生，避免影响视频引擎快路径
    // 等无关 l() 消费点。强制档行为与旧版一致（旧版强制档本就只有作用域
    // 放行）；增强档手机上作用域外由"恒 TRUE"回归原生，属预期行为变化。
    // ================================================================
    private static void hookOs4DefaultAnimGate(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        try {
            Method gate = XH.findMethodExact(
                    XH.findClass("com.miui.miwallpaper.utils.SystemSettingUtils", cl), "l");
            ThreadLocal<Boolean> imageAnimation = new ThreadLocal<>();
            Class<?> keyguard = XH.findClass(
                    "com.miui.miwallpaper.wallpaperservice.impl.keyguard.KeyguardImageEngineImpl",
                    cl);
            Class<?> desktop = XH.findClass(
                    "com.miui.miwallpaper.wallpaperservice.impl.desktop.DesktopImageEngineImpl",
                    cl);
            Class<?> aodListener = XH.findClass("k1.e", cl);
            Method screenTurningOn = XH.findMethodExact(keyguard, "a");
            Method screenTurningOff = XH.findMethodExact(keyguard, "b");
            Method hideKeyguard = XH.findMethodExact(keyguard,
                    "hideKeyguardWallpaper", boolean.class, int.class);
            Method desktopAnimation = XH.findMethodExact(desktop, "a0", int.class);
            Method aodStatusChanged = XH.findMethodExact(aodListener, "a", int.class);
            if (screenTurningOn.getReturnType() != void.class
                    || screenTurningOff.getReturnType() != void.class
                    || hideKeyguard.getReturnType() != void.class
                    || desktopAnimation.getReturnType() != boolean.class
                    || aodStatusChanged.getReturnType() != void.class) {
                MainHook.log("[OS4]: image animation methods changed");
                return;
            }
            for (Method callSite : new Method[]{screenTurningOn, screenTurningOff,
                    hideKeyguard, desktopAnimation, aodStatusChanged}) {
                xp.hook(callSite).intercept(chain -> {
                    if (imageAnimation.get() != null) {
                        return chain.proceed();
                    }
                    imageAnimation.set(Boolean.TRUE);
                    try {
                        return chain.proceed();
                    } finally {
                        imageAnimation.remove();
                    }
                });
            }
            xp.hook(gate).intercept(chain -> {
                Object original = chain.proceed();
                if (imageAnimation.get() != null) {
                    return Boolean.TRUE;
                }
                return original;
            });
            MainHook.log("[OS4]: Hook scoped image animation gate OK (device-agnostic)");
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook default-mode animation gate failed", t);
        }
    }

    // ================================================================
    // 流式混合渲染几何修正（拉伸修复）：
    // 官方在 surface/方向变化后把 AnimImageGLProgram.mScreenSize 改回物理屏，
    // 但流式滚动输出到扩展 FBO（1.1× 屏宽），updateMixUVLocation 按物理屏
    // 裁剪 UV 导致拉伸。修复：执行前将 mScreenSize 校正为 FBO 实际尺寸。
    // ================================================================
    private static void hookStreamMixGeometry(ClassLoader cl) {
        try {
            Class<?> program = XH.findClass(
                    "com.miui.miwallpaper.opengl.mix.MixScaleTextureProgram", cl);
            Class<?> base = XH.findClass(
                    "com.miui.miwallpaper.opengl.ordinary.AnimImageGLProgram", cl);
            java.lang.reflect.Field screenField = base.getDeclaredField("mScreenSize");
            java.lang.reflect.Field fboField = base.getDeclaredField("mResultFBO");
            screenField.setAccessible(true);
            fboField.setAccessible(true);
            Method widthMethod = XH.findMethodExact(fboField.getType(), "getWidth");
            Method heightMethod = XH.findMethodExact(fboField.getType(), "getHeight");
            Method update = XH.findMethodExact(program, "updateMixUVLocation");
            if (update.getReturnType() != void.class
                    || widthMethod.getReturnType() != int.class
                    || heightMethod.getReturnType() != int.class) {
                MainHook.log("[OS4]: stream mix geometry signature changed, skip");
                return;
            }
            MainHook.xposed().hook(update).intercept(chain -> {
                Object renderer = chain.getThisObject();
                try {
                    Object fbo = fboField.get(renderer);
                    Rect old = (Rect) screenField.get(renderer);
                    int width = fbo == null ? 0 : (Integer) widthMethod.invoke(fbo);
                    int height = fbo == null ? 0 : (Integer) heightMethod.invoke(fbo);
                    if (width > 0 && height > 0 && old != null
                            && (old.width() != width || old.height() != height)) {
                        screenField.set(renderer, new Rect(0, 0, width, height));
                    }
                } catch (Throwable t) {
                    MainHook.logError("[OS4]: stream mix geometry failed", t);
                }
                return chain.proceed();
            });
            MainHook.log("[OS4]: Hook MixScaleTextureProgram.updateMixUVLocation OK (FBO geometry)");
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook stream mix geometry failed", t);
        }
    }

    // 用 OS3 的无钳制公式替换 reportSurfaceSize：
    //   fMax = max(screenW/bw, screenH/bh)（不钳到 1），surface = 位图 cover 尺寸；
    //   随屏滚动下仅当位图等比宽度不足 1.1×屏宽时才扩展到 1.1×屏宽（与 OS3 行为一致）。
    // WallpaperUtils.a()==true 的分支（部分机型/形态）本身无钳制，走原逻辑。
    private static void hookOs4ReportSurfaceSize(ClassLoader cl, String className,
                                                 final boolean desktop) {
        XposedInterface xp = MainHook.xposed();
        try {
            Method m = XH.findMethodExact(XH.findClass(className, cl), "reportSurfaceSize");
            // 类查找移到安装期：每次调用不再重复 Class.forName，失败也走安装 catch，
            // 不会把异常抛进宿主的 reportSurfaceSize 调用路径
            final Class<?> wallpaperUtils = XH.findClass(
                    "com.miui.miwallpaper.utils.WallpaperUtils", cl);
            final Class<?> screenUtils = XH.findClass(
                    "com.miui.miwallpaper.utils.ScreenUtils", cl);
            xp.hook(m).intercept(chain -> {
                Object renderer = chain.getThisObject();
                ClassLoader rendererCl = renderer.getClass().getClassLoader();
                if (XH.callStaticMethod(wallpaperUtils, "a") == Boolean.TRUE) {
                    return chain.proceed();
                }
                Context context = (Context) XH.getObjectField(renderer, "mContext");
                Rect screen = (Rect) XH.callStaticMethod(screenUtils, "a", context);
                Object texture = XH.getObjectField(renderer, "mTexture");
                XH.callMethodExact(texture, "use",
                        new Class[]{java.util.function.Consumer.class}, new Object[]{null});
                Rect dims = (Rect) XH.callMethod(texture, "getTextureDimensions");
                Rect surface = (Rect) XH.getObjectField(renderer, "mSurfaceSize");
                surface.set(screen);
                int screenW = surface.width();
                int screenH = surface.height();
                boolean scroll = desktop && isOs4ScrollEnabled(renderer, rendererCl);
                // OS3 公式：fMax 不钳制
                float scale = Math.max(screenW / (float) dims.width(),
                        screenH / (float) dims.height());
                int width2 = (int) ((dims.width() * scale) + 0.5f);
                int height2 = (int) ((dims.height() * scale) + 0.5f);
                int targetW = (!scroll || ((double) width2) >= ((double) screenW) * 1.1d)
                        ? width2 : (int) (screenW * 1.1f);
                surface.set(0, 0, targetW, height2);
                MainHook.log("[OS4]: reportSurfaceSize(unclamped) bitmap="
                        + dims.width() + "x" + dims.height() + " screen=" + screenW
                        + "x" + screenH + " scroll=" + scroll + " -> " + targetW + "x" + height2);
                return new Size(targetW, height2);
            });
            MainHook.log("[OS4]: Hook reportSurfaceSize OK: " + className);
        } catch (Throwable t) {
            MainHook.logError("[OS4]: Hook reportSurfaceSize failed (" + className + ")", t);
        }
    }

    // 桌面渲染器的滚动开关：优先读引擎自身的标志位（混淆后运行时字段名为 "d"），失败则回落设置值
    private static boolean isOs4ScrollEnabled(Object renderer, ClassLoader classLoader) {
        try {
            return XH.getBooleanField(renderer, "d");
        } catch (Throwable t) {
            try {
                return XH.callStaticMethod(
                        XH.findClass("com.miui.miwallpaper.utils.SystemSettingUtils",
                                classLoader), "p") == Boolean.TRUE;
            } catch (Throwable t2) {
                return false;
            }
        }
    }
}
