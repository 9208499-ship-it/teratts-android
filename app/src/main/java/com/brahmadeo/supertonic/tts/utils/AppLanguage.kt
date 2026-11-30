package com.brahmadeo.supertonic.tts.utils

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * 1.88: the app's own language, apart from the phone's («Если системный отличается — программа не
 * даёт выбора», 4PDA). "" — as the phone, "ru", "en" (only these two are translated in full).
 *
 * Android 13+: the system keeps it (LocaleManager) — it is also in the phone's settings of the app,
 * and the system re-creates the screens. Older Android: kept here, and every screen wraps its
 * context in that language ([wrap], called from attachBaseContext); the app is restarted to apply it.
 */
object AppLanguage {
    private const val PREFS = "AppLanguage"
    private const val KEY = "lang"
    val CHOICES = listOf("", "ru", "en")

    fun get(context: Context): String =
        if (Build.VERSION.SDK_INT >= 33) {
            val l = context.getSystemService(LocaleManager::class.java)?.applicationLocales
            if (l == null || l.isEmpty) "" else l[0].language
        } else {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
        }

    fun set(activity: Activity, tag: String) {
        if (get(activity) == tag) return
        if (Build.VERSION.SDK_INT >= 33) {
            activity.getSystemService(LocaleManager::class.java)?.applicationLocales =
                if (tag.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
            return
        }
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, tag).commit()
        // every open screen has to take the new language: start the app's screens anew (reading,
        // which lives in the service, goes on)
        val start = activity.packageManager.getLaunchIntentForPackage(activity.packageName) ?: return
        start.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        activity.startActivity(start)
        activity.finishAffinity()
    }

    /** [base] in the chosen language (Android 12 and older; on 13+ the system does it). */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return base
        val tag = base.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "") ?: ""
        if (tag.isEmpty()) return base
        val conf = Configuration(base.resources.configuration)
        conf.setLocale(Locale.forLanguageTag(tag))
        return base.createConfigurationContext(conf)
    }
}
