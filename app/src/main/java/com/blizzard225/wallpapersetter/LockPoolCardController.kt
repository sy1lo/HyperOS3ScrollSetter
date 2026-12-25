package com.blizzard225.wallpapersetter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch

/** Main screen summary card for the lockscreen wallpaper pool. */
class LockPoolCardController(
    private val activity: AppCompatActivity,
    private val isModuleActive: () -> Boolean
) {
    private val card: View = activity.findViewById(R.id.lockPoolCard)
    private val swEnabled: MaterialSwitch = activity.findViewById(R.id.swLockPoolEnabled)
    private val tvSummary: TextView = activity.findViewById(R.id.tvLockPoolSummary)
    private val btnNext: MaterialButton = activity.findViewById(R.id.btnLockPoolNext)
    private val btnManage: MaterialButton = activity.findViewById(R.id.btnLockPoolManage)

    private var state: LockPoolStore.PoolState = LockPoolStore.PoolState()
    private var suppressSwitch = false
    private var receiverRegistered = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val json = intent.getStringExtra("state_json")
            if (!json.isNullOrEmpty()) {
                LockPoolStore.saveCachedState(activity, json)
                state = LockPoolStore.parseState(json)
                render()
            }
            val toast = intent.getStringExtra("toast")
            if (!toast.isNullOrEmpty()) {
                AppToasts.show(activity, toast)
            }
        }
    }

    fun setup() {
        state = LockPoolStore.loadCachedState(activity)
        val filter = IntentFilter(AppContracts.ACTION_LOCK_POOL_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(stateReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            activity.registerReceiver(stateReceiver, filter)
        }
        receiverRegistered = true

        swEnabled.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            if (checked && state.items.size < 2) {
                suppressSwitch = true
                swEnabled.isChecked = false
                suppressSwitch = false
                AppToasts.show(activity, "至少添加 2 张壁纸才能开启轮换")
                return@setOnCheckedChangeListener
            }
            LockPoolStore.sendConfigEnabled(activity, checked)
        }

        btnNext.setOnClickListener {
            if (state.items.isEmpty()) {
                AppToasts.show(activity, "壁纸池为空，请先点击「管理壁纸池」添加图片")
                return@setOnClickListener
            }
            LockPoolStore.sendNext(activity)
        }

        btnManage.setOnClickListener {
            activity.startActivity(Intent(activity, LockPoolActivity::class.java))
        }

        applyVisibility()
        render()
    }

    fun applyVisibility() {
        val visible = isModuleActive()
        card.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            LockPoolStore.sendQuery(activity)
        }
    }

    fun refresh() {
        if (isModuleActive()) {
            LockPoolStore.sendQuery(activity)
        }
    }

    fun teardown() {
        if (receiverRegistered) {
            receiverRegistered = false
            try {
                activity.unregisterReceiver(stateReceiver)
            } catch (_: Exception) {
            }
        }
    }

    private fun render() {
        val count = state.items.size
        suppressSwitch = true
        swEnabled.isChecked = state.enabled
        suppressSwitch = false
        btnNext.isEnabled = count > 0
        btnNext.alpha = if (count > 0) 1f else 0.5f

        val summary = when {
            state.pausedByManual -> "共 $count 张 · 已自动暂停（检测到手动设置锁屏）"
            state.enabled -> "共 $count 张 · 已开启，每次息屏随机切换（不影响桌面）"
            count < 2 -> "共 $count 张 · 至少添加 2 张壁纸才开始轮换"
            else -> "共 $count 张 · 未开启（不影响桌面）"
        }
        tvSummary.text = summary
    }
}
