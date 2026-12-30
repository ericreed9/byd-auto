package com.hubery.byd.auto.ui

import android.content.Context
import com.hubery.byd.auto.manager.AcPanelLogic
import com.hubery.byd.auto.manager.WindDirectionPart
import com.hubery.byd.auto.sdk.BYDAutoAcDevice
import com.hubery.byd.auto.sdk.BYDAutoBodyworkDevice
import com.hubery.byd.auto.sdk.BYDAutoDoorLockDevice
import com.hubery.byd.auto.sdk.BYDAutoSettingDevice
import com.hubery.byd.auto.sdk.BYDAutoTyreDevice
import com.hubery.byd.auto.service.BYDCoreService

/** 控车命令归属的硬件设备。 */
enum class DebugDevice(val label: String) {
    AC("空调"),
    BODYWORK("车身"),
    DOOR_LOCK("门锁"),
    SETTING("设置"),
    TYRE("胎压")
}

/** 调试页展示分组。 */
enum class DebugGroup(val label: String) {
    AC("空调"),
    BODYWORK("车身 / 车窗 / 天窗"),
    DOOR_LOCK("门锁"),
    SETTING("车辆设置")
}

data class DebugOption(val value: Int, val label: String)

/** 命令参数：离散枚举或数值步进。 */
sealed class DebugParam {
    abstract val label: String

    data class Choice(
        override val label: String,
        val options: List<DebugOption>,
        val defaultIndex: Int = 0
    ) : DebugParam()

    data class Number(
        override val label: String,
        val minValue: Int,
        val maxValue: Int,
        val defaultValue: Int,
        val unit: String = ""
    ) : DebugParam()
}

/** 单条控车命令执行完后的 SDK 返回。 */
data class DebugExecResult(
    val returnCode: Int?,
    val note: String = ""
)

/** 命令执行后的状态回读校验结果。matched=null 表示命令无可靠回读，仅展示当前值。 */
data class DebugVerifyResult(
    val matched: Boolean?,
    val detail: String
)

data class DebugCommand(
    val id: String,
    val group: DebugGroup,
    val device: DebugDevice,
    val title: String,
    val signature: String,
    val params: List<DebugParam> = emptyList(),
    val note: String = "",
    val execute: (DebugDevices, IntArray) -> DebugExecResult,
    val verify: ((DebugDevices, IntArray) -> DebugVerifyResult)? = null,
    val verifyDelayMs: Long = 300L
)

/** 一组与 SDK 设备包装对应的实例；优先复用核心服务已初始化的实例。 */
class DebugDevices(context: Context) {
    private val appContext = context.applicationContext

    val ac: BYDAutoAcDevice = BYDCoreService.acDevice ?: BYDAutoAcDevice(appContext)
    val bodywork: BYDAutoBodyworkDevice =
        BYDCoreService.bodyworkDevice ?: BYDAutoBodyworkDevice(appContext)
    val doorLock: BYDAutoDoorLockDevice =
        BYDCoreService.doorLockDevice ?: BYDAutoDoorLockDevice(appContext)
    val setting: BYDAutoSettingDevice =
        BYDCoreService.settingDevice ?: BYDAutoSettingDevice(appContext)
    val tyre: BYDAutoTyreDevice = BYDAutoTyreDevice(appContext)

    fun isAvailable(device: DebugDevice): Boolean = when (device) {
        DebugDevice.AC -> ac.isAvailable
        DebugDevice.BODYWORK -> bodywork.isAvailable
        DebugDevice.DOOR_LOCK -> doorLock.isAvailable
        DebugDevice.SETTING -> setting.isAvailable
        DebugDevice.TYRE -> tyre.isAvailable
    }
}

data class DebugStatusSnapshot(
    val availability: List<Pair<DebugDevice, Boolean>>,
    val lines: List<String>
)

/**
 * 全部 BYD SDK 控车命令目录。
 *
 * 每条命令都对应一个 BYD SDK setter；verify 通过对应的 getter 在短暂等待后回读，
 * 用于判断“下发成功但车辆状态未变化”的情况。
 */
object VehicleDebugCatalog {
    private val commandsCache: List<DebugCommand> by lazy { buildCommands() }

    val commands: List<DebugCommand> get() = commandsCache

    fun defaultParams(params: List<DebugParam>): IntArray = IntArray(params.size) { index ->
        when (val param = params[index]) {
            is DebugParam.Number ->
                param.defaultValue.coerceIn(param.minValue, param.maxValue)
            is DebugParam.Choice ->
                param.options[param.defaultIndex.coerceIn(param.options.indices)].value
        }
    }

    fun describeParamValue(param: DebugParam, value: Int): String = when (param) {
        is DebugParam.Number -> "$value${param.unit}"
        is DebugParam.Choice ->
            param.options.firstOrNull { it.value == value }?.label ?: value.toString()
    }

    fun describeParams(spec: DebugCommand, values: IntArray): String {
        if (spec.params.isEmpty()) return ""
        return spec.params.mapIndexed { index, param ->
            val value = values.getOrElse(index) { 0 }
            "${param.label}=${describeParamValue(param, value)}"
        }.joinToString(" · ")
    }

    fun statusSnapshot(devices: DebugDevices): DebugStatusSnapshot {
        val availability = DebugDevice.values().map { device ->
            device to devices.isAvailable(device)
        }
        return DebugStatusSnapshot(availability, readStatusLines(devices))
    }

    private fun readStatusLines(d: DebugDevices): List<String> {
        val ac = d.ac
        val body = d.bodywork
        val door = d.doorLock
        val setting = d.setting
        val tyre = d.tyre

        val lines = mutableListOf<String>()

        lines += buildString {
            append("【空调】开关=").append(ac.getAcStartState())
            append(" 压机=").append(ac.getAcCompressorMode())
            append(" 循环=").append(ac.getAcCycleMode())
            append(" 出风=").append(ac.getAcWindMode())
            append(" 风量=").append(ac.getAcWindLevel())
            append(" 主驾=").append(ac.getTemprature(BYDAutoAcDevice.AREA_DRIVER)).append("°C")
            append(" 副驾=").append(ac.getTemprature(BYDAutoAcDevice.AREA_PASSENGER)).append("°C")
            append(" 车外=").append(ac.getTemprature(BYDAutoAcDevice.AREA_OUT)).append("°C")
            append(" 前除霜=").append(ac.getAcDefrostState(BYDAutoAcDevice.AC_DEFROST_FRONT))
            append(" 后除霜=").append(ac.getAcDefrostState(BYDAutoAcDevice.AC_DEFROST_REAR))
            append(" 通风=").append(ac.getAcVentilationState())
            append(" 最大制冷=").append(ac.getAcMaxCoolingState())
            append(" 控制模式=").append(ac.getAcControlMode())
            append(" 温区模式=").append(ac.getAcTemperatureControlMode())
            append(" 远程时长=").append(ac.getAcRemoteCtrlTime())
        }
        lines += buildString {
            append("【车身】主驾门=").append(body.getDoorState(BYDAutoBodyworkDevice.DRIVER_DOOR))
            append(" 副驾门=").append(body.getDoorState(BYDAutoBodyworkDevice.PASSENGER_DOOR))
            append(" 左后门=").append(body.getDoorState(BYDAutoBodyworkDevice.REAR_LEFT))
            append(" 右后门=").append(body.getDoorState(BYDAutoBodyworkDevice.REAR_RIGHT))
            append(" 后备箱=").append(body.getDoorState(BYDAutoBodyworkDevice.TRUNK))
            append(" 引擎盖=").append(body.getDoorState(BYDAutoBodyworkDevice.HOOD))
            append(" 报警=").append(body.getAlarmState())
            append(" 电源档=").append(body.getPowerLevel())
            append(" 系统状态=").append(body.getAutoSystemState())
            append(" 低电=").append(body.getFuelElecLowPower())
        }
        lines += buildString {
            append("【车身·配置/电池】VIN=").append(body.getAutoVIN().ifBlank { "--" })
            append(" 车型码=").append(body.getAutoModelName())
            append(" 类型=").append(body.getAutoType())
            append(" 能源=").append(body.getEnergyType())
            append(" 电池容量=").append(body.getBatteryCapacity())
            append(" 电池电量=").append(body.getBatteryPowerValue())
            append(" 电压等级=").append(body.getBatteryVoltageLevel())
            append(" 天窗配置=").append(body.getMoonRoofConfig())
            append(" 天窗初始=").append(body.getSunroofInitState())
            append(" 雨感关窗=").append(body.getRainCloseWindow())
            append(" 日间模式=").append(body.getPowerDayMode())
        }
        lines += buildString {
            append("【门锁】主驾=").append(door.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_MAIN))
            append(" 副驾=").append(door.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_PASSENGER))
            append(" 左后=").append(door.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_REAR_LEFT))
            append(" 右后=").append(door.getDoorLockStatus(BYDAutoDoorLockDevice.AREA_REAR_RIGHT))
        }
        lines += buildString {
            append("【车窗】主驾=").append(readWindowText(body, BYDAutoBodyworkDevice.WINDOW_DRIVER))
            append(" 副驾=").append(readWindowText(body, BYDAutoBodyworkDevice.WINDOW_PASSENGER))
            append(" 左后=").append(readWindowText(body, BYDAutoBodyworkDevice.WINDOW_REAR_LEFT))
            append(" 右后=").append(readWindowText(body, BYDAutoBodyworkDevice.WINDOW_REAR_RIGHT))
        }
        lines += buildString {
            append("【天窗】开合=").append(readSunroofText(body))
            append(" 配置=").append(body.getMoonRoofConfig())
        }
        lines += buildString {
            append("【设置·空调】蓝牙降风=").append(setting.getACBTWind())
            append(" 自动空气=").append(setting.getACAutoAir())
            append(" 自动风量=").append(setting.getACAutoWindLevel())
            append(" 驻车循环=").append(setting.getACPauseCycle())
            append(" 隧道循环=").append(setting.getACTunnelCycle())
        }
        lines += buildString {
            append("【设置·车辆】充电口=").append(setting.getChargingPort())
            append(" SOC目标=").append(setting.getSOCTarget())
            append(" 双温区在线=").append(setting.getDualTempAreaAcOnlineState())
        }
        lines += buildString {
            append("【胎压】左前=").append(tyre.getTyrePressureValue(BYDAutoTyreDevice.TYRE_LEFT_FRONT))
            append(" 右前=").append(tyre.getTyrePressureValue(BYDAutoTyreDevice.TYRE_RIGHT_FRONT))
            append(" 左后=").append(tyre.getTyrePressureValue(BYDAutoTyreDevice.TYRE_LEFT_REAR))
            append(" 右后=").append(tyre.getTyrePressureValue(BYDAutoTyreDevice.TYRE_RIGHT_REAR))
        }
        return lines
    }

    private fun buildCommands(): List<DebugCommand> =
        acCommands() + bodyworkCommands() + settingCommands()

    // ==================== 空调 ====================

    private fun acCommands(): List<DebugCommand> = listOf(
        DebugCommand(
            id = "ac_start",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "开启空调",
            signature = "BYDAutoAcDevice.start()",
            execute = { d, _ -> DebugExecResult(d.ac.start()) },
            verify = { d, _ ->
                verifyInt(BYDAutoAcDevice.AC_POWER_ON) { d.ac.getAcStartState() }
            }
        ),
        DebugCommand(
            id = "ac_stop",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "关闭空调",
            signature = "BYDAutoAcDevice.stop()",
            execute = { d, _ -> DebugExecResult(d.ac.stop()) },
            verify = { d, _ ->
                verifyInt(BYDAutoAcDevice.AC_POWER_OFF) { d.ac.getAcStartState() }
            }
        ),
        DebugCommand(
            id = "ac_control_mode",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "空调控制模式",
            signature = "BYDAutoAcDevice.setAcControlMode(mode)",
            params = listOf(choice("模式", "自动" to 0, "手动" to 1)),
            execute = { d, v -> DebugExecResult(d.ac.setAcControlMode(v[0])) },
            verify = { d, v -> verifyInt(v[0]) { d.ac.getAcControlMode() } }
        ),
        DebugCommand(
            id = "ac_cycle_mode",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "内外循环",
            signature = "BYDAutoAcDevice.setAcCycleMode(mode)",
            params = listOf(choice("循环", "外循环" to 0, "内循环" to 1)),
            execute = { d, v -> DebugExecResult(d.ac.setAcCycleMode(v[0])) },
            verify = { d, v -> verifyInt(v[0]) { d.ac.getAcCycleMode() } }
        ),
        DebugCommand(
            id = "ac_wind_mode",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "出风模式（整组设定）",
            signature = "BYDAutoAcDevice.setAcWindMode(mode)",
            note = "直接设定整组出风模式（无条件覆盖）：吹风模式面板的吹面/吹脚/除霜三个开关对应 1~7 共 7 种组合：1 仅吹面、2 吹面吹脚、3 仅吹脚、4 吹脚除霜、5 仅除霜、6 全面除霜、7 吹面除霜；单键翻转请用下方「出风开关（单键切换）」",
            params = listOf(DebugParam.Choice("模式", windModeOptions)),
            execute = { d, v -> DebugExecResult(d.ac.setAcWindMode(v[0])) },
            verify = { d, v -> verifyInt(v[0]) { d.ac.getAcWindMode() } }
        ),
        windToggleCommand(),
        DebugCommand(
            id = "ac_wind_level",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "风量档位",
            signature = "BYDAutoAcDevice.setAcWindLevel(level)",
            params = listOf(number("风量", 1, 7, 3, "档")),
            execute = { d, v -> DebugExecResult(d.ac.setAcWindLevel(v[0])) },
            verify = { d, v -> verifyInt(v[0]) { d.ac.getAcWindLevel() } }
        ),
        DebugCommand(
            id = "ac_temperature",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "温度设置（主副驾同步）",
            signature = "BYDAutoAcDevice.setSyncTemperature(value)",
            params = listOf(number("温度", BYDAutoAcDevice.TEMP_MIN_C, BYDAutoAcDevice.TEMP_MAX_C, 24, "°C")),
            note = "关闭双区独立并以 AREA_MAIN_DEPUTY 同时写入主副驾（tempSource=1, unit=1）",
            execute = { d, v -> DebugExecResult(d.ac.setSyncTemperature(v[0])) },
            verify = { d, v -> verifySyncTemperature(d, v[0]) }
        ),
        // 主副驾温控模式固定为同步，不再提供双区独立设置；恢复时取消注释即可。
        // DebugCommand(
        //     id = "ac_temp_control_mode",
        //     group = DebugGroup.AC,
        //     device = DebugDevice.AC,
        //     title = "主副驾温控模式",
        //     signature = "BYDAutoAcDevice.setAcTemperatureControlMode(mode)",
        //     params = listOf(choice("模式", "主副驾同步" to 0, "双区独立" to 1)),
        //     execute = { d, v -> DebugExecResult(d.ac.setAcTemperatureControlMode(v[0])) },
        //     verify = { d, v -> verifyInt(v[0]) { d.ac.getAcTemperatureControlMode() } }
        // ),
        DebugCommand(
            id = "ac_ventilation",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "空调通风",
            signature = "BYDAutoAcDevice.setAcVentilationState(state)",
            params = listOf(choice("状态", "关闭" to 0, "开启" to 1)),
            execute = { d, v -> DebugExecResult(d.ac.setAcVentilationState(v[0])) },
            verify = { d, v -> verifyInt(v[0]) { d.ac.getAcVentilationState() } }
        ),
        DebugCommand(
            id = "ac_defrost",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "前后挡除霜",
            signature = "BYDAutoAcDevice.setAcDefrostState(area, state)",
            params = listOf(
                choice(
                    "区域",
                    "前挡" to BYDAutoAcDevice.AC_DEFROST_FRONT,
                    "后挡" to BYDAutoAcDevice.AC_DEFROST_REAR
                ),
                choice("状态", "关闭" to 0, "开启" to 1)
            ),
            execute = { d, v -> DebugExecResult(d.ac.setAcDefrostState(v[0], v[1])) },
            verify = { d, v -> verifyInt(v[1]) { d.ac.getAcDefrostState(v[0]) } }
        ),
        DebugCommand(
            id = "ac_compressor",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "A/C 压缩机",
            signature = "BYDAutoAcDevice.setAcCompressorMode(mode)",
            params = listOf(choice("状态", "关闭" to 0, "开启" to 1)),
            execute = { d, v -> DebugExecResult(d.ac.setAcCompressorMode(v[0])) },
            verify = { d, v -> verifyInt(v[0]) { d.ac.getAcCompressorMode() } }
        ),
        DebugCommand(
            id = "ac_max_cooling",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "最大制冷",
            signature = "BYDAutoAcDevice.setAcMaxCoolingState(state)",
            params = listOf(choice("状态", "关闭" to 0, "开启" to 1)),
            execute = { d, v -> DebugExecResult(d.ac.setAcMaxCoolingState(v[0])) },
            verify = { d, v -> verifyInt(v[0]) { d.ac.getAcMaxCoolingState() } }
        ),
        DebugCommand(
            id = "ac_remote_time",
            group = DebugGroup.AC,
            device = DebugDevice.AC,
            title = "远程空调时长",
            signature = "BYDAutoAcDevice.setAcRemoteCtrlTime(timeOption)",
            params = listOf(
                choice(
                    "时长",
                    "10分钟" to 1,
                    "15分钟" to 2,
                    "20分钟" to 3,
                    "25分钟" to 4,
                    "30分钟" to 5
                )
            ),
            execute = { d, v -> DebugExecResult(d.ac.setAcRemoteCtrlTime(v[0])) },
            verify = { d, v -> verifyInt(v[0]) { d.ac.getAcRemoteCtrlTime() } }
        )
    )

    // ==================== 车身 / 车窗 / 天窗 ====================

    private fun bodyworkCommands(): List<DebugCommand> = listOf(
        DebugCommand(
            id = "body_window",
            group = DebugGroup.BODYWORK,
            device = DebugDevice.BODYWORK,
            title = "单窗控制",
            signature = "BYDAutoBodyworkDevice.setWindowState(area, state)",
            params = listOf(
                choice(
                    "车窗",
                    "主驾" to BYDAutoBodyworkDevice.WINDOW_DRIVER,
                    "副驾" to BYDAutoBodyworkDevice.WINDOW_PASSENGER,
                    "左后" to BYDAutoBodyworkDevice.WINDOW_REAR_LEFT,
                    "右后" to BYDAutoBodyworkDevice.WINDOW_REAR_RIGHT
                ),
                choice(
                    "动作",
                    "全开" to BYDAutoBodyworkDevice.WINDOW_OPEN_FULL,
                    "半开" to BYDAutoBodyworkDevice.WINDOW_OPEN_HALF,
                    "透气" to BYDAutoBodyworkDevice.WINDOW_VENTILATE,
                    "停止" to BYDAutoBodyworkDevice.WINDOW_STOP,
                    "关闭" to BYDAutoBodyworkDevice.WINDOW_CLOSE
                )
            ),
            note = "返回 0 表示指令已下发，-1 表示失败；下方展示车窗开度回读",
            execute = { d, v ->
                DebugExecResult(d.bodywork.setWindowState(v[0], v[1]))
            }
        ),
        DebugCommand(
            id = "body_all_windows",
            group = DebugGroup.BODYWORK,
            device = DebugDevice.BODYWORK,
            title = "全部车窗",
            signature = "BYDAutoBodyworkDevice.setAllWindowState(s, s, s, s)",
            params = listOf(
                choice(
                    "动作",
                    "全开" to BYDAutoBodyworkDevice.WINDOW_OPEN_FULL,
                    "半开" to BYDAutoBodyworkDevice.WINDOW_OPEN_HALF,
                    "透气" to BYDAutoBodyworkDevice.WINDOW_VENTILATE,
                    "停止" to BYDAutoBodyworkDevice.WINDOW_STOP,
                    "关闭" to BYDAutoBodyworkDevice.WINDOW_CLOSE
                )
            ),
            note = "四门使用同一动作",
            execute = { d, v ->
                DebugExecResult(
                    d.bodywork.setAllWindowState(v[0], v[0], v[0], v[0])
                )
            }
        ),
        DebugCommand(
            id = "body_moon_roof",
            group = DebugGroup.BODYWORK,
            device = DebugDevice.BODYWORK,
            title = "天窗控制",
            signature = "BYDAutoBodyworkDevice.controlMoonRoof(command)",
            params = listOf(
                choice(
                    "动作",
                    "打开" to BYDAutoBodyworkDevice.MOON_ROOF_OPEN,
                    "关闭" to BYDAutoBodyworkDevice.MOON_ROOF_CLOSE,
                    "半开" to BYDAutoBodyworkDevice.MOON_ROOF_OPEN_HALF,
                    "停止" to BYDAutoBodyworkDevice.MOON_ROOF_STOP,
                    "透气" to BYDAutoBodyworkDevice.MOON_ROOF_VENTILATE
                )
            ),
            note = "通过 voiceCtlMoonRoof 直接下发",
            execute = { d, v ->
                DebugExecResult(d.bodywork.controlMoonRoof(v[0]))
            }
        )
    )

    // ==================== 车辆设置（暂无可下发命令，设置项仅做状态回读） ====================

    private fun settingCommands(): List<DebugCommand> = emptyList()

    // ==================== 辅助 ====================

    private val windModeOptions = listOf(
        DebugOption(BYDAutoAcDevice.AC_WINDMODE_FACE, "仅吹面"),
        DebugOption(BYDAutoAcDevice.AC_WINDMODE_FACEFOOT, "吹面吹脚"),
        DebugOption(BYDAutoAcDevice.AC_WINDMODE_FOOT, "仅吹脚"),
        DebugOption(BYDAutoAcDevice.AC_WINDMODE_FOOTDEFROST, "吹脚除霜"),
        DebugOption(BYDAutoAcDevice.AC_WINDMODE_DEFROST, "仅除霜"),
        DebugOption(BYDAutoAcDevice.AC_WINDMODE_FACEFOOTDEFROST, "全面除霜"),
        DebugOption(BYDAutoAcDevice.AC_WINDMODE_FACEDEFROST, "吹面除霜")
    )

    private val windToggleOptions = listOf(
        DebugOption(WindDirectionPart.FACE.ordinal, "吹面"),
        DebugOption(WindDirectionPart.FOOT.ordinal, "吹脚"),
        DebugOption(WindDirectionPart.DEFROST.ordinal, "除霜出风")
    )

    /**
     * 单键切换：读取当前出风模式后只翻转所选方向一个开关、其余保持原状，
     * 与悬浮空调面板及按键绑定（吹面/吹脚/除霜出风开关切换）走同一逻辑。
     */
    private fun windToggleCommand(): DebugCommand = DebugCommand(
        id = "ac_wind_toggle",
        group = DebugGroup.AC,
        device = DebugDevice.AC,
        title = "出风开关（单键切换）",
        signature = "BYDAutoAcDevice.setAcWindMode(AcPanelLogic.toggleFrontWindDirection(current, part))",
        note = "在当前出风模式上只翻转所选方向这一个开关、其余保持原状（不允许三个开关全关），结果取决于当前模式；与上面直接设定整组模式不同",
        params = listOf(DebugParam.Choice("方向", windToggleOptions)),
        execute = { d, v ->
            val part = WindDirectionPart.entries[v[0]]
            val current = d.ac.getAcWindMode()
            val next = AcPanelLogic.toggleFrontWindDirection(current, part)
            DebugExecResult(d.ac.setAcWindMode(next), "current=$current next=$next")
        },
        verify = { d, _ ->
            val mode = d.ac.getAcWindMode()
            val dirs = AcPanelLogic.decodeWindMode(mode)
            DebugVerifyResult(
                matched = null,
                detail = "回读模式=$mode（吹面=${dirs.face} 吹脚=${dirs.foot} 除霜=${dirs.defrost}）"
            )
        }
    )

    private fun choice(label: String, vararg options: Pair<String, Int>): DebugParam =
        DebugParam.Choice(label, options.map { DebugOption(it.second, it.first) })

    private fun number(
        label: String,
        min: Int,
        max: Int,
        default: Int,
        unit: String = ""
    ): DebugParam = DebugParam.Number(label, min, max, default, unit)

    private fun verifyInt(expected: Int, actual: () -> Int): DebugVerifyResult {
        val readback = actual()
        return DebugVerifyResult(readback == expected, "回读=$readback，期望=$expected")
    }

    private fun verifySyncTemperature(d: DebugDevices, expected: Int): DebugVerifyResult {
        val driver = d.ac.getTemprature(BYDAutoAcDevice.AREA_DRIVER)
        val passenger = d.ac.getTemprature(BYDAutoAcDevice.AREA_PASSENGER)
        return DebugVerifyResult(
            driver == expected && passenger == expected,
            "主驾=$driver，副驾=$passenger，期望=$expected"
        )
    }

    private fun readWindowText(body: BYDAutoBodyworkDevice, area: Int): String {
        if (!body.isAvailable) return "-1"
        val percent = body.getWindowOpenPercent(area)
        if (percent in 0..100) {
            return if (percent == 0) "已关闭" else "打开${percent}%"
        }
        return when (body.getWindowState(area)) {
            BYDAutoBodyworkDevice.WINDOW_STATE_CLOSE -> "已关闭"
            BYDAutoBodyworkDevice.WINDOW_STATE_OPEN_FULL -> "全开"
            BYDAutoBodyworkDevice.WINDOW_STATE_OPEN_HALF -> "半开"
            BYDAutoBodyworkDevice.WINDOW_STATE_VENTILATE -> "透气"
            BYDAutoBodyworkDevice.WINDOW_STATE_STOP -> "停止"
            else -> "未知"
        }
    }

    private fun readSunroofText(body: BYDAutoBodyworkDevice): String {
        if (!body.isAvailable) return "-1"
        return when (body.getSunroofPosition()) {
            BYDAutoBodyworkDevice.SUNROOF_POSITION_FULL_CLOSE -> "已关闭"
            BYDAutoBodyworkDevice.SUNROOF_POSITION_FULL_OPEN -> "全开"
            BYDAutoBodyworkDevice.SUNROOF_POSITION_HALF_OPEN -> "半开"
            BYDAutoBodyworkDevice.SUNROOF_POSITION_TILT_UP -> "起翘"
            BYDAutoBodyworkDevice.SUNROOF_POSITION_COMFORTABLE -> "舒适位"
            BYDAutoBodyworkDevice.SUNROOF_POSITION_STOP -> "停止"
            else -> when (body.getSunroofState()) {
                BYDAutoBodyworkDevice.SUNROOF_STATE_CLOSE -> "已关闭"
                BYDAutoBodyworkDevice.SUNROOF_STATE_OPEN -> "打开"
                BYDAutoBodyworkDevice.SUNROOF_STATE_TILT_UP -> "起翘"
                BYDAutoBodyworkDevice.SUNROOF_STATE_STOP -> "停止"
                else -> "未知"
            }
        }
    }

}
