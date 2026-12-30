package com.brahmadeo.supertonic.tts.utils

import com.brahmadeo.supertonic.tts.utils.HeadsetKeys.Act
import org.junit.Assert.assertEquals
import org.junit.Test

class HeadsetKeysTest {
    @Test fun playWhileReadingPauses() = assertEquals(Act.PAUSE, HeadsetKeys().play(true, 0, 100_000))

    @Test fun playOnPauseGoesOn() {
        val k = HeadsetKeys()
        assertEquals(Act.PASS, k.play(false, 0, 100_000))
        assertEquals(Act.PAUSE, k.play(true, 0, 102_000))
        assertEquals(Act.PASS, k.play(false, 0, 104_000))
    }

    @Test fun theSameTapSentTwice() {
        val k = HeadsetKeys()
        assertEquals(Act.PAUSE, k.play(true, 0, 100_000))
        assertEquals(Act.IGNORE, k.play(false, 0, 100_200))
        assertEquals(Act.PASS, k.play(false, 0, 101_000))
    }

    @Test fun playSentOnConnectingDoesNotPause() {
        val k = HeadsetKeys()
        k.connected(100_000)
        assertEquals(Act.IGNORE, k.play(true, 0, 102_000))
        assertEquals(Act.PAUSE, k.play(true, 0, 106_000))
        k.connected(200_000)
        assertEquals(Act.PASS, k.play(false, 0, 201_000))
    }

    @Test fun heldKeyDoesNotStartAgain() {
        val k = HeadsetKeys()
        assertEquals(Act.PAUSE, k.play(true, 0, 100_000))
        assertEquals(Act.IGNORE, k.play(false, 3, 101_500))
    }
}
