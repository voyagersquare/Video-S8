package com.voyagersquare.videos8.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraUvTransformTest {

    @Test
    fun landscapeBackCamera43MatchesFullSensorWithoutCrop() {
        // Rear camera sensorOrientation=90, held in landscape (displayRotation=90) -> rotCw = 0
        val mat = CameraUvTransform.buildCenterCropMatrix(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientation = 90,
            displayRotationDegrees = 90,
            isFrontCamera = false
        )
        val (u0, v0) = CameraUvTransform.mapUv(mat, 0f, 0f)
        val (u1, v1) = CameraUvTransform.mapUv(mat, 1f, 1f)
        assertEquals(0f, u0, 1e-4f)
        assertEquals(0f, v0, 1e-4f)
        assertEquals(1f, u1, 1e-4f)
        assertEquals(1f, v1, 1e-4f)
    }

    @Test
    fun portraitBackCamera43RotatesAndCenterCropsWithSquarePixels() {
        // Rear camera sensorOrientation=90, upright portrait (displayRotation=0) -> rotCw = 90
        val mat = CameraUvTransform.buildCenterCropMatrix(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientation = 90,
            displayRotationDegrees = 0,
            isFrontCamera = false
        )
        // Center stays fixed at (0.5, 0.5)
        val (cu, cv) = CameraUvTransform.mapUv(mat, 0.5f, 0.5f)
        assertEquals(0.5f, cu, 1e-4f)
        assertEquals(0.5f, cv, 1e-4f)

        // Left -> Right across output 4:3 spans full sensor height (v: 0 -> 1)
        val (lu, lv) = CameraUvTransform.mapUv(mat, 0f, 0.5f)
        val (ru, rv) = CameraUvTransform.mapUv(mat, 1f, 0.5f)
        assertEquals(0.5f, lu, 1e-4f)
        assertEquals(0.0f, lv, 1e-4f)
        assertEquals(0.5f, ru, 1e-4f)
        assertEquals(1.0f, rv, 1e-4f)

        // Bottom -> Top spans 9/16 (0.5625) of sensor width so pixels are 1:1 square
        val (bu, bv) = CameraUvTransform.mapUv(mat, 0.5f, 0f)
        val (tu, tv) = CameraUvTransform.mapUv(mat, 0.5f, 1f)
        assertEquals(0.5f, bv, 1e-4f)
        assertEquals(0.5f, tv, 1e-4f)
        assertEquals(0.5625f, bu - tu, 1e-4f)
        assertTrue("Top of screen must sample near left edge of 90-deg sensor", tu < bu)
    }

    @Test
    fun frontCameraMirrorsHorizontally() {
        val mat = CameraUvTransform.buildCenterCropMatrix(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientation = 270,
            displayRotationDegrees = 90,
            isFrontCamera = true
        )
        val (lu, _) = CameraUvTransform.mapUv(mat, 0f, 0.5f)
        val (ru, _) = CameraUvTransform.mapUv(mat, 1f, 0.5f)
        assertEquals(1f, lu, 1e-4f)
        assertEquals(0f, ru, 1e-4f)
    }
}
