package com.hubery.byd.auto.manager

import com.hubery.byd.auto.sdk.BYDAutoAcDevice

/**
 * 极简空调浮窗「温度/风量快调」纯逻辑：
 *   - 第一次按键：打开并选中温度
 *   - 第二次按键：切到风量
 *   - 第三次按键：退出
 *   - 快调模式 5s 无操作自动退出；普通极简面板保持 3s
 */
internal object QuickAcControlPolicy {
    const val REGULAR_AUTO_HIDE_MS = 3_000L
    const val QUICK_AUTO_HIDE_MS = 5_000L

    enum class Focus {
        TEMP,
        FAN
    }

    sealed interface Step {
        data class Select(val focus: Focus) : Step
        object Hide : Step
    }

    fun nextStep(showing: Boolean, quickMode: Boolean, focus: Focus?): Step {
        if (!showing || !quickMode || focus == null) {
            return Step.Select(Focus.TEMP)
        }
        return when (focus) {
            Focus.TEMP -> Step.Select(Focus.FAN)
            Focus.FAN -> Step.Hide
        }
    }

    fun autoHideDelayMs(quickMode: Boolean): Long =
        if (quickMode) QUICK_AUTO_HIDE_MS else REGULAR_AUTO_HIDE_MS

    fun volumeAdjustsFan(quickMode: Boolean, focus: Focus?): Boolean =
        quickMode && focus == Focus.FAN

    fun longPressFallbackCommand(
        singleClickCommandId: Int?,
        quickCommandId: Int,
        defrostToggleCommandId: Int
    ): Int? = if (singleClickCommandId == quickCommandId) defrostToggleCommandId else null

    /**
     * 部分车机（如秦 PLUS 的 simulate-keys 输入设备）每次按下只上报一次瞬时 DOWN+UP，
     * 不携带按住时长、repeat 或 FLAG_LONG_PRESS，长按无法被识别；
     * 双击则由两次短按脉冲组成，可稳定识别。
     */
    fun doubleClickFallbackCommand(
        singleClickCommandId: Int?,
        quickCommandId: Int,
        defrostToggleCommandId: Int
    ): Int? = if (singleClickCommandId == quickCommandId) defrostToggleCommandId else null

    /**
     * 解析一次按键事件对应的指令：
     *  - 优先使用显式映射（包括用户自定义的 `_1` 双击 / `_2` 长按映射）；
     *  - 双击（`_1`）或长按（`_2`）缺失时，若同一按键单击绑定的是空调快调，
     *    则回退为前挡除霜切换（长按上报不可靠的车型仍可用双击）。
     */
    fun resolveMappingCommand(
        mappings: Map<String, Int>,
        fullKey: String,
        quickCommandId: Int,
        defrostToggleCommandId: Int
    ): Int? {
        mappings[fullKey]?.let { return it }
        val baseKey = when {
            fullKey.endsWith("_2") -> fullKey.removeSuffix("_2")
            fullKey.endsWith("_1") -> fullKey.removeSuffix("_1")
            else -> return null
        }
        val singleClickCommandId = mappings["${baseKey}_0"]
        return if (fullKey.endsWith("_2")) {
            longPressFallbackCommand(singleClickCommandId, quickCommandId, defrostToggleCommandId)
        } else {
            doubleClickFallbackCommand(singleClickCommandId, quickCommandId, defrostToggleCommandId)
        }
    }

    fun nextDefrostState(current: Int): Int = if (current == 1) 0 else 1

    enum class DefrostStateSource {
        DEVICE,
        CACHE,
        DEFAULT
    }

    data class DefrostToggleDecision(
        val current: Int,
        val next: Int,
        val source: DefrostStateSource
    )

    /**
     * 决定前挡除霜切换的目标状态：
     *  - 车机读取值合法（0/1）时以车机为准；
     *  - 读取失败（-1/异常）时回退本地缓存；
     *  - 缓存也无效时按关闭(0)处理，确保仍能打开除霜。
     */
    fun decideDefrostToggle(deviceState: Int, cachedState: Int): DefrostToggleDecision {
        val (current, source) = when {
            deviceState == 0 || deviceState == 1 -> deviceState to DefrostStateSource.DEVICE
            cachedState == 0 || cachedState == 1 -> cachedState to DefrostStateSource.CACHE
            else -> 0 to DefrostStateSource.DEFAULT
        }
        return DefrostToggleDecision(
            current = current,
            next = nextDefrostState(current),
            source = source
        )
    }

    /** 读取 0/1 开关量：车机值优先，异常时回退缓存，仍无效使用 fallback。 */
    fun effectiveSwitchState(deviceState: Int, cachedState: Int, fallback: Int = 0): Int {
        return when {
            deviceState == 0 || deviceState == 1 -> deviceState
            cachedState == 0 || cachedState == 1 -> cachedState
            else -> fallback
        }
    }

    /** 单键切换 0/1 开关量（关闭↔开启）。 */
    fun nextSwitchState(deviceState: Int, cachedState: Int, fallback: Int = 0): Int =
        1 - effectiveSwitchState(deviceState, cachedState, fallback)

    /** 自动/手动切换：AUTO(0) ↔ MANUAL(1)；状态未知时按 MANUAL 处理，首次按键进入 AUTO。 */
    fun nextAutoMode(deviceState: Int, cachedState: Int): Int {
        val current = effectiveSwitchState(
            deviceState = deviceState,
            cachedState = cachedState,
            fallback = BYDAutoAcDevice.AC_CTRLMODE_MANUAL
        )
        return if (current == BYDAutoAcDevice.AC_CTRLMODE_AUTO) {
            BYDAutoAcDevice.AC_CTRLMODE_MANUAL
        } else {
            BYDAutoAcDevice.AC_CTRLMODE_AUTO
        }
    }

    /** 有效温度：17~33℃，车机值优先，否则缓存，仍无效使用 fallback。 */
    fun effectiveTemperature(deviceTemp: Int, cachedTemp: Int, fallback: Int = 24): Int {
        return when {
            deviceTemp in BYDAutoAcDevice.TEMP_MIN_C..BYDAutoAcDevice.TEMP_MAX_C -> deviceTemp
            cachedTemp in BYDAutoAcDevice.TEMP_MIN_C..BYDAutoAcDevice.TEMP_MAX_C -> cachedTemp
            else -> fallback
        }
    }

    /** 温度按步进调节，钳制在 17~33℃。 */
    fun nextTemperature(deviceTemp: Int, cachedTemp: Int, delta: Int, fallback: Int = 24): Int =
        AcPanelLogic.clampTemp(effectiveTemperature(deviceTemp, cachedTemp, fallback) + delta)

    /** 有效风量档位 1~7；车机值优先，否则缓存，仍无效按 3 档。 */
    fun effectiveWindLevel(deviceLevel: Int, cachedLevel: Int, fallback: Int = 3): Int {
        return when {
            deviceLevel in 1..7 -> deviceLevel
            cachedLevel in 1..7 -> cachedLevel
            else -> fallback
        }
    }

    /** 风量按步进调节，钳制在 1~7 档。 */
    fun stepWindLevel(deviceLevel: Int, cachedLevel: Int, delta: Int): Int =
        AcPanelLogic.clampWindLevel(effectiveWindLevel(deviceLevel, cachedLevel) + delta)

    /** 吹风模式按键循环切换：1→2→…→7→1；无效值从吹面(1)开始。 */
    fun nextWindMode(deviceMode: Int, cachedMode: Int): Int {
        val current = when {
            deviceMode in 1..7 -> deviceMode
            cachedMode in 1..7 -> cachedMode
            else -> 0
        }
        return if (current in 1..6) current + 1 else 1
    }
}
