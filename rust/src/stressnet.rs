// ============================================================================
// Stress of ordinary words by their letters (3.25) — port of ruaccent 2.0.0 `v2/stress.py` (MIT,
// ruaccent/accentuator-v2, «stress_small», 3.3 MB, inside the library). For the words the stress dictionary does
// not have (names, places, slang): before it the voice guessed them itself.
//
// Checked 29.12.2026: 77 known names, towns and slang words — 72 right (the dictionary 60, seven of them it does
// not have). On common words it is surely wrong now and then («дер+ёвня»), so the dictionary goes first.
//
// Input: the letters of one word; output: the stressed vowel and which «е» are «ё». No context: homographs are
// not its business (homo.rs, rua2.rs).
// ============================================================================

use anyhow::{anyhow, Result};
use ndarray::Array2;
use ort::session::Session;
use ort::value::Value;
use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

static MODEL: &[u8] = include_bytes!("../models/stress_small.onnx");
/// Words the network gets wrong, put right by its authors.
static PATCH: &str = include_str!("../models/stress_patch.txt");
/// meta.json: the scores divided by it say how sure the network is.
const TEMPERATURE: f32 = 4.64;
const YO: f32 = 0.5;
const LETTERS: &str = "абвгдежзийклмнопрстуфхцчшщъыьэюя-";
const VOWELS: &str = "аеиоуыэюяё";
const MAX: usize = 38;
const BATCH: usize = 64;

/// The word with «+» before the stressed vowel (and «ё» put in), and how sure that is, 0…1.
pub struct Marked { pub word: String, pub sure: f32 }

/// «ё» is stressed, but not in the first part of a compound word («шёлкопр+яд», «трёхс+отый»).
fn leaves_yo(w: &[char], pos: usize, yo: &[usize]) -> bool {
    if yo.is_empty() || yo.contains(&pos) || w.contains(&'-') { return true }
    let num = |x: &[char]| ["трёх", "четырёх", "трех", "четырех"].iter().any(|p| x.len() >= p.chars().count() && p.chars().zip(x).all(|(a, b)| a == *b));
    let base = if w.starts_with(&['п', 'о']) || w.starts_with(&['н', 'е']) { &w[2..] } else { w };
    if num(w) || num(base) { return true }
    let j = yo[0];
    pos > j && w[j + 1..pos].iter().any(|c| VOWELS.contains(*c))
}

fn patch() -> &'static HashMap<String, &'static str> {
    static P: OnceLock<HashMap<String, &'static str>> = OnceLock::new();
    P.get_or_init(|| PATCH.lines().map(|l| l.trim()).filter(|l| !l.is_empty()).map(|l| (l.replace('+', "").replace('ё', "е"), l)).collect())
}

/// A word the network can read: Russian letters and hyphens, with a vowel.
fn fits(w: &[char]) -> bool {
    !w.is_empty() && w.len() <= MAX && w.iter().all(|c| LETTERS.contains(*c) || *c == 'ё') && w.iter().any(|c| VOWELS.contains(*c))
}

fn session() -> Result<Session> {
    let mut b = Session::builder()?
        .with_config_entry("session.intra_op.allow_spinning", "0")?
        .with_config_entry("session.inter_op.allow_spinning", "0")?
        .with_intra_threads(1)?;
    Ok(b.commit_from_memory(MODEL)?)
}

/// The stress of each word (lowercase); None — not a word for the network.
pub fn stress(words: &[&str]) -> Result<Vec<Option<Marked>>> {
    static SESSION: Mutex<Option<Session>> = Mutex::new(None);
    let chars: Vec<Vec<char>> = words.iter().map(|w| w.chars().collect()).collect();
    let mut out: Vec<Option<Marked>> = words.iter().map(|_| None).collect();
    let mut ask = Vec::new();
    for (i, w) in chars.iter().enumerate() {
        if !fits(w) { continue }
        match patch().get(&words[i].replace('ё', "е")) {
            // «ё» written in the word where the list has «е»: the network is asked
            Some(p) if p.replace('+', "") == words[i] || !words[i].contains('ё') => out[i] = Some(Marked { word: p.to_string(), sure: 1.0 }),
            _ => ask.push(i),
        }
    }
    if ask.is_empty() { return Ok(out) }
    ask.sort_by_key(|&i| chars[i].len());
    let mut guard = SESSION.lock().map_err(|_| anyhow!("stress network: locked"))?;
    if guard.is_none() {
        let t = std::time::Instant::now();
        *guard = Some(session()?);
        log::info!("stress network loaded: {} ms", t.elapsed().as_millis());
    }
    let sess = guard.as_mut().unwrap();
    for part in ask.chunks(BATCH) {
        let len = part.iter().map(|&i| chars[i].len()).max().unwrap() + 2;
        let mut ids = Array2::<i64>::zeros((part.len(), len));
        for (r, &i) in part.iter().enumerate() {
            ids[[r, 0]] = 1;
            for (k, &c) in chars[i].iter().enumerate() {
                let c = if c == 'ё' { 'е' } else { c };
                ids[[r, k + 1]] = LETTERS.chars().position(|x| x == c).map_or(3, |p| p as i64 + 4);
            }
            ids[[r, chars[i].len() + 1]] = 2;
        }
        let o = sess.run(ort::inputs!{ "ids" => Value::from_array(ids)? })?;
        let (st, yo) = (o[0].try_extract_tensor::<f32>()?.1, o[1].try_extract_tensor::<f32>()?.1);
        for (r, &i) in part.iter().enumerate() {
            let w = &chars[i];
            let row: Vec<f32> = st[r * len..r * len + w.len() + 2].iter().map(|x| x / TEMPERATURE).collect();
            let top = row.iter().cloned().fold(f32::MIN, f32::max);
            let e: Vec<f32> = row.iter().map(|x| (x - top).exp()).collect();
            let sum: f32 = e.iter().sum();
            let p = |k: usize| e[k + 1] / sum;                 // of the letter k: ids[0] is the word's start
            let yos: Vec<usize> = (0..w.len()).filter(|&k| w[k] == 'ё' || (w[k] == 'е' && 1.0 / (1.0 + (-yo[r * len + k + 1]).exp()) > YO)).collect();
            let best = (0..e.len()).fold(0, |b, k| if e[k] > e[b] { k } else { b });
            if best == 0 || best > w.len() || !VOWELS.contains(w[best - 1]) { continue }
            let (mut pos, mut sure) = (best - 1, e[best] / sum);
            if !leaves_yo(w, pos, &yos) {
                pos = yos.iter().copied().fold(yos[0], |b, k| if p(k) > p(b) { k } else { b });
                let all: f32 = yos.iter().map(|&k| p(k)).sum();
                sure = if all > 0.0 { p(pos) / all } else { 1.0 };
            }
            let mut s = String::with_capacity(words[i].len() + 1);
            for (k, &c) in w.iter().enumerate() {
                if k == pos { s.push('+'); }
                s.push(if yos.contains(&k) { 'ё' } else { c });
            }
            out[i] = Some(Marked { word: s, sure });
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn w(s: &str) -> Vec<char> { s.chars().collect() }

    #[test]
    fn yo_and_stress() {
        assert!(!leaves_yo(&w("погружённые"), 8, &[6]));          // «погруж+ённые», not «погружённ+ые»
        assert!(leaves_yo(&w("шёлкопряд"), 7, &[1]));             // «шёлкопр+яд»
        assert!(leaves_yo(&w("трёхсотый"), 5, &[2]));
        assert!(leaves_yo(&w("москва"), 5, &[]));
    }

    #[test]
    fn patch_is_well_formed() {
        assert!(patch().len() > 400);
        assert!(patch().iter().all(|(k, v)| v.matches('+').count() == 1 && fits(&w(k))));
    }

    #[test]
    fn what_fits() {
        assert!(fits(&w("тиходонск")) && fits(&w("кто-то")));
        assert!(!fits(&w("abc")) && !fits(&w("мвд")) && !fits(&w("")));
    }
}
