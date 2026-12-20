package com.brahmadeo.supertonic.tts.utils

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class FootnotesTest {
    private fun html(body: String) = """<html xmlns:epub="http://www.idpf.org/2007/ops"><body>$body</body></html>"""
    private fun index(files: Map<String, String>, order: List<String> = files.keys.toList()) =
        runBlocking { EpubNotes.build(order) { files[it] } }

    @Test fun convertedFb2KeepsReferencesThroughChapterMerging() {
        val xml = """<FictionBook xmlns:l="http://www.w3.org/1999/xlink">
            <body><section><p>Лодка<a l:href="#n1" type="note">[1]</a> пришла.</p></section>
            <section><p>Белый <emphasis>парус</emphasis><sup><a type="note" l:href="#n2">2</a></sup> блестел.<a type="note" l:href="#missing">3</a></p></section></body>
            <body name="notes"><section id="n2"><p>Цвет маяка</p></section>
            <section id="n1"><title><p>1</p></title><p>Старая <strong>шлюпка</strong>.</p><p>Из сосны.</p></section></body>
            </FictionBook>"""
        val book = BookConverter.postprocess(BookConverter.parseFb2(xml.toByteArray(), "Пристань"))
        val file = File.createTempFile("notes", ".epub").apply { deleteOnExit() }
        BookConverter.writeEpub(book, file)
        val path = "OEBPS/ch001.xhtml"
        val page = ZipFile(file).use { z -> z.getInputStream(z.getEntry(path)).bufferedReader().readText() }
        val chapter = index(mapOf(path to page)).chapter(path, page)!!
        assertEquals("1\n\nЛодка пришла.\n\nБелый парус блестел.", chapter.text)
        assertEquals(listOf("Старая шлюпка. Из сосны.", "Цвет маяка"), chapter.notes.map { it.text })
        assertEquals("Лодка", chapter.text.take(chapter.notes.first().offset).substringAfterLast('\n'))
    }

    @Test fun severalNotesInOrderAndMainTextRanges() {
        val html = html("""<p>Ветер<a href="#note1">1</a> качал лодку<a epub:type="noteref" href="#other">[2]</a>. Маяк горел.</p>
            <aside id="note1"><p>Северный</p></aside><div id="other"><p>Из липы.</p></div>""")
        val c = index(mapOf("p" to html)).chapter("p", html)!!
        assertEquals("Ветер качал лодку. Маяк горел.", c.text)
        val chunks = NotePhrases.split(c.text, c.notes) { listOf(it) }
        assertEquals(listOf("Ветер качал лодку.", "Примечание.", "Северный.", "Конец примечания.",
            "Примечание.", "Из липы.", "Конец примечания.", "Маяк горел."), chunks)
        val ranges = DialogueAnalyzer2.locateRanges(c.text, chunks)
        for (i in 1..6) {
            assertEquals(0, chunks.mainPhrase(i))
            assertEquals(ranges[0], ranges[i])
        }
        assertEquals("Маяк горел.", c.text.substring(ranges.last()!!))
        val times = PhraseTimes(LongArray(chunks.size + 1) { it * 100L }, 100)
        assertEquals(0, chunks.mainPhrase(times.pointAt(5.5).phrase))
        assertEquals(7, chunks.mainPhrase(times.pointAt(7.2).phrase))
    }

    @Test fun crossFileEndnoteKeepsUnreferencedSiblingAndIgnoresReturnLink() {
        val a = html("""<p>Сигнал.<a id="r" epub:type="noteref" href="../end/n.xhtml#same">*</a> Ответ.</p>""")
        val b = html("""<section epub:type="endnotes"><aside id="same" epub:type="endnote">
            <a href="../text/a.xhtml#r" epub:type="backlink">↩</a>Три огня!</aside><p id="free">Ещё запись.</p></section>""")
        val files = mapOf("text/a.xhtml" to a, "end/n.xhtml" to b)
        val notes = index(files)
        val c = notes.chapter("text/a.xhtml", a)!!
        assertEquals("Ещё запись.", notes.chapter("end/n.xhtml", b)!!.text)
        assertEquals(listOf("Сигнал.", "Примечание.", "Три огня!", "Конец примечания.", "Ответ."),
            NotePhrases.split(c.text, c.notes) { listOf(it) })
        assertEquals(c, index(files, listOf("text/a.xhtml")).chapter("text/a.xhtml", a))
    }

    @Test fun unresolvedAndOrdinaryLinksStayWithReadium() {
        val page = html("""<p><a href="#next">Далее</a> <a epub:type="noteref" href="#lost">1</a></p>
            <p id="next">Другая глава.</p><aside id="unused">Важная запись.</aside>""")
        assertNull(index(mapOf("a" to page)).chapter("a", page))
        assertEquals(listOf("Текст[1]."), NotePhrases.split("Текст[1].", emptyList()) { listOf(it) })
    }

    @Test fun paragraphAndLongSentenceBoundariesAndCorrections() {
        val page = html("""<p>Знак<a href="#n1">[1]</a>, ещё слово, потом конец.</p>
            <p>Дальше</p><aside id="n1">Знак.</aside>""")
        val c = index(mapOf("a" to page)).chapter("a", page) { it.replace("Знак", "Красный знак") }!!
        assertEquals("Красный знак", c.text.take(c.notes.single().offset))
        val chunks = NotePhrases.split(c.text, c.notes) { it.split(", ") }
        assertEquals("потом конец.", chunks[2])
        assertEquals("Примечание.", chunks[3])
        assertTrue(chunks.last() == "Дальше")
    }

    @Test fun realSplitterKeepsTheRightSentenceEvenWhenItWouldMergeThree() {
        val page = html("""<p>Туман спал. Шар<a href="#opaque">1</a> взлетел. Ветер стих.</p>
            <p id="opaque">Медный.</p>""")
        val c = index(mapOf("c" to page)).chapter("c", page)!!
        val normalizer = TextNormalizer()
        val text = c.text + " ."
        val chunks = NotePhrases.split(text, c.notes) {
            normalizer.splitIntoSentences(it, "ru", PlaybackPrefs.ChunkMode.HUGE)
        }
        assertEquals(listOf("Туман спал.", "Шар взлетел.", "Примечание.", "Медный.",
            "Конец примечания.", "Ветер стих. ."), chunks)
        val pos = DialogueAnalyzer2.locateRanges(text, chunks)[3]!!.first
        val q = Quotes.Quote("b", "", chunks[chunks.mainPhrase(3)], 1L, 0, 1, offset = pos)
        assertEquals(1, Quotes.Locations(text, "ru").phrase(q, chunks))
        assertEquals(text.indexOf("Шар"), pos)
    }

    @Test fun sameIdInTwoResourcesAndNoteOnlyChapter() {
        val one = html("""<p>Снег<a href="#note">1</a> таял.</p><div id="note">Белый.</div>""")
        val two = html("""<p>Лёд<a href="z.xhtml#note">2</a> треснул.</p>""")
        val z = html("""<div id="note" epub:type="footnote">Синий.</div>""")
        val notes = index(mapOf("a.xhtml" to one, "b.xhtml" to two, "z.xhtml" to z))
        assertEquals("Белый.", notes.chapter("a.xhtml", one)!!.notes.single().text)
        assertEquals("Синий.", notes.chapter("b.xhtml", two)!!.notes.single().text)
        assertEquals("", notes.chapter("z.xhtml", z)!!.text)
    }

    @Test fun numberedNavigationDoesNotRemoveRegularSections() {
        val page = html("""<nav><a href="#a">1</a></nav><section id="a">Начало пути.</section>""")
        assertNull(index(mapOf("a" to page)).chapter("a", page))
    }

    @Test fun quoteFollowsMainTextWhenAnEarlierNoteIsHidden() {
        val phrase = "Маяк светил в тумане."
        val before = "Риф[1] был виден. $phrase Ещё один сигнал."
        val after = before.replace("[1]", "")
        val q = Quotes.Quote("b", "", phrase, 1L, 0, 1, offset = before.indexOf(phrase))
        assertEquals(after.indexOf(phrase), Quotes.Locations(after, "ru").offset(q))
    }
}
