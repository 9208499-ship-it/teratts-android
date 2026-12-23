package com.brahmadeo.supertonic.tts

import android.app.Application

class TeraApp : Application() {
    override fun onCreate() {
        super.onCreate()
        com.brahmadeo.supertonic.tts.utils.OldHyphens.mark(this)
    }
}
