package com.voyagersquare.videos8.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class Super8MotorSoundPlayerTest {

    @Test
    fun synthesizedMotorLoopsAt18And24FpsAreNonZeroAndClean() {
        val player = Super8MotorSoundPlayer()
        for (fps in listOf(18, 24)) {
            val pcm = player.synthesizeMotorLoop(fps)
            assertEquals(44100 * 2, pcm.size)
            var peak = 0
            for (s in pcm) {
                val a = abs(s.toInt())
                if (a > peak) peak = a
            }
            assertTrue("Motor sound at ${fps}fps should be audible (peak=$peak)", peak > 3000)
            assertTrue("Motor sound at ${fps}fps should not clip (peak=$peak)", peak < 32700)
        }
    }
}
