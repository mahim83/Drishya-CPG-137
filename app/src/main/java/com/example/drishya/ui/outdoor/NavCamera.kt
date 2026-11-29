package com.example.drishya.ui.outdoor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path

/**
 * Camera and puck behaviour for the outdoor map, modelled on Google Maps' walking
 * navigation. [zoomFor] is pure (NavCameraTest); [puckBitmap] draws the heading arrow.
 */
object NavCamera {

    /** Neighbourhood view when no route is running. */
    const val BROWSE_ZOOM = 16f
    /** Open road: enough of the street ahead to see the route bend. */
    const val OPEN_ROAD_ZOOM = 17f
    /** A turn within ~200 m: closer, so the junction is legible. */
    const val APPROACH_ZOOM = 17.8f
    /** At the turn: the corner itself fills the screen. */
    const val TURN_ZOOM = 18.6f

    fun zoomFor(navigating: Boolean, distanceToTurnM: Float?): Float = when {
        !navigating -> BROWSE_ZOOM
        distanceToTurnM == null || distanceToTurnM <= 0f -> OPEN_ROAD_ZOOM
        distanceToTurnM <= 60f -> TURN_ZOOM
        distanceToTurnM <= 200f -> APPROACH_ZOOM
        else -> OPEN_ROAD_ZOOM
    }

    /**
     * The navigation "puck": a blue disc with a white border and a white arrow pointing up.
     * Drawn as a flat marker rotated to the walker's heading, so on the heading-up map it
     * points the way they face — the blue arrow Google Maps shows in navigation.
     */
    fun puckBitmap(sizePx: Int): Bitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val r = sizePx / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        paint.color = 0x33000000 // soft shadow
        c.drawCircle(r, r * 1.04f, r * 0.96f, paint)
        paint.color = 0xFFFFFFFF.toInt()
        c.drawCircle(r, r, r * 0.92f, paint)
        paint.color = 0xFF1A73E8.toInt() // Google blue
        c.drawCircle(r, r, r * 0.76f, paint)

        paint.color = 0xFFFFFFFF.toInt()
        val arrow = Path().apply {
            moveTo(r, r * 0.38f)
            lineTo(r * 1.42f, r * 1.42f)
            lineTo(r, r * 1.18f)
            lineTo(r * 0.58f, r * 1.42f)
            close()
        }
        c.drawPath(arrow, paint)
        return bmp
    }
}
