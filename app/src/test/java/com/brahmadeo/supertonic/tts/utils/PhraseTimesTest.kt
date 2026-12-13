package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class PhraseTimesTest {
    private val rate = 44_100
    private val times = PhraseTimes(longArrayOf(0, 8, 48, 63, 83).map { it * rate }.toLongArray(), rate)

    @Test fun forwardJumpUsesHeardPositionAndLandsInsidePhrase() {
        val heard = times.heardSample(times.startOf(1), 25L * rate, 1f)
        assertEquals(50, times.left(heard, 1f))
        val target = times.pointAt(heard.toDouble() / rate + 30)
        assertEquals(PhraseTimes.Point(3, 63L * rate), target)
        assertEquals(PhraseTimes.Point(2, 56L * rate), times.pointAt(56.0))
    }

    @Test fun elapsedAndRemainingFollowPlaybackSpeed() {
        val heard = times.heardSample(times.startOf(1), 12L * rate, 1.5f)
        assertEquals(26L * rate, heard)
        assertEquals(38, times.left(heard, 1.5f))
        assertEquals(PhraseTimes.Point(3, 71L * rate), times.pointAt(heard.toDouble() / rate + 30 * 1.5))
    }

    @Test fun previousChapterUsesDistanceFromEndAndClampsToAudio() {
        assertEquals(PhraseTimes.Point(2, 53L * rate), times.pointAt(-30.0))
        assertEquals(PhraseTimes.Point(0, 0L), times.pointAt(-100.0))
        assertEquals(PhraseTimes.Point(3, 83L * rate - 1), times.pointAt(100.0))
    }

    @Test fun secondJumpStartsFromOffsetOfFirstJump() {
        val seek = times.pointAt(33.0)
        val heard = times.heardSample(seek.sample, 5L * rate, 1f)
        assertEquals(38L * rate, heard)
        assertEquals(PhraseTimes.Point(1, 8L * rate), times.pointAt(heard.toDouble() / rate - 30))
    }
}
