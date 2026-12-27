package com.brahmadeo.supertonic.tts.ui

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin

/**
 * The page under the text of the book (as paper readers have it): plain (the app's colours), paper,
 * parchment with darker edges, dark. The textures are drawn by the app itself (noise, fibres), once,
 * as a small tile repeated over the page — no pictures, nothing to slow the scrolling down.
 */
internal object PageStyles {
    const val PLAIN = "plain"
    const val PAPER = "paper"
    const val PARCHMENT = "parchment"
    const val DARK = "dark"
    /** The user's own picture (Skins.pageFile). */
    const val CUSTOM = "custom"
    val ALL = listOf(PLAIN, PAPER, PARCHMENT, DARK, CUSTOM)
    private const val KEY = "page_style"

    fun get(c: Context): String =
        c.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).getString(KEY, PLAIN)
            ?.takeIf { it in ALL && (it != CUSTOM || com.brahmadeo.supertonic.tts.utils.Skins.hasPage(c)) } ?: PLAIN

    // ---- the user's own page: the picture and the colours that go with it ----
    @Volatile private var customImage: ImageBitmap? = null
    @Volatile private var customLook: Look? = null
    @Volatile private var customVersion = -1

    /** The user's picture taken (again, if it was changed); call before drawing. */
    fun loadCustom(c: Context) {
        val v = com.brahmadeo.supertonic.tts.utils.Skins.version.intValue
        if (v == customVersion) return
        customVersion = v
        val f = com.brahmadeo.supertonic.tts.utils.Skins.pageFile(c)
        val bmp = if (f.isFile) try { android.graphics.BitmapFactory.decodeFile(f.path) } catch (e: Exception) { null } else null
        if (bmp == null) { customImage = null; customLook = null; return }
        // its mean colour: the page's base; the text dark on a light picture, light on a dark one
        val one = android.graphics.Bitmap.createScaledBitmap(bmp, 1, 1, true).getPixel(0, 0)
        val r = (one shr 16) and 0xff; val g = (one shr 8) and 0xff; val b = one and 0xff
        val light = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0 > 0.5
        customLook = if (light) Look(one and 0xffffff, 0xFF1E1A16, 0xFF8B5E34, 0xFFFFFFFF, 0, 0, 0f)
            else Look(one and 0xffffff, 0xFFEDE6DA, 0xFFD9A55B, 0xFF2A1D0E, 0, 0, 0f)
        customImage = bmp.asImageBitmap()
    }

    fun set(c: Context, style: String) =
        c.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE).edit().putString(KEY, style).apply()

    /** base colour, text colour, accent (highlight, buttons), grain, blotches, edge darkening */
    class Look(val base: Int, val text: Long, val accent: Long, val onAccent: Long, val grain: Int, val blotch: Int, val edges: Float)

    fun look(style: String): Look? = when (style) {
        CUSTOM -> customLook
        PAPER -> Look(0xF4ECD8, 0xFF2B2118, 0xFF8B5E34, 0xFFFFFFFF, 6, 4, 0.10f)
        PARCHMENT -> Look(0xE8D2A4, 0xFF3A2A17, 0xFF8B5A2B, 0xFFFFFFFF, 8, 8, 0.38f)
        DARK -> Look(0x1E1B18, 0xFFD8CCB6, 0xFFD9A55B, 0xFF2A1D0E, 4, 4, 0.0f)
        else -> null
    }

    private val tiles = HashMap<String, ImageBitmap>()

    /** The texture's tile (256×256, seamless), made once. */
    @Synchronized
    fun tile(style: String): ImageBitmap? {
        if (style == CUSTOM) return customImage
        val l = look(style) ?: return null
        return tiles.getOrPut(style) { makeTile(l, style.hashCode()) }
    }

    private fun makeTile(l: Look, seed: Int): ImageBitmap {
        val n = 256
        val rnd = java.util.Random(seed.toLong())
        // smooth blotches: value noise on a 16×16 grid that wraps round (the tile has no seams)
        val cells = 16
        val g = FloatArray(cells * cells) { rnd.nextFloat() * 2f - 1f }
        fun smooth(t: Float) = t * t * (3f - 2f * t)
        fun blot(x: Int, y: Int): Float {
            val fx = x * cells / n.toFloat(); val fy = y * cells / n.toFloat()
            val x0 = floor(fx).toInt(); val y0 = floor(fy).toInt()
            val tx = smooth(fx - x0); val ty = smooth(fy - y0)
            fun at(i: Int, j: Int) = g[((j % cells + cells) % cells) * cells + ((i % cells + cells) % cells)]
            val a = at(x0, y0) + (at(x0 + 1, y0) - at(x0, y0)) * tx
            val b = at(x0, y0 + 1) + (at(x0 + 1, y0 + 1) - at(x0, y0 + 1)) * tx
            return a + (b - a) * ty
        }
        // a few fibres: faint lines across the tile, wrapping round
        val fibre = FloatArray(n * n)
        repeat(18) {
            var x = rnd.nextInt(n).toFloat(); var y = rnd.nextInt(n).toFloat()
            val ang = rnd.nextFloat() * 6.283f
            val len = 20 + rnd.nextInt(60)
            for (k in 0 until len) {
                val px = ((x.toInt() % n) + n) % n; val py = ((y.toInt() % n) + n) % n
                fibre[py * n + px] = 1f
                x += kotlin.math.cos(ang + 0.3f * sin(k * 0.2f)); y += sin(ang + 0.3f * sin(k * 0.2f))
            }
        }
        val br = (l.base shr 16) and 0xff; val bg = (l.base shr 8) and 0xff; val bb = l.base and 0xff
        val px = IntArray(n * n)
        for (y in 0 until n) for (x in 0 until n) {
            val d = (rnd.nextFloat() * 2f - 1f) * l.grain + blot(x, y) * l.blotch - fibre[y * n + x] * l.grain * 0.8f
            fun c(v: Int) = (v + d).toInt().coerceIn(0, 255)
            px[y * n + x] = (0xff shl 24) or (c(br) shl 16) or (c(bg) shl 8) or c(bb)
        }
        val bmp = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, n, 0, 0, n, n)
        return bmp.asImageBitmap()
    }
}

/** The app's colours for the chosen page: the text, the panel and the highlight in its tones. */
@Composable
internal fun PageTheme(style: String, content: @Composable () -> Unit) {
    val l = PageStyles.look(style)
    if (l == null) { content(); return }
    val base = Color(0xff000000 or l.base.toLong())
    val text = Color(l.text)
    val cs = MaterialTheme.colorScheme.copy(
        background = base, onBackground = text,
        surface = base, onSurface = text,
        // a dark page (dark, or the user's dark picture): a dark panel under the buttons
        surfaceVariant = if (base.luminance() < 0.4f) Color(0xFF2A2622) else Color(0xFFE6D9BC),
        onSurfaceVariant = text.copy(alpha = 0.7f),
        surfaceContainer = base, surfaceContainerLow = base, surfaceContainerHigh = base,
        primary = Color(l.accent), onPrimary = Color(l.onAccent),
        secondaryContainer = Color(l.accent).copy(alpha = 0.25f)
    )
    MaterialTheme(colorScheme = cs, typography = MaterialTheme.typography, shapes = MaterialTheme.shapes, content = content)
}

/** The texture of the chosen page behind the text (nothing for the plain one). */
internal fun Modifier.pageTexture(style: String): Modifier {
    val l = PageStyles.look(style) ?: return this
    val tile = PageStyles.tile(style) ?: return this
    // the user's picture: over the whole page, cut to fill it (not repeated)
    if (style == PageStyles.CUSTOM) return this.drawWithCache {
        val iw = tile.width.toFloat(); val ih = tile.height.toFloat()
        val k = max(size.width / iw, size.height / ih)
        val sw = (size.width / k).toInt().coerceIn(1, tile.width); val sh = (size.height / k).toInt().coerceIn(1, tile.height)
        val sx = ((tile.width - sw) / 2); val sy = ((tile.height - sh) / 2)
        onDrawBehind {
            drawImage(tile, srcOffset = androidx.compose.ui.unit.IntOffset(sx, sy), srcSize = androidx.compose.ui.unit.IntSize(sw, sh),
                dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()))
        }
    }
    return this.drawWithCache {
        val brush = ShaderBrush(ImageShader(tile, TileMode.Repeated, TileMode.Repeated))
        val edge = if (l.edges > 0f) Brush.radialGradient(
            0.55f to Color.Transparent,
            1.0f to Color(0xFF6B4A22).copy(alpha = l.edges),
            center = Offset(size.width / 2f, size.height / 2f), radius = max(size.width, size.height) * 0.75f
        ) else null
        onDrawBehind {
            drawRect(brush)
            if (edge != null) drawRect(edge)
        }
    }
}

/** The book's type: its size and its kind (with serifs or without), as chosen in the reading sheet. */
/** 3.17: minutes without a touch when reading by eye no longer keeps the screen on. */
internal const val EYE_MINUTES = 10

internal object BookFont {
    const val SERIF = "serif"
    const val SANS = "sans"
    const val MIN = 14f
    /** 3.15: up to 64 (was 30) — for readers with weak eyes. */
    const val MAX = 64f
    const val DEFAULT = 19f
    /** 3.17: when the screen was last touched (elapsed ms, no oftener than every 5 s). */
    val touched = androidx.compose.runtime.mutableLongStateOf(0L)
    fun touch() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - touched.longValue > 5_000L) touched.longValue = now
    }
    val size = androidx.compose.runtime.mutableFloatStateOf(DEFAULT)
    val family = androidx.compose.runtime.mutableStateOf(SERIF)
    /**
     * 2.45: the app's own type (PT Serif / PT Sans) instead of the phone's (a theme's font) — the same on any
     * phone. Off by default.
     */
    val builtin = androidx.compose.runtime.mutableStateOf(false)
    /**
     * Both edges even (justified). 2.29: off by default and a setting of its own — words are hyphenated
     * always; stretched to the width, the gaps between words differed from line to line (4PDA).
     */
    val typeset = androidx.compose.runtime.mutableStateOf(false)
    /** 2.13, «Аа»: the space between lines (in the type's heights) and the side margins (dp), as in Kobo. */
    const val SP_MIN = 1.1f
    const val SP_MAX = 2.2f
    const val SP_DEFAULT = 1.45f
    const val M_MIN = 4f
    const val M_MAX = 120f
    const val M_DEFAULT = 20f
    val spacing = androidx.compose.runtime.mutableFloatStateOf(SP_DEFAULT)
    val margin = androidx.compose.runtime.mutableFloatStateOf(M_DEFAULT)
    /** 2.13: the screen stays on while the voice reads (to listen and read by eye at once). */
    val awake = androidx.compose.runtime.mutableStateOf(true)
    /** 2.26: «чтение глазами» — while the voice reads, the sentence heard stays mid-screen and the rest is paler. */
    val focus = androidx.compose.runtime.mutableStateOf(false)
    /**
     * 2.36: looked away from the voice in the same chapter (scrolled, paged) while it reads: the screen goes
     * back to it after this many seconds; 0 — only by «К голосу» (as Voice Dream: back by one's own hand).
     */
    val back = androidx.compose.runtime.mutableIntStateOf(15)
    val BACKS = listOf(15, 60, 0)
    @Volatile private var loaded = false

    private fun prefs(c: Context) = c.getSharedPreferences("SupertonicPrefs", Context.MODE_PRIVATE)

    fun load(c: Context) {
        if (loaded) return
        loaded = true
        size.floatValue = prefs(c).getFloat("book_font_size", DEFAULT).coerceIn(MIN, MAX)
        family.value = prefs(c).getString("book_font_family", SERIF)?.takeIf { it == SANS } ?: SERIF
        builtin.value = prefs(c).getBoolean("book_font_builtin", false)
        typeset.value = prefs(c).getBoolean("book_justify", false)
        spacing.floatValue = prefs(c).getFloat("book_line_spacing", SP_DEFAULT).coerceIn(SP_MIN, SP_MAX)
        margin.floatValue = prefs(c).getFloat("book_margin", M_DEFAULT).coerceIn(M_MIN, M_MAX)
        awake.value = prefs(c).getBoolean("book_awake_voice", true)
        focus.value = prefs(c).getBoolean("book_focus", false)
        back.intValue = prefs(c).getInt("book_back_to_voice", 15).takeIf { it in BACKS } ?: 15
    }

    fun setBack(c: Context, v: Int) {
        back.intValue = v
        prefs(c).edit().putInt("book_back_to_voice", v).apply()
    }

    fun setSpacing(c: Context, v: Float) {
        spacing.floatValue = v.coerceIn(SP_MIN, SP_MAX)
        prefs(c).edit().putFloat("book_line_spacing", spacing.floatValue).apply()
    }

    fun setMargin(c: Context, v: Float) {
        margin.floatValue = v.coerceIn(M_MIN, M_MAX)
        prefs(c).edit().putFloat("book_margin", margin.floatValue).apply()
    }

    /**
     * The side margin to use: the one chosen, or more on a wide screen (a tablet), so a line holds about
     * 60–70 letters, as readers set it (a line across the whole tablet, ~95 letters, tires the eye going
     * back to the next line). [widthDp] is the width of the place for the text.
     */
    fun sidePad(widthDp: Float, fontScale: Float): Float {
        val line = LINE_EM * size.floatValue * fontScale
        // 2.17: the margin chosen, at most ~15% of the width each side (on a narrow phone the largest left a
        // quarter of the screen to the text)
        return maxOf(minOf(margin.floatValue, widthDp * 0.15f), (widthDp - line) / 2f)
    }
    private const val LINE_EM = 34f

    fun setAwake(c: Context, v: Boolean) {
        awake.value = v
        prefs(c).edit().putBoolean("book_awake_voice", v).apply()
    }

    fun setFocus(c: Context, v: Boolean) {
        focus.value = v
        prefs(c).edit().putBoolean("book_focus", v).apply()
    }

    fun setTypeset(c: Context, v: Boolean) {
        typeset.value = v
        prefs(c).edit().putBoolean("book_justify", v).apply()
    }

    /**
     * The book's text style: the type chosen (size, kind), words hyphenated by the language's own rules
     * (Android has them for Russian and English) and, if chosen, both edges even.
     * 2.29: justified text is broken into lines the simple way: the "paragraph" way lets Android squeeze
     * the spaces of a line and take a line a little wider than the text — the squeezed lines were drawn
     * shorter than the last line of their paragraph, and the gaps between words differed (4PDA).
     */
    fun style(base: androidx.compose.ui.text.TextStyle, cyrillic: Boolean): androidx.compose.ui.text.TextStyle {
        val s = base.copy(fontFamily = fontFamily(), fontSize = androidx.compose.ui.unit.TextUnit(size.floatValue, androidx.compose.ui.unit.TextUnitType.Sp),
            lineHeight = androidx.compose.ui.unit.TextUnit(spacing.floatValue, androidx.compose.ui.unit.TextUnitType.Em),
            hyphens = androidx.compose.ui.text.style.Hyphens.Auto,
            // 2.46: no spacing between letters (bodyLarge has 0.5 sp): lines were laid out with it and ended
            // short of the right margin — the right margin a letter's spacing × letters wider than the left (4PDA)
            letterSpacing = androidx.compose.ui.unit.TextUnit(0f, androidx.compose.ui.unit.TextUnitType.Sp),
            localeList = androidx.compose.ui.text.intl.LocaleList(if (cyrillic) "ru" else "en"))
        return if (typeset.value) s.copy(
            textAlign = androidx.compose.ui.text.style.TextAlign.Justify,
            lineBreak = androidx.compose.ui.text.style.LineBreak.Simple
        ) else s.copy(
            textAlign = androidx.compose.ui.text.style.TextAlign.Start,
            lineBreak = androidx.compose.ui.text.style.LineBreak.Paragraph
        )
    }

    /** Is the text Russian (Cyrillic letters prevail in its beginning)? For the hyphenation rules. */
    fun isCyrillic(text: String): Boolean {
        var cyr = 0; var lat = 0
        for (ch in text.take(4000)) when (ch) {
            in 'а'..'я', in 'А'..'Я', 'ё', 'Ё' -> cyr++
            in 'a'..'z', in 'A'..'Z' -> lat++
        }
        return cyr >= lat
    }

    fun setSize(c: Context, v: Float) {
        size.floatValue = v.coerceIn(MIN, MAX)
        prefs(c).edit().putFloat("book_font_size", size.floatValue).apply()
    }

    fun setFamily(c: Context, f: String) {
        family.value = if (f == SANS) SANS else SERIF
        prefs(c).edit().putString("book_font_family", family.value).apply()
    }

    fun setBuiltin(c: Context, v: Boolean) {
        builtin.value = v
        prefs(c).edit().putBoolean("book_font_builtin", v).apply()
    }

    private val ptSerif by lazy { androidx.compose.ui.text.font.FontFamily(androidx.compose.ui.text.font.Font(com.brahmadeo.supertonic.tts.R.font.pt_serif)) }
    private val ptSans by lazy { androidx.compose.ui.text.font.FontFamily(androidx.compose.ui.text.font.Font(com.brahmadeo.supertonic.tts.R.font.pt_sans)) }

    fun fontFamily(): androidx.compose.ui.text.font.FontFamily = when {
        builtin.value && family.value == SANS -> ptSans
        builtin.value -> ptSerif
        family.value == SANS -> androidx.compose.ui.text.font.FontFamily.SansSerif
        else -> androidx.compose.ui.text.font.FontFamily.Serif
    }
}
