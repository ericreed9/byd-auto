package com.hubery.byd.auto.manager

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanoramaKeyPolicyTest {
    @Test
    fun steeringWheelKeysKeepControllingPanorama() {
        assertEquals(3001, PanoramaKeyPolicy.uiKeyFor("simulate-keys", KeyEvent.KEYCODE_VOLUME_UP))
        assertEquals(3002, PanoramaKeyPolicy.uiKeyFor("simulate-keys", KeyEvent.KEYCODE_VOLUME_DOWN))
        assertEquals(3003, PanoramaKeyPolicy.uiKeyFor("simulate-keys", KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        assertEquals(3004, PanoramaKeyPolicy.uiKeyFor("simulate-keys", KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals(3001, PanoramaKeyPolicy.uiKeyFor("simulate-keys", KeyEvent.KEYCODE_DPAD_UP))
    }

    @Test
    fun unmappedNonDirectionKeysFollowPanoramaRouting() {
        val keys = listOf(
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT
        )

        keys.forEach { keyCode ->
            assertNotNull(
                "Unmapped non-direction key $keyCode should stay on panorama path",
                PanoramaKeyPolicy.uiKeyFor("USB Keyboard", keyCode)
            )
        }
    }

    @Test
    fun mappedUnknownDeviceAlsoBypassesPanorama() {
        assertNull(
            PanoramaKeyPolicy.uiKeyFor(
                deviceName = "My Remote",
                keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                hasMapping = true
            )
        )
        assertEquals(
            3004,
            PanoramaKeyPolicy.uiKeyFor(
                deviceName = "My Remote",
                keyCode = KeyEvent.KEYCODE_MEDIA_NEXT,
                hasMapping = false
            )
        )
    }

    @Test
    fun steeringWheelMappingDoesNotDisablePanoramaControl() {
        assertEquals(
            3001,
            PanoramaKeyPolicy.uiKeyFor(
                deviceName = "simulate-keys",
                keyCode = KeyEvent.KEYCODE_VOLUME_UP,
                hasMapping = true
            )
        )
    }

    @Test
    fun externalVolumeKeySuppressesVolumeBridgeTemporarily() {
        assertTrue(PanoramaKeyPolicy.shouldIgnoreVolumeBridge(now = 10_000L, lastExternalVolumeKeyAt = 9_800L))
        assertFalse(PanoramaKeyPolicy.shouldIgnoreVolumeBridge(now = 10_000L, lastExternalVolumeKeyAt = 9_499L))
        assertFalse(PanoramaKeyPolicy.shouldIgnoreVolumeBridge(now = 10_000L, lastExternalVolumeKeyAt = 0L))
    }

    @Test
    fun previousVolumeFallsBackToCachedAndPanelBaseline() {
        assertEquals(7, PanoramaKeyPolicy.resolvePreviousVolume(previousExtra = 7, lastKnown = 6, baseline = 5))
        assertEquals(6, PanoramaKeyPolicy.resolvePreviousVolume(previousExtra = -1, lastKnown = 6, baseline = 5))
        assertEquals(5, PanoramaKeyPolicy.resolvePreviousVolume(previousExtra = -1, lastKnown = null, baseline = 5))
        assertNull(PanoramaKeyPolicy.resolvePreviousVolume(previousExtra = -1, lastKnown = null, baseline = null))
    }

    @Test
    fun deviceClassificationMatchesBindingUi() {
        assertTrue(KeyDeviceClassifier.isDirectionDevice("simulate-keys"))
        assertFalse(KeyDeviceClassifier.isDirectionDevice("My Remote"))
        assertFalse(KeyDeviceClassifier.isDirectionDevice(null))
        assertTrue(KeyDeviceClassifier.shouldBypassPanorama("My Remote", hasMapping = true))
        assertFalse(KeyDeviceClassifier.shouldBypassPanorama("My Remote", hasMapping = false))
        assertFalse(KeyDeviceClassifier.shouldBypassPanorama("simulate-keys", hasMapping = true))
    }

    @Test
    fun acVolumeBridgeDeduplicatesAliasedStreamBurstWhenSystemArrivesBeforeMusic() {
        val initial = PanoramaKeyPolicy.AcVolumeBurstState()

        val stream1Decision = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 1,
            newVolume = 6,
            previousVolume = 5,
            baselineVolume = 5,
            now = 1_000L,
            burstState = initial
        )
        assertTrue(stream1Decision.shouldTriggerAc)
        assertTrue(stream1Decision.volumeIncreased)
        assertEquals(5, stream1Decision.restoreTargetVolume)

        val stream3Decision = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 3,
            newVolume = 11,
            previousVolume = 10,
            baselineVolume = 10,
            now = 1_004L,
            burstState = stream1Decision.nextBurstState
        )
        assertFalse(stream3Decision.shouldTriggerAc)
        assertEquals(10, stream3Decision.restoreTargetVolume)

        val echo1 = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 1,
            newVolume = 5,
            previousVolume = 6,
            baselineVolume = 5,
            now = 1_015L,
            burstState = stream3Decision.nextBurstState
        )
        assertFalse(echo1.shouldTriggerAc)
        assertNull(echo1.restoreTargetVolume)

        val echo3 = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 3,
            newVolume = 10,
            previousVolume = 11,
            baselineVolume = 10,
            now = 1_020L,
            burstState = echo1.nextBurstState
        )
        assertFalse(echo3.shouldTriggerAc)
        assertNull(echo3.restoreTargetVolume)
    }

    @Test
    fun acVolumeBridgeDeduplicatesDelayedAliasedStreamBurstWithinWindow() {
        val initial = PanoramaKeyPolicy.AcVolumeBurstState()
        val first = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 1,
            newVolume = 6,
            previousVolume = 5,
            baselineVolume = 5,
            now = 1_000L,
            burstState = initial
        )
        assertTrue(first.shouldTriggerAc)
        assertTrue(first.volumeIncreased)
        assertEquals(5, first.restoreTargetVolume)

        // 车机上第二个别名流广播可能晚于 60ms 到达，仍应视为同一次按键
        val delayedAlias = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 3,
            newVolume = 11,
            previousVolume = 10,
            baselineVolume = 10,
            now = 1_180L,
            burstState = first.nextBurstState
        )
        assertFalse(delayedAlias.shouldTriggerAc)
        assertEquals(10, delayedAlias.restoreTargetVolume)
    }

    @Test
    fun acVolumeBridgeHandlesNonMusicStreamAlone() {
        val decision = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 11,
            newVolume = 4,
            previousVolume = 5,
            baselineVolume = 5,
            now = 2_000L,
            burstState = PanoramaKeyPolicy.AcVolumeBurstState()
        )
        assertTrue(decision.shouldTriggerAc)
        assertFalse(decision.volumeIncreased)
        assertEquals(5, decision.restoreTargetVolume)
    }

    @Test
    fun acVolumeBridgeSupportsRapidConsecutivePressesWithoutVolumeDrift() {
        val first = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 3,
            newVolume = 11,
            previousVolume = 10,
            baselineVolume = 10,
            now = 3_000L,
            burstState = PanoramaKeyPolicy.AcVolumeBurstState()
        )
        assertTrue(first.shouldTriggerAc)
        assertTrue(first.volumeIncreased)
        assertEquals(10, first.restoreTargetVolume)

        val second = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 3,
            newVolume = 12,
            previousVolume = 11,
            baselineVolume = 10,
            now = 3_100L,
            burstState = first.nextBurstState
        )
        assertTrue(second.shouldTriggerAc)
        assertTrue(second.volumeIncreased)
        assertEquals(10, second.restoreTargetVolume)
    }

    @Test
    fun acVolumeBridgeSupportsOppositeDirectionImmediately() {
        val up = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 3,
            newVolume = 11,
            previousVolume = 10,
            baselineVolume = 10,
            now = 4_000L,
            burstState = PanoramaKeyPolicy.AcVolumeBurstState()
        )
        assertTrue(up.shouldTriggerAc)
        assertTrue(up.volumeIncreased)

        val down = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 3,
            newVolume = 9,
            previousVolume = 10,
            baselineVolume = 10,
            now = 4_040L,
            burstState = up.nextBurstState
        )
        assertTrue(down.shouldTriggerAc)
        assertFalse(down.volumeIncreased)
        assertEquals(10, down.restoreTargetVolume)
    }

    @Test
    fun transparentButtonViewIdsCoverKnownAutoVideoLayouts() {
        assertTrue(PanoramaKeyPolicy.isTransparentButtonViewId("com.byd.avc:id/transparent_button"))
        assertTrue(PanoramaKeyPolicy.isTransparentButtonViewId("com.byd.avc:id/hc_transparent_button"))
        assertTrue(PanoramaKeyPolicy.isTransparentButtonViewId("com.byd.avc:id/button_transparent"))
        assertTrue(PanoramaKeyPolicy.isTransparentButtonViewId("transparent_button"))
        assertFalse(PanoramaKeyPolicy.isTransparentButtonViewId("com.byd.avc:id/transparent_mode_type_text"))
        assertFalse(PanoramaKeyPolicy.isTransparentButtonViewId("com.byd.avc:id/back_2d"))
        assertFalse(PanoramaKeyPolicy.isTransparentButtonViewId(null))
    }

    @Test
    fun transparentButtonLabelsSupportChineseAndEnglishFallbacks() {
        assertTrue(PanoramaKeyPolicy.isTransparentButtonLabel("透明全景模式"))
        assertTrue(PanoramaKeyPolicy.isTransparentButtonLabel("透明底盘"))
        assertTrue(PanoramaKeyPolicy.isTransparentButtonLabel("transparent mode"))
        assertTrue(PanoramaKeyPolicy.isTransparentButtonLabel("Transparent Chassis"))
        assertFalse(PanoramaKeyPolicy.isTransparentButtonLabel("实体全景模式"))
        assertFalse(PanoramaKeyPolicy.isTransparentButtonLabel("3D 视图"))
        assertFalse(PanoramaKeyPolicy.isTransparentButtonLabel(null))
    }

    @Test
    fun transparentShortcutMatchesDeviceAndKeyCode() {
        assertTrue(
            PanoramaKeyPolicy.isTransparentShortcutMatch(
                storedDeviceName = "simulate-keys",
                storedKeyCode = KeyEvent.KEYCODE_DPAD_CENTER,
                eventDeviceName = "Simulate-Keys",
                eventKeyCode = KeyEvent.KEYCODE_DPAD_CENTER
            )
        )
        assertFalse(
            PanoramaKeyPolicy.isTransparentShortcutMatch(
                storedDeviceName = "simulate-keys",
                storedKeyCode = KeyEvent.KEYCODE_DPAD_CENTER,
                eventDeviceName = "simulate-keys",
                eventKeyCode = KeyEvent.KEYCODE_DPAD_RIGHT
            )
        )
        assertFalse(
            PanoramaKeyPolicy.isTransparentShortcutMatch(
                storedDeviceName = null,
                storedKeyCode = KeyEvent.KEYCODE_DPAD_CENTER,
                eventDeviceName = "simulate-keys",
                eventKeyCode = KeyEvent.KEYCODE_DPAD_CENTER
            )
        )
    }

    @Test
    fun defaultTransparentShortcutUsesSteeringWheelConfirmKeyWhenUnmapped() {
        assertTrue(
            PanoramaKeyPolicy.isDefaultTransparentShortcut(
                deviceName = "simulate-keys",
                keyCode = KeyEvent.KEYCODE_DPAD_CENTER,
                hasMapping = false
            )
        )
        assertTrue(
            PanoramaKeyPolicy.isDefaultTransparentShortcut(
                deviceName = "simulate-keys",
                keyCode = KeyEvent.KEYCODE_ENTER,
                hasMapping = false
            )
        )
        assertFalse(
            PanoramaKeyPolicy.isDefaultTransparentShortcut(
                deviceName = "simulate-keys",
                keyCode = KeyEvent.KEYCODE_DPAD_CENTER,
                hasMapping = true
            )
        )
        assertFalse(
            PanoramaKeyPolicy.isDefaultTransparentShortcut(
                deviceName = "USB Keyboard",
                keyCode = KeyEvent.KEYCODE_ENTER,
                hasMapping = false
            )
        )
        assertFalse(
            PanoramaKeyPolicy.isDefaultTransparentShortcut(
                deviceName = "simulate-keys",
                keyCode = KeyEvent.KEYCODE_DPAD_UP,
                hasMapping = false
            )
        )
        assertNull(PanoramaKeyPolicy.uiKeyFor("simulate-keys", KeyEvent.KEYCODE_DPAD_CENTER))
    }

    @Test
    fun acVolumeBridgeFallsBackToPreviousAndRejectsMissingVolumes() {
        val fallbackDecision = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 2,
            newVolume = 7,
            previousVolume = 6,
            baselineVolume = null,
            now = 5_000L,
            burstState = PanoramaKeyPolicy.AcVolumeBurstState()
        )
        assertTrue(fallbackDecision.shouldTriggerAc)
        assertTrue(fallbackDecision.volumeIncreased)
        assertEquals(6, fallbackDecision.restoreTargetVolume)

        val missingDecision = PanoramaKeyPolicy.evaluateAcVolumeChange(
            streamType = 2,
            newVolume = 7,
            previousVolume = null,
            baselineVolume = null,
            now = 5_010L,
            burstState = fallbackDecision.nextBurstState
        )
        assertFalse(missingDecision.shouldTriggerAc)
        assertNull(missingDecision.restoreTargetVolume)
    }
    @Test
    fun scrollWheelPressKeyIsDefaultTransparentShortcut() {
        assertTrue(PanoramaKeyPolicy.isScrollWheelPressKey(293))
        assertFalse(PanoramaKeyPolicy.isScrollWheelPressKey(KeyEvent.KEYCODE_DPAD_CENTER))
        assertTrue(
            PanoramaKeyPolicy.isDefaultTransparentShortcut(
                deviceName = "simulate-keys",
                keyCode = 293,
                hasMapping = false
            )
        )
        assertFalse(
            PanoramaKeyPolicy.isDefaultTransparentShortcut(
                deviceName = "simulate-keys",
                keyCode = 293,
                hasMapping = true
            )
        )
        assertTrue(
            PanoramaKeyPolicy.isTransparentShortcutMatch(
                storedDeviceName = "simulate-keys",
                storedKeyCode = 293,
                eventDeviceName = "simulate-keys",
                eventKeyCode = 293
            )
        )
    }

    @Test
    fun transparentToolbarExpandArrowsAreRecognized() {
        assertTrue(PanoramaKeyPolicy.isTransparentExpandViewId("com.byd.avc:id/hc_button_arrow2"))
        assertTrue(PanoramaKeyPolicy.isTransparentExpandViewId("hc_button_arrow1"))
        assertFalse(PanoramaKeyPolicy.isTransparentExpandViewId("com.byd.avc:id/hc_button_arrow3"))
        assertFalse(PanoramaKeyPolicy.isTransparentExpandViewId("com.byd.avc:id/hc_transparent_button"))
        assertFalse(PanoramaKeyPolicy.isTransparentExpandViewId(null))
    }

}
