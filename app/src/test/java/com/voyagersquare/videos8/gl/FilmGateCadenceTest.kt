package com.voyagersquare.videos8.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FilmGateCadenceTest {

    @Test
    fun thirtyFpsCameraHitsTrue18FpsAnd24FpsWithoutDurationDrift() {
        val durationSec = 60
        val camIntervalNs = 1_000_000_000L / 30L // 33.33ms

        for (targetFps in listOf(18, 24)) {
            val cadence = FilmGateCadence()
            var emitted = 0
            var startNs = -1L
            var lastPtsNs = 0L

            val totalCamFrames = durationSec * 30
            for (i in 0 until totalCamFrames) {
                val nowNs = i * camIntervalNs
                if (cadence.shouldEmit(nowNs, targetFps)) {
                    if (startNs < 0L) startNs = nowNs
                    lastPtsNs = nowNs - startNs
                    emitted++
                }
            }

            val avgFps = emitted.toDouble() / durationSec.toDouble()
            val videoDurationSec = lastPtsNs / 1_000_000_000.0

            // Must match real-time 60s duration within 0.1s (never 10s short!)
            assertEquals("Video duration at ${targetFps}fps must match 60s real time", 60.0, videoDurationSec, 0.12)
            // Must achieve true ~18 fps or ~24 fps average rather than snapping down to 15 fps
            assertTrue("Avg FPS ($avgFps) should be close to $targetFps", kotlin.math.abs(avgFps - targetFps) <= 1.2)
        }
    }

    @Test
    fun lowLightSlowCameraStillMatchesRealTimeDuration() {
        val cadence = FilmGateCadence()
        val durationSec = 30
        val lowLightIntervalNs = 1_000_000_000L / 15L // 15fps camera in dark room
        var startNs = -1L
        var lastPtsNs = 0L

        for (i in 0 until durationSec * 15) {
            val nowNs = i * lowLightIntervalNs
            if (cadence.shouldEmit(nowNs, 24)) {
                if (startNs < 0L) startNs = nowNs
                lastPtsNs = nowNs - startNs
            }
        }
        val videoDurationSec = lastPtsNs / 1_000_000_000.0
        assertEquals("Even at 15fps camera, video wall-clock duration must match 30s audio", 30.0, videoDurationSec, 0.15)
    }
}
