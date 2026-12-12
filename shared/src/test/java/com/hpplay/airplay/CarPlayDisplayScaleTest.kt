package com.hpplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlayDisplayScaleTest {
    @Test
    fun scalesHandshakeDisplayAtSupportedSteps() {
        val native = AirPlayDisplayConfig(widthPixels = 1080, heightPixels = 2160)

        val half = CarPlayDisplayScale.apply(native, 5)

        assertEquals(540, half.widthPixels)
        assertEquals(1080, half.heightPixels)
        assertEquals("0.5x", CarPlayDisplayScale.label(5))
    }

    @Test
    fun clampsScaleToTheUiRange() {
        assertEquals(3, CarPlayDisplayScale.sanitize(0))
        assertEquals(10, CarPlayDisplayScale.sanitize(20))
    }

    @Test
    fun alignsScaledDisplayDimensionsToEvenPixels() {
        val native = AirPlayDisplayConfig(widthPixels = 1920, heightPixels = 978)

        val scaled = CarPlayDisplayScale.apply(native, 7)

        assertEquals(1344, scaled.widthPixels)
        assertEquals(686, scaled.heightPixels)
    }

    @Test
    fun adaptiveModeAlwaysUsesTheNativeWindowScale() {
        // A stale manual value must never shrink the canvas while adaptive resolution is on.
        assertEquals(10, CarPlayDisplayScale.effectiveTenths(auto = true, tenths = 4))
        assertEquals(10, CarPlayDisplayScale.effectiveTenths(auto = true, tenths = 10))
    }

    @Test
    fun manualModeKeepsTheChosenScale() {
        assertEquals(7, CarPlayDisplayScale.effectiveTenths(auto = false, tenths = 7))
        assertEquals(3, CarPlayDisplayScale.effectiveTenths(auto = false, tenths = 0))
    }
}
