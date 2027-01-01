package com.brahmadeo.supertonic.tts.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.brahmadeo.supertonic.tts.R
import com.brahmadeo.supertonic.tts.utils.BookFile
import com.brahmadeo.supertonic.tts.utils.ExportJob
import com.brahmadeo.supertonic.tts.utils.SilentKeepAlive
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking

/** 3.28: puts a book's ready audio into one .m4b ([BookFile]), apart from the player: the reading is not stopped. */
class BookFileService : Service() {
    companion object {
        const val ACTION_STOP = "STOP_BOOK_FILE"
        private const val CHANNEL = "tera_book_file"
        private const val NOTIFY_ID = 7303
        private const val TAG = "TeraBookFile"
    }

    private val go = AtomicBoolean(true)
    @Volatile private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            go.set(false)
            if (worker == null) stopSelf()
            return START_NOT_STICKY
        }
        // (started with startForegroundService: in the foreground at once, whatever follows)
        val book = intent?.getStringExtra("book")
        try { foreground(getString(R.string.prep_starting), 0) } catch (e: Exception) {
            // (the system refuses: the day's 6 hours of Android 15 are over, for one — without it the work would be killed midway)
            Log.w(TAG, "foreground: ${e.message}")
            if (worker == null) {
                if (book != null) BookFile.done(applicationContext, book, getString(R.string.book_file_refused), true)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (book == null) { if (worker == null) end(); return START_NOT_STICKY }
        if (worker != null) return START_NOT_STICKY
        go.set(true)
        worker = Thread { work(book) }.apply { name = "TeraBookFile"; start() }
        return START_NOT_STICKY
    }

    private fun work(book: String) {
        val lock = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TeraTTS:bookfile")
        var text: String? = null
        var failed = false
        SilentKeepAlive.start()
        try {
            lock.acquire(6 * 60 * 60_000L)
            val t0 = System.currentTimeMillis()
            var shownAt = 0L
            val (plan, info) = runBlocking {
                BookFile.plan(applicationContext, book) to com.brahmadeo.supertonic.tts.utils.BookInfo.load(applicationContext, book)
            }
            val where = BookFile.make(applicationContext, book, plan, info, { go.get() }) { n, of, share ->
                val line = getString(R.string.book_file_progress, n, of, (share * 100).toInt().coerceIn(0, 100))
                BookFile.now.value = line
                val t = System.currentTimeMillis()
                if (t - shownAt > 1500) { shownAt = t; notify(line, (share * 100).toInt()) }
            }
            if (where != null) {
                text = getString(R.string.export_job_done, where)
                Log.i(TAG, "saved: $where, ${(System.currentTimeMillis() - t0) / 1000} s")
                ExportJob.notifyDone(this, where)
            }
        } catch (e: BookFile.Trouble) {
            failed = true; text = e.message
        } catch (e: Throwable) {
            Log.e(TAG, "failed", e)
            failed = true; text = getString(R.string.book_file_failed, e.message ?: e.javaClass.simpleName)
        } finally {
            SilentKeepAlive.stop()
            try { if (lock.isHeld) lock.release() } catch (_: Exception) { }
            if (failed) text?.let { ExportJob.notifyText(this, it) }
            // (on the main thread, in one go: another book's start comes after this stop, never under it)
            android.os.Handler(mainLooper).post {
                worker = null
                BookFile.done(applicationContext, book, text, failed)
                end()
            }
        }
    }

    private fun end() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Android 15+: the time the system allows such work (6 hours a day) is over. */
    override fun onTimeout(startId: Int, fgsType: Int) { go.set(false); end() }

    override fun onDestroy() { go.set(false); super.onDestroy() }

    private fun build(text: String, percent: Int): android.app.Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null)
                nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.book_file_channel), NotificationManager.IMPORTANCE_LOW))
        }
        val stop = PendingIntent.getService(this, NOTIFY_ID, Intent(this, BookFileService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_tera)
            .setContentTitle(getString(R.string.book_file_channel))
            .setContentText(text)
            .setProgress(100, percent, percent == 0)
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .addAction(0, getString(R.string.book_file_stop), stop)
            .build()
    }

    private fun foreground(text: String, percent: Int) = ServiceCompat.startForeground(this, NOTIFY_ID, build(text, percent),
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)

    private fun notify(text: String, percent: Int) {
        try { getSystemService(NotificationManager::class.java)?.notify(NOTIFY_ID, build(text, percent)) } catch (_: Exception) { }
    }
}
