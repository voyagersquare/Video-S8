package com.voyagersquare.videos8.gl

/**
 * Drift-free film-gate cadence scheduler for 18 FPS and 24 FPS Super 8 capture.
 *
 * Unlike naive `now - lastTick >= interval` gating (which drops every second frame of a 30 fps
 * camera down to 15 fps and causes video duration to fall ~10s behind audio!), this uses a
 * fixed target-grid accumulator with nearest-frame tolerance so:
 * - A 30 fps camera emits an average of ~18.0 fps in 18 FPS mode and ~24.0 fps in 24 FPS mode.
 * - Real-time wall-clock timestamps (`nowNs - startNs`) are always used for MediaCodec PTS,
 *   guaranteeing 100% A/V duration match even if camera FPS dips in low light.
 */
class FilmGateCadence {

    private var nextTargetNs: Long = 0L
    private var lastEmittedNs: Long = 0L
    private var lastFps: Int = -1

    fun reset() {
        nextTargetNs = 0L
        lastEmittedNs = 0L
        lastFps = -1
    }

    /**
     * Returns true when the incoming camera/decoder frame at [timestampNs] should advance
     * the Super 8 film gate for [targetFps] (18 or 24).
     */
    fun shouldEmit(timestampNs: Long, targetFps: Int): Boolean {
        val intervalNs = 1_000_000_000L / targetFps.coerceAtLeast(1)

        if (nextTargetNs == 0L || targetFps != lastFps) {
            lastFps = targetFps
            lastEmittedNs = timestampNs
            nextTargetNs = timestampNs + intervalNs
            return true
        }

        // Nearest-frame tolerance (~35% of film-frame interval, e.g. ~14.5ms at 24fps, ~19.4ms at 18fps)
        // lets a 30fps (33.3ms) camera hit true 24.0fps and 18.0fps averages instead of snapping to 15fps.
        val toleranceNs = (intervalNs * 35L) / 100L
        if (timestampNs < nextTargetNs - toleranceNs) {
            return false
        }

        // Guarantee strictly positive spacing between emitted frames
        if (timestampNs <= lastEmittedNs) {
            return false
        }
        lastEmittedNs = timestampNs

        // Advance grid in exact fixed interval steps without resetting to timestampNs (zero drift!)
        nextTargetNs += intervalNs
        if (nextTargetNs < timestampNs - intervalNs) {
            // Catch up cleanly if stream paused or dipped heavily in low light
            nextTargetNs = timestampNs + intervalNs
        }
        return true
    }
}
