package com.brahmadeo.supertonic.tts.utils

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory

/** Index only destinations of links from the spine. A file full of notes may itself
 * be outside the spine. Never retain a book's DOM or follow a link over the network. */
internal class EpubNotes private constructor(
    private val affected: Set<String>,
    private val targets: Map<Target, String>
) {
    private data class Target(val path: String, val id: String)
    data class Note(val offset: Int, val text: String)
    data class Chapter(val text: String, val notes: List<Note>)

    companion object {
        private val blocks = setOf("p", "div", "section", "article", "aside", "blockquote", "br", "li",
            "h1", "h2", "h3", "h4", "h5", "h6", "tr", "pre", "header", "footer", "dt", "dd")
        private val ignored = setOf("head", "style", "script", "noscript", "svg")
        private val number = Regex("""[\[({]?\s*(?:\d{1,5}|[¹²³⁴⁵⁶⁷⁸⁹⁰*†‡]+)\s*[\])}.]?""")
        private val noteId = Regex("""(?i)(?:fn|n|note|footnote|endnote)(?:[-_:.].+|\d.*)?""")
        private val whitespace = Regex("""[\s\u00a0]+""")
        private val doctype = Regex("""(?i)<!DOCTYPE\s+[^>\[]*>""")
        private val entity = Regex("""&(?!(?:amp|lt|gt|quot|apos);)[a-zA-Z]+;""")

        private val numbered = blocks + "sup"
        private val headings = setOf("h1", "h2", "h3", "h4", "h5", "h6")
        private fun body(html: String): Element? {
            val xml = entity.replace(doctype.replace(html, "")) { BookConverter.stripMarkup(it.value) }
            if (xml.contains("<!DOCTYPE", true) || xml.contains("<!ENTITY", true)) return null
            return try {
                val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                parser.setEntityResolver { _, _ -> InputSource(StringReader("")) }
                val root = parser.parse(InputSource(StringReader(xml))).documentElement
                root.getElementsByTagName("body").item(0) as? Element
            } catch (_: Exception) { null } // malformed XHTML stays with Readium
        }

        private val Element.tag get() = tagName.substringAfter(':').lowercase()
        private fun Element.hasType(type: String) =
            type in getAttribute("epub:type").split(whitespace) || getAttribute("role") == "doc-$type"
        private fun Element.isNote() = tag == "aside" || hasType("footnote") || hasType("endnote")
        private fun Element.isBacklink() = hasType("backlink") ||
            (tag == "a" && getAttribute("href").contains('#') &&
                (number.matches(textContent.trim()) || textContent.trim() in setOf("↩", "↑", "↵", "↩︎")))
        private fun children(e: Element, visit: (Node) -> Unit) {
            var n = e.firstChild
            while (n != null) {
                visit(n)
                n = n.nextSibling
            }
        }
        private fun walk(e: Element, visit: (Element) -> Boolean) {
            if (e.tag in ignored || !visit(e)) return
            children(e) { if (it is Element) walk(it, visit) }
        }

        fun path(url: String): String {
            val local = url.substringBefore('#').replace(" ", "%20")
            return try { URI(local).normalize().rawPath ?: local } catch (_: Exception) { local }
        }
        private fun target(path: String, e: Element): Target? {
            val href = e.getAttribute("href").trim()
            if (e.tag != "a" || '#' !in href || e.hasType("backlink")) return null
            return try {
                val uri = URI(href.replace(" ", "%20"))
                if (uri.isAbsolute || uri.authority != null || uri.fragment.isNullOrBlank()) return null
                Target(if (uri.rawPath.isEmpty()) path else URI(path).resolve(uri).normalize().rawPath, uri.fragment)
            } catch (_: Exception) { null }
        }

        private fun noteText(root: Element): String {
            val text = StringBuilder()
            fun appendNode(n: Node) {
                if (n is Element) {
                    if (n.tag in ignored || n.isBacklink() || (n.tag in numbered && number.matches(n.textContent.trim()))) return
                    if (n.tag in blocks) text.append(' ')
                    children(n, ::appendNode)
                    if (n.tag in blocks) text.append(' ')
                } else if (n.nodeType == Node.TEXT_NODE || n.nodeType == Node.CDATA_SECTION_NODE) text.append(n.nodeValue)
            }
            appendNode(root)
            return whitespace.replace(text, " ").trim()
                .replaceFirst(Regex("""^(?:\[\d+]|\d+[.)])\s+"""), "")
        }

        suspend fun build(order: List<String>, read: suspend (String) -> String?): EpubNotes {
            val affected = mutableSetOf<String>()
            val refs = mutableMapOf<Target, MutableSet<String>>()
            val likely = mutableSetOf<Target>()
            for (path in order) {
                val html = read(path) ?: continue
                if ("data-tera-note=" in html) affected.add(path)
                if ('#' !in html || !html.contains("href", true)) continue
                val root = body(html) ?: continue
                walk(root) { e ->
                    if (e.tag == "nav" || e.isNote() || e.hasType("endnotes") || e.hasType("footnotes")) return@walk false
                    target(path, e)?.let { dest ->
                        refs.getOrPut(dest) { mutableSetOf() }.add(path)
                        val label = e.textContent.trim()
                        val mark = number.matches(label) && (dest.path == path || !label.all { it.isDigit() } ||
                            e.parentNode.nodeName == "sup" || e.getElementsByTagName("sup").length > 0)
                        if (e.hasType("noteref") || noteId.matches(dest.id) || mark) likely.add(dest)
                    }
                    true
                }
            }
            val targets = mutableMapOf<Target, String>()
            for (path in refs.keys.map { it.path }.distinct()) {
                val root = body(read(path) ?: continue) ?: continue
                walk(root) { e ->
                    val key = Target(path, e.getAttribute("id"))
                    val sources = refs[key] ?: return@walk true
                    if (!e.isNote() && (key !in likely || e.tag in headings || e.tag == "body" ||
                            (e.tag == "a" && e.hasAttribute("href")))) return@walk true
                    // A link back to the containing section is never a note.
                    val links = e.getElementsByTagName("a")
                    if ((0 until links.length).any { target(path, links.item(it) as Element) == key }) return@walk true
                    val text = noteText(e)
                    if (text.any { it.isLetterOrDigit() }) {
                        targets[key] = text
                        affected.addAll(sources)
                        affected.add(path)
                    }
                    true
                }
            }
            return EpubNotes(affected, targets)
        }
    }

    fun affects(path: String) = path in affected

    /** Markers last only until spelling correction so changed word lengths cannot move a note. */
    fun chapter(path: String, html: String, correct: (String) -> String = { it }): Chapter? {
        if (!affects(path)) return null
        val root = body(html) ?: return null
        val out = StringBuilder()
        val notes = ArrayList<String>()
        fun render(n: Node) {
            if (n !is Element) {
                if (n.nodeType == Node.TEXT_NODE || n.nodeType == Node.CDATA_SECTION_NODE)
                    out.append(whitespace.replace(n.nodeValue, " "))
                return
            }
            if (n.tag in ignored || Target(path, n.getAttribute("id")) in targets) return
            val embedded = n.getAttribute("data-tera-note").takeIf { it.isNotBlank() }
            val note = embedded ?: target(path, n)?.let { targets[it] }
            if (note != null) {
                // A noteref may wrap the actual word instead of a number.
                val label = n.textContent.trim()
                if (label.any { it.isLetter() } && !number.matches(label)) out.append(label)
                out.append('\u0001')
                notes.add(note)
                return
            }
            if (n.tag in blocks) out.append('\n')
            children(n, ::render)
            if (n.tag in blocks) out.append('\n')
        }
        render(root)
        val main = out.lineSequence().map { whitespace.replace(it, " ").trim() }
            .filter { it.isNotEmpty() }.joinToString("\n\n")
        val fixed = correct(main)
        val links = ArrayList<Note>()
        val clean = buildString {
            for (c in fixed) {
                if (c == '\u0001') links.add(Note(length, notes[links.size]))
                else append(c)
            }
        }
        return Chapter(clean.trimEnd(), links)
    }
}
