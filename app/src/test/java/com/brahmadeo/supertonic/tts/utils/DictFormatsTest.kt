package com.brahmadeo.supertonic.tts.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DictFormatsTest {
    private class E(val words: List<String>, val article: String, val link: String?)
    private fun read(name: String): Pair<DictFormats.Info, List<E>> {
        val out = ArrayList<E>()
        val i = DictFormats.read(File(javaClass.classLoader!!.getResource("dict/$name")!!.toURI()), { w, a, l -> out += E(w, a, l) })
        return i to out
    }

    @Test fun mdx() {
        for (n in listOf("v1", "v2e", "lzo", "u16")) {
            val (i, e) = read("$n.mdx")
            assertEquals("Проба $n", i.title); assertEquals(403, e.size)
            fun a(w: String) = e.single { it.words == listOf(w) }
            assertEquals("<b>дом</b> <i>м.</i><br>здание &amp; жильё", a("дом").article)
            assertEquals("дом", a("домик").link)
            assertEquals("<c>v.</c> идти", a("go").article)
            for (k in 0 until 400) assertTrue(a("слово%03d".format(k)).article.startsWith("статья $k раз два"))
        }
    }

    @Test fun starDict() {
        val (i, e) = read("t.ifo")
        assertEquals("Проба", i.title)
        assertEquals(listOf("дом", "домик"), e[2].words); assertEquals("здание", e[2].article)
        assertEquals("движение &lt;b&gt;1&lt;/b&gt;<br>гл.", e[0].article)
    }

    @Test fun dsl() {
        val (i, e) = read("b.dsl.dz")
        assertEquals("Проба DSL", i.title); assertEquals(2, e.size)
        assertEquals(setOf("go", "goes"), e[0].words.toSet())
        assertEquals("<m1><b>1.</b> <c>v.</c> идти, [ехать]<br><m2><ex>goes home</ex>", e[0].article)
        assertEquals(listOf("colour", "color"), e[1].words)
    }

    @Test fun html() {
        assertEquals("<b>а<i>б</i></b><i>в</i>", DictFormats.html("<b>а<i>б</b>в</i>"))
        assertEquals("• раз<br>• два", DictFormats.html("<ul>\n<li>раз</li><li>два</li>\n</ul><script>x()</script>"))
        assertEquals("1 &lt; 2", DictFormats.html("1 &lt; 2"))
        assertEquals("<c>трэнск</c><br>смысл", DictFormats.html("<k>word</k>\n<tr>трэнск</tr>\nсмысл", xdxf = true))
    }

    @Test fun forms() {
        val table = File("src/main/assets/dict/lemmas.gz").readBytes()
        fun ru(w: String) = WordForms.russian(table.inputStream(), WordForms.key(w))
        assertEquals(listOf("идти"), ru("Шёл")); assertEquals(listOf("человек"), ru("людей")); assertTrue("стекло" in ru("стекла"))
        assertEquals(emptyList<String>(), ru("абвг"))
        assertTrue("go" in WordForms.english("went")); assertTrue("stop" in WordForms.english("stopping")); assertTrue("city" in WordForms.english("cities"))
        assertEquals("море", WordForms.key("«Мо\u0301ре»,"))
    }
}
