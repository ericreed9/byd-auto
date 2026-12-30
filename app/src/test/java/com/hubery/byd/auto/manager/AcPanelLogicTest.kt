package com.hubery.byd.auto.manager

import com.hubery.byd.auto.sdk.BYDAutoAcDevice
import org.junit.Assert.assertEquals
import org.junit.Test

class AcPanelLogicTest {

    @Test
    fun `decode and encode roundtrip all 7 wind modes`() {
        for (mode in 1..7) {
            val decoded = AcPanelLogic.decodeWindMode(mode)
            assertEquals("Roundtrip failed for mode=$mode", mode, AcPanelLogic.encodeWindMode(decoded))
        }
    }

    @Test
    fun `toggleFrontWindDirection toggles bits and refuses turning off last direction`() {
        assertEquals(
            BYDAutoAcDevice.AC_WINDMODE_FACEFOOT,
            AcPanelLogic.toggleFrontWindDirection(BYDAutoAcDevice.AC_WINDMODE_FACE, WindDirectionPart.FOOT)
        )
        assertEquals(
            BYDAutoAcDevice.AC_WINDMODE_FACEFOOTDEFROST,
            AcPanelLogic.toggleFrontWindDirection(BYDAutoAcDevice.AC_WINDMODE_FACEFOOT, WindDirectionPart.DEFROST)
        )
        assertEquals(
            BYDAutoAcDevice.AC_WINDMODE_FACEDEFROST,
            AcPanelLogic.toggleFrontWindDirection(BYDAutoAcDevice.AC_WINDMODE_FACEFOOTDEFROST, WindDirectionPart.FOOT)
        )
        // Refuses to turn off last active direction
        assertEquals(
            BYDAutoAcDevice.AC_WINDMODE_FACE,
            AcPanelLogic.toggleFrontWindDirection(BYDAutoAcDevice.AC_WINDMODE_FACE, WindDirectionPart.FACE)
        )
        // Invalid initial mode activates tapped direction
        assertEquals(
            BYDAutoAcDevice.AC_WINDMODE_DEFROST,
            AcPanelLogic.toggleFrontWindDirection(-1, WindDirectionPart.DEFROST)
        )
    }

    @Test
    fun `temperature clamping stepping and formatting`() {
        assertEquals(17, AcPanelLogic.clampTemp(10))
        assertEquals(33, AcPanelLogic.clampTemp(40))
        assertEquals(25, AcPanelLogic.stepTemp(24, 1))
        assertEquals(24, AcPanelLogic.stepTemp(-1, 1, fallback = 23))
        assertEquals(17, AcPanelLogic.stepTemp(17, -1))
        assertEquals(33, AcPanelLogic.stepTemp(33, 1))

        assertEquals("--", AcPanelLogic.formatTempMain(-1))
        assertEquals("LO", AcPanelLogic.formatTempMain(17))
        assertEquals("HI", AcPanelLogic.formatTempMain(33))
        assertEquals("26", AcPanelLogic.formatTempMain(26))

        assertEquals("27", AcPanelLogic.formatTempNeighbor(26, 1))
        assertEquals("25", AcPanelLogic.formatTempNeighbor(26, -1))
        assertEquals("LO", AcPanelLogic.formatTempNeighbor(18, -1))
        assertEquals("HI", AcPanelLogic.formatTempNeighbor(32, 1))
        assertEquals("", AcPanelLogic.formatTempNeighbor(17, -1))
        assertEquals("", AcPanelLogic.formatTempNeighbor(33, 1))
        assertEquals("", AcPanelLogic.formatTempNeighbor(-1, 1))
    }

    @Test
    fun `front wind level is clamped to 1 through 7`() {
        assertEquals(1, AcPanelLogic.clampWindLevel(0))
        assertEquals(1, AcPanelLogic.clampWindLevel(-3))
        assertEquals(4, AcPanelLogic.clampWindLevel(4))
        assertEquals(7, AcPanelLogic.clampWindLevel(7))
        assertEquals(7, AcPanelLogic.clampWindLevel(9))
    }

    @Test
    fun `auto hide delay is 5 seconds`() {
        assertEquals(5_000L, AcPanelLogic.AUTO_HIDE_DELAY_MS)
    }

    @Test
    fun `computeCardLayoutPx keeps compact card close above navigation`() {
        val layout = AcPanelLogic.computeCardLayoutPx(
            rootWidth = 1920,
            rootHeight = 720,
            navBarTopInRoot = 648,
            topGapPx = 14,
            bottomGapPx = 10
        )
        assertEquals(1459, layout.width)
        assertEquals(604, layout.height)
        assertEquals(34, layout.topMargin)

        val constrained = AcPanelLogic.computeCardLayoutPx(
            rootWidth = 1000,
            rootHeight = 400,
            navBarTopInRoot = 200,
            topGapPx = 14,
            bottomGapPx = 10
        )
        assertEquals(760, constrained.width)
        assertEquals(176, constrained.height)
        assertEquals(14, constrained.topMargin)
    }

    @Test
    fun `computeCardBottomMarginPx avoids double margin and handles immersive overlap`() {
        val gap = 30
        val navHeight = 180

        // Standard mode: WindowManager already excludes nav bar so overlay bottom == nav bar top
        assertEquals(
            gap,
            AcPanelLogic.computeCardBottomMarginPx(
                overlayBottomY = 1020,
                navBarTopY = 1020,
                navBarHeightPx = navHeight,
                gapPx = gap
            )
        )

        // Overlay ends above nav bar
        assertEquals(
            gap,
            AcPanelLogic.computeCardBottomMarginPx(
                overlayBottomY = 1000,
                navBarTopY = 1020,
                navBarHeightPx = navHeight,
                gapPx = gap
            )
        )

        // Immersive mode: overlay extends behind nav bar (partial overlap)
        assertEquals(
            90 + gap,
            AcPanelLogic.computeCardBottomMarginPx(
                overlayBottomY = 1110,
                navBarTopY = 1020,
                navBarHeightPx = navHeight,
                gapPx = gap
            )
        )

        // Immersive mode: overlap larger than navHeight is clamped to navHeight
        assertEquals(
            navHeight + gap,
            AcPanelLogic.computeCardBottomMarginPx(
                overlayBottomY = 1280,
                navBarTopY = 1020,
                navBarHeightPx = navHeight,
                gapPx = gap
            )
        )

        // Nav bar hidden / not attached
        assertEquals(
            gap,
            AcPanelLogic.computeCardBottomMarginPx(
                overlayBottomY = 1200,
                navBarTopY = null,
                navBarHeightPx = 0,
                gapPx = gap
            )
        )
    }
}
