package com.hubery.byd.auto.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hubery.byd.auto.BuildConfig
import com.hubery.byd.auto.R
import com.hubery.byd.auto.manager.AppRelease
import com.hubery.byd.auto.manager.AppUpdateManager
import com.hubery.byd.auto.manager.DiagnosticReportManager
import com.hubery.byd.auto.manager.DiagnosticUploadResult
import com.hubery.byd.auto.manager.SilentInstallResult
import com.hubery.byd.auto.manager.SystemInstallResult
import com.hubery.byd.auto.manager.UpdateCheckResult
import com.hubery.byd.auto.manager.UpdateInstallManager
import com.hubery.byd.auto.manager.UpdateServerStatus
import com.hubery.byd.auto.util.FileLogger
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

class UpdateActivity : BaseActivity() {

    private var serverStatus: TextView? = null
    private lateinit var targetVersion: TextView
    private lateinit var updateMeta: TextView
    private lateinit var updateNotes: TextView
    private lateinit var progress: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var primaryButton: MaterialButton
    private lateinit var uploadDiagnosticsButton: MaterialButton
    private lateinit var diagnosticUploadStatus: TextView
    private lateinit var stepDownloadTag: TextView
    private lateinit var stepVerifyTag: TextView
    private lateinit var stepInstallTag: TextView

    private var release: AppRelease? = null
    private var downloadedFile: File? = null
    private var activeJob: Job? = null
    private var pendingPermissionInstall = false

    // 服务状态胶囊：横屏已迁至左侧导航栏常驻（rail_status_*），竖屏仍在系统中心页展示
    private var coreStatus: TextView? = null
    private var accStatus: TextView? = null
    private var bridgeStatus: TextView? = null
    private val statusHandler = Handler(Looper.getMainLooper())
    private val statusTicker = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            renderServiceStatusPills()
            statusHandler.postDelayed(this, STATUS_REFRESH_MS)
        }
    }

    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (pendingPermissionInstall) {
            pendingPermissionInstall = false
            downloadedFile?.let { installDownloadedApk(it) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_update)
        CockpitNavRailHelper.bind(this, CockpitTab.SYSTEM)
        bindViews()
        bindActions()
        bindServiceStatusPills()
        renderCurrentVersion()
        renderLastDiagnosticUpload()

        release = UpdatePromptController.getRelease(intent)
        downloadedFile = savedInstanceState
            ?.getString(STATE_DOWNLOADED_PATH)
            ?.let(::File)
            ?.takeIf { it.exists() }

        val suppliedRelease = release
        if (suppliedRelease != null) {
            renderRelease(suppliedRelease)
            if (downloadedFile != null) {
                renderDownloaded()
            } else if (
                savedInstanceState == null &&
                UpdatePromptController.shouldAutoDownload(intent)
            ) {
                startDownload(suppliedRelease)
            }
        } else {
            checkForUpdate()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        downloadedFile?.takeIf { it.exists() }?.let {
            outState.putString(STATE_DOWNLOADED_PATH, it.absolutePath)
        }
    }

    override fun onResume() {
        super.onResume()
        // 横屏胶囊已常驻导航栏（由 BaseActivity 驱动），本页只负责竖屏页头胶囊
        if (coreStatus != null) {
            renderServiceStatusPills()
            statusHandler.removeCallbacks(statusTicker)
            statusHandler.post(statusTicker)
        }
    }

    override fun onPause() {
        statusHandler.removeCallbacks(statusTicker)
        super.onPause()
    }

    /** 无障碍/权限结果回来后立即刷新胶囊。 */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        renderServiceStatusPills()
    }

    private fun bindServiceStatusPills() {
        coreStatus = findViewById(R.id.tv_system_core_status)
        accStatus = findViewById(R.id.tv_system_acc_status)
        bridgeStatus = findViewById(R.id.tv_system_bridge_status)
        coreStatus?.setOnClickListener { SystemStatusPills.openSystemCenter(this) }
        accStatus?.setOnClickListener { SystemStatusPills.handleAccessibilityClick(this) }
        bridgeStatus?.setOnClickListener { SystemStatusPills.handleBridgeClick(this) }
    }

    private fun renderServiceStatusPills() {
        val core = coreStatus ?: return
        SystemStatusPills.apply(core, SystemStatusPills.corePill())
        accStatus?.let { SystemStatusPills.apply(it, SystemStatusPills.accessibilityPill()) }
        bridgeStatus?.let { SystemStatusPills.apply(it, SystemStatusPills.bridgePill()) }
    }

    private fun setServerStatusText(resId: Int) {
        serverStatus?.setText(resId)
    }

    private fun bindViews() {
        serverStatus = findViewById(R.id.tv_update_server_status)
        targetVersion = findViewById(R.id.tv_update_target_version)
        updateMeta = findViewById(R.id.tv_update_meta)
        updateNotes = findViewById(R.id.tv_update_notes)
        progress = findViewById(R.id.progress_update)
        progressText = findViewById(R.id.tv_update_progress)
        primaryButton = findViewById(R.id.btn_update_primary)
        uploadDiagnosticsButton = findViewById(R.id.btn_upload_diagnostics)
        diagnosticUploadStatus = findViewById(R.id.tv_diagnostic_upload_status)
        stepDownloadTag = findViewById(R.id.tv_step_download_tag)
        stepVerifyTag = findViewById(R.id.tv_step_verify_tag)
        stepInstallTag = findViewById(R.id.tv_step_install_tag)
    }

    private fun bindActions() {
        uploadDiagnosticsButton.setOnClickListener {
            confirmDiagnosticUpload()
        }
        primaryButton.setOnClickListener {
            val currentRelease = release
            when {
                downloadedFile?.exists() == true -> {
                    installDownloadedApk(downloadedFile!!)
                }
                currentRelease != null -> {
                    startDownload(currentRelease)
                }
                else -> {
                    checkForUpdate()
                }
            }
        }
    }

    private fun confirmDiagnosticUpload() {
        MaterialAlertDialogBuilder(
            this,
            R.style.ThemeOverlay_Hubery_BindingDialog
        )
            .setTitle(R.string.diagnostic_upload_confirm_title)
            .setMessage(R.string.diagnostic_upload_confirm_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.diagnostic_upload_action) { _, _ ->
                uploadDiagnostics()
            }
            .show()
    }

    private fun uploadDiagnostics() {
        uploadDiagnosticsButton.isEnabled = false
        uploadDiagnosticsButton.alpha = 0.62f
        diagnosticUploadStatus.setText(R.string.diagnostic_upload_collecting)
        FileLogger.i(TAG, "Manual diagnostic upload requested")

        lifecycleScope.launch {
            when (
                val result = DiagnosticReportManager.createAndUpload(
                    this@UpdateActivity,
                    reason = "manual_settings"
                )
            ) {
                is DiagnosticUploadResult.Success -> {
                    getSharedPreferences(DIAGNOSTIC_PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_REPORT_ID, result.reportId)
                        .apply()
                    diagnosticUploadStatus.text = getString(
                        R.string.diagnostic_upload_success,
                        result.reportId.take(8)
                    )
                    Toast.makeText(
                        this@UpdateActivity,
                        diagnosticUploadStatus.text,
                        Toast.LENGTH_LONG
                    ).show()
                }
                is DiagnosticUploadResult.Failed -> {
                    diagnosticUploadStatus.setText(R.string.diagnostic_upload_failed)
                    Toast.makeText(
                        this@UpdateActivity,
                        getString(
                            R.string.diagnostic_upload_failed_detail,
                            result.message
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            uploadDiagnosticsButton.isEnabled = true
            uploadDiagnosticsButton.alpha = 1f
        }
    }

    private fun renderLastDiagnosticUpload() {
        val reportId = getSharedPreferences(DIAGNOSTIC_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_REPORT_ID, null)
        if (!reportId.isNullOrBlank()) {
            diagnosticUploadStatus.text = getString(
                R.string.diagnostic_upload_last,
                reportId.take(8)
            )
        }
    }

    private fun renderCurrentVersion() {
        findViewById<TextView>(R.id.tv_update_current_version).text = getString(
            R.string.update_current_version_value,
            BuildConfig.VERSION_NAME
        )
        findViewById<TextView>(R.id.tv_update_current_description).text = getString(
            R.string.update_current_description,
            BuildConfig.VERSION_CODE
        )
    }

    private fun checkForUpdate() {
        activeJob?.cancel()
        setBusy(getString(R.string.update_checking))
        setServerStatusText(R.string.update_server_connecting)
        AppUpdateManager.lastServerStatus = UpdateServerStatus.CHECKING
        activeJob = lifecycleScope.launch {
            when (val result = AppUpdateManager.checkForUpdate()) {
                is UpdateCheckResult.Available -> {
                    release = result.release
                    renderRelease(result.release)
                }
                UpdateCheckResult.UpToDate -> {
                    release = null
                    AppUpdateManager.lastServerStatus = UpdateServerStatus.ONLINE
                    setServerStatusText(R.string.update_server_online)
                    targetVersion.setText(R.string.update_latest_title)
                    // 当前版本号已在左侧安装卡片展示，这里不再重复“已安装 x.y.z”。
                    updateMeta.visibility = View.GONE
                    updateNotes.setText(R.string.update_latest_description)
                    hideProgress()
                    primaryButton.isEnabled = true
                    primaryButton.setText(R.string.update_check_again)
                }
                is UpdateCheckResult.Failed -> {
                    release = null
                    AppUpdateManager.lastServerStatus = UpdateServerStatus.UNAVAILABLE
                    setServerStatusText(R.string.update_server_unavailable)
                    targetVersion.setText(R.string.update_check_failed_title)
                    updateMeta.visibility = View.VISIBLE
                    updateMeta.text = result.message
                    updateNotes.setText(R.string.update_check_failed_description)
                    hideProgress()
                    primaryButton.isEnabled = true
                    primaryButton.setText(R.string.update_retry)
                }
            }
        }
    }

    private fun renderRelease(value: AppRelease) {
        AppUpdateManager.lastServerStatus = UpdateServerStatus.ONLINE
        setServerStatusText(R.string.update_server_online)
        targetVersion.text = getString(
            R.string.update_target_version_value,
            value.versionName
        )
        updateMeta.visibility = View.VISIBLE
        updateMeta.text = getString(
            R.string.update_release_meta,
            value.versionCode,
            UpdatePromptController.formatFileSize(value.sizeBytes)
        )
        updateNotes.text = value.changelog
        hideProgress()
        primaryButton.isEnabled = true
        primaryButton.setText(R.string.update_download_action)
    }

    private fun startDownload(value: AppRelease) {
        activeJob?.cancel()
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = false
        progress.progress = 0
        progressText.visibility = View.VISIBLE
        progressText.setText(R.string.update_download_preparing)
        primaryButton.isEnabled = false
        primaryButton.setText(R.string.update_downloading)

        activeJob = lifecycleScope.launch {
            val result = AppUpdateManager.downloadUpdate(
                this@UpdateActivity,
                value
            ) { downloaded, total ->
                runOnUiThread {
                    stepDownloadTag.text = "第 1 步 · 进行中"
                    stepDownloadTag.setTextColor(ContextCompat.getColor(this@UpdateActivity, R.color.cockpit_blue_text))
                    val percent = if (total > 0) {
                        ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                    } else {
                        0
                    }
                    progress.isIndeterminate = total <= 0
                    progress.progress = percent
                    progressText.text = getString(
                        R.string.update_download_progress,
                        percent,
                        UpdatePromptController.formatFileSize(downloaded),
                        if (total > 0) {
                            UpdatePromptController.formatFileSize(total)
                        } else {
                            getString(R.string.update_size_unknown)
                        }
                    )
                }
            }

            result.onSuccess { file ->
                downloadedFile = file
                renderDownloaded()
            }.onFailure { error ->
                downloadedFile = null
                progress.visibility = View.GONE
                progressText.visibility = View.VISIBLE
                progressText.text = getString(
                    R.string.update_download_failed,
                    error.message ?: getString(R.string.update_unknown_error)
                )
                primaryButton.isEnabled = true
                primaryButton.setText(R.string.update_retry_download)
            }
        }
    }

    private fun renderDownloaded() {
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = false
        progress.progress = 100
        progressText.visibility = View.VISIBLE
        progressText.setText(R.string.update_download_complete)
        primaryButton.isEnabled = true
        primaryButton.setText(R.string.update_install_action)
        stepDownloadTag.text = "第 1 步 · 已完成"
        stepDownloadTag.setTextColor(ContextCompat.getColor(this, R.color.cockpit_mint_text))
        stepVerifyTag.text = "第 2 步 · 已校验"
        stepVerifyTag.setTextColor(ContextCompat.getColor(this, R.color.cockpit_mint_text))
        stepInstallTag.text = "第 3 步 · 待安装"
        stepInstallTag.setTextColor(ContextCompat.getColor(this, R.color.cockpit_blue_text))
    }

    private fun installDownloadedApk(apkFile: File) {
        if (!apkFile.exists()) {
            downloadedFile = null
            Toast.makeText(this, R.string.update_file_missing, Toast.LENGTH_SHORT).show()
            release?.let(::startDownload)
            return
        }

        primaryButton.isEnabled = false
        primaryButton.setText(R.string.update_installing)
        lifecycleScope.launch {
            when (val silent = UpdateInstallManager.trySilentInstall(this@UpdateActivity, apkFile)) {
                SilentInstallResult.Started -> {
                    progressText.setText(R.string.update_silent_install_started)
                }
                SilentInstallResult.NotCar,
                is SilentInstallResult.Failed -> {
                    openSystemInstaller(apkFile, silent)
                }
            }
        }
    }

    private fun openSystemInstaller(
        apkFile: File,
        silentResult: SilentInstallResult
    ) {
        when (val result = UpdateInstallManager.openSystemInstaller(this, apkFile)) {
            SystemInstallResult.InstallerOpened -> {
                primaryButton.isEnabled = true
                primaryButton.setText(R.string.update_install_action)
                if (silentResult is SilentInstallResult.Failed) {
                    Toast.makeText(
                        this,
                        R.string.update_silent_install_fallback,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            SystemInstallResult.PermissionRequired -> {
                primaryButton.isEnabled = true
                primaryButton.setText(R.string.update_install_action)
                showUnknownSourcesPermissionDialog()
            }
            is SystemInstallResult.Failed -> {
                primaryButton.isEnabled = true
                primaryButton.setText(R.string.update_install_action)
                Toast.makeText(
                    this,
                    getString(R.string.update_install_failed, result.message),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showUnknownSourcesPermissionDialog() {
        MaterialAlertDialogBuilder(
            this,
            R.style.ThemeOverlay_Hubery_BindingDialog
        )
            .setTitle(R.string.update_install_permission_title)
            .setMessage(R.string.update_install_permission_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.update_open_settings) { _, _ ->
                launchUnknownSourcesSettings()
            }
            .show()
    }

    private fun launchUnknownSourcesSettings() {
        val settingsIntent = UpdateInstallManager.unknownSourcesSettingsIntent(this)
        if (settingsIntent == null) {
            handleSettingsLaunchFailure(null)
            return
        }

        try {
            pendingPermissionInstall = true
            FileLogger.i(TAG, "Opening install permission settings: ${settingsIntent.action}")
            unknownSourcesLauncher.launch(settingsIntent)
        } catch (e: ActivityNotFoundException) {
            handleSettingsLaunchFailure(e)
        } catch (e: Exception) {
            handleSettingsLaunchFailure(e)
        }
    }

    private fun handleSettingsLaunchFailure(error: Exception?) {
        pendingPermissionInstall = false
        if (error == null) {
            FileLogger.w(TAG, "No install permission settings activity is available")
        } else {
            FileLogger.e(TAG, "Failed to open install permission settings", error)
        }
        progressText.visibility = View.VISIBLE
        progressText.setText(R.string.update_install_permission_unavailable)
        primaryButton.isEnabled = true
        primaryButton.setText(R.string.update_install_action)
        Toast.makeText(
            this,
            R.string.update_install_permission_unavailable,
            Toast.LENGTH_LONG
        ).show()
    }

    private fun setBusy(message: String) {
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        progressText.visibility = View.VISIBLE
        progressText.text = message
        primaryButton.isEnabled = false
        primaryButton.text = message
    }

    private fun hideProgress() {
        progress.visibility = View.GONE
        progressText.visibility = View.GONE
    }

    companion object {
        private const val TAG = "UpdateActivity"
        private const val STATE_DOWNLOADED_PATH = "downloaded_path"
        private const val DIAGNOSTIC_PREFS = "diagnostics"
        private const val KEY_LAST_REPORT_ID = "last_report_id"
        private const val STATUS_REFRESH_MS = 1000L

        fun createIntent(
            context: Context,
            release: AppRelease,
            autoDownload: Boolean
        ): Intent {
            return Intent(context, UpdateActivity::class.java).also {
                UpdatePromptController.putRelease(it, release, autoDownload)
            }
        }
    }
}
