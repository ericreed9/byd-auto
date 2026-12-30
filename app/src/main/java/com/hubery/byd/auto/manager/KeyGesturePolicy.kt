package com.hubery.byd.auto.manager

/**
 * 按键手势状态机（纯逻辑，不依赖 Android Handler，便于单测）：
 *  - 按下后由外部定时器在 [longPressTimeoutMs] 到期时调用 [onLongPressTimeout] 触发长按；
 *  - 长按触发后抬起只清理状态，不再触发单击/双击；
 *  - 重复 DOWN（repeatCount > 0 或重复的 repeatCount == 0）不会重置长按计时，也不会重复计数；
 *  - 抬起时若按下时长已达到阈值（定时器被延迟/未执行）也会补触发长按；
 *  - 同一时刻只跟踪一个活动按键，其他按键的按下/抬起不会取消当前按键的长按计时。
 */
internal class KeyGesturePolicy(
    val longPressTimeoutMs: Long = DEFAULT_LONG_PRESS_TIMEOUT_MS,
    val doubleClickTimeoutMs: Long = DEFAULT_DOUBLE_CLICK_TIMEOUT_MS
) {
    enum class DownResult {
        IGNORED,
        START_LONG_PRESS_TIMER
    }

    enum class UpResult {
        IGNORED,
        LONG_PRESS,
        SCHEDULE_CLICK
    }

    data class ClickAction(val key: String, val clickCount: Int) {
        val isSingle: Boolean get() = clickCount == 1
        val isDouble: Boolean get() = clickCount >= 2
    }

    private var activeKey: String? = null
    private var pressDownRealtimeMs: Long = 0L
    private var longPressFired: Boolean = false
    private var clickCount: Int = 0
    private var clickPending: Boolean = false
    private var pendingClickKey: String? = null

    val isPressing: Boolean get() = activeKey != null
    val currentClickCount: Int get() = clickCount
    val isLongPressFired: Boolean get() = longPressFired

    fun onKeyDown(key: String, repeatCount: Int, nowMs: Long): DownResult {
        // 系统自动重复的 DOWN 直接忽略：既不重置长按计时，也不增加点击计数
        if (repeatCount > 0) return DownResult.IGNORED
        // 同一次按压的重复 DOWN(repeatCount == 0)：不重置长按计时
        if (activeKey == key) return DownResult.IGNORED
        if (activeKey != null) {
            // 另一个按键打断当前按压：放弃上一次未完成的按压与双击计数
            activeKey = null
            longPressFired = false
            clickCount = 0
            clickPending = false
            pendingClickKey = null
        } else if (pendingClickKey != null && pendingClickKey != key) {
            // 双击等待期间按了其他键：不再把两个不同按键合并成双击
            clickCount = 0
            clickPending = false
            pendingClickKey = null
        }
        activeKey = key
        pressDownRealtimeMs = nowMs
        longPressFired = false
        clickPending = false
        pendingClickKey = null
        clickCount += 1
        return DownResult.START_LONG_PRESS_TIMER
    }

    /**
     * 长按定时器到期：返回应触发长按的按键前缀；无活动按压或已触发过则返回 null。
     */
    fun onLongPressTimeout(): String? {
        val key = activeKey ?: return null
        if (longPressFired) return null
        longPressFired = true
        clickCount = 0
        clickPending = false
        pendingClickKey = null
        return key
    }

    fun onKeyUp(key: String, eventTimeMs: Long, downTimeMs: Long, nowMs: Long): UpResult {
        if (activeKey != key) return UpResult.IGNORED
        val wasLongPress = longPressFired
        // 比亚迪车机的 UP 事件常携带 eventTime == downTime（事件时长恒为 0），
        // 因此同时用实际收到 DOWN→UP 的墙钟时长兜底，避免定时器被延迟时误判为短按。
        val eventDuration = if (downTimeMs > 0L && eventTimeMs >= downTimeMs) {
            eventTimeMs - downTimeMs
        } else {
            -1L
        }
        val realDuration = nowMs - pressDownRealtimeMs
        val heldLongEnough = maxOf(eventDuration, realDuration) >= longPressTimeoutMs
        activeKey = null
        longPressFired = false
        if (wasLongPress) {
            // 长按已触发，抬起只清状态，绝不再触发单击/双击
            clickCount = 0
            clickPending = false
            pendingClickKey = null
            return UpResult.IGNORED
        }
        if (heldLongEnough) {
            // 定时器被延迟/未执行时的兜底：按下时长已达标，抬起时补触发长按
            clickCount = 0
            clickPending = false
            pendingClickKey = null
            return UpResult.LONG_PRESS
        }
        clickPending = true
        pendingClickKey = key
        return UpResult.SCHEDULE_CLICK
    }

    /**
     * 单击/双击判定定时器到期：返回待执行的点击动作；无待处理点击则返回 null。
     */
    fun onClickTimeout(): ClickAction? {
        if (activeKey != null || !clickPending) return null
        val key = pendingClickKey ?: return null
        val count = clickCount
        clickPending = false
        pendingClickKey = null
        clickCount = 0
        if (count <= 0) return null
        return ClickAction(key, count)
    }

    fun reset() {
        activeKey = null
        longPressFired = false
        clickCount = 0
        clickPending = false
        pendingClickKey = null
    }

    companion object {
        /**
         * 比亚迪车机长按信号约在按下 460ms 后上报，400ms 阈值留出余量：
         * 既避免普通短按误判，也能在长按抬手/长按键值到达前稳定触发。
         */
        const val DEFAULT_LONG_PRESS_TIMEOUT_MS = 400L
        const val DEFAULT_DOUBLE_CLICK_TIMEOUT_MS = 300L
    }
}
