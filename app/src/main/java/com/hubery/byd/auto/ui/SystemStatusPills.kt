package com.hubery.byd.auto.ui

import android.content.Intent
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.hubery.byd.auto.R
import com.hubery.byd.auto.bridge.BridgeClient
import com.hubery.byd.auto.manager.AccessibilityRecoveryManager
import com.hubery.byd.auto.manager.AppUpdateManager
import com.hubery.byd.auto.manager.UpdateServerStatus
import com.hubery.byd.auto.sdk.BYDReflectUtil
import com.hubery.byd.auto.service.BYDCoreService
import com.hubery.byd.auto.service.NavBarAccessibilityService
import com.hubery.byd.auto.util.FileLogger
import com.hubery.byd.auto.voice.FloatVoiceBallManager

/**
 * 运行状态胶囊的统一状态计算与点击交互：
 * 横屏常驻左侧导航栏（所有一级页面可见，打开应用即显示）；
 * 竖屏 rail 较窄，使用短标签（核心/无障碍/桥接/升级）+ 语义圆点紧凑展示。
 */
object SystemStatusPills {

    private const val TAG = "SystemStatusPills"

    data class Pill(
        val text: String,
        @ColorRes val dotColorRes: Int,
        @ColorRes val textColorRes: Int = R.color.cockpit_text_primary,
        /** 竖屏窄 rail 使用的短标签。 */
        val shortText: String = text
    )

    private val DOT_GREEN = R.color.cockpit_mint
    private val DOT_ORANGE = R.color.cockpit_amber
    private val DOT_RED = R.color.cockpit_coral
    private val DOT_BLUE = R.color.cockpit_blue
    private val DOT_GRAY = R.color.cockpit_text_muted

    @Volatile
    var accRecoveryInProgress: Boolean = false
        private set

    fun corePill(): Pill = if (BYDCoreService.isRunning) {
        Pill("核心服务运行中", DOT_GREEN, shortText = "核心")
    } else {
        Pill("核心服务未运行", DOT_RED, shortText = "核心")
    }

    fun accessibilityPill(): Pill = when {
        NavBarAccessibilityService.isRunning -> Pill("无障碍已连接", DOT_BLUE, shortText = "无障碍")
        accRecoveryInProgress -> Pill("正在修复无障碍…", DOT_ORANGE, shortText = "无障碍")
        else -> Pill("无障碍未连接", DOT_ORANGE, shortText = "无障碍")
    }

    fun bridgePill(): Pill {
        val bydEnv = BYDReflectUtil.hasBydSdk()
        val state = BridgeClient.currentState()
        return when {
            state == BridgeClient.State.READY && BridgeClient.isSdkReady() == false ->
                Pill("车控桥接异常", DOT_RED, shortText = "桥接")
            state == BridgeClient.State.READY -> Pill("车控桥接已连接", DOT_GREEN, shortText = "桥接")
            state == BridgeClient.State.STARTING -> Pill("车控桥接连接中", DOT_ORANGE, shortText = "桥接")
            state == BridgeClient.State.UNAVAILABLE -> Pill("车控桥接失败", DOT_RED, shortText = "桥接")
            bydEnv -> Pill("车控桥接未启动", DOT_ORANGE, shortText = "桥接")
            else -> Pill("非比亚迪环境", DOT_GRAY, shortText = "桥接")
        }
    }

    fun serverPill(): Pill = when (AppUpdateManager.lastServerStatus) {
        UpdateServerStatus.ONLINE -> Pill("升级服务已连接", DOT_GREEN, shortText = "升级")
        UpdateServerStatus.UNAVAILABLE -> Pill("升级服务暂不可用", DOT_ORANGE, shortText = "升级")
        UpdateServerStatus.CHECKING -> Pill("正在连接升级服务", DOT_GRAY, shortText = "升级")
        UpdateServerStatus.UNKNOWN -> Pill("升级服务未检测", DOT_GRAY, shortText = "升级")
    }

    /**
     * 统一中性样式：深灰胶囊 + 白色文字，仅前缀圆点用语义色（对齐 iOS 深色设置页的克制配色）。
     */
    fun apply(view: TextView, pill: Pill) {
        val ctx = view.context
        val ssb = SpannableStringBuilder()
        ssb.append("● ")
        ssb.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(ctx, pill.dotColorRes)),
            0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        ssb.append(pill.text)
        ssb.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(ctx, pill.textColorRes)),
            2, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        view.text = ssb
        view.setBackgroundResource(R.drawable.bg_cockpit_pill_neutral)
    }

    /** 竖屏窄 rail 紧凑样式：语义圆点 + 短标签（如「● 核心」），完整状态文案仍可在系统中心查看。 */
    fun applyCompact(view: TextView, pill: Pill) {
        val ctx = view.context
        val ssb = SpannableStringBuilder()
        ssb.append("● ")
        ssb.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(ctx, pill.dotColorRes)),
            0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        ssb.append(pill.shortText)
        ssb.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(ctx, pill.textColorRes)),
            2, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        view.text = ssb
        view.setBackgroundResource(R.drawable.bg_cockpit_pill_neutral)
    }

    fun handleCoreClick(activity: AppCompatActivity) {
        openSystemCenter(activity)
    }

    fun openSystemCenter(activity: AppCompatActivity) {
        if (activity is UpdateActivity) return
        CockpitNavRailHelper.switchNavBarTab(activity, UpdateActivity::class.java)
    }

    fun handleAccessibilityClick(activity: AppCompatActivity) {
        if (accRecoveryInProgress) {
            Toast.makeText(activity, "正在修复无障碍服务，请稍候…", Toast.LENGTH_SHORT).show()
            return
        }
        if (NavBarAccessibilityService.isRunning) {
            Toast.makeText(activity, "无障碍服务已连接", Toast.LENGTH_SHORT).show()
            return
        }
        accRecoveryInProgress = true
        FileLogger.i(TAG, "Accessibility recovery triggered from status pill")
        Toast.makeText(activity, "正在尝试恢复无障碍服务…", Toast.LENGTH_SHORT).show()
        AccessibilityRecoveryManager.recoverAsync(
            context = activity,
            forceToggle = true,
            adbWaitMs = 3_000L
        ) { outcome ->
            accRecoveryInProgress = false
            if (activity.isFinishing || activity.isDestroyed) return@recoverAsync
            FloatVoiceBallManager.ensureShown(activity)
            FileLogger.i(
                TAG,
                "Accessibility recovery finished action=${outcome.action}" +
                    " adb=${outcome.adbConnected} running=${outcome.runningAfter}" +
                    " hasService=${outcome.hasServiceAfter} enabled=${outcome.enabledAfter}"
            )
            if (outcome.success) {
                Toast.makeText(activity, "无障碍服务已恢复连接", Toast.LENGTH_SHORT).show()
            } else {
                val reason = when {
                    !outcome.adbConnected -> "本地 ADB 未就绪，无法自动修复"
                    !outcome.hasServiceAfter -> "无障碍服务未能写入系统设置"
                    else -> "系统尚未重新绑定无障碍服务"
                }
                val tip = "无障碍服务自动修复未成功（$reason）；可进入初始化向导手动开启"
                Toast.makeText(activity, tip, Toast.LENGTH_LONG).show()
                activity.startActivity(Intent(activity, SetupGuideActivity::class.java))
            }
        }
    }

    fun handleBridgeClick(activity: AppCompatActivity) {
        when {
            !BYDReflectUtil.hasBydSdk() ->
                Toast.makeText(activity, "当前不是比亚迪车机环境，无需车控桥接", Toast.LENGTH_SHORT).show()
            BridgeClient.currentState() == BridgeClient.State.READY &&
                BridgeClient.isSdkReady() != false ->
                Toast.makeText(activity, "车控桥接已连接", Toast.LENGTH_SHORT).show()
            BridgeClient.currentState() == BridgeClient.State.STARTING ->
                Toast.makeText(activity, "车控桥接正在连接，请稍候", Toast.LENGTH_SHORT).show()
            BridgeClient.currentState() == BridgeClient.State.READY ->
                Toast.makeText(activity, "车控桥接异常：车机 SDK 不可用，请查看日志", Toast.LENGTH_SHORT).show()
            else -> {
                BridgeClient.retryNow(activity)
                Toast.makeText(activity, "正在重试连接车控桥接", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
