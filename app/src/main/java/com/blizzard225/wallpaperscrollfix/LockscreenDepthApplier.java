package com.blizzard225.wallpaperscrollfix;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * HyperOS 3 lockscreen depth controller running inside com.miui.miwallpaper.
 * Extracts subject cutouts via com.miui.aod's SettingsProvider hook (SegmentAbility),
 * writes a cache-busted WebP cutout into theme_magic/users/0/wallpaper/, and updates
 * Settings.Secure.constant_template_editor_info while preserving clock/home/doodle fields.
 */
final class LockscreenDepthApplier {

    static final String SETTING_KEY = "constant_template_editor_info";
    static final String EFFECT_TYPE_KEY = "wallpaper_effect_type_2";
    static final int EFFECT_TYPE_DEPTH = 2;
    static final String WALLPAPER_DIR = "/data/system/theme_magic/users/0/wallpaper/";
    static final String MANAGED_PREFIX = "ws_depth_";
    static final int MAGIC_TYPE_DEPTH = 20000;
    static final int MAGIC_TYPE_NONE = 0;

    private static final Uri AOD_SETTINGS_URI = Uri.parse("content://com.miui.aod.settings");

    /** True when a lockscreen depth cutout is currently enabled in constant_template_editor_info. */
    static volatile boolean sDepthActive = false;
    /** Guards EffectUtils.packageSupportDepth during our own depth wallpaper apply. */
    static volatile boolean sPendingDepthApply = false;

    private LockscreenDepthApplier() {
    }

    static final class ExtractResult {
        final boolean ok;
        final boolean hasSubject;
        final String error;
        final int width;
        final int height;

        ExtractResult(boolean ok, boolean hasSubject, String error, int width, int height) {
            this.ok = ok;
            this.hasSubject = hasSubject;
            this.error = error;
            this.width = width;
            this.height = height;
        }
    }

    static void syncActiveState(Context context) {
        try {
            String raw = Settings.Secure.getString(context.getContentResolver(), SETTING_KEY);
            if (raw == null || raw.isEmpty()) {
                sDepthActive = false;
                return;
            }
            if (raw.charAt(0) == '\uFEFF') {
                raw = raw.substring(1);
            }
            JSONObject root = new JSONObject(raw);
            JSONObject lock = root.optJSONObject("lockscreenInfo");
            JSONObject wp = lock != null ? lock.optJSONObject("wallpaperInfo") : null;
            if (wp == null) {
                sDepthActive = false;
                return;
            }
            boolean support = wp.optBoolean("supportSubject", false);
            String cropPath = wp.optString("cropSubject", "");
            int magic = wp.optInt("magicType", 0);
            int effectType = Settings.Secure.getInt(context.getContentResolver(), EFFECT_TYPE_KEY, 0);
            sDepthActive = support && magic == MAGIC_TYPE_DEPTH
                    && effectType == EFFECT_TYPE_DEPTH && !cropPath.isEmpty();
            MainHook.log("[Depth]: syncActiveState=" + sDepthActive + " magic=" + magic
                    + " effectType=" + effectType + " crop=" + cropPath);
        } catch (Throwable t) {
            MainHook.logError("[Depth]: syncActiveState failed", t);
        }
    }

    static ExtractResult extractSubject(Context context, File inputImage, File outputWebp, long id) {
        if (context == null || inputImage == null || !inputImage.exists() || outputWebp == null) {
            return new ExtractResult(false, false, "invalid extract input", 0, 0);
        }
        File parent = outputWebp.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return new ExtractResult(false, false, "cannot create subject dir", 0, 0);
        }
        File tmp = new File(outputWebp.getAbsolutePath() + ".tmp");
        ParcelFileDescriptor inFd = null;
        ParcelFileDescriptor outFd = null;
        try {
            inFd = ParcelFileDescriptor.open(inputImage, ParcelFileDescriptor.MODE_READ_ONLY);
            outFd = ParcelFileDescriptor.open(tmp,
                    ParcelFileDescriptor.MODE_WRITE_ONLY
                            | ParcelFileDescriptor.MODE_CREATE
                            | ParcelFileDescriptor.MODE_TRUNCATE);
            Bundle extras = new Bundle();
            extras.putParcelable("in_fd", inFd);
            extras.putParcelable("out_fd", outFd);
            extras.putLong("id", id);
            Bundle reply = context.getContentResolver().call(
                    AOD_SETTINGS_URI, AodSubjectExtractor.METHOD_EXTRACT_SUBJECT, null, extras);
            closeQuietly(outFd);
            outFd = null;
            if (reply == null) {
                tmp.delete();
                return new ExtractResult(false, false, "AOD provider returned null (hook inactive?)", 0, 0);
            }
            boolean ok = reply.getBoolean("ok", false);
            boolean hasSubject = reply.getBoolean("has_subject", false);
            String error = reply.getString("error");
            int w = reply.getInt("width", 0);
            int h = reply.getInt("height", 0);
            if (!ok) {
                tmp.delete();
                return new ExtractResult(false, false, error != null ? error : "extract failed", w, h);
            }
            if (!hasSubject || tmp.length() <= 0) {
                tmp.delete();
                return new ExtractResult(true, false, null, w, h);
            }
            if (outputWebp.exists()) {
                outputWebp.delete();
            }
            if (!tmp.renameTo(outputWebp)) {
                copyFile(tmp, outputWebp);
                tmp.delete();
            }
            MainHook.log("[Depth]: extracted " + outputWebp.getName()
                    + " (" + w + "x" + h + ", " + outputWebp.length() + "B)");
            return new ExtractResult(true, true, null, w, h);
        } catch (Throwable t) {
            tmp.delete();
            MainHook.logError("[Depth]: extractSubject failed", t);
            return new ExtractResult(false, false, t.getMessage(), 0, 0);
        } finally {
            closeQuietly(inFd);
            closeQuietly(outFd);
        }
    }

    /**
     * Publishes the cutout WebP to a cache-busted path and updates constant_template_editor_info
     * so SystemUI renders the cutout in front of the lockscreen clock.
     */
    static boolean applyDepth(Context context, File subjectWebp, String tag) {
        if (context == null || subjectWebp == null || !subjectWebp.exists() || subjectWebp.length() <= 0) {
            return false;
        }
        String safeTag = sanitizeTag(tag);
        String fileName = MANAGED_PREFIX + safeTag + "_" + System.currentTimeMillis() + ".webp";
        File published = writeCutoutFile(context, subjectWebp, fileName);
        if (published == null || !published.exists()) {
            return false;
        }
        boolean updated = updateTemplateEditorInfo(context, true, published.getAbsolutePath());
        if (updated) {
            sDepthActive = true;
            cleanupOldManagedFiles(published.getName());
            MainHook.log("[Depth]: applied " + published.getAbsolutePath());
        } else {
            published.delete();
        }
        return updated;
    }

    /** Disables lockscreen depth cutout so old subjects never linger over a new wallpaper. */
    static boolean clearDepth(Context context) {
        if (context == null) {
            return false;
        }
        boolean updated = updateTemplateEditorInfo(context, false, "");
        sDepthActive = false;
        cleanupOldManagedFiles(null);
        if (updated) {
            MainHook.log("[Depth]: cleared lockscreen depth");
        }
        return updated;
    }

    private static File writeCutoutFile(Context context, File source, String fileName) {
        File dir = new File(WALLPAPER_DIR);
        File tmp = new File(dir, fileName + ".tmp");
        File target = new File(dir, fileName);
        try {
            copyFile(source, tmp);
            tmp.setReadable(true, false);
            if (!tmp.renameTo(target)) {
                tmp.delete();
                throw new IllegalStateException("rename failed for " + target.getAbsolutePath());
            }
            target.setReadable(true, false);
            return target;
        } catch (Throwable directErr) {
            tmp.delete();
            MainHook.log("[Depth]: direct write failed, trying AOD provider fallback: " + directErr);
            return writeViaAodProvider(context, source, fileName);
        }
    }

    private static File writeViaAodProvider(Context context, File source, String fileName) {
        ParcelFileDescriptor inFd = null;
        try {
            inFd = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY);
            Bundle extras = new Bundle();
            extras.putParcelable("in_fd", inFd);
            extras.putString("file_name", fileName);
            Bundle reply = context.getContentResolver().call(
                    AOD_SETTINGS_URI, AodSubjectExtractor.METHOD_WRITE_DEPTH_FILE, null, extras);
            if (reply != null && reply.getBoolean("ok", false)) {
                String path = reply.getString("path");
                if (path != null && !path.isEmpty()) {
                    return new File(path);
                }
            }
            MainHook.log("[Depth]: AOD write fallback failed: "
                    + (reply != null ? reply.getString("error") : "null reply"));
        } catch (Throwable t) {
            MainHook.logError("[Depth]: AOD write fallback threw", t);
        } finally {
            closeQuietly(inFd);
        }
        return null;
    }

    private static boolean updateTemplateEditorInfo(Context context, boolean enable, String cropPath) {
        try {
            ContentResolver cr = context.getContentResolver();
            String raw = Settings.Secure.getString(cr, SETTING_KEY);
            if (raw != null && !raw.isEmpty() && raw.charAt(0) == '\uFEFF') {
                raw = raw.substring(1);
            }
            JSONObject root = (raw == null || raw.isEmpty()) ? new JSONObject() : new JSONObject(raw);
            JSONObject lock = root.optJSONObject("lockscreenInfo");
            if (lock == null) {
                if (!enable) {
                    return false;
                }
                lock = new JSONObject();
                root.put("lockscreenInfo", lock);
            }
            JSONObject wp = lock.optJSONObject("wallpaperInfo");
            if (wp == null) {
                if (!enable) {
                    return false;
                }
                wp = new JSONObject();
                wp.put("infoType", "LOCK_WALLPAPER");
                wp.put("resourceType", "image");
                lock.put("wallpaperInfo", wp);
            }
            if (!enable) {
                boolean wasSupport = wp.optBoolean("supportSubject", false);
                String oldCrop = wp.optString("cropSubject", "");
                int oldMagic = wp.optInt("magicType", 0);
                int oldEffectType = Settings.Secure.getInt(cr, EFFECT_TYPE_KEY, 0);
                if (!wasSupport && oldCrop.isEmpty() && oldMagic != MAGIC_TYPE_DEPTH) {
                    if (oldEffectType == EFFECT_TYPE_DEPTH) {
                        Settings.Secure.putInt(cr, EFFECT_TYPE_KEY, 0);
                        return true;
                    }
                    return false;
                }
                wp.put("supportSubject", false);
                wp.put("cropSubject", "");
                if (oldMagic == MAGIC_TYPE_DEPTH) {
                    wp.put("magicType", MAGIC_TYPE_NONE);
                }
            } else {
                wp.put("supportSubject", true);
                wp.put("cropSubject", cropPath);
                wp.put("magicType", MAGIC_TYPE_DEPTH);
                JSONObject hierarchy = wp.optJSONObject("largeScreenHierarchyEnable");
                if (hierarchy == null) {
                    hierarchy = new JSONObject();
                }
                ensureDefaultTrue(hierarchy, "largeScreenPortHierarchyEnable");
                ensureDefaultTrue(hierarchy, "largeScreenLandHierarchyEnable");
                ensureDefaultTrue(hierarchy, "largeScreenPortWithNotificationHierarchyEnable");
                ensureDefaultTrue(hierarchy, "largeScreenLandWithNotificationHierarchyEnable");
                ensureDefaultTrue(hierarchy, "smallScreenHierarchyEnable");
                ensureDefaultTrue(hierarchy, "smallScreenWithNotificationHierarchyEnable");
                wp.put("largeScreenHierarchyEnable", hierarchy);
            }
            root.put("updateTemplate", System.currentTimeMillis());
            boolean putOk = Settings.Secure.putString(cr, SETTING_KEY, root.toString());
            if (!putOk) {
                MainHook.log("[Depth]: Settings.Secure.putString returned false");
                return false;
            }
            if (enable) {
                Settings.Secure.putInt(cr, EFFECT_TYPE_KEY, EFFECT_TYPE_DEPTH);
            } else {
                int oldEffectType = Settings.Secure.getInt(cr, EFFECT_TYPE_KEY, 0);
                if (oldEffectType == EFFECT_TYPE_DEPTH) {
                    Settings.Secure.putInt(cr, EFFECT_TYPE_KEY, 0);
                }
            }
            return true;
        } catch (Throwable t) {
            MainHook.logError("[Depth]: updateTemplateEditorInfo failed", t);
            return false;
        }
    }

    private static void ensureDefaultTrue(JSONObject obj, String key) throws Exception {
        if (!obj.has(key)) {
            obj.put(key, true);
        }
    }

    private static void cleanupOldManagedFiles(String keepName) {
        try {
            File dir = new File(WALLPAPER_DIR);
            File[] files = dir.listFiles();
            if (files == null) {
                return;
            }
            for (File f : files) {
                String n = f.getName();
                if (n.startsWith(MANAGED_PREFIX) && n.endsWith(".webp") && !n.equals(keepName)) {
                    f.delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String sanitizeTag(String tag) {
        if (tag == null || tag.isEmpty()) {
            return "manual";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tag.length() && sb.length() < 24; i++) {
            char c = tag.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        return sb.length() == 0 ? "manual" : sb.toString();
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        }
    }

    private static void closeQuietly(ParcelFileDescriptor fd) {
        if (fd != null) {
            try {
                fd.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
