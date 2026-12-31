package com.hubery.byd.auto.ui

import android.content.Intent
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.hubery.byd.auto.BuildConfig
import com.hubery.byd.auto.R
import com.hubery.byd.auto.manager.AppUpdateManager

enum class CockpitTab {
    VOICE,
    KEYS,
    TOOLS,
    SYSTEM
}

/**
 * 统一绑定并驱动 4 个一级界面共享的左侧驾驶舱导航栏。
 * 总览页已删除：打开应用直接进入语音助手页（入口），状态胶囊迁至系统与更新页。
 */
object CockpitNavRailHelper {

    fun bind(activity: AppCompatActivity, activeTab: CockpitTab) {
        val activeColor = ContextCompat.getColor(activity, R.color.cockpit_text_primary)
        val inactiveColor = ContextCompat.getColor(activity, R.color.cockpit_text_secondary)
        activity.findViewById<TextView>(R.id.tv_rail_version)?.text =
            "v${BuildConfig.VERSION_NAME}"

        val items = listOf(
            Triple(CockpitTab.VOICE, R.id.nav_rail_voice, Pair(R.id.iv_rail_voice, R.id.tv_rail_voice)),
            Triple(CockpitTab.KEYS, R.id.nav_rail_keys, Pair(R.id.iv_rail_keys, R.id.tv_rail_keys)),
            Triple(CockpitTab.TOOLS, R.id.nav_rail_tools, Pair(R.id.iv_rail_tools, R.id.tv_rail_tools)),
            Triple(CockpitTab.SYSTEM, R.id.nav_rail_system, Pair(R.id.iv_rail_system, R.id.tv_rail_system))
        )

        items.forEach { (tab, containerId, childIds) ->
            val container = activity.findViewById<LinearLayout>(containerId) ?: return@forEach
            val icon = activity.findViewById<ImageView>(childIds.first)
            val label = activity.findViewById<TextView>(childIds.second)
            val isActive = tab == activeTab

            if (isActive) {
                container.setBackgroundResource(R.drawable.bg_cockpit_rail_item_active)
            } else {
                container.background = null
            }

            val tintColor = if (isActive) activeColor else inactiveColor
            icon?.let {
                ImageViewCompat.setImageTintList(it, ColorStateList.valueOf(tintColor))
            }
            label?.setTextColor(tintColor)

            container.setOnClickListener {
                if (tab == activeTab) return@setOnClickListener
                navigateToTab(activity, tab)
            }
        }

        bindRailStatus(activity)
        AppUpdateManager.ensureServerProbed()
    }

    /**
     * 导航栏底部常驻的 4 个运行状态胶囊：横屏 rail 显示完整文案，竖屏窄 rail 显示
     * 语义圆点 + 短标签（核心/无障碍/桥接/升级）。打开应用即显示。
     */
    private fun bindRailStatus(activity: AppCompatActivity) {
        val core = activity.findViewById<TextView>(R.id.rail_status_core) ?: return
        core.setOnClickListener { SystemStatusPills.handleCoreClick(activity) }
        activity.findViewById<TextView>(R.id.rail_status_server)?.setOnClickListener {
            SystemStatusPills.openSystemCenter(activity)
        }
        activity.findViewById<TextView>(R.id.rail_status_acc)?.setOnClickListener {
            SystemStatusPills.handleAccessibilityClick(activity)
        }
        activity.findViewById<TextView>(R.id.rail_status_bridge)?.setOnClickListener {
            SystemStatusPills.handleBridgeClick(activity)
        }
        renderRailStatus(activity)
    }

    fun renderRailStatus(activity: AppCompatActivity) {
        val core = activity.findViewById<TextView>(R.id.rail_status_core) ?: return
        val compact = activity.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        fun renderPill(view: TextView, pill: SystemStatusPills.Pill) {
            if (compact) SystemStatusPills.applyCompact(view, pill) else SystemStatusPills.apply(view, pill)
        }
        renderPill(core, SystemStatusPills.corePill())
        activity.findViewById<TextView>(R.id.rail_status_acc)?.let {
            renderPill(it, SystemStatusPills.accessibilityPill())
        }
        activity.findViewById<TextView>(R.id.rail_status_bridge)?.let {
            renderPill(it, SystemStatusPills.bridgePill())
        }
        activity.findViewById<TextView>(R.id.rail_status_server)?.let {
            renderPill(it, SystemStatusPills.serverPill())
        }
    }

    fun switchNavBarTab(
        activity: AppCompatActivity,
        targetClass: Class<out AppCompatActivity>
    ) {
        if (activity::class.java == targetClass) return
        val intent = Intent(activity, targetClass).apply {
            addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        activity.startActivity(intent)
        activity.finish()
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(0, 0)
    }

    private fun navigateToTab(activity: AppCompatActivity, targetTab: CockpitTab) {
        val targetClass: Class<out AppCompatActivity> = when (targetTab) {
            CockpitTab.VOICE -> VoiceAssistantConfigActivity::class.java
            CockpitTab.KEYS -> KeyConfigActivity::class.java
            CockpitTab.TOOLS -> CarToolsActivity::class.java
            CockpitTab.SYSTEM -> UpdateActivity::class.java
        }

        val intent = Intent(activity, targetClass).apply {
            if (targetTab == CockpitTab.VOICE) {
                // 语音助手页是应用入口，回到它时复用已有实例
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        activity.startActivity(intent)
        activity.finish()
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(0, 0)
    }
}
