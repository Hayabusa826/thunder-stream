package com.thunderstream.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ScrubPrecisionMathTest {

    @Test
    fun verticalLiftSelectsExpectedPrecisionGears() {
        assertEquals(1.0f, ScrubPrecisionMath.precisionForLiftDp(0f), 0.0001f)
        assertEquals(1.0f, ScrubPrecisionMath.precisionForLiftDp(35f), 0.0001f)
        assertEquals(0.25f, ScrubPrecisionMath.precisionForLiftDp(40f), 0.0001f)
        assertEquals(0.08f, ScrubPrecisionMath.precisionForLiftDp(90f), 0.0001f)
    }

    @Test
    fun fineScrubbingScalesHorizontalDeltaAndClampsBounds() {
        // 100px drag on a 1000px track at 0.25x precision = +2.5% instead of +10%
        val fine = ScrubPrecisionMath.applyDeltaFraction(
            currentFraction = 0.50f,
            deltaX = 100f,
            trackWidthPx = 1000f,
            precisionFactor = 0.25f
        )
        assertEquals(0.525f, fine, 0.0001f)

        // Clamped within [0, 1]
        assertEquals(
            1.0f,
            ScrubPrecisionMath.applyDeltaFraction(0.99f, 200f, 1000f, 1.0f),
            0.0001f
        )
        assertEquals(
            0.0f,
            ScrubPrecisionMath.applyDeltaFraction(0.01f, -200f, 1000f, 1.0f),
            0.0001f
        )
    }
}
