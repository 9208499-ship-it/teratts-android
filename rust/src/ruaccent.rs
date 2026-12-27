// ============================================================================
// Homographs by RUAccent (2.00, optional) — port of ruaccent 1.6 `_apply_omographs` (MIT, ruaccent/accentuator
// turbo3.1, quantised to int8). A cross-encoder: for every homograph of the phrase and every stressed
// variant of it, "<context with <w>word</w>>" + "variant" → probability that this is the reading; the most
// probable variant wins. All pairs of a phrase go through the network in one batch.
//
// Checked on 1741 phrases (inkoziev/HomographResolutionEval, 10.12.2026): 90.0% of the homographs it knows,
// the original package 90.1%, silero-stress (HomoRuntime) 65.7% on the same phrases.
//
// Files (downloaded by the app into <models>/onnx/rua): model.onnx, tokenizer.json (byte-level BPE, as
// RobertaTokenizer), omographs.json (word → its stressed variants, "зам+ок").
// The tokenizer below matches `transformers` exactly on all 4641 pairs of that set.
// ============================================================================

use anyhow::{Context, Result};
use ndarray::Array2;
use ort::session::Session;
use ort::value::Value;
use regex::Regex;
use serde_json::Value as J;
use std::collections::HashMap;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;

static ENABLED: AtomicBool = AtomicBool::new(false);
static DIR: Mutex<String> = Mutex::new(String::new());

/// The app's switch «Омографы: RUAccent» and where its files are ("" — not downloaded).
pub fn set(on: bool, dir: &str) {
    *DIR.lock().unwrap() = dir.to_string();
    ENABLED.store(on, Ordering::Relaxed);
}
/// The folder to load RUAccent from, when it is switched on and its files are there.
pub fn wanted() -> Option<String> {
    if !ENABLED.load(Ordering::Relaxed) { return None }
    let d = DIR.lock().unwrap().clone();
    if d.is_empty() || !Path::new(&d).join("model.onnx").exists() { return None }
    Some(d)
}

const CLS: i64 = 0;
const PAD: i64 = 1;
const SEP: i64 = 2;
/// Context words on each side of the homograph (the network saw sentences; a long phrase costs n²).
const SIDE: usize = 40;

pub struct RuaData {
    omo: HashMap<String, Vec<String>>,
    bpe: Bpe,
    token_re: Regex,
}

/// Byte-level BPE of a tokenizer.json — shared with version 2.0 (rua2.rs).
pub struct Bpe {
    vocab: HashMap<String, i64>,
    ranks: HashMap<(String, String), usize>,
    added: HashMap<String, i64>,
    added_max: usize,
    b2u: Vec<char>,
}

/// GPT-2's byte → printable character table.
fn bytes_to_unicode() -> Vec<char> {
    let mut bs: Vec<u32> = (b'!' as u32..=b'~' as u32).chain(0xA1..=0xAC).chain(0xAE..=0xFF).collect();
    let mut cs = bs.clone();
    let mut n = 0;
    for b in 0..256u32 {
        if !bs.contains(&b) {
            bs.push(b);
            cs.push(256 + n);
            n += 1;
        }
    }
    let mut t = vec!['\0'; 256];
    for (b, c) in bs.iter().zip(cs) {
        t[*b as usize] = char::from_u32(c).unwrap();
    }
    t
}

#[derive(PartialEq, Clone, Copy)]
enum Cat { Space, Letter, Number, Other }

fn cat(c: char) -> Cat {
    if c.is_whitespace() { Cat::Space } else if c.is_alphabetic() { Cat::Letter } else if c.is_numeric() { Cat::Number } else { Cat::Other }
}

/// One homograph of a phrase: where it is, the network's context and its variants.
pub struct RuaCand {
    pub start: usize,
    pub end: usize,
    pub word: String,
    pub context: String,
    pub variants: Vec<String>,
    /// what the network is asked about, in the order of [variants] (3.10: another word's — homo::ASK_AS)
    pub asked: Vec<String>,
}

pub fn read_json(dir: &Path, name: &str) -> Result<J> {
    let p = dir.join(name);
    Ok(serde_json::from_str(&std::fs::read_to_string(&p).with_context(|| format!("read {}", p.display()))?)?)
}

impl Bpe {
    pub fn load(dir: &Path) -> Result<Self> {
        let tj = read_json(dir, "tokenizer.json")?;
        let vocab: HashMap<String, i64> = serde_json::from_value(tj["model"]["vocab"].clone()).context("vocab")?;
        let mut ranks = HashMap::new();
        for (i, m) in tj["model"]["merges"].as_array().context("merges")?.iter().enumerate() {
            let pair = match m {
                J::String(s) => { let mut it = s.splitn(2, ' '); (it.next().unwrap_or("").to_string(), it.next().unwrap_or("").to_string()) }
                J::Array(a) => (a[0].as_str().unwrap_or("").to_string(), a.get(1).and_then(|x| x.as_str()).unwrap_or("").to_string()),
                _ => continue,
            };
            ranks.entry(pair).or_insert(i);
        }
        let mut added = HashMap::new();
        for a in tj["added_tokens"].as_array().context("added_tokens")? {
            if a["special"].as_bool() == Some(true) { continue }
            if let (Some(c), Some(id)) = (a["content"].as_str(), a["id"].as_i64()) { added.insert(c.to_string(), id); }
        }
        let added_max = added.keys().map(|k| k.chars().count()).max().unwrap_or(0);
        Ok(Bpe { vocab, ranks, added, added_max, b2u: bytes_to_unicode() })
    }

    // ---- tokenizer: added tokens first (leftmost, longest), the rest GPT-2 byte-level BPE ----

    /// GPT-2 pre-tokenizer: 's|'t|'re|'ve|'m|'ll|'d| ?\p{L}+| ?\p{N}+| ?[^\s\p{L}\p{N}]+|\s+(?!\S)|\s+
    fn pretok(s: &[char]) -> Vec<String> {
        let mut out = Vec::new();
        let n = s.len();
        let mut i = 0;
        'outer: while i < n {
            if s[i] == '\'' {
                for suf in ["'re", "'ve", "'ll", "'s", "'t", "'m", "'d"] {
                    let sc: Vec<char> = suf.chars().collect();
                    if i + sc.len() <= n && s[i..i + sc.len()] == sc[..] {
                        out.push(suf.to_string());
                        i += sc.len();
                        continue 'outer;
                    }
                }
            }
            let j = if s[i] == ' ' && i + 1 < n && !s[i + 1].is_whitespace() { i + 1 } else { i };
            let k = if j < n { cat(s[j]) } else { Cat::Space };
            if k != Cat::Space {
                let mut e = j + 1;
                while e < n && cat(s[e]) == k { e += 1; }
                out.push(s[i..e].iter().collect());
                i = e;
                continue;
            }
            let mut e = i;
            while e < n && s[e].is_whitespace() { e += 1; }
            if e < n && e - i > 1 { e -= 1; } // the last space goes with the next word
            out.push(s[i..e].iter().collect());
            i = e;
        }
        out
    }

    fn bpe(&self, word: &str, ids: &mut Vec<i64>) {
        let mut parts: Vec<String> = word.chars().map(|c| c.to_string()).collect();
        while parts.len() > 1 {
            let mut best: Option<(usize, usize)> = None;
            for a in 0..parts.len() - 1 {
                if let Some(&r) = self.ranks.get(&(parts[a].clone(), parts[a + 1].clone())) {
                    if best.map_or(true, |(br, _)| r < br) { best = Some((r, a)); }
                }
            }
            let Some((_, a)) = best else { break };
            let merged = format!("{}{}", parts[a], parts[a + 1]);
            parts.splice(a..a + 2, [merged]);
        }
        for p in parts {
            ids.push(*self.vocab.get(&p).unwrap_or(&3));
        }
    }

    fn flush(&self, seg: &[char], ids: &mut Vec<i64>) {
        for w in Self::pretok(seg) {
            let mapped: String = w.bytes().map(|b| self.b2u[b as usize]).collect();
            self.bpe(&mapped, ids);
        }
    }

    pub fn encode_one(&self, text: &str) -> Vec<i64> {
        let ch: Vec<char> = text.chars().collect();
        let mut ids = Vec::new();
        let mut seg_start = 0;
        let mut i = 0;
        while i < ch.len() {
            let mut hit = None;
            for l in (1..=self.added_max.min(ch.len() - i)).rev() {
                let s: String = ch[i..i + l].iter().collect();
                if let Some(&id) = self.added.get(&s) { hit = Some((l, id)); break }
            }
            if let Some((l, id)) = hit {
                if seg_start < i { self.flush(&ch[seg_start..i], &mut ids); }
                ids.push(id);
                i += l;
                seg_start = i;
            } else {
                i += 1;
            }
        }
        if seg_start < ch.len() { self.flush(&ch[seg_start..], &mut ids); }
        ids
    }

}

impl RuaData {
    pub fn load(dir: &Path) -> Result<Self> {
        let mut omo: HashMap<String, Vec<String>> = serde_json::from_value(read_json(dir, "omographs.json")?).context("omographs")?;
        omo.insert("коса".into(), vec!["к+оса".into(), "кос+а".into()]);
        for a in crate::homo::ASK_AS { omo.entry(a.word.into()).or_insert_with(|| a.own_vec()); }
        Ok(RuaData { omo, bpe: Bpe::load(dir)?, token_re: Regex::new(r"\w+|[^\w\s]+").unwrap() })
    }

    /// RobertaProcessing for a pair: <s> A </s></s> B </s>
    pub fn encode_pair(&self, a: &str, b: &str) -> Vec<i64> {
        let mut ids = vec![CLS];
        ids.extend(self.bpe.encode_one(a));
        ids.extend([SEP, SEP]);
        ids.extend(self.bpe.encode_one(b));
        ids.push(SEP);
        ids.truncate(512);
        ids
    }

    // ---- the phrase as the network saw it (ruaccent TextPreprocessor) ----

    fn model_char(c: char) -> bool {
        c.is_ascii_alphanumeric() || c.is_whitespace() || matches!(c, 'а'..='я' | 'А'..='Я' | 'ё' | 'Ё')
            || "—.,!?:;\"'(){}[]«»„“”-".contains(c)
    }

    fn join_for_model(words: &[String]) -> String {
        let mut t = words.join(" ");
        for ch in "!\"#$%&'()*,./:;<=>?@[\\]^_`{|}-".chars() {
            if ch == '-' {
                t = t.replace(" -", "-").replace("- ", "-");
            }
            t = t.replace(&format!(" {ch}"), &ch.to_string());
        }
        t.replace('~', "-")
    }

    /// `\s+(?=[,.?!:;…])` removed — as OmographModel.classify does before scoring.
    fn tidy(t: &str) -> String {
        let ch: Vec<char> = t.chars().collect();
        let mut out = String::with_capacity(t.len());
        let mut i = 0;
        while i < ch.len() {
            if ch[i].is_whitespace() {
                let mut j = i;
                while j < ch.len() && ch[j].is_whitespace() { j += 1; }
                if j < ch.len() && ",.?!:;…".contains(ch[j]) { i = j; continue }
                out.extend(&ch[i..j]);
                i = j;
            } else {
                out.push(ch[i]);
                i += 1;
            }
        }
        out
    }

    fn all_caps(t: &str) -> bool {
        t.chars().count() >= 2 && t.chars().all(|c| c.is_ascii_uppercase() || matches!(c, 'А'..='Я' | 'Ё'))
    }

    /// 2.07: the stress variants RUAccent knows for a word (lowercase), '+' before the stressed vowel.
    pub fn variants(&self, word_lower: &str) -> Option<&Vec<String>> { self.omo.get(word_lower) }

    /// The homographs of [text] (byte ranges), each with its context for the network.
    pub fn find(&self, text: &str) -> Vec<RuaCand> {
        // the model's text: only the characters it was trained on; where each came from
        let mut keep: Vec<(usize, char)> = Vec::new();
        for (b, c) in text.char_indices() {
            // 3.10: books print «–»; the network knows «—», and without the dash «мои родители – учителя»
            // became «мои родители учителя»
            let c = if c == '–' { '—' } else { c };
            if Self::model_char(c) { keep.push((b, c)); }
        }
        let mt: String = keep.iter().map(|&(_, c)| c).collect();
        let spaced = mt.replace(" - ", " ~ ");
        // char index in `spaced` == index in `keep` (" - " → " ~ " keeps the length)
        let byte_to_char: HashMap<usize, usize> = spaced.char_indices().enumerate().map(|(ci, (b, _))| (b, ci)).collect();
        let mut toks: Vec<(String, usize, usize)> = Vec::new(); // text, original byte start, end
        for m in self.token_re.find_iter(&spaced) {
            let cs = byte_to_char[&m.start()];
            let ce = cs + m.as_str().chars().count() - 1;
            let (ob, _) = keep[cs];
            let (lb, lc) = keep[ce];
            toks.push((m.as_str().to_string(), ob, lb + lc.len_utf8()));
        }
        let ctx: Vec<String> = toks.iter().map(|(t, _, _)| if Self::all_caps(t) { t.to_lowercase() } else { t.clone() }).collect();
        let mut out = Vec::new();
        for (i, (t, s, e)) in toks.iter().enumerate() {
            let first = t.chars().next().unwrap_or(' ');
            if !(first.is_alphanumeric() || first == '_') || &text[*s..*e] != t { continue }
            let lw = t.to_lowercase();
            let Some(vars) = self.omo.get(&lw) else { continue };
            if vars.len() < 2 { continue }
            let from = i.saturating_sub(SIDE);
            let to = (i + SIDE + 1).min(ctx.len());
            let mut marked: Vec<String> = ctx[from..to].to_vec();
            let alias = crate::homo::ask_as(&lw);
            let asked = alias.map_or_else(|| vars.clone(), |a| a.theirs_vec());
            let vars = alias.map_or_else(|| vars.clone(), |a| a.own_vec());
            marked[i - from] = format!(" <w>{}</w> ", alias.map_or(lw.as_str(), |a| a.like));
            out.push(RuaCand { start: *s, end: *e, word: t.clone(), context: Self::tidy(&Self::join_for_model(&marked)), variants: vars, asked });
        }
        out
    }
}

pub struct RuaRuntime {
    data: RuaData,
    sess: Session,
}

impl RuaRuntime {
    pub fn load(dir: &Path, threads: usize) -> Result<Self> {
        let t = std::time::Instant::now();
        let data = RuaData::load(dir)?;
        let sess = crate::helper::create_session(&dir.join("model.onnx").to_string_lossy(), false, threads, 0)?;
        log::info!("RUAccent loaded: {} ms", t.elapsed().as_millis());
        Ok(RuaRuntime { data, sess })
    }

    /// The variant for each candidate (same order).
    fn decide(&mut self, cands: &[RuaCand]) -> Result<Vec<String>> {
        let seqs: Vec<Vec<i64>> = cands.iter().flat_map(|c| c.asked.iter().map(|v| self.data.encode_pair(&c.context, v))).collect();
        if seqs.is_empty() { return Ok(Vec::new()) }
        let l = seqs.iter().map(Vec::len).max().unwrap_or(0);
        let mut ids = Array2::<i64>::from_elem((seqs.len(), l), PAD);
        let mut mask = Array2::<i64>::zeros((seqs.len(), l));
        for (r, s) in seqs.iter().enumerate() {
            for (k, &id) in s.iter().enumerate() {
                ids[[r, k]] = id;
                mask[[r, k]] = 1;
            }
        }
        let ids_v = Value::from_array(ids)?;
        let mask_v = Value::from_array(mask)?;
        let out = self.sess.run(ort::inputs!{ "input_ids" => &ids_v, "attention_mask" => &mask_v })?;
        let (_, lg) = out["logits"].try_extract_tensor::<f32>()?;
        // softmax(…)[1] — the same order as 2-way logits difference
        let p: Vec<f32> = lg.chunks(2).map(|x| 1.0 / (1.0 + (x[0] - x[1]).exp())).collect();
        let mut res = Vec::with_capacity(cands.len());
        let mut k = 0;
        for c in cands {
            let n = c.variants.len();
            let g = &p[k..k + n];
            let best = (0..n).fold(0, |b, j| if g[j] > g[b] { j } else { b });
            res.push(c.variants[best].clone());
            k += n;
        }
        Ok(res)
    }

    /// Put context-dependent stress on homographs — the same contract as HomoRuntime::resolve.
    ///
    /// [leave]: words (lowercase) not to decide here. 3.7: those whose readings differ in «ё» («стекла» —
    /// стёкла or стекла́): omographs.json writes every variant with «е», so «звенели стёкла» was read
    /// «сте́кла», and RUAccent itself expects «ё» to be put in before it (57 right of 73 phrases with such
    /// words, the built-in network 67). The built-in one decides them, with «ё» written.
    pub fn resolve(&mut self, text: &str, leave: impl Fn(&str) -> bool) -> Result<String> {
        // stress already written (a marked word is not "clean" and is not found) and pinned words stay
        let cands: Vec<RuaCand> = self.data.find(text).into_iter()
            .filter(|c| { let w = c.word.to_lowercase(); !crate::tera::is_pinned(&w) && !leave(&w) }).collect();
        if cands.is_empty() { return Ok(text.to_string()) }
        let chosen = self.decide(&cands)?;
        let mut out = String::with_capacity(text.len() + cands.len());
        let mut pos = 0;
        for (c, v) in cands.iter().zip(chosen) {
            out.push_str(&text[pos..c.start]);
            out.push_str(&crate::homo::HomoData::render(&c.word, &v));
            pos = c.end;
        }
        out.push_str(&text[pos..]);
        Ok(out)
    }

    pub fn data(&self) -> &RuaData { &self.data }
}

/// The version in the folder: 2.0 brings words.json (rua2.rs), 1.6 — omographs.json.
pub enum Rua { V1(RuaRuntime), V2(crate::rua2::Rua2) }

impl Rua {
    pub fn load(dir: &Path, threads: usize) -> Result<Self> {
        if dir.join("words.json").exists() { Ok(Rua::V2(crate::rua2::Rua2::load(dir, threads)?)) } else { Ok(Rua::V1(RuaRuntime::load(dir, threads)?)) }
    }
    /// [yo]: the word's readings differ in «ё» — 1.6 cannot tell them, 2.0 can.
    pub fn resolve(&mut self, text: &str, yo: impl Fn(&str) -> bool) -> Result<String> {
        match self { Rua::V1(r) => r.resolve(text, yo), Rua::V2(r) => r.resolve(text) }
    }
    pub fn variants(&self, word_lower: &str) -> Option<&Vec<String>> {
        match self { Rua::V1(r) => r.data().variants(word_lower), Rua::V2(r) => r.variants(word_lower) }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pretok_gpt2() {
        let p = |s: &str| Bpe::pretok(&s.chars().collect::<Vec<_>>());
        assert_eq!(p("Ржавый   "), vec!["Ржавый", "   "]);
        assert_eq!(p("a  b"), vec!["a", " ", " b"]);
        assert_eq!(p(", 12 - ok"), vec![",", " 12", " -", " ok"]);
        assert_eq!(p("It's x"), vec!["It", "'s", " x"]);
    }

    #[test]
    fn join() {
        let w: Vec<String> = ["Старинный", " <w>замок</w> ", "на", "горе", "."].iter().map(|s| s.to_string()).collect();
        assert_eq!(RuaData::tidy(&RuaData::join_for_model(&w)), "Старинный <w>замок</w>  на горе.");   // (" <" → "<", as in RUAccent)
    }
}
