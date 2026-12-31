package com.hubery.byd.auto.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.hubery.byd.auto.R
import com.hubery.byd.auto.voice.DoubaoVoiceEngineManager
import com.hubery.byd.auto.voice.FloatVoiceAssistantManager
import com.hubery.byd.auto.voice.FloatVoiceBallManager
import com.hubery.byd.auto.voice.VoiceAssistantConfig
import com.hubery.byd.auto.voice.VoiceAssistantConfigStore
import com.hubery.byd.auto.voice.VoiceSessionState
import com.hubery.byd.auto.voice.VoiceUiSnapshot
import com.hubery.byd.auto.voice.VoiceWaveStyle
import com.hubery.byd.auto.voice.VoiceWaveView

class VoiceAssistantConfigActivity : BaseActivity() {

    private lateinit var tvEnvStatus: TextView
    private lateinit var tvMicStatus: TextView
    private lateinit var tvAecStatus: TextView
    private lateinit var tvSessionDiag: TextView
    private lateinit var btnRequestMic: MaterialButton

    private lateinit var etApiKey: EditText
    private lateinit var btnToggleKeyVis: TextView
    private lateinit var spVoicePreset: Spinner
    private lateinit var etVoiceId: EditText
    private lateinit var switchWebSearch: SwitchMaterial
    private lateinit var etWebSearchKey: EditText
    private lateinit var spWebSearchType: Spinner
    private lateinit var switchQuic: SwitchMaterial
    private lateinit var switchFloatingBall: SwitchMaterial
    private lateinit var switchNativeVoiceKey: SwitchMaterial
    private lateinit var spWaveStyle: Spinner
    private lateinit var previewWaveView: VoiceWaveView
    private lateinit var etModel: EditText
    private lateinit var etAddress: EditText
    private lateinit var etFrontierUrl: EditText

    private lateinit var switchTools: SwitchMaterial
    private lateinit var switchGreeting: SwitchMaterial
    private lateinit var switchRecordDump: SwitchMaterial
    private lateinit var etGreeting: EditText
    private lateinit var spIdleTimeout: Spinner
    private lateinit var etInstructions: EditText

    private lateinit var btnReset: MaterialButton
    private lateinit var btnSave: MaterialButton
    private lateinit var btnTest: MaterialButton

    private var keyVisible = false
    private var ignoreRecordDumpCallback = false
    private var ignorePresetCallback = false
    private val idleTimeoutOptions = listOf(30, 60, 120, 180)
    private val webSearchTypeOptions = listOf(
        "web_global_api" to "豆包搜索 Global 版（web_global_api）",
        "web_custom_api" to "豆包搜索 Custom 版（web_custom_api）"
    )

    private val voiceStateListener = DoubaoVoiceEngineManager.StateListener { snapshot ->
        renderSessionDiag(snapshot)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_voice_assistant_config)
        CockpitNavRailHelper.bind(this, CockpitTab.VOICE)
        // 本页现为应用入口：承接原总览页的启动引导、权限请求与无障碍自愈逻辑
        AppStartupController.onAppOpened(this)

        bindViews()
        setupSpinners()
        loadConfigToUi(VoiceAssistantConfigStore.load(this))
        bindActions()
        refreshStatuses()
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
        DoubaoVoiceEngineManager.addListener(voiceStateListener)
    }

    override fun onPause() {
        DoubaoVoiceEngineManager.removeListener(voiceStateListener)
        super.onPause()
    }

    private fun bindViews() {
        tvEnvStatus = findViewById(R.id.tv_voice_env_status)
        tvMicStatus = findViewById(R.id.tv_voice_mic_status)
        tvAecStatus = findViewById(R.id.tv_voice_aec_status)
        tvSessionDiag = findViewById(R.id.tv_voice_session_diag)
        btnRequestMic = findViewById(R.id.btn_voice_request_mic)

        etApiKey = findViewById(R.id.et_voice_api_key)
        btnToggleKeyVis = findViewById(R.id.btn_voice_toggle_key_vis)
        spVoicePreset = findViewById(R.id.sp_voice_preset)
        etVoiceId = findViewById(R.id.et_voice_id)
        switchWebSearch = findViewById(R.id.switch_voice_web_search)
        etWebSearchKey = findViewById(R.id.et_voice_web_search_key)
        spWebSearchType = findViewById(R.id.sp_voice_web_search_type)
        switchQuic = findViewById(R.id.switch_voice_quic)
        switchFloatingBall = findViewById(R.id.switch_voice_floating_ball)
        switchNativeVoiceKey = findViewById(R.id.switch_voice_native_key)
        spWaveStyle = findViewById(R.id.sp_voice_wave_style)
        previewWaveView = findViewById(R.id.preview_voice_wave)
        previewWaveView.setPreviewMode(true)
        previewWaveView.setSessionState(VoiceSessionState.LISTENING)
        etModel = findViewById(R.id.et_voice_model)
        etAddress = findViewById(R.id.et_voice_address)
        etFrontierUrl = findViewById(R.id.et_voice_frontier_url)

        switchTools = findViewById(R.id.switch_voice_tools)
        switchGreeting = findViewById(R.id.switch_voice_greeting)
        switchRecordDump = findViewById(R.id.switch_voice_record_dump)
        etGreeting = findViewById(R.id.et_voice_greeting)
        spIdleTimeout = findViewById(R.id.sp_voice_idle_timeout)
        etInstructions = findViewById(R.id.et_voice_instructions)

        btnReset = findViewById(R.id.btn_voice_cfg_reset)
        btnSave = findViewById(R.id.btn_voice_cfg_save)
        btnTest = findViewById(R.id.btn_voice_cfg_test)
    }

    private fun <T> darkSpinnerAdapter(items: List<T>): ArrayAdapter<T> {
        return ArrayAdapter(this, R.layout.item_spinner_selected, items).apply {
            setDropDownViewResource(R.layout.item_spinner_dropdown)
        }
    }

    private fun setupSpinners() {
        spVoicePreset.setPopupBackgroundDrawable(resources.getDrawable(R.drawable.bg_cockpit_popup, theme))
        spIdleTimeout.setPopupBackgroundDrawable(resources.getDrawable(R.drawable.bg_cockpit_popup, theme))
        spWaveStyle.setPopupBackgroundDrawable(resources.getDrawable(R.drawable.bg_cockpit_popup, theme))
        spWebSearchType.setPopupBackgroundDrawable(resources.getDrawable(R.drawable.bg_cockpit_popup, theme))
        spWebSearchType.adapter = darkSpinnerAdapter(webSearchTypeOptions.map { it.second })

        val presetLabels = VoiceAssistantConfig.VOICE_PRESETS.map { it.label } + "自定义音色"
        spVoicePreset.adapter = darkSpinnerAdapter(presetLabels)
        spVoicePreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (ignorePresetCallback) return
                val preset = VoiceAssistantConfig.VOICE_PRESETS.getOrNull(position) ?: return
                etVoiceId.setText(preset.id)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        val timeoutLabels = idleTimeoutOptions.map { "${it} 秒" }
        spIdleTimeout.adapter = darkSpinnerAdapter(timeoutLabels)

        val styleLabels = VoiceWaveStyle.entries.map { it.label }
        spWaveStyle.adapter = darkSpinnerAdapter(styleLabels)
        spWaveStyle.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val style = VoiceWaveStyle.entries.getOrElse(position) { VoiceWaveStyle.AURORA_RIBBON }
                previewWaveView.setWaveStyle(style)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun loadConfigToUi(config: VoiceAssistantConfig) {
        etApiKey.setText(config.apiKey)
        etVoiceId.setText(config.voiceId)
        switchWebSearch.isChecked = config.enableWebSearch
        etWebSearchKey.setText(config.webSearchApiKey)
        val typeIndex = webSearchTypeOptions.indexOfFirst { it.first == config.webSearchType.trim() }
        spWebSearchType.setSelection(if (typeIndex >= 0) typeIndex else 0)
        ignorePresetCallback = true
        val presetIndex = VoiceAssistantConfig.VOICE_PRESETS.indexOfFirst { it.id == config.voiceId }
        spVoicePreset.setSelection(
            if (presetIndex >= 0) presetIndex else VoiceAssistantConfig.VOICE_PRESETS.size
        )
        ignorePresetCallback = false

        switchQuic.isChecked = config.useQuicTransport
        switchFloatingBall.isChecked = config.showFloatingBall
        switchNativeVoiceKey.isChecked = config.nativeVoiceKeyDoubao
        spWaveStyle.setSelection(config.waveStyle.ordinal)
        previewWaveView.setWaveStyle(config.waveStyle)
        etModel.setText(config.modelVersion)
        etAddress.setText(config.dialogAddress)
        etFrontierUrl.setText(config.frontierUrl)

        switchTools.isChecked = config.enableVehicleTools
        switchGreeting.isChecked = config.enableGreeting
        etGreeting.isVisible = config.enableGreeting
        ignoreRecordDumpCallback = true
        switchRecordDump.isChecked = config.enableRecordDump
        ignoreRecordDumpCallback = false
        etGreeting.setText(config.greetingText)
        val timeoutIndex = idleTimeoutOptions.indexOf(config.idleTimeoutSeconds).let {
            if (it >= 0) it else 1
        }
        spIdleTimeout.setSelection(timeoutIndex)
        etInstructions.setText(config.customInstructions)
    }

    private fun readConfigFromUi(): VoiceAssistantConfig {
        val timeout = idleTimeoutOptions.getOrElse(spIdleTimeout.selectedItemPosition) {
            VoiceAssistantConfig.DEFAULT_IDLE_TIMEOUT_SECONDS
        }
        val webSearchType = webSearchTypeOptions.getOrElse(spWebSearchType.selectedItemPosition) {
            webSearchTypeOptions[0]
        }.first
        return VoiceAssistantConfig(
            apiKey = etApiKey.text.toString().trim(),
            dialogAddress = etAddress.text.toString().trim().ifEmpty { VoiceAssistantConfig.DEFAULT_DIALOG_ADDRESS },
            dialogUri = VoiceAssistantConfig.DEFAULT_DIALOG_URI,
            frontierUrl = etFrontierUrl.text.toString().trim().ifEmpty { VoiceAssistantConfig.DEFAULT_FRONTIER_URL },
            useQuicTransport = switchQuic.isChecked,
            showFloatingBall = switchFloatingBall.isChecked,
            nativeVoiceKeyDoubao = switchNativeVoiceKey.isChecked,
            waveStyle = VoiceWaveStyle.entries.getOrElse(spWaveStyle.selectedItemPosition) {
                VoiceWaveStyle.AURORA_RIBBON
            },
            modelVersion = etModel.text.toString().trim().ifEmpty { VoiceAssistantConfig.DEFAULT_MODEL_VERSION },
            voiceId = etVoiceId.text.toString().trim().ifEmpty { VoiceAssistantConfig.DEFAULT_VOICE_ID },
            enableVehicleTools = switchTools.isChecked,
            enableWebSearch = switchWebSearch.isChecked,
            webSearchApiKey = etWebSearchKey.text.toString().trim(),
            webSearchType = webSearchType,
            enableGreeting = switchGreeting.isChecked,
            greetingText = etGreeting.text.toString().trim().ifEmpty { VoiceAssistantConfig.DEFAULT_GREETING_TEXT },
            idleTimeoutSeconds = timeout,
            customInstructions = etInstructions.text.toString().trim(),
            enableRecordDump = switchRecordDump.isChecked
        )
    }

    private fun bindActions() {
        // 欢迎语开关与文本框联动：关闭时隐藏输入框
        switchGreeting.setOnCheckedChangeListener { _, checked ->
            etGreeting.isVisible = checked
        }
        // 诊断开关拨动即持久化，避免只拨开关未点“保存”导致不生效。
        switchRecordDump.setOnCheckedChangeListener { _, checked ->
            if (ignoreRecordDumpCallback) return@setOnCheckedChangeListener
            val current = VoiceAssistantConfigStore.load(this)
            VoiceAssistantConfigStore.save(this, current.copy(enableRecordDump = checked))
        }

        btnToggleKeyVis.setOnClickListener {
            keyVisible = !keyVisible
            etApiKey.inputType = if (keyVisible) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            etApiKey.setSelection(etApiKey.text?.length ?: 0)
            btnToggleKeyVis.text = if (keyVisible) "隐藏" else "显示"
        }

        btnRequestMic.setOnClickListener {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQ_MIC_PERMISSION
            )
        }

        btnReset.setOnClickListener {
            val defaults = VoiceAssistantConfigStore.reset(this)
            loadConfigToUi(defaults)
            Toast.makeText(this, R.string.voice_cfg_reset_done, Toast.LENGTH_SHORT).show()
        }

        btnSave.setOnClickListener {
            val cfg = readConfigFromUi()
            VoiceAssistantConfigStore.save(this, cfg)
            FloatVoiceBallManager.setEnabled(this, cfg.showFloatingBall)
            FloatVoiceAssistantManager.applyWaveStyle(cfg.waveStyle)
            Toast.makeText(this, R.string.voice_cfg_saved, Toast.LENGTH_SHORT).show()
            if (cfg.nativeVoiceKeyDoubao && !com.hubery.byd.auto.service.NavBarAccessibilityService.isRunning) {
                Toast.makeText(this, "方向盘语音键接管需启用无障碍服务", Toast.LENGTH_LONG).show()
            }
            refreshStatuses()
        }

        btnTest.setOnClickListener {
            val cfg = readConfigFromUi()
            VoiceAssistantConfigStore.save(this, cfg)
            FloatVoiceBallManager.setEnabled(this, cfg.showFloatingBall)
            FloatVoiceAssistantManager.applyWaveStyle(cfg.waveStyle)
            if (cfg.nativeVoiceKeyDoubao && !com.hubery.byd.auto.service.NavBarAccessibilityService.isRunning) {
                Toast.makeText(this, "方向盘语音键接管需启用无障碍服务", Toast.LENGTH_LONG).show()
            }
            if (cfg.effectiveApiKey().isEmpty()) {
                Toast.makeText(this, R.string.voice_cfg_need_key_toast, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            FloatVoiceAssistantManager.showAndStart(this)
        }
    }

    private fun refreshStatuses() {
        val envOk = DoubaoVoiceEngineManager.environmentPrepared
        tvEnvStatus.text = if (envOk) {
            "● Frontier 已就绪"
        } else {
            "● Frontier 未就绪(${DoubaoVoiceEngineManager.environmentErrorCode ?: "-"})"
        }
        applyBadgeStyle(tvEnvStatus, envOk)

        val micOk = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        tvMicStatus.text = if (micOk) "● 麦克风已授权" else "● 缺少麦克风权限"
        applyBadgeStyle(tvMicStatus, micOk)
        btnRequestMic.visibility = if (micOk) View.GONE else View.VISIBLE

        val aecOk = DoubaoVoiceEngineManager.isAecModelReady(this)
        tvAecStatus.text = if (aecOk) "● AEC 模型已就绪" else "● AEC 模型缺失"
        applyBadgeStyle(tvAecStatus, aecOk)

        renderSessionDiag(DoubaoVoiceEngineManager.currentSnapshot)
    }

    private fun renderSessionDiag(snapshot: VoiceUiSnapshot) {
        val logId = snapshot.logId.ifEmpty { DoubaoVoiceEngineManager.lastLogId }.ifEmpty { "暂无" }
        val detail = snapshot.statusDetail.ifEmpty { "无" }
        tvSessionDiag.text = "当前状态：${snapshot.state} · 详情：$detail · 最近 log_id：$logId"
    }

    private fun applyBadgeStyle(view: TextView, ok: Boolean) {
        view.setBackgroundResource(if (ok) R.drawable.bg_cockpit_pill_mint else R.drawable.bg_cockpit_pill_amber)
        view.setTextColor(ContextCompat.getColor(this, if (ok) R.color.cockpit_mint_text else R.color.cockpit_amber_text))
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC_PERMISSION) {
            refreshStatuses()
        }
    }

    companion object {
        private const val REQ_MIC_PERMISSION = 2001
    }
}
