//! Быстрый Pocket (1.81): та же модель Shtorm v2 slow в q4k на движке ptts (Phonon, gradium-ai/xn-ptts).
//!
//! Движок — отдельная библиотека libpocketq.so (../rust-pocketq): она собрана с инструкциями ARMv8.2 (dotprod, fp16),
//! поэтому загружается только на телефонах, где они есть (/proc/cpuinfo: asimddp и asimdhp) — иначе приложение упало
//! бы на старом процессоре. Нет библиотеки, файлов модели или нужного процессора, ошибка — работает прежний Pocket
//! на ONNX (pocket.rs). Текст готовится как прежде (ударения, омографы «как слышится», многоточия), голос берётся из
//! той же записи .wav.
use std::collections::HashMap;
use std::ffi::{c_char, c_void, CStr, CString};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::OnceLock;

use anyhow::{anyhow, Result};

static ENABLED: AtomicBool = AtomicBool::new(false);
/// Settings: «Быстрый движок» (Kotlin decides it is downloaded and the processor fits).
pub fn set_enabled(on: bool) { ENABLED.store(on, Ordering::Relaxed); }
pub fn enabled() -> bool { ENABLED.load(Ordering::Relaxed) }

/// The folder with config.json, tokenizer.json and model.q4k.gguf inside the slow Pocket model's folder.
pub fn model_dir(pocket_dir: &str) -> Option<String> {
    let d = Path::new(pocket_dir).join("q4k");
    ["config.json", "tokenizer.json", "model.q4k.gguf"].iter().all(|f| d.join(f).exists())
        .then(|| d.to_string_lossy().into_owned())
}

/// The processor has the instructions libpocketq.so is built with (on a phone without them it would crash).
pub fn cpu_ok() -> bool {
    if !cfg!(target_arch = "aarch64") { return true; }
    let Ok(info) = std::fs::read_to_string("/proc/cpuinfo") else { return false };
    // every core must have them (big.LITTLE: the little ones too)
    let lines: Vec<&str> = info.lines().filter(|l| l.starts_with("Features")).collect();
    !lines.is_empty() && lines.iter().all(|l| {
        let f: Vec<&str> = l.split_whitespace().collect();
        f.contains(&"asimddp") && f.contains(&"asimdhp")
    })
}

type NewFn = unsafe extern "C" fn(*const c_char, u32) -> *mut c_void;
type RatesFn = unsafe extern "C" fn(*const c_void, *mut u32, *mut u32);
type VoiceFn = unsafe extern "C" fn(*mut c_void, *const c_char, *const f32, usize) -> bool;
type SayFn = unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char, f32, u64, *mut *mut f32, *mut usize) -> bool;
/// 3.24: pq_say that can go on from the phrase before
type SayOnFn = unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char, f32, u64, bool, *mut bool, *mut *mut f32, *mut usize) -> bool;
type FreePcmFn = unsafe extern "C" fn(*mut f32, usize);
type FreeFn = unsafe extern "C" fn(*mut c_void);
type ErrFn = unsafe extern "C" fn() -> *const c_char;
type EmbGetFn = unsafe extern "C" fn(*const c_void, *const c_char, *mut *mut f32, *mut *mut f32, *mut usize, *mut usize) -> bool;
type EmbSetFn = unsafe extern "C" fn(*mut c_void, *const c_char, *const f32, *const f32, usize, usize) -> bool;

struct Api { _lib: libloading::Library, new: NewFn, rates: RatesFn, voice: VoiceFn, say: SayFn, free_pcm: FreePcmFn, free: FreeFn, err: ErrFn,
    /// 1.88: a voice's embedding out / in (the voice cache on disk); None in an older library
    emb_get: Option<EmbGetFn>, emb_set: Option<EmbSetFn>,
    /// 3.24: a phrase as the continuation of the one before; None in an older library
    say_on: Option<SayOnFn> }

/// libpocketq.so, loaded once (None: not here or the processor does not fit).
fn api() -> Option<&'static Api> {
    static API: OnceLock<Option<Api>> = OnceLock::new();
    API.get_or_init(|| {
        if !cpu_ok() { log::info!("pocketq: the processor lacks dotprod/fp16 — the ONNX Pocket speaks"); return None; }
        unsafe {
            let lib = match libloading::Library::new("libpocketq.so") {
                Ok(l) => l,
                Err(e) => { log::warn!("pocketq: {e}"); return None; }
            };
            macro_rules! sym { ($n:literal, $t:ty) => { match lib.get::<$t>($n) { Ok(s) => *s, Err(e) => { log::warn!("pocketq: {e}"); return None; } } } }
            let a = Api { new: sym!(b"pq_new", NewFn), rates: sym!(b"pq_rates", RatesFn), voice: sym!(b"pq_voice", VoiceFn),
                say: sym!(b"pq_say", SayFn), free_pcm: sym!(b"pq_free_pcm", FreePcmFn), free: sym!(b"pq_free", FreeFn),
                err: sym!(b"pq_error", ErrFn),
                emb_get: lib.get::<EmbGetFn>(b"pq_voice_emb").ok().map(|s| *s),
                emb_set: lib.get::<EmbSetFn>(b"pq_voice_from_emb").ok().map(|s| *s),
                say_on: lib.get::<SayOnFn>(b"pq_say_on").ok().map(|s| *s),
                _lib: lib };
            Some(a)
        }
    }).as_ref()
}

/// Is libpocketq.so loaded (the processor fits and the library is here)? The model files are checked by [model_dir].
pub fn available() -> bool { api().is_some() }

fn last_err(a: &Api) -> String { unsafe { CStr::from_ptr((a.err)()).to_string_lossy().into_owned() } }

pub struct Fast { h: *mut c_void, rate: u32, prompt_rate: u32, voices: HashMap<String, (std::time::SystemTime, String)>, n: usize,
    /// 1.88: where voices' embeddings are kept (in the model's folder: another model — other embeddings)
    cache_dir: std::path::PathBuf }
// the handle is used from one engine thread at a time (behind the engine's lock, as the ONNX sessions)
unsafe impl Send for Fast {}

impl Fast {
    pub fn load(dir: &str, threads: usize) -> Result<Self> {
        let a = api().ok_or_else(|| anyhow!("libpocketq.so is not available"))?;
        let t = std::time::Instant::now();
        let c = CString::new(dir)?;
        let h = unsafe { (a.new)(c.as_ptr(), threads.clamp(1, 8) as u32) };
        if h.is_null() { return Err(anyhow!("pq_new: {}", last_err(a))); }
        let (mut rate, mut pr) = (0u32, 0u32);
        unsafe { (a.rates)(h, &mut rate, &mut pr) };
        log::info!("pocketq: loaded {dir} in {} ms (q4k, {threads} threads)", t.elapsed().as_millis());
        Ok(Fast { h, rate, prompt_rate: pr, voices: HashMap::new(), n: 0, cache_dir: std::path::Path::new(dir).join("voice-cache") })
    }

    /// The voice of the recording [path] (cached until the file changes).
    fn voice(&mut self, path: &str) -> Result<String> {
        let a = api().ok_or_else(|| anyhow!("no pocketq"))?;
        let stamp = std::fs::metadata(path)?.modified()?;
        if let Some((s, name)) = self.voices.get(path) { if *s == stamp { return Ok(name.clone()); } }
        self.n += 1;
        let name = format!("v{}", self.n);
        let c = CString::new(name.clone())?;
        let t = std::time::Instant::now();
        // 1.88: the embedding kept from an earlier start — no speaker encoder (~2.6 s on 2 cores)
        if self.load_cached(a, &c, path, stamp) {
            log::info!("pocketq: voice {path} from the cache in {} ms", t.elapsed().as_millis());
        } else {
            let pcm = crate::pocket::read_voice(path)?;   // mono 24 kHz, first 30 s
            let pcm = if self.prompt_rate == crate::pocket::POCKET_RATE { pcm } else { crate::pocket::resample(&pcm, crate::pocket::POCKET_RATE, self.prompt_rate) };
            if !unsafe { (a.voice)(self.h, c.as_ptr(), pcm.as_ptr(), pcm.len()) } { return Err(anyhow!("pq_voice: {}", last_err(a))); }
            log::info!("pocketq: voice {path} encoded in {} ms", t.elapsed().as_millis());
            self.save_cached(a, &c, path, stamp);
        }
        self.voices.insert(path.to_string(), (stamp, name.clone()));
        Ok(name)
    }

    /// The cache file of the recording [path]: by its path; its time and size are inside, to tell a changed file.
    fn cache_file(&self, path: &str) -> std::path::PathBuf {
        let mut h: u64 = 0xcbf29ce484222325;
        for b in path.bytes() { h ^= b as u64; h = h.wrapping_mul(0x100000001b3); }
        self.cache_dir.join(format!("{h:016x}.emb"))
    }

    fn stamp_of(path: &str, stamp: std::time::SystemTime) -> (u64, u64) {
        let t = stamp.duration_since(std::time::UNIX_EPOCH).map(|d| d.as_nanos() as u64).unwrap_or(0);
        (t, std::fs::metadata(path).map(|m| m.len()).unwrap_or(0))
    }

    // file: "PQE1", wav time (ns) u64, wav size u64, frames u32, dim u32, has null u8, emb f32…, [null f32…] (little-endian)
    fn load_cached(&self, a: &Api, name: &CString, path: &str, stamp: std::time::SystemTime) -> bool {
        let Some(set) = a.emb_set else { return false };
        let Ok(b) = std::fs::read(self.cache_file(path)) else { return false };
        if b.len() < 29 || &b[0..4] != b"PQE1" { return false }
        let u64at = |i: usize| u64::from_le_bytes(b[i..i + 8].try_into().unwrap());
        let u32at = |i: usize| u32::from_le_bytes(b[i..i + 4].try_into().unwrap()) as usize;
        if (u64at(4), u64at(12)) != Self::stamp_of(path, stamp) { return false }
        let (frames, dim, has_null) = (u32at(20), u32at(24), b[28] == 1);
        let n = frames * dim;
        if n == 0 || b.len() != 29 + n * 4 * if has_null { 2 } else { 1 } { return false }
        let floats = |from: usize| -> Vec<f32> { b[from..from + n * 4].chunks_exact(4).map(|c| f32::from_le_bytes(c.try_into().unwrap())).collect() };
        let emb = floats(29);
        let null = if has_null { Some(floats(29 + n * 4)) } else { None };
        let ok = unsafe { set(self.h, name.as_ptr(), emb.as_ptr(), null.as_ref().map_or(std::ptr::null(), |v| v.as_ptr()), frames, dim) };
        if !ok { log::warn!("pocketq: cached voice not taken: {}", last_err(a)); }
        ok
    }

    fn save_cached(&self, a: &Api, name: &CString, path: &str, stamp: std::time::SystemTime) {
        let Some(get) = a.emb_get else { return };
        let (mut emb, mut null, mut frames, mut dim) = (std::ptr::null_mut(), std::ptr::null_mut(), 0usize, 0usize);
        if !unsafe { get(self.h, name.as_ptr(), &mut emb, &mut null, &mut frames, &mut dim) } { return }
        let n = frames * dim;
        let (t, size) = Self::stamp_of(path, stamp);
        let mut out = Vec::with_capacity(29 + n * 8);
        out.extend_from_slice(b"PQE1");
        out.extend_from_slice(&t.to_le_bytes());
        out.extend_from_slice(&size.to_le_bytes());
        out.extend_from_slice(&(frames as u32).to_le_bytes());
        out.extend_from_slice(&(dim as u32).to_le_bytes());
        out.push(if null.is_null() { 0 } else { 1 });
        unsafe {
            for &x in std::slice::from_raw_parts(emb, n) { out.extend_from_slice(&x.to_le_bytes()); }
            if !null.is_null() { for &x in std::slice::from_raw_parts(null, n) { out.extend_from_slice(&x.to_le_bytes()); } }
            (a.free_pcm)(emb, n);
            if !null.is_null() { (a.free_pcm)(null, n); }
        }
        let file = self.cache_file(path);
        let tmp = file.with_extension("tmp");
        let r = std::fs::create_dir_all(&self.cache_dir).and_then(|_| std::fs::write(&tmp, &out)).and_then(|_| std::fs::rename(&tmp, &file));
        if let Err(e) = r { log::warn!("pocketq: voice cache not written: {e}") }
    }

    /// Speech (24 kHz) for [text] in the voice of [voice_path]; [seed] 0 — the fixed noise. [link] (3.24): None — each
    /// phrase by itself, as always; Some(true) — as the continuation of the phrase before, if the voice is the same;
    /// Some(false) — afresh, but the next one may continue it. Returned too: whether it did go on from it.
    pub fn say(&mut self, text: &str, voice_path: &str, temperature: f32, seed: u64, link: Option<bool>) -> Result<(Vec<f32>, bool)> {
        let a = api().ok_or_else(|| anyhow!("no pocketq"))?;
        let v = CString::new(self.voice(voice_path)?)?;
        let t = CString::new(text)?;
        let (mut out, mut n) = (std::ptr::null_mut(), 0usize);
        let mut went_on = false;
        let ok = match (link, a.say_on) {
            (Some(on), Some(say_on)) => unsafe { say_on(self.h, t.as_ptr(), v.as_ptr(), temperature, seed, on, &mut went_on, &mut out, &mut n) },
            _ => unsafe { (a.say)(self.h, t.as_ptr(), v.as_ptr(), temperature, seed, &mut out, &mut n) },
        };
        if !ok {
            return Err(anyhow!("pq_say: {}", last_err(a)));
        }
        let pcm = unsafe { std::slice::from_raw_parts(out, n).to_vec() };
        unsafe { (a.free_pcm)(out, n) };
        Ok((if self.rate == crate::pocket::POCKET_RATE { pcm } else { crate::pocket::resample(&pcm, self.rate, crate::pocket::POCKET_RATE) }, went_on))
    }
}

impl Drop for Fast {
    fn drop(&mut self) { if let Some(a) = api() { unsafe { (a.free)(self.h) } } }
}
