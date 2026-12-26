package com.brahmadeo.supertonic.tts.utils

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Converts FB2 (plain or inside .zip), FB3 and TXT books into a minimal
 * EPUB 3 so the existing Readium-based reader can open them unchanged.
 *
 * Pure JVM: DOM XML + java.util.zip, no Android classes.
 */
object BookConverter {

    class Chapter(var title: String, val paragraphs: MutableList<String> = mutableListOf()) {
        val textLength: Int get() = paragraphs.sumOf { noteMark.replace(it, "").length }
    }

    /** [cover]: the book's cover picture (FB2 <coverpage>), [coverMime] its type ("image/jpeg"). */
    class Book(val title: String, val author: String, val chapters: List<Chapter>,
               val cover: ByteArray? = null, val coverMime: String? = null,
               val notes: List<String> = emptyList())

    /**
     * Marks an EPUB made by this converter that keeps the cover (2: since 1.6.19). Books converted
     * before have no cover — the FB2 is gone after conversion — and are converted again when the
     * same file is opened once more ([outdated]).
     */
    private const val CONVERTER_MARK = "teratts-converter"
    /** 4 keeps FB2 notes when the original book is imported again; 5 parts paragraphs pages long (3.15). */
    private const val CONVERTER_VERSION = 5

    /** A paragraph longer than this (a .txt written in one line) is parted at sentence ends, [PART] letters or so each. */
    private const val LONG_PARAGRAPH = 6000
    private const val PART = 1200

    /** 3.15: a text all in one line (or a few) came as one paragraph of the whole book: no chapters, nothing to scroll. */
    fun partLong(p: String): List<String> {
        if (p.length <= LONG_PARAGRAPH) return listOf(p)
        val out = ArrayList<String>()
        var from = 0
        while (p.length - from > LONG_PARAGRAPH / 2) {
            var at = -1
            var i = from + PART
            // the end of a sentence: a full stop (with a quote after it or not), a space, a capital or a dash
            while (i < minOf(p.length - 1, from + 3 * PART)) {
                if (p[i] == ' ' && (p[i - 1] in ".!?…" || (p[i - 1] in "»\"”)" && p[i - 2] in ".!?…")) &&
                    (p[i + 1].isUpperCase() || p[i + 1] in "—–-«\"“")) { at = i; break }
                i++
            }
            // no sentence end in sight: at a space; no space either — where it is
            if (at < 0) at = p.indexOf(' ', from + PART).takeIf { it in 0 until from + 3 * PART } ?: (from + 3 * PART).coerceAtMost(p.length)
            // never inside a surrogate pair
            if (at < p.length && at > 0 && p[at].isLowSurrogate()) at--
            p.substring(from, at).trim().takeIf { it.isNotEmpty() }?.let { out.add(it) }
            from = at
        }
        p.substring(from).trim().takeIf { it.isNotEmpty() }?.let { out.add(it) }
        return out
    }

    /** An EPUB this converter made before covers were kept: convert the book again if its file is at hand. */
    fun outdated(epub: File, fb2: Boolean = false): Boolean = try {
        ZipFile(epub).use { z ->
            val opf = z.getEntry("OEBPS/content.opf")?.let { e -> z.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) } } ?: return false
            if (!opf.contains("urn:teratts:")) return false
            if (!opf.contains(CONVERTER_MARK)) return true
            val version = Regex("name=\"$CONVERTER_MARK\" content=\"(\\d+)\"").find(opf)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (fb2 && version < 4) return true
            // made before 3 of a .txt cut by blank lines only: a paragraph pages long (a whole talk in
            // one) — made again. Only such books: an FB2 with its own paragraphs stays as it is
            if (version < 3 && z.entries().asSequence()
                    .filter { it.name.startsWith("OEBPS/") && it.name.endsWith(".xhtml") && it.name != "OEBPS/nav.xhtml" }
                    .take(40)
                    .any { e -> z.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) }
                        .split("</p>").any { seg -> seg.length - seg.lastIndexOf("<p").coerceAtLeast(0) > 2500 } }
            ) return true
            // a text made of a .txt in a wrong encoding ("Âàñèëèé", «����»): made again, now read right
            val firstChapters = z.entries().asSequence()
                .filter { it.name.startsWith("OEBPS/") && it.name.endsWith(".xhtml") && it.name != "OEBPS/nav.xhtml" }
                .take(2).toList()
            if (firstChapters.any { e ->
                val head = z.getInputStream(e).use { i -> ByteArray(8192).let { b -> String(b, 0, maxOf(i.read(b), 0), Charsets.UTF_8) } }
                TextEncoding.looksBroken(head.replace(Regex("<[^>]*>"), " "))
            }) return true
            // HTML tags left in the text of a .txt ("&lt;h2&gt;6.&lt;/h2&gt;" in the chapters): made again,
            // now without them; up to 4 MB of chapters looked through, the first one found is enough
            // a whole tag (closed, as stripMarkup takes it): a lone "<a" in the text must not make the
            // book "outdated" at every opening
            val escapedTag = Regex("&lt;/?(a|p|br|h[1-6]|ul|ol|li|div|center|pre|font|i|b)\\b(?:(?!&lt;|&gt;).){0,300}&gt;", RegexOption.IGNORE_CASE)
            var seen = 0L
            z.entries().asSequence()
                .filter { it.name.startsWith("OEBPS/") && it.name.endsWith(".xhtml") && it.name != "OEBPS/nav.xhtml" }
                .takeWhile { seen < 4L * 1024 * 1024 }
                .any { e -> seen += e.size.coerceAtLeast(0); escapedTag.containsMatchIn(z.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) }) }
        }
    } catch (e: Exception) { false }

    /** The version of this converter that made [epub] (0 — before versions were kept, null — not its book). */
    fun madeBy(epub: File): Int? = try {
        ZipFile(epub).use { z ->
            z.getEntry("OEBPS/content.opf")?.let { e -> z.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) } }
                ?.takeIf { "urn:teratts:" in it }
                ?.let { Regex("name=\"$CONVERTER_MARK\" content=\"(\\d+)\"").find(it)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }
        }
    } catch (e: Exception) { 0 }

    /** A .txt made into a book before 5 (one paragraph for the whole text, a control character in a heading). */
    fun oldText(epub: File): Boolean = (madeBy(epub) ?: 5) < 5

    /** Lower-case format tag by file name / content, or null if not convertible. */
    fun detectFormat(fileName: String, header: ByteArray): String? {
        val name = fileName.lowercase()
        val head = String(header, Charsets.ISO_8859_1)
        return when {
            name.endsWith(".fb2") -> "fb2"
            name.endsWith(".fb2.zip") -> "fb2zip"
            name.endsWith(".fb3") -> "fb3"
            name.endsWith(".txt") -> "txt"
            name.endsWith(".zip") -> "fb2zip" // checked for an .fb2 member later
            head.contains("<FictionBook") -> "fb2"
            else -> null
        }
    }

    /**
     * A ZIP whose file names may be in CP866 (fb2.zip from Russian libraries, made on
     * Windows): Java reads names as UTF-8 and fails on such an archive.
     */
    fun openZip(file: File): ZipFile {
        try {
            val z = ZipFile(file)
            try { z.entries().asSequence().forEach { it.name }; return z } catch (e: Exception) { z.close(); throw e }
        } catch (e: Exception) {
            return ZipFile(file, Charset.forName("CP866"))
        }
    }

    /** Names of the files in a ZIP (any name encoding). */
    fun zipEntryNames(file: File): List<String> = openZip(file).use { z -> z.entries().asSequence().map { it.name }.toList() }

    /**
     * Convert [source] into [target] (.epub). [title]: the book's own file name, for a book
     * that does not name itself (TXT, an FB2 without <book-title>). Throws on failure.
     */
    fun convert(source: File, format: String, target: File, title: String? = null) {
        val parsed = when (format) {
            "fb2" -> parseFb2(source.readBytes(), source.nameWithoutExtension)
            "fb2zip" -> {
                openZip(source).use { zip ->
                    val entry = zip.entries().asSequence().firstOrNull { it.name.lowercase().endsWith(".fb2") }
                        ?: throw IllegalArgumentException("no .fb2 inside the archive")
                    parseFb2(zip.getInputStream(entry).readBytes(), File(entry.name).nameWithoutExtension)
                }
            }
            "fb3" -> parseFb3(source)
            "txt" -> parseTxt(source)
            else -> throw IllegalArgumentException("unsupported format $format")
        }
        // the imported copy is called book_<hash>: that is no title for the library
        val unnamed = parsed.title.isBlank() || parsed.title == source.nameWithoutExtension || parsed.title.startsWith("book_")
        val book = if (unnamed && !title.isNullOrBlank()) Book(title, parsed.author, parsed.chapters, parsed.cover, parsed.coverMime, parsed.notes) else parsed
        writeEpub(postprocess(book), target)
    }

    // ------------------------------------------------------------------ FB2

    private fun parseXml(bytes: ByteArray): Element {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        factory.isValidating = false
        try { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) } catch (e: Exception) {}
        try { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) } catch (e: Exception) {}
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
        return doc.documentElement
    }

    private fun localName(n: Node): String = n.nodeName.substringAfter(':')

    private fun children(e: Element): List<Element> {
        val out = ArrayList<Element>()
        val list = e.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) out.add(n as Element)
        }
        return out
    }

    private fun firstDescendant(e: Element, vararg path: String): Element? {
        var cur: Element = e
        for (name in path) {
            cur = children(cur).firstOrNull { localName(it) == name } ?: return null
        }
        return cur
    }

    /** Text without footnote links and <sup>. */
    private fun inlineText(e: Element): String {
        val sb = StringBuilder()
        val list = e.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            when (n.nodeType) {
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> sb.append(n.nodeValue)
                Node.ELEMENT_NODE -> {
                    val el = n as Element
                    val name = localName(el)
                    val isNote = name == "a" && (el.getAttribute("type").contains("note"))
                    if (name == "sup") noteMark.findAll(el.textContent).forEach { sb.append(it.value) }
                    else if (!isNote) sb.append(inlineText(el))
                }
            }
        }
        return cleanWs(sb.toString())
    }

    private fun paragraphsOf(e: Element, out: MutableList<String>) {
        for (ch in children(e)) {
            when (localName(ch)) {
                "p", "v", "subtitle", "text-author" -> inlineText(ch).takeIf { it.isNotEmpty() }?.let { out.add(it) }
                "poem", "stanza", "cite", "epigraph", "table", "tr", "td", "th" -> paragraphsOf(ch, out)
                else -> {}
            }
        }
    }

    private fun titleOf(e: Element): String {
        val parts = ArrayList<String>()
        paragraphsOf(e, parts)
        if (parts.isEmpty()) parts.add(inlineText(e))
        return parts.filter { it.isNotEmpty() }.joinToString(". ")
    }

    private fun walkSection(sec: Element, chapters: MutableList<Chapter>) {
        var title = ""
        var cur: Chapter? = null
        for (ch in children(sec)) {
            when (localName(ch)) {
                "title" -> title = titleOf(ch)
                "section" -> {
                    if (cur == null && title.isNotEmpty()) {
                        chapters.add(Chapter(title)) // part heading; merged into the next chapter
                        title = ""
                    }
                    cur = null
                    walkSection(ch, chapters)
                }
                "image", "annotation" -> {}
                else -> {
                    val paras = ArrayList<String>()
                    when (localName(ch)) {
                        "p", "subtitle", "text-author", "v" -> inlineText(ch).takeIf { it.isNotEmpty() }?.let { paras.add(it) }
                        else -> paragraphsOf(ch, paras)
                    }
                    if (paras.isNotEmpty()) {
                        if (cur == null) {
                            cur = Chapter(title)
                            title = ""
                            chapters.add(cur)
                        }
                        cur.paragraphs.addAll(paras)
                    }
                }
            }
        }
        if (cur == null && title.isNotEmpty()) chapters.add(Chapter(title))
    }

    // Temporary marks survive merging and splitting chapters. XML 1.0 cannot contain U+0001.
    private val noteMark = Regex("""\x01(\d+)\x01""")

    private fun preserveNotes(root: Element, body: Element): List<String> {
        val byId = HashMap<String, Int>()
        val notes = ArrayList<String>()
        fun collect(section: Element) {
            val id = section.getAttribute("id")
            if (id.isNotEmpty()) {
                val parts = ArrayList<String>()
                paragraphsOf(section, parts) // exclude the number in <title>
                val text = parts.joinToString(" ").ifEmpty {
                    children(section).filterNot { localName(it) in setOf("title", "section") }
                        .joinToString(" ") { inlineText(it) }.ifEmpty {
                            if (children(section).isEmpty()) inlineText(section) else ""
                        }
                }.trim()
                if (text.isNotEmpty()) {
                    byId[id] = notes.size
                    notes.add(text)
                }
            }
            children(section).filter { localName(it) == "section" }.forEach { collect(it) }
        }
        children(root).filter { localName(it) == "body" &&
            it.getAttribute("name").lowercase() in setOf("notes", "comments", "footnotes") }.forEach { collect(it) }
        if (notes.isEmpty()) return notes
        fun mark(parent: Element) {
            for (child in children(parent)) {
                if (localName(child) == "a" && child.getAttribute("type").contains("note")) {
                    val attrs = child.attributes
                    val href = (0 until attrs.length).map { attrs.item(it) }.firstOrNull { localName(it) == "href" }?.nodeValue
                    val number = byId[href?.removePrefix("#") ?: ""] ?: continue
                    parent.replaceChild(parent.ownerDocument.createTextNode("\u0001$number\u0001"), child)
                } else mark(child)
            }
        }
        mark(body)
        return notes
    }

    fun parseFb2(bytes: ByteArray, fallbackTitle: String): Book {
        val root = parseXml(bytes)
        var title = fallbackTitle
        var author = ""
        firstDescendant(root, "description", "title-info")?.let { info ->
            firstDescendant(info, "book-title")?.let { inlineText(it).takeIf { t -> t.isNotEmpty() }?.let { t -> title = t } }
            firstDescendant(info, "author")?.let { a ->
                val first = firstDescendant(a, "first-name")?.let { inlineText(it) } ?: ""
                val last = firstDescendant(a, "last-name")?.let { inlineText(it) } ?: ""
                author = cleanWs("$first $last")
            }
        }
        val chapters = ArrayList<Chapter>()
        val body = children(root).firstOrNull { localName(it) == "body" && it.getAttribute("name").lowercase() !in setOf("notes", "comments", "footnotes") }
            ?: throw IllegalArgumentException("FB2 without <body>")
        val notes = preserveNotes(root, body)
        walkSection(body, chapters)
        val (cover, mime) = fb2Cover(root) ?: (null to null)
        return Book(title, author, chapters, cover, mime, notes)
    }

    /** <coverpage><image l:href="#cover.jpg"/></coverpage> → the <binary id="cover.jpg"> it points to. */
    private fun fb2Cover(root: Element): Pair<ByteArray, String>? = try {
        val page = firstDescendant(root, "description", "title-info", "coverpage")
        val image = page?.let { p -> children(p).firstOrNull { localName(it) == "image" } }
        val href = image?.let { img ->
            val attrs = img.attributes
            (0 until attrs.length).map { attrs.item(it) }.firstOrNull { it.nodeName.substringAfter(':') == "href" }?.nodeValue
        }?.removePrefix("#")
        val binary = href?.let { id -> children(root).firstOrNull { localName(it) == "binary" && it.getAttribute("id") == id } }
        binary?.let { b ->
            val bytes = java.util.Base64.getMimeDecoder().decode(b.textContent.trim())
            val type = b.getAttribute("content-type").lowercase().ifEmpty {
                if (bytes.size > 3 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte()) "image/png" else "image/jpeg"
            }
            if (bytes.size > 100 && (type == "image/jpeg" || type == "image/jpg" || type == "image/png")) bytes to (if (type == "image/png") type else "image/jpeg") else null
        }
    } catch (e: Exception) { null }

    // ------------------------------------------------------------------ FB3

    fun parseFb3(file: File): Book {
        openZip(file).use { zip ->
            val bodyEntry = zip.entries().asSequence().firstOrNull { it.name.lowercase().endsWith("body.xml") }
                ?: throw IllegalArgumentException("FB3 without body.xml")
            val descEntry = zip.entries().asSequence().firstOrNull { it.name.lowercase().endsWith("description.xml") }
            var title = file.nameWithoutExtension
            var author = ""
            if (descEntry != null) {
                try {
                    val d = parseXml(zip.getInputStream(descEntry).readBytes())
                    firstDescendant(d, "title", "main")?.let { inlineText(it).takeIf { t -> t.isNotEmpty() }?.let { t -> title = t } }
                    firstDescendant(d, "fb3-relations", "subject")?.let { s ->
                        val first = firstDescendant(s, "first-name")?.let { inlineText(it) } ?: ""
                        val last = firstDescendant(s, "last-name")?.let { inlineText(it) } ?: ""
                        author = cleanWs("$first $last")
                    }
                } catch (e: Exception) {}
            }
            val body = parseXml(zip.getInputStream(bodyEntry).readBytes())
            val chapters = ArrayList<Chapter>()
            walkSection(body, chapters)
            return Book(title, author, chapters)
        }
    }

    // ------------------------------------------------------------------ TXT

    private val HTML_TAG = Regex("""</?(a|p|br|h[1-6]|ul|ol|li|div|span|i|b|em|strong|center|pre|font|dd|dt|dl|blockquote|hr|tt|small|big|sup|sub|u|table|tr|td|img|html|body|head|title|meta)\b[^<>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_HEADING = Regex("""<h[1-6]\b[^>]*>(.*?)</h[1-6]\s*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private const val HEADING_MARK = "\u0002"
    private val ENTITIES = mapOf("nbsp" to " ", "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "laquo" to "«", "raquo" to "»", "mdash" to "—", "ndash" to "–", "hellip" to "…", "shy" to "", "copy" to "©",
        "bdquo" to "„", "ldquo" to "“", "rdquo" to "”", "lsquo" to "‘", "rsquo" to "’", "minus" to "−", "deg" to "°", "times" to "×")

    /** HTML markup out of a piece of text: comments, tags, character entities as characters. */
    fun stripMarkup(s: String): String = s
        .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), " ")
        .replace(Regex("&(#[0-9]{1,6}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z]{2,8});")) { m ->
            val e = m.groupValues[1]
            when {
                e.startsWith("#x") || e.startsWith("#X") -> e.drop(2).toIntOrNull(16)?.takeIf { it in 1..0x10FFFF }?.let { String(Character.toChars(it)) } ?: m.value
                e.startsWith("#") -> e.drop(1).toIntOrNull()?.takeIf { it in 1..0x10FFFF }?.let { String(Character.toChars(it)) } ?: m.value
                else -> ENTITIES[e.lowercase()] ?: m.value
            }
        }
        .replace(HTML_TAG, " ")

    private val TXT_TERMINAL = ".!?…:;»\"”)'"

    /**
     * A .txt's paragraphs. Only blank lines used to part them: a lib.ru text — a paragraph begins with
     * an indented line, a long one goes on over several lines, blank lines few — came as a handful
     * of pages-long paragraphs; the lines of a talk ran into one another, a chapter "began in its
     * middle", a line with no full stop ran into the next (4PDA, 11.2026). Now:
     *  - a blank line always ends a paragraph;
     *  - indented text (a fifth of the lines or more, not all): an indented line begins a paragraph,
     *    the lines under it go on with it;
     *  - otherwise a line goes on with the one before only if that one ends with no full stop (.!?…:;»)
     *    and this one goes on in lower case ("…перенесённый / на следующую строку"); a line in capitals,
     *    a dash with a capital («- Спасибо»), a line after a full stop — a new paragraph.
     */
    fun txtParagraphs(text: String): List<String> {
        val lines = text.split('\n')
        var nonEmpty = 0; var indented = 0
        for (l in lines) if (l.isNotBlank()) { nonEmpty++; if (l[0] == ' ' || l[0] == '\t' || l[0] == '\u3000') indented++ }
        val byIndent = indented * 5 >= nonEmpty && indented * 10 < nonEmpty * 9
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var prev = ""
        fun flush() { if (cur.isNotEmpty()) out.add(cur.toString()); cur.setLength(0) }
        for (l in lines) {
            if (l.isBlank()) { flush(); prev = ""; continue }
            val t = l.trim()
            val newPara = when {
                cur.isEmpty() -> true
                byIndent -> l[0] == ' ' || l[0] == '\t' || l[0] == '\u3000'
                else -> (prev.trimEnd().lastOrNull()?.let { it in TXT_TERMINAL } ?: true) ||
                    !(t.firstOrNull { it.isLetter() }?.isLowerCase() ?: false)
            }
            if (newPara) flush()
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(t)
            prev = t
        }
        flush()
        return out
    }

    private val txtHeading = Regex("^(глава|часть|книга|пролог|эпилог|chapter|part|prologue|epilogue)\\b.{0,70}$", RegexOption.IGNORE_CASE)

    /** A .txt file's text in whatever encoding it came: UTF-8/16, windows-1251, KOI8-R, DOS (TextEncoding). */
    fun decodeText(bytes: ByteArray): String = CONTROLS.replace(TextEncoding.decode(bytes).removePrefix("\uFEFF"), "")

    fun parseTxt(file: File): Book {
        var text = decodeText(file.readBytes()).replace("\r\n", "\n").replace('\r', '\n')
        // a .txt with HTML in it (lib.ru: "<ul><a name=8></a><h2>6.</h2></ul>" between the parts) —
        // the tags were shown and read aloud (4PDA, 11.2026): headings become chapters, the rest goes
        val html = HTML_TAG.findAll(text).take(2).count() >= 2
        if (html) text = HTML_HEADING.replace(text) { m -> "\n\n" + HEADING_MARK + stripMarkup(m.groupValues[1]) + "\n\n" }
        val blocks = txtParagraphs(text)
        val chapters = ArrayList<Chapter>()
        var cur: Chapter? = null
        for (b in blocks) {
            val t = cleanWs(if (html) stripMarkup(b) else b)
            if (t.isEmpty()) continue
            if (t.startsWith(HEADING_MARK)) {
                val title = t.removePrefix(HEADING_MARK).trim()
                if (title.isEmpty()) continue
                cur = Chapter(title)
                chapters.add(cur)
                continue
            }
            if (txtHeading.matches(t)) {
                cur = Chapter(t)
                chapters.add(cur)
                continue
            }
            if (cur == null) {
                cur = Chapter("")
                chapters.add(cur)
            }
            cur.paragraphs.add(t)
        }
        return Book(file.nameWithoutExtension, "", chapters)
    }

    // ------------------------------------------------------------ structure

    private const val MAX_CHAPTER_CHARS = 40_000

    fun postprocess(book: Book): Book {
        // HTML tags left in the text of any format (a .txt or FB2 made of lib.ru's HTML): out — they
        // were read aloud; and a book with them is made again on opening (outdated), so none may stay
        for (c in book.chapters) {
            for (i in c.paragraphs.indices) {
                val p = c.paragraphs[i]
                if (p.indexOf('<') >= 0 || p.indexOf('&') >= 0) c.paragraphs[i] = cleanWs(stripMarkup(p))
            }
            c.paragraphs.removeAll { it.isEmpty() }
            if (c.paragraphs.any { it.length > LONG_PARAGRAPH }) {
                val parted = c.paragraphs.flatMap { partLong(it) }
                c.paragraphs.clear(); c.paragraphs.addAll(parted)
            }
            if (c.title.indexOf('<') >= 0 || c.title.indexOf('&') >= 0) c.title = cleanWs(stripMarkup(c.title))
        }
        // merge empty / tiny chapters into the following one
        val merged = ArrayList<Chapter>()
        var carryTitle = ""
        val carryParas = ArrayList<String>()
        val src = book.chapters
        for ((i, c) in src.withIndex()) {
            if (c.textLength < 300 && i != src.lastIndex) {
                if (c.paragraphs.isEmpty()) {
                    carryTitle = joinTitles(carryTitle, c.title)
                } else {
                    if (c.title.isNotEmpty()) carryParas.add(c.title)
                    carryParas.addAll(c.paragraphs)
                }
                continue
            }
            val ch = Chapter(joinTitles(carryTitle, c.title))
            ch.paragraphs.addAll(carryParas)
            ch.paragraphs.addAll(c.paragraphs)
            merged.add(ch)
            carryTitle = ""
            carryParas.clear()
        }
        if (carryTitle.isNotEmpty() || carryParas.isNotEmpty()) {
            if (merged.isEmpty()) {
                val ch = Chapter(carryTitle); ch.paragraphs.addAll(carryParas); merged.add(ch)
            } else {
                if (carryTitle.isNotEmpty()) merged.last().paragraphs.add(carryTitle)
                merged.last().paragraphs.addAll(carryParas)
            }
        }
        // split very long chapters
        val out = ArrayList<Chapter>()
        for (c in merged) {
            if (c.textLength <= MAX_CHAPTER_CHARS) { out.add(c); continue }
            var part = Chapter(c.title); var size = 0; var n = 1
            for (p in c.paragraphs) {
                val length = noteMark.replace(p, "").length
                if (size + length > MAX_CHAPTER_CHARS && part.paragraphs.isNotEmpty()) {
                    out.add(part); n++
                    part = Chapter(if (c.title.isEmpty()) "" else "${c.title} ($n)"); size = 0
                }
                part.paragraphs.add(p); size += length
            }
            out.add(part)
        }
        if (out.isEmpty()) throw IllegalArgumentException("no text found in the book")
        // untitled chapters get a number
        out.forEachIndexed { i, c -> if (c.title.isEmpty()) c.title = "${i + 1}" }
        return Book(book.title, book.author, out, book.cover, book.coverMime, book.notes)
    }

    private fun joinTitles(a: String, b: String): String =
        if (a.isEmpty()) b else if (b.isEmpty()) a else "${a.trimEnd('.')}. $b"

    private fun cleanWs(s: String): String =
        s.replace('\u00A0', ' ').replace("\u00AD", "").replace(Regex("\\s+"), " ").trim()

    /**
     * 3.15: control characters (0x00, 0x1A at a DOS text's end, marks of a scan) are not allowed in an EPUB's files:
     * one in a heading and the whole book would not open. Taken out of a .txt as it is read (this converter's own
     * marks, 0x01 and 0x02, come after) and of what is written.
     */
    private val CONTROLS = Regex("[\\u0000-\\u0008\\u000E-\\u001F\\u007F\\uFFFE\\uFFFF]")

    // ---------------------------------------------------------------- EPUB

    private fun esc(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    fun writeEpub(book: Book, target: File) {
        target.parentFile?.mkdirs()
        val tmp = File(target.path + ".part")
        ZipOutputStream(FileOutputStream(tmp)).use { zip ->
            // mimetype must be first and stored uncompressed
            val mime = "application/epub+zip".toByteArray(Charsets.US_ASCII)
            val e = ZipEntry("mimetype")
            e.method = ZipEntry.STORED
            e.size = mime.size.toLong()
            e.compressedSize = mime.size.toLong()
            e.crc = CRC32().also { it.update(mime) }.value
            zip.putNextEntry(e); zip.write(mime); zip.closeEntry()

            fun put(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name)); zip.write(CONTROLS.replace(content, "").toByteArray(Charsets.UTF_8)); zip.closeEntry()
            }

            put("META-INF/container.xml", """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>
""")
            // Empty spans keep the default Readium text and the reading order unchanged.
            fun paragraph(text: String) = noteMark.replace(esc(text)) { match ->
                val note = book.notes.getOrNull(match.groupValues[1].toIntOrNull() ?: -1)
                if (note == null) "" else """<span data-tera-note="${esc(note)}"></span>"""
            }
            fun heading(text: String) = esc(noteMark.replace(text, ""))
            val ids = book.chapters.indices.map { "ch%03d".format(it + 1) }
            // the cover, for the library and for the saved audio files (players show it)
            val cover = book.cover?.takeIf { book.coverMime != null }
            val coverFile = if (book.coverMime == "image/png") "cover.png" else "cover.jpg"
            for ((i, c) in book.chapters.withIndex()) {
                val sb = StringBuilder()
                sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>")
                    .append(heading(c.title)).append("</title></head><body>\n")
                if (c.title.isNotEmpty()) sb.append("<h2>").append(paragraph(c.title)).append("</h2>\n")
                for (p in c.paragraphs) sb.append("<p>").append(paragraph(p)).append("</p>\n")
                sb.append("</body></html>\n")
                put("OEBPS/${ids[i]}.xhtml", sb.toString())
            }
            val nav = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\"><head><title>")
                .append(esc(book.title)).append("</title></head><body><nav epub:type=\"toc\"><ol>\n")
            for ((i, c) in book.chapters.withIndex()) nav.append("<li><a href=\"${ids[i]}.xhtml\">").append(heading(c.title)).append("</a></li>\n")
            nav.append("</ol></nav></body></html>\n")
            put("OEBPS/nav.xhtml", nav.toString())

            val ncx = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\" version=\"2005-1\"><head><meta name=\"dtb:uid\" content=\"teratts-book\"/></head><docTitle><text>")
                .append(esc(book.title)).append("</text></docTitle><navMap>\n")
            for ((i, c) in book.chapters.withIndex())
                ncx.append("<navPoint id=\"np${i + 1}\" playOrder=\"${i + 1}\"><navLabel><text>").append(heading(c.title))
                    .append("</text></navLabel><content src=\"${ids[i]}.xhtml\"/></navPoint>\n")
            ncx.append("</navMap></ncx>\n")
            put("OEBPS/toc.ncx", ncx.toString())

            val opf = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"uid\">\n<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">\n")
                .append("<dc:identifier id=\"uid\">urn:teratts:").append(System.currentTimeMillis()).append("</dc:identifier>\n")
                .append("<dc:title>").append(esc(book.title)).append("</dc:title>\n")
                .append("<dc:language>ru</dc:language>\n")
            if (book.author.isNotEmpty()) opf.append("<dc:creator>").append(esc(book.author)).append("</dc:creator>\n")
            if (cover != null) opf.append("<meta name=\"cover\" content=\"cover-image\"/>\n")
            opf.append("<meta name=\"$CONVERTER_MARK\" content=\"$CONVERTER_VERSION\"/>\n")
            opf.append("<meta property=\"dcterms:modified\">2026-01-01T00:00:00Z</meta>\n</metadata>\n<manifest>\n")
                .append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>\n")
                .append("<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>\n")
            if (cover != null) opf.append("<item id=\"cover-image\" href=\"$coverFile\" media-type=\"${book.coverMime}\" properties=\"cover-image\"/>\n")
            for (id in ids) opf.append("<item id=\"$id\" href=\"$id.xhtml\" media-type=\"application/xhtml+xml\"/>\n")
            opf.append("</manifest>\n<spine toc=\"ncx\">\n")
            for (id in ids) opf.append("<itemref idref=\"$id\"/>\n")
            opf.append("</spine>\n</package>\n")
            if (cover != null) {
                zip.putNextEntry(ZipEntry("OEBPS/$coverFile")); zip.write(cover); zip.closeEntry()
            }
            put("OEBPS/content.opf", opf.toString())
        }
        if (!tmp.renameTo(target)) throw java.io.IOException("rename failed: $tmp")
    }
}
