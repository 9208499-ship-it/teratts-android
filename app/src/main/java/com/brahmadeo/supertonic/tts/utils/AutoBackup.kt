package com.brahmadeo.supertonic.tts.utils

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 3.5: the reading copy ([ReadingBackup]) made by itself, once a day at most and only when something
 * changed: into Download/TeraTTS, where it stays when the app is removed. The last [KEEP] copies stay;
 * only files this object wrote are ever deleted. The reader is asked first ([ask]): the file is plain and
 * can be read by other apps. From Android 10 on (before that Download needs a permission).
 */
object AutoBackup {
    private const val TAG = "TeraAutoBackup"
    private const val PREFS = "AutoBackup"
    private const val PREFIX = "TeraTTS-авто-"
    private const val FOLDER = "TeraTTS"
    const val KEEP = 3
    const val EVERY_MS = 20 * 60 * 60 * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean(false)

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun available() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    fun on(c: Context) = p(c).getBoolean("on", false)
    fun setOn(c: Context, on: Boolean) = p(c).edit().putBoolean("on", on).putBoolean("asked", true).apply()
    /** The question is still to be asked, and there is something to keep. */
    fun ask(c: Context) = available() && !p(c).getBoolean("asked", false) &&
        c.getSharedPreferences("TeraBookPositions", Context.MODE_PRIVATE).all.isNotEmpty()
    /** When the last copy was written (ms); 0 — not yet. */
    fun lastAt(c: Context) = p(c).getLong("at", 0L)
    /** The last attempt did not succeed. */
    fun failed(c: Context) = p(c).getBoolean("failed", false)
    /** Is it time? (a clock set back does not stop the copies) */
    fun due(last: Long, now: Long) = last <= 0L || last > now || now - last >= EVERY_MS

    /** What tells one copy from another: all of it but the time it was made. */
    fun fingerprint(copy: String): String {
        val body = copy.replaceFirst(Regex("\"made\"\\s*:\\s*\\d+"), "")
        return MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun nameFor(at: Long): String = PREFIX + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(Date(at)) + ".json"

    /** Makes a copy in the background if it is time; [done] (on that thread) — after a copy was written. */
    fun maybe(context: Context, done: () -> Unit = {}) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val c = context.applicationContext
        if (!on(c) || !due(lastAt(c), System.currentTimeMillis())) return
        if (!busy.compareAndSet(false, true)) return
        scope.launch {
            try { if (make(c)) done() }
            catch (e: Exception) {
                Log.w(TAG, "not saved: ${e.message}")
                p(c).edit().putBoolean("failed", true).apply()
            } finally { busy.set(false) }
        }
    }

    /** The copies written here, the latest first. */
    private fun files(c: Context) = (p(c).getString("files", "") ?: "").split('\n').filter { it.isNotEmpty() }

    private fun exists(c: Context, uri: String) = try {
        c.contentResolver.query(Uri.parse(uri), arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.count > 0 } ?: false
    } catch (_: Exception) { false }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun make(c: Context): Boolean {
        val now = System.currentTimeMillis()
        if (!due(lastAt(c), now)) return false
        val copy = ReadingBackup.make(c)
        // a fresh or emptied app has nothing to keep
        if (ReadingBackup.isEmpty(JSONObject(copy))) return false
        val print = fingerprint(copy)
        val mine = files(c)
        // nothing new — unless the last copy was deleted by hand
        if (print == p(c).getString("print", null) && mine.firstOrNull()?.let { exists(c, it) } == true) return false
        if (!on(c)) return false      // turned off meanwhile
        val uri = write(c.contentResolver, nameFor(now), copy.toByteArray(Charsets.UTF_8))
        val all = listOf(uri.toString()) + mine
        p(c).edit().putLong("at", now).putString("print", print).putBoolean("failed", false)
            .putString("files", all.take(KEEP).joinToString("\n")).apply()
        for (old in all.drop(KEEP)) try { c.contentResolver.delete(Uri.parse(old), null, null) }
            catch (e: Exception) { Log.w(TAG, "an old copy stays: ${e.message}") }
        return true
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun base(): Uri = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val path get() = "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER/"

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun write(r: ContentResolver, name: String, bytes: ByteArray): Uri {
        val uri = r.insert(base(), ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw java.io.IOException("no file")
        try {
            (r.openOutputStream(uri, "w") ?: throw java.io.IOException("no output stream")).use { it.write(bytes) }
            if (r.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) < 1)
                throw java.io.IOException("not finished")
        } catch (e: Exception) {
            try { r.delete(uri, null, null) } catch (_: Exception) { }
            throw e
        }
        return uri
    }
}
