package com.voyagersquare.videos8.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraUvTransformTest {

    @Test
    fun landscapeBackCamera43MatchesFullSensorWithoutCropWhenStMatrixUnrotated() {
        val mat = CameraUvTransform.buildCenterCropMatrix(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientation = 90,
            displayRotationDegrees = 90,
            isFrontCamera = false,
            stMatrix = CameraUvTransform.DEFAULT_Y_FLIP_ST_MATRIX
        )
        val (u0, v0) = CameraUvTransform.mapUv(mat, 0f, 0f)
        val (u1, v1) = CameraUvTransform.mapUv(mat, 1f, 1f)
        assertEquals(0f, u0, 1e-4f)
        assertEquals(0f, v0, 1e-4f)
        assertEquals(1f, u1, 1e-4f)
        assertEquals(1f, v1, 1e-4f)
    }

    @Test
    fun portraitBackCamera43RotatesWhenStMatrixIsOnlyYFlip() {
        val mat = CameraUvTransform.buildCenterCropMatrix(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientation = 90,
            displayRotationDegrees = 0,
            isFrontCamera = false,
            stMatrix = CameraUvTransform.DEFAULT_Y_FLIP_ST_MATRIX
        )
        val (cu, cv) = CameraUvTransform.mapUv(mat, 0.5f, 0.5f)
        assertEquals(0.5f, cu, 1e-4f)
        assertEquals(0.5f, cv, 1e-4f)

        val (lu, lv) = CameraUvTransform.mapUv(mat, 0f, 0.5f)
        val (ru, rv) = CameraUvTransform.mapUv(mat, 1f, 0.5f)
        assertEquals(0.5f, lu, 1e-4f)
        assertEquals(0.0f, lv, 1e-4f)
        assertEquals(0.5f, ru, 1e-4f)
        assertEquals(1.0f, rv, 1e-4f)

        val (bu, _) = CameraUvTransform.mapUv(mat, 0.5f, 0f)
        val (tu, _) = CameraUvTransform.mapUv(mat, 0.5f, 1f)
        assertEquals(0.5625f, bu - tu, 1e-4f)
        assertTrue("Top of screen must sample near left edge of 90-deg sensor", tu < bu)
    }

    @Test
    fun portraitBackCameraDoesNotDoubleRotateWhenHalStMatrixAlreadyRotated90() {
        // Android 13-17 / Xiaomi Camera2 HAL stMatrix already rotates 90 deg (off-diagonal dominant, det = -1)
        val halRotatedStMatrix = floatArrayOf(
            0f, -1f, 0f, 0f,
            -1f, 0f, 0f, 0f,
            0f,  0f, 1f, 0f,
            1f,  1f, 0f, 1f
        )
        assertTrue(CameraUvTransform.isStMatrixRotated90(halRotatedStMatrix))
        assertFalse(CameraUvTransform.isStMatrixMirrored(halRotatedStMatrix))

        val mat = CameraUvTransform.buildCenterCropMatrix(
            bufferWidth = 1920,
            bufferHeight = 1440,
            sensorOrientation = 90,
            displayRotationDegrees = 0,
            isFrontCamera = false,
            stMatrix = halRotatedStMatrix
        )
        // Must stay upright (no extra 90 deg rotation!):
        // Left->Right spans full upright width u=[0..1], Bottom->Top center-crops v to 9/16 (0.5625)
        val (lu, lv) = CameraUvTransform.mapUv(mat, 0f, 0.5f)
        val (ru, rv) = CameraUvTransform.mapUv(mat, 1f, 0.5f)
        assertEquals(0f, lu, 1e-4f)
        assertEquals(0.5f, lv, 1e-4f)
        assertEquals(1f, ru, 1e-4f)
        assertEquals(0.5f, rv, 1e-4f)

        val (bu, bv) = CameraUvTransform.mapUv(mat, 0.5f, 0f)
        val (tu, tv) = CameraUvTransform.mapUv(mat, 0.5f, 1f)
        assertEquals(0.5f, bu, 1e-4f)
        assertEquals(0.5f, tu, 1e-4f)
        assertEquals(0.5625f, tv - bv, 1e-4f)
        assertTrue("Top must stay above bottom (upright)", tv > bv)
    }

    @Test
    fun frontCameraMirrorsOnlyIfHalDidNotAlreadyMirror() {
        val unmirroredSt = floatArrayOf(
            0f, -1f, 0f, 0f,
            -1f, 0f, 0f, 0f,
            0f,  0f, 1f, 0f,
            1f,  1f, 0f, 1f
        )
        val mat1 = CameraUvTransform.buildCenterCropMatrix(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientation = 270,
            displayRotationDegrees = 0,
            isFrontCamera = true,
            stMatrix = unmirroredSt
        )
        val (lu1, _) = CameraUvTransform.mapUv(mat1, 0f, 0.5f)
        val (ru1, _) = CameraUvTransform.mapUv(mat1, 1f, 0.5f)
        assertEquals(1f, lu1, 1e-4f)
        assertEquals(0f, ru1, 1e-4f)

        // If HAL already baked in FLIP_H (det = +1), do not double-mirror
        val halMirroredSt = floatArrayOf(
            0f, 1f, 0f, 0f,
            -1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            1f, 0f, 0f, 1f
        )
        assertTrue(CameraUvTransform.isStMatrixMirrored(halMirroredSt))
        val mat2 = CameraUvTransform.buildCenterCropMatrix(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientation = 270,
            displayRotationDegrees = 0,
            isFrontCamera = true,
            stMatrix = halMirroredSt
        )
        val (lu2, _) = CameraUvTransform.mapUv(mat2, 0f, 0.5f)
        val (ru2, _) = CameraUvTransform.mapUv(mat2, 1f, 0.5f)
        assertEquals(0f, lu2, 1e-4f)
        assertEquals(1f, ru2, 1e-4f)
    }

    @Test
    fun landscapeBackCameraUsesFullSensorWhenHalStMatrixAlreadyRotated90() {
        val halRotatedStMatrix = floatArrayOf(
            0f, -1f, 0f, 0f,
            -1f, 0f, 0f, 0f,
            0f,  0f, 1f, 0f,
            1f,  1f, 0f, 1f
        )
        // Rotated 90 deg CCW to standard landscape (displayRotation = 90)
        val mat = CameraUvTransform.buildCenterCropMatrix(
            bufferWidth = 1920,
            bufferHeight = 1440,
            sensorOrientation = 90,
            displayRotationDegrees = 90,
            isFrontCamera = false,
            stMatrix = halRotatedStMatrix
        )
        // Full 4:3 sensor spans [0..1] along both axes with zero crop!
        val (lu, lv) = CameraUvTransform.mapUv(mat, 0f, 0.5f)
        val (ru, rv) = CameraUvTransform.mapUv(mat, 1f, 0.5f)
        val (tu, tv) = CameraUvTransform.mapUv(mat, 0.5f, 1f)
        val (bu, bv) = CameraUvTransform.mapUv(mat, 0.5f, 0f)
        assertEquals(0.5f, lu, 1e-4f)
        assertEquals(1.0f, lv, 1e-4f)
        assertEquals(0.5f, ru, 1e-4f)
        assertEquals(0.0f, rv, 1e-4f)
        assertEquals(1.0f, tu, 1e-4f)
        assertEquals(0.5f, tv, 1e-4f)
        assertEquals(0.0f, bu, 1e-4f)
        assertEquals(0.5f, bv, 1e-4f)
    }
}
