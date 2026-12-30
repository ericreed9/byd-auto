package com.hubery.byd.auto.manager

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.view.KeyEvent
import android.widget.Toast
import com.hubery.byd.auto.service.BYDCoreService
import com.hubery.byd.auto.sdk.BYDAutoAcDevice
import com.hubery.byd.auto.util.FileLogger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object KeyBindingManager {
    private const val TAG = "KeyBindingManager"
    private const val PREFS_NAME = "KeyBindings"
    private const val LEGACY_PREFS_NAME = "BluetoothKeyMappings"
    const val CMD_NAVIGATE_HOME = 160
    const val CMD_NAVIGATE_COMPANY = 161
    const val CMD_MINIMAL_AC_PANEL = 151
    const val CMD_VOICE_ASSISTANT = 152
    const val CMD_QUICK_AC_CONTROL = 153
    const val CMD_TOGGLE_FRONT_DEFROST = 154
    const val DEFAULT_QUICK_AC_KEYCODE = 289

    // 手册空调按键命令（分控按键不实现；后挡除霜与车外后视镜加热为同一按键联动）
    const val CMD_AC_MAX_COOLING_ON = 27
    const val CMD_AC_MAX_COOLING_OFF = 28
    const val CMD_AC_MAX_COOLING_TOGGLE = 29
    const val CMD_AC_DRIVER_TEMP_UP = 42
    const val CMD_AC_DRIVER_TEMP_DOWN = 43
    const val CMD_AC_PASSENGER_TEMP_UP = 44
    const val CMD_AC_PASSENGER_TEMP_DOWN = 45
    const val CMD_AC_POWER_TOGGLE = 46
    const val CMD_AC_AUTO_TOGGLE = 47
    const val CMD_AC_COMPRESSOR_TOGGLE = 48
    const val CMD_AC_CYCLE_TOGGLE = 49
    const val CMD_AC_VENTILATION_TOGGLE = 51
    const val CMD_AC_WIND_MODE_CYCLE = 52
    const val CMD_AC_WIND_MODE_FOOT_DEFROST = 53
    const val CMD_AC_WIND_MODE_ALL_DEFROST = 54
    const val CMD_AC_WIND_MODE_FACE_DEFROST = 55
    const val CMD_AC_REAR_DEFROST_TOGGLE = 56
    const val CMD_OPEN_AC_CLIMATE = 57
    const val CMD_OPEN_AC_SETTINGS = 58
    /** 吹风模式面板的三个独立风向开关（吹面/吹脚/除霜出风），各自切换开/关。 */
    const val CMD_AC_WIND_FACE_TOGGLE = 61
    const val CMD_AC_WIND_FOOT_TOGGLE = 62
    const val CMD_AC_WIND_DEFROST_TOGGLE = 63

    /** 需要读取车机状态再写入的空调命令：放到后台串行线程执行，避免阻塞主线程。 */
    private val ASYNC_AC_COMMAND_IDS = setOf(
        CMD_TOGGLE_FRONT_DEFROST,
        CMD_AC_MAX_COOLING_ON,
        CMD_AC_MAX_COOLING_OFF,
        CMD_AC_MAX_COOLING_TOGGLE,
        CMD_AC_DRIVER_TEMP_UP,
        CMD_AC_DRIVER_TEMP_DOWN,
        CMD_AC_PASSENGER_TEMP_UP,
        CMD_AC_PASSENGER_TEMP_DOWN,
        CMD_AC_POWER_TOGGLE,
        CMD_AC_AUTO_TOGGLE,
        CMD_AC_COMPRESSOR_TOGGLE,
        CMD_AC_CYCLE_TOGGLE,
        CMD_AC_VENTILATION_TOGGLE,
        CMD_AC_WIND_MODE_CYCLE,
        CMD_AC_WIND_MODE_FOOT_DEFROST,
        CMD_AC_WIND_MODE_ALL_DEFROST,
        CMD_AC_WIND_MODE_FACE_DEFROST,
        CMD_AC_REAR_DEFROST_TOGGLE,
        CMD_AC_WIND_FACE_TOGGLE,
        CMD_AC_WIND_FOOT_TOGGLE,
        CMD_AC_WIND_DEFROST_TOGGLE
    )

    /**
     * 清理由旧版本残留的绑定：后排空调、电动遮阳帘，
     * 以及已取消的主副驾独立温度（19 副驾 +5°、20 副驾 -5°）。
     */
    private val UNSUPPORTED_COMMAND_IDS = setOf(3, 4, 19, 20, 50, 88, 89, 90, 91)
    
    // In-memory mapping from (DeviceName_KeyCode) -> CommandId
    private val keyMappings = ConcurrentHashMap<String, Int>()
    
    // Listening state for configuration UI
    @Volatile
    var isListeningMode = false
        set(value) {
            if (field != value) {
                FileLogger.i(TAG, "Listening mode changed old=$field new=$value")
            }
            field = value
            if (value) {
                hasCapturedListeningKey = false
                lastCapturedDeviceName = null
                lastCapturedKeyCode = -1
                resetGestureState()
            }
        }
    var lastCapturedDeviceName: String? = null
    var lastCapturedKeyCode: Int = -1
    @Volatile
    private var hasCapturedListeningKey = false
    
    // Callback for UI updates
    var onKeyCapturedListener: ((String, Int) -> Unit)? = null

    private val DOUBLE_CLICK_TIMEOUT = KeyGesturePolicy.DEFAULT_DOUBLE_CLICK_TIMEOUT_MS
    private val LONG_PRESS_TIMEOUT = KeyGesturePolicy.DEFAULT_LONG_PRESS_TIMEOUT_MS
    private val gesturePolicy = KeyGesturePolicy(LONG_PRESS_TIMEOUT, DOUBLE_CLICK_TIMEOUT)
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val acCommandExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "KeyAcCommand").apply { isDaemon = true }
    }

    private val clickTimeoutRunnable = Runnable {
        handleClickTimeout()
    }

    private val longPressRunnable = Runnable {
        handleLongPressTimeout()
    }

    private var appContext: Context? = null

    /**
     * 一次性迁移旧版本键位配置，避免升级后已有按键绑定丢失。
     */
    private fun resolvePrefs(context: Context): SharedPreferences {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val legacyPrefs = appContext.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        val legacyEntries = legacyPrefs.all
        if (prefs.all.isEmpty() && legacyEntries.isNotEmpty()) {
            val editor = prefs.edit()
            legacyEntries.forEach { (key, value) ->
                when (value) {
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is String -> editor.putString(key, value)
                    is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }
            editor.apply()
            legacyPrefs.edit().clear().apply()
            FileLogger.i(TAG, "Migrated ${legacyEntries.size} legacy key binding entries")
        }
        return prefs
    }

    /** 迁移/种子标记 key，存放在映射 prefs 但不是映射条目，加载时跳过不告警。 */
    private val markerKeys = setOf("migrated_long_press_to_double_v1")

    fun init(context: Context) {
        appContext = context.applicationContext
        val prefs = resolvePrefs(context)
        keyMappings.clear()
        val removedKeys = mutableListOf<String>()
        prefs.all.forEach { (key, value) ->
            if (value is Int) {
                if (value in UNSUPPORTED_COMMAND_IDS) {
                    removedKeys += key
                } else {
                    keyMappings[key] = value
                }
            } else if (!key.endsWith("_pkg") && key !in markerKeys) {
                FileLogger.w(
                    TAG,
                    "Ignored incompatible mapping preference key=$key" +
                        " type=${value?.javaClass?.name ?: "null"}"
                )
            }
        }
        // 首次安装/未配置该按键时，默认把方向盘 289 键的单击绑定为空调快调。
        val defaultKey = "simulate-keys_${DEFAULT_QUICK_AC_KEYCODE}_0"
        val seededMarker = "default_quick_ac_289_pkg"
        if (!prefs.contains(seededMarker)) {
            val editor = prefs.edit().putString(seededMarker, "1")
            if (keyMappings.keys.none { it.endsWith("_${DEFAULT_QUICK_AC_KEYCODE}_0") }) {
                keyMappings[defaultKey] = CMD_QUICK_AC_CONTROL
                editor.putInt(defaultKey, CMD_QUICK_AC_CONTROL)
                FileLogger.i(TAG, "Seeded default mapping $defaultKey -> $CMD_QUICK_AC_CONTROL")
            }
            editor.apply()
        }
        // 实车按键通道只上报瞬时 DOWN+UP，长按不可识别，界面也已移除长按配置。
        // 一次性把历史默认长按（_2）前挡除霜切换挪到双击（_1），并清理其余长按映射。
        val longMigratedMarker = "migrated_long_press_to_double_v1"
        if (!prefs.contains(longMigratedMarker)) {
            val editor = prefs.edit().putString(longMigratedMarker, "1")
            val legacyLongKey = "simulate-keys_${DEFAULT_QUICK_AC_KEYCODE}_2"
            val doubleKey = "simulate-keys_${DEFAULT_QUICK_AC_KEYCODE}_1"
            if (keyMappings[legacyLongKey] == CMD_TOGGLE_FRONT_DEFROST &&
                !keyMappings.containsKey(doubleKey)
            ) {
                keyMappings[doubleKey] = CMD_TOGGLE_FRONT_DEFROST
                editor.putInt(doubleKey, CMD_TOGGLE_FRONT_DEFROST)
                FileLogger.i(
                    TAG,
                    "Migrated default long-press defrost to double click: $legacyLongKey -> $doubleKey"
                )
            }
            val legacyLongKeys = keyMappings.keys.filter { it.endsWith("_2") }
            legacyLongKeys.forEach { key ->
                keyMappings.remove(key)
                editor.remove(key)
                editor.remove("${key}_pkg")
            }
            editor.remove("default_quick_ac_289_long_pkg")
            editor.apply()
            if (legacyLongKeys.isNotEmpty()) {
                FileLogger.i(TAG, "Pruned ${legacyLongKeys.size} legacy long-press mappings")
            }
        }
        // 默认把方向盘 289 键双击绑定为前挡除霜切换（原长按动作已挪到双击），
        // 让首页与配置列表显式展示该动作；用户已自定义双击时不覆盖。
        val doubleKey = "simulate-keys_${DEFAULT_QUICK_AC_KEYCODE}_1"
        val doubleSeededMarker = "default_quick_ac_289_double_pkg"
        if (!prefs.contains(doubleSeededMarker)) {
            val editor = prefs.edit().putString(doubleSeededMarker, "1")
            if (keyMappings[defaultKey] == CMD_QUICK_AC_CONTROL &&
                !keyMappings.containsKey(doubleKey)
            ) {
                keyMappings[doubleKey] = CMD_TOGGLE_FRONT_DEFROST
                editor.putInt(doubleKey, CMD_TOGGLE_FRONT_DEFROST)
                FileLogger.i(
                    TAG,
                    "Seeded default double-click mapping $doubleKey -> $CMD_TOGGLE_FRONT_DEFROST"
                )
            }
            editor.apply()
        }
        if (removedKeys.isNotEmpty()) {
            val editor = prefs.edit()
            removedKeys.forEach { key ->
                editor.remove(key)
                editor.remove("${key}_pkg")
            }
            editor.apply()
            FileLogger.i(TAG, "Pruned ${removedKeys.size} unsupported key mappings")
        }
        FileLogger.i(
            TAG,
            "Loaded ${keyMappings.size} key mappings" +
                " prefsEntries=${prefs.all.size} context=${context.javaClass.simpleName}"
        )
    }

    fun saveMapping(context: Context, deviceName: String, keyCode: Int, clickType: Int, cmdId: Int) {
        val mappingKey = "${deviceName}_${keyCode}_${clickType}"
        persistMapping(context, mappingKey, cmdId, packageName = null)
    }

    fun saveAppMapping(context: Context, deviceName: String, keyCode: Int, clickType: Int, packageName: String) {
        val mappingKey = "${deviceName}_${keyCode}_${clickType}"
        persistMapping(context, mappingKey, 100, packageName)
    }

    private fun persistMapping(
        context: Context,
        mappingKey: String,
        cmdId: Int,
        packageName: String?
    ) {
        FileLogger.i(
            TAG,
            "Save mapping started key=$mappingKey cmdId=$cmdId" +
                " existing=${keyMappings.containsKey(mappingKey)}" +
                " appMapping=${packageName != null}"
        )
        keyMappings[mappingKey] = cmdId

        resolvePrefs(context)
            .edit()
            .putInt(mappingKey, cmdId)
            .apply {
                if (packageName == null) {
                    remove("${mappingKey}_pkg")
                } else {
                    putString("${mappingKey}_pkg", packageName)
                }
            }
            .apply()
        FileLogger.i(
            TAG,
            "Save mapping completed key=$mappingKey cmdId=$cmdId" +
                " inMemoryCount=${keyMappings.size}"
        )
    }
    
    fun getMappedPackage(context: Context, mappingKey: String): String {
        val prefs = resolvePrefs(context)
        return prefs.getString("${mappingKey}_pkg", "") ?: ""
    }
    
    fun removeMapping(context: Context, mappingKey: String) {
        keyMappings.remove(mappingKey)
        resolvePrefs(context).edit()
            .remove(mappingKey)
            .remove("${mappingKey}_pkg")
            .apply()
        FileLogger.i(TAG, "Removed mapping: $mappingKey")
    }

    fun getMappings(): Map<String, Int> {
        return keyMappings.toMap()
    }

    fun getMappingCount(): Int = keyMappings.size

    fun hasMapping(deviceName: String, keyCode: Int): Boolean {
        val mappingPrefix = "${deviceName}_${keyCode}_"
        return keyMappings.keys.any { it.startsWith(mappingPrefix) }
    }

    private fun handleClickTimeout() {
        val action = gesturePolicy.onClickTimeout() ?: return
        val fullKey = if (action.isSingle) {
            "${action.key}_0"
        } else {
            "${action.key}_1"
        }
        FileLogger.i(
            TAG,
            "Click resolved key=${action.key} count=${action.clickCount} -> $fullKey"
        )
        executeMapping(fullKey)
    }

    private fun handleLongPressTimeout() {
        val key = gesturePolicy.onLongPressTimeout() ?: return
        handleLongPress(key, "timer")
    }

    private fun handleLongPress(key: String, source: String) {
        FileLogger.i(TAG, "Long press detected key=$key source=$source")
        executeMapping("${key}_2") // Long press
    }

    private fun resetGestureState() {
        handler.removeCallbacks(longPressRunnable)
        handler.removeCallbacks(clickTimeoutRunnable)
        gesturePolicy.reset()
    }

    private fun executeMapping(fullKey: String) {
        val explicit = keyMappings[fullKey]
        val cmdId = QuickAcControlPolicy.resolveMappingCommand(
            mappings = keyMappings,
            fullKey = fullKey,
            quickCommandId = CMD_QUICK_AC_CONTROL,
            defrostToggleCommandId = CMD_TOGGLE_FRONT_DEFROST
        )
        if (cmdId != null) {
            if (explicit == null && fullKey.endsWith("_2")) {
                FileLogger.i(
                    TAG,
                    "Long press fallback key=$fullKey single=${keyMappings["${fullKey.removeSuffix("_2")}_0"]}" +
                        " -> CMD $cmdId"
                )
            }
            FileLogger.i(TAG, "Executing mapped CMD: $cmdId for Key: $fullKey")
            executeCommand(fullKey, cmdId)
        } else {
            FileLogger.i(TAG, "No mapping or fallback for Key: $fullKey")
        }
    }

    /**
     * Intercepts key event. Returns true if the key was intercepted and should be suppressed.
     */
    fun onKeyEvent(event: KeyEvent): Boolean {
        val deviceName = event.device?.name ?: "Unknown"
        val keyCode = event.keyCode
        val baseKey = "${deviceName}_${keyCode}"

        // Always intercept BOTH DOWN and UP events if mapped or in listening mode,
        // so the system doesn't perform the original action.
        val isMapped = hasMapping(deviceName, keyCode)
        val shouldIntercept = isListeningMode || isMapped
        
        if (!shouldIntercept) {
            return false // Let the system handle it
        }

        if (isListeningMode) {
            if (event.action == KeyEvent.ACTION_DOWN && !hasCapturedListeningKey) {
                hasCapturedListeningKey = true
                lastCapturedDeviceName = deviceName
                lastCapturedKeyCode = keyCode
                FileLogger.i(TAG, "Captured key: device=$deviceName, keyCode=$keyCode")
                try {
                    onKeyCapturedListener?.invoke(deviceName, keyCode)
                    FileLogger.i(TAG, "Captured key callback completed keyCode=$keyCode")
                } catch (error: Exception) {
                    FileLogger.e(TAG, "Captured key callback failed keyCode=$keyCode", error)
                }
            }
            return true // Always intercept to suppress native actions while listening
        }

        val now = SystemClock.uptimeMillis()
        if (event.action == KeyEvent.ACTION_DOWN) {
            // 系统/车机若以 FLAG_LONG_PRESS 上报长按，直接触发长按动作并清理手势状态，
            // 避免被当作普通短按在抬手后再次触发单击。
            if (event.repeatCount == 0 &&
                ((event.flags and KeyEvent.FLAG_LONG_PRESS) != 0 || event.isLongPress)
            ) {
                // 定时器已先触发过长按时不再重复执行，避免一次长按触发两次动作。
                if (!gesturePolicy.isPressing || !gesturePolicy.isLongPressFired) {
                    handler.removeCallbacks(longPressRunnable)
                    handler.removeCallbacks(clickTimeoutRunnable)
                    gesturePolicy.reset()
                    FileLogger.i(TAG, "Key DOWN key=$baseKey flagged as long press")
                    handleLongPress(baseKey, "event-flag")
                }
                return true
            }
            val result = gesturePolicy.onKeyDown(baseKey, event.repeatCount, now)
            if (result == KeyGesturePolicy.DownResult.START_LONG_PRESS_TIMER) {
                handler.removeCallbacks(clickTimeoutRunnable)
                handler.removeCallbacks(longPressRunnable)
                handler.postDelayed(longPressRunnable, LONG_PRESS_TIMEOUT)
                FileLogger.i(
                    TAG,
                    "Key DOWN key=$baseKey repeat=${event.repeatCount}" +
                        " eventTime=${event.eventTime} downTime=${event.downTime}" +
                        " clickCount=${gesturePolicy.currentClickCount}"
                )
            } else {
                FileLogger.i(
                    TAG,
                    "Key DOWN ignored key=$baseKey repeat=${event.repeatCount}" +
                        " pressing=${gesturePolicy.isPressing}" +
                        " longPressFired=${gesturePolicy.isLongPressFired}"
                )
            }
        } else if (event.action == KeyEvent.ACTION_UP) {
            val result = gesturePolicy.onKeyUp(baseKey, event.eventTime, event.downTime, now)
            val duration = if (event.downTime > 0L && event.eventTime >= event.downTime) {
                event.eventTime - event.downTime
            } else {
                -1L
            }
            when (result) {
                KeyGesturePolicy.UpResult.LONG_PRESS -> {
                    handler.removeCallbacks(longPressRunnable)
                    handler.removeCallbacks(clickTimeoutRunnable)
                    FileLogger.i(TAG, "Key UP key=$baseKey duration=${duration}ms -> long press")
                    handleLongPress(baseKey, "up-duration")
                }
                KeyGesturePolicy.UpResult.SCHEDULE_CLICK -> {
                    handler.removeCallbacks(longPressRunnable)
                    handler.removeCallbacks(clickTimeoutRunnable)
                    handler.postDelayed(clickTimeoutRunnable, DOUBLE_CLICK_TIMEOUT)
                    FileLogger.i(
                        TAG,
                        "Key UP key=$baseKey duration=${duration}ms -> short press" +
                            " clickCount=${gesturePolicy.currentClickCount}"
                    )
                }
                KeyGesturePolicy.UpResult.IGNORED -> {
                    FileLogger.i(
                        TAG,
                        "Key UP key=$baseKey duration=${duration}ms -> consumed (longPress already handled)"
                    )
                }
            }
        } else {
            FileLogger.i(
                TAG,
                "Key event ignored key=$baseKey action=${event.action} repeat=${event.repeatCount}"
            )
        }
        
        return true // Suppress original function
    }

    /** 把需要桥接读写的空调命令提交到后台串行线程执行。 */
    private fun scheduleAcCommand(cmdId: Int) {
        val ctx = appContext
        val existingDevice = BYDCoreService.acDevice
        acCommandExecutor.execute {
            try {
                if (cmdId == CMD_TOGGLE_FRONT_DEFROST) {
                    val device = existingDevice ?: ctx?.let { BYDAutoAcDevice(it) }
                    toggleFrontDefrost(device, ctx)
                } else {
                    executeAcButtonCommand(cmdId, ctx, existingDevice)
                }
            } catch (error: Exception) {
                FileLogger.e(TAG, "AC command $cmdId failed unexpectedly", error)
            }
        }
    }

    /**
     * 执行手册上的空调按键命令（除分控）。
     * 读取失败时回退本地缓存；写入成功后才更新缓存。
     */
    internal fun executeAcButtonCommand(
        cmdId: Int,
        ctx: Context?,
        existingDevice: BYDAutoAcDevice? = null
    ) {
        val ac = existingDevice ?: BYDCoreService.acDevice ?: ctx?.let { BYDAutoAcDevice(it) }
        if (ac == null) {
            FileLogger.w(TAG, "AC command $cmdId skipped: AC device unavailable")
            return
        }
        val state = VehicleStateManager.getInstance()
        when (cmdId) {
            CMD_AC_MAX_COOLING_ON, CMD_AC_MAX_COOLING_OFF, CMD_AC_MAX_COOLING_TOGGLE -> {
                val current = QuickAcControlPolicy.effectiveSwitchState(
                    ac.getAcMaxCoolingState(), state.acMaxCooling
                )
                val next = when (cmdId) {
                    CMD_AC_MAX_COOLING_ON -> 1
                    CMD_AC_MAX_COOLING_OFF -> 0
                    else -> 1 - current
                }
                val ret = ac.setAcMaxCoolingState(next)
                if (ret >= 0) state.acMaxCooling = next
                logAcCommand("maxCooling", current, next, ret)
            }

            CMD_AC_DRIVER_TEMP_UP, CMD_AC_DRIVER_TEMP_DOWN -> {
                val delta = if (cmdId == CMD_AC_DRIVER_TEMP_UP) 1 else -1
                adjustSyncTemperature(ac, delta, "driverTemp")
            }

            CMD_AC_PASSENGER_TEMP_UP, CMD_AC_PASSENGER_TEMP_DOWN -> {
                val delta = if (cmdId == CMD_AC_PASSENGER_TEMP_UP) 1 else -1
                adjustSyncTemperature(ac, delta, "passengerTemp")
            }

            CMD_AC_POWER_TOGGLE -> {
                val current = QuickAcControlPolicy.effectiveSwitchState(
                    ac.getAcStartState(), state.acStartState
                )
                val next = 1 - current
                val ret = if (next == BYDAutoAcDevice.AC_POWER_ON) ac.start() else ac.stop()
                if (ret >= 0) state.acStartState = next
                logAcCommand("power", current, next, ret)
            }

            CMD_AC_AUTO_TOGGLE -> {
                val raw = ac.getAcControlMode()
                val current = QuickAcControlPolicy.effectiveSwitchState(
                    raw,
                    state.acControlMode,
                    BYDAutoAcDevice.AC_CTRLMODE_MANUAL
                )
                val next = QuickAcControlPolicy.nextAutoMode(raw, state.acControlMode)
                val ret = ac.setAcControlMode(next)
                if (ret >= 0) state.acControlMode = next
                logAcCommand("controlMode(auto=0,manual=1)", current, next, ret)
            }

            CMD_AC_COMPRESSOR_TOGGLE -> {
                val current = QuickAcControlPolicy.effectiveSwitchState(
                    ac.getAcCompressorMode(), state.acCompressorMode
                )
                val next = 1 - current
                val ret = ac.setAcCompressorMode(next)
                if (ret >= 0) state.acCompressorMode = next
                logAcCommand("compressor", current, next, ret)
            }

            CMD_AC_CYCLE_TOGGLE -> {
                val current = QuickAcControlPolicy.effectiveSwitchState(
                    ac.getAcCycleMode(), state.acCycleMode
                )
                val next = if (current == BYDAutoAcDevice.AC_CYCLEMODE_INLOOP) {
                    BYDAutoAcDevice.AC_CYCLEMODE_OUTLOOP
                } else {
                    BYDAutoAcDevice.AC_CYCLEMODE_INLOOP
                }
                val ret = ac.setAcCycleMode(next)
                if (ret >= 0) state.acCycleMode = next
                logAcCommand("cycleMode(0=outer,1=inner)", current, next, ret)
            }

            CMD_AC_VENTILATION_TOGGLE -> {
                val current = QuickAcControlPolicy.effectiveSwitchState(
                    ac.getAcVentilationState(), state.acVentilationState
                )
                val next = 1 - current
                val ret = ac.setAcVentilationState(next)
                if (ret >= 0) state.acVentilationState = next
                logAcCommand("ventilation", current, next, ret)
            }

            CMD_AC_WIND_MODE_CYCLE -> {
                val raw = ac.getAcWindMode()
                val current = if (raw in 1..7) raw else state.acWindMode
                val next = QuickAcControlPolicy.nextWindMode(raw, state.acWindMode)
                val ret = ac.setAcWindMode(next)
                if (ret >= 0) state.acWindMode = next
                logAcCommand("windMode", current, next, ret)
            }

            CMD_AC_WIND_MODE_FOOT_DEFROST,
            CMD_AC_WIND_MODE_ALL_DEFROST,
            CMD_AC_WIND_MODE_FACE_DEFROST -> {
                val next = when (cmdId) {
                    CMD_AC_WIND_MODE_FOOT_DEFROST -> BYDAutoAcDevice.AC_WINDMODE_FOOTDEFROST
                    CMD_AC_WIND_MODE_ALL_DEFROST -> BYDAutoAcDevice.AC_WINDMODE_FACEFOOTDEFROST
                    else -> BYDAutoAcDevice.AC_WINDMODE_FACEDEFROST
                }
                val current = ac.getAcWindMode()
                val ret = ac.setAcWindMode(next)
                if (ret >= 0) state.acWindMode = next
                logAcCommand("windModeDirect", current, next, ret)
            }

            CMD_AC_WIND_FACE_TOGGLE,
            CMD_AC_WIND_FOOT_TOGGLE,
            CMD_AC_WIND_DEFROST_TOGGLE -> {
                val raw = ac.getAcWindMode()
                val current = if (raw in 1..7) raw else state.acWindMode
                val part = when (cmdId) {
                    CMD_AC_WIND_FACE_TOGGLE -> WindDirectionPart.FACE
                    CMD_AC_WIND_FOOT_TOGGLE -> WindDirectionPart.FOOT
                    else -> WindDirectionPart.DEFROST
                }
                val next = AcPanelLogic.toggleFrontWindDirection(current, part)
                val ret = ac.setAcWindMode(next)
                if (ret >= 0) state.acWindMode = next
                logAcCommand("windSwitch(${part.name.lowercase()})", current, next, ret)
            }

            CMD_AC_REAR_DEFROST_TOGGLE -> {
                val raw = ac.getAcDefrostState(BYDAutoAcDevice.AC_DEFROST_REAR)
                val current = QuickAcControlPolicy.effectiveSwitchState(raw, state.acDefrostRear)
                val next = 1 - current
                val ret = ac.setAcDefrostState(BYDAutoAcDevice.AC_DEFROST_REAR, next)
                if (ret >= 0) state.acDefrostRear = next
                val rearConfig = ac.getDefrostRearConfig()
                FileLogger.i(
                    TAG,
                    "AC rearDefrost(with exterior mirror heating) current=$current next=$next ret=$ret" +
                        " rearConfig=$rearConfig mirrorHeating=" +
                        (rearConfig == BYDAutoAcDevice.DEFROST_REAR_MIRROR_HEATING_HAS_FUNC)
                )
            }

            else -> FileLogger.w(TAG, "Unhandled AC button command: $cmdId")
        }
    }

    private fun logAcCommand(label: String, current: Int, next: Int, ret: Int) {
        FileLogger.i(TAG, "AC $label current=$current next=$next ret=$ret")
    }

    internal fun toggleFrontDefrost(device: BYDAutoAcDevice?, ctx: Context?) {
        if (device == null) {
            FileLogger.w(TAG, "Toggle front defrost skipped: AC device unavailable")
            showDefrostFeedback(ctx, "前挡除霜切换失败：空调接口不可用")
            return
        }
        val cached = VehicleStateManager.getInstance().acDefrostFront
        val readRaw = try {
            device.getAcDefrostState(BYDAutoAcDevice.AC_DEFROST_FRONT)
        } catch (error: Exception) {
            FileLogger.w(TAG, "Read front defrost state failed: ${error.message}")
            -1
        }
        val decision = QuickAcControlPolicy.decideDefrostToggle(readRaw, cached)
        FileLogger.i(
            TAG,
            "Toggle front defrost read=$readRaw cached=$cached current=${decision.current}" +
                " source=${decision.source} next=${decision.next}"
        )
        var result = try {
            device.setAcDefrostState(BYDAutoAcDevice.AC_DEFROST_FRONT, decision.next)
        } catch (error: Exception) {
            FileLogger.w(TAG, "Write front defrost state failed: ${error.message}")
            -1
        }
        if (result < 0 && ctx != null) {
            FileLogger.w(TAG, "Write front defrost ret=$result, reconnecting AC device and retrying once")
            runCatching { device.reconnect(ctx) }
                .onFailure { FileLogger.w(TAG, "Reconnect AC device failed: ${it.message}") }
            result = try {
                device.setAcDefrostState(BYDAutoAcDevice.AC_DEFROST_FRONT, decision.next)
            } catch (error: Exception) {
                FileLogger.w(TAG, "Retry write front defrost state failed: ${error.message}")
                -1
            }
        }
        FileLogger.i(
            TAG,
            "Toggle front defrost result area=${BYDAutoAcDevice.AC_DEFROST_FRONT}" +
                " next=${decision.next} ret=$result"
        )
        if (result >= 0) {
            VehicleStateManager.getInstance().acDefrostFront = decision.next
            showDefrostFeedback(
                ctx,
                if (decision.next == 1) "前挡除霜已开启" else "前挡除霜已关闭"
            )
        } else {
            FileLogger.w(TAG, "Toggle front defrost failed ret=$result, keeping cached state=$cached")
            showDefrostFeedback(ctx, "前挡除霜切换失败（错误码 $result）")
        }
    }

    private fun showDefrostFeedback(ctx: Context?, message: String) {
        val toastContext = (ctx ?: appContext)?.applicationContext ?: run {
            FileLogger.w(TAG, "Defrost feedback skipped (no context): $message")
            return
        }
        FileLogger.i(TAG, "Defrost feedback: $message")
        handler.post {
            runCatching {
                Toast.makeText(toastContext, message, Toast.LENGTH_SHORT).show()
            }.onSuccess {
                FileLogger.i(TAG, "Defrost feedback toast shown: $message")
            }.onFailure { error ->
                FileLogger.w(TAG, "Show defrost toast failed: ${error.message}")
            }
        }
    }

    /**
     * 主副驾同步调温：以主驾当前温度为基准（读取失败回退缓存），
     * 钳制到 17~33℃ 后经 setSyncTemperature 同步写入主副驾两个温区。
     * 手册上的主驾温度调节与副驾温度调节按键都走此逻辑，保证主副驾始终同步。
     */
    private fun adjustSyncTemperature(ac: BYDAutoAcDevice, delta: Int, label: String): Int {
        val state = VehicleStateManager.getInstance()
        val raw = ac.getTemprature(BYDAutoAcDevice.AREA_DRIVER)
        val current = QuickAcControlPolicy.effectiveTemperature(raw, state.acDriverTemp)
        val target = QuickAcControlPolicy.nextTemperature(raw, state.acDriverTemp, delta)
        val ret = ac.setSyncTemperature(target)
        if (ret >= 0) {
            state.acDriverTemp = target
            state.acPassengerTemp = target
            state.acTempControlMode = BYDAutoAcDevice.AC_TEMPCTRL_SEPARATE_OFF
        }
        logAcCommand(label, current, target, ret)
        return ret
    }

    private fun executeCommand(fullKey: String, cmdId: Int) {
        if (cmdId == CMD_OPEN_AC_CLIMATE) {
            appContext?.let { FloatAcWindowManager.showClimate(it) }
            return
        }
        if (cmdId == CMD_OPEN_AC_SETTINGS) {
            appContext?.let { FloatAcWindowManager.showSettings(it) }
            return
        }
        // 空调按键命令涉及桥接读写，放到后台串行线程执行，避免长按/单击回调阻塞主线程。
        if (cmdId in ASYNC_AC_COMMAND_IDS) {
            scheduleAcCommand(cmdId)
            return
        }
        // 核心服务未就绪时不能让按键命令整体空转，与调试页一致按需兜底创建设备。
        val ctx = appContext
        val ac = BYDCoreService.acDevice ?: ctx?.let { BYDAutoAcDevice(it) }

        try {
            if (BodyworkActionManager.execute(cmdId, BYDCoreService.bodyworkDevice)) {
                return
            }

            when (cmdId) {
                1 -> ac?.start()
                2 -> ac?.stop()
                5 -> ac?.setAcCycleMode(BYDAutoAcDevice.AC_CYCLEMODE_INLOOP)
                6 -> ac?.setAcCycleMode(BYDAutoAcDevice.AC_CYCLEMODE_OUTLOOP)
                7 -> ac?.setAcDefrostState(BYDAutoAcDevice.AC_DEFROST_FRONT, 1)
                8 -> ac?.setAcDefrostState(BYDAutoAcDevice.AC_DEFROST_FRONT, 0)
                9 -> ac?.setAcDefrostState(BYDAutoAcDevice.AC_DEFROST_REAR, 1)
                10 -> ac?.setAcDefrostState(BYDAutoAcDevice.AC_DEFROST_REAR, 0)
                11 -> ac?.let {
                    val state = VehicleStateManager.getInstance()
                    val raw = it.getAcWindLevel()
                    val next = QuickAcControlPolicy.stepWindLevel(raw, state.acWindLevel, +1)
                    val ret = it.setAcWindLevel(next)
                    if (ret >= 0) state.acWindLevel = next
                    FileLogger.i(TAG, "AC windLevel+1 raw=$raw next=$next ret=$ret")
                }
                12 -> ac?.let {
                    val state = VehicleStateManager.getInstance()
                    val raw = it.getAcWindLevel()
                    val next = QuickAcControlPolicy.stepWindLevel(raw, state.acWindLevel, -1)
                    val ret = it.setAcWindLevel(next)
                    if (ret >= 0) state.acWindLevel = next
                    FileLogger.i(TAG, "AC windLevel-1 raw=$raw next=$next ret=$ret")
                }
                13 -> ac?.setAcWindMode(BYDAutoAcDevice.AC_WINDMODE_FACE)
                14 -> ac?.setAcWindMode(BYDAutoAcDevice.AC_WINDMODE_FOOT)
                15 -> ac?.setAcWindMode(BYDAutoAcDevice.AC_WINDMODE_FACEFOOT)
                16 -> ac?.setAcWindMode(BYDAutoAcDevice.AC_WINDMODE_DEFROST)
                17 -> ac?.let { adjustSyncTemperature(it, +5, "syncTemp") }
                18 -> ac?.let { adjustSyncTemperature(it, -5, "syncTemp") }
                21 -> ac?.setAcControlMode(BYDAutoAcDevice.AC_CTRLMODE_AUTO)
                22 -> ac?.setAcControlMode(BYDAutoAcDevice.AC_CTRLMODE_MANUAL)
                23 -> ac?.setAcCompressorMode(BYDAutoAcDevice.AC_COMPRESSOR_ON)
                24 -> ac?.setAcCompressorMode(BYDAutoAcDevice.AC_COMPRESSOR_OFF)
                25 -> ac?.setAcVentilationState(1)
                26 -> ac?.setAcVentilationState(0)
                30, 31 -> {
                    FileLogger.w(TAG, "Door lock command $cmdId ignored: BYD SDK has no lock control API")
                    appContext?.let {
                        handler.post {
                            Toast.makeText(it.applicationContext, "车机未开放门锁控制接口，无法落锁/解锁", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                40 -> appContext?.let { RotationManager.forceLandscape(it) }
                41 -> appContext?.let { RotationManager.removeForceLandscape(it) }
                60 -> {
                    val intent = android.content.Intent("com.hubery.byd.auto.ACTION_PERFORM_SPLIT_SCREEN")
                    intent.setPackage("com.hubery.byd.auto")
                    appContext?.sendBroadcast(intent)
                }
                150 -> {
                    appContext?.let { com.hubery.byd.auto.manager.FloatAcWindowManager.toggle(it) }
                }
                CMD_MINIMAL_AC_PANEL -> {
                    appContext?.let { FloatMinimalAcWindowManager.toggle(it) }
                }
                CMD_QUICK_AC_CONTROL -> {
                    appContext?.let { FloatMinimalAcWindowManager.cycleQuickControl(it) }
                }
                CMD_VOICE_ASSISTANT -> {
                    appContext?.let { com.hubery.byd.auto.voice.FloatVoiceAssistantManager.toggle(it) }
                }
                CMD_NAVIGATE_HOME -> {
                    appContext?.let { MapNavigationManager.navigateHome(it) }
                }
                CMD_NAVIGATE_COMPANY -> {
                    appContext?.let { MapNavigationManager.navigateToCompany(it) }
                }
                100 -> {
                    val context = appContext ?: return
                    val pkg = getMappedPackage(context, fullKey)
                    if (pkg.isNotEmpty()) {
                        try {
                            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                            if (intent != null) {
                                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(intent)
                            } else {
                                FileLogger.w(TAG, "Cannot find launch intent for $pkg")
                            }
                        } catch (e: Exception) {
                            FileLogger.e(TAG, "Error launching app: $pkg", e)
                        }
                    }
                }
                else -> FileLogger.w(TAG, "Unknown mapped action ID: $cmdId")
            }
        } catch (e: Exception) {
            FileLogger.e(TAG, "Error executing mapped command", e)
        }
    }

}
