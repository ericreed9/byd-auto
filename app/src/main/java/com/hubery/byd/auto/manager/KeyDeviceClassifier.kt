package com.hubery.byd.auto.manager

internal object KeyDeviceClassifier {
    const val DIRECTION_DEVICE_NAME = "simulate-keys"

    fun isDirectionDevice(deviceName: String?): Boolean {
        return deviceName?.trim()?.equals(DIRECTION_DEVICE_NAME, ignoreCase = true) == true
    }

    fun shouldBypassPanorama(deviceName: String?, hasMapping: Boolean): Boolean {
        if (isDirectionDevice(deviceName)) {
            return false
        }
        return hasMapping
    }
}
