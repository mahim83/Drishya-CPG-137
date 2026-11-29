package com.example.drishya.ui.outdoor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How close the map sits, Google-Maps style: in tight at a turn, wider on open road. */
class NavCameraTest {

    @Test
    fun `the map closes in as a turn approaches`() {
        val far = NavCamera.zoomFor(navigating = true, distanceToTurnM = 500f)
        val coming = NavCamera.zoomFor(navigating = true, distanceToTurnM = 150f)
        val atTurn = NavCamera.zoomFor(navigating = true, distanceToTurnM = 30f)
        assertTrue("far $far < coming $coming", far < coming)
        assertTrue("coming $coming < at turn $atTurn", coming < atTurn)
    }

    @Test
    fun `with no turns left it stays at the open-road zoom`() {
        assertEquals(
            NavCamera.zoomFor(navigating = true, distanceToTurnM = 500f),
            NavCamera.zoomFor(navigating = true, distanceToTurnM = null)
        )
    }

    @Test
    fun `browsing without a route shows more of the neighbourhood`() {
        assertTrue(
            NavCamera.zoomFor(navigating = false, distanceToTurnM = null) <
                NavCamera.zoomFor(navigating = true, distanceToTurnM = null)
        )
    }
}
