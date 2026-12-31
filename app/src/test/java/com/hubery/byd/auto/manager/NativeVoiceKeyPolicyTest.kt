package com.hubery.byd.auto.manager

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeVoiceKeyPolicyTest {

    @Test
    fun `recognizes byd and system voice key codes`() {
        assertTrue(NativeVoiceKeyPolicy.isVoiceKeyCode(KeyEvent.KEYCODE_VOICE_ASSIST))
        assertTrue(NativeVoiceKeyPolicy.isVoiceKeyCode(304))
        assertTrue(NativeVoiceKeyPolicy.isVoiceKeyCode(312))
        assertTrue(NativeVoiceKeyPolicy.isVoiceKeyCode(327))
        assertTrue(NativeVoiceKeyPolicy.isVoiceKeyCode(328))

        assertFalse(NativeVoiceKeyPolicy.isVoiceKeyCode(KeyEvent.KEYCODE_VOLUME_UP))
        assertFalse(NativeVoiceKeyPolicy.isVoiceKeyCode(KeyEvent.KEYCODE_MEDIA_PLAY))
        assertFalse(NativeVoiceKeyPolicy.isVoiceKeyCode(305))
        assertNull(NativeVoiceKeyPolicy.familyOf(305))
    }

    @Test
    fun `groups key codes into pairing families`() {
        assertEquals(NativeVoiceKeyPolicy.familyOf(304), NativeVoiceKeyPolicy.familyOf(312))
        assertEquals(NativeVoiceKeyPolicy.familyOf(327), NativeVoiceKeyPolicy.familyOf(328))
        assertTrue(NativeVoiceKeyPolicy.familyOf(304) != NativeVoiceKeyPolicy.familyOf(327))
    }

    @Test
    fun `first press triggers and paired key from other family is suppressed`() {
        val initial = NativeVoiceKeyPolicy.TriggerState()
        val first = NativeVoiceKeyPolicy.registerDown(328, 1_000L, initial)
        assertTrue(first.shouldTrigger)

        // 同一次长按约 460ms 后到达的通用语音键
        val paired = NativeVoiceKeyPolicy.registerDown(312, 1_462L, first.state)
        assertFalse(paired.shouldTrigger)
        assertTrue(paired.state.pairConsumed)
    }

    @Test
    fun `same family press triggers again even inside pairing window`() {
        val first = NativeVoiceKeyPolicy.registerDown(328, 1_000L, NativeVoiceKeyPolicy.TriggerState())
        val again = NativeVoiceKeyPolicy.registerDown(328, 1_300L, first.state)
        assertTrue(again.shouldTrigger)
    }

    @Test
    fun `other family triggers again after pairing window`() {
        val first = NativeVoiceKeyPolicy.registerDown(328, 1_000L, NativeVoiceKeyPolicy.TriggerState())
        val later = NativeVoiceKeyPolicy.registerDown(304, 2_600L, first.state)
        assertTrue(later.shouldTrigger)
    }

    @Test
    fun `short press pair 327 then 304 only triggers once`() {
        val first = NativeVoiceKeyPolicy.registerDown(327, 5_000L, NativeVoiceKeyPolicy.TriggerState())
        assertTrue(first.shouldTrigger)
        val paired = NativeVoiceKeyPolicy.registerDown(304, 5_462L, first.state)
        assertFalse(paired.shouldTrigger)
    }

    @Test
    fun `quick second press with other family still triggers right after paired key`() {
        // 第一下：327 触发（打开），460ms 后 304 被配对吞掉
        val open = NativeVoiceKeyPolicy.registerDown(327, 1_000L, NativeVoiceKeyPolicy.TriggerState())
        assertTrue(open.shouldTrigger)
        val paired = NativeVoiceKeyPolicy.registerDown(304, 1_460L, open.state)
        assertFalse(paired.shouldTrigger)

        // 用户 200ms 内再按一下（仍在 1.5s 配对窗口内），即使先到 304 也必须触发退出
        val close = NativeVoiceKeyPolicy.registerDown(304, 1_660L, paired.state)
        assertTrue(close.shouldTrigger)
    }

    @Test
    fun `paired key only suppressed once per press`() {
        val first = NativeVoiceKeyPolicy.registerDown(328, 1_000L, NativeVoiceKeyPolicy.TriggerState())
        assertTrue(first.shouldTrigger)
        val paired = NativeVoiceKeyPolicy.registerDown(312, 1_300L, first.state)
        assertFalse(paired.shouldTrigger)
        // 紧接着再次按下（无论家族）都是新的一次按压，应触发
        val next = NativeVoiceKeyPolicy.registerDown(312, 1_500L, paired.state)
        assertTrue(next.shouldTrigger)
    }

    @Test
    fun `system voice assist key never pairs with byd families`() {
        val first = NativeVoiceKeyPolicy.registerDown(304, 1_000L, NativeVoiceKeyPolicy.TriggerState())
        assertTrue(first.shouldTrigger)
        val system = NativeVoiceKeyPolicy.registerDown(KeyEvent.KEYCODE_VOICE_ASSIST, 1_200L, first.state)
        assertTrue(system.shouldTrigger)
        val again = NativeVoiceKeyPolicy.registerDown(KeyEvent.KEYCODE_VOICE_ASSIST, 1_400L, system.state)
        assertTrue(again.shouldTrigger)
    }

    @Test
    fun `non voice key never triggers`() {
        val result = NativeVoiceKeyPolicy.registerDown(
            KeyEvent.KEYCODE_VOLUME_UP,
            1_000L,
            NativeVoiceKeyPolicy.TriggerState()
        )
        assertFalse(result.shouldTrigger)
    }

    @Test
    fun `real car press rhythm 245ms gap triggers again`() {
        // 真车 2026-12-31 日志实测：一次按压的两组键值间隔 215~245ms；
        // 双击功能已移除，同家族第二次按下属新按压、立即触发（无延迟）。
        val first = NativeVoiceKeyPolicy.registerDown(304, 1_000L, NativeVoiceKeyPolicy.TriggerState())
        val second = NativeVoiceKeyPolicy.registerDown(304, 1_245L, first.state)
        assertTrue(second.shouldTrigger)
    }
}
