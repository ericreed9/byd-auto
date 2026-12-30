package com.hubery.byd.auto.sdk

import android.content.Context
import com.hubery.byd.auto.util.FileLogger

/**
 * BYD 车门锁控制设备封装
 * 对应 bydservice.android.hardware.bydauto.doorlock.BYDAutoDoorLockDevice
 *
 * 说明：BYD 开放 SDK 的门锁类只提供 getDoorLockStatus / registerListener / unregisterListener，
 * 没有任何落锁/解锁控制方法（DOOR_LOCK 权限也只有 GET 没有 SET）。
 * 设备基类上的 postEvent 只是把事件分发给本进程监听器，并不会下发车身控制指令，
 * 因此本类不再提供 lockDoors/unlockDoors，避免调用后返回成功却无任何实际动作。
 */
class BYDAutoDoorLockDevice(context: Context) {

    private val mDevice: Any? = BYDReflectUtil.getDeviceInstance(context, CLASS_NAME)
    val isAvailable: Boolean = mDevice != null

    init {
        FileLogger.d(TAG, "BYDAutoDoorLockDevice available=$isAvailable")
    }

    /**
     * 获取指定区域车门锁状态
     *
     * @param area AREA_MAIN / AREA_PASSENGER / AREA_REAR_LEFT / AREA_REAR_RIGHT
     * @return 锁状态（STATE_UNLOCK=1 解锁 / STATE_LOCK=2 闭锁 / STATE_INVALID=0 无效），-1 表示不可用
     */
    fun getDoorLockStatus(area: Int): Int {
        if (!isAvailable) return -1
        return BYDReflectUtil.callIntMethod(mDevice, "getDoorLockStatus", area)
    }

    companion object {
        private const val TAG = "BYDAutoDoorLockDevice"
        private const val CLASS_NAME = "bydservice.android.hardware.bydauto.doorlock.BYDAutoDoorLockDevice"

        const val STATE_INVALID = 0
        const val STATE_UNLOCK = 1
        const val STATE_LOCK = 2

        // ==================== 车门区域常量 ====================

        /** 主驾（左前）：与 BYDAutoDoorLockDevice.DOOR_LOCK_AREA_LEFT_FRONT 对齐 */
        const val AREA_MAIN = 1
        /** 副驾（右前）：与 DOOR_LOCK_AREA_RIGHT_FRONT 对齐 */
        const val AREA_PASSENGER = 3
        /** 左后：与 DOOR_LOCK_AREA_LEFT_REAR 对齐 */
        const val AREA_REAR_LEFT = 2
        /** 右后：与 DOOR_LOCK_AREA_RIGHT_REAR 对齐 */
        const val AREA_REAR_RIGHT = 4
    }
}
