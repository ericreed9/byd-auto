package com.hubery.byd.auto.manager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeVoiceSessionStateTest {

    @Test
    fun `native voice window brings state to foreground`() {
        assertTrue(NativeVoiceSessionState.apply(false, NativeVoiceSessionTracker.NATIVE_VOICE_PACKAGE))
        assertTrue(NativeVoiceSessionState.apply(true, NativeVoiceSessionTracker.NATIVE_VOICE_PACKAGE))
    }

    @Test
    fun `other window package clears foreground`() {
        assertFalse(NativeVoiceSessionState.apply(true, "com.android.systemui"))
        assertFalse(NativeVoiceSessionState.apply(true, "com.hubery.byd.auto"))
    }

    @Test
    fun `blank package keeps current state`() {
        assertTrue(NativeVoiceSessionState.apply(true, null))
        assertTrue(NativeVoiceSessionState.apply(true, ""))
        assertFalse(NativeVoiceSessionState.apply(false, null))
    }

    @Test
    fun `voice broadcasts drive foreground state`() {
        assertTrue(
            NativeVoiceSessionState.applyToBroadcast(
                false,
                NativeVoiceAssistantLauncher.ACTION_FRAMEWORK_VOICE_START
            )
        )
        assertTrue(NativeVoiceSessionState.applyToBroadcast(false, "com.notifyservice.START_AUTO_VOICE_ACTION"))
        assertFalse(
            NativeVoiceSessionState.applyToBroadcast(
                true,
                NativeVoiceAssistantLauncher.ACTION_FRAMEWORK_VOICE_STOP
            )
        )
        // 无关广播不改变状态
        assertTrue(NativeVoiceSessionState.applyToBroadcast(true, "other.action"))
        assertFalse(NativeVoiceSessionState.applyToBroadcast(false, "other.action"))
    }
}
