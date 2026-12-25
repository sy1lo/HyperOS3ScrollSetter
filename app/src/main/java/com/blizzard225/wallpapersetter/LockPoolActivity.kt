package com.blizzard225.wallpapersetter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import com.google.android.material.materialswitch.MaterialSwitch
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/** Dedicated management page for the lockscreen wallpaper pool and depth overrides. */
class LockPoolActivity : AppCompatActivity() {

    private lateinit var swPoolEnabled: MaterialSwitch
    private lateinit var swPoolDefaultDepth: MaterialSwitch
    private lateinit var tvPoolStatus: TextView
    private lateinit var btnPoolNext: MaterialButton
    private lateinit var tvPoolEmpty: TextView
    private lateinit var rvLockPool: RecyclerView
    private lateinit var adapter: PoolAdapter

    private var state = LockPoolStore.PoolState()
    private var suppressSwitches = false
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val thumbCache = mutableMapOf<String, Pair<Long, Bitmap>>()

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val json = intent.getStringExtra("state_json")
            if (!json.isNullOrEmpty()) {
                LockPoolStore.saveCachedState(this@LockPoolActivity, json)
                state = LockPoolStore.parseState(json)
                render()
            }
            val toast = intent.getStringExtra("toast")
            if (!toast.isNullOrEmpty()) {
                AppToasts.show(this@LockPoolActivity, toast)
            }
        }
    }

    private val multiPicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val uris = mutableListOf<Uri>()
            val clip = data.clipData
            if (clip != null && clip.itemCount > 0) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { uris.add(it) }
                }
            } else {
                data.data?.let { uris.add(it) }
            }
            if (uris.isNotEmpty()) {
                importImages(uris)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DynamicColors.applyToActivityIfAvailable(this)
        setContentView(R.layout.activity_lock_pool)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbarLockPool)
        toolbar.setNavigationOnClickListener { finish() }

        swPoolEnabled = findViewById(R.id.swPoolEnabled)
        swPoolDefaultDepth = findViewById(R.id.swPoolDefaultDepth)
        tvPoolStatus = findViewById(R.id.tvPoolStatus)
        btnPoolNext = findViewById(R.id.btnPoolNext)
        tvPoolEmpty = findViewById(R.id.tvPoolEmpty)
        rvLockPool = findViewById(R.id.rvLockPool)

        adapter = PoolAdapter(
            onTapImage = { item -> showRecropDialog(item) },
            onToggleDepthMode = { item ->
                val next = (item.depthMode + 1) % 3
                LockPoolStore.sendConfigItemDepth(this, item.id, next)
            },
            onTapDepthBadge = { item ->
                if (item.subjectStatus == AppContracts.SUBJECT_ERROR
                    || (state.effectiveDepth(item) && item.subjectStatus != AppContracts.SUBJECT_PROCESSING)
                ) {
                    LockPoolStore.sendExtract(this, item.id)
                    AppToasts.show(this, "已请求重新提取景深")
                }
            },
            onDelete = { item -> confirmDelete(item) }
        )
        rvLockPool.layoutManager = GridLayoutManager(this, 2)
        rvLockPool.adapter = adapter

        findViewById<MaterialButton>(R.id.btnPoolAdd).setOnClickListener { launchMultiPicker() }

        swPoolEnabled.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitches) return@setOnCheckedChangeListener
            if (checked && state.items.size < 2) {
                suppressSwitches = true
                swPoolEnabled.isChecked = false
                suppressSwitches = false
                AppToasts.show(this, "至少添加 2 张壁纸才能开启轮换")
                return@setOnCheckedChangeListener
            }
            LockPoolStore.sendConfigEnabled(this, checked)
        }

        swPoolDefaultDepth.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitches) return@setOnCheckedChangeListener
            LockPoolStore.sendConfigDefaultDepth(this, checked)
        }

        btnPoolNext.setOnClickListener {
            if (state.items.isEmpty()) {
                AppToasts.show(this, "壁纸池为空")
                return@setOnClickListener
            }
            LockPoolStore.sendNext(this)
        }

        state = LockPoolStore.loadCachedState(this)
        render()

        val filter = IntentFilter(AppContracts.ACTION_LOCK_POOL_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(stateReceiver, filter)
        }
    }

    override fun onResume() {
        super.onResume()
        LockPoolStore.sendQuery(this)
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: Exception) {
        }
        ioExecutor.shutdownNow()
        thumbCache.values.forEach { (_, bmp) ->
            if (!bmp.isRecycled) bmp.recycle()
        }
        thumbCache.clear()
        super.onDestroy()
    }

    private fun launchMultiPicker() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            multiPicker.launch(Intent.createChooser(intent, "选择锁屏壁纸（可多选）"))
        } catch (t: Exception) {
            AppToasts.show(this, "无法打开图片选择器：${t.message}")
        }
    }

    private fun importImages(uris: List<Uri>) {
        AppToasts.show(this, "正在导入 ${uris.size} 张图片…")
        ioExecutor.execute {
            var ok = 0
            for (uri in uris) {
                try {
                    val decoded = WallpaperBitmap.decodeUri(this, uri) ?: continue
                    val cropped = LockPoolStore.centerCropToScreen(this, decoded)
                    val id = UUID.randomUUID().toString()
                    val outFile = LockPoolStore.imageFile(this, id)
                    LockPoolStore.encodePngP3(cropped, outFile)
                    if (cropped !== decoded) cropped.recycle()
                    decoded.recycle()
                    LockPoolStore.sendAdd(this, id, outFile, AppContracts.DEPTH_INHERIT, false)
                    ok++
                } catch (e: Exception) {
                    android.util.Log.e("WallpaperSetter", "pool import failed: $uri", e)
                }
            }
            val added = ok
            runOnUiThread {
                AppToasts.show(
                    this,
                    if (added > 0) "已导入 $added 张，正在同步到壁纸宿主" else "导入失败"
                )
            }
        }
    }

    private fun showRecropDialog(item: LockPoolStore.PoolItem) {
        val file = LockPoolStore.imageFile(this, item.id)
        if (!file.exists()) {
            AppToasts.show(this, "本地原图不存在，请删除后重新添加")
            return
        }
        ioExecutor.execute {
            val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            if (bitmap == null) {
                runOnUiThread { AppToasts.show(this, "读取图片失败") }
                return@execute
            }
            runOnUiThread {
                val (sw, sh) = LockPoolStore.screenPortraitSize(this)
                val cropView = CropImageView(this).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (resources.displayMetrics.heightPixels * 0.56f).toInt()
                    )
                    setImageBitmap(bitmap)
                    setAspectRatio(sw.toFloat() / sh.toFloat())
                }
                AlertDialog.Builder(this)
                    .setTitle("重新裁切锁屏壁纸")
                    .setView(cropView)
                    .setNegativeButton("取消") { _, _ ->
                        if (!bitmap.isRecycled) bitmap.recycle()
                    }
                    .setPositiveButton("保存") { _, _ ->
                        val cropped = cropView.getCroppedBitmap()
                        if (cropped == null) {
                            AppToasts.show(this, "裁切失败")
                            if (!bitmap.isRecycled) bitmap.recycle()
                            return@setPositiveButton
                        }
                        ioExecutor.execute {
                            try {
                                LockPoolStore.encodePngP3(cropped, file)
                                thumbCache.remove(item.id)
                                LockPoolStore.sendAdd(
                                    this, item.id, file, item.depthMode, replace = true
                                )
                                runOnUiThread { adapter.notifyDataSetChanged() }
                            } catch (e: Exception) {
                                runOnUiThread {
                                    AppToasts.show(this, "保存失败：${e.message}")
                                }
                            } finally {
                                if (cropped !== bitmap && !cropped.isRecycled) cropped.recycle()
                                if (!bitmap.isRecycled) bitmap.recycle()
                            }
                        }
                    }
                    .setOnCancelListener {
                        if (!bitmap.isRecycled) bitmap.recycle()
                    }
                    .show()
            }
        }
    }

    private fun confirmDelete(item: LockPoolStore.PoolItem) {
        AlertDialog.Builder(this)
            .setTitle("删除壁纸")
            .setMessage("确定从锁屏壁纸池移除这张图片吗？")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                thumbCache.remove(item.id)?.second?.let { if (!it.isRecycled) it.recycle() }
                LockPoolStore.sendRemove(this, item.id)
            }
            .show()
    }

    private fun render() {
        suppressSwitches = true
        swPoolEnabled.isChecked = state.enabled
        swPoolDefaultDepth.isChecked = state.defaultDepth
        suppressSwitches = false

        val count = state.items.size
        val status = when {
            state.pausedByManual -> "共 $count 张 · 已自动暂停（手动设过锁屏）"
            state.enabled -> "共 $count 张 · 轮换运行中"
            count < 2 -> "共 $count 张 · 至少 2 张才能开启"
            else -> "共 $count 张 · 未开启"
        }
        tvPoolStatus.text = status
        btnPoolNext.isEnabled = count > 0
        btnPoolNext.alpha = if (count > 0) 1f else 0.5f

        val empty = count == 0
        tvPoolEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        rvLockPool.visibility = if (empty) View.GONE else View.VISIBLE
        adapter.submit(state)
    }

    private fun loadThumb(file: File, iv: ImageView, itemId: String) {
        val mtime = file.lastModified()
        val cached = thumbCache[itemId]
        if (cached != null && cached.first == mtime && !cached.second.isRecycled) {
            iv.setImageBitmap(cached.second)
            return
        }
        iv.tag = itemId
        iv.setImageDrawable(null)
        if (!file.exists()) return
        ioExecutor.execute {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 540 || bounds.outHeight / sample > 1080) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return@execute
            runOnUiThread {
                thumbCache[itemId]?.second?.let {
                    if (it !== bmp && !it.isRecycled) it.recycle()
                }
                thumbCache[itemId] = mtime to bmp
                if (iv.tag == itemId) {
                    iv.setImageBitmap(bmp)
                }
            }
        }
    }

    private inner class PoolAdapter(
        private val onTapImage: (LockPoolStore.PoolItem) -> Unit,
        private val onToggleDepthMode: (LockPoolStore.PoolItem) -> Unit,
        private val onTapDepthBadge: (LockPoolStore.PoolItem) -> Unit,
        private val onDelete: (LockPoolStore.PoolItem) -> Unit
    ) : RecyclerView.Adapter<PoolVH>() {

        private var currentState = LockPoolStore.PoolState()

        fun submit(newState: LockPoolStore.PoolState) {
            currentState = newState
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PoolVH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_lock_pool, parent, false)
            return PoolVH(view)
        }

        override fun getItemCount(): Int = currentState.items.size

        override fun onBindViewHolder(holder: PoolVH, position: Int) {
            val item = currentState.items[position]
            val imgFile = LockPoolStore.imageFile(this@LockPoolActivity, item.id)
            loadThumb(imgFile, holder.ivThumb, item.id)
            holder.tvCurrentBadge.visibility =
                if (item.id == currentState.currentId) View.VISIBLE else View.GONE
            holder.tvDepthBadge.text = LockPoolStore.subjectStatusLabel(currentState, item)
            holder.btnDepthToggle.text = LockPoolStore.depthModeLabel(item.depthMode)
            holder.ivThumb.setOnClickListener { onTapImage(item) }
            holder.tvDepthBadge.setOnClickListener { onTapDepthBadge(item) }
            holder.btnDepthToggle.setOnClickListener { onToggleDepthMode(item) }
            holder.btnDelete.setOnClickListener { onDelete(item) }
        }
    }

    private class PoolVH(view: View) : RecyclerView.ViewHolder(view) {
        val ivThumb: ImageView = view.findViewById(R.id.ivThumb)
        val tvCurrentBadge: TextView = view.findViewById(R.id.tvCurrentBadge)
        val tvDepthBadge: TextView = view.findViewById(R.id.tvDepthBadge)
        val btnDepthToggle: MaterialButton = view.findViewById(R.id.btnDepthToggle)
        val btnDelete: MaterialButton = view.findViewById(R.id.btnDelete)
    }
}
