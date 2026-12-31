package com.hubery.byd.auto.ui

import android.content.DialogInterface
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout
import com.hubery.byd.auto.R
import com.hubery.byd.auto.manager.BodyworkActionManager
import com.hubery.byd.auto.manager.KeyBindingManager
import com.hubery.byd.auto.manager.KeyBindingManager.CMD_MINIMAL_AC_PANEL
import com.hubery.byd.auto.manager.KeyBindingManager.CMD_NAVIGATE_COMPANY
import com.hubery.byd.auto.manager.KeyBindingManager.CMD_NAVIGATE_HOME
import com.hubery.byd.auto.manager.KeyBindingManager.CMD_QUICK_AC_CONTROL
import com.hubery.byd.auto.manager.KeyBindingManager.CMD_TOGGLE_FRONT_DEFROST
import com.hubery.byd.auto.manager.KeyBindingManager.CMD_VOICE_ASSISTANT
import com.hubery.byd.auto.manager.PanoramaKeyManager
import com.hubery.byd.auto.manager.PanoramaKeyManager.CMD_TOGGLE_TRANSPARENT_CHASSIS
import com.hubery.byd.auto.manager.PanoramaKeyPolicy
import com.hubery.byd.auto.util.FileLogger

class KeyConfigActivity : BaseActivity() {

    private lateinit var mappingListContainer: LinearLayout
    private lateinit var mappingEmptyState: View

    private var listeningDialog: AlertDialog? = null
    private var capturedDeviceName: String? = null
    private var capturedKeyCode: Int? = null
    private var bindingSessionId: String? = null
    private var cachedAppOptions: List<AppOption>? = null
    private var appLoadSeq = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileLogger.i(
            TAG,
            "Binding page create sdk=${Build.VERSION.SDK_INT}" +
                " model=${Build.MODEL} savedState=${savedInstanceState != null}"
        )
        setContentView(R.layout.activity_key_config)
        CockpitNavRailHelper.bind(this, CockpitTab.KEYS)
        bindViews()
        bindActions()
        refreshPageState()
        loadLaunchableAppsAsync { }
    }

    override fun onResume() {
        super.onResume()
        if (::mappingListContainer.isInitialized) {
            refreshPageState()
        }
    }

    override fun onDestroy() {
        stopListeningForKey()
        listeningDialog?.dismiss()
        listeningDialog = null
        super.onDestroy()
    }

    private fun bindViews() {
        mappingListContainer = findViewById(R.id.mapping_list_container)
        mappingEmptyState = findViewById(R.id.mapping_empty_state)
    }

    private fun bindActions() {
        findViewById<MaterialButton>(R.id.btn_start_key_capture).setOnClickListener {
            startListeningForKey()
        }
    }

    private fun refreshPageState() {
        refreshMappingsList()
    }

    private fun startListeningForKey() {
        bindingSessionId = System.currentTimeMillis().toString(36)
        logBindingStep("capture_open_requested")
        capturedDeviceName = null
        capturedKeyCode = null

        val dialogView = layoutInflater.inflate(R.layout.dialog_key_capture, null)
        val captureProgress = dialogView.findViewById<ProgressBar>(R.id.progress_key_capture)
        val captureBadge = dialogView.findViewById<TextView>(R.id.tv_key_capture_badge)
        val captureState = dialogView.findViewById<TextView>(R.id.tv_key_capture_state)
        val captureDetails = dialogView.findViewById<TextView>(R.id.tv_key_capture_details)

        listeningDialog = MaterialAlertDialogBuilder(
            this,
            R.style.ThemeOverlay_Hubery_BindingDialog
        )
            .setView(dialogView)
            .setPositiveButton(R.string.key_capture_next) { _, _ ->
                logBindingStep(
                    "capture_next_clicked",
                    "captured=${capturedDeviceName != null && capturedKeyCode != null}"
                )
                stopListeningForKey()
                val deviceName = capturedDeviceName
                val keyCode = capturedKeyCode
                if (deviceName != null && keyCode != null) {
                    showBindingEditorDialog(deviceName, keyCode)
                } else {
                    Toast.makeText(this, R.string.key_capture_empty, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                logBindingStep("capture_cancelled")
                stopListeningForKey()
            }
            .setOnDismissListener {
                logBindingStep("capture_dialog_dismissed")
                stopListeningForKey()
                listeningDialog = null
            }
            .setCancelable(false)
            .show()
        logBindingStep(
            "capture_dialog_shown",
            "screen=${resources.displayMetrics.widthPixels}x${resources.displayMetrics.heightPixels}"
        )

        val captureDialogWidth = resources.displayMetrics.widthPixels - dp(40)
        listeningDialog?.window?.setLayout(
            minOf(captureDialogWidth, dp(620)),
            WindowManager.LayoutParams.WRAP_CONTENT
        )
        listeningDialog
            ?.getButton(DialogInterface.BUTTON_POSITIVE)
            ?.isEnabled = false

        KeyBindingManager.onKeyCapturedListener = { deviceName, keyCode ->
            runOnUiThread {
                capturedDeviceName = deviceName
                capturedKeyCode = keyCode
                FileLogger.i(
                    TAG,
                    "bindingSession=${bindingSessionId.orEmpty()} step=capture_ui_update" +
                        " device=$deviceName keyCode=$keyCode"
                )
                captureProgress.visibility = View.GONE
                captureBadge.visibility = View.VISIBLE
                captureState.text = getString(R.string.key_capture_direction_detected)
                captureDetails.text = getString(
                    R.string.key_capture_result,
                    getString(R.string.key_mapping_direction_device),
                    deviceName,
                    keyCode
                )
                listeningDialog
                    ?.getButton(DialogInterface.BUTTON_POSITIVE)
                    ?.isEnabled = true
            }
        }
        KeyBindingManager.isListeningMode = true
    }

    private fun stopListeningForKey() {
        if (KeyBindingManager.isListeningMode) {
            logBindingStep("capture_listener_stopping")
        }
        KeyBindingManager.isListeningMode = false
        KeyBindingManager.onKeyCapturedListener = null
    }

    private fun showBindingEditorDialog(
        deviceName: String,
        keyCode: Int,
        existingMapping: MappingEntry? = null,
        existingGroup: List<MappingEntry> = emptyList()
    ) {
        val existingEntries = existingGroup.ifEmpty { listOfNotNull(existingMapping) }
        val gestureBindings = existingEntries.associateBy { it.parsedKey.clickType }
        val isEditing = existingEntries.isNotEmpty()
        logBindingStep(
            "editor_open_requested",
            "device=$deviceName keyCode=$keyCode editing=$isEditing"
        )
        val dialogView = layoutInflater.inflate(R.layout.dialog_key_binding_editor, null)
        logBindingStep(
            "editor_layout_inflated",
            "categories=${ACTION_CATEGORIES.size}"
        )

        if (isEditing) {
            dialogView.findViewById<TextView>(R.id.tv_binding_editor_title)
                .setText(R.string.key_binding_editor_edit_title)
            dialogView.findViewById<TextView>(R.id.tv_binding_editor_subtitle)
                .setText(R.string.key_binding_editor_edit_subtitle)
        }
        dialogView.findViewById<TextView>(R.id.tv_binding_device_badge).text = "盘"
        dialogView.findViewById<TextView>(R.id.tv_binding_device_name).text =
            getString(R.string.key_mapping_direction_device)
        dialogView.findViewById<TextView>(R.id.tv_binding_key_code).text =
            getString(R.string.key_mapping_key_code, keyCode.toString())

        val clickTypeGroup = dialogView.findViewById<MaterialButtonToggleGroup>(
            R.id.group_binding_click_type
        )
        val categoryInput = dialogView.findViewById<TextInputLayout>(
            R.id.input_binding_category
        )
        val actionInput = dialogView.findViewById<TextInputLayout>(
            R.id.input_binding_action
        )
        val appInput = dialogView.findViewById<TextInputLayout>(R.id.input_binding_app)
        val categoryDropdown = dialogView.findViewById<MaterialAutoCompleteTextView>(
            R.id.dropdown_binding_category
        )
        val actionDropdown = dialogView.findViewById<MaterialAutoCompleteTextView>(
            R.id.dropdown_binding_action
        )
        val appDropdown = dialogView.findViewById<MaterialAutoCompleteTextView>(
            R.id.dropdown_binding_app
        )
        val categoryHint = dialogView.findViewById<TextView>(R.id.tv_binding_category_hint)
        val bindingSummary = dialogView.findViewById<TextView>(R.id.tv_binding_summary)

        // 界面只提供单击/双击；旧版本遗留的 `_2`（长按）槽位不再可编辑，
        // 编辑已有按键时回退到单击槽位。
        val initialClickType = (existingMapping?.parsedKey?.clickType
            ?: existingEntries.firstOrNull()?.parsedKey?.clickType)
            ?.takeIf { it == CLICK_SINGLE || it == CLICK_DOUBLE }
            ?: CLICK_SINGLE
        val initialEntry = gestureBindings[initialClickType]
        val initialCategory = initialEntry?.let { mapping ->
            ACTION_CATEGORIES.firstOrNull { category ->
                category.actions.any { it.commandId == mapping.commandId }
            }
        }
        val initialAction = initialEntry?.let { mapping ->
            initialCategory?.actions?.firstOrNull {
                it.commandId == mapping.commandId
            }
        }
        val initialPackageName = initialEntry
            ?.takeIf { it.commandId == CMD_OPEN_APP }
            ?.let { KeyBindingManager.getMappedPackage(this, it.keyString) }

        var selectedClickType = initialClickType
        var selectedCategory = initialCategory ?: ACTION_CATEGORIES.first()
        var selectedAction: ActionOption? = null
        var selectedApp: AppOption? = null
        var appOptions: List<AppOption> = emptyList()
        var editorDialog: AlertDialog? = null

        fun updateCategoryHint() {
            val action = selectedAction
            categoryHint.text = when {
                action == null -> selectedCategory.description
                action.commandId == CMD_QUICK_AC_CONTROL -> if (selectedClickType == CLICK_SINGLE) {
                    "按一次切到温度、再按切到风量、再按退出；双击该键切换前挡除霜"
                } else {
                    "按一次切到温度、再按切到风量、再按退出"
                }
                else -> selectedCategory.description
            }
        }

        fun updateSummary() {
            val action = selectedAction
            if (action == null) {
                bindingSummary.setText(R.string.key_binding_summary_empty)
                return
            }

            val actionLabel = if (action.commandId == CMD_OPEN_APP && selectedApp != null) {
                getString(R.string.key_open_named_app, selectedApp?.label)
            } else {
                action.label
            }
            bindingSummary.text = getString(
                R.string.key_binding_summary,
                CLICK_TYPE_LABELS[selectedClickType],
                actionLabel
            )
        }

        fun updateSaveState() {
            val action = selectedAction
            val isReady = action != null &&
                (action.commandId != CMD_OPEN_APP || selectedApp != null)
            editorDialog
                ?.getButton(DialogInterface.BUTTON_POSITIVE)
                ?.isEnabled = isReady
            updateSummary()
        }

        fun showAppSelectorIfNeeded(
            action: ActionOption,
            preferredPackageName: String? = null
        ) {
            if (action.commandId != CMD_OPEN_APP) {
                selectedApp = null
                appInput.error = null
                appInput.visibility = View.GONE
                return
            }

            appInput.visibility = View.VISIBLE
            if (appOptions.isEmpty()) {
                val cached = cachedAppOptions
                if (cached != null) {
                    appOptions = cached
                    logBindingStep("editor_apps_loaded", "count=${appOptions.size}")
                } else {
                    appDropdown.setAdapter(createDropdownAdapter(emptyList()))
                    appDropdown.setText("", false)
                    appInput.helperText = "正在加载应用列表…"
                    loadLaunchableAppsAsync { apps ->
                        if (editorDialog?.isShowing != true) return@loadLaunchableAppsAsync
                        appInput.helperText = null
                        appOptions = apps
                        logBindingStep("editor_apps_loaded", "count=${apps.size}")
                        showAppSelectorIfNeeded(action, preferredPackageName)
                    }
                    return
                }
            }
            selectedApp = preferredPackageName
                ?.takeIf { it.isNotBlank() }
                ?.let { packageName ->
                    appOptions.firstOrNull { it.packageName == packageName }
                        ?: resolveAppOption(packageName).also { missingApp ->
                            appOptions = (appOptions + missingApp)
                                .sortedBy { it.label.lowercase() }
                        }
                }
            appDropdown.setAdapter(
                createDropdownAdapter(appOptions.map { it.label })
            )
            appDropdown.setText(selectedApp?.label.orEmpty(), false)
        }

        fun syncClickTypeAvailability(commandId: Int?) {
            // 透明底盘快捷键只支持单击（AutoVideo 的透明底盘按钮没有双击/长按语义）；
            // 其余动作在编辑已有绑定时也允许修改触发方式。
            val lockSingleClick = commandId == CMD_TOGGLE_TRANSPARENT_CHASSIS
            val buttonsEnabled = !lockSingleClick
            listOf(
                R.id.btn_binding_single,
                R.id.btn_binding_double
            ).forEach { buttonId ->
                dialogView.findViewById<MaterialButton>(buttonId).isEnabled = buttonsEnabled
            }
            if (lockSingleClick) {
                selectedClickType = CLICK_SINGLE
                clickTypeGroup.check(R.id.btn_binding_single)
            }
        }

        fun selectCategory(
            category: ActionCategory,
            preferredAction: ActionOption? = null,
            preferredPackageName: String? = null
        ) {
            selectedCategory = category
            selectedAction = preferredAction
            selectedApp = null
            actionInput.error = null
            appInput.error = null
            appInput.visibility = View.GONE
            actionDropdown.setText(preferredAction?.label.orEmpty(), false)
            actionDropdown.setAdapter(
                createDropdownAdapter(category.actions.map { it.label })
            )
            categoryHint.text = category.description
            updateCategoryHint()
            if (preferredAction != null) {
                showAppSelectorIfNeeded(preferredAction, preferredPackageName)
            }
            syncClickTypeAvailability(preferredAction?.commandId)
            updateSaveState()
        }

        fun loadGestureBinding(clickType: Int) {
            val entry = gestureBindings[clickType]
            if (entry == null) {
                selectedAction = null
                selectedApp = null
                actionInput.error = null
                appInput.error = null
                appInput.visibility = View.GONE
                actionDropdown.setText("", false)
                syncClickTypeAvailability(null)
                updateCategoryHint()
                updateSaveState()
                return
            }
            val category = ACTION_CATEGORIES.firstOrNull { actionCategory ->
                actionCategory.actions.any { it.commandId == entry.commandId }
            } ?: ACTION_CATEGORIES.first()
            val action = category.actions.firstOrNull { it.commandId == entry.commandId }
            val packageName = if (entry.commandId == CMD_OPEN_APP) {
                KeyBindingManager.getMappedPackage(this, entry.keyString)
            } else {
                null
            }
            categoryDropdown.setText(category.label, false)
            selectCategory(category, action, packageName)
        }

        categoryDropdown.setAdapter(
            createDropdownAdapter(ACTION_CATEGORIES.map { it.label })
        )
        categoryDropdown.setText(selectedCategory.label, false)
        selectCategory(selectedCategory, initialAction, initialPackageName)

        categoryDropdown.setOnItemClickListener { _, _, position, _ ->
            val category = ACTION_CATEGORIES.getOrNull(position)
            if (category == null) {
                logBindingStep(
                    "editor_invalid_category_position",
                    "position=$position size=${ACTION_CATEGORIES.size}",
                    warning = true
                )
                return@setOnItemClickListener
            }
            categoryDropdown.setText(category.label, false)
            categoryInput.error = null
            logBindingStep(
                "editor_category_selected",
                "position=$position category=${category.label}"
            )
            selectCategory(category)
        }
        actionDropdown.setOnItemClickListener { _, _, position, _ ->
            val action = selectedCategory.actions.getOrNull(position)
            if (action == null) {
                logBindingStep(
                    "editor_invalid_action_position",
                    "position=$position size=${selectedCategory.actions.size}" +
                        " category=${selectedCategory.label}",
                    warning = true
                )
                return@setOnItemClickListener
            }
            selectedAction = action
            actionDropdown.setText(action.label, false)
            actionInput.error = null
            logBindingStep(
                "editor_action_selected",
                "position=$position action=${action.label} cmdId=${action.commandId}"
            )
            showAppSelectorIfNeeded(action)
            syncClickTypeAvailability(action.commandId)
            updateCategoryHint()
            updateSaveState()
        }
        appDropdown.setOnItemClickListener { _, _, position, _ ->
            val app = appOptions.getOrNull(position)
            if (app == null) {
                logBindingStep(
                    "editor_invalid_app_position",
                    "position=$position size=${appOptions.size}",
                    warning = true
                )
                return@setOnItemClickListener
            }
            selectedApp = app
            appDropdown.setText(selectedApp?.label, false)
            appInput.error = null
            logBindingStep(
                "editor_app_selected",
                "position=$position package=${app.packageName}"
            )
            updateSaveState()
        }

        categoryDropdown.setOnClickListener { categoryDropdown.showDropDown() }
        actionDropdown.setOnClickListener { actionDropdown.showDropDown() }
        appDropdown.setOnClickListener { appDropdown.showDropDown() }

        clickTypeGroup.check(
            if (selectedClickType == CLICK_DOUBLE) {
                R.id.btn_binding_double
            } else {
                R.id.btn_binding_single
            }
        )
        clickTypeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val clickType = if (checkedId == R.id.btn_binding_double) {
                CLICK_DOUBLE
            } else {
                CLICK_SINGLE
            }
            if (clickType == selectedClickType) return@addOnButtonCheckedListener
            selectedClickType = clickType
            logBindingStep(
                "editor_click_type_selected",
                "clickType=$selectedClickType bound=${gestureBindings.containsKey(selectedClickType)}"
            )
            loadGestureBinding(selectedClickType)
        }

        val dialog = MaterialAlertDialogBuilder(
            this,
            R.style.ThemeOverlay_Hubery_BindingDialog
        )
            .setView(dialogView)
            .setPositiveButton(
                if (isEditing) R.string.key_binding_update else R.string.key_binding_save,
                null
            )
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        editorDialog = dialog

        dialog.setOnShowListener {
            logBindingStep("editor_dialog_shown")
            val maxWidth = resources.displayMetrics.widthPixels - dp(40)
            dialog.window?.setLayout(
                minOf(maxWidth, dp(760)),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            updateSaveState()

            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val action = selectedAction
                if (action == null) {
                    logBindingStep("editor_save_blocked", "reason=action_missing", true)
                    actionInput.error = getString(R.string.key_binding_action_required)
                    return@setOnClickListener
                }

                val currentEntry = gestureBindings[selectedClickType]
                logBindingStep(
                    "editor_save_started",
                    "device=$deviceName keyCode=$keyCode clickType=$selectedClickType" +
                        " action=${action.label} cmdId=${action.commandId}" +
                        " originalKey=${currentEntry?.keyString.orEmpty()}" +
                        " groupGestures=${gestureBindings.keys.sorted().joinToString(",")}"
                )
                val effectiveClickType = if (action.commandId == CMD_TOGGLE_TRANSPARENT_CHASSIS) {
                    CLICK_SINGLE
                } else {
                    selectedClickType
                }
                if (action.commandId == CMD_OPEN_APP) {
                    val app = selectedApp
                    if (app == null) {
                        logBindingStep("editor_save_blocked", "reason=app_missing", true)
                        appInput.error = getString(R.string.key_binding_app_required)
                        return@setOnClickListener
                    }
                    clearTransparentShortcutIfConflicting(deviceName, keyCode)
                    KeyBindingManager.saveAppMapping(
                        this,
                        deviceName,
                        keyCode,
                        effectiveClickType,
                        app.packageName
                    )
                } else if (action.commandId == CMD_TOGGLE_TRANSPARENT_CHASSIS) {
                    clearExistingKeyMappings(deviceName, keyCode)
                    PanoramaKeyManager.saveTransparentShortcut(
                        this,
                        deviceName,
                        keyCode,
                        effectiveClickType
                    )
                } else {
                    clearTransparentShortcutIfConflicting(deviceName, keyCode)
                    KeyBindingManager.saveMapping(
                        this,
                        deviceName,
                        keyCode,
                        effectiveClickType,
                        action.commandId
                    )
                }
                logBindingStep(
                    "editor_save_completed",
                    "mappingCount=${KeyBindingManager.getMappingCount()}"
                )

                Toast.makeText(
                    this,
                    getString(
                        if (isEditing) {
                            R.string.key_mapping_updated_detail
                        } else {
                            R.string.key_mapping_saved_detail
                        },
                        CLICK_TYPE_LABELS[effectiveClickType],
                        if (action.commandId == CMD_OPEN_APP) {
                            getString(R.string.key_open_named_app, selectedApp?.label)
                        } else {
                            action.label
                        }
                    ),
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
                refreshMappingsList()
                bindingSessionId = null
            }
        }
        dialog.setOnDismissListener {
            logBindingStep("editor_dialog_dismissed")
            bindingSessionId = null
        }
        dialog.show()
        logBindingStep("editor_show_invoked")
    }

    private fun clearExistingKeyMappings(deviceName: String, keyCode: Int) {
        val prefix = "${deviceName}_${keyCode}_"
        KeyBindingManager.getMappings().keys
            .filter { it.startsWith(prefix) }
            .forEach { keyString ->
                KeyBindingManager.removeMapping(this, keyString)
                logBindingStep("conflicting_mapping_removed", "key=$keyString")
            }
    }

    private fun clearTransparentShortcutIfConflicting(deviceName: String, keyCode: Int) {
        val shortcut = PanoramaKeyManager.getTransparentShortcut(this) ?: return
        if (!PanoramaKeyPolicy.isTransparentShortcutMatch(
                storedDeviceName = shortcut.deviceName,
                storedKeyCode = shortcut.keyCode,
                eventDeviceName = deviceName,
                eventKeyCode = keyCode
            )
        ) {
            return
        }
        PanoramaKeyManager.clearTransparentShortcut(this)
        logBindingStep(
            "transparent_shortcut_removed",
            "device=${shortcut.deviceName} key=${shortcut.keyCode}"
        )
    }

    private fun refreshMappingsList() {
        mappingListContainer.removeAllViews()
        // 原车语音键被“豆包语音”的语音键接管独占处理，不在自定义映射里展示，
        // 但在列表顶部放一张说明卡，避免用户捕获/绑定语音键时发现“没反应”。
        mappingListContainer.addView(createVoiceKeyInfoCard())
        val shortcut = PanoramaKeyManager.getTransparentShortcut(this)
        val entries = mutableListOf<MappingEntry>()
        KeyBindingManager.getMappings().forEach { (keyString, commandId) ->
            if (shortcut != null && keyString == shortcut.keyString) {
                return@forEach
            }
            entries += MappingEntry(
                keyString = keyString,
                commandId = commandId,
                parsedKey = parseMappingKey(keyString)
            )
        }
        if (shortcut != null) {
            entries += MappingEntry(
                keyString = shortcut.keyString,
                commandId = CMD_TOGGLE_TRANSPARENT_CHASSIS,
                parsedKey = parseMappingKey(shortcut.keyString)
            )
        }
        // 同一个物理按键的单击/双击在存储上仍是各自独立的映射槽位，
        // 但界面上合并成一张卡片展示，避免一个按键出现多条重复记录。
        val groups = entries
            .groupBy { "${it.parsedKey.deviceName}_${it.parsedKey.keyCode}" }
            .values
            .map { groupEntries ->
                MappingGroup(
                    deviceName = groupEntries.first().parsedKey.deviceName,
                    keyCode = groupEntries.first().parsedKey.keyCode,
                    entries = groupEntries.sortedBy { it.parsedKey.clickType }
                )
            }
            .sortedWith(
                compareBy<MappingGroup> { it.deviceName.lowercase() }
                    .thenBy { it.keyCode.toIntOrNull() ?: Int.MAX_VALUE }
                    .thenBy { it.keyCode }
            )

        mappingEmptyState.visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE

        groups.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(10)
                }
            }
            val leftCard = createMappingRow(pair[0]).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginEnd = dp(5)
                }
            }
            row.addView(leftCard)

            if (pair.size > 1) {
                val rightCard = createMappingRow(pair[1]).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    ).apply {
                        marginStart = dp(5)
                    }
                }
                row.addView(rightCard)
            } else {
                val spacer = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        0,
                        1f
                    ).apply {
                        marginStart = dp(5)
                    }
                }
                row.addView(spacer)
            }
            mappingListContainer.addView(row)
        }
    }

    /**
     * 语音键说明卡：展示当前接管状态与单击/双击行为，提示语音键不参与自定义映射。
     */
    private fun createVoiceKeyInfoCard(): View {
        val takeoverEnabled = com.hubery.byd.auto.voice.VoiceAssistantConfigStore
            .isNativeVoiceKeyEnabled(this)
        val card = MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            radius = dp(16).toFloat()
            cardElevation = 0f
            strokeWidth = dp(1)
            strokeColor = ContextCompat.getColor(context, R.color.cockpit_border_subtle)
            setCardBackgroundColor(ContextCompat.getColor(context, R.color.cockpit_bg_card))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val title = TextView(this).apply {
            text = if (takeoverEnabled) "原车语音键 · 已由“豆包语音”接管" else "原车语音键 · 未接管"
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.cockpit_text_primary))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val body = TextView(this).apply {
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(context, R.color.cockpit_text_secondary))
            setLineSpacing(dp(2).toFloat(), 1f)
            text = if (takeoverEnabled) {
                "语音键（Key 304/312/327/328/231）由语音模块独占处理，不参与自定义映射，也不会被“捕获新按键”捕获到。\n" +
                    "· 单击：唤起 / 退出豆包语音（原车小迪由唤醒词唤起）\n" +
                    "如需自定义语音键，请到「豆包语音」设置页关闭“方向盘语音键”开关。"
            } else {
                "语音键（Key 304/312/327/328/231）当前未接管，按下按原车行为触发小迪；" +
                    "如需自定义，可直接在下方“捕获新按键”中绑定动作（例如“唤起/退出豆包语音”），" +
                    "或在「豆包语音」设置页开启接管：单击唤起/退出豆包语音。"
            }
        }
        box.addView(title)
        box.addView(
            body,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        )
        card.addView(box)
        return card
    }

    private fun createMappingRow(group: MappingGroup): View {
        val entries = group.entries
        val primaryEntry = entries.firstOrNull { it.parsedKey.clickType == CLICK_SINGLE }
            ?: entries.first()
        val parsedKey = primaryEntry.parsedKey
        val card = layoutInflater.inflate(R.layout.item_key_binding_card, null) as MaterialCardView

        val iconBox = card.findViewById<FrameLayout>(R.id.fl_binding_icon_box)
        val iconView = card.findViewById<ImageView>(R.id.iv_binding_device_icon)
        val deviceNameView = card.findViewById<TextView>(R.id.tv_binding_item_device)
        val keyCodeView = card.findViewById<TextView>(R.id.tv_binding_item_keycode)
        val triggerView = card.findViewById<TextView>(R.id.tv_binding_item_trigger)
        val categoryView = card.findViewById<TextView>(R.id.tv_binding_item_category)
        val actionView = card.findViewById<TextView>(R.id.tv_binding_item_action)
        val editButton = card.findViewById<MaterialButton>(R.id.btn_binding_item_edit)
        val deleteButton = card.findViewById<MaterialButton>(R.id.btn_binding_item_delete)

        card.strokeColor = ContextCompat.getColor(this, R.color.cockpit_border_subtle)
        iconBox.setBackgroundResource(R.drawable.bg_cockpit_icon_blue)
        iconView.setImageResource(R.drawable.ic_cockpit_steering)
        ImageViewCompat.setImageTintList(iconView, ColorStateList.valueOf(ContextCompat.getColor(this, R.color.cockpit_blue_text)))

        val resolvedDeviceName = getString(R.string.key_mapping_direction_device)
        deviceNameView.text = resolvedDeviceName
        keyCodeView.text = getString(R.string.key_mapping_key_code, parsedKey.keyCode)

        if (entries.size <= 1) {
            triggerView.text = parsedKey.clickTypeLabel
            when (parsedKey.clickType) {
                CLICK_DOUBLE -> {
                    triggerView.setBackgroundResource(R.drawable.bg_cockpit_pill_neutral)
                    triggerView.setTextColor(ContextCompat.getColor(this, R.color.cockpit_blue_text))
                }
                else -> {
                    triggerView.setBackgroundResource(R.drawable.bg_cockpit_pill_neutral)
                    triggerView.setTextColor(ContextCompat.getColor(this, R.color.cockpit_mint_text))
                }
            }
            categoryView.text = "动作分类：${resolveCategoryLabel(primaryEntry.commandId)}"
            actionView.text = resolveActionLabel(primaryEntry.commandId, primaryEntry.keyString)
        } else {
            triggerView.text = entries.joinToString("/") { it.parsedKey.clickTypeLabel }
            triggerView.setBackgroundResource(R.drawable.bg_cockpit_pill_neutral)
            triggerView.setTextColor(ContextCompat.getColor(this, R.color.cockpit_blue_text))
            categoryView.text = "动作分类：" + entries
                .map { resolveCategoryLabel(it.commandId) }
                .distinct()
                .joinToString(" / ")
            actionView.text = entries.joinToString("\n") { entry ->
                "${entry.parsedKey.clickTypeLabel} · " +
                    resolveActionLabel(entry.commandId, entry.keyString)
            }
            actionView.layoutParams = actionView.layoutParams.apply {
                height = LinearLayout.LayoutParams.WRAP_CONTENT
            }
            actionView.minHeight = dp(38)
            actionView.maxLines = 4
            actionView.setPadding(dp(11), dp(8), dp(11), dp(8))
        }

        editButton.setOnClickListener { editGroup(group) }
        deleteButton.setOnClickListener {
            val clickLabels = entries.joinToString("、") { it.parsedKey.clickTypeLabel }
            MaterialAlertDialogBuilder(
                this@KeyConfigActivity,
                R.style.ThemeOverlay_Hubery_BindingDialog
            )
                .setTitle(R.string.key_delete_dialog_title)
                .setMessage(
                    getString(
                        R.string.key_delete_dialog_message,
                        resolvedDeviceName,
                        clickLabels
                    )
                )
                .setPositiveButton(R.string.key_mapping_delete) { _, _ ->
                    entries.forEach { entry ->
                        if (entry.commandId == CMD_TOGGLE_TRANSPARENT_CHASSIS) {
                            PanoramaKeyManager.clearTransparentShortcut(this@KeyConfigActivity)
                        } else {
                            KeyBindingManager.removeMapping(
                                this@KeyConfigActivity,
                                entry.keyString
                            )
                        }
                    }
                    refreshMappingsList()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        return card
    }

    private fun resolveCategoryLabel(commandId: Int): String {
        return ACTION_CATEGORIES
            .firstOrNull { cat -> cat.actions.any { it.commandId == commandId } }
            ?.label
            ?: "系统功能"
    }

    private fun editGroup(group: MappingGroup) {
        val keyCode = group.keyCode.toIntOrNull()
        if (keyCode == null) {
            FileLogger.w(
                TAG,
                "Cannot edit malformed mapping key=${group.deviceName}_${group.keyCode}"
            )
            Toast.makeText(
                this,
                R.string.key_mapping_edit_unavailable,
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        bindingSessionId = System.currentTimeMillis().toString(36)
        logBindingStep(
            "existing_mapping_edit_requested",
            "key=${group.deviceName}_${group.keyCode}" +
                " gestures=${group.entries.joinToString(",") { it.parsedKey.clickTypeLabel }}"
        )
        showBindingEditorDialog(
            deviceName = group.deviceName,
            keyCode = keyCode,
            existingGroup = group.entries
        )
    }

    private fun parseMappingKey(keyString: String): ParsedMappingKey {
        val segments = keyString.split("_")
        val hasClickType = segments.size >= 3 &&
            segments.last().toIntOrNull() in 0..2 &&
            segments[segments.lastIndex - 1].toIntOrNull() != null

        val keyCode = when {
            hasClickType -> segments[segments.lastIndex - 1]
            segments.size >= 2 -> segments.last()
            else -> keyString
        }
        val deviceName = when {
            hasClickType -> segments.dropLast(2).joinToString("_")
            segments.size >= 2 -> segments.dropLast(1).joinToString("_")
            else -> getString(R.string.key_unknown_device)
        }.ifBlank {
            getString(R.string.key_unknown_device)
        }
        val clickType = if (hasClickType) {
            segments.last().toIntOrNull() ?: CLICK_SINGLE
        } else {
            CLICK_SINGLE
        }

        return ParsedMappingKey(
            deviceName = deviceName,
            keyCode = keyCode,
            clickType = clickType,
            clickTypeLabel = CLICK_TYPE_LABELS.getOrElse(clickType) {
                CLICK_TYPE_LABELS[CLICK_SINGLE]
            }
        )
    }

    private fun resolveActionLabel(commandId: Int, keyString: String): String {
        if (commandId != CMD_OPEN_APP) {
            return ACTION_OPTIONS.entries
                .firstOrNull { it.value == commandId }
                ?.key
                ?: getString(R.string.key_unknown_action, commandId)
        }

        val packageName = KeyBindingManager.getMappedPackage(this, keyString)
        if (packageName.isBlank()) {
            return getString(R.string.key_open_app)
        }

        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            getString(
                R.string.key_open_named_app,
                packageManager.getApplicationLabel(appInfo)
            )
        } catch (_: PackageManager.NameNotFoundException) {
            getString(R.string.key_open_named_app, packageName)
        }
    }

    private fun loadLaunchableAppsAsync(onLoaded: (List<AppOption>) -> Unit) {
        val seq = ++appLoadSeq
        Thread({
            val apps = loadLaunchableApps()
            runOnUiThread {
                if (seq == appLoadSeq && !isFinishing && !isDestroyed) {
                    cachedAppOptions = apps
                    onLoaded(apps)
                }
            }
        }, "load-launchable-apps").start()
    }

    private fun loadLaunchableApps(): List<AppOption> {
        return try {
            packageManager
                .getInstalledPackages(PackageManager.GET_META_DATA)
                .mapNotNull { packageInfo ->
                    try {
                        val appInfo = packageInfo.applicationInfo ?: return@mapNotNull null
                        if (
                            packageManager.getLaunchIntentForPackage(
                                packageInfo.packageName
                            ) == null
                        ) {
                            return@mapNotNull null
                        }
                        AppOption(
                            label = packageManager.getApplicationLabel(appInfo).toString(),
                            packageName = packageInfo.packageName
                        )
                    } catch (error: RuntimeException) {
                        FileLogger.w(
                            TAG,
                            "Skip launchable app package=${packageInfo.packageName}" +
                                " error=${error.javaClass.simpleName}:${error.message}"
                        )
                        null
                    }
                }
                .sortedBy { it.label.lowercase() }
        } catch (error: Exception) {
            FileLogger.e(TAG, "Failed to load launchable apps", error)
            emptyList()
        }
    }

    private fun resolveAppOption(packageName: String): AppOption {
        val label = try {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        }
        return AppOption(label = label, packageName = packageName)
    }

    private fun logBindingStep(
        step: String,
        details: String = "",
        warning: Boolean = false
    ) {
        val message = buildString {
            append("bindingSession=")
            append(bindingSessionId ?: "none")
            append(" step=")
            append(step)
            if (details.isNotBlank()) {
                append(' ')
                append(details)
            }
        }
        if (warning) {
            FileLogger.w(TAG, message)
        } else {
            FileLogger.i(TAG, message)
        }
    }

    private fun createDropdownAdapter(items: List<String>): ArrayAdapter<String> {
        return ArrayAdapter(this, R.layout.item_binding_dropdown, items)
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private data class ParsedMappingKey(
        val deviceName: String,
        val keyCode: String,
        val clickType: Int,
        val clickTypeLabel: String
    )

    private data class MappingEntry(
        val keyString: String,
        val commandId: Int,
        val parsedKey: ParsedMappingKey
    )

    private data class MappingGroup(
        val deviceName: String,
        val keyCode: String,
        val entries: List<MappingEntry>
    )

    private data class ActionOption(
        val label: String,
        val commandId: Int
    )

    private data class ActionCategory(
        val label: String,
        val description: String,
        val actions: List<ActionOption>
    )

    private data class AppOption(
        val label: String,
        val packageName: String
    )

    companion object {
        private const val TAG = "KeyConfigActivity"
        private const val CLICK_SINGLE = 0
        private const val CLICK_DOUBLE = 1
        private const val CMD_OPEN_APP = 100

        // 保留索引 2 的“长按”仅用于兼容展示旧版本遗留的 `_2` 映射，界面不再提供该选项。
        private val CLICK_TYPE_LABELS = arrayOf("单击", "双击", "长按")

        private val ACTION_CATEGORIES = listOf(
            ActionCategory(
                label = "导航出行",
                description = "高德地图回家与去公司快捷导航",
                actions = listOf(
                    ActionOption("导航回家", CMD_NAVIGATE_HOME),
                    ActionOption("导航去公司", CMD_NAVIGATE_COMPANY)
                )
            ),
            ActionCategory(
                label = "车窗控制",
                description = "四门车窗统一控制或单独打开、关闭",
                actions = listOf(
                    ActionOption(
                        "全部车窗打开",
                        BodyworkActionManager.CMD_ALL_WINDOWS_OPEN
                    ),
                    ActionOption(
                        "全部车窗关闭",
                        BodyworkActionManager.CMD_ALL_WINDOWS_CLOSE
                    ),
                    ActionOption(
                        "全部车窗通风",
                        BodyworkActionManager.CMD_ALL_WINDOWS_VENTILATE
                    ),
                    ActionOption(
                        "全部车窗半开",
                        BodyworkActionManager.CMD_ALL_WINDOWS_HALF_OPEN
                    ),
                    ActionOption(
                        "全部车窗停止",
                        BodyworkActionManager.CMD_ALL_WINDOWS_STOP
                    ),
                    ActionOption(
                        "主驾车窗打开",
                        BodyworkActionManager.CMD_DRIVER_WINDOW_OPEN
                    ),
                    ActionOption(
                        "主驾车窗关闭",
                        BodyworkActionManager.CMD_DRIVER_WINDOW_CLOSE
                    ),
                    ActionOption(
                        "副驾车窗打开",
                        BodyworkActionManager.CMD_PASSENGER_WINDOW_OPEN
                    ),
                    ActionOption(
                        "副驾车窗关闭",
                        BodyworkActionManager.CMD_PASSENGER_WINDOW_CLOSE
                    ),
                    ActionOption(
                        "左后车窗打开",
                        BodyworkActionManager.CMD_REAR_LEFT_WINDOW_OPEN
                    ),
                    ActionOption(
                        "左后车窗关闭",
                        BodyworkActionManager.CMD_REAR_LEFT_WINDOW_CLOSE
                    ),
                    ActionOption(
                        "右后车窗打开",
                        BodyworkActionManager.CMD_REAR_RIGHT_WINDOW_OPEN
                    ),
                    ActionOption(
                        "右后车窗关闭",
                        BodyworkActionManager.CMD_REAR_RIGHT_WINDOW_CLOSE
                    )
                )
            ),
            ActionCategory(
                label = "天窗控制",
                description = "天窗开合、半开、通风与停止",
                actions = listOf(
                    ActionOption("天窗打开", BodyworkActionManager.CMD_MOON_ROOF_OPEN),
                    ActionOption("天窗关闭", BodyworkActionManager.CMD_MOON_ROOF_CLOSE),
                    ActionOption(
                        "天窗半开",
                        BodyworkActionManager.CMD_MOON_ROOF_HALF_OPEN
                    ),
                    ActionOption(
                        "天窗通风",
                        BodyworkActionManager.CMD_MOON_ROOF_VENTILATE
                    ),
                    ActionOption("天窗停止", BodyworkActionManager.CMD_MOON_ROOF_STOP)
                )
            ),
            ActionCategory(
                label = "空调模式",
                description = "手册空调按键命令：空调开关/切换、循环、除霜（后挡除霜联动后视镜加热）、压缩机、通风、最大制冷、自动模式",
                actions = listOf(
                    ActionOption("空调快调（温度/风量）", CMD_QUICK_AC_CONTROL),
                    ActionOption("空调开关（切换）", KeyBindingManager.CMD_AC_POWER_TOGGLE),
                    ActionOption("开启空调", 1),
                    ActionOption("关闭空调", 2),
                    ActionOption("内循环", 5),
                    ActionOption("外循环", 6),
                    ActionOption("内外循环切换", KeyBindingManager.CMD_AC_CYCLE_TOGGLE),
                    ActionOption("开启前挡除霜", 7),
                    ActionOption("关闭前挡除霜", 8),
                    ActionOption("前挡除霜切换", CMD_TOGGLE_FRONT_DEFROST),
                    ActionOption("开启后挡除霜", 9),
                    ActionOption("关闭后挡除霜", 10),
                    ActionOption(
                        "后挡除霜/后视镜加热（切换）",
                        KeyBindingManager.CMD_AC_REAR_DEFROST_TOGGLE
                    ),
                    ActionOption("自动空调模式", 21),
                    ActionOption("手动空调模式", 22),
                    ActionOption("自动/手动模式切换", KeyBindingManager.CMD_AC_AUTO_TOGGLE),
                    ActionOption("开启压缩机", 23),
                    ActionOption("关闭压缩机", 24),
                    ActionOption("压缩机切换", KeyBindingManager.CMD_AC_COMPRESSOR_TOGGLE),
                    ActionOption("开启通风", 25),
                    ActionOption("关闭通风", 26),
                    ActionOption("通风切换", KeyBindingManager.CMD_AC_VENTILATION_TOGGLE),
                    ActionOption("最大制冷开启", KeyBindingManager.CMD_AC_MAX_COOLING_ON),
                    ActionOption("最大制冷关闭", KeyBindingManager.CMD_AC_MAX_COOLING_OFF),
                    ActionOption("最大制冷切换", KeyBindingManager.CMD_AC_MAX_COOLING_TOGGLE)
                )
            ),
            ActionCategory(
                label = "温度与送风",
                description = "调节风量、出风方向（吹面/吹脚/除霜三个开关可单独开关）、主副驾温度与温度快调（不提供分控模式切换）",
                actions = listOf(
                    ActionOption("风量 +1", 11),
                    ActionOption("风量 -1", 12),
                    ActionOption("主驾温度 +1度", KeyBindingManager.CMD_AC_DRIVER_TEMP_UP),
                    ActionOption("主驾温度 -1度", KeyBindingManager.CMD_AC_DRIVER_TEMP_DOWN),
                    ActionOption("副驾温度 +1度", KeyBindingManager.CMD_AC_PASSENGER_TEMP_UP),
                    ActionOption("副驾温度 -1度", KeyBindingManager.CMD_AC_PASSENGER_TEMP_DOWN),
                    ActionOption("温度 +5度", 17),
                    ActionOption("温度 -5度", 18),
                    ActionOption("吹面", 13),
                    ActionOption("吹脚", 14),
                    ActionOption("吹面和吹脚", 15),
                    ActionOption("除霜出风", 16),
                    ActionOption("吹面开关（切换）", KeyBindingManager.CMD_AC_WIND_FACE_TOGGLE),
                    ActionOption("吹脚开关（切换）", KeyBindingManager.CMD_AC_WIND_FOOT_TOGGLE),
                    ActionOption("除霜出风开关（切换）", KeyBindingManager.CMD_AC_WIND_DEFROST_TOGGLE),
                    ActionOption("吹风模式循环切换", KeyBindingManager.CMD_AC_WIND_MODE_CYCLE),
                    ActionOption("吹脚除霜", KeyBindingManager.CMD_AC_WIND_MODE_FOOT_DEFROST),
                    ActionOption("全面除霜", KeyBindingManager.CMD_AC_WIND_MODE_ALL_DEFROST),
                    ActionOption("吹面除霜", KeyBindingManager.CMD_AC_WIND_MODE_FACE_DEFROST)
                )
            ),
            // 门锁控车命令已在控车调试页注释，暂未验证，这里同步注释；恢复时取消注释即可。
            // ActionCategory(
            //     label = "车身安全",
            //     description = "车门锁止与解锁",
            //     actions = listOf(
            //         ActionOption("锁车", 30),
            //         ActionOption("解锁", 31)
            //     )
            // ),
            ActionCategory(
                label = "360 全景",
                description = "仅在 360 全景影像显示时生效的快捷动作，不影响普通驾驶按键",
                actions = listOf(
                    ActionOption(
                        "透明底盘切换（仅360全景）",
                        CMD_TOGGLE_TRANSPARENT_CHASSIS
                    )
                )
            ),
            ActionCategory(
                label = "系统与应用",
                description = "屏幕、悬浮窗、分屏与应用启动",
                actions = listOf(
                    ActionOption("强制横屏", 40),
                    ActionOption("取消强制横屏", 41),
                    ActionOption("打开空调操作界面", KeyBindingManager.CMD_OPEN_AC_CLIMATE),
                    ActionOption("打开空调设置", KeyBindingManager.CMD_OPEN_AC_SETTINGS),
                    ActionOption("打开/关闭空调悬浮窗", 150),
                    ActionOption("调起/隐藏极简空调面板", CMD_MINIMAL_AC_PANEL),
                    ActionOption("唤起/退出豆包语音", CMD_VOICE_ASSISTANT),
                    ActionOption("分屏", 60),
                    ActionOption("打开三方应用", CMD_OPEN_APP)
                )
            )
        )

        private val ACTION_OPTIONS = linkedMapOf<String, Int>().apply {
            ACTION_CATEGORIES.forEach { category ->
                category.actions.forEach { action ->
                    put(action.label, action.commandId)
                }
            }
        }

        fun actionLabelFor(commandId: Int): String {
            return ACTION_OPTIONS.entries.firstOrNull { it.value == commandId }?.key
                ?: "指令 #$commandId"
        }
    }
}
