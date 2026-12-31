package com.hubery.byd.auto.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hubery.byd.auto.R
import com.hubery.byd.auto.manager.AccessibilityRecoveryManager
import com.hubery.byd.auto.manager.AccessibilitySelfTestStore
import com.hubery.byd.auto.manager.AdbSwitchManager
import com.hubery.byd.auto.manager.AppFreezeActionResult
import com.hubery.byd.auto.manager.AppFreezeManager
import com.hubery.byd.auto.manager.AppFreezeShell
import com.hubery.byd.auto.manager.PermissionAutoGrantManager
import com.hubery.byd.auto.manager.SetupStatusChecker
import com.hubery.byd.auto.manager.SystemPackageCollector
import com.hubery.byd.auto.util.FileLogger
import com.hubery.byd.auto.util.VehicleSystemInfo
import com.hubery.byd.auto.adb.LocalAdbClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FreezeAppItem(
    val name: String,
    val packageName: String,
    val icon: Drawable,
    val isDisabled: Boolean,
    val isSystemApp: Boolean
)

class CarToolsActivity : BaseActivity() {

    private lateinit var tvAdbStatus: TextView
    private lateinit var tvSpecDilink: TextView
    private lateinit var tvSpecMcu: TextView
    private lateinit var tvSpecSoc: TextView
    private lateinit var tvSpecBl: TextView
    private lateinit var tvSpecSlot: TextView
    private lateinit var tvSpecAdb: TextView
    private lateinit var tvPermSecure: TextView
    private lateinit var tvPermOverlay: TextView
    private lateinit var tvPermAcc: TextView
    private lateinit var tvPermInstall: TextView
    private lateinit var btnGrantAll: MaterialButton
    private lateinit var btnOpenSetupGuide: MaterialButton
    private lateinit var btnRebootNormal: MaterialButton
    private lateinit var btnCollectBydApks: MaterialButton
    private lateinit var tvCollectApksResult: TextView
    private lateinit var btnFilterAll: MaterialButton
    private lateinit var btnFilterDisabled: MaterialButton
    private lateinit var tvFreezeCount: TextView
    private lateinit var tvFreezeHint: TextView
    private lateinit var rvFreezeApps: RecyclerView

    private lateinit var adapter: FreezeAppAdapter
    private val allManageableApps = mutableListOf<FreezeAppItem>()
    private val displayedApps = mutableListOf<FreezeAppItem>()
    private var showDisabledOnly = false
    private var adbConnected = false
    private var packageCollectRunning = false
    private var hasResumedOnce = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_car_tools)
        CockpitNavRailHelper.bind(this, CockpitTab.TOOLS)

        bindViews()
        bindActions()
        configureRecyclerView()
        refreshAllState()
    }

    override fun onResume() {
        super.onResume()
        if (hasResumedOnce) {
            refreshAdbAndApps(loadApps = false)
        } else {
            hasResumedOnce = true
        }
    }

    private fun bindViews() {
        tvAdbStatus = findViewById(R.id.tv_adb_status)
        tvSpecDilink = findViewById(R.id.tv_spec_dilink)
        tvSpecMcu = findViewById(R.id.tv_spec_mcu)
        tvSpecSoc = findViewById(R.id.tv_spec_soc)
        tvSpecBl = findViewById(R.id.tv_spec_bl)
        tvSpecSlot = findViewById(R.id.tv_spec_slot)
        tvSpecAdb = findViewById(R.id.tv_spec_adb)
        tvPermSecure = findViewById(R.id.tv_perm_secure)
        tvPermOverlay = findViewById(R.id.tv_perm_overlay)
        tvPermAcc = findViewById(R.id.tv_perm_acc)
        tvPermInstall = findViewById(R.id.tv_perm_install)
        btnGrantAll = findViewById(R.id.btn_grant_all)
        btnOpenSetupGuide = findViewById(R.id.btn_open_setup_guide)
        btnRebootNormal = findViewById(R.id.btn_reboot_normal)
        btnCollectBydApks = findViewById(R.id.btn_collect_byd_apks)
        tvCollectApksResult = findViewById(R.id.tv_collect_apks_result)
        btnFilterAll = findViewById(R.id.btn_filter_all)
        btnFilterDisabled = findViewById(R.id.btn_filter_disabled)
        tvFreezeCount = findViewById(R.id.tv_freeze_count)
        tvFreezeHint = findViewById(R.id.tv_freeze_hint)
        rvFreezeApps = findViewById(R.id.rv_freeze_apps)
    }

    private fun bindActions() {
        findViewById<MaterialButton>(R.id.btn_vehicle_debug).setOnClickListener {
            startActivity(Intent(this, VehicleControlDebugActivity::class.java))
        }
        btnGrantAll.setOnClickListener { triggerGrantAllPermissions() }
        btnOpenSetupGuide.setOnClickListener {
            startActivity(Intent(this, SetupGuideActivity::class.java))
        }
        btnRebootNormal.setOnClickListener { confirmPowerAction() }
        btnCollectBydApks.setOnClickListener { startPackageCollection() }
        findViewById<MaterialButton>(R.id.btn_accessibility_self_test).setOnClickListener {
            confirmAccessibilitySelfTest()
        }

        btnFilterAll.setOnClickListener {
            showDisabledOnly = false
            updateFilterButtons()
            applyAppFilter()
        }
        btnFilterDisabled.setOnClickListener {
            showDisabledOnly = true
            updateFilterButtons()
            applyAppFilter()
        }
    }

    private fun configureRecyclerView() {
        rvFreezeApps.layoutManager = LinearLayoutManager(this)
        adapter = FreezeAppAdapter(displayedApps) { item ->
            confirmToggleFreeze(item)
        }
        rvFreezeApps.adapter = adapter
        updateFilterButtons()
    }

    private fun refreshAllState() {
        renderSystemInfo()
        renderPermissionsSummary()
        refreshAdbAndApps()
    }

    private fun renderSystemInfo() {
        val snapshot = VehicleSystemInfo.capture()
        val socLabel = listOf(snapshot.socBoard, snapshot.boardPlatform)
            .filter { it.isNotBlank() }
            .joinToString(" / ")
            .ifEmpty { "未知" }
        val hwLabel = snapshot.displayOrFallback(snapshot.hardwareInfo)
        val blDetail = buildString {
            append(snapshot.bootloaderStatusLabel())
            if (snapshot.verifiedBootState.isNotBlank()) {
                append(" (${snapshot.verifiedBootState})")
            }
        }
        val adbPortLabel = if (snapshot.adbTcpPort.isNotBlank()) {
            snapshot.adbTcpPort
        } else {
            LocalAdbClient.getInstance(this).resolvedPort.toString()
        }

        tvSpecDilink.text = snapshot.displayOrFallback(snapshot.dilinkVersion)
        tvSpecMcu.text = snapshot.displayOrFallback(snapshot.mcuVersion)
        tvSpecSoc.text = "$socLabel · $hwLabel"
        tvSpecBl.text = blDetail
        tvSpecSlot.text = "${snapshot.activeSlotLabel()} · ${snapshot.displayOrFallback(snapshot.cryptoState)}"
        tvSpecAdb.text = "127.0.0.1:$adbPortLabel"
    }

    private fun renderPermissionsSummary() {
        val status = SetupStatusChecker.captureLocal(this)
        applyPermPill(tvPermSecure, "系统设置权限", status.writeSecureSettings)
        applyPermPill(tvPermOverlay, "悬浮窗", status.overlay)
        applyPermPill(tvPermAcc, "无障碍服务", status.accessibilityReady)
        applyPermPill(tvPermInstall, "未知来源安装", status.unknownInstall)
    }

    private fun applyPermPill(view: TextView, label: String, ok: Boolean) {
        val mark = if (ok) "✓ " else "✗ "
        val ssb = SpannableStringBuilder()
        ssb.append(mark)
        ssb.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(this, if (ok) R.color.cockpit_mint_text else R.color.cockpit_amber_text)),
            0, mark.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        ssb.append(label)
        ssb.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(this, R.color.cockpit_text_primary)),
            mark.length, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        view.text = ssb
        view.setBackgroundResource(R.drawable.bg_cockpit_pill_neutral)
    }

    /** 中性胶囊 + 彩色前缀圆点，状态只靠小圆点区分。 */
    private fun dotPill(text: CharSequence, dotColorRes: Int): CharSequence {
        val ssb = SpannableStringBuilder()
        ssb.append("● ")
        ssb.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(this, dotColorRes)),
            0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        ssb.append(text)
        ssb.setSpan(
            ForegroundColorSpan(ContextCompat.getColor(this, R.color.cockpit_text_primary)),
            2, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return ssb
    }

    private fun refreshAdbAndApps(loadApps: Boolean = true) {
        lifecycleScope.launch {
            val (connected, port) = withContext(Dispatchers.IO) {
                val adb = LocalAdbClient.getInstance(applicationContext)
                val ok = try {
                    adb.generateConnection()
                } catch (_: Exception) {
                    false
                }
                ok to adb.resolvedPort
            }
            adbConnected = connected
            if (connected) {
                tvAdbStatus.text = dotPill(getString(R.string.car_tools_adb_connected, port), R.color.cockpit_mint)
                tvAdbStatus.setBackgroundResource(R.drawable.bg_cockpit_pill_neutral)
                tvFreezeHint.setText(R.string.car_tools_freeze_hint_ready)
            } else {
                tvAdbStatus.text = dotPill(getString(R.string.car_tools_adb_disconnected), R.color.cockpit_amber)
                tvAdbStatus.setBackgroundResource(R.drawable.bg_cockpit_pill_neutral)
                tvFreezeHint.setText(R.string.car_tools_freeze_hint_no_adb)
            }

            if (loadApps || allManageableApps.isEmpty()) {
                loadManageableApps()
            }
        }
    }

    private suspend fun loadManageableApps() {
        val loaded = withContext(Dispatchers.IO) {
            val adbDisabled = AppFreezeManager.listDisabledPackages(applicationContext)
                .getOrDefault(emptySet())
            val pm = packageManager
            @Suppress("DEPRECATION")
            val packages = pm.getInstalledPackages(
                PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.GET_META_DATA
            )
            packages.mapNotNull { pkgInfo ->
                val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
                val pkg = pkgInfo.packageName
                if (!AppFreezeShell.isValidPackageName(pkg) || AppFreezeShell.isProtectedPackage(pkg)) {
                    return@mapNotNull null
                }
                val isDisabled = !appInfo.enabled || pkg in adbDisabled
                val isSystem = (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                val label = try {
                    pm.getApplicationLabel(appInfo).toString()
                } catch (_: Exception) {
                    pkg
                }
                val icon = try {
                    pm.getApplicationIcon(appInfo)
                } catch (_: Exception) {
                    ContextCompat.getDrawable(this@CarToolsActivity, R.mipmap.ic_launcher)!!
                }
                FreezeAppItem(
                    name = label,
                    packageName = pkg,
                    icon = icon,
                    isDisabled = isDisabled,
                    isSystemApp = isSystem
                )
            }.sortedWith(
                compareByDescending<FreezeAppItem> { it.isDisabled }
                    .thenBy { it.name.lowercase() }
            )
        }

        allManageableApps.clear()
        allManageableApps.addAll(loaded)
        applyAppFilter()
    }

    private fun applyAppFilter() {
        displayedApps.clear()
        if (showDisabledOnly) {
            displayedApps.addAll(allManageableApps.filter { it.isDisabled })
        } else {
            displayedApps.addAll(allManageableApps)
        }
        val disabledCount = allManageableApps.count { it.isDisabled }
        tvFreezeCount.text = getString(
            R.string.car_tools_app_count,
            allManageableApps.size,
            disabledCount
        )
        adapter.notifyDataSetChanged()
    }

    private fun updateFilterButtons() {
        val activeBg = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.cockpit_blue_fill)
        )
        val inactiveBg = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.cockpit_bg_card_elevated)
        )
        val activeText = ContextCompat.getColor(this, R.color.cockpit_text_on_accent)
        val inactiveText = ContextCompat.getColor(this, R.color.cockpit_text_secondary)

        btnFilterAll.backgroundTintList = if (!showDisabledOnly) activeBg else inactiveBg
        btnFilterAll.setTextColor(if (!showDisabledOnly) activeText else inactiveText)
        btnFilterDisabled.backgroundTintList = if (showDisabledOnly) activeBg else inactiveBg
        btnFilterDisabled.setTextColor(if (showDisabledOnly) activeText else inactiveText)
    }

    private fun triggerGrantAllPermissions() {
        btnGrantAll.isEnabled = false
        btnGrantAll.setText(R.string.car_tools_grant_running)
        FileLogger.i(TAG, "Manual full permission + whitelist grant triggered")

        PermissionAutoGrantManager.startAutoGrantProcess(
            context = this,
            forceToggle = false,
            callback = object : PermissionAutoGrantManager.Callback {
                override fun onGrantFinished(result: PermissionAutoGrantManager.GrantResult) {
                    if (isFinishing || isDestroyed) return
                    btnGrantAll.isEnabled = true
                    btnGrantAll.setText(R.string.car_tools_grant_all)
                    renderPermissionsSummary()
                    refreshAdbAndApps()
                    if (!result.adbConnected) {
                        showAdbGuidanceDialog()
                    } else {
                        Toast.makeText(
                            this@CarToolsActivity,
                            R.string.car_tools_grant_done,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            },
            forceReapplyAll = true,
            adbWaitAttempts = 5
        )
    }

    /**
     * 应用内直接切换 ADB（写 Settings.Global.adb_enabled）。
     * forceEnable 为 null 时按当前状态取反；无权限时直接提示失败，不再跳转系统设置页。
     */
    private fun toggleAdbFromUi(forceEnable: Boolean?) {
        if (!AdbSwitchManager.hasWriteSecureSettings(this)) {
            Toast.makeText(
                this,
                "应用缺少系统设置权限，无法切换 ADB；请先在初始化向导完成自动授权",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val target = forceEnable ?: !AdbSwitchManager.isAdbEnabled(this)
        FileLogger.i(TAG, "In-app ADB switch requested: target=$target")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                AdbSwitchManager.setAdbEnabled(this@CarToolsActivity, target)
            }
            if (isFinishing || isDestroyed) return@launch
            Toast.makeText(this@CarToolsActivity, result.message, Toast.LENGTH_SHORT).show()
            refreshAdbAndApps(loadApps = false)
            if (result.ok) {
                // adbd 启停需要一点时间，本地 ADB 连接状态做几次延迟重试
                repeat(3) {
                    delay(if (result.adbEnabled) 1400 else 900)
                    if (!isFinishing && !isDestroyed && adbConnected != result.adbEnabled) {
                        refreshAdbAndApps(loadApps = false)
                    }
                }
            }
        }
    }

    private fun showAdbGuidanceDialog() {
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Hubery_BindingDialog)
            .setTitle("本地 ADB 未连接")
            .setMessage("自动授权需要车机本地 ADB。可点击下方按钮由本应用一键开启 ADB 开关，或使用初始化向导手动完成无障碍、悬浮窗等核心授权。")
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton("手动引导") { _, _ ->
                startActivity(Intent(this, SetupGuideActivity::class.java))
            }
            .setPositiveButton("一键开启 ADB 开关") { _, _ ->
                toggleAdbFromUi(forceEnable = true)
            }
            .show()
    }

    private fun confirmToggleFreeze(item: FreezeAppItem) {
        if (!adbConnected) {
            Toast.makeText(this, "本地 ADB 未连接，无法执行应用冻结或恢复", Toast.LENGTH_SHORT).show()
            return
        }
        val title = if (item.isDisabled) {
            getString(R.string.car_tools_restore_confirm_title, item.name)
        } else {
            getString(R.string.car_tools_freeze_confirm_title, item.name)
        }
        val message = if (item.isDisabled) {
            getString(R.string.car_tools_restore_confirm_msg, item.packageName)
        } else {
            getString(R.string.car_tools_freeze_confirm_msg, item.packageName)
        }
        val actionLabel = if (item.isDisabled) {
            R.string.car_tools_action_restore
        } else {
            R.string.car_tools_action_freeze
        }

        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Hubery_BindingDialog)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(actionLabel) { _, _ ->
                executeToggleFreeze(item)
            }
            .show()
    }

    private fun executeToggleFreeze(item: FreezeAppItem) {
        lifecycleScope.launch {
            val result = if (item.isDisabled) {
                AppFreezeManager.restorePackage(this@CarToolsActivity, item.packageName)
            } else {
                AppFreezeManager.freezePackage(this@CarToolsActivity, item.packageName)
            }
            when (result) {
                is AppFreezeActionResult.Success -> {
                    Toast.makeText(this@CarToolsActivity, result.message, Toast.LENGTH_SHORT).show()
                    loadManageableApps()
                }
                is AppFreezeActionResult.Failed -> {
                    Toast.makeText(this@CarToolsActivity, result.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun confirmPowerAction() {
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Hubery_BindingDialog)
            .setTitle(R.string.car_tools_reboot_confirm_title)
            .setMessage(R.string.car_tools_reboot_confirm_msg)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch {
                    val result = AppFreezeManager.rebootDevice(this@CarToolsActivity, false)
                    val msg = when (result) {
                        is AppFreezeActionResult.Success -> result.message
                        is AppFreezeActionResult.Failed -> result.message
                    }
                    Toast.makeText(this@CarToolsActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    /**
     * 纯点击触发的无障碍自愈自测：走与 Guardian 僵死态兜底完全相同的
     * am force-stop + 清服务 + relaunch 链路，等价于用户手动「强制关闭再打开」。
     * 进程随即被杀并重启，重启后的入口页会消费自测标记并弹结果。
     */
    private fun confirmAccessibilitySelfTest() {
        if (!adbConnected) {
            Toast.makeText(this, "本地 ADB 未就绪，无法执行自愈自测", Toast.LENGTH_LONG).show()
            return
        }
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Hubery_BindingDialog)
            .setTitle("无障碍自愈自测")
            .setMessage(
                "将强制停止并重新拉起本应用，模拟锁车后被杀、无障碍绑定僵死的场景，" +
                    "验证能否自动恢复连接。\n\n" +
                    "期间应用会短暂重启（约 10~20 秒），悬浮球与语音按钮会自动回来，" +
                    "重启后界面会直接显示自测结果。"
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("开始自测") { _, _ ->
                lifecycleScope.launch {
                    AccessibilitySelfTestStore.markStarted(this@CarToolsActivity)
                    FileLogger.w(TAG, "Accessibility self-test triggered via UI")
                    val dispatched = withContext(Dispatchers.IO) {
                        AccessibilityRecoveryManager.startSelfTestForceRestart(this@CarToolsActivity)
                    }
                    if (!dispatched) {
                        AccessibilitySelfTestStore.clear(this@CarToolsActivity)
                        Toast.makeText(
                            this@CarToolsActivity,
                            "自测未执行：本地 ADB 连接失败",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .show()
    }

    private fun startPackageCollection() {
        if (packageCollectRunning) return
        packageCollectRunning = true
        updateCollectButtons()
        tvCollectApksResult.setText(R.string.car_tools_collect_apks_running)
        FileLogger.i(TAG, "System package collection started")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                SystemPackageCollector.collect(applicationContext) { progress ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            tvCollectApksResult.text = progress
                        }
                    }
                }
            }
            packageCollectRunning = false
            if (isFinishing || isDestroyed) return@launch
            updateCollectButtons()
            tvCollectApksResult.text = result.message
            FileLogger.i(
                TAG,
                "System package collection finished ok=${result.ok}" +
                    " count=${result.collectedCount} failed=${result.failedCount} dir=${result.outputDir}"
            )
        }
    }

    private fun updateCollectButtons() {
        btnCollectBydApks.isEnabled = !packageCollectRunning
    }

    companion object {
        private const val TAG = "CarToolsActivity"
    }
}

private class FreezeAppAdapter(
    private val items: List<FreezeAppItem>,
    private val onToggleClick: (FreezeAppItem) -> Unit
) : RecyclerView.Adapter<FreezeAppAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val card: MaterialCardView = view.findViewById(R.id.card_freeze_item_root)
        val icon: ImageView = view.findViewById(R.id.iv_app_icon)
        val name: TextView = view.findViewById(R.id.tv_app_name)
        val pkg: TextView = view.findViewById(R.id.tv_app_pkg)
        val state: TextView = view.findViewById(R.id.tv_app_state)
        val button: MaterialButton = view.findViewById(R.id.btn_toggle_freeze)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_freeze_app, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.icon.setImageDrawable(item.icon)
        holder.name.text = item.name
        holder.pkg.text = item.packageName

        // 行内不再用彩色描边/胶囊：状态纯文字（灰=正常运行，橙=已冻结），操作按钮灰底 + 语义文字色
        holder.card.strokeWidth = 0
        holder.state.background = null
        holder.button.strokeWidth = 0
        if (item.isDisabled) {
            holder.state.setText(R.string.car_tools_state_disabled)
            val ctx = holder.itemView.context
            holder.state.setTextColor(ContextCompat.getColor(ctx, R.color.cockpit_amber_text))
            holder.button.setText(R.string.car_tools_action_restore)
            holder.button.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(ctx, R.color.cockpit_bg_card_elevated)
            )
            holder.button.setTextColor(ContextCompat.getColor(ctx, R.color.cockpit_blue))
        } else {
            holder.state.setText(R.string.car_tools_state_enabled)
            val ctx = holder.itemView.context
            holder.state.setTextColor(ContextCompat.getColor(ctx, R.color.cockpit_text_muted))
            holder.button.setText(R.string.car_tools_action_freeze)
            holder.button.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(ctx, R.color.cockpit_bg_card_elevated)
            )
            holder.button.setTextColor(ContextCompat.getColor(ctx, R.color.cockpit_coral_text))
        }

        holder.button.setOnClickListener {
            onToggleClick(item)
        }
    }

    override fun getItemCount(): Int = items.size
}
