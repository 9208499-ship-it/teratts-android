// ============================================================================
// Homograph resolution — port of silero-stress v1.5 `HomoSolver` (MIT).
//
// Pure logic: finding homographs, building the context window exactly like
// silero's `_clean_text`, phrase rules, BERT WordPiece tokenization and
// writing the chosen stress back. The two ONNX graphs (encoder + head) are
// run by helper.rs. Data files come from export_homosolver.py.
//
// Difference from the original: words that already carry stress marks are
// still resolved (marks are stripped for lookup), so a context decision
// overrides a fixed dictionary choice ("за́мок" → "замо́к" on a door).
// ============================================================================

use anyhow::{Context, Result};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::path::Path;

fn is_cyr_letter(c: char) -> bool {
    matches!(c, 'а'..='я' | 'А'..='Я' | 'ё' | 'Ё')
}

fn lower(s: &str) -> String {
    s.chars().flat_map(char::to_lowercase).collect()
}

/// 3.10: a homograph that neither list had («послушал учителя» was read «учителя́»: the dictionary knows
/// only one of the two). The networks do not know the word itself (silero 15 wrong of 53 phrases, RUAccent
/// always the singular), but a word of the same kind in its place they decide right in all 53: they are
/// asked about [like], the answer goes to the word. Both pairs: the singular's genitive first.
pub struct AskAs {
    pub word: &'static str,
    pub own: [&'static str; 2],
    pub like: &'static str,
    pub theirs: [&'static str; 2],
}

pub const ASK_AS: &[AskAs] = &[AskAs {
    word: "учителя", own: ["уч+ителя", "учител+я"], like: "директора", theirs: ["дир+ектора", "директор+а"],
}];

pub fn ask_as(word_lower: &str) -> Option<&'static AskAs> { ASK_AS.iter().find(|a| a.word == word_lower) }

impl AskAs {
    pub fn own_vec(&self) -> Vec<String> { self.own.iter().map(|s| s.to_string()).collect() }
    pub fn theirs_vec(&self) -> Vec<String> { self.theirs.iter().map(|s| s.to_string()).collect() }
    /// The word's variant for the one chosen for [like].
    fn own_for(&self, theirs: &str) -> Option<String> {
        self.theirs.iter().position(|t| *t == theirs).map(|i| self.own[i].to_string())
    }
}

/// One homograph occurrence.
#[derive(Debug, Clone)]
pub struct Candidate {
    /// byte range of the word (including any '+') in the input text
    pub start: usize,
    pub end: usize,
    /// the word without stress marks, original casing
    pub word: String,
    pub word_lower: String,
    /// "<left> [HOMO] word [/HOMO] <right>"
    pub raw_mark: String,
    /// decided by a phrase rule (no model call needed)
    pub phrase_choice: Option<String>,
}

pub struct HomoData {
    homodict: HashMap<String, Vec<String>>, // variants, sorted (as Python `sorted`)
    phrases: HashMap<String, Vec<(String, Vec<Vec<char>>)>>, // word → [(variant, phrases longest-first)]
    vocab: HashMap<String, i64>,
    never_split: HashSet<String>,
    unk_id: i64,
    cls_id: i64,
    sep_id: i64,
    pub homo_start_id: i64,
    pub homo_end_id: i64,
    window: usize,
    pub hidden_size: usize,
}

impl HomoData {
    pub fn load(dir: &Path) -> Result<Self> {
        let read = |name: &str| -> Result<Value> {
            let p = dir.join(name);
            let s = std::fs::read_to_string(&p).with_context(|| format!("read {}", p.display()))?;
            Ok(serde_json::from_str(&s)?)
        };
        let meta = read("meta.json")?;
        let num = |k: &str| meta[k].as_i64().with_context(|| format!("meta.json: {k}"));

        let mut homodict = HashMap::new();
        for (w, vs) in read("homodict.json")?.as_object().context("homodict.json")? {
            let mut v: Vec<String> = vs.as_array().context("homodict variants")?
                .iter().filter_map(|x| x.as_str().map(String::from)).collect();
            v.sort(); // codepoint order == Python sorted()
            homodict.insert(w.clone(), v);
        }
        for a in ASK_AS { homodict.entry(a.word.to_string()).or_insert_with(|| a.own_vec()); }

        // phrases.json keeps the original variant order (serde_json preserve_order)
        let mut phrases = HashMap::new();
        for (w, variants) in read("phrases.json")?.as_object().context("phrases.json")? {
            let mut list = Vec::new();
            for (variant, ps) in variants.as_object().context("phrase variants")? {
                let mut ps: Vec<String> = ps.as_array().context("phrase list")?
                    .iter().filter_map(|x| x.as_str().map(String::from)).collect();
                // Python: sorted(phrases, key=len, reverse=True) — stable, by char count
                ps.sort_by(|a, b| b.chars().count().cmp(&a.chars().count()));
                list.push((variant.clone(), ps.iter().map(|p| lower(p).chars().collect()).collect()));
            }
            phrases.insert(w.clone(), list);
        }

        let vocab: HashMap<String, i64> = serde_json::from_value(read("vocab.json")?)?;
        let never_split = meta["never_split"].as_array().map(|a| {
            a.iter().filter_map(|x| x.as_str().map(String::from)).collect()
        }).unwrap_or_default();

        Ok(HomoData {
            homodict,
            phrases,
            vocab,
            never_split,
            unk_id: num("unk_id")?,
            cls_id: num("cls_id")?,
            sep_id: num("sep_id")?,
            homo_start_id: num("homo_start_id")?,
            homo_end_id: num("homo_end_id")?,
            window: num("window_size")? as usize,
            hidden_size: num("hidden_size")? as usize,
        })
    }

    pub fn variants(&self, word_lower: &str) -> Option<&Vec<String>> {
        self.homodict.get(word_lower)
    }

    /// 3.7: a homograph with «ё» in one of its readings («стекла»: ст+ёкла / стекл+а).
    pub fn yo_differs(&self, word_lower: &str) -> bool { self.variants(word_lower).map_or(false, |v| has_yo(v)) }

    // ---- silero `_clean_text` ---------------------------------------------

    pub fn clean_text(text: &str, is_start: bool) -> String {
        if text.is_empty() {
            return String::new();
        }
        // remove_extra: keep a-zA-Zа-яА-ЯёЁ0-9 \s . ! ? , -
        let t: String = text.chars().filter(|&c| {
            c.is_ascii_alphanumeric() || is_cyr_letter(c) || c.is_whitespace() || ".!?,-".contains(c)
        }).collect();
        let t = collapse_ws(&t);
        let t = replace_dash_runs(&t);           // -{2,} → " - "
        let t = collapse_repeat_punct(&t);       // ([.!?])\1+ → \1
        let t = collapse_commas(&t);             // ,{2,} → ,
        let t = remove_space_before_punct(&t);   // \s+([.,!?]) → \1
        let t = collapse_repeat_punct(&t);
        let t = collapse_commas(&t);
        let t = add_space_after_punct(&t);       // ([.,!?])(?=\S) → "\1 "
        let mut t = collapse_ws(&t).trim().to_string();
        if is_start {
            t = t.trim_start_matches(|c| " .,!?-".contains(c)).to_string();
            if let Some(first) = t.chars().next() {
                let rest: String = t.chars().skip(1).collect();
                t = format!("{}{}", first.to_uppercase(), lower(&rest));
            }
        } else {
            if let Some(first) = t.chars().next() {
                let rest: String = t.chars().skip(1).collect();
                t = format!("{}{}", first, lower(&rest));
            }
            if !t.is_empty() && !t.ends_with(['.', '!', '?']) {
                t.push('.');
            }
        }
        t
    }

    // ---- finding homographs ------------------------------------------------

    /// Words = runs of Cyrillic letters and '+'. A word is a candidate if its
    /// unmarked lowercase form is in the homograph dictionary or phrase rules.
    pub fn find(&self, text: &str) -> Vec<Candidate> {
        let mut out = Vec::new();
        let mut i = 0;
        let bytes_len = text.len();
        while i < bytes_len {
            let c = text[i..].chars().next().unwrap();
            if !(is_cyr_letter(c) || c == '+') {
                i += c.len_utf8();
                continue;
            }
            let start = i;
            while i < bytes_len {
                let c = text[i..].chars().next().unwrap();
                if is_cyr_letter(c) || c == '+' { i += c.len_utf8(); } else { break; }
            }
            let end = i;
            let word: String = text[start..end].chars().filter(|&c| c != '+').collect();
            if word.is_empty() {
                continue;
            }
            let word_lower = lower(&word);
            let in_dict = self.homodict.contains_key(&word_lower);
            // 3.10: the word the networks and the phrases are asked about (see ASK_AS)
            let alias = ask_as(&word_lower);
            let asked = alias.map_or(word_lower.as_str(), |a| a.like);
            let in_phr = self.phrases.contains_key(asked);
            if !(in_dict || in_phr) {
                continue;
            }
            let strip = |s: &str| s.replace('+', "");
            let left = Self::clean_text(&strip(&text[..start]), true);
            let right = Self::clean_text(&strip(&text[end..]), false);
            let half = self.window / 2;
            let lc: Vec<char> = left.chars().collect();
            let left: String = lc[lc.len().saturating_sub(half)..].iter().collect();
            let right: String = right.chars().take(half).collect();
            let raw_mark = format!("{left} [HOMO] {asked} [/HOMO] {right}").trim().to_string();
            let phrase_choice = if in_phr { self.match_phrase(asked, &raw_mark) } else { None };
            let phrase_choice = match alias { Some(a) => phrase_choice.and_then(|v| a.own_for(&v)), None => phrase_choice };
            if phrase_choice.is_none() && !in_dict {
                continue;
            }
            out.push(Candidate { start, end, word, word_lower, raw_mark, phrase_choice });
        }
        out
    }

    /// Phrase rules: earliest match in the text wins; at one position the
    /// variants are tried in file order, phrases longest first. Matches must
    /// not touch Cyrillic letters or '-' on either side (case-insensitive).
    fn match_phrase(&self, word_lower: &str, raw_mark: &str) -> Option<String> {
        let rules = self.phrases.get(word_lower)?;
        let text: Vec<char> = lower(raw_mark).chars().collect();
        let blocked = |c: Option<&char>| c.map_or(false, |&c| is_cyr_letter(c) || c == '-');
        for pos in 0..text.len() {
            if pos > 0 && blocked(text.get(pos - 1)) {
                continue;
            }
            for (variant, phrases) in rules {
                for p in phrases {
                    if text.len() - pos >= p.len() && text[pos..pos + p.len()] == p[..] && !blocked(text.get(pos + p.len())) {
                        return Some(variant.clone());
                    }
                }
            }
        }
        None
    }

    // ---- BERT tokenizer (SimpleBertTokenizer.encode) ----------------------

    fn is_punct(c: char) -> bool {
        let cp = c as u32;
        (33..=47).contains(&cp) || (58..=64).contains(&cp) || (91..=96).contains(&cp) || (123..=126).contains(&cp)
            || matches!(c, '«' | '»' | '—' | '–' | '…' | '„' | '“' | '”' | '‘' | '’')
    }

    fn basic_tokenize(&self, text: &str) -> Vec<String> {
        let cleaned: String = text.chars().filter_map(|c| {
            if c == '\0' || c == '\u{fffd}' || (c.is_control() && !"\t\n\r".contains(c)) {
                None
            } else if c.is_whitespace() {
                Some(' ')
            } else {
                Some(c)
            }
        }).collect();
        let mut out = Vec::new();
        for tok in cleaned.split_whitespace() {
            if self.never_split.contains(tok) {
                out.push(tok.to_string());
                continue;
            }
            let mut cur = String::new();
            for c in tok.chars() {
                if Self::is_punct(c) {
                    if !cur.is_empty() { out.push(std::mem::take(&mut cur)); }
                    out.push(c.to_string());
                } else {
                    cur.push(c);
                }
            }
            if !cur.is_empty() { out.push(cur); }
        }
        out
    }

    fn wordpiece(&self, token: &str, out: &mut Vec<i64>) {
        let chars: Vec<char> = token.chars().collect();
        if chars.len() > 100 {
            out.push(self.unk_id);
            return;
        }
        let mut pieces = Vec::new();
        let mut start = 0;
        while start < chars.len() {
            let mut end = chars.len();
            let mut found = None;
            while start < end {
                let mut sub: String = chars[start..end].iter().collect();
                if start > 0 { sub = format!("##{sub}"); }
                if let Some(&id) = self.vocab.get(&sub) {
                    found = Some(id);
                    break;
                }
                end -= 1;
            }
            match found {
                Some(id) => { pieces.push(id); start = end; }
                None => { out.push(self.unk_id); return; }
            }
        }
        out.extend(pieces);
    }

    pub fn encode(&self, text: &str) -> Vec<i64> {
        let mut ids = vec![self.cls_id];
        for tok in self.basic_tokenize(text) {
            match self.vocab.get(&tok) {
                Some(&id) if self.never_split.contains(&tok) => ids.push(id),
                _ => self.wordpiece(&tok, &mut ids),
            }
        }
        ids.push(self.sep_id);
        ids
    }

    // ---- writing the decision back ----------------------------------------

    /// `variant` like "зам+ок": copy the casing of `word`, keep one '+'.
    pub fn render(word: &str, variant: &str) -> String {
        let stress_idx = variant.chars().position(|c| c == '+');
        let plain: Vec<char> = variant.chars().filter(|&c| c != '+').collect();
        let src: Vec<char> = word.chars().collect();
        let mut cased: Vec<char> = Vec::with_capacity(plain.len() + 1);
        for (i, &p) in plain.iter().enumerate() {
            // Python zip() truncates to the shorter word
            let Some(&s) = src.get(i) else { break };
            if s.is_lowercase() { cased.extend(p.to_lowercase()); } else { cased.extend(p.to_uppercase()); }
        }
        if let Some(k) = stress_idx {
            if k <= cased.len() { cased.insert(k, '+'); }
        }
        cased.into_iter().collect()
    }

    /// Replace each candidate in `text` with its rendered choice.
    pub fn apply(text: &str, decided: &[(Candidate, String)]) -> String {
        let mut out = String::with_capacity(text.len() + decided.len());
        let mut pos = 0;
        for (c, variant) in decided {
            out.push_str(&text[pos..c.start]);
            out.push_str(&Self::render(&c.word, variant));
            pos = c.end;
        }
        out.push_str(&text[pos..]);
        out
    }
}

fn has_yo(variants: &[String]) -> bool { variants.iter().any(|v| v.contains('ё')) }

/// 3.7: two spellings of one reading: «ст+екла» (RUAccent writes no «ё») and «ст+ёкла».
pub fn same_reading(a: &str, b: &str) -> bool { lower(a).replace('ё', "е") == lower(b).replace('ё', "е") }

fn collapse_ws(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut prev_ws = false;
    for c in s.chars() {
        if c.is_whitespace() {
            if !prev_ws { out.push(' '); }
            prev_ws = true;
        } else {
            out.push(c);
            prev_ws = false;
        }
    }
    out
}

fn replace_dash_runs(s: &str) -> String {
    let ch: Vec<char> = s.chars().collect();
    let mut out = String::with_capacity(s.len());
    let mut i = 0;
    while i < ch.len() {
        if ch[i] == '-' {
            let mut j = i;
            while j < ch.len() && ch[j] == '-' { j += 1; }
            if j - i >= 2 { out.push_str(" - "); } else { out.push('-'); }
            i = j;
        } else {
            out.push(ch[i]);
            i += 1;
        }
    }
    out
}

fn collapse_repeat_punct(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut prev: Option<char> = None;
    for c in s.chars() {
        if ".!?".contains(c) && prev == Some(c) { continue; }
        out.push(c);
        prev = Some(c);
    }
    out
}

fn collapse_commas(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut prev_comma = false;
    for c in s.chars() {
        if c == ',' && prev_comma { continue; }
        out.push(c);
        prev_comma = c == ',';
    }
    out
}

fn remove_space_before_punct(s: &str) -> String {
    let ch: Vec<char> = s.chars().collect();
    let mut out = String::with_capacity(s.len());
    let mut i = 0;
    while i < ch.len() {
        if ch[i].is_whitespace() {
            let mut j = i;
            while j < ch.len() && ch[j].is_whitespace() { j += 1; }
            if j < ch.len() && ".,!?".contains(ch[j]) {
                i = j;
                continue;
            }
            out.extend(&ch[i..j]);
            i = j;
        } else {
            out.push(ch[i]);
            i += 1;
        }
    }
    out
}

fn add_space_after_punct(s: &str) -> String {
    let ch: Vec<char> = s.chars().collect();
    let mut out = String::with_capacity(s.len() + 8);
    for i in 0..ch.len() {
        out.push(ch[i]);
        if ".,!?".contains(ch[i]) && ch.get(i + 1).map_or(false, |n| !n.is_whitespace()) {
            out.push(' ');
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clean() {
        assert_eq!(HomoData::clean_text("  Старинный   каменный ", true), "Старинный каменный");
        assert_eq!(HomoData::clean_text(" на горе", false), "на горе.");
        assert_eq!(HomoData::clean_text("Ну...  Да!!,,нет", true), "Ну. да! , нет");
        assert_eq!(HomoData::clean_text("— Привет, — сказал он. ", true), "Привет, сказал он.");
        assert_eq!(HomoData::clean_text("a--b", false), "a - b.");
    }

    #[test]
    fn render_case() {
        assert_eq!(HomoData::render("Замок", "зам+ок"), "Зам+ок");
        assert_eq!(HomoData::render("ВСЕ", "вс+ё"), "ВС+Ё");
        assert_eq!(HomoData::render("уже", "уж+е"), "уж+е");
    }

    /// Full check against vectors exported by export_homosolver.py:
    ///   HOMO_DIR=~/teratts-books/homosolver_onnx cargo test homo -- --nocapture
    #[test]
    fn against_python_vectors() {
        let Ok(dir) = std::env::var("HOMO_DIR") else { return };
        let dir = std::path::PathBuf::from(dir);
        let data = HomoData::load(&dir).expect("load homosolver data");
        let vectors: Value = serde_json::from_str(&std::fs::read_to_string(dir.join("test_vectors.json")).unwrap()).unwrap();
        let sentences = [
            "Старинный замок на горе.", "Ржавый замок на двери.",
            "Он долго не мог открыть замок.", "Мы осматривали замок короля.",
            "Мука для блинов закончилась.", "Это была настоящая мука.",
            "Все сестры стоят на берегу.", "Все уже знают об этом.", "Я уже готов.",
            "Дорога шла через лес.", "Эта вещь мне очень дорога.",
            "В церкви играл орган.", "Печень — важный орган.",
            "Плачу деньги за квартиру.", "Я плачу от счастья.",
            "Мы пили чай.", "Атлас мира лежал на столе.", "Платье из атласа.",
            "Белки собирали орехи.", "В яйце есть белки и жиры.",
            "Сколько это стоит?", "Я стою у окна.", "Видишь, пора домой.",
            "Он взял кружки с чаем.", "Мы вышли из кружка любителей.",
            "Старинный каменный замок на вершине утёса молчаливо взирал на долину. \
             Дубовая дверь, окованная железом, оказалась заперта на ржавый замок.",
        ];
        let mut ours = Vec::new();
        for s in sentences {
            // export_homosolver.py records every candidate that is in homodict
            ours.extend(data.find(s).into_iter().filter(|c| data.variants(&c.word_lower).is_some()));
        }
        let vs = vectors.as_array().unwrap();
        let (mut bad_mark, mut bad_ids) = (0, 0);
        for (i, v) in vs.iter().enumerate() {
            let want_mark = v["raw_mark"].as_str().unwrap();
            let want_ids: Vec<i64> = serde_json::from_value(v["ids"].clone()).unwrap();
            let got_ids = data.encode(want_mark);
            if got_ids != want_ids {
                bad_ids += 1;
                println!("ids ❌ {want_mark}\n   want {want_ids:?}\n   got  {got_ids:?}");
            }
            match ours.get(i) {
                Some(c) if c.raw_mark == want_mark => {}
                other => {
                    bad_mark += 1;
                    println!("mark ❌ want: {want_mark}\n        got:  {:?}", other.map(|c| &c.raw_mark));
                }
            }
        }
        println!("{} векторов: окно контекста ❌{bad_mark}, токены ❌{bad_ids}", vs.len());
        assert_eq!((bad_mark, bad_ids), (0, 0));
    }
}

// ---- the case of a feminine noun in -ы/-и, by its neighbours (rules, no network) ----
//
// "сестры": сестры́ (of the sister, one) or сёстры (sisters)? The network chose the plural nearly
// always ("Красота сестры…" was read "сёстры": tolyos). What stands right before the word
// decides it in most sentences: a preposition of the genitive ("у сестры"), "нет", a feminine
// adjective in -ой/-ей ("младшей сестры"), a noun ("красота сестры") — one sister; a plural
// word ("мои", "младшие") — sisters. Where none of this is clear, the network decides as before.

/// Feminine nouns whose one-sister form (genitive) is stressed on the ending, the plural on the stem.
const GEN_OR_PLURAL: &[&str] = &[
    "беды", "блохи", "бороды", "борозды", "вдовы", "величины", "версты", "весны", "воды", "войны", "волны",
    "высоты", "глубины", "головы", "горы", "грозы", "губы", "десны", "длины", "доски", "дуги", "души", "дыры",
    "жены", "звезды", "земли", "зимы", "змеи", "иглы", "игры", "козы", "копны", "косы", "красоты", "лисы",
    "лозы", "луны", "метлы", "ноги", "норы", "нужды", "овцы", "орды", "осы", "пилы", "плиты", "полосы", "пчелы",
    "реки", "росы", "руки", "свечи", "свиньи", "семьи", "сестры", "скалы", "слезы", "смолы", "совы", "сосны",
    "спины", "среды", "стены", "стороны", "страны", "стрелы", "стрельбы", "строки", "строфы", "струны",
    "судьбы", "судьи", "травы", "трубы", "тюрьмы", "цены", "щеки",
];

const GEN_PREPS: &[&str] = &[
    "у", "для", "без", "от", "до", "из", "из-за", "из-под", "около", "возле", "после", "кроме", "вместо",
    "среди", "против", "напротив", "вокруг", "мимо", "вдоль", "ради", "позади", "впереди", "внутри", "вне",
    "сверх", "подле", "близ", "вроде", "насчёт", "насчет", "посреди", "накануне", "с", "со", "со стороны",
];
const PLURAL_WORDS: &[&str] = &[
    "мои", "твои", "свои", "наши", "ваши", "эти", "те", "все", "такие", "какие", "другие", "иные", "многие",
    "некоторые", "чьи", "сами",
];
/// Words in -ой/-ей that are not a feminine adjective before the noun.
const NOT_FEM_ADJ: &[&str] = &[
    "мой", "твой", "свой", "ей", "домой", "порой", "зимой", "весной", "тобой", "собой", "мной", "мною",
    "какой", "такой", "никакой", "другой", "иной", "простой", "постой", "стой", "налей", "пожалей", "сей",
];
/// Words after which the case cannot be told (the network decides).
const UNCLEAR: &[&str] = &[
    "и", "а", "но", "или", "да", "не", "ни", "же", "ли", "бы", "как", "что", "чтобы", "где", "когда", "тоже",
    "также", "уже", "ещё", "еще", "очень", "только", "даже", "вот", "это", "этот", "там", "тут", "здесь",
    "теперь", "потом", "сейчас", "тогда", "всегда", "никогда", "иногда", "снова", "опять", "вдруг", "сразу",
    "вскоре", "утром", "вечером", "днём", "днем", "ночью", "летом", "осенью", "потому", "поэтому", "хотя",
    "если", "пока", "чем", "он", "она", "оно", "они", "мы", "вы", "я", "ты", "мне", "тебе", "ему", "им", "нам",
    "вам", "себе", "кто", "есть", "будто", "словно", "точно", "лишь", "либо", "почти", "совсем", "затем",
    "два", "две", "три", "четыре", "оба", "обе", "полторы", "полтора", "где-то", "куда", "откуда", "зато",
    "сначала", "наконец", "всё", "все-таки", "всё-таки", "так", "там-то", "тут-то", "никак", "уж", "ведь",
    "разве", "неужели", "ещё", "тоже", "просто", "именно", "вообще",
    // prepositions of other cases: "под ноги", "на руки", "за руки", "в воды"
    "в", "во", "на", "под", "подо", "за", "про", "через", "сквозь", "о", "об", "обо", "по", "к", "ко", "над",
    "надо", "перед", "передо", "при", "между", "меж", "сквозь",
];

fn is_word_char(c: char) -> bool { is_cyr_letter(c) || c == '-' }

/// The words right before byte [at] of [text], nearest first, while only spaces stand between
/// (a comma, a dash or a full stop ends them).
fn words_before(text: &str, at: usize, n: usize) -> Vec<String> {
    let mut out = Vec::new();
    let mut s = &text[..at];
    for _ in 0..n {
        let t = s.trim_end_matches(|c: char| c == ' ' || c == '\u{a0}' || c == '+' || c == '\u{301}');
        if t.len() == s.len() && !out.is_empty() { break }
        if t.is_empty() { break }
        let last = t.chars().last().unwrap();
        if !is_cyr_letter(last) { break }
        let start = t.char_indices().rev().take_while(|&(_, c)| is_word_char(c) || c == '+' || c == '\u{301}').last().map(|(i, _)| i).unwrap_or(0);
        out.push(lower(&t[start..]).replace(['+', '\u{301}'], ""));
        s = &t[..start];
    }
    out
}

fn ends_any(w: &str, ends: &[&str]) -> bool { ends.iter().any(|e| w.ends_with(e)) }

/// The variant chosen by the neighbours (or None: the network decides).
pub fn case_rule(text: &str, c: &Candidate, vars: &[String]) -> Option<String> {
    if vars.len() != 2 || !GEN_OR_PLURAL.contains(&c.word_lower.as_str()) { return None }
    let gen = vars.iter().find(|v| v.ends_with("+ы") || v.ends_with("+и"))?.clone();
    let plural = vars.iter().find(|v| **v != gen)?.clone();
    // "…сестры не было дома", "сестры нет" — of the one (missing) sister, whatever stands before
    let after: Vec<String> = text[c.end..].trim_start_matches(|ch: char| ch == ' ' || ch == '\u{a0}')
        .split(|ch: char| !is_word_char(ch) && ch != '+' && ch != '\u{301}').take(2).map(|x| lower(x).replace(['+', '\u{301}'], "")).collect();
    let a0 = after.first().map(String::as_str).unwrap_or("");
    let a1 = after.get(1).map(String::as_str).unwrap_or("");
    if a0 == "нет" || (a0 == "не" && ["было", "будет", "стало", "оказалось"].contains(&a1)) { return Some(gen) }
    let w = words_before(text, c.start, 2);
    // "какие-то волны": the word without -то, -либо, -нибудь
    let bare = |x: &str| x.trim_end_matches("-то").trim_end_matches("-либо").trim_end_matches("-нибудь").to_string();
    let p0 = bare(w.first()?);
    let p = p0.as_str();
    let pp0 = w.get(1).map(|x| bare(x)).unwrap_or_default();
    let pp = pp0.as_str();
    let is = |list: &[&str], x: &str| list.contains(&x);
    if is(GEN_PREPS, p) { return Some(gen) }
    if p == "нет" || (pp == "не" && is(&["было", "будет", "стало", "осталось", "оказалось"], p)) { return Some(gen) }
    if is(&["его", "её", "ее", "их"], p) { return if is(GEN_PREPS, pp) { Some(gen) } else { None } }
    if plural_adj(p) {
        return Some(plural)
    }
    if p.chars().count() >= 3 && (p.ends_with("ой") || p.ends_with("ей")) && !is(NOT_FEM_ADJ, p) { return Some(gen) }
    // 1.88: "дымящейся травы", "начавшейся грозы" — a reflexive participle of one (feminine, genitive);
    // it ends in -ся and went to the "verb, the network decides" branch, which read "тра́вы"
    if p.chars().count() >= 6 && (p.ends_with("ейся") || p.ends_with("ойся")) { return Some(gen) }
    if is(UNCLEAR, p) || p.chars().count() < 3 { return None }
    // a verb, an adjective of another case or gender: the network
    if ends_any(p, &["ть", "ться", "ти", "чь", "л", "ла", "ло", "ли", "лся", "лась", "лось", "лись", "ет", "ёт",
        "ит", "ют", "ут", "ат", "ят", "ем", "ём", "им", "ешь", "ёшь", "ишь", "ете", "ите", "ся", "сь",
        "ый", "ий", "ая", "яя", "ое", "ее", "ую", "юю", "ом", "ым", "ою", "ею",
        // a gerund ("потерев руки"), an adverb ("эмпатически волны")
        "в", "вши", "вшись", "ски", "цки"]) { return None }
    // 2.00: not a noun but a verb or an adverb — «держи руки», «люблю горы», «задуй свечи», «к рождеству цены»,
    // «неисчислимы красоты», «скоро волны» were read «руки́», «горы́»… (checked on 1741 phrases: this branch
    // spoilt 24 and fixed 6): the network decides
    if !GEN_OR_PLURAL.contains(&p) && ends_any(p, &["и", "ы", "у", "ю", "о", "уй", "яй", "ай"]) { return None }
    // a noun before it: "красота сестры", "руки сестры" — of the one sister
    Some(gen)
}

// ---- one (genitive, stem stress) or many (plural, stressed -а́/-я́), by its neighbours ----
//
// 1.99: «положенные по закону права и титулы» was read «пра́ва» (tolyos): the network took «по закону
// права» for «закон пра́ва». The neighbours decide where they are clear, the network otherwise.

/// Nouns whose genitive singular is stressed on the stem and plural on the ending -а/-я
/// (not «дома»: also «at home»; not «века»: also «eyelids»).
const GEN_OR_PLURAL_A: &[&str] = &[
    "права", "слова", "дела", "места", "моря", "поля", "леса", "голоса", "города", "берега", "мастера",
    "края", "тела", "сердца", "зеркала", "облака", "острова", "паруса", "колокола", "номера", "вечера",
    "доктора", "профессора", "директора", "адреса", "поезда", "снега", "луга", "бока", "рога", "сорта",
    "провода", "паспорта", "цвета", "учителя",
];
/// Prepositions that may stand between a plural adjective and its noun: «сказанные в гневе слова».
const INNER_PREPS: &[&str] = &["в", "во", "на", "по", "с", "со", "от", "за", "до", "из", "у", "при", "для", "без", "к", "ко", "под", "над"];

// Neuter nouns with adjective-like endings can govern a genitive.
// Keep genuine plural modifiers (e.g. «свежие», «другие») intact.
fn neuter_noun(x: &str) -> bool {
    ends_any(x, &["оружие", "душие", "величие", "наличие", "отличие", "различие",
        "обличие", "благополучие", "разноречие", "противоречие"])
}

fn plural_adj(x: &str) -> bool {
    if neuter_noun(x) { return false }
    PLURAL_WORDS.contains(&x) || x.ends_with("ые") || ends_any(x, &["кие", "гие", "хие", "шие", "жие", "чие", "щие"])
}

pub fn neut_rule(text: &str, c: &Candidate, vars: &[String]) -> Option<String> {
    if vars.len() != 2 || !GEN_OR_PLURAL_A.contains(&c.word_lower.as_str()) { return None }
    let plural = vars.iter().find(|v| v.ends_with("+а") || v.ends_with("+я"))?.clone();
    let gen = vars.iter().find(|v| **v != plural)?.clone();
    let w = words_before(text, c.start, 4);
    let p = w.first().map(String::as_str).unwrap_or("");
    let pp = w.get(1).map(String::as_str).unwrap_or("");
    // «без права», «у моря», «нет места», «ни слова», «не было слова»
    if GEN_PREPS.contains(&p) || p == "нет" || p == "ни" || (pp == "не" && ["было", "будет", "стало", "осталось", "оказалось"].contains(&p)) {
        return Some(gen)
    }
    let after: Vec<String> = text[c.end..].trim_start_matches(|ch: char| ch == ' ' || ch == '\u{a0}')
        .split(|ch: char| !is_word_char(ch) && ch != '+' && ch != '\u{301}').take(2).map(|x| lower(x).replace(['+', '\u{301}'], "")).collect();
    let a0 = after.first().map(String::as_str).unwrap_or("");
    let a1 = after.get(1).map(String::as_str).unwrap_or("");
    if a0 == "нет" || (a0 == "не" && ["было", "будет", "стало", "оказалось"].contains(&a1)) { return Some(gen) }
    if neuter_noun(p) { return Some(gen) }
    // «свои права», «все слова», «старые леса»
    if plural_adj(p) { return Some(plural) }
    // «положенные по закону права», «сказанные в гневе слова»
    if w.len() >= 3 && INNER_PREPS.contains(&pp) && plural_adj(&w[2]) { return Some(plural) }
    // (not «и» + a word in -ы/-и: «права и титулы» are many, but «жители города и деревни» one each)
    None
}

// ---- words whose readings differ in «ё», by their neighbours ----
//
// 3.12: «а может, весла всё-таки оставить?» was read «весла́». Over 5000 sentences the network errs in one of
// ten such words, most of it in the few below. What the neighbours make clear is decided here, the rest is
// left to the network.

/// «вёсла» (many) or «весла́» (of one).
const NEUTER_YO: &[&str] = &[
    "весла", "ведра", "колеса", "стекла", "ребра", "гнезда", "зерна", "бревна", "сверла", "седла", "озера",
    "бедра", "веретена", "ремесла",
];
/// «слёзы» (many) or «слезы́» (of one) — not the people («сестры», «жены»), who own things.
const THINGS_YO: &[&str] = &["слезы", "звезды", "щеки", "десны", "пчелы", "блесны", "метлы"];
const NUMERALS: &[&str] = &["два", "две", "три", "четыре", "полтора", "полторы"];
const SOFT_PLURAL: &[&str] = &["последние", "синие", "нижние", "верхние", "средние", "соседние", "древние", "поздние",
    "ранние", "крайние", "лишние", "задние", "передние", "дальние", "летние", "зимние", "весенние", "осенние", "вечерние"];
/// With these «узнаешь», «осознает» may be of the time to come («скоро узна́ешь»): the network decides.
const TO_COME: &[&str] = &[
    "когда", "скоро", "потом", "однажды", "пока", "если", "может", "наконец", "вдруг", "тогда", "обязательно", "завтра",
    "сейчас", "тут", "рано", "поздно", "сразу", "точно", "наверняка", "через", "со", "теперь", "как", "откуда", "где",
    "кто", "никогда", "еще", "всё", "все", "придет", "время", "день", "сам", "сама", "сами", "вскоре", "только",
];

/// The word as the lists have it: lowercase, without stress, «е» for «ё».
fn bare_word(w: &str) -> String { lower(w).replace(['+', '\u{301}'], "").replace('ё', "е") }

/// The words after byte [at] up to the end of their part of the sentence, and the sign that ends it.
fn words_after(text: &str, at: usize) -> (Vec<String>, Option<char>) {
    let rest = &text[at..];
    let end = rest.char_indices().find(|&(_, ch)| matches!(ch, '.' | ',' | ';' | ':' | '?' | '!' | '…' | '—' | '–' | '«' | '»' | '"' | '(' | ')' | '\n'));
    let part = &rest[..end.map_or(rest.len(), |e| e.0)];
    (part.split(|ch: char| !is_word_char(ch) && ch != '+' && ch != '\u{301}').filter(|w| !w.is_empty() && *w != "-").map(bare_word).collect(),
        end.map(|e| e.1))
}

/// A verb whose object or subject «слёзы», «вёсла» would be («блестели», «вытирают», «вытер»), as far as the ending tells.
fn verb_before(p: &str) -> bool {
    !["если", "или", "нежели", "почти"].contains(&p) && p.chars().count() >= 4 &&
        (ends_any(p, &["ли", "лись", "лась", "лось", "лся", "ются", "ятся", "утся", "атся", "нула", "нул", "ают", "яют", "уют", "ите", "йте"])
        || ["вытер", "вытри", "вызвал", "вызвала", "вызвало", "увидел", "видел", "вижу", "видит", "утер", "утерла", "вытерла",
            "вытирал", "вытирала", "взял", "взяла", "бросил", "бросила", "поднял", "сложил", "опустил", "купил", "снял", "разбил",
            "вызывает", "вытирает", "сломал", "протер", "принес", "положил"].contains(&p))
}
/// Verbs that take the genitive: «коснулся щеки», «достигли звезды».
fn genitive_verb(p: &str) -> bool {
    ["косн", "касал", "касают", "достиг", "боял", "боят", "желал", "лиш", "хват", "держал", "держат", "добрал", "доплы", "дошли"].iter().any(|b| p.starts_with(b))
}
fn plural_verb(a: &str) -> bool {
    a.chars().count() >= 4 && !["если", "нежели"].contains(&a) && ends_any(a, &["ли", "лись", "ют", "ут", "ят", "ются", "ятся", "утся", "атся"])
}

pub fn yo_rule(text: &str, c: &Candidate, vars: &[String]) -> Option<String> {
    if vars.len() != 2 || !has_yo(vars) { return None }
    let word = c.word_lower.as_str();
    let yo = || vars.iter().find(|v| v.contains('ё')).cloned();
    let ye = || vars.iter().find(|v| !v.contains('ё')).cloned();
    if text[c.end..].starts_with(['-', '\u{2011}']) { return None }
    // no such words as «отме́нен», «потря́сен»
    if word == "отменен" || word == "потрясен" { return yo() }

    let before: Vec<String> = words_before(text, c.start, 8).iter().map(|w| w.replace('ё', "е")).collect();
    let b = |i: usize| before.get(i).map(String::as_str).unwrap_or("");
    let (after, sign) = words_after(text, c.end);
    let a = |i: usize| after.get(i).map(String::as_str).unwrap_or("");
    let is = |list: &[&str], x: &str| list.contains(&x);
    let has = |list: &[&str]| before.iter().chain(after.iter()).any(|w| list.contains(&w.as_str()));
    let coming = || ["когда", "если", "придет", "пройдет", "наступит", "время", "скоро", "однажды", "потом", "пока", "чтобы",
        "давай", "давайте", "никогда", "когда-нибудь", "едва", "вряд"].iter().any(|w| text_has(text, w));
    let question = text[c.end..].find(['.', '!', '?', '…', '\n']).is_some_and(|i| text[c.end + i..].starts_with('?'));
    // what stands right before the word, spaces aside
    let left = text[..c.start].trim_end_matches([' ', '\u{a0}']).chars().last();
    let starts = left.map_or(true, |ch| matches!(ch, '.' | '!' | '?' | '…' | '—' | '–' | ':' | ';' | '«' | '"' | '\n'));

    match word {
        "черт" => {
            // «много черт», «без новых черт» — the features
            if is(GEN_PREPS, b(0)) || is(&["много", "мало", "несколько", "сколько", "ряд", "набор", "сочетание", "нет", "немало", "их",
                "его", "ее"], b(0)) || ends_any(b(0), &["ых", "их"]) { return None }
            if is(&["возьми", "побери", "подери", "дери", "знает", "попутал", "дернул", "разберет", "бы", "с", "ногу"], a(0))
                || (is(&["тебя", "вас", "меня", "их", "нас", "ее", "его"], a(0)) && is(&["возьми", "побери", "подери", "дери", "знает", "дернул", "попутал", "разберет"], a(1)))
                || (starts && !is(&["лица", "характера"], a(0))) { return yo() }
            return None
        }
        "черта" => {
            if is(&["у", "для", "от", "кроме", "против", "помяни", "зови", "зовите", "малюй", "поминать", "поминай", "боится", "боюсь",
                "боишься", "лучше", "хуже", "страшнее", "никакого", "самого", "этого", "того", "старого", "лысого", "какого", "живого"], b(0))
                || (starts && (a(0) == "нет" || (a(0) == "не" && is(&["существует", "бывает", "бойся", "боюсь", "зови", "видел", "поминай"], a(1))))) || (a(0) == "с" && a(1) == "два") { return yo() }
            return None
        }
        "черту" => {
            if is(&["к", "ко", "самому", "этому", "тому", "лысому"], b(0)) || (b(0) == "ни" && left_part_has(text, c.start, "богу")) { return yo() }
            return None
        }
        "осознает" | "осознаем" | "осознаешь" | "осознаете" => return if has(TO_COME) || coming() { None } else { yo() },
        "признает" | "признаем" | "признаешь" | "признаете" => {
            // «он признаёт, что…», «вы признаёте свою вину?»
            if has(TO_COME) || coming() { return None }
            let says = after.is_empty() && sign == Some(',') && bare_word(text[c.end..].trim_start_matches([',', ' ', '\u{a0}'])).starts_with("что");
            if says || (question && (word == "признаете" || word == "признаешь")) { return yo() }
            return None
        }
        "узнаешь" | "узнаете" => {
            if !question || has(TO_COME) { return None }
            // (not «не узнаешь, во сколько отходит поезд»)
            if (b(0) == "не" && !(after.is_empty() && sign == Some(','))) || (is(&["меня", "нас"], b(0)) && is(&["ты", "вы", "не"], b(1)))
                || is(&["меня", "нас", "этого", "эту", "этот", "этих", "ту", "того", "тех", "человека", "мужчину", "женщину", "голос",
                    "почерк", "кого-нибудь", "мой", "своего", "свою", "свой"], a(0)) { return yo() }
            return None
        }
        "поешь" => {
            if has(&["если", "сначала", "тоже", "хоть", "пока", "сперва", "супа", "каши", "немного", "давай"]) { return None }
            let sings = |w: &String| ["песн", "романс", "арию", "гимн", "колыбельн", "серенад", "частушк"].iter().any(|x| w.starts_with(x))
                || ["хоре", "басом", "тенором", "соло", "фальшиво"].contains(&w.as_str());
            if after.iter().any(sings) || before.iter().any(sings) { return yo() }
            let you = before.iter().take(3).any(|w| w == "ты");
            if you && !has(&["когда"]) && (before.iter().any(|w| is(&["как", "где", "почему", "зачем", "что", "чего", "кому", "красиво",
                "хорошо", "лучше", "плохо", "насколько"], w)) || is(&["лучше", "хуже", "хорошо", "плохо", "красиво", "гораздо", "очень", "прекрасно"], a(0))
                || (a(0) == "так" && is(&["хорошо", "красиво", "же"], a(1)))) { return yo() }
            return None
        }
        "счета" => {
            if is(GEN_PREPS, b(0)) || is(NUMERALS, b(0)) || (is(NUMERALS, b(1)) && ends_any(b(0), &["ых", "их"])) || b(0) == "нет" || of_one(b(0))
                || is(&["номер", "номера", "номеру", "остаток", "оплата", "оплату", "оплаты", "сумма", "сумму", "половину", "владелец", "баланс",
                    "состояние", "закрытие", "открытие", "закрытия", "открытия", "изменение", "изменении", "изменения", "разницу", "выписка", "выписку", "ради"], b(0)) { return yo() }
            return if plural_adj(b(0)) { ye() } else { None }
        }
        _ => {}
    }

    let neuter = is(NEUTER_YO, word);
    let thing = is(THINGS_YO, word);
    let fem = is(GEN_OR_PLURAL, word);
    if !neuter && !fem { return None }
    let denied = has(&["не", "нет", "ни"]);
    // «две сестры́», «три младшие сестры́», «два больших озера»; «четыре стороны» stay the network's
    // («часа через два мои сёстры» — the numeral is not theirs)
    if is(NUMERALS, b(0)) || (is(NUMERALS, b(1)) && !is(&["через", "за", "в", "к", "после", "до"], b(2)) && (plural_adj(b(0)) || is(SOFT_PLURAL, b(0)) || ends_any(b(0), &["ых", "их"]))) { return ye() }
    if is(SOFT_PLURAL, b(0)) || (word == "щеки" && b(0) == "обе") { return yo() }
    // «Мэри и Элис — сёстры», «мы не сёстры»
    if word == "сестры" && ((after.is_empty() && matches!(left, Some('—' | '–')))
        || (b(0) == "не" && after.is_empty() && !is(&["без", "для", "у", "от", "а", ""], b(1)))) { return yo() }
    // «у меня слёзы», «у неё дёсны кровоточат»
    if b(1) == "у" && !neuter && is(&["меня", "тебя", "него", "нее", "них", "нас", "вас"], b(0)) && !denied { return yo() }
    if neuter {
        if is(GEN_PREPS, b(0)) || b(0) == "нет" || b(0) == "ни" || of_one(b(0)) || a(0) == "нет"
            || (b(1) == "не" && is(&["было", "будет", "стало", "осталось", "оказалось"], b(0))) { return ye() }
        if plural_adj(b(0)) { return yo() }
    }
    if starts || (neuter && left == Some(',') && !after.is_empty() && !is(&["и", "или", "да"], a(0))) {
        if neuter && is(&["и", "или", "да"], a(0)) { return None }
        // «Звёзды красивые», «а может, вёсла оставить»; not «Сестры не было»
        return if denied || (starts && !neuter && !thing && !plural_verb(a(0))) { None } else { yo() }
    }
    if neuter || thing {
        if word == "слезы" && is(&["глазах", "щеках", "лице", "голосе"], b(0)) && !denied { return yo() }
        if !denied && !genitive_verb(b(0)) && verb_before(b(0)) { return yo() }
        // «в темноте звёзды светят»
        // (not «на рукоятке весла темнели зарубки»)
        if thing && !denied && is(PREPS, b(1)) && plural_verb(a(0)) { return yo() }
    }
    None
}

/// «своего», «старого» — but not «его» alone.
fn of_one(w: &str) -> bool { w.chars().count() >= 4 && ends_any(w, &["ого", "его"]) && !["много", "немного", "всего", "ничего", "него", "чего", "отчего", "итого", "строго", "дорого", "долго"].contains(&w) }

/// The word stands before byte [at] in the same sentence («ни богу свечка, ни чёрту кочерга»).
fn left_part_has(text: &str, at: usize, word: &str) -> bool {
    let from = text[..at].rfind(['.', '!', '?', '…', '\n']).map_or(0, |i| i + text[i..].chars().next().unwrap().len_utf8());
    text_has(&text[from..at], word)
}

fn text_has(text: &str, word: &str) -> bool {
    text.split(|ch: char| !is_word_char(ch) && ch != '+' && ch != '\u{301}').any(|w| bare_word(w) == word)
}

// ---- "все" (everyone) or "всё" (everything), by its neighbours (rules, no network) ----
//
// 1.88: «Все на корабль!» was read «всё» (tolyos). The network decides where nothing below is clear.

/// Phrases that are «всё» though a preposition follows: «всё в порядке», «всё на месте».
const VSYO_PHRASES: &[&str] = &[
    "в порядке", "в норме", "в силе", "в прошлом", "в руках", "в ажуре", "в сборе", "в целом", "на месте",
    "на мази", "на свете", "по плану", "по-прежнему", "по-старому", "по-другому", "к лучшему", "к тому",
    "за всё", "за то", "в том", "на том",
];
/// Words in -ы/-и after which it is still «всё»: «всё почти готово», «всё ли».
const VSYO_BEFORE_I: &[&str] = &["почти", "таки", "впереди", "позади", "внутри", "снаружи", "сзади", "ли", "и", "ни", "бы"];

// 3.11: «из-за такой практики проигрывают все: и новичок, и босс» was read «всё»: nothing follows «все»
// in its part of the sentence, and the network guesses there. The words before it decide: is it the
// one who does it («проигрывают все») or what it is done to («они проигрывают всё»)?

/// Plural verb forms that take no object (tools/vse_verbs.py): «пришли все», «молчат все».
fn no_object_verb(w: &str) -> bool {
    static SET: std::sync::OnceLock<HashSet<&'static str>> = std::sync::OnceLock::new();
    SET.get_or_init(|| include_str!("vse_verbs.txt").lines().filter(|l| !l.is_empty()).collect()).contains(w)
}
/// Short plural adjectives: «виноваты все», «довольны все» (not «должны всё», «способны на всё»).
const SHORT_PLURAL: &[&str] = &[
    "виноваты", "довольны", "недовольны", "согласны", "несогласны", "рады", "правы", "неправы", "живы", "здоровы",
    "мертвы", "счастливы", "несчастны", "голодны", "сыты", "пьяны", "заняты", "свободны", "равны", "смертны",
    "знакомы", "готовы", "уверены", "убеждены", "удивлены", "потрясены", "поражены", "напуганы", "испуганы",
    "расстроены", "разочарованы", "обижены", "наказаны", "ранены", "убиты", "спасены", "арестованы", "приглашены",
    "взволнованы", "обеспокоены", "встревожены", "возмущены", "заинтересованы", "влюблены", "женаты", "замужем",
    "молоды", "стары", "умны", "глупы", "хороши", "больны", "бессильны", "беспомощны", "одиноки", "невиновны",
];
/// Presents and futures with «все» for the one who acts unless somebody else is named in the sentence.
const WIN_LOSE: &[&str] = &["проигрывают", "выигрывают", "проиграют", "выиграют", "побеждают", "победят", "победили"];
/// The object standing before the verb: «это знают все», «его любили все».
const OBJECT: &[&str] = &["это", "его", "ее", "их", "меня", "тебя", "нас", "вас", "которого", "которую", "которых"];
/// Words that neither act nor are acted upon.
const BY_THE_WAY: &[&str] = &[
    "и", "а", "но", "да", "не", "же", "ведь", "ли", "бы", "вот", "уж", "уже", "еще", "теперь", "сейчас", "тогда",
    "потом", "здесь", "тут", "там", "так", "тоже", "также", "всегда", "иногда", "обычно", "часто", "редко", "давно",
    "сразу", "просто", "именно", "почти", "очень", "сегодня", "завтра", "вчера", "конечно", "видимо", "наверное",
    "наверняка", "однако", "поэтому", "потому", "зато", "итак", "увы", "значит", "что", "как", "когда", "если",
    "где", "чтобы", "хотя", "мне", "тебе", "ему", "ей", "нам", "вам", "им", "себе", "хорошо", "прекрасно",
    "отлично", "неизбежно", "одинаково", "обязательно", "точно", "действительно", "правда", "в конце концов",
];
const PREPS: &[&str] = &[
    "в", "во", "на", "с", "со", "от", "ото", "из", "из-за", "из-под", "за", "до", "для", "без", "по", "под", "над",
    "при", "после", "перед", "между", "о", "об", "обо", "у", "к", "ко", "через", "благодаря", "вместо", "кроме",
    "среди", "ради", "вокруг", "около", "против",
];

/// The words of a sentence's part that could name who acts: «у них», «от такой практики» and the like
/// are passed over. A word in doubt counts as one that could.
fn names_someone(words: &[String]) -> bool { actors_and_objects(words).0 }

/// (somebody who acts may be named, an object of the verb stands there: «это», «его» — not «у него», «его смерти»).
fn actors_and_objects(words: &[String]) -> (bool, bool) {
    const WHO: &[&str] = &["они", "мы", "вы", "я", "ты", "он", "она", "кто", "которые", "люди", "дети"];
    if words.iter().any(|w| WHO.contains(&w.as_str())) { return (true, false) }
    let mut object = false;
    let mut i = 0;
    while i < words.len() {
        let w = words[i].as_str();
        if PREPS.contains(&w) {
            // the preposition's own words: adjectives and the like, then one noun
            i += 1;
            let from = i;
            while i < words.len() && of_the_noun(&words[i]) { i += 1 }
            // «за игрой игроки…»: the adjective was the noun, and these are the ones who act
            if let Some(n) = words.get(i) {
                if i > from && ["в", "во", "на", "за", "под", "над", "с", "со", "при", "по", "к", "ко", "о", "об", "перед", "между"].contains(&w)
                    && ends_any(n, &["ы", "ки", "ги", "хи", "жи", "ши", "щи"]) { return (true, false) }
            }
            i += 1;
        } else if OBJECT.contains(&w) {
            object = true;
            i += 1;
        } else if BY_THE_WAY.contains(&w) {
            i += 1;
        } else {
            return (true, false)
        }
    }
    (false, object)
}

/// «продать», «пытаться», «унести»: «все» may belong to it («продать они готовы всё»).
fn infinitive(w: &str) -> bool {
    w.chars().count() >= 4 && ends_any(w, &["ть", "ться", "ти", "тись", "чь", "чься"])
        && !["опять", "мать", "ночь", "дочь", "речь", "часть", "смерть", "пять", "шесть", "десять", "почти", "дети"].contains(&w)
}

/// An adjective or a pronoun standing before its noun in a case of its own: «такой», «этого», «новых».
fn of_the_noun(w: &str) -> bool {
    ["его", "ее", "их", "эту", "эти", "этом", "том", "той", "своем", "моем", "твоем", "нашем", "вашем", "одном", "всю",
        "весь", "все", "самом", "чьем"].contains(&w)
        || (w.chars().count() >= 4 && ends_any(w, &["ого", "его", "ому", "ему", "ой", "ей", "ую", "юю", "ых", "их",
            "ым", "им", "ыми", "ими", "ые", "ие", "ый", "ий", "ое"]))
}

/// «все» ends its part of the sentence: do the words before it make it «everyone»?
fn vse_before(text: &str, c: &Candidate) -> bool {
    let plain = |w: &str| lower(w).replace(['+', '\u{301}'], "").replace('ё', "е");
    let rest = text[c.end..].trim_start_matches([' ', '\u{a0}', '\u{301}']);
    if let Some(tail) = rest.strip_prefix(',') {
        let after: Vec<String> = tail.split(|ch: char| !is_word_char(ch) && ch != '+' && ch != '\u{301}')
            .filter(|w| !w.is_empty()).take(3).map(|w| plain(w)).collect();
        let a = |i: usize| after.get(i).map(String::as_str).unwrap_or("");
        // «сделали всё, что могли», «есть всё, о чём мечтали»
        // «все, кого я знаю», «все, у кого есть дети», «все, кому не лень» (not «Всё, кто следующий?»)
        let who = |w: &str| ["кто", "кого", "кому", "кем", "ком"].contains(&w);
        let ends = tail.find(['.', '!', '?', '…', '\n']).map(|i| &tail[i..]).unwrap_or("");
        let before = words_before(text, c.start, 2);
        // («готов на всё, кем бы ни был противник»)
        let after_prep = before.first().is_some_and(|w| PREPS.contains(&w.as_str()) || w == "про");
        if !after_prep && a(1) != "бы" && a(2) != "бы" && (who(a(0)) || (PREPS.contains(&a(0)) && who(a(1)))) && !ends.starts_with('?')
            && before != ["и", "вот"] { return true }
        let what = |w: &str| ["что", "чего", "чему", "чем", "чтобы", "чтоб"].contains(&w);
        if what(a(0)) || (PREPS.contains(&a(0)) && what(a(1))) { return false }
    }
    // the sentence up to «все», cut into its parts; the last one is where «все» stands
    let head = &text[..c.start];
    let from = head.rfind(['.', '!', '?', '…', '\n', ';', ':', '«', '»', '"', '„', '“', '”', '(', ')', '—', '–'])
        .map(|i| i + head[i..].chars().next().unwrap().len_utf8()).unwrap_or(0);
    let mut parts: Vec<Vec<String>> = head[from..].split(',').map(|p| p
        .split(|ch: char| !is_word_char(ch) && ch != '+' && ch != '\u{301}')
        .filter(|w| !w.is_empty() && *w != "-").map(|w| plain(w)).collect()).collect();
    let mut here = parts.pop().unwrap_or_default();
    let Some(verb) = here.pop() else { return false };
    let verb = verb.as_str();
    // «проверять они будут всё», «продать они готовы всё»
    if here.iter().any(|w| infinitive(w)) { return false }
    // «пришли мне всё» — send it
    if ["пришли", "вышли", "пошли"].contains(&verb) && here.iter().any(|w| ["ты", "мне", "нам", "только"].contains(&w.as_str())) { return false }
    if no_object_verb(verb) || SHORT_PLURAL.contains(&verb) { return true }
    let len = verb.chars().count();
    // «собрались все», «ошибаются все»
    if len >= 6 && ends_any(verb, &["лись", "ются", "утся", "ятся", "атся"]) { return true }
    if len < 4 || !ends_any(verb, &["ли", "ют", "ут", "ят", "ат"]) || ["если", "нежели"].contains(&verb) { return false }
    let (someone, object) = actors_and_objects(&here);
    if someone { return false }
    let last = here.last().map(String::as_str).unwrap_or("");
    // «это знают все», «его любят все», «праздник, который ждут все», «об этом знают все», «так думают все»
    if object { return true }
    if last == "так" && ["говорят", "говорили", "думают", "думали", "считают", "считали", "делают", "делали", "полагают",
        "полагали", "скажут", "сделают"].contains(&verb) { return true }
    if here.len() >= 2 && ["об", "про"].contains(&here[here.len() - 2].as_str()) && ["этом", "это"].contains(&last) { return true }
    // «проигрывают все»: nobody else is named, neither here nor (a pronoun) earlier in the sentence
    // (after a dash the one who acts may stand before it: «они рискуют — и проигрывают всё»)
    if WIN_LOSE.contains(&verb) && here.iter().any(|w| PREPS.contains(&w.as_str()))
        && !head[..from].ends_with(['—', '–', ':', ';', ')', '»']) {
        let aside = |p: &Vec<String>| p.is_empty() || p.join(" ") == "к сожалению" || p.join(" ") == "к счастью"
            || !names_someone(p);
        return parts.iter().all(aside)
    }
    false
}

pub fn vse_rule(text: &str, c: &Candidate, vars: &[String]) -> Option<String> {
    if c.word_lower != "все" { return None }
    let vse = vars.iter().find(|v| v.ends_with("+е"))?.clone();
    // the next words up to the end of the sentence part (a comma, a dash or a full stop ends them)
    let rest = &text[c.end..];
    // «все-таки», «все-все»: not these rules' words
    if rest.starts_with(['-', '\u{2011}']) { return None }
    let cut = rest.find(|ch: char| matches!(ch, '.' | ',' | ';' | ':' | '?' | '!' | '…' | '—' | '–' | '»' | '"' | '\n')).unwrap_or(rest.len());
    let part = &rest[..cut];
    let next: Vec<String> = part.split(|ch: char| !is_word_char(ch) && ch != '+' && ch != '\u{301}')
        .filter(|w| !w.is_empty()).map(|w| lower(w).replace(['+', '\u{301}'], "")).collect();
    let n0 = next.first().map(String::as_str).unwrap_or("");
    if n0.is_empty() { return if vse_before(text, c) { Some(vse) } else { None } }
    let starts = words_before(text, c.start, 1).is_empty();
    let len = n0.chars().count();
    // «все мы», «все они»
    if ["мы", "вы", "они"].contains(&n0) { return Some(vse) }
    // 3.12: «все озёра», «все слова» (not «всё дела, дела»)
    let n = n0.replace('ё', "е");
    if NEUTER_YO.contains(&n.as_str()) || (n != "дела" && GEN_OR_PLURAL_A.contains(&n.as_str())) { return Some(vse) }
    // «все новые», «все члены»: a plural adjective or noun
    if len >= 4 && !VSYO_BEFORE_I.contains(&n0) && ends_any(n0, &["ые", "ие", "ых", "их", "ы", "и"]) &&
        !ends_any(n0, &["ли", "ти", "чи"]) { return Some(vse) }
    // «Все ушли», «Все молчат» — at the start, a plural verb
    if starts && len >= 4 && ends_any(n0, &["ли", "лись", "ют", "ят", "ут", "ат", "ются", "ятся", "утся", "атся"]) {
        return Some(vse)
    }
    // «Все на корабль!», «Все по местам!» — a call to everyone: at the start, a preposition, a short part
    // ending in «!» (but «Всё в порядке!»)
    if starts && ["на", "в", "во", "к", "ко", "по", "за"].contains(&n0) && next.len() <= 3 &&
        rest[cut..].starts_with('!') {
        let two = next.iter().take(2).cloned().collect::<Vec<_>>().join(" ");
        if !VSYO_PHRASES.contains(&two.as_str()) { return Some(vse) }
    }
    None
}


#[cfg(test)]
mod yo_tests {
    use super::*;

    #[test]
    fn readings_that_differ_in_yo() {
        let v = |a: &[&str]| a.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        assert!(has_yo(&v(&["ст+ёкла", "стекл+а"])));
        assert!(!has_yo(&v(&["з+амок", "зам+ок"])));
        assert!(same_reading("ст+ёкла", "ст+екла"));
        assert!(!same_reading("ст+ёкла", "стекл+а"));
    }

    /// The bundled dictionary itself (app/src/main/assets/homosolver).
    #[test]
    fn bundled_words_with_yo_are_left_to_the_built_in_network() {
        let dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/main/assets/homosolver");
        let d = HomoData::load(&dir).unwrap();
        for w in ["стекла", "звезды", "слезы", "щеки", "колеса", "пчелы", "гнезда", "козел", "моем"] {
            assert!(d.yo_differs(w), "{w}");
        }
        for w in ["замок", "мука", "атлас", "дом"] { assert!(!d.yo_differs(w), "{w}"); }
        assert_eq!(HomoData::render("Стекла", "ст+ёкла"), "Ст+ёкла");
    }
}

#[cfg(test)]
mod yo_rule_tests {
    use super::*;

    /// The reading of the sentence's word marked with «*»: Some(true) — with «ё», None — the network decides.
    fn says(t: &str) -> Option<bool> {
        let data = HomoData::load(Path::new(concat!(env!("CARGO_MANIFEST_DIR"), "/../app/src/main/assets/homosolver"))).unwrap();
        let at = t.find('*').unwrap();
        let text = t.replace('*', "");
        let c = data.find(&text).into_iter().find(|c| c.start == at).unwrap();
        yo_rule(&text, &c, data.variants(&c.word_lower).unwrap()).map(|v| v.contains('ё'))
    }

    #[test]
    fn by_the_neighbours() {
        for t in ["обзаведётесь современным радаром? Кстати, а может, *весла всё-таки оставить? Вдруг пригодятся",
            "Гребцы дружно подняли *весла.", "Старые *весла лежали на дне.", "*Весла скрипели.", "В темноте *звезды светят ярче.",
            "Марафон *отменен.", "Я *потрясен.", "Мне нравится, как ты *поешь.", "Он *осознает опасность.", "Ты меня не *узнаешь?",
            "Он снял деньги со своего *счета.", "Где ты, *черт возьми, был?", "Все *озера замёрзли.", "У меня *слезы на глазах.",
            "Мэри и Элис — *сестры.", "Он поцеловал её в обе *щеки."] {
            assert_eq!(says(t), Some(true), "{t}");
        }
        for t in ["Справа от него *весла мерно вздымались.", "У него *ребра торчали под кожей.", "Часа через два мои *сестры вернулись домой."] {
            assert_ne!(says(t), Some(false), "{t}");
        }
        for t in ["У него нет *весла.", "Без *весла не уплыть.", "Он ударил краем сломанного *весла.", "Два *весла лежали рядом.",
            "У неё две *сестры.", "У него три младшие *сестры.", "Глубина этого *озера неизвестна.", "Надо оплатить новые *счета."] {
            assert_eq!(says(t), Some(false), "{t}");
        }
        for t in ["Скоро ты всё *узнаешь?", "Когда он *осознает это, будет поздно.", "*Поешь немного.", "Ты тоже *поешь, а то устанешь.",
            "Эта *черта мне нравится.", "Он ни *черта не знает.", "Он коснулся *щеки.", "*Сестры дома не было.", "Обломок *весла торчал из воды.",
            // (found by the second opinion)
            "У него *счета в трёх банках.", "Ты *поешь как следует перед дорогой.", "Ты не *узнаешь, во сколько отходит поезд?",
            "Давайте *признаем, что ошиблись.", "Пройдёт год, и он *осознает свою ошибку.", "*Зерна и муки хватит до весны.",
            "Слава богу, на карте обозначили и *черту города.", "В мальчике было много *черт его отца.",
            "*Черта не доходила до края листа.", "Через два дня *счета были оплачены."] {
            assert_ne!(says(t), Some(true), "{t}");
        }
    }
}

#[cfg(test)]
mod vse_tests {
    use super::*;

    fn pick(text: &str, word: &str, vars: &[&str], rule: fn(&str, &Candidate, &[String]) -> Option<String>) -> Option<String> {
        let start = text.find(word).unwrap();
        let c = Candidate { start, end: start + word.len(), word: word.to_string(), word_lower: lower(word),
            raw_mark: String::new(), phrase_choice: None };
        rule(text, &c, &vars.iter().map(|s| s.to_string()).collect::<Vec<_>>())
    }

    #[test]
    fn vse_everyone_or_everything() {
        let v = ["вс+е", "вс+ё"];
        let r = |t: &str| pick(t, if t.contains("Все") { "Все" } else { "все" }, &v, vse_rule);
        assert_eq!(r("– Все на корабль! Петя, готовь машину."), Some("вс+е".into()));
        assert_eq!(r("Все по местам!"), Some("вс+е".into()));
        assert_eq!(r("Все члены команды были на месте."), Some("вс+е".into()));
        assert_eq!(r("Все ушли домой."), Some("вс+е".into()));
        assert_eq!(r("Этой зимой все озера замерзли."), Some("вс+е".into()));
        assert_eq!(r("Мы все знали это."), None);
        assert_eq!(r("Все в порядке!"), None);
        assert_eq!(r("Все равно он придёт."), None);
        assert_eq!(r("Все почти готово."), None);
        assert_eq!(r("Он все таки пришёл."), None);
        assert_eq!(r("Он все-таки пришёл."), None);
        assert_eq!(r("Вот и все."), None);
    }

    #[test]
    fn vse_at_the_end_by_the_words_before() {
        let v = ["вс+е", "вс+ё"];
        let r = |t: &str| pick(t, "все", &v, vse_rule).is_some();
        for t in ["К сожалению, из-за такой практики проигрывают все: и сам новичок, и его босс, и компания в целом.",
            "В такой войне проигрывают все.", "От этого выигрывают все: и покупатели, и продавцы.",
            "Об этом знают все.", "Это знают все.", "Это понимают все, кроме него.", "Так думают все.", "Его любили все.",
            "Пришли все: и старики, и дети.", "Ошибаются все.", "За обедом молчали все.", "Вечером собрались все, кто мог ходить.",
            "В этом виноваты все: и отец, и мать.", "Почти все, кого я знаю, умеют плавать.", "Меня ругают все, кому не лень.",
            "Там были все, у кого есть дети."] {
            assert!(r(&t.replace("Все", "все")), "{t}");
        }
        for t in ["Они проигрывают все: и деньги, и дома.", "Игроки проигрывают все: деньги, дом и семью.",
            "Игроки, к сожалению, проигрывают все.", "Люди, которые играют, проигрывают все.", "Они знают все.",
            "Его друзья знают все.", "На рынке продают все.", "Там знают все.", "Мы сделали все, что могли.",
            "Они понимают все, что им говорят.", "Они могут все.", "Они успели все.", "Ему рассказали все.",
            "У него отняли все.", "Дети съели все: и суп, и кашу.", "Сгорело все: и дом, и сарай.",
            "Они пришли все-таки вовремя.", "Они должны все.", "Вот и все, кто бы сомневался.", "Если он создал все, кто создал его?", "Смеются все громче.",
            // (found by the second opinion)
            "Проверять они будут все, до последней мелочи.", "Обсуждать они привыкли все, даже сны.",
            "Продать они готовы все, даже дом.", "Продать они собирались все, даже дом.",
            "Вывезти они пытались все, вплоть до дверных ручек.", "Я готов на все, кем бы ни оказался мой противник.",
            "После внезапной его смерти продали все, даже дом.", "За игрой они проигрывают все, до последней копейки.",
            "За игрой игроки проигрывают все.", "Они рискуют — и проигрывают все.", "И так потеряли все, даже надежду.",
            "Они солгали все, от первого до последнего слова.", "Ты только вышли все, одним пакетом."] {
            assert!(!r(t), "{t}");
        }
    }

    /// The whole way with the real network: HOMO_DIR=… ORT_DYLIB_PATH=… cargo test --lib vse_real -- --ignored --nocapture
    #[test]
    #[ignore]
    fn vse_real() {
        let mut homo = crate::helper::HomoRuntime::load(Path::new(&std::env::var("HOMO_DIR").unwrap()), 2).unwrap();
        for (t, want) in [
            ("К сожалению, из-за такой практики проигрывают все: и сам новичок, и его босс, и компания в целом.", "вс+е"),
            ("Об этом знают все.", "вс+е"), ("Так думают все.", "вс+е"), ("Все, кого я знаю, умеют плавать.", "Вс+е"),
            ("Они знают все.", "вс+ё"), ("На рынке продают все.", "вс+ё"), ("Мы сделали все, что могли.", "вс+ё"),
            ("Он все-таки пришёл.", "вс+ё"), ("Вот и все.", "вс+ё"),
        ] {
            let by_rules = homo.resolve_rules(t).unwrap();
            let got = homo.resolve(t).unwrap();
            println!("{got} | {by_rules}");
            assert!(got.contains(want), "{got}");
        }
    }

    /// A file's lines with the stresses chosen (rules and the network): RES_IN=… RES_OUT=… HOMO_DIR=… ORT_DYLIB_PATH=…
    /// cargo test --release --lib resolve_file -- --ignored
    #[test]
    #[ignore]
    fn resolve_file() {
        let mut homo = crate::helper::HomoRuntime::load(Path::new(&std::env::var("HOMO_DIR").unwrap()), 2).unwrap();
        let text = std::fs::read_to_string(std::env::var("RES_IN").unwrap()).unwrap();
        let out: Vec<String> = text.lines().map(|l| homo.resolve(l).unwrap()).collect();
        std::fs::write(std::env::var("RES_OUT").unwrap(), out.join("\n")).unwrap();
    }

    /// What the rules say of a file's lines: VSE_IN=… VSE_OUT=… cargo test --lib vse_corpus -- --ignored
    #[test]
    #[ignore]
    fn vse_corpus() {
        let text = std::fs::read_to_string(std::env::var("VSE_IN").unwrap()).unwrap();
        let v: Vec<String> = ["вс+е", "вс+ё"].iter().map(|s| s.to_string()).collect();
        let mut out = String::new();
        for l in text.lines() {
            let mut at = 0;
            while let Some(i) = l[at..].find("все").into_iter().chain(l[at..].find("Все")).min() {
                let (start, end) = (at + i, at + i + "все".len());
                at = end;
                if l[..start].chars().last().is_some_and(is_word_char) || l[end..].chars().next().is_some_and(is_word_char) { continue }
                let c = Candidate { start, end, word: l[start..end].into(), word_lower: "все".into(), raw_mark: String::new(), phrase_choice: None };
                if let Some(x) = vse_rule(l, &c, &v) { out += &format!("{start}\t{x}\t{l}\n"); }
            }
        }
        std::fs::write(std::env::var("VSE_OUT").unwrap(), out).unwrap();
    }

    #[test]
    fn neuter_one_or_many() {
        let v = ["пр+ава", "прав+а"];
        let r = |t: &str| pick(t, "права", &v, neut_rule);
        assert_eq!(r("получил все положенные по закону права и титулы."), Some("прав+а".into()));
        assert_eq!(r("Он защищал свои права."), Some("прав+а".into()));
        assert_eq!(r("права и обязанности сторон"), None);
        assert_eq!(r("Он остался без права голоса."), Some("пр+ава".into()));
        assert_eq!(r("У него нет права на ошибку."), Some("пр+ава".into()));
        assert_eq!(r("Знание права помогает."), None);
        assert_eq!(r("Ты права."), None);
        assert_eq!(pick("сказанные в гневе слова", "слова", &["сл+ова", "слов+а"], neut_rule), Some("слов+а".into()));
        assert_eq!(pick("Он не сказал ни слова.", "слова", &["сл+ова", "слов+а"], neut_rule), Some("сл+ова".into()));
        assert_eq!(pick("Мы жили у моря.", "моря", &["м+оря", "мор+я"], neut_rule), Some("м+оря".into()));
        assert_eq!(pick("Жители города и деревни", "города", &["город+а", "г+орода"], neut_rule), None);
        let t = ["уч+ителя", "учител+я"];
        assert_eq!(pick("Дети любили своего учителя.", "учителя", &t, neut_rule), None);
        assert_eq!(pick("Вместо учителя пришёл директор.", "учителя", &t, neut_rule), Some("уч+ителя".into()));
        assert_eq!(pick("Старые учителя помнили его.", "учителя", &t, neut_rule), Some("учител+я".into()));
        assert_eq!(pick("Он был дома.", "дома", &["дом+а", "д+ома"], neut_rule), None);
    }

    #[test]
    fn neuter_heads_and_plural_modifiers() {
        let country = ["стр+аны", "стран+ы"];
        for text in ["оружие страны", "ор+ужие страны", "величие страны", "благополучие страны"] {
            assert_eq!(pick(text, "страны", &country, case_rule).as_deref(), Some("стран+ы"));
        }
        let land = ["з+емли", "земл+и"];
        for text in ["наличие земли", "отличие Земли"] {
            assert_eq!(pick(text, text.split_whitespace().last().unwrap(), &land, case_rule).as_deref(), Some("земл+и"));
        }
        for text in ["чужие земли", "другие земли", "ближайшие земли"] {
            assert_eq!(pick(text, "земли", &land, case_rule).as_deref(), Some("з+емли"));
        }
        let city = ["г+орода", "город+а"];
        assert_eq!(pick("величие города", "города", &city, neut_rule).as_deref(), Some("г+орода"));
        assert_eq!(pick("большие города", "города", &city, neut_rule).as_deref(), Some("город+а"));
    }

    #[test]
    fn reflexive_participle_before_grass_is_one() {
        let v = ["тр+авы", "трав+ы"];
        assert_eq!(pick("круг выжженной, ещё дымящейся травы.", "травы", &v, case_rule), Some("трав+ы".into()));
        assert_eq!(pick("запах начавшейся грозы", "грозы", &["гр+озы", "гроз+ы"], case_rule), Some("гроз+ы".into()));
        // 2.00: a verb before the word is not a noun of the one sister — the network decides
        let r = ["р+уки", "рук+и"];
        assert_eq!(pick("держи руки вот так", "руки", &r, case_rule), None);
        assert_eq!(pick("задуй свечи и загадай желание", "свечи", &["св+ечи", "свеч+и"], case_rule), None);
        assert_eq!(pick("люблю горы", "горы", &["г+оры", "гор+ы"], case_rule), None);
        assert_eq!(pick("Красота сестры поражала", "сестры", &["сестр+ы", "с+ёстры"], case_rule), Some("сестр+ы".into()));
        assert_eq!(pick("руки сестры дрожали", "сестры", &["сестр+ы", "с+ёстры"], case_rule), Some("сестр+ы".into()));
    }
}

#[cfg(test)]
mod ask_as_tests {
    use super::*;

    #[test]
    fn asked_about_a_word_the_networks_know() {
        let data = HomoData::load(Path::new(concat!(env!("CARGO_MANIFEST_DIR"), "/../app/src/main/assets/homosolver"))).unwrap();
        for a in ASK_AS {
            // the head's answer is a number in the sorted variants: both pairs in the same order
            assert_eq!(data.variants(a.word).unwrap(), &a.own_vec());
            assert_eq!(data.variants(a.like).unwrap(), &a.theirs_vec());
        }
        let c = data.find("Он послушал «Учителя».").pop().unwrap();
        assert_eq!((c.word.as_str(), c.word_lower.as_str()), ("Учителя", "учителя"));
        assert!(c.raw_mark.contains("[HOMO] директора [/HOMO]"));
        assert_eq!(HomoData::render(&c.word, "уч+ителя"), "Уч+ителя");
    }

    /// The real networks: HOMO_DIR=… RUA_DIR=… ORT_DYLIB_PATH=… cargo test --lib teachers -- --ignored --nocapture
    #[test]
    #[ignore]
    fn teachers() {
        let dir = |k: &str| std::path::PathBuf::from(std::env::var(k).unwrap());
        let mut homo = crate::helper::HomoRuntime::load(&dir("HOMO_DIR"), 2).unwrap();
        let mut rua = crate::ruaccent::RuaRuntime::load(&dir("RUA_DIR"), 2).unwrap();
        let one = ["Он сегодня впервые послушал «учителя».", "Мальчик боялся учителя.", "Дом учителя стоял на краю деревни.",
            "Мы встретили старого учителя у школы.", "Голос учителя звучал тихо.", "Он ударил учителя и убежал.",
            "Ученики любили своего учителя.", "Из учителя получился хороший писатель.", "Позовите учителя!"];
        let many = ["Учителя собрались в зале.", "Пришли учителя из соседней школы.", "Мои родители – учителя.",
            "Нужны учителя, а не чиновники.", "Туда поехали врачи и учителя.", "Почему учителя молчат?",
            "Учителя в этой школе хорошие.", "К вечеру учителя разошлись."];
        let mut bad = 0;
        for (texts, want) in [(&one[..], "ч+ителя"), (&many[..], "чител+я")] {
            for t in texts {
                let by_rules = homo.resolve_rules(t).unwrap();
                let a = homo.resolve(t).unwrap();
                let b = rua.resolve(&by_rules, |_| false).unwrap();
                if !a.contains(want) || !b.contains(want) { bad += 1; println!("❌ {a} | {b}"); }
            }
        }
        assert_eq!(bad, 0);
    }
}

// ---- «Здорово!» — great, or hello? ----
//
// 3.32: RUAccent takes a line that begins with «Здорово» for a greeting whatever follows, and is sure of it
// («— Здорово! — засмеялся он» was read «здоро́во»). A greeting has somebody greeted after a comma, or is said to be
// one by the author's words; the rest is «зд+орово». Inside a sentence («это здорово») the network is right.

const HAILED: &[&str] = &[
    "братцы", "братва", "братишка", "братан", "брат", "братья", "братец", "ребята", "ребятки", "ребятушки", "мужики", "мужик", "мужички", "отец", "батя",
    "старик", "старина", "старче", "дед", "дедушка", "дедуля", "бабка", "бабуля", "бабы", "девки", "девчата", "девчонки", "девушки", "хлопцы", "хлопец", "орлы", "парни", "парень",
    "друг", "дружище", "друзья", "дружок", "приятель", "сосед", "соседка", "соседи", "дядя", "дядька", "дядь", "тетя", "тетка", "кум", "кума", "сват", "командир",
    "начальник", "хозяин", "хозяйка", "хозяева", "бойцы", "боец", "молодцы", "землячок", "земляк", "земляки", "служивый", "служивые", "пацаны", "пацан", "сынок", "сын",
    "мать", "мамаша", "папаша", "товарищ", "товарищи", "казаки", "коли",
];
const HAILING: &[&str] = &["поздоров", "приветств", "поприветств", "здоровал", "протянул руку", "протянула руку", "протягивая руку", "подал руку", "пожал руку", "пожимая руку", "обменялись рукопожат"];
const NOT_HAILED: &[&str] = &["что", "когда", "если", "как", "правда", "но", "а", "и", "да", "нет", "не", "хоть", "только", "ничего", "я", "мы", "ты", "он", "она", "они", "это", "все", "спасибо", "ведь", "значит", "конечно"];

/// The stress written into every «здорово» that stands at the beginning of what is said.
pub fn hail(text: &str) -> String {
    let low = lower(text);
    if !low.contains("здорово") || !text.char_indices().map(|c| c.0).eq(low.char_indices().map(|c| c.0)) { return text.to_string() }
    let mut out = String::with_capacity(text.len() + 4);
    let mut done = 0;
    for (at, w) in low.match_indices("здорово") {
        let end = at + w.len();
        if low[..at].chars().last().is_some_and(|c| is_word_char(c) || c == '+') || low[end..].chars().next().is_some_and(|c| is_word_char(c) || c == '+' || c == '\u{301}') { continue }
        // only what begins the line, the sentence or the speech
        let before = low[..at].trim_end_matches(|c: char| c.is_whitespace() || "«\"“„—–-(".contains(c));
        let begins = before.is_empty() || before.ends_with(['.', '!', '?', '…', ':', '\n']) || (before.len() < at && low[before.len()..at].contains(['«', '“', '„', '—', '–']));
        if !begins { continue }
        let rest = low[end..].trim_start();
        let (after, _) = words_after(&low, end);
        let first = after.first().map(String::as_str).unwrap_or("");
        let hello = if let Some(r) = rest.strip_prefix(',') {
            // who is greeted: «Здорово, Петя!», «Здорово, мужики», but not «Здорово, что ты приехал»
            let from = text.len() - r.len();
            let (who, _) = words_after(&low, from);
            let w0 = who.first().map(String::as_str).unwrap_or("");
            let name = text[from..].trim_start().chars().next().is_some_and(|c| c.is_uppercase());
            !NOT_HAILED.contains(&w0) && (HAILED.contains(&w0) || (name && who.len() <= 3))
        } else if !first.is_empty() && rest.starts_with(is_cyr_letter) {
            ["живешь", "живете", "ночевали", "дневали", "коли"].contains(&first) || (HAILED.contains(&first) && after.len() == 1)
        } else {
            // the author's words, up to the end of the paragraph
            let line = &low[end..]; let line = &line[..line.find('\n').unwrap_or(line.len())];
            HAILING.iter().any(|h| line.contains(h))
        };
        let v = if hello { "здор+ово" } else { "зд+орово" };
        out.push_str(&text[done..at]);
        out.push_str(&HomoData::render(&text[at..end], v));
        done = end;
    }
    out.push_str(&text[done..]);
    out
}

#[cfg(test)]
mod hail_tests {
    use super::*;

    #[test]
    fn great_or_hello() {
        for t in ["Здорово! — громко засмеялся он.", "— Здорово! — воскликнула Марина.", "Здорово!", "— Здорово, — сказала она. — Мне нравится.",
            "— Здорово, правда?", "— Здорово, что ты приехал!", "— Здорово придумано, — кивнул старик.", "«Здорово!» — подумал он.",
            "Он оглянулся. Здорово, ничего не скажешь.", "— Здорово получилось!"] {
            assert!(lower(&hail(t)).contains("зд+орово"), "{}", hail(t));
        }
        for t in ["— Здорово, братцы!", "— Здорово, Петя! — сказал он.", "— Здорово, мужики, — буркнул вошедший.", "— Здорово! — сказал он и протянул руку.",
            "— Здорово! — поздоровался сосед.", "— Здорово, отец. Как живёшь?", "Здорово живёшь, хозяйка!", "— Здорово, Иван Петрович!", "ЗДОРОВО, ОРЛЫ!"] {
            assert!(lower(&hail(t)).contains("здор+ово"), "{}", hail(t));
        }
        // left to the network, or already marked
        for t in ["Это здорово!", "— Ну, здорово, коли не шутишь.", "Мы здорово устали.", "— Здор+ово!", "Он поздоровался.", "Нездорово это."] { assert_eq!(hail(t), t); }
        assert_eq!(hail("— Здорово! Это здорово."), "— Зд+орово! Это здорово.");
    }
}

// ---- 3.33: the homographs RUAccent 2.0 does not know ----
//
// Sixteen words of the built-in list are missing from RUAccent 2.0; they came to the built-in network, which
// has hardly an example of them («повода для слухов не давал» was read «повода́», the reins). Their rare
// reading needs a clear sign beside it, otherwise it is the common one.

const REIN_VERBS: &[&str] = &["натян", "натяг", "отпуст", "брос", "подобра", "подбира", "перехват", "выпуст", "выпуск", "ослаб", "дерн", "дерг",
    "схват", "намот", "держ", "потян", "привяз", "отвяз", "перекин", "накин", "сжима", "сжал", "перебир", "разобра", "тряхн", "мотал", "рвал", "взял", "взяв", "взять"];
const HORSE: &[&str] = &["лошад", "кобыл", "жеребц", "жеребец", "жеребен", "жеребя", "всадни", "наездни", "узд", "седл", "седел",
    "стремен", "стремя", "возниц", "верхом", "копыт", "скакун", "мерин", "ямщик", "коновяз", "шпоры", "шпорам", "конюх"];
const HORSE_WORDS: &[&str] = &["конь", "коня", "коню", "конем", "кони", "коней", "коням", "конями", "кучер", "кучера", "кучеру", "грива", "гривы", "гриву", "гриве"];
const BOOKS: &[&str] = &["бухгалт", "банковск", "денеж", "финанс", "дебет", "кредит", "фиктивн", "сумм", "платеж"];
const WIRES: &[&str] = &["торча", "тянул", "оборва", "перерез", "перекус", "соедин", "скрут", "скруч", "зачист", "клемм", "детонат", "припая", "лампочк", "висе", "болта", "кача"];
const MANY: &[&str] = &["пять", "шесть", "семь", "восемь", "девять", "десять", "двадцать", "тридцать", "сорок", "сто", "много", "немного", "несколько", "сколько", "столько", "мало", "немало", "десяток", "десятки", "пару", "пара", "без"];

pub fn rare_rule(text: &str, c: &Candidate, vars: &[String]) -> Option<String> {
    let w = c.word_lower.as_str();
    if !["повода", "поводами", "поводах", "проводка", "проводке", "проводки", "проводками", "проводок", "равно", "газам", "терему", "власа",
        "градской", "дедка", "коробочек", "лихача"].contains(&w) { return None }
    let at = |stressed: &str| vars.iter().find(|v| *v == stressed).cloned();
    let ends_sentence = |ch: char| matches!(ch, '.' | '!' | '?' | '…' | '\n');
    let from = text[..c.start].rfind(ends_sentence).map_or(0, |i| i + text[i..].chars().next().map_or(1, char::len_utf8));
    let to = text[c.end..].find(ends_sentence).map_or(text.len(), |i| c.end + i);
    let list = |t: &str| -> Vec<String> { t.split(|ch: char| !is_word_char(ch) && ch != '+' && ch != '\u{301}').filter(|x| !x.is_empty()).map(bare_word).collect() };
    let (left, right) = (list(&text[from..c.start]), list(&text[c.end..to]));
    let back = |n: usize| left.iter().rev().nth(n).map(String::as_str).unwrap_or("");
    let (p, pp, a, aa) = (back(0), back(1), right.first().map(String::as_str).unwrap_or(""), right.get(1).map(String::as_str).unwrap_or(""));
    let starts = |x: &str, l: &[&str]| l.iter().any(|s| x.starts_with(s));
    let any = |l: &[&str]| left.iter().chain(&right).any(|x| starts(x, l));
    let horse = any(HORSE) || left.iter().chain(&right).any(|x| HORSE_WORDS.contains(&x.as_str()));
    let (to_do, wire) = (ends_any(a, &["ть", "ться", "ти", "тись"]), starts(p, WIRES) || (starts(a, WIRES) && !a.starts_with("тян")));
    let many = MANY.contains(&p) || (p.chars().count() >= 4 && ends_any(p, &["ых", "их"]));
    let plural = p.chars().count() >= 4 && ends_any(p, &["ые", "ие"]);
    let two = ["два", "три", "четыре", "оба", "полтора"].contains(if many { &pp } else { &p });
    match w {
        "равно" => at("равн+о"),
        "лихача" => at("лихач+а"),
        "градской" => at("градск+ой"),
        "власа" => at(if c.word.chars().next().is_some_and(char::is_uppercase) { "вл+аса" } else { "влас+а" }),
        "повода" => {
            // the reins are only «many»: nobody lacks them, gives them or looks for them
            let verb = starts(p, REIN_VERBS) || ["руки", "руку", "руках", "руке"].contains(&p) || (starts(a, REIN_VERBS) && !to_do) || (a == "не" && starts(aa, REIN_VERBS)) || (ends_any(p, &["ые", "ие"]) && starts(pp, REIN_VERBS));
            let genitive = GEN_PREPS.contains(&p) || of_one(p) || two || many || to_do || ["нет", "ни", "не", "было", "будет"].contains(&p)
                || starts(p, &["иска", "ищ", "дал", "дава", "дает", "дать", "жда", "ждет", "наш", "наход", "име", "подал", "подава", "лиш", "хват", "хоте"])
                || a == "для" || (!verb && right.iter().any(|x| ["нет", "не", "нету"].contains(&x.as_str())));
            at(if !genitive && (verb || horse) { "повод+а" } else { "п+овода" })
        }
        "поводами" | "поводах" => {
            let reins = (starts(p, REIN_VERBS) || horse) && a != "для";
            at(match (w, reins) { ("поводами", true) => "повод+ами", ("поводами", _) => "п+оводами", (_, true) => "повод+ах", _ => "п+оводах" })
        }
        "проводка" => at(if two || (of_one(p) && p != "самого") { "проводк+а" } else { "пров+одка" }),
        "проводке" => at(if ends_any(p, &["ом", "ем"]) && p.chars().count() >= 4 || (p == "на" && any(WIRES)) { "проводк+е" } else { "пров+одке" }),
        "проводки" => {
            if any(BOOKS) || starts(p, &["электрич"]) || (p.chars().count() >= 4 && ends_any(p, &["ой", "ей"])) { at("пров+одки") }
            else if plural || wire { at("проводк+и") } else { None }
        }
        "проводками" => if any(BOOKS) { at("пров+одками") } else if wire || (p.chars().count() >= 4 && ends_any(p, &["ыми", "ими"])) { at("проводк+ами") } else { None },
        "проводок" => at(if many || (any(BOOKS) && !ends_any(p, &["ый", "ий", "ой"])) { "пров+одок" } else { "провод+ок" }),
        // «дал по газа́м» — of the car's pedal
        "газам" => at(if p == "по" { "газ+ам" } else { "г+азам" }),
        "терему" => at(if ["в", "во", "на"].contains(&p) || (ends_any(p, &["ом", "ем"]) && ["в", "во", "на"].contains(&pp)) { "терем+у" } else { "т+ерему" }),
        "дедка" => at(if left.is_empty() || any(&["репк", "бабка", "внучка"]) { "д+едка" } else { "дедк+а" }),
        "коробочек" => if many { at("кор+обочек") } else if ends_any(p, &["ый", "ий", "ой"]) || ["один", "этот", "тот", "мой", "свой"].contains(&p) { at("короб+очек") } else { None },
        _ => None,
    }
}

#[cfg(test)]
mod rare_tests {
    use super::*;

    /// «*» stands before the word; the wanted stress is written with «+».
    #[test]
    fn the_common_reading_unless_a_sign() {
        let d: std::collections::HashMap<String, Vec<String>> =
            serde_json::from_str(&std::fs::read_to_string(concat!(env!("CARGO_MANIFEST_DIR"), "/../app/src/main/assets/homosolver/homodict.json")).unwrap()).unwrap();
        for t in ["Он всё это понимал и *п+овода для подобных слухов не давал.", "Для тревоги не было никакого *п+овода.", "Без *п+овода он не звонил.",
            "Он искал *п+овода уйти.", "*П+овода не было.", "Конь стоял смирно, и *п+овода для тревоги не было.", "Ни одного *п+овода!", "Всадник не дал *п+овода к ссоре.",
            "Два *п+овода для радости.", "*П+овода придраться он не нашёл.",
            "Конечно, *п+овода волноваться у него не было.", "Она не видела *п+овода бросать работу.", "*П+овода у всадника не было.", "Он взял в руки *повод+а и тронулся с места.",
            "У него *пров+одка сгорела.", "Из стены торчали два тонких *проводк+а.", "Из консервной банки торчали тонкие *проводк+и.", "Я решил дать по *газ+ам.",
            "Всадник натянул *повод+а, и конь встал.", "Он бросил *повод+а конюху.", "Кучер подобрал *повод+а и свистнул.", "Он выпустил длинные *повод+а.", "Кони рвали *повод+а.",
            "*П+оводами для ссор были пустяки.", "Лошадь мотала *повод+ами.", "В этих *п+оводах для ссоры не было смысла.",
            "Ему было всё *равн+о.", "Дважды два *равн+о четыре.", "В доме сгорела *пров+одка.", "Два *проводк+а никак не сходились.", "Конец тонкого *проводк+а.",
            "Из стены торчали тонкие *проводк+и.", "Запах горелой *пров+одки.", "Бухгалтер проверил все *пров+одки.", "Бухгалтерские *пров+одки.",
            "Тонкий *провод+ок тянулся к двери.", "Он взял *провод+ок.", "Бухгалтер сделал десять *пров+одок.", "В *пров+одке случилось замыкание.", "Лампочка висела на *проводк+е.", "Из стены тянулись *проводк+и.",
            "По редким *г+азам судили о смеси.", "Водитель дал по *газ+ам.", "По *газ+ам!", "К высокому *т+ерему вела дорога.", "Девица сидела в *терем+у.", "В высоком *терем+у было тихо.",
            "Письмо от *Вл+аса.", "*Градск+ой голова вышел.", "*Д+едка вытащил репку.", "У старого *дедк+а.", "Встретили *дедк+а.", "Десять *кор+обочек.", "Спичечный *короб+очек.", "Остановил *лихач+а."] {
            let plain = t.replace(['*', '+'], "");
            let start = t.find('*').unwrap();
            let word: String = t[start + 1..].chars().take_while(|&ch| is_word_char(ch) || ch == '+').collect();
            let bare = word.replace('+', "");
            let c = Candidate { start, end: start + bare.len(), word_lower: lower(&bare), word: bare, raw_mark: String::new(), phrase_choice: None };
            assert_eq!(rare_rule(&plain, &c, &d[&c.word_lower]), Some(lower(&word)), "{t}");
        }
    }
}
