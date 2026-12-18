package com.voyagersquare.videos8.camera

import kotlin.math.hypot

/**
 * Calibrates Camera2 zoom ratios to authentic Super 8 35mm-equivalent focal lengths
 * (35mm to 115mm on rear camera) while strictly preventing selection of the phone's
 * ultrawide lens (zoomRatio < 1.0x).
 */
object Super8FocalRange {

    const val REAR_MIN_FOCAL_MM = 35.0f
    const val REAR_MAX_FOCAL_MM = 115.0f
    const val DEFAULT_MAIN_LENS_EQ_MM = 23.0f
    private const val FULL_FRAME_DIAGONAL_MM = 43.2666f

    val CINE_PRESETS_MM = floatArrayOf(35f, 50f, 85f, 115f)

    data class Bounds(
        val baseEqMm: Float,
        val minZoomRatio: Float,
        val maxZoomRatio: Float,
        val defaultZoomRatio: Float,
        val minFocalMm: Float,
        val maxFocalMm: Float
    )

    /**
     * Estimates the 35mm full-frame equivalent focal length of the camera's 1.0x main lens
     * from Camera2 physical characteristics, falling back safely to 23mm (standard flagship
     * / Xiaomi 17T Pro main lens) if a logical multi-camera reports out-of-range dimensions.
     */
    fun estimateBase35mmEquivalent(
        focalLengthsMm: FloatArray?,
        sensorWidthMm: Float?,
        sensorHeightMm: Float?
    ): Float {
        if (focalLengthsMm == null || focalLengthsMm.isEmpty() ||
            sensorWidthMm == null || sensorHeightMm == null ||
            sensorWidthMm <= 0f || sensorHeightMm <= 0f
        ) {
            return DEFAULT_MAIN_LENS_EQ_MM
        }
        val diag = hypot(sensorWidthMm.toDouble(), sensorHeightMm.toDouble()).toFloat()
        if (diag <= 0.5f) return DEFAULT_MAIN_LENS_EQ_MM

        // Logical multi-camera may list several focal lengths; pick one whose 35mm eq falls in main-lens range
        for (fl in focalLengthsMm) {
            if (fl <= 0f) continue
            val eq = fl * (FULL_FRAME_DIAGONAL_MM / diag)
            if (eq in 21.0f..28.0f) {
                return eq
            }
        }
        return DEFAULT_MAIN_LENS_EQ_MM
    }

    /**
     * Computes locked zoom bounds. On the rear camera, strictly enforces zoomRatio >= 1.0f
     * (blocking the ultrawide lens) and maps W..T across 35mm..115mm full-frame equivalent.
     */
    fun computeBounds(
        baseEqMm: Float,
        hwMinZoom: Float,
        hwMaxZoom: Float,
        isFrontCamera: Boolean
    ): Bounds {
        val safeHwMax = hwMaxZoom.coerceAtLeast(1.0f)
        if (isFrontCamera) {
            val minZ = hwMinZoom.coerceIn(0.8f, 1.0f)
            val maxZ = safeHwMax.coerceAtMost(3.0f).coerceAtLeast(minZ)
            val defZ = 1.0f.coerceIn(minZ, maxZ)
            return Bounds(
                baseEqMm = baseEqMm,
                minZoomRatio = minZ,
                maxZoomRatio = maxZ,
                defaultZoomRatio = defZ,
                minFocalMm = minZ * baseEqMm,
                maxFocalMm = maxZ * baseEqMm
            )
        }

        // Rear camera: NEVER allow zoomRatio < 1.0 (locks out ultrawide lens) and start at 35mm
        val desiredMinZoom = maxOf(1.0f, REAR_MIN_FOCAL_MM / baseEqMm)
        val desiredMaxZoom = maxOf(desiredMinZoom, REAR_MAX_FOCAL_MM / baseEqMm)

        val minZ = desiredMinZoom.coerceAtMost(safeHwMax)
        val maxZ = desiredMaxZoom.coerceIn(minZ, safeHwMax)
        return Bounds(
            baseEqMm = baseEqMm,
            minZoomRatio = minZ,
            maxZoomRatio = maxZ,
            defaultZoomRatio = minZ, // Always start cleanly at 35mm!
            minFocalMm = minZ * baseEqMm,
            maxFocalMm = maxZ * baseEqMm
        )
    }

    fun zoomRatioToFocalMm(zoomRatio: Float, baseEqMm: Float): Float = zoomRatio * baseEqMm

    fun focalMmToZoomRatio(focalMm: Float, baseEqMm: Float): Float = focalMm / baseEqMm

    fun nextPresetFocalMm(currentFocalMm: Float, minMm: Float, maxMm: Float): Float {
        val available = CINE_PRESETS_MM.filter { it in (minMm - 1f)..(maxMm + 1f) }
        if (available.isEmpty()) return minMm
        return available.firstOrNull { it > currentFocalMm + 4f } ?: available.first()
    }
}
