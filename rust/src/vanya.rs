//! «Малёк Ванёк» (Tiny Vanya, region23/tiny-vanya v0.4.12, code Apache-2.0, weights Dialogs OpenRAIL):
//! a small Russian voice — a transformer draws the spectrogram, a vocoder makes the sound — in one ONNX graph
//! per voice (m1.onnx, f1.onnx). Its front end is eSpeak NG 1.52 (ru) plus the model's own pronunciation table;
//! this file is the Python front end (tiny_vanya/text.py, `_phonemize_v2`; segments.py; intonation.py) in Rust,
//! for Russian text. TeraTTS's own text preparation comes first (numbers in words, ё, English words in Russian
//! letters, stress as U+0301 from its dictionary and homograph resolver), so the model's own stress guessing
//! for unmarked text (`_v2_inference_hints`, numbers, currency) is not ported: a word TeraTTS marks gets the
//! mark, a word it leaves bare is read by the table and eSpeak, as in the original.
//!
//! The voice folder holds the graphs, vanya.json (the table, symbols and rules, exported from the wheel by
//! tools/vanya/export.py) and espeak-ng-data/ (ru only). libespeak-ng.so is loaded at run time.

use anyhow::{bail, Context, Result};
use ndarray::Array;
use once_cell::sync::Lazy;
use ort::session::Session;
use ort::value::Tensor;
use regex::Regex;
use serde::Deserialize;
use std::collections::{BTreeSet, HashMap, HashSet};
use std::ffi::{c_char, c_int, c_void, CStr, CString};
use std::path::Path;
use std::sync::Mutex;
use unicode_normalization::UnicodeNormalization;

pub const RATE: u32 = 24000;
/// As the original reads by default: a little faster than trained, three semitones down.
pub const DEFAULT_SPEED: f32 = 1.2;
pub const DEFAULT_PITCH_SHIFT: f32 = -3.0 * 0.05776;
const RU_VOWELS: &str = "аеёиоуыэюя";
const SEP: &str = "_";

/// libespeak-ng.so in the app's native libraries (built from eSpeak NG 1.52.0 by the release workflow).
pub const ESPEAK_LIB: &str = "libespeak-ng.so";

/// Expressiveness (settings slider): how far the pitch moves around the phrase's mean — the graph's
/// `pitch_range`, 1 as the model predicts, 0 flat, up to 3. The owner (06.12): at 1 it reads almost flat.
static PITCH_RANGE: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0x4000_0000); // 2.0

pub fn set_pitch_range(v: f32) {
    let v = if v.is_finite() { v.clamp(0.0, 3.0) } else { 2.0 };
    PITCH_RANGE.store(v.to_bits(), std::sync::atomic::Ordering::Relaxed);
}

pub fn pitch_range() -> f32 {
    f32::from_bits(PITCH_RANGE.load(std::sync::atomic::Ordering::Relaxed))
}

pub fn is_vanya_dir(dir: &str) -> bool {
    Path::new(dir).join("vanya.json").exists()
}

fn is_ru_vowel(c: char) -> bool {
    RU_VOWELS.contains(c)
}

fn ru_vowel_count(s: &str) -> usize {
    s.chars().filter(|&c| is_ru_vowel(c)).count()
}

fn unstressed(s: &str) -> &str {
    s.trim_start_matches(['ˈ', 'ˌ'])
}

/// Python's unicodedata category "Cf" for the characters eSpeak may leave in its output.
fn is_format(c: char) -> bool {
    matches!(c, '\u{AD}' | '\u{600}'..='\u{605}' | '\u{61C}' | '\u{6DD}' | '\u{70F}' | '\u{180E}' | '\u{200B}'..='\u{200F}'
        | '\u{202A}'..='\u{202E}' | '\u{2060}'..='\u{2064}' | '\u{2066}'..='\u{206F}' | '\u{FEFF}' | '\u{FFF9}'..='\u{FFFB}')
}

// ------------------------------------------------------------------------------------------------ eSpeak NG

type InitFn = unsafe extern "C" fn(c_int, c_int, *const c_char, c_int) -> c_int;
type VoiceFn = unsafe extern "C" fn(*const c_char) -> c_int;
type PhonemesFn = unsafe extern "C" fn(*mut *const c_void, c_int, c_int) -> *const c_char;

struct Espeak {
    _lib: libloading::Library,
    phonemes: PhonemesFn,
}

// eSpeak keeps global state: one caller at a time, behind the mutex.
unsafe impl Send for Espeak {}

static ESPEAK: Mutex<Option<Espeak>> = Mutex::new(None);

/// Load libespeak-ng (`lib`: a path or a library name) with its data folder and the Russian voice.
pub fn espeak_init(lib: &str, data: &str) -> Result<()> {
    let mut slot = ESPEAK.lock().unwrap();
    if slot.is_some() {
        return Ok(());
    }
    unsafe {
        let l = libloading::Library::new(lib).with_context(|| format!("load {lib}"))?;
        let init: InitFn = *l.get(b"espeak_Initialize\0")?;
        let voice: VoiceFn = *l.get(b"espeak_SetVoiceByName\0")?;
        let phonemes: PhonemesFn = *l.get(b"espeak_TextToPhonemes\0")?;
        let path = CString::new(data)?;
        // AUDIO_OUTPUT_SYNCHRONOUS, as phonemizer does
        anyhow::ensure!(init(0x02, 0, path.as_ptr(), 0) > 0, "espeak_Initialize failed ({data})");
        let ru = CString::new("ru")?;
        anyhow::ensure!(voice(ru.as_ptr()) == 0, "eSpeak: no Russian voice in {data}");
        *slot = Some(Espeak { _lib: l, phonemes });
    }
    Ok(())
}

// phonemizer's default punctuation, removed before eSpeak sees the text (Punctuation.remove)
static MARKS: Lazy<Regex> = Lazy::new(|| Regex::new(r#"(?:\s*[;:,.!?¡¿—…"«»“”(){}\[\]]+\s*)+"#).unwrap());
static FLAGS: Lazy<Regex> = Lazy::new(|| Regex::new(r"\(.+?\)").unwrap());
static UNDERSCORES: Lazy<Regex> = Lazy::new(|| Regex::new(r"_+").unwrap());

/// phonemizer's EspeakBackend("ru", with_stress=True, language_switch="remove-flags") with
/// Separator(phone="_", word=" ") and strip=True: one line of phonemes per line of text.
fn espeak_lines(lines: &[String]) -> Result<Vec<String>> {
    let guard = ESPEAK.lock().unwrap();
    let e = guard.as_ref().context("eSpeak is not loaded")?;
    let mode = (('_' as c_int) << 8) | 0x02;
    let mut out = Vec::with_capacity(lines.len());
    for line in lines {
        let text = MARKS.replace_all(line, " ").trim().to_string();
        let c = CString::new(text.replace('\0', " "))?;
        let mut ptr = c.as_ptr() as *const c_void;
        let mut parts: Vec<String> = Vec::new();
        while !ptr.is_null() {
            let r = unsafe { (e.phonemes)(&mut ptr, 1, mode) };
            if !r.is_null() {
                let s = unsafe { CStr::from_ptr(r) }.to_string_lossy().into_owned();
                if !s.is_empty() {
                    parts.push(s);
                }
            }
        }
        let joined = parts.join(" ");
        // _postprocess_line
        let l = joined.trim().replace('\n', " ").replace("  ", " ");
        let l = UNDERSCORES.replace_all(&l, "_").replace("_ ", " ");
        let l = FLAGS.replace_all(&l, "").into_owned();
        if l.is_empty() {
            out.push(String::new());
            continue;
        }
        let words: Vec<&str> = l.split(' ').map(|w| w.trim()).collect();
        out.push(words.join(" "));
    }
    Ok(out)
}

// ------------------------------------------------------------------------------------------------ the table

#[derive(Deserialize)]
struct LexFile {
    sample_rate: u32,
    hop: usize,
    max_tokens: usize,
    max_frames: usize,
    symbols: Vec<String>,
    phones: Vec<String>,
    vowels: Vec<String>,
    punctuation: Vec<String>,
    fallback: HashMap<String, Vec<String>>,
    speakable: HashMap<String, Vec<String>>,
    restress: HashMap<String, String>,
    quotes: HashMap<String, String>,
    compound_prefixes: Vec<String>,
    defaults: HashMap<String, String>,
    variants: HashMap<String, HashMap<String, String>>,
    forms: HashMap<String, String>,
    stress_variants: HashMap<String, HashMap<String, String>>,
}

pub struct Lexicon {
    f: LexFile,
    ids: HashMap<String, i64>,
    phones: HashSet<String>,
    vowels: HashSet<String>,
    punct: HashSet<char>,
    quotes: HashMap<char, String>,
}

/// One unit of eSpeak's output: the phone, the model's phones for it (None: unknown), the one that carries
/// the stress, the stress level (1 primary, 2 secondary).
struct Unit {
    phone: String,
    mapped: Option<Vec<String>>,
    carrier: usize,
    level: i64,
}

/// One word's stress, for checking (test stand `vanya-stress`): what TeraTTS asked for, what the phones carry.
pub struct WordStress {
    pub word: String,
    /// stressed vowel asked for (1-based): TeraTTS's mark, else the model's table
    pub wanted: Option<usize>,
    /// stressed vowel in the phones that go to the model
    pub got: Option<usize>,
    /// where `wanted` comes from: mark, table, form, one (one vowel), espeak (nobody — eSpeak guesses)
    pub how: &'static str,
}

/// The model's input for one utterance; `words`: token spans of the words (for the question rise).
pub struct Phones {
    pub symbols: Vec<String>,
    pub ids: Vec<i64>,
    pub stress: Vec<i64>,
    pub words: Vec<(usize, usize)>,
}

const BOS: &str = "<bos>";
const EOS: &str = "<eos>";
const SP: &str = "<sp>";
const UNK: &str = "<unk>";

static V2_WORD: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"(?i)(?:\+?[а-яёa-z]\x{301}?)+(?:-(?:\+?[а-яёa-z]\x{301}?)+)*|[0-9]+").unwrap());
static DOTS: Lazy<Regex> = Lazy::new(|| Regex::new(r"\.{3,}").unwrap());
static DASH: Lazy<Regex> = Lazy::new(|| Regex::new(r"-{2,}|\s-\s").unwrap());
static SPACES: Lazy<Regex> = Lazy::new(|| Regex::new(r"\s+").unwrap());
const SUFFIXES: [&str; 3] = ["то", "нибудь", "либо"];
/// 2.02: the particle «-то» unstressed is reduced, «кто-то» [ktotə]; the original (and eSpeak) give an open
/// «а» (t_ʌ) — the author of Tiny-Vanya-GUI (TV-10) checked by ear that t_ə sounds right.
const PARTICLE_TO: &str = "t_ə";
static TWO_STRESSED: Lazy<Regex> =
    Lazy::new(|| Regex::new(r"[а-яёА-ЯЁ+\x{301}]+(?:-[а-яёА-ЯЁ+\x{301}]+)+").unwrap());

/// 2.02: a hyphenated word with a stress mark in two or more parts («све́тло-жёлтого», «ру́сско-англи́йский»)
/// is read as separate words — the model's front end takes one main stress per word and dropped both marks
/// (as Tiny-Vanya-GUI does, TV-9).
fn split_double_stress(text: &str) -> String {
    TWO_STRESSED.replace_all(text, |c: &regex::Captures| {
        let w = &c[0];
        let marked = w.split('-').filter(|p| p.contains(['+', '\u{301}'])).count();
        if marked >= 2 { w.replace('-', " ") } else { w.to_string() }
    }).into_owned()
}
const DASH_CONJUNCTIONS: [&str; 6] = ["а", "и", "но", "да", "или", "же"];

impl Lexicon {
    pub fn load(path: &Path) -> Result<Self> {
        let text = std::fs::read_to_string(path).with_context(|| format!("read {}", path.display()))?;
        let f: LexFile = serde_json::from_str(&text).context("vanya.json")?;
        anyhow::ensure!(f.symbols.get(1).map(String::as_str) == Some(BOS) && f.symbols.get(4).map(String::as_str) == Some(UNK),
            "vanya.json: unexpected symbols");
        let ids = f.symbols.iter().enumerate().map(|(i, s)| (s.clone(), i as i64)).collect();
        let phones = f.phones.iter().cloned().collect();
        let vowels = f.vowels.iter().cloned().collect();
        let punct = f.punctuation.iter().filter_map(|p| p.chars().next()).collect();
        let quotes = f.quotes.iter().filter_map(|(k, v)| Some((k.chars().next()?, v.clone()))).collect();
        Ok(Lexicon { f, ids, phones, vowels, punct, quotes })
    }

    fn known(&self, spelling: &str) -> bool {
        self.f.defaults.contains_key(spelling) || self.f.variants.contains_key(spelling)
    }

    fn normalize_text(&self, text: &str) -> String {
        let t: String = text.nfc().collect();
        let mut q = String::with_capacity(t.len());
        for c in t.chars() {
            match self.quotes.get(&c) {
                Some(r) => q.push_str(r),
                None => q.push(c),
            }
        }
        let t = DOTS.replace_all(&q, "…");
        let t = DASH.replace_all(&t, " — ");
        SPACES.replace_all(&t, " ").trim().to_string()
    }

    /// (is punctuation, text) in order; a stop or comma inside a number and an apostrophe inside a word stay.
    fn chunks(&self, text: &str) -> Vec<(bool, String)> {
        let cs: Vec<char> = text.chars().collect();
        let mut out = Vec::new();
        let mut start = 0;
        for i in 0..cs.len() {
            let c = cs[i];
            if !self.punct.contains(&c) {
                continue;
            }
            let before = if i > 0 { Some(cs[i - 1]) } else { None };
            let after = cs.get(i + 1).copied();
            if ".,:".contains(c) && before.map_or(false, |b| b.is_numeric()) && after.map_or(false, |a| a.is_numeric()) {
                continue;
            }
            if c == '\'' && before.map_or(false, |b| b.is_alphabetic()) && after.map_or(false, |a| a.is_alphabetic()) {
                continue;
            }
            let seg: String = cs[start..i].iter().collect();
            if !seg.trim().is_empty() {
                out.push((false, seg.trim().to_string()));
            }
            out.push((true, c.to_string()));
            start = i + 1;
        }
        let seg: String = cs[start..].iter().collect();
        if !seg.trim().is_empty() {
            out.push((false, seg.trim().to_string()));
        }
        out
    }

    fn word_phones(&self, raw_word: &str) -> Vec<Unit> {
        let mut out = Vec::new();
        for unit in raw_word.split(SEP) {
            let level = unit.chars().find_map(|c| match c { 'ˈ' => Some(1), 'ˌ' => Some(2), _ => None }).unwrap_or(0);
            let phone: String = unit.chars().filter(|&c| c != 'ˈ' && c != 'ˌ' && !is_format(c)).collect();
            if phone.is_empty() {
                continue;
            }
            let mapped = if self.phones.contains(&phone) { Some(vec![phone.clone()]) } else { self.f.fallback.get(&phone).cloned() };
            let carrier = mapped.as_ref().and_then(|m| m.iter().position(|p| self.vowels.contains(p))).unwrap_or(0);
            out.push(Unit { phone, mapped, carrier, level });
        }
        out
    }

    /// (vowels, 1-based primary-stressed vowel)
    fn word_stress(&self, raw_word: &str) -> (usize, Option<usize>) {
        let v: Vec<i64> = self.vowel_levels(raw_word).into_iter().map(|(_, l)| l).collect();
        (v.len(), v.iter().position(|&l| l == 1).map(|i| i + 1))
    }

    fn vowel_levels(&self, raw: &str) -> Vec<(String, i64)> {
        let mut v = Vec::new();
        for u in self.word_phones(raw) {
            if let Some(m) = &u.mapped {
                for (i, p) in m.iter().enumerate() {
                    if self.vowels.contains(p) {
                        v.push((p.clone(), if i == u.carrier { u.level } else { 0 }));
                    }
                }
            }
        }
        v
    }

    fn v2_word_stress(&self, raw: &str, expected: usize) -> (usize, Option<usize>) {
        let mut vowels = self.vowel_levels(raw);
        // eSpeak emits ɪ^ for some soft signs: no written vowel
        let without: Vec<(String, i64)> = vowels.iter().filter(|(p, _)| p != "ɪ^").cloned().collect();
        if vowels.len() != expected && without.len() == expected {
            vowels = without;
        }
        (vowels.len(), vowels.iter().position(|(_, l)| *l == 1).map(|i| i + 1))
    }

    fn restress_keys(spelling: &str, stress: usize) -> Vec<(String, String)> {
        let chars: Vec<char> = spelling.chars().collect();
        let mut keys = Vec::new();
        let mut k = 0usize;
        for (j, &ch) in chars.iter().enumerate() {
            if !is_ru_vowel(ch) {
                continue;
            }
            let place = if k == stress { "S" } else if k + 1 == stress { "P1" } else if k < stress { "P" } else { "A" };
            let place = format!("{place}{}", if j == chars.len() - 1 { "$" } else { "" });
            let kind = if j == 0 {
                "#"
            } else {
                let b = chars[j - 1];
                if is_ru_vowel(b) { "V" } else if "ьъ".contains(b) { "ь" } else if "жшц".contains(b) { "Ж" } else if "чщй".contains(b) { "Ч" } else { "C" }
            };
            keys.push((format!("{ch}|{place}|{kind}"), format!("{ch}|{place}")));
            k += 1;
        }
        keys
    }

    /// `raw` with the stress moved from vowel `current` to `desired` (1-based), vowels re-read by eSpeak's rules.
    fn restress(&self, spelling: &str, raw: &str, current: usize, desired: usize) -> Option<String> {
        let mut units: Vec<String> = raw.split(SEP).map(String::from).collect();
        let slots: Vec<usize> = units.iter().enumerate().filter(|(_, u)| self.vowels.contains(unstressed(u))).map(|(i, _)| i).collect();
        let old = Self::restress_keys(spelling, current - 1);
        let new = Self::restress_keys(spelling, desired - 1);
        if slots.len() != new.len() {
            return None;
        }
        let guess = |a: &str, b: &str| self.f.restress.get(a).or_else(|| self.f.restress.get(b)).cloned();
        for (((was, _), key), &i) in old.iter().zip(new.iter()).zip(slots.iter()) {
            let mut phone = unstressed(&units[i]).to_string();
            let secondary = units[i].starts_with('ˌ');
            let touched = was.contains("|S") || key.0.contains("|S");
            if *was != key.0 && phone != "ja" && phone != "ju" {
                let was_short = was.rsplit_once('|').map(|(a, _)| a).unwrap_or(was);
                if touched || guess(was, was_short).as_deref() == Some(phone.as_str()) {
                    if let Some(g) = guess(&key.0, &key.1) {
                        phone = g;
                    }
                }
            }
            units[i] = format!("{}{}", if key.0.contains("|S") { "ˈ" } else if secondary { "ˌ" } else { "" }, phone);
        }
        Some(units.join(SEP))
    }

    fn v2_pronunciation(&self, spelling: &str, marks: &[usize], raw: &str, require_stress: bool) -> Result<String> {
        if marks.len() > 1 {
            bail!("несколько основных ударений: {spelling}");
        }
        let mut desired: Option<usize> = marks.first().copied().or_else(|| self.f.defaults.get(spelling).and_then(|d| d.parse().ok()));
        if desired.is_none() && !require_stress {
            return Ok(raw.to_string());
        }
        let expected = ru_vowel_count(spelling);
        let (vowels, current) = self.v2_word_stress(raw, expected);
        if desired.is_none() && expected == 1 {
            desired = Some(1);
        }
        let Some(desired) = desired else {
            if current.is_some() {
                return Ok(raw.to_string());
            }
            bail!("не удалось определить ударение основы {spelling}");
        };
        if vowels == expected && current == Some(desired) {
            return Ok(raw.to_string());
        }
        let key = desired.to_string();
        let variant = self.f.variants.get(spelling).and_then(|v| v.get(&key))
            .or_else(|| self.f.stress_variants.get(spelling).and_then(|v| v.get(&key)));
        if let Some(v) = variant {
            if !v.contains(' ') && self.word_stress(v).1 == Some(desired) {
                return Ok(v.clone());
            }
        }
        if vowels == expected && expected == 1 && desired == 1 {
            let plain = raw.replace(['ˈ', 'ˌ'], "");
            let mut units: Vec<String> = plain.split(SEP).map(String::from).collect();
            for i in 0..units.len() {
                let first = self.word_phones(&units[i]).into_iter().next();
                if first.and_then(|u| u.mapped).map_or(false, |m| m.iter().any(|p| self.vowels.contains(p))) {
                    units[i] = format!("ˈ{}", units[i]);
                    return Ok(units.join(SEP));
                }
            }
        }
        if (!marks.is_empty() || require_stress) && vowels == expected {
            if let Some(cur) = current {
                if let Some(moved) = self.restress(spelling, raw, cur, desired) {
                    return Ok(moved);
                }
            }
        }
        if !marks.is_empty() {
            // as in the original: read as eSpeak does rather than stop on one word
            log::info!("vanya: stress not applied to {spelling:?} (vowel {desired})");
            return Ok(raw.to_string());
        }
        if require_stress {
            bail!("нет проверенного произношения {spelling} с ударением на гласной {desired}");
        }
        Ok(raw.to_string())
    }

    fn compound_split(&self, spelling: &str) -> Option<(String, String)> {
        if self.known(spelling) {
            return None;
        }
        for prefix in &self.f.compound_prefixes {
            if let Some(rest) = spelling.strip_prefix(prefix.as_str()) {
                if rest.chars().count() >= 3 && self.f.defaults.contains_key(rest) {
                    return Some((prefix.clone(), rest.to_string()));
                }
            }
        }
        None
    }

    fn v2_compound(&self, word: &str, raw: &str, raw_for: &dyn Fn(&str) -> Result<String>) -> Result<String> {
        let parts: Vec<&str> = word.split('-').collect();
        let parsed: Vec<(String, Vec<usize>)> = parts.iter().map(|p| v2_parse(p)).collect::<Result<_>>()?;
        let spellings: Vec<&str> = parsed.iter().map(|p| p.0.as_str()).collect();
        if spellings == ["из", "за"] {
            if parsed.iter().any(|p| !p.1.is_empty()) {
                bail!("явное ударение на предлоге 'из-за' не поддерживается");
            }
            return Ok(raw.replace(['ˈ', 'ˌ'], ""));
        }
        let last = *spellings.last().unwrap();
        let suffix = if parts.len() > 1 && SUFFIXES.contains(&last) { Some(last) } else { None };
        let prefix = parts.len() > 1 && spellings[0] == "кое";
        if suffix.is_none() && !prefix {
            let (spelling, marks) = v2_parse(word)?;
            let split = self.compound_split(&spelling);
            let head_vowels = split.as_ref().map_or(0, |s| ru_vowel_count(&s.0));
            if let Some((head, rest)) = &split {
                if marks.is_empty() || (marks.len() == 1 && marks[0] > head_vowels) {
                    let shifted: Vec<usize> = marks.iter().map(|m| m - head_vowels).collect();
                    let tail = self.v2_pronunciation(rest, &shifted, &raw_for(rest)?, false)?;
                    return Ok(format!("{}{SEP}{tail}", raw_for(head)?.replace(['ˈ', 'ˌ'], "")));
                }
            }
            if !self.known(&spelling) {
                if let Some(form) = self.f.forms.get(&spelling) {
                    if marks.is_empty() || (marks.len() == 1 && self.word_stress(form).1 == Some(marks[0])) {
                        return Ok(form.clone());
                    }
                }
            }
            return self.v2_pronunciation(&spelling, &marks, raw, false);
        }
        let start = prefix as usize;
        let end = parts.len() - suffix.is_some() as usize;
        if end - start != 1 {
            bail!("неподдерживаемое дефисное слово: {word}");
        }
        let (base, base_marks) = &parsed[start];
        if prefix && !parsed[0].1.is_empty() {
            bail!("основное ударение на приставке кое-: {word}");
        }
        if suffix.is_some() && !parsed.last().unwrap().1.is_empty() {
            bail!("ударение на частице: {word}");
        }
        let expected = ru_vowel_count(&spellings.concat());
        let mut vowels = self.vowel_levels(raw);
        if vowels.len() != expected {
            let filtered: Vec<(String, i64)> = vowels.iter().filter(|(p, _)| p != "ɪ^").cloned().collect();
            if filtered.len() == expected {
                vowels = filtered;
            }
        }
        let prefix_count = if prefix { ru_vowel_count(spellings[0]) } else { 0 };
        let base_count = ru_vowel_count(base);
        let primary: Vec<usize> = vowels.iter().enumerate().filter(|(_, (_, l))| *l == 1).map(|(i, _)| i + 1).collect();
        if vowels.len() == expected && primary.len() == 1 && prefix_count < primary[0] && primary[0] <= prefix_count + base_count {
            if base_marks.is_empty() || primary[0] - prefix_count == base_marks[0] {
                return Ok(raw.to_string());
            }
        }
        let main = self.v2_pronunciation(base, base_marks, &raw_for(base)?, true)?;
        let mut result = Vec::new();
        if prefix {
            result.push(raw_for("кое")?.replace(['ˈ', 'ˌ'], ""));
        }
        result.push(main);
        if let Some(s) = suffix {
            result.push(if s == "то" { PARTICLE_TO.to_string() } else { raw_for(s)?.replace(['ˈ', 'ˌ'], "") });
        }
        Ok(result.join(SEP))
    }

    /// eSpeak writes н and л hard before a consonant and at a word end even after ь (день → dʲen).
    fn soft_nl(spelling: &str, raw: &str) -> String {
        if !spelling.contains('ь') || raw.split_whitespace().count() != 1 {
            return raw.to_string();
        }
        let mut units: Vec<String> = raw.split(SEP).map(String::from).collect();
        let letters: Vec<char> = spelling.to_lowercase().chars().collect();
        for (letter, hard, soft) in [('н', "n", "nʲ"), ('л', "ɭ", "ɭʲ")] {
            let at: Vec<usize> = letters.iter().enumerate().filter(|(_, &c)| c == letter).map(|(i, _)| i).collect();
            let phones: Vec<usize> = units.iter().enumerate()
                .filter(|(_, u)| { let p = unstressed(u); p == hard || p == soft }).map(|(k, _)| k).collect();
            if at.len() != phones.len() {
                continue;
            }
            for (&i, &k) in at.iter().zip(phones.iter()) {
                if letters.get(i + 1) == Some(&'ь') && unstressed(&units[k]) == hard {
                    if let Some(head) = units[k].strip_suffix(hard) {
                        units[k] = format!("{head}{soft}");
                    }
                }
            }
        }
        units.join(SEP)
    }

    fn short_before_dash(pieces: &[(bool, String)], word_lists: &[Vec<String>], n: usize) -> bool {
        if n == 0 || pieces[n - 1].0 {
            return false;
        }
        let mut words: Vec<String> = word_lists[n - 1].clone();
        let spell = |w: &str| v2_parse(w).map(|p| p.0).unwrap_or_else(|_| plain_spelling(w));
        while words.len() > 1 && DASH_CONJUNCTIONS.contains(&spell(&words[0]).as_str()) {
            words.remove(0);
        }
        words.len() == 1 && ru_vowel_count(&spell(&words[0])) <= 1
    }

    fn speakable(&self, mapped: &[String], carrier: usize) -> (Vec<String>, usize) {
        let mut out: Vec<String> = Vec::new();
        let mut at = 0;
        for (i, phone) in mapped.iter().enumerate() {
            let rep = self.f.speakable.get(phone).cloned().unwrap_or_else(|| vec![phone.clone()]);
            if i == carrier {
                at = out.len() + rep.iter().position(|p| self.vowels.contains(p)).unwrap_or(0);
            }
            out.extend(rep);
        }
        (out, at)
    }

    /// Text (Russian; stress as "+" before or U+0301 after a vowel) to the model's tokens.
    pub fn phonemize(&self, text: &str) -> Result<Option<Phones>> {
        self.phonemize_diag(text, None)
    }

    /// Every word's stress: asked for and given to the model (test stand).
    pub fn stress_report(&self, text: &str) -> Result<Vec<WordStress>> {
        let mut d = Vec::new();
        self.phonemize_diag(text, Some(&mut d))?;
        Ok(d)
    }

    fn word_diag(&self, word: &str, spelling: &str, raw: &str) -> WordStress {
        let marks = v2_parse(word).map(|p| p.1).unwrap_or_default();
        let expected = ru_vowel_count(spelling);
        let mut lv: Vec<(String, i64)> = raw.split_whitespace().flat_map(|w| self.vowel_levels(w)).collect();
        if lv.len() != expected {
            let f: Vec<(String, i64)> = lv.iter().filter(|(p, _)| p != "ɪ^").cloned().collect();
            if f.len() == expected {
                lv = f;
            }
        }
        let got = lv.iter().position(|(_, l)| *l == 1).map(|i| i + 1);
        let table = self.f.defaults.get(spelling).and_then(|d| d.parse().ok());
        let (wanted, how) = if let Some(&m) = marks.first() { (Some(m), "mark") }
            else if table.is_some() { (table, "table") }
            else if self.f.forms.contains_key(spelling) { (self.f.forms.get(spelling).and_then(|f| self.word_stress(f).1), "form") }
            else if expected <= 1 { (None, "one") }   // one vowel: stressed or a clitic, as eSpeak reads it
            else { (None, "espeak") };
        WordStress { word: word.to_string(), wanted, got, how }
    }

    fn phonemize_diag(&self, text: &str, mut diag: Option<&mut Vec<WordStress>>) -> Result<Option<Phones>> {
        static ANY: Lazy<Regex> = Lazy::new(|| Regex::new(r"[а-яА-ЯёЁa-zA-Z0-9]").unwrap());
        if !ANY.is_match(text) {
            return Ok(None);
        }
        let text = self.normalize_text(text).replace('^', "");
        let marked = split_double_stress(&clean_marks(&text));
        let pieces = self.chunks(&marked);
        let word_lists: Vec<Vec<String>> = pieces.iter()
            .map(|(punct, piece)| if *punct { vec![] } else { V2_WORD.find_iter(piece).map(|m| m.as_str().to_string()).collect() })
            .collect();
        let mut spellings: BTreeSet<String> = BTreeSet::new();
        for words in &word_lists {
            for word in words {
                let spelling = v2_parse(word).map(|p| p.0).unwrap_or_else(|_| plain_spelling(word));
                for part in spelling.split('-') {
                    spellings.insert(part.to_string());
                }
                if let Some((a, b)) = self.compound_split(&spelling) {
                    spellings.insert(a);
                    spellings.insert(b);
                }
                spellings.insert(spelling);
            }
        }
        let ordered: Vec<String> = spellings.into_iter().collect();
        let segments: Vec<String> = pieces.iter().filter(|(p, _)| !p).map(|(_, s)| strip_marks(s)).collect();
        let raw_segments = espeak_lines(&segments)?;
        let raw_words = espeak_lines(&ordered)?;
        let raw_by_word: HashMap<&str, &str> = ordered.iter().map(String::as_str).zip(raw_words.iter().map(String::as_str)).collect();
        let raw_for = |w: &str| -> Result<String> { raw_by_word.get(w).map(|s| s.to_string()).context("no phonemes for a word part") };

        let mut symbols: Vec<String> = vec![BOS.into()];
        let mut stresses: Vec<i64> = vec![0];
        let mut spans: Vec<(usize, usize)> = Vec::new();
        let mut segs = raw_segments.iter();
        let spoken = |s: &str| self.phones.contains(s) || s == UNK;
        for (n, ((punct, piece), words)) in pieces.iter().zip(word_lists.iter()).enumerate() {
            if *punct {
                let mut p = piece.as_str();
                // a dash read as a semicolon: the clause pause the model makes reliably
                if p == "—" && !Self::short_before_dash(&pieces, &word_lists, n) {
                    p = ";";
                }
                if symbols.last().map(String::as_str) != Some(p) {
                    symbols.push(p.to_string());
                    stresses.push(0);
                }
                continue;
            }
            let mut contextual: Vec<String> = segs.next().map(|s| s.split_whitespace().map(String::from).collect()).unwrap_or_default();
            if contextual.len() != words.len() {
                contextual = words.iter().map(|w| {
                    let sp = v2_parse(w).map(|p| p.0).unwrap_or_else(|_| plain_spelling(w));
                    raw_for(&sp).unwrap_or_default()
                }).collect();
            }
            for (word, raw) in words.iter().zip(contextual.iter()) {
                let spelling = v2_parse(word).map(|p| p.0).unwrap_or_else(|_| plain_spelling(word));
                let raw = match self.v2_compound(word, raw, &raw_for) {
                    Ok(r) => r,
                    Err(e) => {
                        // the original stops on such a word; a book should not: without the marks, else as eSpeak reads it
                        log::info!("vanya: {e}");
                        self.v2_compound(&strip_marks(word), raw, &raw_for).unwrap_or_else(|_| raw.clone())
                    }
                };
                let mut raw = Self::soft_nl(&spelling, &raw);
                // «кто-то», «где-то», «когда-то»: eSpeak's own reading of the whole word ends in t_ʌ too
                if spelling.ends_with("-то") && raw.ends_with("t_ʌ") {
                    raw = format!("{}{PARTICLE_TO}", &raw[..raw.len() - "t_ʌ".len()]);
                }
                if let Some(d) = diag.as_deref_mut() {
                    d.push(self.word_diag(word, &spelling, &raw));
                }
                let mut start = symbols.len();
                for raw_word in raw.split_whitespace() {
                    if symbols.last().map_or(false, |s| spoken(s)) {
                        symbols.push(SP.into());
                        stresses.push(0);
                    }
                    for u in self.word_phones(raw_word) {
                        let (mut mapped, mut carrier) = (u.mapped, u.carrier);
                        if mapped.is_none() {
                            if let Some(rep) = self.f.speakable.get(&u.phone) {
                                carrier = rep.iter().position(|p| self.vowels.contains(p)).unwrap_or(0);
                                mapped = Some(rep.clone());
                            }
                        }
                        let (m, c) = match mapped {
                            None => {
                                log::info!("vanya: unknown phone {:?}", u.phone);
                                (vec![UNK.to_string()], carrier)
                            }
                            Some(m) => self.speakable(&m, carrier),
                        };
                        for (i, p) in m.into_iter().enumerate() {
                            symbols.push(p);
                            stresses.push(if i == c { u.level } else { 0 });
                        }
                    }
                }
                if symbols.get(start).map(String::as_str) == Some(SP) {
                    start += 1;
                }
                spans.push((start, symbols.len()));
            }
        }
        if !symbols.iter().any(|s| spoken(s)) {
            return Ok(None);
        }
        symbols.push(EOS.into());
        stresses.push(0);
        let ids = symbols.iter().map(|s| self.ids.get(s).copied().context(format!("no id for {s:?}"))).collect::<Result<Vec<_>>>()?;
        Ok(Some(Phones { symbols, ids, stress: stresses, words: spans }))
    }
}

fn plain_spelling(word: &str) -> String {
    word.to_lowercase().chars().filter(|&c| c != '+' && c != '\u{301}').collect()
}

/// `+` before a vowel and U+0301 after one removed (what eSpeak is given).
fn strip_marks(s: &str) -> String {
    let cs: Vec<char> = s.chars().collect();
    let mut out = String::with_capacity(s.len());
    for (i, &c) in cs.iter().enumerate() {
        if c == '+' && cs.get(i + 1).map_or(false, |n| is_ru_vowel(n.to_lowercase().next().unwrap_or(*n))) {
            continue;
        }
        if c == '\u{301}' && i > 0 && is_ru_vowel(cs[i - 1].to_lowercase().next().unwrap_or(cs[i - 1])) {
            continue;
        }
        out.push(c);
    }
    out
}

/// Marks the original would refuse (a "+" not before a vowel, an accent not after one, two marks on one vowel)
/// are dropped instead.
fn clean_marks(s: &str) -> String {
    let cs: Vec<char> = s.chars().collect();
    let low = |c: char| c.to_lowercase().next().unwrap_or(c);
    let mut out: Vec<char> = Vec::with_capacity(cs.len());
    for (i, &c) in cs.iter().enumerate() {
        if c == '+' && !(cs.get(i + 1).map_or(false, |&n| is_ru_vowel(low(n)))) {
            continue;
        }
        if c == '\u{301}' {
            let after_vowel = out.last().map_or(false, |&p| is_ru_vowel(low(p)));
            let marked_before = out.len() >= 2 && out[out.len() - 2] == '+';
            if !after_vowel || marked_before || out.last() == Some(&'\u{301}') {
                continue;
            }
        }
        out.push(c);
    }
    out.into_iter().collect()
}

/// (spelling in small letters without marks, 1-based vowels marked) — `_v2_parse`.
fn v2_parse(word: &str) -> Result<(String, Vec<usize>)> {
    let mut spelling = String::new();
    let mut marks = Vec::new();
    let mut vowel_index = 0usize;
    let mut before = false;
    for ch in word.to_lowercase().chars() {
        if ch == '+' {
            if before {
                bail!("повторный знак ударения: {word}");
            }
            before = true;
        } else if ch == '\u{301}' {
            if before || !spelling.chars().last().map_or(false, is_ru_vowel) {
                bail!("ударение стоит не над гласной: {word}");
            }
            marks.push(vowel_index);
        } else {
            if before && !is_ru_vowel(ch) {
                bail!("знак + стоит не перед гласной: {word}");
            }
            spelling.push(ch);
            if is_ru_vowel(ch) {
                vowel_index += 1;
                if before {
                    marks.push(vowel_index);
                }
            }
            before = false;
        }
    }
    let unique: HashSet<usize> = marks.iter().copied().collect();
    if before || unique.len() != marks.len() {
        bail!("неверная разметка ударения: {word}");
    }
    Ok((spelling, marks))
}

// ------------------------------------------------------------------------------------------------ sentences

static SENTENCE_GAP: Lazy<Regex> = Lazy::new(|| Regex::new("[\\s\u{FEFF}]+").unwrap());
static NOT_AN_END: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"(?i)(?:\b(?:mr|mrs|ms|dr|prof|sr|jr|st|vs|etc|no|inc|ltd|co|ул|им|стр|рис|e\.g|i\.e|a\.m|p\.m)|\b[A-ZА-ЯЁ])\.$").unwrap()
});
const CLOSING: &str = "\"'”’)]»";

/// segments.sentences: split after . ! ? … (and a closing quote or bracket) before a capital or a digit.
fn sentences(text: &str) -> Vec<String> {
    let t = SENTENCE_GAP.replace_all(text, " ").trim().to_string();
    let mut pieces: Vec<String> = Vec::new();
    let mut last = 0;
    for m in SENTENCE_GAP.find_iter(&t) {
        let before: Vec<char> = t[..m.start()].chars().rev().take(2).collect();
        let ends = match before.as_slice() {
            [a, ..] if ".!?…".contains(*a) => true,
            [a, b, ..] if "\"')]".contains(*a) && ".!?…".contains(*b) => true,
            _ => false,
        };
        let mut after = t[m.end()..].chars();
        let starts = match after.next() {
            Some(c) if "\"'([".contains(c) => after.next().map_or(false, is_capital_or_digit),
            Some(c) => is_capital_or_digit(c),
            None => false,
        };
        if ends && starts {
            pieces.push(t[last..m.start()].to_string());
            last = m.end();
        }
    }
    pieces.push(t[last..].to_string());
    let mut parts: Vec<String> = Vec::new();
    let mut current = String::new();
    for piece in pieces {
        current = if current.is_empty() { piece } else { format!("{current} {piece}") };
        if !NOT_AN_END.is_match(&current) {
            parts.push(std::mem::take(&mut current));
        }
    }
    if !current.is_empty() {
        parts.push(current);
    }
    parts.into_iter().filter(|p| p.chars().any(char::is_alphanumeric)).collect()
}

fn is_capital_or_digit(c: char) -> bool {
    c.is_ascii_uppercase() || c.is_ascii_digit() || ('А'..='Я').contains(&c) || c == 'Ё'
}

/// segments.finished: a full stop when the text ends without a mark.
fn finished(text: &str) -> String {
    let body = text.trim_end_matches(|c: char| c.is_whitespace() || c == '\u{FEFF}');
    if body.is_empty() {
        return text.to_string();
    }
    let last = body.split(|c: char| c.is_whitespace() || c == '\u{FEFF}').last().unwrap_or("");
    let marked = if last.chars().any(char::is_alphanumeric) {
        let core = last.trim_end_matches(|c| CLOSING.contains(c));
        core.chars().last().map_or(false, |c| ".!?…,;:".contains(c))
    } else {
        last.chars().any(|c| ".!?…".contains(c)) || [",", ";", ":"].contains(&last)
    };
    if marked { text.to_string() } else { format!("{body}.") }
}

/// segments.shorter: after commas and the like, else in two halves; empty for one word.
fn shorter(text: &str) -> Vec<String> {
    let mut pieces = Vec::new();
    let mut last = 0;
    for m in SENTENCE_GAP.find_iter(text) {
        if text[..m.start()].chars().last().map_or(false, |c| ",;:—".contains(c)) {
            pieces.push(text[last..m.start()].to_string());
            last = m.end();
        }
    }
    pieces.push(text[last..].to_string());
    if pieces.len() > 1 {
        return pieces;
    }
    let words: Vec<&str> = text.split(' ').collect();
    if words.len() < 2 {
        return vec![];
    }
    let half = (words.len() + 1) / 2;
    vec![words[..half].join(" "), words[half..].join(" ")]
}

pub fn utterances(text: &str) -> Vec<String> {
    text.split(['\r', '\n']).filter(|l| !l.trim().is_empty()).flat_map(|l| sentences(&finished(l))).collect()
}

// ------------------------------------------------------------------------------------------------ questions

const SEMITONE: f32 = std::f32::consts::LN_2 / 12.0;
const MIN_RISE: f32 = 3.0;
const TARGET_RISE: f32 = 6.0;
static WH: Lazy<Regex> = Lazy::new(|| {
    Regex::new(r"^(?:а |и |но |ну |да |так )?(?:кто|кого|кому|кем|ком|что|чего|чему|чем|где|куда|откуда|когда|почему|зачем|отчего|как|какой|какая|какое|какие|каким|какую|каких|какого|какому|сколько|чей|чья|чьё|чьи|каков|который|которая|которое|которые)\b").unwrap()
});
static LI: Lazy<Regex> = Lazy::new(|| Regex::new(r"(?:^|[^а-яё])ли(?:[^а-яё]|$)").unwrap());

/// A yes/no question (no question word, no «ли»): its focus should rise.
fn is_yes_no(text: &str) -> bool {
    let t = text.trim().to_lowercase().replace(['^', '+'], "");
    if !t.trim_end_matches(['"', '\'', '»', '”', ')']).ends_with('?') {
        return false;
    }
    !WH.is_match(&t) && !LI.is_match(&t)
}

fn focus_token(p: &Phones) -> Option<usize> {
    for &(start, end) in p.words.iter().rev() {
        if let Some(i) = (start..end).filter(|&i| p.stress[i] == 1).last() {
            return Some(i);
        }
    }
    None
}

/// intonation.correction: the pitch offset per token that makes the focus syllable rise, or None.
fn correction(p: &Phones, durations: &[i64], prosody: &[[f32; 2]]) -> Option<Vec<f32>> {
    let target = focus_token(p)?;
    let mut starts = Vec::with_capacity(durations.len());
    let mut at = 0usize;
    for &d in durations {
        starts.push(at);
        at += d.max(0) as usize;
    }
    let mut voiced: Vec<f32> = prosody.iter().filter(|f| f[1] > 0.5).map(|f| f[0]).collect();
    if voiced.len() < 5 {
        return None;
    }
    voiced.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    let median = voiced[voiced.len() / 2];
    let word_end = p.words.iter().find(|&&(s, e)| s <= target && target < e).map(|&(_, e)| e)?;
    let mut here: Vec<f32> = Vec::new();
    for i in target..word_end {
        let (s, d) = (starts[i], durations[i].max(0) as usize);
        let end = (s + d).min(prosody.len());
        here.extend(prosody[s.min(end)..end].iter().filter(|f| f[1] > 0.5).map(|f| f[0]));
    }
    let max = here.iter().cloned().fold(f32::NEG_INFINITY, f32::max);
    if here.is_empty() {
        return None;
    }
    let rise = (max - median) / SEMITONE;
    if rise >= MIN_RISE {
        return None;
    }
    let mut offset = vec![0.0f32; p.ids.len()];
    for o in offset.iter_mut().take(word_end).skip(target) {
        *o = (TARGET_RISE - rise) * SEMITONE;
    }
    Some(offset)
}

/// How much higher (semitones) the stressed vowel of a phrase's first word is made than the unstressed
/// vowels before it, when the model drew them longer (see [initial_stress]).
const INITIAL_STRESS_RISE: f32 = 6.0;

fn is_vowel(sym: &str) -> bool {
    sym.chars().next().map_or(false, |c| "aɑʌɐəɪiɨyʊuɵoɔeɛæ".contains(c))
}

/// 1.93 (4PDA, 06.12.2026): at the start of a phrase the model draws the first vowel long — «Она́»,
/// «Они́», «Окно́» sounded «О́на», «О́ни»: the unstressed «о» some 1.5–2 times longer than the stressed
/// vowel, at the same pitch. When an unstressed vowel before the stress of the first word is not shorter
/// than the stressed one, the stressed vowel (and the consonant before it) is raised to
/// [INITIAL_STRESS_RISE] semitones above it: the pitch tells the stress where the length does not.
fn initial_stress(p: &Phones, durations: &[i64], prosody: &[[f32; 2]]) -> Option<Vec<f32>> {
    let &(ws, we) = p.words.first()?;
    let s = (ws..we).find(|&i| p.stress[i] > 0 && is_vowel(&p.symbols[i]))?;
    let before: Vec<usize> = (ws..s).filter(|&i| is_vowel(&p.symbols[i])).collect();
    if before.is_empty() {
        return None;
    }
    let dur = |i: usize| durations.get(i).copied().unwrap_or(0);
    if before.iter().map(|&i| dur(i)).max()? < dur(s) {
        return None;
    }
    let mut starts = Vec::with_capacity(durations.len());
    let mut at = 0usize;
    for &d in durations {
        starts.push(at);
        at += d.max(0) as usize;
    }
    let f0 = |i: usize| -> Option<f32> {
        let a = (*starts.get(i)?).min(prosody.len());
        let b = (a + dur(i).max(0) as usize).min(prosody.len());
        let v: Vec<f32> = prosody[a..b].iter().filter(|f| f[1] > 0.5).map(|f| f[0]).collect();
        if v.is_empty() { None } else { Some(v.iter().sum::<f32>() / v.len() as f32) }
    };
    let stressed = f0(s)?;
    let unstressed = before.iter().filter_map(|&i| f0(i)).fold(f32::NEG_INFINITY, f32::max);
    if !unstressed.is_finite() {
        return None;
    }
    #[allow(unused_mut)]
    let mut rise = INITIAL_STRESS_RISE;
    #[cfg(not(target_os = "android"))]
    if let Some(r) = std::env::var("VANYA_RISE").ok().and_then(|v| v.parse().ok()) { rise = r; }
    let need = rise * SEMITONE - (stressed - unstressed);
    if need <= 0.0 {
        return None;
    }
    let mut offset = vec![0.0f32; p.ids.len()];
    offset[s] = need;
    if s > ws && !is_vowel(&p.symbols[s - 1]) {
        offset[s - 1] = need * 0.5;
    }
    Some(offset)
}

/// The unstressed vowels before the stress of the first word, drawn at least as long as the stressed one
/// (see [initial_stress]): (token, frames to keep). The male voice was still heard «О́на» with the
/// pitch raised (owner, 06.12.2026): the length is what tells the stress there, so it is cut.
fn initial_long_vowels(p: &Phones, durations: &[i64]) -> Vec<(usize, usize)> {
    let Some(&(ws, we)) = p.words.first() else { return Vec::new() };
    let Some(s) = (ws..we).find(|&i| p.stress[i] > 0 && is_vowel(&p.symbols[i])) else { return Vec::new() };
    let ds = durations.get(s).copied().unwrap_or(0).max(0) as usize;
    let keep = ((ds as f32 * INITIAL_VOWEL_SHARE).round() as usize).max(3);
    (ws..s).filter(|&i| is_vowel(&p.symbols[i]))
        .filter_map(|i| {
            let d = durations.get(i).copied().unwrap_or(0).max(0) as usize;
            (d > keep).then_some((i, keep))
        })
        .collect()
}

/// The first unstressed vowel is cut to this share of the stressed one's length.
const INITIAL_VOWEL_SHARE: f32 = 0.55;

/// `audio` with `cut` samples taken out of `a..b` (a steady vowel): the join is where the waveform
/// after the gap matches the one before it best (within a pitch period), with a short cross-fade —
/// no click, no break in the voice.
fn cut_inside(audio: &[f32], a: usize, b: usize, cut: usize) -> Vec<f32> {
    const W: usize = 240; // the cross-fade, 10 ms
    const SEARCH: usize = 240; // up to a period of 100 Hz
    let b = b.min(audio.len());
    if b <= a || cut == 0 || b - a < cut + 2 * W + SEARCH {
        return audio.to_vec();
    }
    let x = a + (b - a - cut - SEARCH) / 2; // the cross-fade starts here
    let mut best = (f32::NEG_INFINITY, cut);
    for r in cut.saturating_sub(SEARCH / 2)..=cut + SEARCH / 2 {
        if x + r + W > b {
            break;
        }
        let (mut xy, mut xx, mut yy) = (0f32, 0f32, 0f32);
        for k in 0..W {
            let (u, v) = (audio[x + k], audio[x + r + k]);
            xy += u * v; xx += u * u; yy += v * v;
        }
        let c = xy / (xx * yy).sqrt().max(1e-9);
        if c > best.0 {
            best = (c, r);
        }
    }
    let r = best.1;
    let mut out = Vec::with_capacity(audio.len() - r);
    out.extend_from_slice(&audio[..x]);
    for k in 0..W {
        let t = (k as f32 + 0.5) / W as f32;
        out.push(audio[x + k] * (1.0 - t) + audio[x + r + k] * t);
    }
    out.extend_from_slice(&audio[x + r + W..]);
    out
}

// ------------------------------------------------------------------------------------------------ the voice

pub struct Vanya {
    lex: Lexicon,
    dir: String,
    threads: usize,
    /// one graph per voice, loaded when first asked for (≈47 MB each)
    sessions: HashMap<String, Session>,
    voice: String,
}

impl Vanya {
    /// `dir`: the voice folder; `espeak_lib`: libespeak-ng (a path, or the name on Android).
    pub fn load(dir: &str, threads: usize, espeak_lib: &str) -> Result<Self> {
        let d = Path::new(dir);
        let t = std::time::Instant::now();
        espeak_init(espeak_lib, &d.join("espeak-ng-data").to_string_lossy())?;
        let lex = Lexicon::load(&d.join("vanya.json"))?;
        log::info!("vanya: front end {} ms", t.elapsed().as_millis());
        Ok(Vanya { lex, dir: dir.to_string(), threads, sessions: HashMap::new(), voice: "m1".into() })
    }

    /// The voice of a voice file path: «…vanya_f1…» is the female voice, anything else the male one.
    pub fn voice_of(path: &str) -> &'static str {
        let name = Path::new(path).file_name().map(|n| n.to_string_lossy().to_lowercase()).unwrap_or_default();
        if name.contains("f1") { "f1" } else { "m1" }
    }

    pub fn set_voice(&mut self, voice: &str) -> Result<()> {
        if !self.sessions.contains_key(voice) {
            let path = Path::new(&self.dir).join(format!("{voice}.onnx"));
            let t = std::time::Instant::now();
            let s = crate::helper::session_builder(ort::session::builder::GraphOptimizationLevel::Level3, false, self.threads, 0)?
                .commit_from_file(&path).with_context(|| format!("load {}", path.display()))?;
            log::info!("vanya: load {voice}: {} ms", t.elapsed().as_millis());
            // one voice in memory at a time: the other is loaded again when chosen
            self.sessions.clear();
            self.sessions.insert(voice.to_string(), s);
        }
        self.voice = voice.to_string();
        Ok(())
    }

    pub fn lexicon(&self) -> &Lexicon {
        &self.lex
    }

    fn run(&mut self, p: &Phones, speed: f32, pitch_shift: f32, offset: Option<&[f32]>) -> Result<(Vec<f32>, Vec<i64>, Vec<[f32; 2]>)> {
        let n = p.ids.len();
        let off: Vec<f32> = match offset {
            Some(o) => o.iter().map(|v| v + pitch_shift).collect(),
            None => vec![pitch_shift; n],
        };
        let voice_id: i64 = if self.voice == "f1" { 0 } else { 1 };   // config voices: ["F1", "M1"]
        let session = self.sessions.get_mut(&self.voice).context("vanya: voice not loaded")?;
        let out = session.run(ort::inputs! {
            "tokens" => Tensor::from_array(Array::from_shape_vec((1, n), p.ids.clone())?)?,
            "stress" => Tensor::from_array(Array::from_shape_vec((1, n), p.stress.clone())?)?,
            "voice" => Tensor::from_array(Array::from_shape_vec(1, vec![voice_id])?)?,
            "speed" => Tensor::from_array(Array::from_shape_vec(1, vec![speed])?)?,
            "pitch_shift" => Tensor::from_array(Array::from_shape_vec(1, vec![0f32])?)?,
            "pitch_range" => Tensor::from_array(Array::from_shape_vec(1, vec![pitch_range()])?)?,
            "pitch_offset" => Tensor::from_array(Array::from_shape_vec((1, n), off)?)?,
        })?;
        let audio = out["audio"].try_extract_tensor::<f32>()?.1.to_vec();
        let durations = out["durations"].try_extract_tensor::<i64>()?.1.to_vec();
        let pros = out["prosody"].try_extract_tensor::<f32>()?.1;
        let prosody = pros.chunks_exact(2).map(|c| [c[0], c[1]]).collect();
        Ok((audio, durations, prosody))
    }

    fn pronounce(&mut self, piece: &str, speed: f32, pitch_shift: f32, out: &mut Vec<f32>, depth: usize) -> Result<()> {
        let Some(p) = self.lex.phonemize(piece)? else { return Ok(()) };
        let limit = self.lex.f.max_tokens - 12;
        if p.ids.len() <= limit {
            let (mut audio, mut durations, mut prosody) = self.run(&p, speed, pitch_shift, None)?;
            // the pitch corrections: a yes/no question's rise, the stress of the first word
            let rise = if is_yes_no(piece) { correction(&p, &durations, &prosody) } else { None };
            let first = initial_stress(&p, &durations, &prosody);
            let offset = match (rise, first) {
                (None, None) => None,
                (Some(a), None) | (None, Some(a)) => Some(a),
                (Some(a), Some(b)) => Some(a.iter().zip(&b).map(|(x, y)| x + y).collect()),
            };
            if let Some(offset) = offset {
                let again = self.run(&p, speed, pitch_shift, Some(&offset))?;
                audio = again.0;
                durations = again.1;
                prosody = again.2;
            }
            #[cfg(not(target_os = "android"))]
            if std::env::var("VANYA_DEBUG").is_ok() {
                // per token: symbol, stress, frames, the model's mean prosody (log F0, energy) over them
                let mut at = 0usize;
                for (k, d) in durations.iter().enumerate() {
                    let d = *d as usize;
                    let seg = &prosody[at.min(prosody.len())..(at + d).min(prosody.len())];
                    let m = |j: usize| if seg.is_empty() { 0.0 } else { seg.iter().map(|v| v[j]).sum::<f32>() / seg.len() as f32 };
                    eprintln!("{:>6} s{} {:3} f0 {:6.3} en {:6.3}", p.symbols.get(k).map(|s| s.as_str()).unwrap_or("?"), p.stress[k], d, m(0), m(1));
                    at += d;
                }
            }
            let frames: i64 = durations.iter().sum();
            if (frames as usize) < self.lex.f.max_frames {
                anyhow::ensure!(frames >= 1 && audio.len() == frames as usize * self.lex.f.hop && audio.iter().all(|v| v.is_finite()),
                    "vanya: invalid audio");
                // the long first vowel of the phrase shortened (from the last: earlier positions stay)
                let hop = self.lex.f.hop;
                #[allow(unused_mut)]
                let mut shorten = true;
                #[cfg(not(target_os = "android"))]
                if std::env::var("VANYA_NOCUT").is_ok() { shorten = false; }
                if shorten {
                    let starts: Vec<usize> = durations.iter().scan(0usize, |at, &d| { let s = *at; *at += d.max(0) as usize; Some(s) }).collect();
                    for &(i, keep) in initial_long_vowels(&p, &durations).iter().rev() {
                        let d = durations[i].max(0) as usize;
                        audio = cut_inside(&audio, starts[i] * hop, (starts[i] + d) * hop, (d - keep) * hop);
                    }
                }
                out.extend_from_slice(&audio);
                return Ok(());
            }
        }
        let parts = shorter(piece);
        anyhow::ensure!(!parts.is_empty() && depth < 16, "vanya: a word does not fit the speech window");
        for part in parts {
            self.pronounce(&part, speed, pitch_shift, out, depth + 1)?;
        }
        Ok(())
    }

    /// Speech (24 kHz) for `text`; `speed` 1.0 as trained, `pitch_shift` in log F0 (0.058 ≈ one semitone).
    /// Every word's stress in `text` (as `say` reads it), for the test stand.
    /// Every word's phones as given to the model (the test stand: «vanya-phones»).
    pub fn phones_report(&self, text: &str) -> Result<Vec<String>> {
        let mut out = Vec::new();
        for u in utterances(text) {
            if let Some(p) = self.lex.phonemize(&u)? {
                for &(s, e) in &p.words { out.push(p.symbols[s..e].join(" ")); }
            }
        }
        Ok(out)
    }

    pub fn stress_report(&self, text: &str) -> Result<Vec<WordStress>> {
        let mut out = Vec::new();
        for u in utterances(text) {
            out.extend(self.lex.stress_report(&u)?);
        }
        Ok(out)
    }

    pub fn say(&mut self, text: &str, speed: f32, pitch_shift: f32) -> Result<Vec<f32>> {
        if !self.sessions.contains_key(&self.voice) {
            let v = self.voice.clone();
            self.set_voice(&v)?;
        }
        let speed = speed.clamp(0.25, 4.0);
        let pitch_shift = pitch_shift.clamp(-0.6, 0.6);
        let mut wave = Vec::new();
        for chunk in utterances(text) {
            self.pronounce(&chunk, speed, pitch_shift, &mut wave, 0)?;
        }
        let peak = wave.iter().fold(0f32, |m, v| m.max(v.abs()));
        if peak > 0.99 {
            let k = 0.99 / peak;
            wave.iter_mut().for_each(|v| *v *= k);
        }
        Ok(wave)
    }

    pub fn sample_rate(&self) -> u32 {
        self.lex.f.sample_rate
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_marks() {
        assert_eq!(v2_parse("з+амок").unwrap(), ("замок".to_string(), vec![1]));
        assert_eq!(v2_parse("Замо\u{301}к").unwrap(), ("замок".to_string(), vec![2]));
        assert!(v2_parse("з+мок").is_err());
        assert_eq!(clean_marks("з+мок, сто\u{301}\u{301}л"), "змок, сто\u{301}л");
        assert_eq!(strip_marks("З+амок и замо\u{301}к"), "Замок и замок");
    }

    #[test]
    fn sentences_and_ends() {
        assert_eq!(utterances("Он пришёл. Она ушла!\nЗаголовок"), vec!["Он пришёл.", "Она ушла!", "Заголовок."]);
        // no break after an initial or inside a number
        assert_eq!(sentences("Писал А. Пушкин в 1.5 раза быстрее."), vec!["Писал А. Пушкин в 1.5 раза быстрее."]);
        assert_eq!(finished("Ну да,"), "Ну да,");
        assert_eq!(shorter("Раз, два, три"), vec!["Раз,", "два,", "три"]);
        assert_eq!(shorter("один два три"), vec!["один два", "три"]);
    }

    #[test]
    fn questions() {
        assert!(is_yes_no("Ты купил хлеб?"));
        assert!(!is_yes_no("Где ты был?"));
        assert!(!is_yes_no("Пришёл ли он?"));
        assert!(!is_yes_no("Он пришёл."));
    }
}
