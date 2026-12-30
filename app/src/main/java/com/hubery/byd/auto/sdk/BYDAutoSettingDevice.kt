package com.hubery.byd.auto.sdk

import android.content.Context
import com.hubery.byd.auto.util.FileLogger

/**
 * BYD 车辆设置设备封装
 * 对应 bydservice.android.hardware.bydauto.setting.BYDAutoSettingDevice
 */
class BYDAutoSettingDevice(context: Context) {

    private var mDevice: Any? = BYDReflectUtil.getDeviceInstance(context, CLASS_NAME)
    val isAvailable: Boolean get() = mDevice != null

    init {
        FileLogger.d(TAG, "BYDAutoSettingDevice available=$isAvailable")
    }

    /** 重新获取实例（在底层服务断开时调用） */
    fun reconnect(context: Context) {
        FileLogger.i(TAG, "Reconnecting to BYDAutoSettingDevice...")
        mDevice = BYDReflectUtil.getDeviceInstance(context, CLASS_NAME)
    }

    // ==================== 已知设置项 ====================

    fun getACBTWind(): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "getACBTWind") else -1
    }

    fun setACBTWind(v: Int): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "setACBTWind", v) else -1
    }

    fun getACAutoAir(): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "getACAutoAir") else -1
    }

    fun setACAutoAir(v: Int): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "setACAutoAir", v) else -1
    }

    fun getACAutoWindLevel(): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "getACAutoWindLevel") else -1
    }

    fun setACAutoWindLevel(v: Int): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "setACAutoWindLevel", v) else -1
    }

    fun getACPauseCycle(): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "getACPauseCycle") else -1
    }

    fun setACPauseCycle(v: Int): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "setACPauseCycle", v) else -1
    }

    fun getACTunnelCycle(): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "getACTunnelCycle") else -1
    }

    fun setACTunnelCycle(v: Int): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "setACTunnelCycle", v) else -1
    }

    fun getDualTempAreaAcOnlineState(): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "getDualTempAreaAcOnlineState") else -1
    }

    fun getSOCTarget(): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "getSOCTarget") else -1
    }

    fun getChargingPort(): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "getChargingPort") else -1
    }

    fun setChargingPort(v: Int): Int {
        return if (isAvailable) BYDReflectUtil.callIntMethod(mDevice, "setChargingPort", v) else -1
    }

    // ==================== 全量刷新 ====================

    /**
     * 请求 SDK 主动推送所有设置状态（触发 onDataChanged 回调）
     */
    fun getAllStatus() {
        if (!isAvailable) return
        BYDReflectUtil.callVoidMethod(mDevice, "getAllStatus")
    }

    companion object {
        private const val TAG = "BYDAutoSettingDevice"
        private const val CLASS_NAME = "bydservice.android.hardware.bydauto.setting.BYDAutoSettingDevice"

        // ==================== 空调设置 ====================
        const val AC_AUTO_AIR_ECONOMY = 1
        const val AC_AUTO_AIR_COMFORT = 2

        const val AC_AUTO_WIND_SMALL = 1
        const val AC_AUTO_WIND_MEDIUM = 2
        const val AC_AUTO_WIND_LARGE = 3

    }
}
