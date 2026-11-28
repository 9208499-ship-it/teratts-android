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
type FreePcmFn = unsafe extern "C" fn(*mut f32, usize);
type FreeFn = unsafe extern "C" fn(*mut c_void);
type ErrFn = unsafe extern "C" fn() -> *const c_char;

struct Api { _lib: libloading::Library, new: NewFn, rates: RatesFn, voice: VoiceFn, say: SayFn, free_pcm: FreePcmFn, free: FreeFn, err: ErrFn }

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
                err: sym!(b"pq_error", ErrFn), _lib: lib };
            Some(a)
        }
    }).as_ref()
}

/// Is libpocketq.so loaded (the processor fits and the library is here)? The model files are checked by [model_dir].
pub fn available() -> bool { api().is_some() }

fn last_err(a: &Api) -> String { unsafe { CStr::from_ptr((a.err)()).to_string_lossy().into_owned() } }

pub struct Fast { h: *mut c_void, rate: u32, prompt_rate: u32, voices: HashMap<String, (std::time::SystemTime, String)>, n: usize }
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
        Ok(Fast { h, rate, prompt_rate: pr, voices: HashMap::new(), n: 0 })
    }

    /// The voice of the recording [path] (cached until the file changes).
    fn voice(&mut self, path: &str) -> Result<String> {
        let a = api().ok_or_else(|| anyhow!("no pocketq"))?;
        let stamp = std::fs::metadata(path)?.modified()?;
        if let Some((s, name)) = self.voices.get(path) { if *s == stamp { return Ok(name.clone()); } }
        let pcm = crate::pocket::read_voice(path)?;   // mono 24 kHz, first 30 s
        let pcm = if self.prompt_rate == crate::pocket::POCKET_RATE { pcm } else { crate::pocket::resample(&pcm, crate::pocket::POCKET_RATE, self.prompt_rate) };
        self.n += 1;
        let name = format!("v{}", self.n);
        let c = CString::new(name.clone())?;
        if !unsafe { (a.voice)(self.h, c.as_ptr(), pcm.as_ptr(), pcm.len()) } { return Err(anyhow!("pq_voice: {}", last_err(a))); }
        self.voices.insert(path.to_string(), (stamp, name.clone()));
        Ok(name)
    }

    /// Speech (24 kHz) for [text] in the voice of [voice_path]; [seed] 0 — any noise.
    pub fn say(&mut self, text: &str, voice_path: &str, temperature: f32, seed: u64) -> Result<Vec<f32>> {
        let a = api().ok_or_else(|| anyhow!("no pocketq"))?;
        let v = CString::new(self.voice(voice_path)?)?;
        let t = CString::new(text)?;
        let (mut out, mut n) = (std::ptr::null_mut(), 0usize);
        if !unsafe { (a.say)(self.h, t.as_ptr(), v.as_ptr(), temperature, seed, &mut out, &mut n) } {
            return Err(anyhow!("pq_say: {}", last_err(a)));
        }
        let pcm = unsafe { std::slice::from_raw_parts(out, n).to_vec() };
        unsafe { (a.free_pcm)(out, n) };
        Ok(if self.rate == crate::pocket::POCKET_RATE { pcm } else { crate::pocket::resample(&pcm, self.rate, crate::pocket::POCKET_RATE) })
    }
}

impl Drop for Fast {
    fn drop(&mut self) { if let Some(a) = api() { unsafe { (a.free)(self.h) } } }
}
