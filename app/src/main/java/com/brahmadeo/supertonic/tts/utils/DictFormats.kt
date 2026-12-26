package com.brahmadeo.supertonic.tts.utils

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater

/**
 * 3.16: offline dictionaries of other programs read one entry after another: StarDict (.ifo + .idx + .dict),
 * DSL (Lingvo) and MDX (MDict 1.x–2.x). [read] gives every entry to the caller (DictStore keeps them in one form of its own).
 *
 * An article is given in one simple markup whatever it was: `<b> <i> <u> <c>` (the word's own remarks: grey), `<ex>`
 * (an example), `<br>`, `<m1>`…`<m9>` at a line's start (its indent); `&lt; &gt; &amp;` for the signs themselves.
 *
 * Pure JVM, no Android classes.
 */
object DictFormats {

    /** The reason to show, by its code (the texts are in the app's strings). */
    class DictError(val code: String, message: String = code) : Exception(message)

    class Info(val title: String, val format: String)

    /** [words]: every heading the article is found by; [article] or [link] — «see that word». */
    fun interface Sink { fun entry(words: List<String>, article: String, link: String?) }

    private const val MAX_ARTICLE = 400_000

    /** Which of [files] is the dictionary's main file (.ifo, .dsl, .dsl.dz, .mdx), or null. */
    fun mainFile(files: List<File>): File? = files.firstOrNull { f ->
        val n = f.name.lowercase()
        n.endsWith(".ifo") || n.endsWith(".mdx") || (n.endsWith(".dsl") || n.endsWith(".dsl.dz")) && !n.contains("_abrv.")
    }

    /** Reads the dictionary whose main file is [main]; [progress] 0..1. */
    fun read(main: File, sink: Sink, progress: (Float) -> Unit = {}): Info {
        val n = main.name.lowercase()
        return when {
            n.endsWith(".ifo") -> starDict(main, sink, progress)
            n.endsWith(".mdx") -> mdx(main, sink, progress)
            else -> dsl(main, sink, progress)
        }
    }

    // ------------------------------------------------------------ StarDict

    private fun sibling(main: File, vararg ext: String): File? {
        val base = main.name.substring(0, main.name.length - 4)
        return ext.firstNotNullOfOrNull { e ->
            main.parentFile?.listFiles()?.firstOrNull { it.name.equals(base + e, ignoreCase = true) }
        }
    }

    private fun open(f: File): InputStream {
        val s = BufferedInputStream(f.inputStream(), 1 shl 16)
        s.mark(2)
        val gz = s.read() == 0x1F && s.read() == 0x8B
        s.reset()
        return if (gz) GZIPInputStream(s, 1 shl 16) else s
    }

    private fun starDict(ifo: File, sink: Sink, progress: (Float) -> Unit): Info {
        val info = HashMap<String, String>()
        ifo.readText(Charsets.UTF_8).removePrefix("\uFEFF").lineSequence().forEach { l ->
            val i = l.indexOf('='); if (i > 0) info[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val idxFile = sibling(ifo, ".idx", ".idx.gz", ".idx.dz") ?: throw DictError("no_idx")
        val dictFile = sibling(ifo, ".dict", ".dict.dz") ?: throw DictError("no_dict")
        val wide = info["idxoffsetbits"] == "64"
        val types = info["sametypesequence"].orEmpty()
        val idx = open(idxFile).use { it.readBytes() }
        // the other spellings: .syn — a word and the number of the entry it leads to
        val syn = HashMap<Int, MutableList<String>>()
        sibling(ifo, ".syn", ".syn.dz")?.let { f ->
            val b = open(f).use { it.readBytes() }
            var p = 0
            while (p < b.size) {
                val z = zero(b, p); if (z < 0 || z + 5 > b.size) break
                syn.getOrPut(int(b, z + 1)) { ArrayList(1) }.add(String(b, p, z - p, Charsets.UTF_8))
                p = z + 5
            }
        }
        // the articles lie compressed as one stream: unpacked beside, then read by their places
        val plain = File(ifo.parentFile, "articles.tmp")
        try {
            open(dictFile).use { i -> plain.outputStream().use { o -> i.copyTo(o, 1 shl 16) } }
            RandomAccessFile(plain, "r").use { raf ->
                var p = 0; var n = 0
                while (p < idx.size) {
                    val z = zero(idx, p); if (z < 0) break
                    val word = String(idx, p, z - p, Charsets.UTF_8)
                    val at: Long; val size: Int
                    if (wide) {
                        if (z + 13 > idx.size) break
                        at = (int(idx, z + 1).toLong() shl 32) or (int(idx, z + 5).toLong() and 0xFFFFFFFFL); size = int(idx, z + 9); p = z + 13
                    } else {
                        if (z + 9 > idx.size) break
                        at = int(idx, z + 1).toLong() and 0xFFFFFFFFL; size = int(idx, z + 5); p = z + 9
                    }
                    if (size in 1..MAX_ARTICLE * 4 && at >= 0 && at + size <= raf.length()) {
                        val b = ByteArray(size); raf.seek(at); raf.readFully(b)
                        val a = starArticle(b, types)
                        if (a.isNotBlank()) sink.entry(listOf(word) + syn[n].orEmpty(), a, null)
                    }
                    n++
                    if (n % 500 == 0) progress(p.toFloat() / idx.size)
                }
            }
        } finally { plain.delete() }
        return Info(info["bookname"].orEmpty().ifBlank { ifo.name.dropLast(4) }, "StarDict")
    }

    private fun zero(b: ByteArray, from: Int): Int { var i = from; while (i < b.size) { if (b[i] == 0.toByte()) return i; i++ }; return -1 }
    private fun int(b: ByteArray, p: Int): Int =
        (b[p].toInt() and 255 shl 24) or (b[p + 1].toInt() and 255 shl 16) or (b[p + 2].toInt() and 255 shl 8) or (b[p + 3].toInt() and 255)

    /** Fields of an article: a lower-case type ends with a zero byte, an upper-case one tells its size. */
    private fun starArticle(b: ByteArray, types: String): String {
        val out = ArrayList<String>()
        var p = 0; var k = 0
        while (p < b.size) {
            val t: Char
            if (types.isNotEmpty()) { if (k >= types.length) break; t = types[k++] } else t = b[p++].toInt().toChar()
            val last = types.isNotEmpty() && k == types.length
            val from: Int; val to: Int
            if (t.isUpperCase()) {
                if (last) { from = p; to = b.size } else {
                    if (p + 4 > b.size) break
                    from = p + 4; to = (from.toLong() + (int(b, p).toLong() and 0xFFFFFFFFL)).coerceAtMost(b.size.toLong()).toInt()
                }
                p = to
            } else {
                from = p
                to = if (last) b.size.let { e -> if (e > p && b[e - 1] == 0.toByte()) e - 1 else e } else zero(b, p).let { if (it < 0) b.size else it }
                p = to + 1
            }
            if (to <= from) continue
            val s = String(b, from, to - from, Charsets.UTF_8)
            when (t) {
                'm', 'l', 'w' -> out += plainText(s)
                't', 'y' -> out += "<c>[" + esc(s.trim()) + "]</c>"
                'g', 'h' -> out += html(s)
                'x' -> out += html(s, xdxf = true)
                'k' -> out += html(s)
            }
        }
        return out.filter { it.isNotBlank() }.joinToString("<br>").take(MAX_ARTICLE)
    }

    private fun plainText(s: String) = s.replace("\r", "").trim().split('\n').joinToString("<br>") { esc(it.trimEnd()) }

    fun esc(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    // ------------------------------------------------------------ HTML / XDXF / Pango → the simple markup

    private val HIDDEN = Regex("(?is)<(style|script|head|title|object|audio|video|svg)\\b.*?</\\1\\s*>|<!--.*?-->|<(link|meta|img|input)\\b[^>]*>")
    private val TAG = Regex("<(/?)([a-zA-Z][a-zA-Z0-9]*)([^>]*?)(/?)>")
    private val ENTITY = Regex("&(#x?[0-9a-fA-F]{1,6}|[a-zA-Z]{2,8});")
    private val NAMED = mapOf("nbsp" to "\u00A0", "lt" to "<", "gt" to ">", "amp" to "&", "quot" to "\"", "apos" to "'", "mdash" to "—",
        "ndash" to "–", "laquo" to "«", "raquo" to "»", "hellip" to "…", "middot" to "·", "bull" to "•", "times" to "×", "deg" to "°",
        "eacute" to "é", "egrave" to "è", "agrave" to "à", "acute" to "´", "shy" to "", "ensp" to " ", "emsp" to " ", "thinsp" to " ",
        "rarr" to "→", "larr" to "←", "copy" to "©", "sect" to "§", "euro" to "€", "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”")

    private fun unentity(s: String): String = if ('&' !in s) s else ENTITY.replace(s) { m ->
        val e = m.groupValues[1]
        val c = when {
            e.startsWith("#x") || e.startsWith("#X") -> e.drop(2).toIntOrNull(16)
            e.startsWith("#") -> e.drop(1).toIntOrNull()
            else -> return@replace NAMED[e] ?: NAMED[e.lowercase()] ?: m.value
        }
        if (c != null && c in 9..0x10FFFF && c !in 0xD800..0xDFFF) String(Character.toChars(c)) else ""
    }

    private val BLOCK = setOf("p", "div", "br", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "table", "dt", "dd", "blockquote", "hr", "section", "article", "def", "ar")

    /** [xdxf]: line breaks of the text count, `<k>` is the heading (not repeated), `<ex>`, `<co>`, `<tr>` have their own meaning. */
    fun html(src: String, xdxf: Boolean = false): String {
        var s = HIDDEN.replace(src.replace("\u0000", ""), "")
        if (xdxf) s = Regex("(?is)<k\\b[^>]*>.*?</k\\s*>\\s*").replace(s, "")
        val out = StringBuilder()
        val stack = ArrayList<Pair<String, String>>()   // html tag → our tag ("" — nothing)
        fun text(t: String) {
            val u = unentity(t)
            out.append(esc(if (xdxf) u.replace("\r", "") else u.replace(Regex("[ \\t\\r\\n]+"), " ")).let { if (xdxf) it.replace("\n", "<br>") else it })
        }
        fun line() { if (out.isNotEmpty() && !out.endsWith("<br>")) out.append("<br>") }
        var p = 0
        for (m in TAG.findAll(s)) {
            text(s.substring(p, m.range.first)); p = m.range.last + 1
            val close = m.groupValues[1] == "/"; val tag = m.groupValues[2].lowercase(); val attr = m.groupValues[3].lowercase()
            if (tag == "br") { out.append("<br>"); continue }
            val block = tag in BLOCK && !(xdxf && tag in setOf("tr", "def"))
            if (block) line()
            if (!close && block && tag == "li") out.append("• ")
            val ours = when (tag) {
                "b", "strong", "h1", "h2", "h3", "h4", "h5", "h6", "dt" -> "b"
                "i", "em", "cite", "abr", "dfn" -> "i"
                "u" -> "u"
                "ex" -> "ex"
                "co" -> "c"
                "tr" -> if (xdxf) "c" else ""
                "small", "sub", "sup" -> ""
                "font", "span", "c" -> when {
                    "bold" in attr -> "b"
                    "italic" in attr -> "i"
                    "color" in attr -> if ("black" in attr || "#000" in attr) "" else "c"
                    else -> ""
                }
                else -> null
            } ?: continue
            if (!close) {
                if (m.groupValues[4] == "/") continue
                stack.add(tag to ours); if (ours.isNotEmpty()) out.append('<').append(ours).append('>')
            } else {
                val i = stack.indexOfLast { it.first == tag }; if (i < 0) continue
                // tags crossed over one another: those inside are closed and opened again
                for (k in stack.lastIndex downTo i) if (stack[k].second.isNotEmpty()) out.append("</").append(stack[k].second).append('>')
                stack.removeAt(i)
                for (k in i..stack.lastIndex) if (stack[k].second.isNotEmpty()) out.append('<').append(stack[k].second).append('>')
            }
        }
        text(s.substring(p))
        for (k in stack.lastIndex downTo 0) if (stack[k].second.isNotEmpty()) out.append("</").append(stack[k].second).append('>')
        return tidy(out.toString())
    }

    private fun tidy(s: String): String = s.replace(Regex("(?:\\s*<br>\\s*){3,}"), "<br><br>").replace(Regex("^(?:\\s|<br>)+|(?:\\s|<br>)+$"), "").take(MAX_ARTICLE)

    // ------------------------------------------------------------ DSL

    private val CODE_PAGES = mapOf("latin" to "windows-1252", "cyrillic" to "windows-1251", "easterneuropean" to "windows-1250", "greek" to "windows-1253", "turkish" to "windows-1254")

    private fun dslReader(f: File): BufferedReader {
        val s = BufferedInputStream(open(f), 1 shl 16)
        s.mark(4096)
        val head = ByteArray(2048); var n = 0
        while (n < head.size) { val r = s.read(head, n, head.size - n); if (r < 0) break; n += r }
        s.reset()
        fun at(i: Int) = if (i < n) head[i].toInt() and 255 else -1
        val cs = when {
            at(0) == 0xFF && at(1) == 0xFE -> Charsets.UTF_16LE
            at(0) == 0xFE && at(1) == 0xFF -> Charsets.UTF_16BE
            at(0) == 0xEF && at(1) == 0xBB -> Charsets.UTF_8
            at(1) == 0 && at(0) == '#'.code -> Charsets.UTF_16LE
            at(0) == 0 && at(1) == '#'.code -> Charsets.UTF_16BE
            else -> {
                val h = String(head, 0, n, Charsets.ISO_8859_1)
                val page = Regex("#SOURCE_CODE_PAGE\\s+\"([^\"]+)\"").find(h)?.groupValues?.get(1)?.lowercase()
                if (page != null) CODE_PAGES[page]?.let { Charset.forName(it) } ?: Charsets.UTF_8
                else if (utf8(head, n)) Charsets.UTF_8 else Charset.forName("windows-1251")
            }
        }
        return BufferedReader(InputStreamReader(s, cs), 1 shl 16)
    }

    private fun utf8(b: ByteArray, n: Int): Boolean {
        val d = Charsets.UTF_8.newDecoder()
        val r = d.decode(java.nio.ByteBuffer.wrap(b, 0, n), java.nio.CharBuffer.allocate(n + 1), false)
        return !r.isError
    }

    private fun dsl(main: File, sink: Sink, progress: (Float) -> Unit): Info {
        var title = ""
        val heads = ArrayList<String>()
        val body = StringBuilder()
        val total = main.length() * (if (main.name.lowercase().endsWith(".dz")) 5 else 1)
        var done = 0L; var n = 0
        fun flush() {
            if (heads.isNotEmpty() && body.isNotEmpty()) {
                val words = heads.flatMap { dslHeads(it) }.distinct()
                val a = dslArticle(body.toString(), words.firstOrNull().orEmpty())
                if (words.isNotEmpty() && a.isNotBlank()) sink.entry(words, a, null)
                if (++n % 500 == 0) progress((done.toFloat() / total).coerceAtMost(0.99f))
            }
            heads.clear(); body.setLength(0)
        }
        var entries = false
        dslReader(main).use { r ->
            while (true) {
                val l0 = r.readLine() ?: break
                val l = l0.removePrefix("\uFEFF")
                done += l.length * 2L
                if (!entries && l.startsWith("#")) {
                    if (l.startsWith("#NAME")) title = l.substringAfter('"', "").substringBeforeLast('"')
                    continue
                }
                if (l.isBlank()) { if (body.isEmpty()) continue; body.append('\n'); continue }
                entries = true
                if (l[0] == '\t' || l[0] == ' ') { if (heads.isNotEmpty() && body.length < MAX_ARTICLE) body.append(l.trim()).append('\n') }
                else { if (body.isNotEmpty()) flush(); heads.add(l.trim()) }
            }
        }
        flush()
        if (n == 0) throw DictError("no_entries")
        return Info(title.ifBlank { main.name.substringBefore('.') }, "DSL")
    }

    /** `{to }go(es) \(sth\)` → «go sth», «goes sth»: what stands in {braces} is not sorted, a part in (brackets) may be left out. */
    fun dslHeads(raw: String): List<String> {
        val s = Regex("(?<!\\\\)\\{.*?(?<!\\\\)\\}").replace(raw, "")
        fun plain(x: String) = Regex("\\\\(.)").replace(x, "$1").replace("~", "").replace(Regex("\\s+"), " ").trim()
        val part = Regex("(?<!\\\\)\\((.*?)(?<!\\\\)\\)")
        if (part.find(s) == null) return listOf(plain(s)).filter { it.isNotEmpty() }
        return listOf(plain(part.replace(s) { it.groupValues[1] }), plain(part.replace(s, ""))).filter { it.isNotEmpty() }.distinct()
    }

    private val DSL_SKIP = setOf("s", "video", "!trs", "lang", "preview")

    fun dslArticle(src: String, head: String): String {
        val out = StringBuilder()
        val open = ArrayList<Pair<String, String>>()
        var skip = 0       // inside [s] … [/s]: a sound or a picture's file name
        var i = 0
        fun put(t: String) { if (skip == 0) out.append(t) }
        while (i < src.length) {
            val c = src[i]
            when {
                c == '\\' && i + 1 < src.length -> { put(esc(src[i + 1].toString())); i += 2 }
                c == '\n' -> { put("<br>"); i++ }
                c == '~' -> { put(esc(head)); i++ }
                c == '{' && src.startsWith("{{", i) -> i = src.indexOf("}}", i).let { if (it < 0) i + 2 else it + 2 }
                c == '<' && src.startsWith("<<", i) || c == '>' && src.startsWith(">>", i) -> i += 2
                c == '[' -> {
                    val e = src.indexOf(']', i)
                    if (e < 0 || e - i > 60) { put("["); i++; continue }
                    val body = src.substring(i + 1, e).trim(); i = e + 1
                    val close = body.startsWith("/")
                    val tag = body.removePrefix("/").substringBefore(' ').lowercase()
                    if (tag == "s" || tag == "video") { if (close) { if (skip > 0) skip-- } else skip++; continue }
                    if (tag.length == 2 && tag[0] == 'm' && tag[1].isDigit()) { if (!close && tag[1] > '0') put("<$tag>"); continue }
                    val ours = when (tag) { "b" -> "b"; "i" -> "i"; "u" -> "u"; "c", "p", "com", "t" -> "c"; "ex" -> "ex"; else -> "" }
                    if (!close) { open.add(tag to ours); if (ours.isNotEmpty()) put("<$ours>") }
                    else {
                        val k = open.indexOfLast { it.first == tag }; if (k < 0) continue
                        for (j in open.lastIndex downTo k) if (open[j].second.isNotEmpty()) put("</${open[j].second}>")
                        open.removeAt(k)
                        for (j in k..open.lastIndex) if (open[j].second.isNotEmpty()) put("<${open[j].second}>")
                    }
                }
                else -> { put(esc(c.toString())); i++ }
            }
        }
        for (j in open.lastIndex downTo 0) if (open[j].second.isNotEmpty()) out.append("</${open[j].second}>")
        return tidy(out.toString())
    }

    // ------------------------------------------------------------ MDX (MDict)

    private class Raf(val f: RandomAccessFile, val wide: Boolean) : Closeable by f {
        fun num(): Long = if (wide) f.readLong() else f.readInt().toLong() and 0xFFFFFFFFL
        fun bytes(n: Long): ByteArray { if (n < 0 || n > 512L * 1024 * 1024 || f.filePointer + n > f.length()) throw DictError("broken"); return ByteArray(n.toInt()).also { f.readFully(it) } }
    }
    private class Buf(val b: ByteArray, val wide: Boolean) {
        var p = 0
        fun num(): Long = if (wide) (int(b, p).toLong() shl 32 or (int(b, p + 4).toLong() and 0xFFFFFFFFL)).also { p += 8 } else (int(b, p).toLong() and 0xFFFFFFFFL).also { p += 4 }
        fun small(): Int = if (wide) ((b[p].toInt() and 255 shl 8) or (b[p + 1].toInt() and 255)).also { p += 2 } else (b[p].toInt() and 255).also { p++ }
    }

    private fun mdx(main: File, sink: Sink, progress: (Float) -> Unit): Info {
        RandomAccessFile(main, "r").use { f ->
            val headSize = f.readInt()
            if (headSize !in 2..4_000_000) throw DictError("broken")
            val hb = ByteArray(headSize).also { f.readFully(it) }; f.skipBytes(4)
            val head = String(hb, if (hb.size > 1 && hb[1] == 0.toByte()) Charsets.UTF_16LE else Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
            fun attr(k: String) = Regex("\\b$k\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)?.let { unentity(it) }.orEmpty()
            val version = attr("GeneratedByEngineVersion").toFloatOrNull() ?: 1f
            if (version >= 3f) throw DictError("mdx3")
            val wide = version >= 2f
            val enc = attr("Encrypted").let { e -> e.toIntOrNull() ?: if (e.equals("yes", true)) 1 else 0 }
            if (enc and 1 != 0) throw DictError("locked")
            val cs = when (val e = attr("Encoding").uppercase()) {
                "", "UTF-8", "UTF8" -> Charsets.UTF_8
                "UTF-16", "UTF16" -> Charsets.UTF_16LE
                "GBK", "GB2312", "GB18030" -> Charset.forName("GB18030")
                "BIG5" -> Charset.forName("Big5")
                else -> try { Charset.forName(e) } catch (x: Exception) { Charsets.UTF_8 }
            }
            val unit = if (cs == Charsets.UTF_16LE) 2 else 1
            val style = attr("StyleSheet").lines().chunked(3).filter { it.size == 3 }.associate { it[0].trim() to (it[1] to it[2]) }
            val r = Raf(f, wide)
            // ---- the headings
            val keyBlocks = r.num(); r.num()
            val infoPlain = if (wide) r.num() else 0L
            val infoSize = r.num(); val keysSize = r.num()
            if (wide) f.skipBytes(4)
            val rawInfo = r.bytes(infoSize)
            val info = if (wide) {
                if (enc and 2 != 0) unlock(rawInfo)
                unpack(rawInfo, 0, rawInfo.size, infoPlain.toInt())
            } else rawInfo
            val ib = Buf(info, wide)
            val sizes = ArrayList<Pair<Long, Long>>()
            for (i in 0 until keyBlocks) {
                ib.num()
                repeat(2) { val n = ib.small(); ib.p += (n + if (wide) 1 else 0) * unit }
                val a = ib.num(); val b = ib.num(); sizes += a to b
            }
            val keysAt = f.filePointer
            val offs = LongList(); val words = ArrayList<String>()
            for ((packed, plain) in sizes) {
                val b = r.bytes(packed); val u = unpack(b, 0, b.size, plain.toInt())
                val k = Buf(u, wide)
                while (k.p + (if (wide) 8 else 4) < u.size) {
                    offs.add(k.num())
                    var e = k.p
                    if (unit == 2) while (e + 1 < u.size && (u[e] != 0.toByte() || u[e + 1] != 0.toByte())) e += 2
                    else while (e < u.size && u[e] != 0.toByte()) e++
                    words.add(String(u, k.p, e - k.p, cs).trim()); k.p = e + unit
                }
            }
            f.seek(keysAt + keysSize)
            // ---- the articles
            val recBlocks = r.num(); r.num(); r.num(); r.num()
            val recs = ArrayList<Pair<Long, Long>>()
            for (i in 0 until recBlocks) { val a = r.num(); val b = r.num(); recs += a to b }
            val end = recs.sumOf { it.second }
            var i = 0; var from = 0L
            val rest = ByteArrayOutputStream()      // an article may go over into the next block
            var restAt = -1L
            for ((packed, plain) in recs) {
                val b = r.bytes(packed); var u = unpack(b, 0, b.size, plain.toInt())
                var base = from
                if (restAt >= 0) { rest.write(u); u = rest.toByteArray(); base = restAt; rest.reset(); restAt = -1 }
                from += plain
                while (i < words.size) {
                    val a = offs[i]; val z = if (i + 1 < words.size) offs[i + 1] else end
                    if (a >= from && z > a) break
                    if (z > from) { val s = (a - base).toInt(); if (s < 0) { i++; continue }; rest.write(u, s, u.size - s); restAt = a; break }
                    val s = (a - base).toInt(); val n = (z - a).toInt()
                    if (s >= 0 && n > 0 && s + n <= u.size && words[i].isNotEmpty()) {
                        val t = String(u, s, minOf(n, MAX_ARTICLE * 2), cs).trimEnd('\u0000', '\r', '\n', ' ')
                        if (t.startsWith("@@@LINK=")) sink.entry(listOf(words[i]), "", t.substring(8).trim())
                        else html(styled(t, style)).let { if (it.isNotBlank()) sink.entry(listOf(words[i]), it, null) }
                    }
                    i++
                }
                progress(from.toFloat() / end.coerceAtLeast(1))
            }
            if (words.isEmpty()) throw DictError("no_entries")
            val t = attr("Title").takeIf { it.isNotBlank() && !it.startsWith("Title (No HTML", true) } ?: main.name.dropLast(4)
            return Info(Regex("<[^>]*>").replace(t, "").trim().ifEmpty { main.name.dropLast(4) }, "MDX")
        }
    }

    private class LongList { var a = LongArray(4096); var n = 0; fun add(v: Long) { if (n == a.size) a = a.copyOf(n * 2); a[n++] = v }; operator fun get(i: Int) = a[i] }

    /** The dictionary's short styles: `1` stands for the opening of style 1, closed where the next begins. */
    private fun styled(s: String, style: Map<String, Pair<String, String>>): String {
        if (style.isEmpty() || '`' !in s) return s
        val out = StringBuilder(); var p = 0; var close = ""
        for (m in Regex("`(\\d+)`").findAll(s)) {
            out.append(s, p, m.range.first).append(close)
            val st = style[m.groupValues[1]]; close = st?.second.orEmpty(); out.append(st?.first.orEmpty()); p = m.range.last + 1
        }
        return out.append(s, p, s.length).append(close).toString()
    }

    /** A block: 4 bytes of the kind (0 as it is, 1 LZO, 2 zlib), 4 of the checksum, the data. */
    private fun unpack(b: ByteArray, at: Int, size: Int, plain: Int): ByteArray {
        if (size < 8 || plain < 0 || plain > 256 * 1024 * 1024) throw DictError("broken")
        return when (b[at].toInt()) {
            0 -> b.copyOfRange(at + 8, at + size)
            1 -> lzo(b, at + 8, at + size, plain)
            2 -> {
                val inf = Inflater(); inf.setInput(b, at + 8, size - 8)
                val out = ByteArray(plain); var n = 0
                try { while (n < plain && !inf.finished()) { val k = inf.inflate(out, n, plain - n); if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break; n += k } }
                catch (e: java.util.zip.DataFormatException) { throw DictError("broken") } finally { inf.end() }
                if (n != plain) throw DictError("broken")
                out
            }
            else -> throw DictError("broken")
        }
    }

    /** «Encrypted=2» — the list of headings turned over with a key made of its own checksum (every MDict reader opens it). */
    private fun unlock(b: ByteArray) {
        val key = Ripemd128.digest(b.copyOfRange(4, 8) + byteArrayOf(0x95.toByte(), 0x36, 0, 0))
        var prev = 0x36
        for (i in 8 until b.size) {
            val c = b[i].toInt() and 255
            val t = ((c ushr 4) or (c shl 4) and 255) xor prev xor ((i - 8) and 255) xor (key[(i - 8) % 16].toInt() and 255)
            prev = c; b[i] = t.toByte()
        }
    }

    /** LZO1X, unpacking only. */
    fun lzo(src: ByteArray, start: Int, end: Int, plain: Int): ByteArray {
        val out = ByteArray(plain); var ip = start; var op = 0
        fun u(i: Int): Int { if (i >= end) throw DictError("broken"); return src[i].toInt() and 255 }
        fun lit(n: Int) { if (n < 0 || ip + n > end || op + n > plain) throw DictError("broken"); System.arraycopy(src, ip, out, op, n); ip += n; op += n }
        fun copy(from: Int, n: Int) { if (from < 0 || from >= op || op + n > plain) throw DictError("broken"); var m = from; repeat(n) { out[op++] = out[m++] } }
        fun long(base: Int): Int { var n = base; while (u(ip) == 0) { n += 255; ip++ }; return n + u(ip++) }
        var state = 0       // letters after the last match: 0, 1–3, or 4 — a long run of them
        if (u(ip) > 17) { val n = u(ip++) - 17; lit(n); state = if (n < 4) n else 4 }
        while (true) {
            val t = u(ip++)
            when {
                t >= 64 -> { val m = op - 1 - ((t shr 2) and 7) - (u(ip++) shl 3); copy(m, (t shr 5) + 1); state = t and 3 }
                t >= 32 -> { val n = if (t and 31 == 0) long(31) else t and 31
                    val d = u(ip) or (u(ip + 1) shl 8); ip += 2; copy(op - 1 - (d shr 2), n + 2); state = d and 3 }
                t >= 16 -> { val n = if (t and 7 == 0) long(7) else t and 7
                    val d = u(ip) or (u(ip + 1) shl 8); ip += 2
                    val m = op - ((t and 8) shl 11) - (d shr 2)
                    if (m == op) return if (op == plain) out else out.copyOf(op)
                    copy(m - 0x4000, n + 2); state = d and 3 }
                state == 0 -> { lit((if (t == 0) long(15) else t) + 3); state = 4; continue }
                state == 4 -> { copy(op - 1 - 0x0800 - (t shr 2) - (u(ip++) shl 2), 3); state = t and 3 }
                else -> { copy(op - 1 - (t shr 2) - (u(ip++) shl 2), 2); state = t and 3 }
            }
            if (state in 1..3) lit(state)
        }
        @Suppress("UNREACHABLE_CODE") return out
    }
}

/** RIPEMD-128 (Java has none): the key of MDX's turned-over list of headings. */
internal object Ripemd128 {
    private val R1 = intArrayOf(0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15, 7,4,13,1,10,6,15,3,12,0,9,5,2,14,11,8, 3,10,14,4,9,15,8,1,2,7,0,6,13,11,5,12, 1,9,11,10,0,8,12,4,13,3,7,15,14,5,6,2)
    private val R2 = intArrayOf(5,14,7,0,9,2,11,4,13,6,15,8,1,10,3,12, 6,11,3,7,0,13,5,10,14,15,8,12,4,9,1,2, 15,5,1,3,7,14,6,9,11,8,12,2,10,0,4,13, 8,6,4,1,3,11,15,0,5,12,2,13,9,7,10,14)
    private val S1 = intArrayOf(11,14,15,12,5,8,7,9,11,13,14,15,6,7,9,8, 7,6,8,13,11,9,7,15,7,12,15,9,11,7,13,12, 11,13,6,7,14,9,13,15,14,8,13,6,5,12,7,5, 11,12,14,15,14,15,9,8,9,14,5,6,8,6,5,12)
    private val S2 = intArrayOf(8,9,9,11,13,15,15,5,7,7,8,11,14,14,12,6, 9,13,15,7,12,8,9,11,7,7,12,7,6,15,13,11, 9,7,15,11,8,6,6,14,12,13,5,14,13,13,7,5, 15,5,8,11,14,14,6,14,6,9,12,9,12,5,15,8)
    private val K1 = intArrayOf(0, 0x5A827999, 0x6ED9EBA1, 0x8F1BBCDC.toInt())
    private val K2 = intArrayOf(0x50A28BE6, 0x5C4DD124, 0x6D703EF3, 0)
    private fun f(j: Int, x: Int, y: Int, z: Int) = when (j) { 0 -> x xor y xor z; 1 -> (x and y) or (x.inv() and z); 2 -> (x or y.inv()) xor z; else -> (x and z) or (y and z.inv()) }

    fun digest(m: ByteArray): ByteArray {
        val n = ((m.size + 8) / 64 + 1) * 64
        val b = m.copyOf(n); b[m.size] = 0x80.toByte()
        val bits = m.size * 8L; for (i in 0..7) b[n - 8 + i] = (bits ushr (8 * i)).toByte()
        val h = intArrayOf(0x67452301, 0xEFCDAB89.toInt(), 0x98BADCFE.toInt(), 0x10325476)
        for (o in 0 until n step 64) {
            val x = IntArray(16) { i -> (b[o + 4 * i].toInt() and 255) or (b[o + 4 * i + 1].toInt() and 255 shl 8) or (b[o + 4 * i + 2].toInt() and 255 shl 16) or (b[o + 4 * i + 3].toInt() and 255 shl 24) }
            fun line(r: IntArray, s: IntArray, k: IntArray, back: Boolean): IntArray {
                var a = h[0]; var bb = h[1]; var c = h[2]; var d = h[3]
                for (j in 0..63) {
                    val q = j / 16
                    val t = Integer.rotateLeft(a + f(if (back) 3 - q else q, bb, c, d) + x[r[j]] + k[q], s[j])
                    a = d; d = c; c = bb; bb = t
                }
                return intArrayOf(a, bb, c, d)
            }
            val l = line(R1, S1, K1, false); val r = line(R2, S2, K2, true)
            val t = h[1] + l[2] + r[3]
            h[1] = h[2] + l[3] + r[0]; h[2] = h[3] + l[0] + r[1]; h[3] = h[0] + l[1] + r[2]; h[0] = t
        }
        return ByteArray(16) { (h[it / 4] ushr (8 * (it % 4))).toByte() }
    }
}
