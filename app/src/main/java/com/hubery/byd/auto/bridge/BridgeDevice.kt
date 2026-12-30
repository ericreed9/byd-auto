package com.hubery.byd.auto.bridge

import android.content.Context

/**
 * 桥接模式下传给主 App 各 SDK 包装类的设备句柄。
 *
 * 真正的 BYD 设备对象位于 shell（uid 2000）桥接进程中；主 App 侧只持有类名，
 * 通过 [BridgeClient] 转发调用。桥接不可用时调用会直接失败，不再回退到本进程反射。
 */
class BridgeDevice internal constructor(
    val className: String,
    val context: Context
)
