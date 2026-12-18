package com.voyagersquare.videos8.gl

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Computes an exact aspect-preserving UV transform matrix (4x4 column-major)
 * that maps output 4:3 normalized UV coordinates [0..1] x [0..1] into the
 * Camera2 SurfaceTexture normalized coordinate space, accounting for:
 * - Whether SurfaceTexture.getTransformMatrix(stMatrix) ALREADY applies the
 *   Camera2 HAL 90/270-degree sensor orientation transform (standard on modern
 *   Android 13-17 / Xiaomi HyperOS Camera2 HALs) vs. classic Y-flip-only stMatrix
 * - Current display rotation (0, 90, 180, 270)
 * - Front-camera horizontal mirroring (without double-mirroring if HAL already flipped)
 * - Center-cropping to exact 4:3 with 1:1 square pixels
 */
object CameraUvTransform {

    const val TARGET_ASPECT = 4.0f / 3.0f

    /**
     * Standard OpenGL Y-flip-only stMatrix (no 90/270 rotation baked in).
     */
    val DEFAULT_Y_FLIP_ST_MATRIX = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, -1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 1f, 0f, 1f
    )

    /**
     * Returns true when SurfaceTexture's transform matrix already contains a 90/270-degree
     * axis swap (off-diagonal entries dominate the upper-left 2x2 block).
     */
    fun isStMatrixRotated90(stMatrix: FloatArray?): Boolean {
        if (stMatrix == null || stMatrix.size < 6) return false
        val diag = abs(stMatrix[0]) + abs(stMatrix[5])
        val offDiag = abs(stMatrix[1]) + abs(stMatrix[4])
        return offDiag > diag
    }

    /**
     * Standard SurfaceTexture Y-flip + pure rotation has 2x2 determinant < 0.
     * If the Camera2 HAL also baked in a horizontal mirror (e.g. front camera),
     * determinant flips to > 0.
     */
    fun isStMatrixMirrored(stMatrix: FloatArray?): Boolean {
        if (stMatrix == null || stMatrix.size < 6) return false
        val det = stMatrix[0] * stMatrix[5] - stMatrix[1] * stMatrix[4]
        return det > 0f
    }

    /**
     * Returns the clockwise image rotation in degrees (0, 90, 180, 270) required
     * to make a raw unrotated camera sensor buffer upright for the given display rotation.
     */
    fun computeClockwiseImageRotation(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontCamera: Boolean
    ): Int {
        val raw = if (isFrontCamera) {
            (sensorOrientation + displayRotationDegrees) % 360
        } else {
            (sensorOrientation - displayRotationDegrees + 360) % 360
        }
        return ((raw % 360) + 360) % 360
    }

    /**
     * Builds a 4x4 column-major matrix M such that:
     *   sensorUv = M * vec4(outU, outV, 0.0, 1.0)
     *   finalUv  = uStMatrix * sensorUv
     * maps output 4:3 OpenGL UV (0,0 = bottom-left, 1,1 = top-right) cleanly
     * into upright 4:3 camera pixels without stretching or double-rotation.
     */
    fun buildCenterCropMatrix(
        bufferWidth: Int,
        bufferHeight: Int,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontCamera: Boolean,
        outputAspect: Float = TARGET_ASPECT,
        stMatrix: FloatArray? = null
    ): FloatArray {
        require(bufferWidth > 0 && bufferHeight > 0) { "Invalid camera buffer dimensions" }

        val halAlreadyRotated90 = isStMatrixRotated90(stMatrix)
        val halAlreadyMirrored = isStMatrixMirrored(stMatrix)

        val rotCw = if (halAlreadyRotated90) {
            // SurfaceTexture stMatrix ALREADY rotated the landscape sensor into upright
            // portrait orientation (displayRotation = 0). Only compensate if display rotated.
            ((-displayRotationDegrees) % 360 + 360) % 360
        } else {
            computeClockwiseImageRotation(
                sensorOrientation = sensorOrientation,
                displayRotationDegrees = displayRotationDegrees,
                isFrontCamera = isFrontCamera
            )
        }

        // Effective upright aspect ratio of the image after both stMatrix and rotCw
        val totalAxisSwap = halAlreadyRotated90 xor (rotCw == 90 || rotCw == 270)
        val uprightAspect = if (totalAxisSwap) {
            bufferHeight.toFloat() / bufferWidth.toFloat()
        } else {
            bufferWidth.toFloat() / bufferHeight.toFloat()
        }

        // Center-crop scale factors in upright output space for exact 1:1 square pixels
        val scaleX: Float
        val scaleY: Float
        if (uprightAspect >= outputAspect) {
            scaleX = outputAspect / uprightAspect
            scaleY = 1.0f
        } else {
            scaleX = 1.0f
            scaleY = uprightAspect / outputAspect
        }

        val needMirrorX = isFrontCamera xor halAlreadyMirrored
        val mirrorX = if (needMirrorX) -1.0f else 1.0f

        // Rotating the displayed image clockwise by rotCw corresponds to rotating
        // the UV lookup vector counter-clockwise by rotCw around (0.5, 0.5).
        val rad = Math.toRadians(rotCw.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()

        val sx = mirrorX * scaleX
        val sy = scaleY

        val m00 = c * sx
        val m01 = -s * sy
        val m10 = s * sx
        val m11 = c * sy

        val tx = 0.5f - 0.5f * m00 - 0.5f * m01
        val ty = 0.5f - 0.5f * m10 - 0.5f * m11

        // Column-major 4x4 matrix for OpenGL ES
        return floatArrayOf(
            m00, m10, 0f, 0f,
            m01, m11, 0f, 0f,
            0f,  0f,  1f, 0f,
            tx,  ty,  0f, 1f
        )
    }

    /**
     * Multiplies a 4x4 column-major matrix by a 2D UV coordinate (z=0, w=1).
     */
    fun mapUv(matrix: FloatArray, u: Float, v: Float): Pair<Float, Float> {
        val outU = matrix[0] * u + matrix[4] * v + matrix[12]
        val outV = matrix[1] * u + matrix[5] * v + matrix[13]
        return outU to outV
    }
}
