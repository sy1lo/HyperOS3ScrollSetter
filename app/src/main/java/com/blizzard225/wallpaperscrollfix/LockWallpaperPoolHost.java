package com.blizzard225.wallpaperscrollfix;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lockscreen wallpaper pool host running persistently inside com.miui.miwallpaper.
 * Stores copied pool images + cached RGBA WebP subject cutouts in files/lock_pool/,
 * rotates strictly which=2 (lockscreen) on ACTION_SCREEN_OFF without touching desktop,
 * and auto-pauses when the user manually applies a new lockscreen wallpaper.
 */
final class LockWallpaperPoolHost {

    static final String ACTION_ADD = "com.blizzard225.wallpapersetter.ACTION_LOCK_POOL_ADD";
    static final String ACTION_REMOVE = "com.blizzard225.wallpapersetter.ACTION_LOCK_POOL_REMOVE";
    static final String ACTION_CONFIG = "com.blizzard225.wallpapersetter.ACTION_LOCK_POOL_CONFIG";
    static final String ACTION_NEXT = "com.blizzard225.wallpapersetter.ACTION_LOCK_POOL_NEXT";
    static final String ACTION_EXTRACT = "com.blizzard225.wallpapersetter.ACTION_LOCK_POOL_EXTRACT";
    static final String ACTION_QUERY = "com.blizzard225.wallpapersetter.ACTION_LOCK_POOL_QUERY";
    static final String ACTION_STATE = "com.blizzard225.wallpapersetter.ACTION_LOCK_POOL_STATE";

    static final int DEPTH_INHERIT = 0;
    static final int DEPTH_FORCE_ON = 1;
    static final int DEPTH_FORCE_OFF = 2;

    static final int SUBJECT_NONE = 0;
    static final int SUBJECT_PROCESSING = 1;
    static final int SUBJECT_READY = 2;
    static final int SUBJECT_NO_SUBJECT = 3;
    static final int SUBJECT_ERROR = 4;

    private static final int WHICH_LOCK = 2;
    /** Wait until Display.STATE_OFF stays dark (skips quick wake toggles and DOZE transitions). */
    private static final long SCREEN_OFF_SETTLE_MS = 650L;

    private static final Object LOCK = new Object();
    private static final Random RANDOM = new Random();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService POOL_EXECUTOR = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "ws-lock-pool"));
    private static final ExecutorService EXTRACT_EXECUTOR = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "ws-lock-pool-extract"));

    private static boolean sInitialized;
    private static PoolState sState = new PoolState();
    private static volatile boolean sNeedsSwitchThisLockCycle = true;
    private static volatile Context sAppContext;
    private static DisplayManager.DisplayListener sDisplayListener;
    private static final Runnable PENDING_OFF_SWITCH = () -> {
        Context ctx = sAppContext;
        if (ctx != null) {
            attemptHiddenOffSwitch(ctx);
        }
    };

    private LockWallpaperPoolHost() {
    }

    private static final class PoolItem {
        String id;
        long addedAt;
        String file;
        int depthMode;
        int subjectStatus;
        String subjectFile;

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("addedAt", addedAt);
            o.put("file", file);
            o.put("depthMode", depthMode);
            o.put("subjectStatus", subjectStatus);
            o.put("subjectFile", subjectFile != null ? subjectFile : "");
            return o;
        }

        static PoolItem fromJson(JSONObject o) {
            PoolItem it = new PoolItem();
            it.id = o.optString("id", "");
            it.addedAt = o.optLong("addedAt", 0L);
            it.file = o.optString("file", it.id + ".png");
            it.depthMode = o.optInt("depthMode", DEPTH_INHERIT);
            it.subjectStatus = o.optInt("subjectStatus", SUBJECT_NONE);
            it.subjectFile = o.optString("subjectFile", it.id + "_subject.webp");
            return it;
        }
    }

    private static final class PoolState {
        boolean enabled;
        boolean pausedByManual;
        boolean defaultDepth;
        String currentId = "";
        final List<PoolItem> items = new ArrayList<>();

        JSONObject toJson() throws Exception {
            JSONObject root = new JSONObject();
            root.put("enabled", enabled);
            root.put("pausedByManual", pausedByManual);
            root.put("defaultDepth", defaultDepth);
            root.put("currentId", currentId != null ? currentId : "");
            JSONArray arr = new JSONArray();
            for (PoolItem it : items) {
                arr.put(it.toJson());
            }
            root.put("items", arr);
            return root;
        }

        static PoolState fromJson(JSONObject root) {
            PoolState s = new PoolState();
            s.enabled = root.optBoolean("enabled", false);
            s.pausedByManual = root.optBoolean("pausedByManual", false);
            s.defaultDepth = root.optBoolean("defaultDepth", false);
            s.currentId = root.optString("currentId", "");
            JSONArray arr = root.optJSONArray("items");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) {
                        PoolItem it = PoolItem.fromJson(o);
                        if (!it.id.isEmpty()) {
                            s.items.add(it);
                        }
                    }
                }
            }
            return s;
        }
    }

    static void init(Context context) {
        synchronized (LOCK) {
            if (sInitialized) {
                return;
            }
            sInitialized = true;
            sAppContext = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            loadStateLocked(sAppContext);
        }
        registerDisplayListener(sAppContext);
        LockscreenDepthApplier.syncActiveState(sAppContext);
        MainHook.log("[LockPool]: init enabled=" + sState.enabled
                + " defaultDepth=" + sState.defaultDepth
                + " count=" + sState.items.size()
                + " current=" + sState.currentId);
    }

    private static void registerDisplayListener(Context context) {
        try {
            DisplayManager dm = context.getSystemService(DisplayManager.class);
            if (dm == null || sDisplayListener != null) {
                return;
            }
            sDisplayListener = new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId != Display.DEFAULT_DISPLAY) {
                        return;
                    }
                    Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
                    int state = d != null ? d.getState() : Display.STATE_UNKNOWN;
                    if (state == Display.STATE_ON) {
                        cancelPendingOffSwitch();
                        sNeedsSwitchThisLockCycle = true;
                    } else if (state == Display.STATE_OFF) {
                        scheduleOffSwitchIfReady(context);
                    } else {
                        // Cancel while DOZE/AOD/turning-on so swap never runs while lit.
                        cancelPendingOffSwitch();
                    }
                }
            };
            dm.registerDisplayListener(sDisplayListener, MAIN_HANDLER);
            MainHook.log("[LockPool]: registered DisplayListener OK");
        } catch (Throwable t) {
            MainHook.logError("[LockPool]: registerDisplayListener failed", t);
        }
    }

    private static boolean isScreenTrulyOff(Context context) {
        try {
            PowerManager pm = context.getSystemService(PowerManager.class);
            if (pm != null && pm.isInteractive()) {
                return false;
            }
            DisplayManager dm = context.getSystemService(DisplayManager.class);
            if (dm == null) {
                return false;
            }
            Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
            return d != null && d.getState() == Display.STATE_OFF;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void cancelPendingOffSwitch() {
        MAIN_HANDLER.removeCallbacks(PENDING_OFF_SWITCH);
    }

    private static void scheduleOffSwitchIfReady(Context context) {
        if (!sNeedsSwitchThisLockCycle) {
            return;
        }
        boolean canSwitch;
        synchronized (LOCK) {
            canSwitch = sState.enabled && sState.items.size() >= 2;
        }
        if (!canSwitch || !isScreenTrulyOff(context)) {
            return;
        }
        cancelPendingOffSwitch();
        MAIN_HANDLER.postDelayed(PENDING_OFF_SWITCH, SCREEN_OFF_SETTLE_MS);
    }

    private static void attemptHiddenOffSwitch(Context context) {
        if (!sNeedsSwitchThisLockCycle || !isScreenTrulyOff(context)) {
            MainHook.log("[LockPool]: deferred off-switch (screen not truly OFF)");
            return;
        }
        switchNext(context, false);
    }

    static boolean isPoolAction(String action) {
        return ACTION_ADD.equals(action)
                || ACTION_REMOVE.equals(action)
                || ACTION_CONFIG.equals(action)
                || ACTION_NEXT.equals(action)
                || ACTION_EXTRACT.equals(action)
                || ACTION_QUERY.equals(action);
    }

    static void handleBroadcast(Context context, Intent intent) {
        init(context);
        String action = intent.getAction();
        if (ACTION_ADD.equals(action)) {
            handleAdd(context, intent);
        } else if (ACTION_REMOVE.equals(action)) {
            handleRemove(context, intent);
        } else if (ACTION_CONFIG.equals(action)) {
            handleConfig(context, intent);
        } else if (ACTION_NEXT.equals(action)) {
            switchNext(context, true);
        } else if (ACTION_EXTRACT.equals(action)) {
            String itemId = intent.getStringExtra("item_id");
            queueExtractionForMissing(context, itemId, true);
        } else if (ACTION_QUERY.equals(action)) {
            broadcastState(context, null);
        }
    }

    static void onScreenOn(Context context) {
        init(context);
        cancelPendingOffSwitch();
        sNeedsSwitchThisLockCycle = true;
    }

    static void onScreenOff(Context context) {
        init(context);
        // Do not re-arm sNeedsSwitchThisLockCycle here; delayed ACTION_SCREEN_OFF must not
        // double-switch after a Display.STATE_OFF switch already completed in this lock cycle.
        scheduleOffSwitchIfReady(context);
    }

    /** Called after a manual lockscreen wallpaper (image or video) apply succeeds. */
    static boolean onManualLockscreenApplied(Context context) {
        init(context);
        boolean paused = false;
        synchronized (LOCK) {
            if (sState.enabled) {
                sState.enabled = false;
                sState.pausedByManual = true;
                saveStateLocked(context);
                paused = true;
            }
        }
        if (paused) {
            MainHook.log("[LockPool]: auto-paused due to manual lockscreen apply");
            broadcastState(context, "已自动暂停锁屏壁纸轮换，避免覆盖刚设置的锁屏壁纸");
        }
        return paused;
    }

    private static void handleAdd(Context context, Intent intent) {
        final String id = sanitizeId(intent.getStringExtra("item_id"));
        final String uriStr = intent.getStringExtra("image_uri");
        final int depthMode = clampDepthMode(intent.getIntExtra("depth_mode", DEPTH_INHERIT));
        final boolean replace = intent.getBooleanExtra("replace", false);
        if (id == null || uriStr == null || uriStr.isEmpty()) {
            MainHook.log("[LockPool]: add ignored (bad args)");
            return;
        }
        POOL_EXECUTOR.execute(() -> {
            try {
                File dir = poolDir(context);
                if (!dir.exists() && !dir.mkdirs()) {
                    broadcastState(context, "壁纸池目录创建失败");
                    return;
                }
                String fileName = id + ".png";
                File tmp = new File(dir, fileName + ".tmp");
                File target = new File(dir, fileName);
                try (InputStream in = context.getContentResolver().openInputStream(Uri.parse(uriStr));
                     OutputStream out = new FileOutputStream(tmp)) {
                    if (in == null) {
                        throw new IllegalStateException("openInputStream returned null");
                    }
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    out.flush();
                }
                if (tmp.length() <= 0) {
                    tmp.delete();
                    throw new IllegalStateException("empty image");
                }
                if (target.exists()) {
                    target.delete();
                }
                if (!tmp.renameTo(target)) {
                    tmp.delete();
                    throw new IllegalStateException("rename failed");
                }
                boolean needExtract;
                synchronized (LOCK) {
                    PoolItem existing = findItemLocked(id);
                    if (existing != null) {
                        existing.file = fileName;
                        if (replace) {
                            File oldSub = new File(dir, existing.subjectFile);
                            if (oldSub.exists()) {
                                oldSub.delete();
                            }
                            existing.subjectStatus = SUBJECT_NONE;
                        }
                        if (intent.hasExtra("depth_mode")) {
                            existing.depthMode = depthMode;
                        }
                        needExtract = effectiveDepthLocked(existing)
                                && (existing.subjectStatus == SUBJECT_NONE || existing.subjectStatus == SUBJECT_ERROR);
                    } else {
                        PoolItem it = new PoolItem();
                        it.id = id;
                        it.addedAt = System.currentTimeMillis();
                        it.file = fileName;
                        it.depthMode = depthMode;
                        it.subjectStatus = SUBJECT_NONE;
                        it.subjectFile = id + "_subject.webp";
                        sState.items.add(it);
                        needExtract = effectiveDepthLocked(it);
                    }
                    saveStateLocked(context);
                }
                broadcastState(context, replace ? "已更新裁切" : null);
                if (needExtract) {
                    queueExtractionForMissing(context, id, false);
                }
                MainHook.log("[LockPool]: added id=" + id + " replace=" + replace
                        + " needExtract=" + needExtract);
            } catch (Throwable t) {
                MainHook.logError("[LockPool]: add failed id=" + id, t);
                broadcastState(context, "同步到壁纸宿主失败：" + t.getMessage());
            }
        });
    }

    private static void handleRemove(Context context, Intent intent) {
        final String id = sanitizeId(intent.getStringExtra("item_id"));
        if (id == null) {
            return;
        }
        POOL_EXECUTOR.execute(() -> {
            synchronized (LOCK) {
                PoolItem it = findItemLocked(id);
                if (it != null) {
                    File dir = poolDir(context);
                    new File(dir, it.file).delete();
                    if (it.subjectFile != null && !it.subjectFile.isEmpty()) {
                        new File(dir, it.subjectFile).delete();
                    }
                    sState.items.remove(it);
                    if (id.equals(sState.currentId)) {
                        sState.currentId = "";
                    }
                    if (sState.items.size() < 2 && sState.enabled) {
                        sState.enabled = false;
                    }
                    saveStateLocked(context);
                }
            }
            broadcastState(context, null);
        });
    }

    private static void handleConfig(Context context, Intent intent) {
        POOL_EXECUTOR.execute(() -> {
            String toast = null;
            List<String> toExtract = new ArrayList<>();
            synchronized (LOCK) {
                if (intent.hasExtra("enabled")) {
                    boolean want = intent.getBooleanExtra("enabled", false);
                    if (want && sState.items.size() < 2) {
                        sState.enabled = false;
                        toast = "至少添加 2 张壁纸才能开启轮换";
                    } else {
                        sState.enabled = want;
                        if (want) {
                            sState.pausedByManual = false;
                        }
                    }
                }
                if (intent.hasExtra("default_depth")) {
                    sState.defaultDepth = intent.getBooleanExtra("default_depth", false);
                }
                if (intent.hasExtra("item_id") && intent.hasExtra("depth_mode")) {
                    String id = sanitizeId(intent.getStringExtra("item_id"));
                    PoolItem it = id != null ? findItemLocked(id) : null;
                    if (it != null) {
                        it.depthMode = clampDepthMode(intent.getIntExtra("depth_mode", DEPTH_INHERIT));
                    }
                }
                File dir = poolDir(context);
                for (PoolItem it : sState.items) {
                    if (effectiveDepthLocked(it)
                            && (it.subjectStatus == SUBJECT_NONE
                            || it.subjectStatus == SUBJECT_ERROR
                            || (it.subjectStatus == SUBJECT_READY && !new File(dir, it.subjectFile).exists()))) {
                        toExtract.add(it.id);
                    }
                }
                saveStateLocked(context);
            }
            broadcastState(context, toast);
            for (String id : toExtract) {
                queueExtractionForMissing(context, id, false);
            }
        });
    }

    private static void queueExtractionForMissing(Context context, String targetId, boolean force) {
        EXTRACT_EXECUTOR.execute(() -> {
            List<String> ids = new ArrayList<>();
            synchronized (LOCK) {
                File dir = poolDir(context);
                for (PoolItem it : sState.items) {
                    if (targetId != null && !targetId.isEmpty() && !targetId.equals(it.id)) {
                        continue;
                    }
                    if (!force && !effectiveDepthLocked(it)) {
                        continue;
                    }
                    boolean readyFileMissing = it.subjectStatus == SUBJECT_READY
                            && (it.subjectFile == null || it.subjectFile.isEmpty()
                            || !new File(dir, it.subjectFile).exists());
                    if (force || readyFileMissing || it.subjectStatus == SUBJECT_NONE
                            || it.subjectStatus == SUBJECT_ERROR) {
                        it.subjectStatus = SUBJECT_PROCESSING;
                        ids.add(it.id);
                    }
                }
                if (!ids.isEmpty()) {
                    saveStateLocked(context);
                }
            }
            if (ids.isEmpty()) {
                return;
            }
            broadcastState(context, null);
            for (String id : ids) {
                File src;
                File out;
                synchronized (LOCK) {
                    PoolItem it = findItemLocked(id);
                    if (it == null) {
                        continue;
                    }
                    File dir = poolDir(context);
                    src = new File(dir, it.file);
                    out = new File(dir, it.subjectFile);
                }
                LockscreenDepthApplier.ExtractResult res =
                        LockscreenDepthApplier.extractSubject(context, src, out, SystemClock.elapsedRealtime());
                synchronized (LOCK) {
                    PoolItem it = findItemLocked(id);
                    if (it != null) {
                        if (!res.ok) {
                            it.subjectStatus = SUBJECT_ERROR;
                        } else if (res.hasSubject) {
                            it.subjectStatus = SUBJECT_READY;
                        } else {
                            it.subjectStatus = SUBJECT_NO_SUBJECT;
                        }
                        saveStateLocked(context);
                    }
                }
                broadcastState(context, null);
            }
        });
    }

    private static void switchNext(Context context, boolean manualTrigger) {
        POOL_EXECUTOR.execute(() -> {
            String chosenId;
            String chosenFile;
            String chosenSubject;
            boolean wantDepth;
            int subjectStatus;
            synchronized (LOCK) {
                int n = sState.items.size();
                if (n == 0) {
                    if (manualTrigger) {
                        broadcastState(context, "壁纸池为空，请先添加图片");
                    }
                    return;
                }
                if (!manualTrigger && (!sState.enabled || n < 2)) {
                    return;
                }
                PoolItem chosen;
                if (n == 1) {
                    chosen = sState.items.get(0);
                } else {
                    List<PoolItem> candidates = new ArrayList<>(n);
                    for (PoolItem it : sState.items) {
                        if (!it.id.equals(sState.currentId)) {
                            candidates.add(it);
                        }
                    }
                    chosen = candidates.isEmpty()
                            ? sState.items.get(RANDOM.nextInt(n))
                            : candidates.get(RANDOM.nextInt(candidates.size()));
                }
                chosenId = chosen.id;
                chosenFile = chosen.file;
                chosenSubject = chosen.subjectFile;
                wantDepth = effectiveDepthLocked(chosen);
                subjectStatus = chosen.subjectStatus;
            }

            File dir = poolDir(context);
            File imgFile = new File(dir, chosenFile);
            if (!imgFile.exists()) {
                MainHook.log("[LockPool]: missing image file " + imgFile.getAbsolutePath());
                if (manualTrigger) {
                    broadcastState(context, "图片文件缺失，请重新添加");
                }
                return;
            }
            boolean subjectReady = subjectStatus == SUBJECT_READY;
            File subjectFile = (wantDepth && subjectReady && chosenSubject != null && !chosenSubject.isEmpty())
                    ? new File(dir, chosenSubject)
                    : null;
            if (subjectFile != null && !subjectFile.exists()) {
                subjectFile = null;
                queueExtractionForMissing(context, chosenId, false);
            } else if (wantDepth && (subjectStatus == SUBJECT_NONE || subjectStatus == SUBJECT_ERROR)) {
                queueExtractionForMissing(context, chosenId, false);
            }

            Bitmap bitmap = null;
            try {
                bitmap = BitmapFactory.decodeFile(imgFile.getAbsolutePath(), WallpaperDarkApplier.p3Options());
                if (bitmap == null) {
                    throw new IllegalStateException("decode failed: " + imgFile.getName());
                }
                if (bitmap.getConfig() != Bitmap.Config.ARGB_8888) {
                    Bitmap converted = bitmap.copy(Bitmap.Config.ARGB_8888, false);
                    if (converted != null) {
                        bitmap.recycle();
                        bitmap = converted;
                    }
                }
                Class<?> mgrClass = XH.findClass(MainHook.MIUI_MGR_CLASS, context.getClassLoader());
                Object mgr = WallpaperDarkApplier.ensureManagerReady(context, mgrClass);
                if (!manualTrigger && !isScreenTrulyOff(context)) {
                    MainHook.log("[LockPool]: aborted switch before commit (screen woke up)");
                    return;
                }
                boolean applyDepth = subjectFile != null;
                int effectId = applyDepth ? LockscreenDepthApplier.MAGIC_TYPE_DEPTH : 0;
                WallpaperDarkApplier.setImageNoDarken(mgr, bitmap, WHICH_LOCK, effectId, -1, applyDepth);
                if (applyDepth) {
                    if (!LockscreenDepthApplier.applyDepth(context, subjectFile, chosenId)) {
                        LockscreenDepthApplier.clearDepth(context);
                    }
                } else {
                    LockscreenDepthApplier.clearDepth(context);
                }
                if (!manualTrigger) {
                    sNeedsSwitchThisLockCycle = false;
                }
                synchronized (LOCK) {
                    sState.currentId = chosenId;
                    saveStateLocked(context);
                }
                MainHook.log("[LockPool]: switched lockscreen -> " + chosenId
                        + " depth=" + applyDepth + " manual=" + manualTrigger);
                broadcastState(context, manualTrigger
                        ? (applyDepth ? "已切换锁屏壁纸（已启用景深）" : "已切换锁屏壁纸")
                        : null);
            } catch (Throwable t) {
                MainHook.logError("[LockPool]: switchNext failed id=" + chosenId, t);
                if (manualTrigger) {
                    broadcastState(context, "切换失败：" + t.getMessage());
                }
            } finally {
                if (bitmap != null) {
                    try {
                        bitmap.recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private static boolean effectiveDepthLocked(PoolItem it) {
        if (it.depthMode == DEPTH_FORCE_ON) {
            return true;
        }
        if (it.depthMode == DEPTH_FORCE_OFF) {
            return false;
        }
        return sState.defaultDepth;
    }

    private static PoolItem findItemLocked(String id) {
        for (PoolItem it : sState.items) {
            if (id.equals(it.id)) {
                return it;
            }
        }
        return null;
    }

    private static int clampDepthMode(int mode) {
        return (mode >= DEPTH_INHERIT && mode <= DEPTH_FORCE_OFF) ? mode : DEPTH_INHERIT;
    }

    private static String sanitizeId(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 64) {
            return null;
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) {
                return null;
            }
        }
        return raw;
    }

    private static File poolDir(Context context) {
        return new File(context.getFilesDir(), "lock_pool");
    }

    private static File stateFile(Context context) {
        return new File(poolDir(context), "pool.json");
    }

    private static void loadStateLocked(Context context) {
        File f = stateFile(context);
        if (!f.exists()) {
            sState = new PoolState();
            return;
        }
        try (InputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            sState = PoolState.fromJson(new JSONObject(out.toString(StandardCharsets.UTF_8.name())));
            // Reset transient PROCESSING status left over from a killed process.
            File dir = poolDir(context);
            for (PoolItem it : sState.items) {
                if (it.subjectStatus == SUBJECT_PROCESSING) {
                    it.subjectStatus = new File(dir, it.subjectFile).exists()
                            ? SUBJECT_READY : SUBJECT_NONE;
                }
            }
        } catch (Throwable t) {
            MainHook.logError("[LockPool]: loadState failed", t);
            sState = new PoolState();
        }
    }

    private static void saveStateLocked(Context context) {
        try {
            File dir = poolDir(context);
            if (!dir.exists() && !dir.mkdirs()) {
                return;
            }
            File tmp = new File(dir, "pool.json.tmp");
            File target = stateFile(context);
            byte[] bytes = sState.toJson().toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
                out.flush();
            }
            if (target.exists()) {
                target.delete();
            }
            tmp.renameTo(target);
        } catch (Throwable t) {
            MainHook.logError("[LockPool]: saveState failed", t);
        }
    }

    private static void broadcastState(Context context, String toast) {
        try {
            String json;
            boolean paused;
            synchronized (LOCK) {
                json = sState.toJson().toString();
                paused = sState.pausedByManual;
            }
            Intent result = new Intent(ACTION_STATE)
                    .setPackage(MainHook.SETTER_PKG)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            result.putExtra("state_json", json);
            result.putExtra("paused_by_manual", paused);
            if (toast != null && !toast.isEmpty()) {
                result.putExtra("toast", toast);
            }
            context.sendBroadcast(result);
        } catch (Throwable t) {
            MainHook.logError("[LockPool]: broadcastState failed", t);
        }
    }
}
