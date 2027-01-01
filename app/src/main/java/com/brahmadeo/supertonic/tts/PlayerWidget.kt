package com.brahmadeo.supertonic.tts

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews
import com.brahmadeo.supertonic.tts.service.PlaybackService
import com.brahmadeo.supertonic.tts.utils.BookProgress
import com.brahmadeo.supertonic.tts.utils.BookSession
import com.brahmadeo.supertonic.tts.utils.EbookManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 3.30: the reading on the phone's home screen: the book's cover and title, a minute back, listen / pause,
 * a minute on. The buttons go straight to [PlaybackService], the app need not be open (it starts the service:
 * the last book goes on from its place); the cover and the title open the book.
 */
class PlayerWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = draw(context)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) = draw(context)

    /** Drawn within the broadcast's time (the cover is read from a file, the first time from the book). */
    private fun draw(context: Context) {
        val pending = goAsync()
        scope.launch { try { drawAll(context.applicationContext) } finally { try { pending.finish() } catch (_: Exception) { } } }
    }

    companion object {
        private const val TAG = "TeraWidget"
        /** Lower than this (dp) there is room for one row only. */
        private const val TALL = 100
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val lock = Mutex()
        private var coverOf: Pair<String, Bitmap?>? = null

        private fun ids(c: Context, m: AppWidgetManager): IntArray = m.getAppWidgetIds(ComponentName(c, PlayerWidget::class.java))

        /** What is read, or whether it is read, has changed. */
        fun refresh(c: Context) {
            val app = c.applicationContext
            scope.launch { drawAll(app) }
        }

        private suspend fun drawAll(c: Context) = lock.withLock {
            try {
                val m = AppWidgetManager.getInstance(c) ?: return@withLock
                val ids = ids(c, m)
                if (ids.isEmpty()) return@withLock
                val text = c.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).getString("last_text", "") ?: ""
                val book = BookSession.currentPath(c)?.takeIf { text.isNotEmpty() && BookSession.scopeFor(c, text).isNotEmpty() }
                val title = book?.let { p -> EbookManager.getRecentBooks(c).firstOrNull { it.path == p }?.let { EbookManager.displayTitle(c, it) }
                    ?: EbookManager.readableTitle(EbookManager.originalName(c, p)) }
                val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(80) ?: ""
                if (book == null) coverOf = null
                else if (coverOf?.first != book) coverOf = book to try { BookProgress.cover(c, book) } catch (e: Exception) { null }
                for (id in ids) {
                    val high = m.getAppWidgetOptions(id)?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0) ?: 0
                    m.updateAppWidget(id, views(c, high == 0 || high >= TALL, title, first, coverOf?.second, PlaybackService.reading(), text.isNotEmpty()))
                }
            } catch (e: Throwable) { Log.w(TAG, "not drawn: ${e.message}") }
        }

        private fun views(c: Context, tall: Boolean, title: String?, chapter: String, cover: Bitmap?, reading: Boolean, something: Boolean): RemoteViews {
            val v = RemoteViews(c.packageName, if (tall) R.layout.widget_player else R.layout.widget_player_low)
            v.setTextViewText(R.id.widget_title, title ?: c.getString(R.string.app_name))
            v.setTextViewText(R.id.widget_chapter, if (something) chapter else c.getString(R.string.widget_nothing))
            if (cover != null) v.setImageViewBitmap(R.id.widget_cover, cover) else v.setImageViewResource(R.id.widget_cover, R.mipmap.ic_launcher)
            v.setImageViewResource(R.id.widget_play, if (reading) R.drawable.ic_widget_pause else R.drawable.ic_widget_play)
            v.setContentDescription(R.id.widget_play, c.getString(if (reading) R.string.widget_pause else R.string.widget_play))
            // (as the notification's tap: a paused book opens and waits for "play")
            val open = PendingIntent.getActivity(c, 31,
                if (something) Intent(c, PlaybackActivity::class.java).putExtra("is_resume", true).putExtra("no_autoplay", !reading)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                else Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            v.setOnClickPendingIntent(R.id.widget_open, open)
            v.setOnClickPendingIntent(R.id.widget_cover, open)
            fun button(id: Int, action: String, code: Int) {
                val i = Intent(c, PlaybackService::class.java).setAction(action)
                val f = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                v.setOnClickPendingIntent(id, if (!something) open
                    else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) PendingIntent.getForegroundService(c, code, i, f)
                    else PendingIntent.getService(c, code, i, f))
            }
            button(R.id.widget_back, PlaybackService.WIDGET_BACK, 32)
            button(R.id.widget_play, PlaybackService.WIDGET_PLAY, 33)
            button(R.id.widget_on, PlaybackService.WIDGET_ON, 34)
            return v
        }

        /** Asks the phone to put the widget on the home screen; false — it has to be done by hand there. */
        fun pin(c: Context): Boolean = try {
            val m = AppWidgetManager.getInstance(c)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && m.isRequestPinAppWidgetSupported &&
                m.requestPinAppWidget(ComponentName(c, PlayerWidget::class.java), null, null)
        } catch (e: Exception) { false }
    }
}
