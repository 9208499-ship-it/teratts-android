package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Spellcheck
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Subject
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Toc
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.brahmadeo.supertonic.tts.R as AppR
import androidx.compose.ui.unit.dp

/**
 * 2.13, «Аа»: the look of the book in one place (as Kobo, Moon+): the page, the type, the space between
 * lines, the margins, the view; the screen kept on while the voice reads. Opened by «Аа» on the panel —
 * also while listening (the reading sheet shows these only when the voice is still); the same controls
 * are in the reading sheet. Changes show at once; the place in the book stays.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LookSheet(
    onDismiss: () -> Unit,
    pageStyle: String, onPageStyle: (String) -> Unit, hasCustomPage: Boolean, onPickPage: () -> Unit,
    fontSize: Float, onFontSize: (Float) -> Unit, fontFamily: String, onFontFamily: (String) -> Unit,
    typeset: Boolean, onTypeset: (Boolean) -> Unit, paged: Boolean, onPaged: (Boolean) -> Unit,
    pageAnim: String, onPageAnim: (String) -> Unit, pageSound: Boolean, onPageSound: (Boolean) -> Unit
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // see-through, so the page behind shows the change at once
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, scrimColor = androidx.compose.ui.graphics.Color.Transparent) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .navigationBarsPadding()
                .padding(bottom = 12.dp)
        ) {
            LookControls(pageStyle, onPageStyle, hasCustomPage, onPickPage, fontSize, onFontSize, fontFamily, onFontFamily,
                typeset, onTypeset, paged, onPaged, pageAnim, onPageAnim, pageSound, onPageSound)
        }
    }
}

@Composable
internal fun LookControls(
    pageStyle: String, onPageStyle: (String) -> Unit, hasCustomPage: Boolean, onPickPage: () -> Unit,
    fontSize: Float, onFontSize: (Float) -> Unit, fontFamily: String, onFontFamily: (String) -> Unit,
    typeset: Boolean, onTypeset: (Boolean) -> Unit, paged: Boolean, onPaged: (Boolean) -> Unit,
    pageAnim: String, onPageAnim: (String) -> Unit, pageSound: Boolean, onPageSound: (Boolean) -> Unit
) {
    val context = LocalContext.current
    var size by remember(fontSize) { mutableStateOf(fontSize) }
    var spacing by remember { mutableStateOf(BookFont.spacing.floatValue) }
    var margin by remember { mutableStateOf(BookFont.margin.floatValue) }
    Column(modifier = Modifier.fillMaxWidth()) {
            // ---- the page under the text: the app's ones or the user's own picture ----
            Text(stringResource(AppR.string.page_style_title), style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                for ((st, name) in listOf(PageStyles.PLAIN to AppR.string.page_style_plain, PageStyles.PAPER to AppR.string.page_style_paper,
                        PageStyles.PARCHMENT to AppR.string.page_style_parchment, PageStyles.DARK to AppR.string.page_style_dark)) {
                    FilterChip(selected = pageStyle == st, onClick = { onPageStyle(st) }, label = { Text(stringResource(name)) })
                }
                if (hasCustomPage) FilterChip(selected = pageStyle == PageStyles.CUSTOM, onClick = { onPageStyle(PageStyles.CUSTOM) },
                    label = { Text(stringResource(AppR.string.page_style_custom)) })
                FilterChip(selected = false, onClick = { onPickPage() },
                    label = { Text(stringResource(if (hasCustomPage) AppR.string.page_style_custom_change else AppR.string.page_style_custom_pick)) })
            }
            // ---- the type: its size and kind ----
            Spacer(modifier = Modifier.padding(top = 6.dp))
            Text(stringResource(AppR.string.font_title) + "  " + String.format(java.util.Locale.US, "%.0f", size),
                style = MaterialTheme.typography.titleSmall)
            Slider(
                value = size,
                onValueChange = { size = Math.round(it).toFloat() },
                onValueChangeFinished = { onFontSize(size) },
                valueRange = BookFont.MIN..BookFont.MAX,
                steps = (BookFont.MAX - BookFont.MIN).toInt() - 1
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                FilterChip(selected = fontFamily == BookFont.SERIF, onClick = { onFontFamily(BookFont.SERIF) },
                    label = { Text(stringResource(AppR.string.font_serif), fontFamily = androidx.compose.ui.text.font.FontFamily.Serif) })
                FilterChip(selected = fontFamily == BookFont.SANS, onClick = { onFontFamily(BookFont.SANS) },
                    label = { Text(stringResource(AppR.string.font_sans), fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif) })
            }
            // set like a book: hyphens and both edges even
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(AppR.string.typeset_title), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(AppR.string.typeset_desc), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = typeset, onCheckedChange = onTypeset)
            }
            // 2.45: the app's own type — the phone's theme font cannot be swapped in (even margins)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                var builtin by remember { mutableStateOf(BookFont.builtin.value) }
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(AppR.string.font_builtin_title), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(AppR.string.font_builtin_desc), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = builtin, onCheckedChange = { builtin = it; BookFont.setBuiltin(context, it) })
            }
            // ---- the text: a ribbon to scroll or pages to turn (how they turn, with a rustle or not) ----
            Spacer(modifier = Modifier.padding(top = 6.dp))
            Text(stringResource(AppR.string.text_view_title), style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                FilterChip(selected = !paged, onClick = { onPaged(false) }, label = { Text(stringResource(AppR.string.text_view_ribbon)) })
                FilterChip(selected = paged, onClick = { onPaged(true) }, label = { Text(stringResource(AppR.string.text_view_pages)) })
                if (paged) {
                    FilterChip(selected = pageAnim == PageMode.FLIP, onClick = { onPageAnim(PageMode.FLIP) },
                        label = { Text(stringResource(AppR.string.page_anim_flip)) })
                    FilterChip(selected = pageAnim == PageMode.SLIDE, onClick = { onPageAnim(PageMode.SLIDE) },
                        label = { Text(stringResource(AppR.string.page_anim_slide)) })
                }
            }
            if (paged) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(AppR.string.page_sound), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(checked = pageSound, onCheckedChange = { onPageSound(it) })
                }
            }
            // ---- 2.13: the space between lines and the margins (applied while the finger moves) ----
            Spacer(modifier = Modifier.padding(top = 6.dp))
            Text(stringResource(AppR.string.line_spacing_title) + "  " + String.format(java.util.Locale.US, "%.2f", spacing),
                style = MaterialTheme.typography.titleSmall)
            Slider(
                value = spacing,
                onValueChange = { spacing = Math.round(it * 20f) / 20f; BookFont.spacing.floatValue = spacing },
                onValueChangeFinished = { BookFont.setSpacing(context, spacing) },
                valueRange = BookFont.SP_MIN..BookFont.SP_MAX
            )
            Text(stringResource(AppR.string.margins_title) + "  " + margin.toInt(), style = MaterialTheme.typography.titleSmall)
            Slider(
                value = margin,
                onValueChange = { margin = Math.round(it / 2f) * 2f; BookFont.margin.floatValue = margin },
                onValueChangeFinished = { BookFont.setMargin(context, margin) },
                valueRange = BookFont.M_MIN..BookFont.M_MAX
            )
            // ---- 2.13: the screen while the voice reads ----
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(AppR.string.awake_title), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(AppR.string.awake_desc), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = BookFont.awake.value, onCheckedChange = { BookFont.setAwake(context, it) })
            }
            // ---- 2.26: reading by eye with the voice ----
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(AppR.string.focus_title), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(AppR.string.focus_desc), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = BookFont.focus.value, onCheckedChange = { BookFont.setFocus(context, it) })
            }
            // ---- 2.36: back to the voice by itself, or by hand ----
            Text("Возврат к голосу", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
            Text("Если отлистать в сторону, пока голос читает: экран сам вернётся к нему — или только кнопкой «К голосу».",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (v in BookFont.BACKS) androidx.compose.material3.FilterChip(
                    selected = BookFont.back.intValue == v, onClick = { BookFont.setBack(context, v) },
                    label = { Text(when (v) { 0 -> "Вручную"; 60 -> "Через минуту"; else -> "Через $v с" }) })
            }
    }
}
