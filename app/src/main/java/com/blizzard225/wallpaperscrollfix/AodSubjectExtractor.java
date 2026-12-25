package com.blizzard225.wallpaperscrollfix;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.graphics.RectF;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.github.libxposed.api.XposedInterface;

/**
 * Runs inside com.miui.aod (sharedUid=android.uid.system).
 * Hooks SettingsProvider.call so com.miui.miwallpaper can wake com.miui.aod on demand
 * and invoke HyperOS 3's native SegmentAbility / SegmentNewTask over ParcelFileDescriptors.
 */
final class AodSubjectExtractor {

    static final String METHOD_EXTRACT_SUBJECT = "ws_extract_subject";
    static final String METHOD_WRITE_DEPTH_FILE = "ws_write_depth_file";

    private static final String SEGMENT_ABILITY_CLASS = "com.xiaomi.taiyi.api.segment.SegmentAbility";
    private static final String SEGMENT_NEW_TASK_CLASS = "com.miui.keyguard.editor.utils.segment.SegmentNewTask";
    private static final String WALLPAPER_DIR = "/data/system/theme_magic/users/0/wallpaper/";
    private static final String MANAGED_PREFIX = "ws_depth_";
    private static final long SEGMENT_TIMEOUT_SECONDS = 20L;

    private static final ExecutorService SEGMENT_EXECUTOR = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "ws-aod-segment"));

    private static volatile Object sSegmentAbility;
    private static volatile Method sIsSupportMethod;
    private static volatile Constructor<?> sTaskCtor;
    private static volatile Method sTaskGetMethod;

    private AodSubjectExtractor() {
    }

    static void install(ClassLoader cl) {
        XposedInterface xp = MainHook.xposed();
        try {
            Method callMethod = XH.findMethodExact(
                    XH.findClass("com.miui.aod.settings.SettingsProvider", cl),
                    "call", String.class, String.class, Bundle.class);
            xp.hook(callMethod).intercept(chain -> {
                String method = (String) chain.getArg(0);
                if (!METHOD_EXTRACT_SUBJECT.equals(method)
                        && !METHOD_WRITE_DEPTH_FILE.equals(method)) {
                    return chain.proceed();
                }
                Object provider = chain.getThisObject();
                Bundle extras = (Bundle) chain.getArg(2);
                Context context = extractProviderContext(provider);
                if (METHOD_EXTRACT_SUBJECT.equals(method)) {
                    return handleExtractSubject(context, cl, extras);
                }
                return handleWriteDepthFile(context, extras);
            });
            MainHook.log("[AOD-Depth]: Hook SettingsProvider.call OK");
        } catch (Throwable t) {
            MainHook.logError("[AOD-Depth]: Hook SettingsProvider.call failed", t);
        }
    }

    private static Context extractProviderContext(Object provider) {
        try {
            Method getContext = provider.getClass().getMethod("getContext");
            Object ctx = getContext.invoke(provider);
            if (ctx instanceof Context c) {
                Context app = c.getApplicationContext();
                return app != null ? app : c;
            }
        } catch (Throwable t) {
            MainHook.logError("[AOD-Depth]: getContext failed", t);
        }
        return null;
    }

    private static boolean isCallerAllowed(Context context) {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid() || uid == Process.SYSTEM_UID || uid == 0) {
            return true;
        }
        if (context == null) {
            return false;
        }
        try {
            String[] pkgs = context.getPackageManager().getPackagesForUid(uid);
            if (pkgs == null) {
                return false;
            }
            for (String p : pkgs) {
                if (MainHook.WALLPAPER_PKG.equals(p) || MainHook.SETTER_PKG.equals(p)) {
                    return true;
                }
            }
        } catch (Throwable t) {
            MainHook.logError("[AOD-Depth]: caller check failed uid=" + uid, t);
        }
        return false;
    }

    private static Bundle errorBundle(String error) {
        Bundle b = new Bundle();
        b.putBoolean("ok", false);
        b.putBoolean("has_subject", false);
        b.putString("error", error);
        return b;
    }

    private static Bundle handleExtractSubject(Context context, ClassLoader cl, Bundle extras) {
        if (!isCallerAllowed(context)) {
            MainHook.log("[AOD-Depth]: rejected caller uid=" + Binder.getCallingUid());
            return errorBundle("unauthorized caller");
        }
        if (context == null || extras == null) {
            return errorBundle("missing context or extras");
        }
        ParcelFileDescriptor inFd = getParcelableFd(extras, "in_fd");
        ParcelFileDescriptor outFd = getParcelableFd(extras, "out_fd");
        long id = extras.getLong("id", SystemClock.elapsedRealtime());
        if (inFd == null || outFd == null) {
            closeQuietly(inFd);
            closeQuietly(outFd);
            return errorBundle("missing in_fd or out_fd");
        }
        Bitmap source = null;
        Bitmap subject = null;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            try {
                opts.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.DISPLAY_P3);
            } catch (Throwable ignored) {
            }
            source = BitmapFactory.decodeFileDescriptor(inFd.getFileDescriptor(), null, opts);
            if (source == null) {
                return errorBundle("decode input bitmap failed");
            }
            if (source.getConfig() != Bitmap.Config.ARGB_8888) {
                Bitmap converted = source.copy(Bitmap.Config.ARGB_8888, false);
                if (converted == null) {
                    return errorBundle("convert ARGB_8888 failed");
                }
                source.recycle();
                source = converted;
            }
            final Bitmap inputForTask = source;
            final long taskId = id;
            Future<SegmentOutcome> future = SEGMENT_EXECUTOR.submit(
                    () -> runSegment(context, cl, inputForTask, taskId));
            SegmentOutcome outcome;
            try {
                outcome = future.get(SEGMENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException te) {
                future.cancel(true);
                source = null; // Worker may still be reading this bitmap.
                MainHook.log("[AOD-Depth]: segment timed out after " + SEGMENT_TIMEOUT_SECONDS + "s");
                return errorBundle("segment timeout");
            }
            if (outcome.error != null) {
                return errorBundle(outcome.error);
            }
            subject = outcome.bitmap;
            Bundle res = new Bundle();
            res.putBoolean("ok", true);
            if (subject == null || subject.getWidth() <= 0 || subject.getHeight() <= 0) {
                res.putBoolean("has_subject", false);
                MainHook.log("[AOD-Depth]: no subject detected for id=" + id);
                return res;
            }
            if (!hasUsefulAlphaMask(subject)) {
                res.putBoolean("has_subject", false);
                MainHook.log("[AOD-Depth]: segment bitmap rejected (degenerate alpha) id=" + id);
                return res;
            }
            Bitmap.CompressFormat fmt = Build.VERSION.SDK_INT >= 30
                    ? Bitmap.CompressFormat.WEBP_LOSSLESS
                    : Bitmap.CompressFormat.WEBP;
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(outFd)) {
                outFd = null;
                boolean encoded = subject.compress(fmt, 100, out);
                out.flush();
                if (!encoded) {
                    return errorBundle("webp compress failed");
                }
            }
            res.putBoolean("has_subject", true);
            res.putInt("width", subject.getWidth());
            res.putInt("height", subject.getHeight());
            if (outcome.rect != null) {
                res.putFloatArray("rect", new float[]{
                        outcome.rect.left, outcome.rect.top, outcome.rect.right, outcome.rect.bottom
                });
            }
            MainHook.log("[AOD-Depth]: extracted subject id=" + id
                    + " size=" + subject.getWidth() + "x" + subject.getHeight()
                    + " rect=" + outcome.rect);
            return res;
        } catch (Throwable t) {
            MainHook.logError("[AOD-Depth]: handleExtractSubject failed", t);
            return errorBundle(String.valueOf(t.getMessage()));
        } finally {
            closeQuietly(inFd);
            closeQuietly(outFd);
            if (subject != null && subject != source) {
                try {
                    subject.recycle();
                } catch (Throwable ignored) {
                }
            }
            if (source != null) {
                try {
                    source.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Fallback writer running as system/1000 so depth WebP gets theme_data_file:s0 label. */
    private static Bundle handleWriteDepthFile(Context context, Bundle extras) {
        if (!isCallerAllowed(context)) {
            return errorBundle("unauthorized caller");
        }
        if (extras == null) {
            return errorBundle("missing extras");
        }
        ParcelFileDescriptor inFd = getParcelableFd(extras, "in_fd");
        String fileName = extras.getString("file_name");
        if (inFd == null || fileName == null || !isSafeManagedName(fileName)) {
            closeQuietly(inFd);
            return errorBundle("invalid args");
        }
        File dir = new File(WALLPAPER_DIR);
        File tmp = new File(dir, fileName + ".tmp");
        File target = new File(dir, fileName);
        try (InputStream in = new FileInputStream(inFd.getFileDescriptor());
             OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[16384];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            out.flush();
            if (total <= 0) {
                tmp.delete();
                return errorBundle("empty depth file");
            }
            tmp.setReadable(true, false);
            if (!tmp.renameTo(target)) {
                tmp.delete();
                return errorBundle("rename failed");
            }
            target.setReadable(true, false);
            Bundle res = new Bundle();
            res.putBoolean("ok", true);
            res.putString("path", target.getAbsolutePath());
            res.putLong("bytes", total);
            return res;
        } catch (Throwable t) {
            tmp.delete();
            MainHook.logError("[AOD-Depth]: handleWriteDepthFile failed", t);
            return errorBundle(String.valueOf(t.getMessage()));
        } finally {
            closeQuietly(inFd);
        }
    }

    private static boolean isSafeManagedName(String name) {
        return name.startsWith(MANAGED_PREFIX)
                && name.endsWith(".webp")
                && !name.contains("/")
                && !name.contains("..");
    }

    private static SegmentOutcome runSegment(Context context, ClassLoader cl, Bitmap bitmap, long id) {
        try {
            Object ability = ensureSegmentAbility(context, cl);
            Boolean supported = (Boolean) sIsSupportMethod.invoke(ability);
            if (!Boolean.TRUE.equals(supported)) {
                return SegmentOutcome.error("SegmentAbility.isSupport() == false");
            }
            Object task = sTaskCtor.newInstance(ability, bitmap, id);
            Object info = sTaskGetMethod.invoke(task);
            if (info == null) {
                return SegmentOutcome.empty();
            }
            Bitmap segBmp = readSegmentBitmap(info);
            RectF rect = readSegmentRect(info);
            return new SegmentOutcome(segBmp, rect, null);
        } catch (Throwable t) {
            MainHook.logError("[AOD-Depth]: runSegment failed", t);
            return SegmentOutcome.error(String.valueOf(t.getMessage()));
        }
    }

    private static synchronized Object ensureSegmentAbility(Context context, ClassLoader cl)
            throws Exception {
        if (sSegmentAbility != null) {
            return sSegmentAbility;
        }
        Class<?> abilityClass = XH.findClass(SEGMENT_ABILITY_CLASS, cl);
        Class<?> taskClass = XH.findClass(SEGMENT_NEW_TASK_CLASS, cl);
        Constructor<?> abilityCtor = abilityClass.getDeclaredConstructor(Context.class);
        abilityCtor.setAccessible(true);
        Object ability = abilityCtor.newInstance(context.getApplicationContext());
        Method isSupport = abilityClass.getMethod("isSupport");
        isSupport.setAccessible(true);
        Constructor<?> taskCtor = taskClass.getDeclaredConstructor(abilityClass, Bitmap.class, long.class);
        taskCtor.setAccessible(true);
        Method taskGet = taskClass.getMethod("get");
        taskGet.setAccessible(true);
        sIsSupportMethod = isSupport;
        sTaskCtor = taskCtor;
        sTaskGetMethod = taskGet;
        sSegmentAbility = ability;
        return ability;
    }

    private static Bitmap readSegmentBitmap(Object info) {
        try {
            Method m = info.getClass().getMethod("getBitmap");
            m.setAccessible(true);
            Object val = m.invoke(info);
            if (val instanceof Bitmap b) {
                return b;
            }
        } catch (Throwable ignored) {
        }
        try {
            Field f = info.getClass().getDeclaredField("bitmap");
            f.setAccessible(true);
            Object val = f.get(info);
            if (val instanceof Bitmap b) {
                return b;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static RectF readSegmentRect(Object info) {
        try {
            Method m = info.getClass().getMethod("getRect");
            m.setAccessible(true);
            Object val = m.invoke(info);
            if (val instanceof RectF r) {
                return r;
            }
        } catch (Throwable ignored) {
        }
        try {
            Field f = info.getClass().getDeclaredField("rect");
            f.setAccessible(true);
            Object val = f.get(info);
            if (val instanceof RectF r) {
                return r;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Sample the alpha channel to skip fully-empty or fully-opaque cutouts. */
    private static boolean hasUsefulAlphaMask(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int stepX = Math.max(1, w / 48);
        int stepY = Math.max(1, h / 64);
        int opaque = 0;
        int transparent = 0;
        int total = 0;
        for (int y = 0; y < h; y += stepY) {
            for (int x = 0; x < w; x += stepX) {
                int alpha = (bmp.getPixel(x, y) >>> 24) & 0xFF;
                if (alpha >= 200) {
                    opaque++;
                } else if (alpha <= 20) {
                    transparent++;
                }
                total++;
            }
        }
        return total > 0 && opaque >= Math.max(8, total / 100) && transparent >= Math.max(8, total / 100);
    }

    @SuppressWarnings("deprecation")
    private static ParcelFileDescriptor getParcelableFd(Bundle bundle, String key) {
        if (Build.VERSION.SDK_INT >= 33) {
            return bundle.getParcelable(key, ParcelFileDescriptor.class);
        }
        return bundle.getParcelable(key);
    }

    private static void closeQuietly(ParcelFileDescriptor fd) {
        if (fd != null) {
            try {
                fd.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class SegmentOutcome {
        final Bitmap bitmap;
        final RectF rect;
        final String error;

        SegmentOutcome(Bitmap bitmap, RectF rect, String error) {
            this.bitmap = bitmap;
            this.rect = rect;
            this.error = error;
        }

        static SegmentOutcome empty() {
            return new SegmentOutcome(null, null, null);
        }

        static SegmentOutcome error(String err) {
            return new SegmentOutcome(null, null, err);
        }
    }
}
