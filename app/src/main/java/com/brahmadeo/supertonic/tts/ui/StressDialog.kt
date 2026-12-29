package com.brahmadeo.supertonic.tts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.brahmadeo.supertonic.tts.R as AppR

private const val VOWELS = "аеёиоуыэюяaeiouy"

fun isVowel(c: Char) = c.lowercaseChar() in VOWELS

/** [word] with "+" before the vowel at [at] — how the engine is told the stress ("гот+ов"). */
fun withStress(word: String, at: Int): String =
    if (at in word.indices) word.substring(0, at) + "+" + word.substring(at) else word

/**
 * The word from the book, letter by letter: a tap on a vowel puts the stress mark over it,
 * a second tap on «е» makes it «ё». The words next to it can be taken in too ("у ворот"), so
 * the stress is set for the phrase only. "Послушать" says it; "В словарь" saves it.
 */
@Composable
fun StressDialog(
    word: String,
    /** 1.91: up to three words before it (nearest first) and after it, within the sentence */
    before: List<String>,
    after: List<String>,
    initial: Int,
    /** 1.89: how the dictionary says this word now, if not just a stress («Произносить как» opens with it) */
    said: String? = null,
    /** 3.16: the user has offline dictionaries: the window opens at the word's meaning, the stress is the second tab */
    meaning: Boolean = false,
    /** 3.25: the letters of [word] said as «ё» now (its stress comes from the network) */
    initialYo: Set<Int> = emptySet(),
    onListen: (String) -> Unit,
    onSave: (term: String, stressed: String) -> Unit,
    onDismiss: () -> Unit
) {
    // positions are counted from the start of the tapped word (the word before gives negatives)
    var at by remember(word) { mutableIntStateOf(if (initial in word.indices && isVowel(word[initial])) initial else Int.MIN_VALUE) }
    var yo by remember(word) { mutableStateOf(initialYo) }
    // 1.91: which words around it are taken in (index: 0 = the nearest); a word left out between two taken
    // in (or between the word and one taken in) becomes «…» — any words there, within the sentence
    var selBefore by remember(word) { mutableStateOf(setOf<Int>()) }
    var selAfter by remember(word) { mutableStateOf(setOf<Int>()) }
    fun side(words: List<String>, sel: Set<Int>): List<String> {
        val far = sel.maxOrNull() ?: return emptyList()
        val out = ArrayList<String>()
        var gap = false
        for (i in 0..far) {
            if (i in sel) { if (gap) out += "…"; out += words[i]; gap = false } else gap = true
        }
        return out
    }
    val left = side(before, selBefore).reversed()
    val right = side(after, selAfter)
    val shift = if (left.isEmpty()) 0 else left.joinToString(" ").length + 1
    val phrase = (left + word + right).joinToString(" ")
    val rel = { i: Int -> i - shift }
    // a stress or «ё» on a word that is no longer taken in is dropped
    val inPhrase = { r: Int -> r + shift in phrase.indices }
    fun result(): String {
        val sb = StringBuilder()
        phrase.forEachIndexed { i, c ->
            val r = rel(i)
            if (r == at) sb.append('+')
            sb.append(if (r in yo) (if (c.isUpperCase()) 'Ё' else 'ё') else c)
        }
        return sb.toString().lowercase()
    }
    // 1.89: «Произносить как» — the word said otherwise, right here (4PDA: before, a pronunciation took the
    // dictionary in the settings: find the word, edit it there)
    var own by remember(word) { mutableStateOf(said != null) }
    var say by remember(word) { mutableStateOf(said ?: "") }
    val stressOk = (at != Int.MIN_VALUE && inPhrase(at)) || yo.any { inPhrase(it) }
    val canSave = if (own) say.isNotBlank() else stressOk
    val out = { if (own) say.trim() else result() }
    var tab by remember(word) { mutableStateOf(meaning) }
    if (tab) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { WordTabs(true) { tab = it } },
            text = { WordMeaning(word) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(AppR.string.dict_close)) } }
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { if (meaning) WordTabs(false) { tab = it } else Text(stringResource(AppR.string.stress_title)) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(AppR.string.stress_hint_yo), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))
                Row(
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier.horizontalScroll(rememberScrollState())
                ) {
                    phrase.forEachIndexed { i, c0 ->
                        val r = rel(i)
                        if (c0 == ' ') Spacer(Modifier.widthIn(min = 14.dp)) else {
                        val c = if (r in yo) (if (c0.isUpperCase()) 'Ё' else 'ё') else c0
                        val vowel = isVowel(c0)
                        val chosen = r == at
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .widthIn(min = 22.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    when {
                                        chosen -> MaterialTheme.colorScheme.primaryContainer
                                        vowel -> MaterialTheme.colorScheme.surfaceVariant
                                        else -> Color.Transparent
                                    }
                                )
                                .clickable(enabled = vowel) {
                                    // the stressed «е» tapped again: «ё» (and back)
                                    if (chosen && c0.lowercaseChar() == 'е') yo = if (r in yo) yo - r else yo + r
                                    else at = r
                                }
                                .padding(horizontal = 3.dp, vertical = 2.dp)
                        ) {
                            Text(if (chosen) "´" else " ", fontSize = 26.sp, fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary, modifier = Modifier.height(22.dp))
                            Text(c.toString(), fontSize = 34.sp, fontFamily = FontFamily.Serif,
                                fontWeight = if (chosen) FontWeight.Bold else FontWeight.Normal,
                                color = if (chosen || r in yo) MaterialTheme.colorScheme.primary
                                        else if (vowel) MaterialTheme.colorScheme.onSurface
                                        else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        }
                    }
                }
                // "у в+орот": the stress only in this phrase — take words before / after in (1.91: up to three
                // each side, across commas; a word further off — «…» for the ones between)
                if (before.isNotEmpty() || after.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState())) {
                        for (i in before.indices.reversed()) FilterChip(selected = i in selBefore,
                            onClick = { selBefore = if (i in selBefore) selBefore - i else selBefore + i },
                            label = { Text("«${before[i]}»") })
                        Text("·", modifier = Modifier.align(Alignment.CenterVertically))
                        for (i in after.indices) FilterChip(selected = i in selAfter,
                            onClick = { selAfter = if (i in selAfter) selAfter - i else selAfter + i },
                            label = { Text("«${after[i]}»") })
                    }
                    Text(stringResource(AppR.string.stress_context_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                }
                Spacer(Modifier.height(8.dp))
                FilterChip(selected = own, onClick = {
                    own = !own
                    // opened: start from the word as it is (with the stress if one is chosen)
                    if (own && say.isBlank()) say = if (stressOk) result() else phrase.lowercase()
                }, label = { Text(stringResource(AppR.string.stress_own)) })
                if (own) {
                    androidx.compose.material3.OutlinedTextField(
                        value = say, onValueChange = { say = it }, singleLine = true,
                        textStyle = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                    )
                    Text(stringResource(AppR.string.stress_own_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                }
                TextButton(enabled = canSave, onClick = { onListen(out()) }) {
                    Text(stringResource(AppR.string.characters_listen))
                }
            }
        },
        confirmButton = {
            TextButton(enabled = canSave, onClick = { onSave(phrase, out()) }) {
                Text(stringResource(AppR.string.stress_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(AppR.string.cancel_action)) }
        }
    )
}

@Composable
private fun WordTabs(meaning: Boolean, onTab: (Boolean) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = meaning, onClick = { onTab(true) }, label = { Text(stringResource(AppR.string.dict_meaning)) })
        FilterChip(selected = !meaning, onClick = { onTab(false) }, label = { Text(stringResource(AppR.string.stress_title)) })
    }
}
