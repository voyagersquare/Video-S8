package com.voyagersquare.videos8.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Super8FocalRangeTest {

    @Test
    fun rearCameraBlocksUltrawideAndMapsExact35mmTo115mm() {
        // Xiaomi 17T Pro-style logical camera: hwMin=0.6x (ultrawide), hwMax=10x, main lens=23mm
        val bounds = Super8FocalRange.computeBounds(
            baseEqMm = 23.0f,
            hwMinZoom = 0.6f,
            hwMaxZoom = 10.0f,
            isFrontCamera = false
        )
        // Ultrawide (< 1.0x) is strictly forbidden!
        assertTrue("Min zoom (${bounds.minZoomRatio}) must be >= 1.0x to block ultrawide", bounds.minZoomRatio >= 1.0f)
        // Starts cleanly at 35mm equivalent and ends at 115mm equivalent
        assertEquals(35.0f, bounds.minFocalMm, 0.2f)
        assertEquals(115.0f, bounds.maxFocalMm, 0.2f)
        assertEquals(bounds.minZoomRatio, bounds.defaultZoomRatio, 1e-4f)
    }

    @Test
    fun physicalSensorCalculationResolvesMainLensWithinRange() {
        // 6.1mm focal length on ~11.5mm sensor diagonal -> ~23mm 35mm-equivalent
        val eq = Super8FocalRange.estimateBase35mmEquivalent(
            focalLengthsMm = floatArrayOf(6.1f),
            sensorWidthMm = 9.2f,
            sensorHeightMm = 6.9f
        )
        assertEquals(22.95f, eq, 0.25f)
    }

    @Test
    fun cinemaFocalPresetsCycleCleanlyFrom35To115() {
        assertEquals(50f, Super8FocalRange.nextPresetFocalMm(35f, 35f, 115f), 0.1f)
        assertEquals(85f, Super8FocalRange.nextPresetFocalMm(50f, 35f, 115f), 0.1f)
        assertEquals(115f, Super8FocalRange.nextPresetFocalMm(85f, 35f, 115f), 0.1f)
        assertEquals(35f, Super8FocalRange.nextPresetFocalMm(115f, 35f, 115f), 0.1f)
    }
}
