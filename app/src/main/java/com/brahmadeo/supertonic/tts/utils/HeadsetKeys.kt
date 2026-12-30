package com.brahmadeo.supertonic.tts.utils

/**
 * 3.26: the headphones' «play» while the book is read. A Bluetooth headset has one tap for both and picks the
 * command by what IT thinks of the phone: believing nothing is playing, it sends «play» — the reading went on and
 * the tap seemed to do nothing. While the book is read such a «play» is taken as «pause», as people mean it.
 * Not right after the headset has connected: cars and some headsets send «play» by themselves then.
 */
class HeadsetKeys {
    enum class Act { PASS, PAUSE, IGNORE }

    private var connectedAt = Long.MIN_VALUE / 2
    private var pausedAt = Long.MIN_VALUE / 2

    @Synchronized fun connected(now: Long) { connectedAt = now }

    /** A «play» key pressed: [reading] — the voice is heard (or its first phrase is being made). */
    @Synchronized fun play(reading: Boolean, repeat: Int, now: Long): Act = when {
        // the key held down: only its first event counts
        repeat > 0 -> Act.IGNORE
        // the same tap sent twice: the second one must not start the reading again
        now - pausedAt < TWICE_MS -> Act.IGNORE
        !reading -> Act.PASS
        now - connectedAt < CONNECT_MS -> Act.IGNORE
        else -> { pausedAt = now; Act.PAUSE }
    }

    companion object {
        const val TWICE_MS = 700L
        const val CONNECT_MS = 5_000L
    }
}
