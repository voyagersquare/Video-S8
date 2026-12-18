package com.voyagersquare.videos8.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FilmStockTest {

    @Test
    fun allThreeCalibratedStocksHaveValidPhysicalRanges() {
        assertEquals(3, FilmStock.entries.size)
        for (stock in FilmStock.entries) {
            assertTrue("${stock.name} blackFloor must be < whiteCeiling", stock.blackFloor < stock.whiteCeiling)
            assertTrue("${stock.name} grainCellScale must be > 1px for clumped dye clouds", stock.grainCellScale > 1.2f)
            assertTrue("${stock.name} defaults in [0,1]", stock.defaultGrain in 0f..1f)
            assertTrue("${stock.name} softness in [0,1]", stock.defaultSoftness in 0f..1f)
            assertTrue("${stock.name} halation in [0,1]", stock.defaultHalation in 0f..1f)
        }
    }

    @Test
    fun frameRateIntervalsMatchAuthenticSuper8Cadence() {
        assertEquals(55_555_555L, FrameRateMode.FPS_18.frameIntervalNs)
        assertEquals(41_666_666L, FrameRateMode.FPS_24.frameIntervalNs)
    }
}
