// ============================================================================ 
// TTS Helper Module - All utility functions and structures
// ============================================================================ 

use ndarray::{Array, Array3};
use serde::{Deserialize, Serialize};
use serde_json;
use std::fs::File;
use std::io::BufReader;
use std::path::Path;
use anyhow::{Result, Context};
use unicode_normalization::UnicodeNormalization;
use hound::{WavWriter, WavSpec, SampleFormat};
use rand_distr::{Distribution, Normal};
use regex::Regex;
use crate::tera;
use crate::homo::HomoData;

// ============================================================================ 
// Configuration Structures
// ============================================================================ 

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Config {
    pub ae: AEConfig,
    pub ttl: TTLConfig,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AEConfig {
    pub sample_rate: i32,
    pub base_chunk_size: i32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TTLConfig {
    pub chunk_compress_factor: i32,
    pub latent_dim: i32,
}

/// Load configuration from JSON file
pub fn load_cfgs<P: AsRef<Path>>(onnx_dir: P) -> Result<Config> {
    let cfg_path = onnx_dir.as_ref().join("tts.json");
    let file = File::open(cfg_path)?;
    let reader = BufReader::new(file);
    let cfgs: Config = serde_json::from_reader(reader)?;
    Ok(cfgs)
}

// ============================================================================ 
// Voice Style Data Structure
// ============================================================================ 

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VoiceStyleData {
    pub style_ttl: StyleComponent,
    pub style_dp: StyleComponent,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StyleComponent {
    /// The numbers in order: nested [1][rows][cols] (Supertonic, TeraTTS) or one flat list
    /// (TTS Runner's voices, voice cloners) — both are read.
    #[serde(deserialize_with = "flat_floats")]
    pub data: Vec<f32>,
    pub dims: Vec<usize>,
    /// "float32"; files from other tools often leave it out
    #[serde(rename = "type", default)]
    pub dtype: String,
}

fn flat_floats<'de, D: serde::Deserializer<'de>>(d: D) -> std::result::Result<Vec<f32>, D::Error> {
    fn walk(v: &serde_json::Value, out: &mut Vec<f32>) -> bool {
        match v {
            serde_json::Value::Number(n) => match n.as_f64() {
                Some(x) => { out.push(x as f32); true }
                None => false,
            },
            serde_json::Value::Array(a) => a.iter().all(|x| walk(x, out)),
            _ => false,
        }
    }
    let v = serde_json::Value::deserialize(d)?;
    let mut out = Vec::new();
    if walk(&v, &mut out) { Ok(out) } else { Err(serde::de::Error::custom("voice style: numbers expected in data")) }
}

// ============================================================================ 
// Unicode Text Processor
// ============================================================================ 

pub struct UnicodeProcessor {
    indexer: Vec<i64>,
}

impl UnicodeProcessor {
    pub fn table(&self) -> &[i64] {
        &self.indexer
    }

    pub fn new<P: AsRef<Path>>(unicode_indexer_json_path: P) -> Result<Self> {
        let file = File::open(unicode_indexer_json_path)?;
        let reader = BufReader::new(file);
        let indexer: Vec<i64> = serde_json::from_reader(reader)?;
        Ok(UnicodeProcessor { indexer })
    }

    pub fn call(&self, text_list: &[String], lang_list: &[String]) -> Result<(Vec<Vec<i64>>, Array3<f32>)> {
        let mut processed_texts: Vec<String> = Vec::new();
        for (text, lang) in text_list.iter().zip(lang_list.iter()) {
            processed_texts.push(preprocess_text(text, lang)?);
        }

        let text_ids_lengths: Vec<usize> = processed_texts
            .iter()
            .map(|t| t.chars().count())
            .collect();

        let max_len = *text_ids_lengths.iter().max().unwrap_or(&0);

        let mut text_ids = Vec::new();
        for text in &processed_texts {
            let mut row = vec![0i64; max_len];
            let unicode_vals = text_to_unicode_values(text);
            for (j, &val) in unicode_vals.iter().enumerate() {
                if val < self.indexer.len() {
                    let id = self.indexer[val];
                    row[j] = if id == -1 { 0 } else { id };
                } else {
                    row[j] = 0; // Default to space for unknown
                }
            }
            text_ids.push(row);
        }

        let text_mask = get_text_mask(&text_ids_lengths);

        Ok((text_ids, text_mask))
    }
}

pub fn preprocess_text(text: &str, lang: &str) -> Result<String> {
    // Revert to NFKD normalization as required for Korean Jamo decomposition
    let mut text: String = text.nfkd().collect();

    // ---- Safe-for-all-languages normalization ----
    // Dashes & typographic quotes confuse the multilingual model regardless of
    // language; in particular, an em-dash inside Russian or other Slavic text
    // is often pronounced as "и" because the raw U+2014 codepoint has no
    // pause semantics in unicode_indexer. Mapping it to a comma forces a
    // natural pause.
    let universal_replacements = [
        ("–", "-"),              // en dash
        ("‑", "-"),              // non-breaking hyphen
        ("—", ", "),             // em dash -> comma + space (natural pause)
        ("\u{2013}", "-"),       // explicit en dash (same as – above, kept for clarity)
        ("\u{2014}", ", "),      // explicit em dash
        ("\u{201C}", "\""),      // left double quote
        ("\u{201D}", "\""),      // right double quote
        ("\u{2018}", "'"),       // left single quote
        ("\u{2019}", "'"),       // right single quote (NB: also used as Cyrillic-Latin apostrophe)
        ("«", "\""),             // guillemet open
        ("»", "\""),             // guillemet close
    ];
    for (from, to) in &universal_replacements {
        text = text.replace(from, to);
    }

    if lang == "en" {
        // Remove emojis (wide Unicode range)
    let emoji_pattern = Regex::new(r"[\x{1F600}-\x{1F64F}\x{1F300}-\x{1F5FF}\x{1F680}-\x{1F6FF}\x{1F700}-\x{1F77F}\x{1F780}-\x{1F7FF}\x{1F800}-\x{1F8FF}\x{1F900}-\x{1F9FF}\x{1FA00}-\x{1FA6F}\x{1FA70}-\x{1FAFF}\x{2600}-\x{26FF}\x{2700}-\x{27BF}\x{1F1E6}-\x{1F1FF}]+").unwrap();
    text = emoji_pattern.replace_all(&text, "").to_string();

    // English-specific symbol replacements. Kept narrow so we don't drop
    // characters that might be meaningful in other scripts.
    let replacements = [
        ("_", " "),      // underscore
        ("´", "'"),      // acute accent (free-standing only — combining U+0301 over a vowel is left intact to convey stress)
        ("`", "'"),      // grave accent
        ("[", " "),      // left bracket
        ("]", " "),      // right bracket
        ("|", " "),      // vertical bar
        ("/", " "),      // slash
        ("#", " "),      // hash
        ("→", " "),      // right arrow
        ("←", " "),      // left arrow
    ];

    for (from, to) in &replacements {
        text = text.replace(from, to);
    }

    // Remove special symbols
    let special_symbols = ["♥", "☆", "♡", "©", "\\"];
    for symbol in &special_symbols {
        text = text.replace(symbol, "");
    }

    // Replace known expressions
    let expr_replacements = [
        ("@", " at "),
        ("e.g.,", "for example, "),
        ("i.e.,", "that is, "),
    ];

    for (from, to) in &expr_replacements {
        text = text.replace(from, to);
    }

    // Fix spacing around punctuation
    text = Regex::new(r" , ").unwrap().replace_all(&text, ",").to_string();
    text = Regex::new(r" \. ").unwrap().replace_all(&text, ".").to_string();
    text = Regex::new(r" ! ").unwrap().replace_all(&text, "!").to_string();
    text = Regex::new(r" \? ").unwrap().replace_all(&text, "?").to_string();
    text = Regex::new(r" ; ").unwrap().replace_all(&text, ";").to_string();
    text = Regex::new(r" : ").unwrap().replace_all(&text, ":").to_string();
    text = Regex::new(r" ' ").unwrap().replace_all(&text, "'").to_string();

    // Remove duplicate quotes
    while text.contains("\"\"") {
        text = text.replace("\"\"", "\"");
    }
    while text.contains("''") {
        text = text.replace("''", "'");
    }
    while text.contains("``") {
        text = text.replace("``", "`");
    }

    // Remove extra spaces
    text = Regex::new(r"\s+").unwrap().replace_all(&text, " ").to_string();
    text = text.trim().to_string();

    // If text doesn't end with punctuation, quotes, or closing brackets, add a period
    if !text.is_empty() {
        let ends_with_punct = Regex::new(r#"[.!?;:,'"\u{201C}\u{201D}\u{2018}\u{2019})\\]}…。」』】〉》›»]$"#).unwrap();
        if !ends_with_punct.is_match(&text) {
            text.push('.');
        }
    }
    } else {
        // For non-English languages: just collapse whitespace. We deliberately
        // leave the combining acute accent U+0301 alone so users can mark
        // stress (e.g. "замо́к" vs "за́мок") via the lexicon.
        text = Regex::new(r"\s+").unwrap().replace_all(&text, " ").to_string();
        text = text.trim().to_string();
    }

    // Supertonic 3 is fully multilingual: language is conveyed only via
    // <lang>...</lang> tags (no separate lang embedding in the ONNX graph),
    // so every language including English must be wrapped. Unknown codes
    // fall back to the model's <na> token.
    let tag = if SUPPORTED_LANGS.contains(&lang) { lang } else { "na" };
    text = format!("<{}>{}</{}>", tag, text, tag);

    Ok(text)
}

const SUPPORTED_LANGS: &[&str] = &[
    "en", "ko", "ja", "ar", "bg", "cs", "da", "de", "el", "es",
    "et", "fi", "fr", "hi", "hr", "hu", "id", "it", "lt", "lv",
    "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "tr", "uk",
    "vi", "na",
];

pub fn text_to_unicode_values(text: &str) -> Vec<usize> {
    text.chars().map(|c| c as usize).collect()
}

pub fn length_to_mask(lengths: &[usize], max_len: Option<usize>) -> Array3<f32> {
    let bsz = lengths.len();
    let max_len = max_len.unwrap_or_else(|| *lengths.iter().max().unwrap_or(&0));

    let mut mask = Array3::<f32>::zeros((bsz, 1, max_len));
    for (i, &len) in lengths.iter().enumerate() {
        for j in 0..len.min(max_len) {
            mask[[i, 0, j]] = 1.0;
        }
    }
    mask
}

pub fn get_text_mask(text_ids_lengths: &[usize]) -> Array3<f32> {
    let max_len = *text_ids_lengths.iter().max().unwrap_or(&0);
    length_to_mask(text_ids_lengths, Some(max_len))
}

/// Sample noisy latent from normal distribution and apply mask
pub fn sample_noisy_latent(
    duration: &[f32],
    sample_rate: i32,
    base_chunk_size: i32,
    chunk_compress: i32,
    latent_dim: i32,
) -> (Array3<f32>, Array3<f32>) {
    let bsz = duration.len();
    let max_dur = duration.iter().fold(0.0f32, |a, &b| a.max(b));

    let wav_len_max = (max_dur * sample_rate as f32) as usize;
    let wav_lengths: Vec<usize> = duration
        .iter()
        .map(|&d| (d * sample_rate as f32) as usize)
        .collect();

    let chunk_size = (base_chunk_size * chunk_compress) as usize;
    let latent_len = (wav_len_max + chunk_size - 1) / chunk_size;
    let latent_dim_val = (latent_dim * chunk_compress) as usize;

    let mut noisy_latent = Array3::<f32>::zeros((bsz, latent_dim_val, latent_len));

    // Reduced temperature (0.667) improves stability and reduces word skipping/hallucinations
    let normal = Normal::new(0.0, 0.667).unwrap();
    let mut rng = rand::thread_rng();

    for b in 0..bsz {
        for d in 0..latent_dim_val {
            for t in 0..latent_len {
                noisy_latent[[b, d, t]] = normal.sample(&mut rng);
            }
        }
    }

    let latent_lengths: Vec<usize> = wav_lengths
        .iter()
        .map(|&len| (len + chunk_size - 1) / chunk_size)
        .collect();

    let latent_mask = length_to_mask(&latent_lengths, Some(latent_len));

    // Apply mask
    for b in 0..bsz {
        for d in 0..latent_dim_val {
            for t in 0..latent_len {
                noisy_latent[[b, d, t]] *= latent_mask[[b, 0, t]];
            }
        }
    }

    (noisy_latent, latent_mask)
}

// ============================================================================
// WAV File I/O
// ============================================================================

#[allow(dead_code)]
pub fn write_wav_file<P: AsRef<Path>>(
    filename: P,
    audio_data: &[f32],
    sample_rate: i32,
) -> Result<()> {
    let spec = WavSpec {
        channels: 1,
        sample_rate: sample_rate as u32,
        bits_per_sample: 16,
        sample_format: SampleFormat::Int,
    };

    let mut writer = WavWriter::create(filename, spec)?;

    for &sample in audio_data {
        let clamped = sample.max(-1.0).min(1.0);
        let val = (clamped * 32767.0) as i16;
        writer.write_sample(val)?;
    }

    writer.finalize()?;
    Ok(())
}

// ============================================================================ 
// Text Chunking
// ============================================================================ 

const MAX_CHUNK_LENGTH: usize = 500;

const ABBREVIATIONS: &[&str] = &[
    "Dr.", "Mr.", "Mrs.", "Ms.", "Prof.", "Sr.", "Jr.",
    "St.", "Ave.", "Rd.", "Blvd.", "Dept.", "Inc.", "Ltd.",
    "Co.", "Corp.", "etc.", "vs.", "i.e.", "e.g.", "Ph.D.",
];

/// Split text into chunks of at most `max_len` CHARACTERS, keeping the original order.
///
/// Two bugs of the original are fixed here: lengths were counted in bytes (a
/// Cyrillic letter is 2 bytes, so Russian chunks were half as long as meant),
/// and an over-long comma part was pushed out before the shorter parts already
/// collected — so a sentence was spoken start → end → middle.
pub fn chunk_text(text: &str, max_len: Option<usize>) -> Vec<String> {
    let max_len = max_len.unwrap_or(MAX_CHUNK_LENGTH);
    let text = text.trim();
    if text.is_empty() {
        return vec![String::new()];
    }
    let clen = |s: &str| s.chars().count();

    let para_re = Regex::new(r"\n\s*\n").unwrap();
    let mut chunks: Vec<String> = Vec::new();

    for para in para_re.split(text) {
        let para = para.trim();
        if para.is_empty() {
            continue;
        }
        if clen(para) <= max_len {
            chunks.push(para.to_string());
            continue;
        }

        let mut current = String::new();
        // flush what has been collected, so everything leaves in reading order
        let flush = |current: &mut String, chunks: &mut Vec<String>| {
            if !current.trim().is_empty() {
                chunks.push(current.trim().to_string());
            }
            current.clear();
        };

        for sentence in split_sentences(para) {
            let sentence = sentence.trim();
            if sentence.is_empty() {
                continue;
            }
            if clen(sentence) > max_len {
                flush(&mut current, &mut chunks);
                // long sentence: comma parts, packed in order
                let parts: Vec<&str> = sentence.split(',').map(|p| p.trim()).filter(|p| !p.is_empty()).collect();
                let last_part = parts.len().saturating_sub(1);
                for (k, part) in parts.iter().enumerate() {
                    // keep the comma: it is read as a short pause
                    let piece = if k < last_part { format!("{},", part) } else { part.to_string() };
                    if clen(&piece) > max_len {
                        // the collected shorter parts go FIRST — this was the reordering bug
                        flush(&mut current, &mut chunks);
                        let mut words_chunk = String::new();
                        for word in piece.split_whitespace() {
                            if !words_chunk.is_empty() && clen(&words_chunk) + 1 + clen(word) > max_len {
                                chunks.push(words_chunk.clone());
                                words_chunk.clear();
                            }
                            if !words_chunk.is_empty() {
                                words_chunk.push(' ');
                            }
                            words_chunk.push_str(word);
                        }
                        if !words_chunk.is_empty() {
                            chunks.push(words_chunk);
                        }
                        continue;
                    }
                    if !current.is_empty() && clen(&current) + 1 + clen(&piece) > max_len {
                        flush(&mut current, &mut chunks);
                    }
                    if !current.is_empty() {
                        current.push(' ');
                    }
                    current.push_str(&piece);
                }
                flush(&mut current, &mut chunks);
                continue;
            }
            if !current.is_empty() && clen(&current) + 1 + clen(sentence) > max_len {
                flush(&mut current, &mut chunks);
            }
            if !current.is_empty() {
                current.push(' ');
            }
            current.push_str(sentence);
        }
        flush(&mut current, &mut chunks);
    }

    if chunks.is_empty() {
        vec![String::new()]
    } else {
        chunks
    }
}

fn split_sentences(text: &str) -> Vec<String> {
    // Rust's regex doesn't support lookbehind, so we use a simpler approach
    // Split on sentence boundaries (., !, ?, ;) followed by optional quote/bracket and space
    // Added support for:
    // - Semicolon (;) as splitter
    // - Optional closing quotes/brackets after punctuation
    let re = Regex::new(r"([.!?]['\u{2019}\u{201D}\u{0022}\)\}\]]?)\s+").unwrap();

    // Find all matches
    let matches: Vec<_> = re.find_iter(text).collect();
    if matches.is_empty() {
        return vec![text.to_string()];
    }
    
    let mut sentences = Vec::new();
    let mut last_end = 0;
    
    for m in matches {
        // Get the text before the punctuation
        let before_punc = &text[last_end..m.start()];
        
        // Check if this ends with an abbreviation
        let mut is_abbrev = false;
        for abbrev in ABBREVIATIONS {
            let combined = format!("{}{}", before_punc.trim(), &text[m.start()..m.start()+1]);
            if combined.ends_with(abbrev) {
                is_abbrev = true;
                break;
            }
        }
        
        if !is_abbrev {
            // This is a real sentence boundary
            sentences.push(text[last_end..m.end()].to_string());
            last_end = m.end();
        }
    }
    
    // Add the remaining text
    if last_end < text.len() {
        sentences.push(text[last_end..].to_string());
    }
    
    if sentences.is_empty() {
        vec![text.to_string()]
    } else {
        sentences
    }
}

// ============================================================================
// Utility Functions
// ============================================================================

#[allow(dead_code)]
pub fn timer<F, T>(name: &str, f: F) -> Result<T>
where
    F: FnOnce() -> Result<T>,
{
    let start = std::time::Instant::now();
    println!("{}...", name);
    let result = f()?;
    let elapsed = start.elapsed().as_secs_f64();
    println!("  -> {} completed in {:.2} sec", name, elapsed);
    Ok(result)
}

#[allow(dead_code)]
pub fn sanitize_filename(text: &str, max_len: usize) -> String {
    // Take first max_len characters (Unicode code points, not bytes)
    text.chars()
        .take(max_len)
        .map(|c| {
            // is_alphanumeric() works with all Unicode letters and digits
            if c.is_alphanumeric() {
                c
            } else {
                '_'
            }
        })
        .collect()
}

// ============================================================================ 
// ONNX Runtime Integration
// ============================================================================ 

use ort::{
    session::{builder::GraphOptimizationLevel, Session},
    value::Value,
};

#[cfg(feature = "xnnpack")]
use ort::execution_providers::XNNPACKExecutionProvider;
use ort::execution_providers::CPUExecutionProvider;

/// Memory over speed (settings, on by default; read when the models are loaded): every session
/// gets no CPU arena and no memory pattern. With the arena each session kept its own pool at its
/// peak, grown by doubling, and never gave it back (the phrases' lengths vary all the time, so the
/// pattern made for one length is no use for the next): ~1.4 GB while a book was read, up to
/// 2.4 GB, and the phone killed the app with the screen off (Huawei, 11.2026).
static LEAN_MEMORY: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(true);

pub fn set_lean_memory(on: bool) {
    LEAN_MEMORY.store(on, std::sync::atomic::Ordering::Relaxed);
}

pub fn lean_memory() -> bool {
    LEAN_MEMORY.load(std::sync::atomic::Ordering::Relaxed)
}

#[derive(Clone)]
pub struct Style {
    pub ttl: Array3<f32>,
    pub dp: Array3<f32>,
}

/// silero-stress homograph resolver: BERT encoder + head (ONNX) and its data.
pub struct HomoRuntime {
    data: HomoData,
    enc: Session,
    head: Session,
}

impl HomoRuntime {
    pub fn load(dir: &Path, threads: usize) -> Result<Self> {
        let data = HomoData::load(dir)?;
        let enc = create_session(&dir.join("homo_encoder.onnx").to_string_lossy(), false, threads, 0)?;
        let head = create_session(&dir.join("homo_head.onnx").to_string_lossy(), false, 1, 0)?;
        Ok(HomoRuntime { data, enc, head })
    }

    /// Put context-dependent stress on homographs ("замок" → "з+амок"/"зам+ок").
    pub fn resolve(&mut self, text: &str) -> Result<String> { self.resolve_with(text, true) }

    /// 2.07: the stress variants of a homograph (lowercase word), none if it is not one.
    pub fn variants(&self, word_lower: &str) -> Vec<String> { self.data.variants(word_lower).cloned().unwrap_or_default() }

    /// 3.7: one of the word's readings is written with «ё».
    pub fn yo_differs(&self, word_lower: &str) -> bool { self.data.yo_differs(word_lower) }

    /// 2.07: only what the rules decide (a phrase, the neighbours: "у сестры́" / "мои сёстры"), the
    /// rest left as it is — for RUAccent, which goes after them.
    pub fn resolve_rules(&mut self, text: &str) -> Result<String> { self.resolve_with(text, false) }

    fn resolve_with(&mut self, text: &str, net: bool) -> Result<String> {
        let candidates = self.data.find(text);
        if candidates.is_empty() {
            return Ok(text.to_string());
        }
        let mut decided = Vec::with_capacity(candidates.len());
        for c in candidates {
            // stress already written in the text (a stress-marked book, the user's
            // lexicon) is final; pinned words (tera::FIXED_STRESS) also win
            if text[c.start..c.end].contains('+') || crate::tera::is_pinned(&c.word_lower) {
                continue;
            }
            // the neighbours first (a feminine noun's case: "у сестры" / "мои сёстры"), then the network
            let by_case = self.data.variants(&c.word_lower).and_then(|vars|
                crate::homo::case_rule(text, &c, vars).or_else(|| crate::homo::vse_rule(text, &c, vars))
                    .or_else(|| crate::homo::neut_rule(text, &c, vars)));
            // 3.12: before the phrases, which have the bare «осозна́ет», «пое́шь», «узна́ешь» for any sentence
            let by_yo = self.data.variants(&c.word_lower).and_then(|vars| crate::homo::yo_rule(text, &c, vars));
            // 3.33: the words RUAccent 2.0 does not know («повода»)
            let by_rare = self.data.variants(&c.word_lower).and_then(|vars| crate::homo::rare_rule(text, &c, vars));
            let variant = match by_rare.or(by_yo).or(c.phrase_choice.clone()).or(by_case) {
                Some(v) => v,
                None if !net => continue,
                None => {
                    let Some(vars) = self.data.variants(&c.word_lower).cloned() else { continue };
                    let ids = self.data.encode(&c.raw_mark);
                    let (Some(st), Some(en)) = (
                        ids.iter().position(|&x| x == self.data.homo_start_id),
                        ids.iter().position(|&x| x == self.data.homo_end_id),
                    ) else { continue };
                    if en <= st + 1 || vars.is_empty() {
                        continue;
                    }
                    let n = ids.len();
                    let ids_value = Value::from_array(Array::from_shape_vec((1, n), ids)?)?;
                    let features = {
                        let out = self.enc.run(ort::inputs!{ "input_ids" => &ids_value })?;
                        let (shape, hidden) = out["hidden"].try_extract_tensor::<f32>()?;
                        let h = shape[2] as usize;
                        let row = |t: usize| &hidden[t * h..(t + 1) * h];
                        // [marker embedding ; mean of the word's sub-tokens]
                        let mut f = Vec::with_capacity(2 * h);
                        f.extend_from_slice(row(st));
                        let cnt = (en - st - 1) as f32;
                        for k in 0..h {
                            f.push((st + 1..en).map(|t| row(t)[k]).sum::<f32>() / cnt);
                        }
                        f
                    };
                    let dim = features.len();
                    let feat_value = Value::from_array(Array::from_shape_vec((1, dim), features)?)?;
                    let out = self.head.run(ort::inputs!{ "features" => &feat_value })?;
                    let logit = out["logits"].try_extract_tensor::<f32>()?.1[0];
                    // torch.round(sigmoid(x)): 1 only when x > 0
                    vars[((logit > 0.0) as usize).min(vars.len() - 1)].clone()
                }
            };
            decided.push((c, variant));
        }
        Ok(HomoData::apply(text, &decided))
    }
}

/// Which model the engine runs: TeraTTSv2 (four graphs, the distilled sampler in one call) or
/// Shtorm PocketTTS RU (frame by frame, see pocket.rs).
#[derive(Clone, Copy, PartialEq, Debug)]
pub enum ModelKind {
    Tera,
    Pocket,
    /// Малёк Ванёк (vanya.rs): phonemes through eSpeak, one small graph per voice.
    Vanya,
}

struct TeraGraphs {
    text_processor: UnicodeProcessor,
    dp_ort: Session,
    text_enc_ort: Session,
    sampler_ort: Session,
    vocoder_ort: Session,
}

pub struct TextToSpeech {
    pub kind: ModelKind,
    homo: Option<HomoRuntime>,
    /// 2.00: RUAccent for homographs when switched on in the settings (loaded on first use, see ruaccent.rs)
    rua: Option<crate::ruaccent::Rua>,
    rua_dir: String,
    tera: Option<TeraGraphs>,
    pocket: Option<crate::pocket::Pocket>,
    vanya: Option<crate::vanya::Vanya>,
    /// Shtorm: the voice recording to speak with (set before each call).
    pub voice_path: String,
    /// Output rate of the engine — TeraTTS's 44.1 kHz for both (Shtorm's 24 kHz is converted).
    pub sample_rate: i32,
}

impl TextToSpeech {
    fn new(kind: ModelKind, homo: Option<HomoRuntime>, tera: Option<TeraGraphs>, pocket: Option<crate::pocket::Pocket>) -> Self {
        TextToSpeech { kind, homo, rua: None, rua_dir: String::new(), tera, pocket, vanya: None, voice_path: String::new(), sample_rate: tera::SAMPLE_RATE }
    }

    /// 2.00: RUAccent switched on (and downloaded) — load it once; switched off — free its memory.
    /// A load that failed is not retried for the same folder (silero decides meanwhile).
    fn sync_rua(&mut self) {
        match crate::ruaccent::wanted() {
            Some(d) if d != self.rua_dir => {
                self.rua_dir = d.clone();
                self.rua = match crate::ruaccent::Rua::load(Path::new(&d), 2) {
                    Ok(r) => Some(r),
                    Err(e) => { log::warn!("RUAccent unavailable: {e:?}"); None }
                };
            }
            None if !self.rua_dir.is_empty() => { self.rua = None; self.rua_dir.clear(); }
            _ => {}
        }
    }

    /// Context-dependent stress on the homographs of a Russian text (stress already written stays).
    fn homographs(&mut self, mut source: String) -> String {
        source = crate::homo::hail(&source);      // 3.32: before the networks: they take every «Здорово!» for a greeting
        if let Some(crate::ruaccent::Rua::V2(ra)) = self.rua.as_mut() {
            // 3.20: version 2.0 is right more often than the rules written for 1.6 («Берег+а рек+и»,
            // «потер р+уки»), so it goes first; the rules and silero's network take what it does not know
            match ra.resolve(&source) { Ok(t) => source = t, Err(e) => log::warn!("RUAccent 2.0 failed: {e:?}") }
            if let Some(h) = self.homo.as_mut() {
                match h.resolve(&source) { Ok(t) => source = t, Err(e) => log::warn!("homograph pass failed: {e:?}") }
            }
        } else if let Some(ra) = self.rua.as_mut() {
            // 2.07: RUAccent no longer takes the place of the built-in pass wholly: the clear cases
            // by the rules first (RUAccent left "сестры" undecided every time, the rules tell
            // "у сестры́" from "мои сёстры"), then RUAccent (better on "замок", "мука", "атлас"),
            // then silero's network for the homographs RUAccent does not know. A word given its
            // stress by one is left alone by the next.
            if let Some(h) = self.homo.as_mut() {
                match h.resolve_rules(&source) { Ok(t) => source = t, Err(e) => log::warn!("homograph rules failed: {e:?}") }
            }
            // (3.7: words whose readings differ in «ё» are not RUAccent's — see RuaRuntime::resolve)
            let homo = self.homo.as_ref();
            match ra.resolve(&source, |w| homo.map_or(false, |h| h.yo_differs(w))) { Ok(t) => source = t, Err(e) => log::warn!("RUAccent pass failed: {e:?}") }
            if let Some(h) = self.homo.as_mut() {
                match h.resolve(&source) { Ok(t) => source = t, Err(e) => log::warn!("homograph pass failed: {e:?}") }
            }
        } else if let Some(h) = self.homo.as_mut() {
            match h.resolve(&source) { Ok(t) => source = t, Err(e) => log::warn!("homograph pass failed: {e:?}") }
        }
        source
    }

    /// 3.24: the next phrase does not go on from the last one (another text, another place).
    #[allow(dead_code)]
    pub fn start_afresh(&mut self) { if let Some(p) = self.pocket.as_mut() { p.fresh = true; } }

    /// 2.07: the stress variants of a word (lowercase, without stress) from the homograph data in
    /// use (silero's and, when on, RUAccent's), each once; fewer than two — not a homograph.
    pub fn homograph_variants(&mut self, word_lower: &str) -> Vec<String> {
        self.sync_rua();
        let mut out: Vec<String> = Vec::new();
        let known = |out: &[String], v: &String| out.iter().any(|o| o.to_lowercase() == v.to_lowercase());
        if let Some(h) = self.homo.as_ref() { for v in h.variants(word_lower) { if !known(&out, &v) { out.push(v) } } }
        // (3.7: RUAccent's «ст+екла» is the built-in «ст+ёкла», not a third reading)
        let built_in = out.clone();
        if let Some(vs) = self.rua.as_ref().and_then(|r| r.variants(word_lower)) {
            for v in vs {
                if !known(&out, v) && !built_in.iter().any(|o| crate::homo::same_reading(o, v)) { out.push(v.clone()) }
            }
        }
        out
    }

    /// 2.07: the homographs of a whole sentence decided at once, before the reader cuts it into the
    /// pieces it voices one by one (RUAccent lost right answers on the pieces: less context); the
    /// pieces then carry the stress already written. Not Russian — as it is.
    pub fn stress_text(&mut self, text: &str, lang: &str) -> String {
        if !lang.starts_with("ru") { return text.to_string() }
        self.sync_rua();
        self.homographs(tera::pre_normalize(text))
    }

    /// One utterance through the TeraTTS graphs (spec: teratts.py `_generate_latent`).
    /// `_total_step` is ignored: the distilled sampler has its 8-step Euler
    /// schedule baked in. `speed` > 1 speaks faster (duration_scale = 1/speed).
    fn _infer(
        &mut self,
        text_list: &[String],
        lang_list: &[String],
        style: &Style,
        total_step: usize,
        speed: f32,
    ) -> Result<(Vec<f32>, Vec<f32>)> {
        if text_list.len() != 1 {
            anyhow::bail!("TeraTTS runtime synthesizes one utterance at a time");
        }

        // 0. Homographs by context (overrides a fixed dictionary stress)
        let lang = lang_list.first().map(String::as_str).unwrap_or("ru").to_string();
        let mut source = tera::pre_normalize(&text_list[0]);
        if lang.starts_with("ru") {
            self.sync_rua();
            source = self.homographs(source);
        }

        if self.kind == ModelKind::Vanya {
            // Малёк Ванёк: stress as "+" (the table and eSpeak read the rest); its own tempo control
            let Some(text) = tera::prepare_vanya(&source, &lang) else {
                return Ok((Vec::new(), vec![0.0]));
            };
            let voice = crate::vanya::Vanya::voice_of(&self.voice_path);
            let vanya = self.vanya.as_mut().ok_or_else(|| anyhow::anyhow!("Vanya not loaded"))?;
            vanya.set_voice(voice)?;
            let raw = vanya.say(&text, crate::vanya::DEFAULT_SPEED * speed, crate::vanya::DEFAULT_PITCH_SHIFT)?;
            let wav = crate::pocket::resample(&raw, crate::vanya::RATE, tera::SAMPLE_RATE as u32);
            let mut wav = tera::trim_edges(&wav, 0.02, 0.10);
            tera::fade_out(&mut wav);
            let kept = wav.len() as f32 / tera::SAMPLE_RATE as f32;
            return Ok((wav, vec![kept]));
        }
        if self.kind == ModelKind::Pocket {
            // Shtorm: stress as U+0301; it speaks at its own pace — the reading speed is a
            // pitch-preserving stretch of the finished audio
            let Some(text) = tera::prepare_pocket(&source, &lang) else {
                return Ok((Vec::new(), vec![0.0]));
            };
            let voice = self.voice_path.clone();
            let pocket = self.pocket.as_mut().ok_or_else(|| anyhow::anyhow!("Shtorm not loaded"))?;
            pocket.temperature = crate::pocket::temperature();
            pocket.decode_steps = crate::pocket::decode_steps();
            let mut raw = pocket.say(&text, &voice)?;
            // brightness: Shtorm's codec softens the highs (settings slider, dB above 3 kHz)
            crate::pocket::high_shelf(&mut raw, crate::pocket::brightness(), 3000.0, crate::pocket::POCKET_RATE as f32);
            // cleaned by the speech-enhancement network, if switched on (settings; denoise.rs)
            let wav = match pocket.clean(&raw) {
                Some(c) => crate::pocket::resample(&c, crate::denoise::RATE, tera::SAMPLE_RATE as u32),
                None => crate::pocket::resample(&raw, crate::pocket::POCKET_RATE, tera::SAMPLE_RATE as u32),
            };
            let mut wav = tera::trim_edges(&wav, 0.02, 0.10);
            tera::fade_out(&mut wav);
            let wav = crate::stretch::time_stretch(&wav, speed, tera::SAMPLE_RATE as u32);
            let kept = wav.len() as f32 / tera::SAMPLE_RATE as f32;
            return Ok((wav, vec![kept]));
        }
        let _ = total_step; // TeraTTS: 8 steps inside the sampler
        let g = self.tera.as_mut().ok_or_else(|| anyhow::anyhow!("TeraTTS not loaded"))?;

        // 1. Text → token ids (with '+' for the encoder, without for durations)
        let (ids, dids) = {
            let table = g.text_processor.table();
            let Some(model_text) = tera::prepare(&source, &lang, table) else {
                return Ok((Vec::new(), vec![0.0]));
            };
            let dur_text = tera::strip_stress(&model_text);
            (tera::token_ids(&model_text, table)?, tera::token_ids(&dur_text, table)?)
        };
        let (n_ids, n_dids) = (ids.len(), dids.len());

        let ids_value = Value::from_array(Array::from_shape_vec((1, n_ids), ids)?)?;
        let mask_value = Value::from_array(Array3::<f32>::ones((1, 1, n_ids)))?;
        let dids_value = Value::from_array(Array::from_shape_vec((1, n_dids), dids)?)?;
        let dmask_value = Value::from_array(Array3::<f32>::ones((1, 1, n_dids)))?;
        let style_ttl_value = Value::from_array(style.ttl.clone())?;
        let style_dp_value = Value::from_array(style.dp.clone())?;

        // 2. Text encoder
        let enc_outputs = g.text_enc_ort.run(ort::inputs!{
            "text_ids" => &ids_value,
            "style_ttl" => &style_ttl_value,
            "text_mask" => &mask_value
        })?;
        let (emb_shape, emb_data) = enc_outputs["output"].try_extract_tensor::<f32>()?;
        let text_emb = Array3::from_shape_vec(
            (emb_shape[0] as usize, emb_shape[1] as usize, emb_shape[2] as usize),
            emb_data.to_vec(),
        )?;
        drop(enc_outputs);

        // 3. Duration (seconds)
        let dp_outputs = g.dp_ort.run(ort::inputs!{
            "text_ids" => &dids_value,
            "style_dp" => &style_dp_value,
            "text_mask" => &dmask_value
        })?;
        let raw = dp_outputs["output"].try_extract_tensor::<f32>()?.1[0];
        drop(dp_outputs);
        // TeraTTS stretches a lone short reply («Да.», «Хорошо.») to about a second: cap it
        let natural = tera::cap_short_reply(raw / tera::SPEED, &source);
        let emb_value = Value::from_array(text_emb)?;
        let duration = natural / speed.max(0.1);
        if !duration.is_finite() || duration <= 0.0 {
            anyhow::bail!("duration predictor returned {raw}");
        }

        // 4. Sampler: N(0,1) noise → latent in one call
        let frames = tera::latent_len(duration + tera::TAIL_ROOM_S);
        // lowered "temperature": the sampler starts from calmer noise, which makes the model's
        // known fault — a word skipped or said twice — much rarer
        let normal = Normal::new(0.0f32, tera::noise_scale()).unwrap();
        let mut rng = rand::thread_rng();
        let noise = Array3::<f32>::from_shape_fn((1, tera::LATENT_CHANNELS, frames), |_| normal.sample(&mut rng));
        let noise_value = Value::from_array(noise)?;
        let lmask_value = Value::from_array(Array3::<f32>::ones((1, 1, frames)))?;
        let latent = {
            let guidance_value = Value::from_array(Array::from_elem(1, tera::GUIDANCE))?;
            let sampler_outputs = g.sampler_ort.run(ort::inputs!{
                "initial_latent" => &noise_value,
                "text_emb" => &emb_value,
                "style_ttl" => &style_ttl_value,
                "latent_mask" => &lmask_value,
                "text_mask" => &mask_value,
                "guidance" => &guidance_value
            })?;
            let (lat_shape, lat_data) = sampler_outputs["latent"].try_extract_tensor::<f32>()?;
            Array3::from_shape_vec(
                (lat_shape[0] as usize, lat_shape[1] as usize, lat_shape[2] as usize),
                lat_data.to_vec(),
            )?
        };

        // 5. Vocoder, cut where the speech really ends (not before the predicted duration)
        let latent_value = Value::from_array(latent)?;
        let vocoder_outputs = g.vocoder_ort.run(ort::inputs!{
            "latent" => &latent_value
        })?;
        let wav_all = vocoder_outputs["output"].try_extract_tensor::<f32>()?.1;
        let predicted = (duration * tera::SAMPLE_RATE as f32).round() as usize;
        let keep = tera::drop_end_click(wav_all, tera::speech_end(wav_all, predicted));
        let mut wav = wav_all[..keep].to_vec();
        tera::fade_out(&mut wav);
        let kept = wav.len() as f32 / tera::SAMPLE_RATE as f32;
        Ok((wav, vec![kept]))
    }

    pub fn call<F>(
        &mut self,
        text: &str,
        lang: &str,
        style: &Style,
        total_step: usize,
        speed: f32,
        silence_duration: f32,
        mut callback: F,
    ) -> Result<(Vec<f32>, f32)> 
    where F: FnMut(usize, usize, Option<&[f32]>) -> bool {
        // Shtorm: pieces of at most 150 characters (its volume sags on longer ones)
        let max_len = if self.kind == ModelKind::Pocket { crate::pocket::POCKET_MAX_CHUNK_CHARS } else { tera::MAX_CHUNK_CHARS };
        let sr = self.sample_rate as f32;
        // Pauses follow the reading speed: at 2× a colon pause is half as long.
        let scale = tera::pause_scale() / speed.max(0.1);

        // Scene break ornament ("* * *"): just a long stop.
        if tera::is_scene_break(text) {
            if let Some(p) = self.pocket.as_mut() { p.fresh = true; }
            let pause = vec![0.0f32; (tera::PAUSE_SCENE * scale * sr) as usize];
            if !callback(0, 1, None) || !callback(0, 1, Some(&pause)) {
                return Err(anyhow::anyhow!("Synthesis cancelled by user"));
            }
            callback(1, 1, None);
            let dur = pause.len() as f32 / sr;
            return Ok((pause, dur));
        }
        // Kotlin marks the end of a paragraph with U+2029 and the end of the
        // reader's utterance with U+2063.
        let paragraph_end = text.contains(tera::PARAGRAPH_MARK);
        let utterance_end = text.contains(tera::UTTERANCE_END_MARK);
        let text_owned = text.replace(tera::PARAGRAPH_MARK, " ").replace(tera::UTTERANCE_END_MARK, " ");
        let text = text_owned.as_str();

        // (chunk, is_aside, pause_after): phrases split at punctuation that needs a
        // real pause (. ! ? … : ; —); text in round brackets is its own phrase.
        let mut chunks: Vec<(String, bool, f32)> = Vec::new();
        for (segment, aside) in tera::split_asides(text) {
            for (phrase, pause) in tera::pause_split_for(&segment, self.kind == ModelKind::Pocket) {
                let parts = chunk_text(&phrase, Some(max_len));
                let n = parts.len();
                for (k, c) in parts.into_iter().enumerate() {
                    chunks.push((c, aside, if k + 1 == n { pause } else { 0.0 }));
                }
            }
        }
        let num_chunks = chunks.len();

        let mut wav_cat: Vec<f32> = Vec::new();
        let mut dur_cat: f32 = 0.0;

        // Silence goes out through the same callback as speech.
        let emit_silence = |seconds: f32, i: usize, wav_cat: &mut Vec<f32>, dur_cat: &mut f32,
                                callback: &mut F| -> bool {
            if seconds <= 0.0 {
                return true;
            }
            let pause = vec![0.0f32; (seconds * sr) as usize];
            wav_cat.extend_from_slice(&pause);
            *dur_cat += seconds;
            callback(i, num_chunks, Some(&pause))
        };

        for i in 0..num_chunks {
            let (chunk, aside, _) = (&chunks[i].0, chunks[i].1, chunks[i].2);
            if !callback(i, num_chunks, None) {
                return Err(anyhow::anyhow!("Synthesis cancelled by user"));
            }

            // Gap before this chunk: what the previous phrase owes, at least the
            // aside pause when entering or leaving brackets, at least the tiny
            // inter-chunk silence.
            if i > 0 {
                let (prev_aside, prev_pause) = (chunks[i - 1].1, chunks[i - 1].2);
                let mut gap = prev_pause * scale;
                if aside != prev_aside {
                    gap = gap.max(tera::ASIDE_PAUSE_S * scale);
                }
                gap = gap.max(silence_duration);
                if !emit_silence(gap, i, &mut wav_cat, &mut dur_cat, &mut callback) {
                    return Err(anyhow::anyhow!("Synthesis cancelled by user"));
                }
            }

            let chunk_speed = if aside { speed * tera::ASIDE_SPEED } else { speed };
            // The model speaks cleanly only within ~0.75–1.5×; beyond that it
            // swallows syllables, so the rest of the speed-up is a pitch-preserving
            // time stretch of the finished audio.
            let (model_speed, stretch_rate) = crate::stretch::split_speed(chunk_speed);
            let started = std::time::Instant::now();
            let (mut wav, duration) = self._infer(&[chunk.clone()], &[lang.to_string()], style, total_step, model_speed)?;
            if i == 0 {
                tera::note_first_chunk_latency(started.elapsed().as_secs_f32());
            }

            // _infer has already cut the audio where the speech ends
            let _ = duration;
            if (stretch_rate - 1.0).abs() > 0.01 {
                wav = crate::stretch::time_stretch(&wav, stretch_rate, self.sample_rate as u32);
            }
            let dur = wav.len() as f32 / sr;
            if aside {
                for x in wav.iter_mut() {
                    *x *= tera::ASIDE_GAIN;
                }
            }

            if !callback(i, num_chunks, Some(&wav)) {
                return Err(anyhow::anyhow!("Synthesis cancelled by user"));
            }
            wav_cat.extend_from_slice(&wav);
            dur_cat += dur;
        }

        // The pause owed after the last phrase: separates this call from the next
        // sentence / utterance (readers send text sentence by sentence).
        if let Some(last) = chunks.last() {
            let tail = if paragraph_end { last.2.max(tera::paragraph_pause()) } else { last.2 };
            let tail = if utterance_end { tera::utterance_end_pause(tail * scale) } else { tail * scale };
            if !emit_silence(tail, num_chunks.saturating_sub(1), &mut wav_cat, &mut dur_cat, &mut callback) {
                return Err(anyhow::anyhow!("Synthesis cancelled by user"));
            }
        }
        // 3.24: a new paragraph starts afresh: its first phrase does not go on from the last one's
        if paragraph_end { if let Some(p) = self.pocket.as_mut() { p.fresh = true; } }
        callback(num_chunks, num_chunks, None);

        Ok((wav_cat, dur_cat))
    }

    #[allow(dead_code)]
    pub fn batch(
        &mut self,
        text_list: &[String],
        lang_list: &[String],
        style: &Style,
        total_step: usize,
        speed: f32,
    ) -> Result<(Vec<f32>, Vec<f32>)> {
        self._infer(text_list, lang_list, style, total_step, speed)
    }
}

// ============================================================================ 
// Component Loading Functions
// ============================================================================ 

/// Load voice style from JSON files
/// TeraTTS voice: a directory with style_ttl.npy (1×50×256) and style_dp.npy (1×8×16).
fn load_npy_style_dir(dir: &Path) -> Result<Style> {
    let read = |name: &str, want: [usize; 3]| -> Result<Array3<f32>> {
        let path = dir.join(name);
        let bytes = std::fs::read(&path).with_context(|| format!("read {}", path.display()))?;
        let (shape, data) = tera::read_npy_f32(&bytes)?;
        if shape != want {
            anyhow::bail!("{}: shape {:?}, expected {:?}", path.display(), shape, want);
        }
        Ok(Array3::from_shape_vec((want[0], want[1], want[2]), data)?)
    };
    Ok(Style {
        ttl: read("style_ttl.npy", [1, 50, 256])?,
        dp: read("style_dp.npy", [1, 8, 16])?,
    })
}

pub fn load_voice_style(voice_style_paths: &[String], verbose: bool) -> Result<Style> {
    if voice_style_paths.len() == 1 && Path::new(&voice_style_paths[0]).is_dir() {
        return load_npy_style_dir(Path::new(&voice_style_paths[0]));
    }
    let bsz = voice_style_paths.len();

    // Read first file to get dimensions
    let first_file = File::open(&voice_style_paths[0])
        .context("Failed to open voice style file")?;
    let first_reader = BufReader::new(first_file);
    let first_data: VoiceStyleData = serde_json::from_reader(first_reader)?;

    let ttl_dims = &first_data.style_ttl.dims;
    let dp_dims = &first_data.style_dp.dims;

    let ttl_dim1 = ttl_dims[1];
    let ttl_dim2 = ttl_dims[2];
    let dp_dim1 = dp_dims[1];
    let dp_dim2 = dp_dims[2];

    // Pre-allocate arrays with full batch size
    let ttl_size = bsz * ttl_dim1 * ttl_dim2;
    let dp_size = bsz * dp_dim1 * dp_dim2;
    let mut ttl_flat = vec![0.0f32; ttl_size];
    let mut dp_flat = vec![0.0f32; dp_size];

    // Fill in the data
    for (i, path) in voice_style_paths.iter().enumerate() {
        let file = File::open(path).context("Failed to open voice style file")?;
        let reader = BufReader::new(file);
        let data: VoiceStyleData = serde_json::from_reader(reader)?;

        // the numbers in order (nested or flat in the file)
        let (n_ttl, n_dp) = (ttl_dim1 * ttl_dim2, dp_dim1 * dp_dim2);
        if data.style_ttl.data.len() != n_ttl || data.style_dp.data.len() != n_dp {
            anyhow::bail!("voice style {}: {} + {} numbers, expected {} + {}", path,
                data.style_ttl.data.len(), data.style_dp.data.len(), n_ttl, n_dp);
        }
        let ttl_offset = i * n_ttl;
        ttl_flat[ttl_offset..ttl_offset + n_ttl].copy_from_slice(&data.style_ttl.data);
        let dp_offset = i * n_dp;
        dp_flat[dp_offset..dp_offset + n_dp].copy_from_slice(&data.style_dp.data);
    }

    let ttl_style = Array3::from_shape_vec((bsz, ttl_dim1, ttl_dim2), ttl_flat)?;
    let dp_style = Array3::from_shape_vec((bsz, dp_dim1, dp_dim2), dp_flat)?;

    if verbose {
        println!("Loaded {} voice styles\n", bsz);
    }

    Ok(Style {
        ttl: ttl_style,
        dp: dp_style,
    })
}

/// Load and mix two voice styles
pub fn load_and_mix_voice_styles(path1: &str, path2: &str, alpha: f32) -> Result<Style> {
    let s1 = load_voice_style(&[path1.to_string()], false)?;
    let s2 = load_voice_style(&[path2.to_string()], false)?;

    if s1.ttl.dim() != s2.ttl.dim() || s1.dp.dim() != s2.dp.dim() {
        anyhow::bail!("Voice style dimensions mismatch");
    }

    let ttl = &s1.ttl * (1.0 - alpha) + &s2.ttl * alpha;
    let dp = &s1.dp * (1.0 - alpha) + &s2.dp * alpha;

    Ok(Style { ttl, dp })
}

/// Session options shared by every model (threads, no spinning, XNNPACK if asked).
pub(crate) fn session_builder(level: GraphOptimizationLevel, use_xnnpack: bool, ort_threads: usize, _xnn_threads: usize)
    -> Result<ort::session::builder::SessionBuilder> {
    #[allow(unused_mut)]
    let mut builder = Session::builder()?
        .with_optimization_level(level)?
        // OPTIMIZATION: Disable spinning to save battery and reduce heat on Android.
        // This ensures that when one thread pool is idle (e.g., ORT pool while XNNPACK is working),
        // it doesn't consume any CPU cycles.
        .with_config_entry("session.intra_op.allow_spinning", "0")?
        .with_config_entry("session.inter_op.allow_spinning", "0")?
        .with_intra_threads(ort_threads)?;

    let lean = lean_memory();
    if lean {
        builder = builder.with_memory_pattern(false)?;
    }

    if use_xnnpack {
        #[cfg(feature = "xnnpack")]
        {
            if let Some(xnn_threads_nz) = std::num::NonZeroUsize::new(_xnn_threads) {
                builder = builder.with_execution_providers([
                    XNNPACKExecutionProvider::default()
                        .with_intra_op_num_threads(xnn_threads_nz)
                        .build(),
                    CPUExecutionProvider::default().with_arena_allocator(!lean).build(),
                ])?;
            } else {
                builder = builder.with_execution_providers([
                    XNNPACKExecutionProvider::default()
                        .with_intra_op_num_threads(std::num::NonZeroUsize::MIN)
                        .build(),
                    CPUExecutionProvider::default().with_arena_allocator(!lean).build(),
                ])?;
            }
        }
    } else if lean {
        builder = builder.with_execution_providers([
            CPUExecutionProvider::default().with_arena_allocator(false).build(),
        ])?;
    }
    Ok(builder)
}

/// The model with its graph already optimised for this phone, saved at the first start
/// ("x.onnx" → "x.onnx.opt2", its weights — already packed for this processor's int8 /
/// float kernels — in "x.onnx.opt2.data"): later starts load both as they are, without
/// optimising the graph or packing the weights again. That work was most of a cold start
/// (the int8 sampler: 11 s on a Huawei). Re-made when the model changes.
fn optimized_copy(model_path: &str) -> String {
    format!("{}.opt2", model_path)
}

fn optimized_data_name(cache: &str) -> String {
    let name = Path::new(cache).file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
    format!("{}.data", name)
}

fn cache_is_fresh(cache: &str, model_path: &str) -> bool {
    let data = Path::new(cache).with_file_name(optimized_data_name(cache));
    let (Ok(c), Ok(m)) = (std::fs::metadata(cache), std::fs::metadata(model_path)) else { return false };
    if !data.exists() {
        return false;
    }
    match (c.modified(), m.modified()) {
        (Ok(ct), Ok(mt)) => c.len() > 0 && ct >= mt,
        _ => false,
    }
}

fn remove_cache(cache: &str) {
    let _ = std::fs::remove_file(cache);
    let _ = std::fs::remove_file(Path::new(cache).with_file_name(optimized_data_name(cache)));
}

/// Create an ONNX session with the specified execution providers
pub(crate) fn create_session(model_path: &str, use_xnnpack: bool, ort_threads: usize, _xnn_threads: usize) -> Result<Session> {
    let cache = optimized_copy(model_path);
    // the first kind of copy (graph only, weights not packed) is replaced by this one
    let _ = std::fs::remove_file(format!("{}.opt", model_path));
    // the XNNPACK provider takes over parts of the graph at load time: not cached
    if !use_xnnpack && cache_is_fresh(&cache, model_path) {
        match session_builder(GraphOptimizationLevel::Level1, use_xnnpack, ort_threads, _xnn_threads)
            .and_then(|b| Ok(b.commit_from_file(&cache)?))
        {
            Ok(s) => return Ok(s),
            Err(e) => {
                log::warn!("optimised copy unusable, using the model itself: {cache}: {e:?}");
                remove_cache(&cache);
            }
        }
    }
    if !use_xnnpack {
        // optimise and save the result for the next start (into a temporary name, renamed when
        // complete — a start killed half-way leaves no broken copy behind)
        let part = format!("{}.part", cache);
        let data_name = optimized_data_name(&cache);
        let saved = session_builder(GraphOptimizationLevel::Level3, use_xnnpack, ort_threads, _xnn_threads)
            .and_then(|b| Ok(b.with_optimized_model_path(&part)?))
            .and_then(|b| Ok(b.with_config_entry("session.optimized_model_external_initializers_file_name", &data_name)?))
            .and_then(|b| Ok(b.with_config_entry("session.optimized_model_external_initializers_min_size_in_bytes", "1024")?))
            .and_then(|b| Ok(b.with_config_entry("session.save_external_prepacked_constant_initializers", "1")?))
            .and_then(|b| Ok(b.commit_from_file(model_path)?));
        match saved {
            Ok(s) => {
                if std::fs::rename(&part, &cache).is_err() {
                    let _ = std::fs::remove_file(&part);
                }
                return Ok(s);
            }
            Err(e) => {
                log::warn!("could not save the optimised model ({e:?}); loading without saving");
                let _ = std::fs::remove_file(&part);
                remove_cache(&cache);
            }
        }
    }
    session_builder(GraphOptimizationLevel::Level3, use_xnnpack, ort_threads, _xnn_threads)?
        .commit_from_file(model_path).context(format!("Failed to load model: {}", model_path))
}

/// Load TTS components
pub fn load_text_to_speech(onnx_dir: &str, use_gpu: bool, use_xnnpack: bool, ort_threads: usize, xnn_threads: usize) -> Result<TextToSpeech> {
    if use_gpu {
        anyhow::bail!("GPU mode is not supported yet");
    }
    
    if use_xnnpack {
        log::info!("Using XNNPACK ({}) with ORT ({}) threads", xnn_threads, ort_threads);
    } else {
        log::info!("Using CPU for inference with {} threads", ort_threads);
    }

    // Shtorm PocketTTS RU: its own folder (flow_lm_main.onnx …)
    let kind = if crate::vanya::is_vanya_dir(onnx_dir) { ModelKind::Vanya }
        else if crate::pocket::is_pocket_dir(onnx_dir) { ModelKind::Pocket } else { ModelKind::Tera };
    log::info!("model: {:?}", kind);
    let dp_path = format!("{}/duration_predictor.onnx", onnx_dir);
    let text_enc_path = format!("{}/text_encoder.onnx", onnx_dir);
    let sampler_path = format!("{}/{}", onnx_dir, tera::tera_sampler_file(onnx_dir));
    let vocoder_path = format!("{}/vocoder.onnx", onnx_dir);

    // The four models and the homograph resolver load side by side: each load (reading the
    // file, optimising the graph) is mostly one core's work, and the phone has several —
    // one after another they made the cold start several seconds long.
    let started = std::time::Instant::now();
    // the homograph resolver lives next to TeraTTS's models; Shtorm's folder is beside them
    let homo_dir = {
        let own = Path::new(onnx_dir).join("homo");
        let beside = Path::new(onnx_dir).parent().map(|p| p.join("onnx").join("homo"));
        match beside { Some(b) if !own.exists() && b.exists() => b, _ => own }
    };
    let load = |name: &'static str, path: String| {
        move || {
            let t = std::time::Instant::now();
            let r = create_session(&path, use_xnnpack, ort_threads, xnn_threads);
            log::info!("load {}: {} ms", name, t.elapsed().as_millis());
            r
        }
    };
    let load_homo = |hd: std::path::PathBuf| {
        if !hd.join("homo_encoder.onnx").exists() {
            log::info!("No homograph resolver at {}", hd.display());
            return None;
        }
        let t = std::time::Instant::now();
        match HomoRuntime::load(&hd, 1) {
            Ok(h) => {
                log::info!("Homograph resolver loaded: {} ms", t.elapsed().as_millis());
                Some(h)
            }
            Err(e) => {
                log::warn!("Homograph resolver unavailable: {e:?}");
                None
            }
        }
    };
    if kind == ModelKind::Vanya {
        let (vanya, homo) = std::thread::scope(|s| {
            let hd = homo_dir.clone();
            let ho = s.spawn(move || load_homo(hd));
            (crate::vanya::Vanya::load(onnx_dir, ort_threads, crate::vanya::ESPEAK_LIB), ho.join().ok().flatten())
        });
        log::info!("engine models loaded in {} ms", started.elapsed().as_millis());
        let mut t = TextToSpeech::new(kind, homo, None, None);
        t.vanya = Some(vanya?);
        return Ok(t);
    }
    if kind == ModelKind::Pocket {
        let (pocket, homo) = std::thread::scope(|s| {
            let hd = homo_dir.clone();
            let ho = s.spawn(move || load_homo(hd));
            (crate::pocket::Pocket::load(onnx_dir, ort_threads), ho.join().ok().flatten())
        });
        log::info!("engine models loaded in {} ms", started.elapsed().as_millis());
        return Ok(TextToSpeech::new(kind, homo, None, Some(pocket?)));
    }
    let (dp_r, te_r, sm_r, vc_r, homo) = std::thread::scope(|s| {
        let dp = s.spawn(load("duration_predictor", dp_path.clone()));
        let te = s.spawn(load("text_encoder", text_enc_path.clone()));
        let sm = s.spawn(load("sampler", sampler_path.clone()));
        let vc = s.spawn(load("vocoder", vocoder_path.clone()));
        let hd = homo_dir.clone();
        let ho = s.spawn(move || load_homo(hd));
        (dp.join(), te.join(), sm.join(), vc.join(), ho.join().ok().flatten())
    });
    let joined = |r: std::thread::Result<Result<Session>>| -> Result<Session> {
        r.map_err(|_| anyhow::anyhow!("model loading thread panicked"))?
    };
    let dp_ort = joined(dp_r)?;
    let text_enc_ort = joined(te_r)?;
    let sampler_ort = joined(sm_r)?;
    let vocoder_ort = joined(vc_r)?;
    log::info!("engine models loaded in {} ms", started.elapsed().as_millis());

    let unicode_indexer_path = format!("{}/unicode_indexer.json", onnx_dir);
    let text_processor = UnicodeProcessor::new(&unicode_indexer_path)?;

    Ok(TextToSpeech::new(kind, homo, Some(TeraGraphs { text_processor, dp_ort, text_enc_ort, sampler_ort, vocoder_ort }), None))
}


#[cfg(test)]
mod style_json_tests {
    use super::*;
    #[test]
    fn flat_and_nested_voice_files() {
        let dir = std::env::temp_dir();
        let nested = dir.join("tera_nested.json");
        let flat = dir.join("tera_flat.json");
        let ttl: Vec<f32> = (0..50 * 256).map(|i| i as f32 * 1e-4).collect();
        let dp: Vec<f32> = (0..8 * 16).map(|i| i as f32 * 1e-3).collect();
        let rows = |v: &[f32], c: usize| v.chunks(c).map(|r| r.to_vec()).collect::<Vec<_>>();
        std::fs::write(&nested, serde_json::json!({
            "style_ttl": {"data": [rows(&ttl, 256)], "dims": [1, 50, 256], "type": "float32"},
            "style_dp": {"data": [rows(&dp, 16)], "dims": [1, 8, 16], "type": "float32"}}).to_string()).unwrap();
        std::fs::write(&flat, serde_json::json!({
            "style_ttl": {"dims": [1, 50, 256], "data": ttl},
            "style_dp": {"dims": [1, 8, 16], "data": dp},
            "metadata": {"name": "x"}}).to_string()).unwrap();
        let a = load_voice_style(&[nested.to_string_lossy().to_string()], false).unwrap();
        let b = load_voice_style(&[flat.to_string_lossy().to_string()], false).unwrap();
        assert_eq!(a.ttl, b.ttl);
        assert_eq!(a.dp, b.dp);
        assert_eq!(a.ttl[[0, 49, 255]], ttl[50 * 256 - 1]);
    }
}

