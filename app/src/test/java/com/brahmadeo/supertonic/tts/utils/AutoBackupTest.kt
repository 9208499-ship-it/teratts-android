package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.*
import org.junit.Test

class AutoBackupTest {
    private val now = 1_800_000_000_000L

    @Test fun onceADayAtMost() {
        assertTrue(AutoBackup.due(0L, now))
        assertFalse(AutoBackup.due(now - 60_000L, now))
        assertFalse(AutoBackup.due(now - AutoBackup.EVERY_MS + 1, now))
        assertTrue(AutoBackup.due(now - AutoBackup.EVERY_MS, now))
        // the clock was set back: copies go on
        assertTrue(AutoBackup.due(now + 60_000L, now))
    }

    @Test fun onlyTheTimeMadeDoesNotCount() {
        val a = "{\n \"made\": 1700000000000,\n \"quotes\": [1]\n}"
        assertEquals(AutoBackup.fingerprint(a), AutoBackup.fingerprint(a.replace("1700000000000", "1800000000000")))
        assertNotEquals(AutoBackup.fingerprint(a), AutoBackup.fingerprint(a.replace("[1]", "[2]")))
    }

    @Test fun laterNamesSortLater() {
        assertTrue(AutoBackup.nameFor(now) < AutoBackup.nameFor(now + 86_400_000L))
        assertTrue(AutoBackup.nameFor(now).matches(Regex("""TeraTTS-авто-\d{4}-\d\d-\d\d-\d{4}\.json""")))
    }

    @Test fun updaterTakes35Over34Beta() {
        assertTrue(Updater.newer("3.5", "3.4"))
        assertFalse(Updater.newer("3.5", "3.5"))
    }
}
