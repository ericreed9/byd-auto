package com.hubery.byd.auto.manager

import android.view.KeyEvent

internal object PanoramaKeyPolicy {
    private const val KEYCODE_PAN_REAR = 295
    private const val KEYCODE_PAN_FRONT = 296
    private const val KEYCODE_PAN_LEFT = 297
    private const val KEYCODE_PAN_RIGHT = 298

    private const val UI_KEY_FRONT = 3001
    private const val UI_KEY_REAR = 3002
    private const val UI_KEY_LEFT = 3003
    private const val UI_KEY_RIGHT = 3004

    private const val EXTERNAL_VOLUME_KEY_GUARD_MS = 500L
    // 一次物理音量键可能同时触发 STREAM_SYSTEM 与 STREAM_MUSIC 两个广播；
    // 车机上两次广播间隔可能超过 60ms，窗口放宽到 250ms 避免一次按键被算成两步。
    private const val AC_ALIAS_BURST_DEDUP_MS = 250L

    /**
     * AutoVideo 的透明底盘按钮没有对应的 uiKey（Event.KEYCODE_UI_* 只覆盖视角/3D 切换），
     * 只能通过无障碍点击按钮触发。不同车型布局使用过以下资源 id。
     */
    private val TRANSPARENT_BUTTON_VIEW_IDS = setOf(
        "transparent_button",
        "hc_transparent_button",
        "button_transparent"
    )

    private val TRANSPARENT_BUTTON_LABELS = setOf(
        "透明全景模式",
        "透明底盘",
        "transparent mode",
        "transparent chassis"
    )

    /**
     * 透明底盘所在的按钮栏（hc_all_type_button）可被折叠，折叠后只剩左侧箭头按钮：
     *  - 竖屏：hc_button_arrow2（控制 hc_all_type_button，含 hc_transparent_button）
     *  - 横屏：hc_button_arrow1（控制 mAllButtonLayout，含 hc_transparent_button）
     * 展开前无障碍树里不存在透明底盘按钮，需要先点箭头展开再点透明底盘。
     */
    private val TRANSPARENT_EXPAND_VIEW_IDS = setOf(
        "hc_button_arrow1",
        "hc_button_arrow2"
    )

    /**
     * 方向盘右侧滚轮按下键在 simulate-keys 上的键值（系统默认映射为静音）。
     * 现改为默认的透明底盘切换开关；仅在 360 全景中可用。
     */
    const val KEYCODE_SCROLL_WHEEL_PRESS = 293

    // 未配置专属快捷按键时，360 全景下方向盘确认键或右侧滚轮按下键可切换透明底盘。
    private val DEFAULT_TRANSPARENT_SHORTCUT_KEYCODES = setOf(
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KEYCODE_SCROLL_WHEEL_PRESS
    )

    data class AcVolumeBurstState(
        val lastTriggerAt: Long = 0L,
        val lastTriggerStream: Int = -1,
        val lastTriggerIncreased: Boolean = false
    )

    data class AcVolumeDecision(
        val shouldTriggerAc: Boolean,
        val volumeIncreased: Boolean,
        val restoreTargetVolume: Int?,
        val nextBurstState: AcVolumeBurstState
    )

    private val keyToUiKey = mapOf(
        KEYCODE_PAN_FRONT to UI_KEY_FRONT,
        KEYCODE_PAN_REAR to UI_KEY_REAR,
        KEYCODE_PAN_LEFT to UI_KEY_LEFT,
        KEYCODE_PAN_RIGHT to UI_KEY_RIGHT,
        KeyEvent.KEYCODE_DPAD_UP to UI_KEY_FRONT,
        KeyEvent.KEYCODE_DPAD_DOWN to UI_KEY_REAR,
        KeyEvent.KEYCODE_DPAD_LEFT to UI_KEY_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT to UI_KEY_RIGHT,
        KeyEvent.KEYCODE_VOLUME_UP to UI_KEY_FRONT,
        KeyEvent.KEYCODE_VOLUME_DOWN to UI_KEY_REAR,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS to UI_KEY_LEFT,
        KeyEvent.KEYCODE_MEDIA_NEXT to UI_KEY_RIGHT
    )

    fun uiKeyFor(deviceName: String?, keyCode: Int, hasMapping: Boolean = false): Int? {
        if (KeyDeviceClassifier.shouldBypassPanorama(deviceName, hasMapping)) {
            return null
        }
        return keyToUiKey[keyCode]
    }

    fun isPanoramaKey(keyCode: Int): Boolean = keyCode in keyToUiKey

    fun uiKeyForVolumeChange(volumeIncreased: Boolean): Int {
        return if (volumeIncreased) UI_KEY_FRONT else UI_KEY_REAR
    }

    fun isTransparentButtonViewId(viewId: String?): Boolean {
        val name = viewId?.trim()?.substringAfterLast('/') ?: return false
        return name in TRANSPARENT_BUTTON_VIEW_IDS
    }

    fun isTransparentExpandViewId(viewId: String?): Boolean {
        val name = viewId?.trim()?.substringAfterLast('/') ?: return false
        return name in TRANSPARENT_EXPAND_VIEW_IDS
    }

    fun isTransparentButtonLabel(label: String?): Boolean {
        val text = label?.trim()?.lowercase().orEmpty()
        if (text.isEmpty()) {
            return false
        }
        if (text in TRANSPARENT_BUTTON_LABELS) {
            return true
        }
        val mentionsTransparent = text.contains("transparent")
        val mentionsChassis = text.contains("chassis") || text.contains("mode")
        return (text.contains("透明") && (text.contains("全景") || text.contains("底盘"))) ||
            (mentionsTransparent && mentionsChassis)
    }

    fun isTransparentShortcutMatch(
        storedDeviceName: String?,
        storedKeyCode: Int,
        eventDeviceName: String?,
        eventKeyCode: Int
    ): Boolean {
        if (storedDeviceName.isNullOrBlank() || storedKeyCode <= 0) {
            return false
        }
        if (storedKeyCode != eventKeyCode) {
            return false
        }
        return storedDeviceName.trim().equals(eventDeviceName?.trim(), ignoreCase = true)
    }

    fun isDefaultTransparentShortcut(
        deviceName: String?,
        keyCode: Int,
        hasMapping: Boolean
    ): Boolean {
        if (hasMapping) {
            return false
        }
        if (!KeyDeviceClassifier.isDirectionDevice(deviceName)) {
            return false
        }
        return keyCode in DEFAULT_TRANSPARENT_SHORTCUT_KEYCODES
    }

    fun isScrollWheelPressKey(keyCode: Int): Boolean = keyCode == KEYCODE_SCROLL_WHEEL_PRESS

    fun shouldIgnoreVolumeBridge(now: Long, lastExternalVolumeKeyAt: Long): Boolean {
        return lastExternalVolumeKeyAt > 0L &&
            now - lastExternalVolumeKeyAt < EXTERNAL_VOLUME_KEY_GUARD_MS
    }

    fun resolvePreviousVolume(previousExtra: Int, lastKnown: Int?, baseline: Int?): Int? {
        return previousExtra.takeIf { it >= 0 }
            ?: lastKnown?.takeIf { it >= 0 }
            ?: baseline?.takeIf { it >= 0 }
    }

    fun evaluateAcVolumeChange(
        streamType: Int,
        newVolume: Int,
        previousVolume: Int?,
        baselineVolume: Int?,
        now: Long,
        burstState: AcVolumeBurstState
    ): AcVolumeDecision {
        val lockedBaseline = baselineVolume ?: previousVolume ?: return AcVolumeDecision(
            shouldTriggerAc = false,
            volumeIncreased = false,
            restoreTargetVolume = null,
            nextBurstState = burstState
        )
        if (newVolume == lockedBaseline) {
            return AcVolumeDecision(
                shouldTriggerAc = false,
                volumeIncreased = false,
                restoreTargetVolume = null,
                nextBurstState = burstState
            )
        }
        val volumeIncreased = if (previousVolume != null && newVolume != previousVolume) {
            newVolume > previousVolume
        } else {
            newVolume > lockedBaseline
        }
        val isAliasedSiblingEcho = burstState.lastTriggerAt > 0L &&
            streamType != burstState.lastTriggerStream &&
            volumeIncreased == burstState.lastTriggerIncreased &&
            now >= burstState.lastTriggerAt &&
            now - burstState.lastTriggerAt < AC_ALIAS_BURST_DEDUP_MS
        if (isAliasedSiblingEcho) {
            return AcVolumeDecision(
                shouldTriggerAc = false,
                volumeIncreased = volumeIncreased,
                restoreTargetVolume = lockedBaseline,
                nextBurstState = burstState
            )
        }
        return AcVolumeDecision(
            shouldTriggerAc = true,
            volumeIncreased = volumeIncreased,
            restoreTargetVolume = lockedBaseline,
            nextBurstState = AcVolumeBurstState(
                lastTriggerAt = now,
                lastTriggerStream = streamType,
                lastTriggerIncreased = volumeIncreased
            )
        )
    }
}
