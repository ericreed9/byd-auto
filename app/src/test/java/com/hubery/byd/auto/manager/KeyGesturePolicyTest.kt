package com.hubery.byd.auto.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyGesturePolicyTest {

    private val key = "simulate-keys_289"

    private fun KeyGesturePolicy.down(
        now: Long,
        repeatCount: Int = 0,
        keyName: String = key
    ) = onKeyDown(keyName, repeatCount, now)

    private fun KeyGesturePolicy.up(
        now: Long,
        eventTime: Long = 1_000L + now,
        downTime: Long = 1_000L,
        keyName: String = key
    ) = onKeyUp(keyName, eventTime, downTime, now)

    @Test
    fun `short press resolves to single click after timeout`() {
        val policy = KeyGesturePolicy()
        assertEquals(KeyGesturePolicy.DownResult.START_LONG_PRESS_TIMER, policy.down(now = 0L))
        assertEquals(KeyGesturePolicy.UpResult.SCHEDULE_CLICK, policy.up(now = 120L))

        val action = policy.onClickTimeout()
        assertEquals(key, action?.key)
        assertEquals(1, action?.clickCount)
        assertTrue(action?.isSingle == true)
        assertNull(policy.onClickTimeout())
    }

    @Test
    fun `long press timer fires and release never triggers single click`() {
        val policy = KeyGesturePolicy()
        assertEquals(KeyGesturePolicy.DownResult.START_LONG_PRESS_TIMER, policy.down(now = 0L))
        assertEquals(key, policy.onLongPressTimeout())
        assertTrue(policy.isLongPressFired)
        // 定时器已触发长按，再调用一次不会重复触发
        assertNull(policy.onLongPressTimeout())

        assertEquals(KeyGesturePolicy.UpResult.IGNORED, policy.up(now = 700L))
        assertNull(policy.onClickTimeout())
        assertFalse(policy.isPressing)
        assertFalse(policy.isLongPressFired)
    }

    @Test
    fun `system repeat down events never reset long press timer or click count`() {
        val policy = KeyGesturePolicy()
        assertEquals(KeyGesturePolicy.DownResult.START_LONG_PRESS_TIMER, policy.down(now = 0L))
        // 模拟长按期间系统每 50ms 发送一次 repeatCount>0 的 DOWN
        for (i in 1..12) {
            assertEquals(
                KeyGesturePolicy.DownResult.IGNORED,
                policy.down(now = i * 50L, repeatCount = i)
            )
        }
        assertEquals(1, policy.currentClickCount)
        assertEquals(key, policy.onLongPressTimeout())
    }

    @Test
    fun `duplicate down with zero repeat count does not restart timer`() {
        val policy = KeyGesturePolicy()
        assertEquals(KeyGesturePolicy.DownResult.START_LONG_PRESS_TIMER, policy.down(now = 0L))
        assertEquals(KeyGesturePolicy.DownResult.IGNORED, policy.down(now = 300L))
        assertEquals(1, policy.currentClickCount)
        // 若重复 DOWN 重置了计时，这里会拿不到长按；现在应仍然触发
        assertEquals(key, policy.onLongPressTimeout())
    }

    @Test
    fun `release after threshold without timer callback still triggers long press`() {
        val policy = KeyGesturePolicy()
        assertEquals(KeyGesturePolicy.DownResult.START_LONG_PRESS_TIMER, policy.down(now = 0L))
        // 主线程卡顿导致定时器未执行，抬手事件时间已达到阈值
        assertEquals(
            KeyGesturePolicy.UpResult.LONG_PRESS,
            policy.up(now = 520L, eventTime = 1_520L, downTime = 1_000L)
        )
        assertNull(policy.onClickTimeout())
        assertNull(policy.onLongPressTimeout())
    }

    @Test
    fun `release just below threshold is still a short press`() {
        val policy = KeyGesturePolicy()
        policy.down(now = 0L)
        assertEquals(
            KeyGesturePolicy.UpResult.SCHEDULE_CLICK,
            policy.up(now = 399L, eventTime = 1_399L, downTime = 1_000L)
        )
    }

    @Test
    fun `release at threshold is a long press`() {
        val policy = KeyGesturePolicy()
        policy.down(now = 0L)
        assertEquals(
            KeyGesturePolicy.UpResult.LONG_PRESS,
            policy.up(now = 400L, eventTime = 1_400L, downTime = 1_000L)
        )
    }

    @Test
    fun `invalid down time falls back to realtime duration`() {
        val policy = KeyGesturePolicy()
        policy.down(now = 1_000L)
        assertEquals(
            KeyGesturePolicy.UpResult.SCHEDULE_CLICK,
            policy.up(now = 1_200L, eventTime = 9_999L, downTime = 0L)
        )

        policy.down(now = 2_000L)
        assertEquals(
            KeyGesturePolicy.UpResult.LONG_PRESS,
            policy.up(now = 2_450L, eventTime = 9_999L, downTime = 0L)
        )
    }

    @Test
    fun `two short presses resolve to double click`() {
        val policy = KeyGesturePolicy()
        policy.down(now = 0L)
        policy.up(now = 80L)
        assertEquals(KeyGesturePolicy.DownResult.START_LONG_PRESS_TIMER, policy.down(now = 200L))
        policy.up(now = 280L)

        val action = policy.onClickTimeout()
        assertEquals(key, action?.key)
        assertEquals(2, action?.clickCount)
        assertTrue(action?.isDouble == true)
    }

    @Test
    fun `other key up does not cancel active long press`() {
        val policy = KeyGesturePolicy()
        policy.down(now = 0L)
        assertEquals(
            KeyGesturePolicy.UpResult.IGNORED,
            policy.up(now = 100L, keyName = "simulate-keys_304")
        )
        assertTrue(policy.isPressing)
        assertEquals(key, policy.onLongPressTimeout())
    }

    @Test
    fun `repeat down without active press is ignored`() {
        val policy = KeyGesturePolicy()
        assertEquals(KeyGesturePolicy.DownResult.IGNORED, policy.down(now = 0L, repeatCount = 3))
        assertFalse(policy.isPressing)
        assertNull(policy.onLongPressTimeout())
        assertNull(policy.onClickTimeout())
    }

    @Test
    fun `press after completed long press works as a fresh click`() {
        val policy = KeyGesturePolicy()
        policy.down(now = 0L)
        assertEquals(key, policy.onLongPressTimeout())
        policy.up(now = 600L)

        assertEquals(KeyGesturePolicy.DownResult.START_LONG_PRESS_TIMER, policy.down(now = 1_000L))
        assertEquals(
            KeyGesturePolicy.UpResult.SCHEDULE_CLICK,
            policy.up(now = 1_100L, eventTime = 2_100L, downTime = 2_000L)
        )
        assertEquals(1, policy.onClickTimeout()?.clickCount)
    }

    @Test
    fun `reset clears pending press and click state`() {
        val policy = KeyGesturePolicy()
        policy.down(now = 0L)
        policy.reset()
        assertFalse(policy.isPressing)
        assertNull(policy.onLongPressTimeout())
        policy.up(now = 100L)
        assertNull(policy.onClickTimeout())
    }
}
