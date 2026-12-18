package com.voyagersquare.videos8.gl

import kotlin.math.cos
import kotlin.math.sin

/**
 * Computes an exact aspect-preserving UV transform matrix (4x4 column-major)
 * that maps output 4:3 normalized UV coordinates [0..1] x [0..1] into the
 * Camera2 SurfaceTexture normalized coordinate space, accounting for:
 * - Sensor orientation (typically 90 deg back, 270 deg front)
 * - Current display rotation (0, 90, 180, 270)
 * - Front-camera horizontal mirroring
 * - Center-cropping to exact 4:3 without stretching or squashing
 */
object CameraUvTransform {

    const val TARGET_ASPECT = 4.0f / 3.0f

    /**
     * Returns the clockwise image rotation in degrees (0, 90, 180, 270) required
     * to make the raw camera sensor buffer upright for the given display rotation.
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
     * maps output 4:3 OpenGL UV (0,0 = bottom-left, 1,1 = top-right) to
     * SurfaceTexture pre-STMatrix UV coordinates (0,0 = bottom-left, 1,1 = top-right).
     */
    fun buildCenterCropMatrix(
        bufferWidth: Int,
        bufferHeight: Int,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        isFrontCamera: Boolean,
        outputAspect: Float = TARGET_ASPECT
    ): FloatArray {
        require(bufferWidth > 0 && bufferHeight > 0) { "Invalid camera buffer dimensions" }
        val rotCw = computeClockwiseImageRotation(
            sensorOrientation = sensorOrientation,
            displayRotationDegrees = displayRotationDegrees,
            isFrontCamera = isFrontCamera
        )

        val swapped = (rotCw == 90 || rotCw == 270)
        // Effective upright aspect ratio of the rotated sensor image
        val rotatedAspect = if (swapped) {
            bufferHeight.toFloat() / bufferWidth.toFloat()
        } else {
            bufferWidth.toFloat() / bufferHeight.toFloat()
        }

        // Center-crop scale factors in upright output space:
        // If rotatedAspect > outputAspect (sensor wider than 4:3), crop horizontally (scaleX < 1).
        // If rotatedAspect < outputAspect (e.g. portrait sensor 3:4 vs 4:3), crop vertically (scaleY < 1).
        val scaleX: Float
        val scaleY: Float
        if (rotatedAspect >= outputAspect) {
            scaleX = outputAspect / rotatedAspect
            scaleY = 1.0f
        } else {
            scaleX = 1.0f
            scaleY = rotatedAspect / outputAspect
        }

        val mirrorX = if (isFrontCamera) -1.0f else 1.0f

        // Rotating the displayed image clockwise by rotCw corresponds to rotating
        // the UV lookup vector counter-clockwise by rotCw around (0.5, 0.5).
        val rad = Math.toRadians(rotCw.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()

        // First map outUv -> centered (x - 0.5, y - 0.5), apply mirror & crop scale,
        // then rotate CCW by rotCw, then translate back by (+0.5, +0.5):
        //   u' = 0.5 + c * (mirrorX * scaleX * (x - 0.5)) - s * (scaleY * (y - 0.5))
        //   v' = 0.5 + s * (mirrorX * scaleX * (x - 0.5)) + c * (scaleY * (y - 0.5))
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
     * Useful for unit testing exact UV mappings.
     */
    fun mapUv(matrix: FloatArray, u: Float, v: Float): Pair<Float, Float> {
        val outU = matrix[0] * u + matrix[4] * v + matrix[12]
        val outV = matrix[1] * u + matrix[5] * v + matrix[13]
        return outU to outV
    }
}
