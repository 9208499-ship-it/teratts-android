package com.brahmadeo.supertonic.tts.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract as Docs
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Each device writes only its own file. No book files, credentials or dictionary entries. */
object PlaceSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private fun prefs(c: Context) = c.getSharedPreferences("PlaceSync", 0)
    fun folder(c: Context) = prefs(c).getString("tree", null)
    fun status(c: Context) = prefs(c).getString("status", "").orEmpty()
    private val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    fun choose(c: Context, uri: Uri?) {
        val previous = folder(c)
        if (uri != null) c.contentResolver.takePersistableUriPermission(uri, flags)
        prefs(c).edit().putString("tree", uri?.toString()).remove("status").apply()
        if (previous != null && previous != uri?.toString()) {
            val old = Uri.parse(previous)
            val release = if (old == BookFolder.folder(c)) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else flags
            runCatching { c.contentResolver.releasePersistableUriPermission(old, release) }
        }
    }

    fun publish(c: Context) {
        val app = c.applicationContext
        if (folder(app) != null) scope.launch { exchange(app, false) }
    }

    private val filePattern = Regex("""TeraTTS-[a-f0-9-]{36}\.json""")
    private val bookPattern = Regex("""book_[a-f0-9]{16}\.[a-zA-Z0-9]+""")
    private const val LIMIT = 4 * 1024 * 1024

    @Synchronized fun exchange(c: Context, pull: Boolean = true): String {
        val tree = folder(c)?.let { Uri.parse(it) } ?: return "Выключено"
        val resolver = c.contentResolver
        val result = try {
            val idFile = File(c.noBackupFilesDir, "reading-device")
            if (!idFile.exists()) idFile.writeText(UUID.randomUUID().toString())
            val name = "TeraTTS-" + UUID.fromString(idFile.readText()) + ".json"
            val id = Docs.getTreeDocumentId(tree)
            val files = mutableListOf<Pair<String, Uri>>()
            resolver.query(Docs.buildChildDocumentsUriUsingTree(tree, id),
                arrayOf(Docs.Document.COLUMN_DISPLAY_NAME, Docs.Document.COLUMN_DOCUMENT_ID),
                null, null, null)!!.use { rows ->
                while (rows.moveToNext()) {
                    val n = rows.getString(0) ?: continue
                    if (filePattern.matches(n)) files.add(n to Docs.buildDocumentUriUsingTree(tree, rows.getString(1) ?: continue))
                }
            }
            var count = 0
            var errors = 0
            if (pull) for ((n, uri) in files) {
                if (n == name) continue
                try {
                    val data = resolver.openInputStream(uri)!!.bufferedReader().use { reader ->
                        val text = StringBuilder()
                        val buf = CharArray(8192)
                        while (true) {
                            val length = reader.read(buf)
                            if (length < 0) break
                            require(text.length + length <= LIMIT)
                            text.append(buf, 0, length)
                        }
                        JSONObject(text.toString()).getJSONObject("positions")
                    }
                    for (key in data.keys()) {
                        if (!bookPattern.matches(key) || !File(c.filesDir, "ebooks/$key").isFile) continue
                        val o = data.optJSONObject(key) ?: continue
                        if (folder(c) != tree.toString()) return "Папка изменена"
                        // one damaged or old-format place must not block the rest of the file
                        try { if (BookPositions.merge(c, key, o)) count++ } catch (_: Exception) { }
                    }
                } catch (_: Exception) { errors++ }
            }
            val values = JSONObject()
            for ((key, raw) in c.getSharedPreferences("TeraBookPositions", 0).all) {
                if (bookPattern.matches(key) && raw is String && File(c.filesDir, "ebooks/$key").isFile)
                    values.put(key, JSONObject(raw))
            }
            if (folder(c) != tree.toString()) return "Папка изменена"
            val bytes = JSONObject().put("positions", values).toString().toByteArray()
            require(bytes.size <= LIMIT)
            val target = files.firstOrNull { it.first == name }?.second ?: Docs.createDocument(resolver,
                Docs.buildDocumentUriUsingTree(tree, id), "application/json", name)!!
            resolver.openOutputStream(target, "wt")!!.use { it.write(bytes) }
            val time = java.text.DateFormat.getDateTimeInstance().format(java.util.Date())
            val read = if (pull) "Обновлено мест — $count. " else ""
            val warn = if (errors > 0) "Не удалось прочитать файлов — $errors. " else ""
            "$time\n${warn}${read}Записано мест — ${values.length()}."
        } catch (_: Exception) { "Не удалось синхронизировать. Проверьте доступ к общей папке." }
        if (folder(c) == tree.toString()) prefs(c).edit().putString("status", result).apply()
        return result
    }
}
