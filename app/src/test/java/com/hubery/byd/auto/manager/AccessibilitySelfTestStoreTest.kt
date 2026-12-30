package com.hubery.byd.auto.manager

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilitySelfTestStoreTest {

    @Test
    fun `fresh pending marker within window`() {
        assertTrue(AccessibilitySelfTestStore.isFreshPending(10_000L, 20_000L, 120_000L))
        assertTrue(AccessibilitySelfTestStore.isFreshPending(10_000L, 130_000L, 120_000L))
    }

    @Test
    fun `expired or invalid pending marker ignored`() {
        assertFalse(AccessibilitySelfTestStore.isFreshPending(0L, 20_000L, 120_000L))
        assertFalse(AccessibilitySelfTestStore.isFreshPending(10_000L, 130_001L, 120_000L))
        assertFalse(AccessibilitySelfTestStore.isFreshPending(20_000L, 10_000L, 120_000L))
    }
}
