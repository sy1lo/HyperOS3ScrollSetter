package com.blizzard225.wallpapersetter

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** App-side metadata mirror and broadcast helper for the lockscreen wallpaper pool. */
object LockPoolStore {

    data class PoolItem(
        val id: String,
        val addedAt: Long,
        val file: String,
        val depthMode: Int,
        val subjectStatus: Int,
        val subjectFile: String
    )

    data class PoolState(
        val enabled: Boolean = false,
        val pausedByManual: Boolean = false,
        val defaultDepth: Boolean = false,
        val currentId: String = "",
        val items: List<PoolItem> = emptyList()
    ) {
        fun effectiveDepth(item: PoolItem): Boolean = when (item.depthMode) {
            AppContracts.DEPTH_FORCE_ON -> true
            AppContracts.DEPTH_FORCE_OFF -> false
            else -> defaultDepth
        }
    }

    private const val PREFS_NAME = "lock_pool_ui_prefs"
    private const val KEY_LAST_STATE = "last_state_json"

    fun poolDir(context: Context): File = File(context.filesDir, "lock_pool").apply { mkdirs() }

    fun imageFile(context: Context, id: String): File = File(poolDir(context), "$id.png")

    fun saveCachedState(context: Context, stateJson: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_STATE, stateJson)
            .apply()
    }

    fun loadCachedState(context: Context): PoolState {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_STATE, null)
        return parseState(raw)
    }

    fun parseState(raw: String?): PoolState {
        if (raw.isNullOrEmpty()) return PoolState()
        return try {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("items") ?: JSONArray()
            val items = mutableListOf<PoolItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (id.isEmpty()) continue
                items.add(
                    PoolItem(
                        id = id,
                        addedAt = o.optLong("addedAt", 0L),
                        file = o.optString("file", "$id.png"),
                        depthMode = o.optInt("depthMode", AppContracts.DEPTH_INHERIT),
                        subjectStatus = o.optInt("subjectStatus", AppContracts.SUBJECT_NONE),
                        subjectFile = o.optString("subjectFile", "${id}_subject.webp")
                    )
                )
            }
            PoolState(
                enabled = root.optBoolean("enabled", false),
                pausedByManual = root.optBoolean("pausedByManual", false),
                defaultDepth = root.optBoolean("defaultDepth", false),
                currentId = root.optString("currentId", ""),
                items = items
            )
        } catch (_: Exception) {
            PoolState()
        }
    }

    fun screenPortraitSize(context: Context): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        val w: Int
        val h: Int
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.maximumWindowMetrics.bounds
            w = bounds.width()
            h = bounds.height()
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            w = dm.widthPixels
            h = dm.heightPixels
        }
        return minOf(w, h).coerceAtLeast(720) to maxOf(w, h).coerceAtLeast(1280)
    }

    fun centerCropToScreen(context: Context, src: Bitmap): Bitmap {
        val (targetW, targetH) = screenPortraitSize(context)
        val targetRatio = targetW.toFloat() / targetH.toFloat()
        val srcRatio = src.width.toFloat() / src.height.toFloat()
        val cropW: Int
        val cropH: Int
        if (srcRatio > targetRatio) {
            cropH = src.height
            cropW = (cropH * targetRatio).toInt().coerceIn(1, src.width)
        } else {
            cropW = src.width
            cropH = (cropW / targetRatio).toInt().coerceIn(1, src.height)
        }
        val x = ((src.width - cropW) / 2).coerceAtLeast(0)
        val y = ((src.height - cropH) / 2).coerceAtLeast(0)
        val cropped = if (x == 0 && y == 0 && cropW == src.width && cropH == src.height) {
            src
        } else {
            Bitmap.createBitmap(src, x, y, cropW, cropH)
        }
        return if (cropped.width > targetW || cropped.height > targetH) {
            val scaled = Bitmap.createScaledBitmap(cropped, targetW, targetH, true)
            if (cropped !== src && cropped !== scaled) cropped.recycle()
            scaled
        } else {
            cropped
        }
    }

    fun encodePngP3(bitmap: Bitmap, outFile: File) {
        val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        val src = if (bitmap.colorSpace == p3 && bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            val out = Bitmap.createBitmap(
                bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888, true, p3
            )
            Canvas(out).drawBitmap(bitmap, 0f, 0f, null)
            out
        }
        try {
            val tmp = File(outFile.absolutePath + ".tmp")
            tmp.outputStream().use {
                if (!src.compress(Bitmap.CompressFormat.PNG, 0, it)) {
                    throw IOException("PNG 编码失败")
                }
            }
            if (tmp.length() <= 0L) {
                tmp.delete()
                throw IOException("PNG 输出为空")
            }
            if (outFile.exists()) outFile.delete()
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (src !== bitmap) src.recycle()
        }
    }

    fun sendQuery(context: Context) {
        context.sendBroadcast(
            Intent(AppContracts.ACTION_LOCK_POOL_QUERY).setPackage(AppContracts.WALLPAPER_PKG)
        )
    }

    fun sendAdd(
        context: Context,
        itemId: String,
        file: File,
        depthMode: Int = AppContracts.DEPTH_INHERIT,
        replace: Boolean = false
    ) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        context.grantUriPermission(
            AppContracts.WALLPAPER_PKG, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
        val intent = Intent(AppContracts.ACTION_LOCK_POOL_ADD)
            .setPackage(AppContracts.WALLPAPER_PKG)
            .putExtra("item_id", itemId)
            .putExtra("image_uri", uri.toString())
            .putExtra("depth_mode", depthMode)
            .putExtra("replace", replace)
        context.sendBroadcast(intent)
    }

    fun sendRemove(context: Context, itemId: String) {
        imageFile(context, itemId).delete()
        context.sendBroadcast(
            Intent(AppContracts.ACTION_LOCK_POOL_REMOVE)
                .setPackage(AppContracts.WALLPAPER_PKG)
                .putExtra("item_id", itemId)
        )
    }

    fun sendConfigEnabled(context: Context, enabled: Boolean) {
        context.sendBroadcast(
            Intent(AppContracts.ACTION_LOCK_POOL_CONFIG)
                .setPackage(AppContracts.WALLPAPER_PKG)
                .putExtra("enabled", enabled)
        )
    }

    fun sendConfigDefaultDepth(context: Context, defaultDepth: Boolean) {
        context.sendBroadcast(
            Intent(AppContracts.ACTION_LOCK_POOL_CONFIG)
                .setPackage(AppContracts.WALLPAPER_PKG)
                .putExtra("default_depth", defaultDepth)
        )
    }

    fun sendConfigItemDepth(context: Context, itemId: String, depthMode: Int) {
        context.sendBroadcast(
            Intent(AppContracts.ACTION_LOCK_POOL_CONFIG)
                .setPackage(AppContracts.WALLPAPER_PKG)
                .putExtra("item_id", itemId)
                .putExtra("depth_mode", depthMode)
        )
    }

    fun sendExtract(context: Context, itemId: String? = null) {
        val intent = Intent(AppContracts.ACTION_LOCK_POOL_EXTRACT)
            .setPackage(AppContracts.WALLPAPER_PKG)
        if (!itemId.isNullOrEmpty()) intent.putExtra("item_id", itemId)
        context.sendBroadcast(intent)
    }

    fun sendNext(context: Context) {
        context.sendBroadcast(
            Intent(AppContracts.ACTION_LOCK_POOL_NEXT).setPackage(AppContracts.WALLPAPER_PKG)
        )
    }

    fun depthModeLabel(mode: Int): String = when (mode) {
        AppContracts.DEPTH_FORCE_ON -> "景深：开"
        AppContracts.DEPTH_FORCE_OFF -> "景深：关"
        else -> "景深：默认"
    }

    fun subjectStatusLabel(state: PoolState, item: PoolItem): String {
        val want = state.effectiveDepth(item)
        return when (item.subjectStatus) {
            AppContracts.SUBJECT_PROCESSING -> "景深生成中…"
            AppContracts.SUBJECT_READY -> if (want) "已生成景深" else "已缓存（未启用）"
            AppContracts.SUBJECT_NO_SUBJECT -> if (want) "无主体 · 静态" else "未启用景深"
            AppContracts.SUBJECT_ERROR -> if (want) "提取失败 · 点重试" else "未启用景深"
            else -> if (want) "待生成景深" else "未启用景深"
        }
    }
}
