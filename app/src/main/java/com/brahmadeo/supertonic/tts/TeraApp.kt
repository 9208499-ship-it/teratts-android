package com.brahmadeo.supertonic.tts

import android.app.Activity
import android.app.Application
import android.os.Bundle

class TeraApp : Application() {
    override fun onCreate() {
        super.onCreate()
        com.brahmadeo.supertonic.tts.utils.OldHyphens.mark(this)
        // 2.07: the server voicing left unfinished when the app was closed goes on. 3.23: whichever screen the
        // app comes back with (from the recent apps it opens at the book, not at the first screen), and after
        // an hour without a connection too — whenever it is opened again. Nothing left — nothing is started
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var shown = 0
            override fun onActivityResumed(a: Activity) {
                if (shown++ == 0) try { com.brahmadeo.supertonic.tts.utils.RemotePrep.resume(applicationContext) } catch (e: Exception) { }
            }
            override fun onActivityPaused(a: Activity) { shown = (shown - 1).coerceAtLeast(0) }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}
