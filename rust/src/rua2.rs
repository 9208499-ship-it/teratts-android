// ============================================================================
// Homographs by RUAccent 2.0 (3.20) — port of ruaccent 2.0.0 `v2/homograph.py` (MIT, ruaccent/accentuator-v2,
// «small», quantised to int8). One pass of the encoder per sentence for all its homographs; each reading has a
// ready vector in a table, the nearest one wins. When the network is unsure, the grammatical form it sees
// decides. Unlike 1.6 it writes «ё» and tells apart the readings that differ in it.
//
// Files (made by tools/ruaccent2.py): model.onnx, tokenizer.json, var.bin (rows, width, a scale per row, int8),
// words.json: words → v (readings), r (their first row), b (the most frequent), m (form → readings it allows);
// pick (words known by the form only), case (common word / name by the capital letter), ngram (phrases).
// ============================================================================

use crate::ruaccent::{read_json, Bpe};
use anyhow::{ensure, Context, Result};
use ndarray::Array2;
use ort::session::Session;
use ort::value::Value;
use regex::Regex;
use serde::Deserialize;
use std::collections::HashMap;
use std::path::Path;

#[derive(Deserialize)]
struct Meta { scale: f32, max_word: usize, t: f32, t_major: f32, t_minor: f32, tag: f32, conf: f32, cls: i64, sep: i64 }

#[derive(Deserialize)]
struct Word { v: Vec<String>, r: usize, b: Option<usize>, #[serde(default)] m: HashMap<usize, Vec<usize>> }

#[derive(Deserialize)]
struct Words {
    meta: Meta,
    words: HashMap<String, Word>,
    pick: HashMap<String, HashMap<usize, String>>,
    case: HashMap<String, Vec<String>>,
    ngram: HashMap<String, HashMap<String, String>>,
}

pub struct Rua2 { bpe: Bpe, w: Words, scales: Vec<f32>, table: Vec<i8>, width: usize, word_re: Regex, sess: Session }

const MAX_TOKENS: usize = 512;

/// A sentence as the network saw it in training, and where each character came from (byte in the text).
struct Clean { ch: Vec<char>, at: Vec<usize>, marked: Vec<usize> }

pub fn key(word: &str) -> String { word.to_lowercase().replace('ё', "е") }

fn clean(text: &str, from: usize) -> Clean {
    let mut c = Clean { ch: Vec::new(), at: Vec::new(), marked: Vec::new() };
    for (b, x) in text.char_indices() {
        match x {
            '+' => { c.marked.push(c.ch.len()); continue }                       // the stress already written: the next letter
            '\u{301}' => { c.marked.push(c.ch.len().saturating_sub(1)); continue }
            '\u{ad}' | '\u{200b}' | '\u{200c}' | '\u{200d}' | '\u{feff}' => continue,
            _ => {}
        }
        let x = if x.is_whitespace() { ' ' } else { x };
        if x == ' ' && c.ch.last().map_or(true, |&p| p == ' ') { continue }
        c.ch.push(x);
        c.at.push(from + b);
    }
    while c.ch.last() == Some(&' ') { c.ch.pop(); c.at.pop(); }
    c
}

/// Capitals that say nothing («ГЛАВА ПЕРВАЯ», «Every Word») confuse the network; the length stays.
fn plain_case(ch: &[char]) -> Vec<char> {
    let one = |c: char, up: bool| -> char {
        let mut it = if up { c.to_uppercase().collect::<Vec<_>>() } else { c.to_lowercase().collect() }.into_iter();
        match (it.next(), it.next()) { (Some(x), None) => x, _ => c }
    };
    let ru = |c: char| matches!(c, 'а'..='я' | 'ё' | 'А'..='Я' | 'Ё');
    if ch.iter().any(|&c| ru(c) && c.is_uppercase()) && !ch.iter().any(|&c| ru(c) && c.is_lowercase()) {
        let first = ch.iter().position(|c| c.is_alphabetic());
        return ch.iter().enumerate().map(|(i, &c)| one(c, Some(i) == first)).collect();
    }
    let starts: Vec<char> = ch.split(|&c| c == ' ').map(|w| w.first().copied().unwrap_or(' ')).collect();
    let letters = starts.iter().filter(|c| c.is_alphabetic()).count();
    let caps = starts.iter().filter(|c| c.is_uppercase()).count();
    if starts.len() >= 4 && letters > 0 && caps as f32 >= 0.8 * letters as f32 {
        let head = ch.iter().position(|&c| c == ' ').unwrap_or(ch.len());
        return ch.iter().enumerate().map(|(i, &c)| if i < head { c } else { one(c, false) }).collect();
    }
    ch.to_vec()
}

/// The sentences of a text (byte ranges, the spaces between them belong to none).
fn sentences(text: &str) -> Vec<(usize, usize)> {
    let c: Vec<(usize, char)> = text.char_indices().collect();
    let (mut out, mut from, mut i) = (Vec::new(), 0usize, 0usize);
    while i < c.len() {
        if ".!?…\n".contains(c[i].1) {
            let mut j = i + 1;
            while j < c.len() && ".!?…»”\")".contains(c[j].1) { j += 1; }
            let mut k = j;
            while k < c.len() && c[k].1.is_whitespace() { k += 1; }
            let next = c[k..].iter().map(|x| x.1).find(|x| x.is_alphanumeric());
            if k < c.len() && (k > j || c[i].1 == '\n') && next.map_or(false, |x| x.is_uppercase() || x.is_numeric()) {
                out.push((from, c.get(j).map_or(text.len(), |x| x.0)));
                from = c[k].0;
            }
            i = k.max(i + 1);
        } else { i += 1; }
    }
    if from < text.len() { out.push((from, text.len())); }
    out
}

/// «ё» written in the text leaves only the readings with it there.
fn fits_yo(variant: &str, word_lower: &str) -> bool {
    let p: Vec<char> = variant.chars().filter(|&c| c != '+').collect();
    let w: Vec<char> = word_lower.chars().collect();
    p.len() == w.len() && w.iter().zip(&p).all(|(a, b)| !(*a == 'ё' || *a == 'е') || (*b == 'ё') == (*a == 'ё'))
}

fn best(p: &[f32]) -> usize { (0..p.len()).fold(0, |b, j| if p[j] > p[b] { j } else { b }) }

fn softmax(x: &[f32]) -> Vec<f32> {
    let m = x.iter().cloned().fold(f32::MIN, f32::max);
    let e: Vec<f32> = x.iter().map(|v| (v - m).exp()).collect();
    let s: f32 = e.iter().sum();
    e.into_iter().map(|v| v / s).collect()
}

impl Rua2 {
    pub fn load(dir: &Path, threads: usize) -> Result<Self> {
        let t = std::time::Instant::now();
        let w: Words = serde_json::from_value(read_json(dir, "words.json")?).context("words.json")?;
        let b = std::fs::read(dir.join("var.bin")).context("var.bin")?;
        ensure!(b.len() > 8, "var.bin is empty");
        let num = |i: usize| u32::from_le_bytes(b[i..i + 4].try_into().unwrap()) as usize;
        let (rows, width) = (num(0), num(4));
        ensure!(b.len() == 8 + rows * 4 + rows * width, "var.bin: wrong size");
        ensure!(w.words.values().all(|x| x.r + x.v.len() <= rows), "var.bin does not match words.json");
        let scales = b[8..8 + rows * 4].chunks(4).map(|x| f32::from_le_bytes(x.try_into().unwrap())).collect();
        let table = b[8 + rows * 4..].iter().map(|&x| x as i8).collect();
        let sess = crate::helper::create_session(&dir.join("model.onnx").to_string_lossy(), false, threads, 0)?;
        log::info!("RUAccent 2.0 loaded: {} ms, {} words", t.elapsed().as_millis(), w.words.len());
        Ok(Rua2 { bpe: Bpe::load(dir)?, w, scales, table, width, word_re: Regex::new("[А-Яа-яЁё]+(?:-[А-Яа-яЁё]+)*").unwrap(), sess })
    }

    pub fn variants(&self, word_lower: &str) -> Option<&Vec<String>> { self.w.words.get(&key(word_lower)).map(|x| &x.v) }

    /// The reading by a phrase («святые д+ары») or by the capital letter, without the network.
    fn pinned(&self, i: usize, keys: &[String], word: &str) -> Option<&String> {
        if let Some(rules) = self.w.ngram.get(&keys[i]) {
            let mut hit: Option<(usize, &String)> = None;
            for (ng, v) in rules {
                let ws: Vec<&str> = ng.split(' ').collect();
                for j in (0..ws.len()).filter(|&j| ws[j] == keys[i] && i >= j) {
                    let a = i - j;
                    if a + ws.len() <= keys.len() && ws.iter().zip(&keys[a..]).all(|(x, y)| x == y) && hit.map_or(true, |h| ws.len() > h.0) { hit = Some((ws.len(), v)); }
                }
            }
            if let Some(v) = hit.map(|h| h.1).or_else(|| rules.get("*")) { return Some(v) }
        }
        let pair = self.w.case.get(&keys[i])?;
        let mut c = word.chars();
        let up = c.next()?.is_uppercase();
        let rest_low = c.all(|x| !x.is_uppercase());
        if !up && rest_low { pair.first() } else if up && rest_low && i > 0 { pair.get(1) } else { None }
    }

    /// (byte start, byte end, reading) for the homographs of one sentence.
    fn sentence(&mut self, text: &str, from: usize) -> Result<Vec<(usize, usize, String)>> {
        let c = clean(text, from);
        let shown: String = plain_case(&c.ch).into_iter().collect();
        let pos: HashMap<usize, usize> = shown.char_indices().enumerate().map(|(i, (b, _))| (b, i)).collect();
        let words: Vec<(usize, usize, String)> = self.word_re.find_iter(&shown)
            .map(|m| { let s = pos[&m.start()]; (s, s + m.as_str().chars().count(), m.as_str().to_string()) }).collect();
        let keys: Vec<String> = words.iter().map(|w| key(&w.2)).collect();
        let bytes = |s: usize, e: usize| (c.at[s], c.at[e - 1] + c.ch[e - 1].len_utf8());
        let mut out = Vec::new();
        let mut ask: Vec<usize> = Vec::new();
        for (i, (s, e, w)) in words.iter().enumerate() {
            if c.marked.iter().any(|m| (*s..*e).contains(m)) || crate::tera::is_pinned(&w.to_lowercase()) { continue }
            if let Some(v) = self.pinned(i, &keys, w) {
                let (a, b) = bytes(*s, *e);
                out.push((a, b, v.clone()));
            } else if self.w.words.contains_key(&keys[i]) || self.w.pick.contains_key(&keys[i]) { ask.push(i); }
        }
        if ask.is_empty() { return Ok(out) }

        // the pieces are tokenised apart, as in training: the space goes with the word
        let ch: Vec<char> = shown.chars().map(|x| match x { 'ё' => 'е', 'Ё' => 'Е', x => x }).collect();
        let (mut ids, mut ranges, mut at) = (vec![self.w.meta.cls], Vec::new(), 0usize);
        for &i in &ask {
            let (s, e, _) = words[i];
            let space = s > at && ch[s - 1] == ' ';
            let left: String = ch[at..s].iter().collect();
            ids.extend(self.bpe.encode_one(left.trim_end_matches(' ')));
            let w: String = space.then_some(' ').into_iter().chain(ch[s..e].iter().copied()).collect();
            let t = self.bpe.encode_one(&w);
            ranges.push((ids.len(), ids.len() + t.len().min(self.w.meta.max_word)));
            ids.extend(t);
            at = e;
        }
        ids.extend(self.bpe.encode_one(&ch[at..].iter().collect::<String>()));
        ids.push(self.w.meta.sep);
        if ids.len() > MAX_TOKENS {
            ids.truncate(MAX_TOKENS - 1);
            ids.push(self.w.meta.sep);
            let n = ranges.iter().take_while(|r| r.1 < MAX_TOKENS).count();     // the rest stay without an answer
            ranges.truncate(n);
            ask.truncate(n);
            if ask.is_empty() { return Ok(out) }
        }
        let mut wm = Array2::<i64>::zeros((ask.len(), ids.len()));
        for (j, r) in ranges.iter().enumerate() { for k in r.0..r.1 { wm[[j, k]] = 1; } }
        let l = ids.len();
        let ids_v = Value::from_array(Array2::from_shape_vec((1, l), ids)?)?;
        let mask_v = Value::from_array(Array2::<i64>::ones((1, l)))?;
        let wm_v = Value::from_array(wm)?;
        let r = self.sess.run(ort::inputs!{ "input_ids" => &ids_v, "attention_mask" => &mask_v, "word_mask" => &wm_v })?;
        let (_, vecs) = r[0].try_extract_tensor::<f32>()?;
        let (_, forms) = r[1].try_extract_tensor::<f32>()?;
        ensure!(vecs.len() == ask.len() * self.width, "unexpected answer of the network");
        let tags = forms.len() / ask.len();
        let m = &self.w.meta;
        for (j, &i) in ask.iter().enumerate() {
            let (s, e, w) = &words[i];
            let form = || { let p = softmax(&forms[j * tags..(j + 1) * tags]); let t = best(&p); (t, p[t]) };
            let (a, b) = bytes(*s, *e);
            let Some(x) = self.w.words.get(&keys[i]) else {
                let (t, q) = form();
                if q >= m.tag { if let Some(v) = self.w.pick[&keys[i]].get(&t) { out.push((a, b, v.clone())); } }
                continue;
            };
            let v = &vecs[j * self.width..(j + 1) * self.width];
            let raw: Vec<f32> = (x.r..x.r + x.v.len()).map(|r| {
                let row = &self.table[r * self.width..(r + 1) * self.width];
                row.iter().zip(v).map(|(q, y)| *q as f32 * y).sum::<f32>() * self.scales[r] * m.scale
            }).collect();
            let t = if x.b.is_none() { m.t_minor } else if x.b == Some(best(&raw)) { m.t_major } else { m.t_minor };
            let _ = m.t;
            let mut p = softmax(&raw.iter().map(|y| y / t).collect::<Vec<_>>());
            let lw = w.to_lowercase();
            if lw.contains('ё') && x.v.iter().any(|v| fits_yo(v, &lw)) {
                for (q, v) in p.iter_mut().zip(&x.v) { if !fits_yo(v, &lw) { *q = 0.0; } }
                let sum: f32 = p.iter().sum();
                if sum > 0.0 { for q in p.iter_mut() { *q /= sum; } }
            }
            let mut pick = best(&p);
            if p[pick] < m.conf {
                let (t, q) = form();
                if q >= m.tag { if let Some(ok) = x.m.get(&t) { if !ok.contains(&pick) { pick = ok.iter().copied().fold(ok[0], |b, k| if p[k] > p[b] { k } else { b }); } } }
            }
            out.push((a, b, x.v[pick].clone()));
        }
        out.sort_by_key(|x| x.0);
        Ok(out)
    }

    /// Context-dependent stress on homographs — the same contract as RuaRuntime::resolve.
    pub fn resolve(&mut self, text: &str) -> Result<String> {
        let mut out = String::with_capacity(text.len() + 16);
        let mut pos = 0;
        for (a, b) in sentences(text) {
            for (s, e, v) in self.sentence(&text[a..b], a)? {
                let word = &text[s..e];
                if word.chars().count() != v.chars().filter(|&c| c != '+').count() { continue }   // a soft hyphen inside
                out.push_str(&text[pos..s]);
                out.push_str(&crate::homo::HomoData::render(word, &v));
                pos = e;
            }
        }
        out.push_str(&text[pos..]);
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sentence_borders() {
        let s = |t: &str| sentences(t).into_iter().map(|(a, b)| t[a..b].to_string()).collect::<Vec<_>>();
        assert_eq!(s("Он ушёл. «Куда?» — спросила она. Тихо"), ["Он ушёл.", "«Куда?» — спросила она.", "Тихо"]);
        assert_eq!(s("и т. д. и т. п."), ["и т. д. и т. п."]);
        assert_eq!(s(""), Vec::<String>::new());
    }

    #[test]
    fn cleaned_text_keeps_the_way_back() {
        let t = "  Ст+арый\u{a0} за\u{ad}мок";
        let c = clean(t, 0);
        assert_eq!(c.ch.iter().collect::<String>(), "Старый замок");
        assert_eq!(c.marked, [2]);
        assert_eq!(&t[c.at[7]..], "за\u{ad}мок");
        assert_eq!(plain_case(&"ГЛАВА ПЕРВАЯ".chars().collect::<Vec<_>>()).iter().collect::<String>(), "Глава первая");
    }

    #[test]
    fn written_yo() {
        assert!(fits_yo("вс+ё", "всё") && !fits_yo("вс+е", "всё") && fits_yo("вс+е", "все"));
    }

    /// The network against the Python package: RUA_DIR=… REF=ref.json ORT_DYLIB_PATH=… cargo test --lib rua2 -- --ignored --nocapture
    #[test]
    #[ignore]
    fn as_the_package() {
        let mut r = Rua2::load(Path::new(&std::env::var("RUA_DIR").unwrap()), 4).unwrap();
        let v: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(std::env::var("REF").unwrap()).unwrap()).unwrap();
        let (mut same, mut all, mut ok, mut shown) = (0, 0, 0, 0);
        let t0 = std::time::Instant::now();
        for x in v.as_array().unwrap() {
            let text = x[0].as_str().unwrap();
            let got = r.resolve(text).unwrap().to_lowercase();
            let mut want = String::new();
            let (ch, mut pos): (Vec<char>, usize) = (text.chars().collect(), 0);
            for y in x[1].as_array().unwrap() {
                let Some(p) = y[2].as_str() else { continue };
                let (s, e) = (y[0].as_u64().unwrap() as usize, y[1].as_u64().unwrap() as usize);
                want.extend(&ch[pos..s]);
                want.push_str(p);
                pos = e;
            }
            want.extend(&ch[pos..]);
            all += 1;
            if want.to_lowercase() == got { same += 1 } else if shown < 25 { shown += 1; println!("{want}\n  {got}"); }
            if got.contains(x[2].as_str().unwrap()) { ok += 1 }
        }
        println!("same {same} of {all}, right {ok}, {:.1} ms each", t0.elapsed().as_millis() as f32 / all as f32);
        assert!(same * 100 >= all * 97);
    }

    /// The whole chain of the engine with 1.6 and with 2.0 on the same phrases:
    /// HOMO_DIR=… RUA_DIR=… RUA_OLD=… REF=… ORT_DYLIB_PATH=… cargo test --lib old_and_new -- --ignored --nocapture
    #[test]
    #[ignore]
    fn old_and_new() {
        use crate::ruaccent::Rua;
        let dir = |k: &str| std::path::PathBuf::from(std::env::var(k).unwrap());
        let mut homo = crate::helper::HomoRuntime::load(&dir("HOMO_DIR"), 2).unwrap();
        let v: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(dir("REF")).unwrap()).unwrap();
        let mut res: Vec<Vec<String>> = Vec::new();
        for k in ["RUA_OLD", "RUA_DIR"] {
            let mut r = Rua::load(&dir(k), 2).unwrap();
            for rules in [true, false] {
                let (mut ok, mut unknown, mut out) = (0, 0, Vec::new());
                let t0 = std::time::Instant::now();
                for x in v.as_array().unwrap() {
                    let text = x[0].as_str().unwrap();
                    let a = if rules { homo.resolve_rules(text).unwrap() } else { text.to_string() };
                    let b = { let h = &homo; r.resolve(&a, |w| h.yo_differs(w)).unwrap() };
                    let c = homo.resolve(&b).unwrap().to_lowercase();
                    let want = x[2].as_str().unwrap();
                    let bare = key(&want.replace('+', ""));
                    if c.contains(want) { ok += 1 }
                    // the word left without stress: the engine's own dictionary will put it
                    else if c.split(|q: char| !(q.is_alphabetic() || q == '+')).any(|w| key(w) == bare) { unknown += 1 }
                    out.push(c);
                }
                let n = out.len();
                println!("{k} rules {rules}: right {ok}, wrong {}, left {unknown} of {n}; {:.1} ms", n - ok - unknown, t0.elapsed().as_millis() as f32 / n as f32);
                if rules { res.push(out) }
            }
        }
        for (i, x) in v.as_array().unwrap().iter().enumerate() {
            let w = x[2].as_str().unwrap();
            if res[0][i].contains(w) && !res[1][i].contains(w) { println!("ХУЖЕ {w}: {}", res[1][i]) }
        }
        let better = v.as_array().unwrap().iter().enumerate().filter(|(i, x)| { let w = x[2].as_str().unwrap(); !res[0][*i].contains(w) && res[1][*i].contains(w) }).count();
        println!("better {better}");
        let hard = ["Тонко звенели стекла.", "Зажглись звезды.", "Щеки горели от мороза.", "В моем доме тихо.", "Учителя вошли в класс, и дети встали.", "Условия договора обсудили утром.", "Все было готово, все ждали гостей.", "Весла скрипели в уключинах.", "Она уже все сказала.", "Спортсмен берег силы.", "Он взял книгу за руку и повел за ней.", "Уноси ноги, пока цел!", "Права и земли крестьян.", "На воротах висел замок.", "Директора школ собрались на совещание.", "Мы осмотрели старый замок.", "Мои родители – учителя.", "Мальчик боялся учителя.", "У сестры болела голова.", "Мои сестры живут в деревне.", "Красота сестры поражала.", "Он послушал «учителя».", "Берега реки заросли.", "Они стоят у стены.", "Стены дома дрожали.", "Окна выходили на реку.", "У окна сидел кот.", "Письма пришли утром.", "Он ждал письма.", "Он пил чай, а потом уснул.", "Его мука была напрасной.", "В атласе нет этой дороги.", "Дороги размыло дождем.", "Ни одной дороги.", "Большая часть дела сделана.", "Дела шли плохо.", "Пошел снег, и все замерло.", "Все замерли.", "Он все понял, все они ушли.", "Небо и земля.", "Стрелки часов замерли.", "Стрелки открыли огонь."];
        let mut r = Rua::load(&dir("RUA_DIR"), 2).unwrap();
        for t in hard { let a = homo.resolve_rules(t).unwrap(); let b = r.resolve(&a, |_| false).unwrap(); let c = r.resolve(t, |_| false).unwrap(); println!("{} | без правил: {}", homo.resolve(&b).unwrap(), homo.resolve(&c).unwrap()); }
        for x in v.as_array().unwrap() {
            let (t, w) = (x[0].as_str().unwrap(), x[2].as_str().unwrap());
            let a = homo.resolve_rules(t).unwrap(); let b = r.resolve(&a, |_| false).unwrap(); let b = homo.resolve(&b).unwrap().to_lowercase();
            let c = r.resolve(t, |_| false).unwrap(); let c = homo.resolve(&c).unwrap().to_lowercase();
            if b.contains(w) != c.contains(w) { println!("ПРАВИЛО {} {w}: {t}", if b.contains(w) { "лучше" } else { "хуже" }) }
        }
    }
}
