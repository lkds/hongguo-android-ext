package com.hongguo.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvModeVrTest {
    private val quest3 = DeviceCapabilities(
        uiModeTelevision = false,
        hasLeanback = false,
        hasTelevisionFeature = false,
        hasTouchscreen = false,
        hasPcFeature = false,
        isVrHeadset = true,
    )

    private val tvBox = DeviceCapabilities(
        uiModeTelevision = false,
        hasLeanback = false,
        hasTelevisionFeature = false,
        hasTouchscreen = false,
        hasPcFeature = false,
        isVrHeadset = false,
    )

    @Test
    fun vrHeadsetWithoutTouchscreenStaysInPhonePanelModeByDefault() {
        assertFalse(quest3.isTelevision)
        assertEquals(ActivityRoute.PHONE, resolveRouteForPhoneEntry(DisplayMode.AUTO, quest3))
        assertEquals(DisplayMode.AUTO, modeForSwitchToPhone(quest3))

        assertTrue(tvBox.isTelevision)
        assertEquals(ActivityRoute.TV, resolveRouteForPhoneEntry(DisplayMode.AUTO, tvBox))
        assertEquals(DisplayMode.PHONE, modeForSwitchToPhone(tvBox))
    }
}
