//! C-интерфейс быстрого Pocket для основной библиотеки TeraTTS (rust/src/pocketq.rs загружает его через dlopen).
//!
//! pq_new(папка, потоки) → движок или NULL (pq_error — почему); pq_voice(движок, имя, pcm 24 кГц, n) — голос из
//! записи (как клонирование у прежнего Pocket); pq_say(движок, текст, голос, температура, seed, &out, &n) — звук
//! 24 кГц моно, буфер освобождается pq_free_pcm; pq_free(движок).
use std::cell::RefCell;
use std::ffi::{c_char, CStr, CString};
use std::panic::{catch_unwind, AssertUnwindSafe};

use ptts::checkpoint::{Checkpoint, ResolveOptions};
use ptts::preprocess::Normalize;
use ptts::synth::{DeviceKind, Quant, Said, SpeechOptions, Synth, SynthApi};

thread_local! { static ERR: RefCell<CString> = RefCell::new(CString::default()); }
fn set_err(msg: impl ToString) {
    let s = CString::new(msg.to_string().replace('\0', " ")).unwrap_or_default();
    ERR.with(|e| *e.borrow_mut() = s);
}

pub struct Pq { synth: Synth, rate: u32, prompt_rate: u32,
    /// 3.24: the last phrase pq_say_on said and its voice — the next one continues it
    said: Option<(String, Said)> }

unsafe fn cstr<'a>(p: *const c_char) -> Option<&'a str> {
    if p.is_null() { None } else { CStr::from_ptr(p).to_str().ok() }
}

/// Load the checkpoint folder `dir` (config.json, tokenizer.json, model.q4k.gguf).
#[no_mangle]
pub unsafe extern "C" fn pq_new(dir: *const c_char, threads: u32) -> *mut Pq {
    let Some(dir) = cstr(dir) else { set_err("dir"); return std::ptr::null_mut() };
    if threads > 0 {
        // 3.15: the pool of threads was made once for the whole life of the app: another choice («2 потока»,
        // «быстрые ядра») and the speed test's comparison changed nothing. Now it is made anew for every load
        // (its threads also take the cores this one is allowed to run on)
        xn::set_num_threads(threads as usize);
        xn::threadpool::restart();
    }
    let r = catch_unwind(AssertUnwindSafe(|| -> Result<Pq, String> {
        let quant = Quant::Q4k;
        let art = Checkpoint::locate(dir, ResolveOptions { quant, weights: None }).map_err(|e| e.to_string())?;
        let mut synth = art.builder(Normalize::OFF).device(DeviceKind::Cpu).quant(quant).temperature(0.3)
            .build().map_err(|e| e.to_string())?;
        art.register_voices(&mut synth);
        let (rate, prompt_rate) = (synth.sample_rate(), synth.voice_prompt_sample_rate());
        Ok(Pq { synth, rate, prompt_rate, said: None })
    }));
    match r {
        Ok(Ok(p)) => Box::into_raw(Box::new(p)),
        Ok(Err(e)) => { set_err(e); std::ptr::null_mut() }
        Err(_) => { set_err("panic in pq_new"); std::ptr::null_mut() }
    }
}

/// Sample rates: of the speech (out) and of the voice prompt pq_voice expects.
#[no_mangle]
pub unsafe extern "C" fn pq_rates(h: *const Pq, rate: *mut u32, prompt_rate: *mut u32) {
    if let Some(p) = h.as_ref() { *rate = p.rate; *prompt_rate = p.prompt_rate; }
}

/// A voice from a recording: `pcm` (n samples, mono, at the prompt rate) under `name`.
#[no_mangle]
pub unsafe extern "C" fn pq_voice(h: *mut Pq, name: *const c_char, pcm: *const f32, n: usize) -> bool {
    let (Some(p), Some(name)) = (h.as_mut(), cstr(name)) else { set_err("args"); return false };
    if pcm.is_null() || n == 0 { set_err("empty voice"); return false; }
    let samples = std::slice::from_raw_parts(pcm, n).to_vec();
    match catch_unwind(AssertUnwindSafe(|| p.synth.add_voice_from_pcm(name, &samples))) {
        Ok(Ok(())) => true,
        Ok(Err(e)) => { set_err(e); false }
        Err(_) => { set_err("panic in pq_voice"); false }
    }
}

/// 1.88: the embedding of voice `name` (what pq_voice made of its recording), to keep on disk:
/// `*emb` (frames × dim) and `*null` (the same size, or NULL) are freed by pq_free_pcm.
#[no_mangle]
pub unsafe extern "C" fn pq_voice_emb(h: *const Pq, name: *const c_char, emb: *mut *mut f32, null: *mut *mut f32,
                                      frames: *mut usize, dim: *mut usize) -> bool {
    let (Some(p), Some(name)) = (h.as_ref(), cstr(name)) else { set_err("args"); return false };
    let r = catch_unwind(AssertUnwindSafe(|| p.synth.voice_embedding(name)));
    let give = |v: Vec<f32>| -> *mut f32 { let mut b = v.into_boxed_slice(); let ptr = b.as_mut_ptr(); std::mem::forget(b); ptr };
    match r {
        Ok(Ok(Some((e, f, d, n)))) => {
            *frames = f; *dim = d; *emb = give(e);
            *null = match n { Some(n) => give(n), None => std::ptr::null_mut() };
            true
        }
        Ok(Ok(None)) => { set_err("no such voice"); false }
        Ok(Err(e)) => { set_err(e); false }
        Err(_) => { set_err("panic in pq_voice_emb"); false }
    }
}

/// 1.88: a voice from its kept embedding (pq_voice_emb) — no speaker encoder. `null` may be NULL.
#[no_mangle]
pub unsafe extern "C" fn pq_voice_from_emb(h: *mut Pq, name: *const c_char, emb: *const f32, null: *const f32,
                                           frames: usize, dim: usize) -> bool {
    let (Some(p), Some(name)) = (h.as_mut(), cstr(name)) else { set_err("args"); return false };
    if emb.is_null() || frames == 0 || dim == 0 { set_err("empty embedding"); return false; }
    let e = std::slice::from_raw_parts(emb, frames * dim);
    let n = if null.is_null() { None } else { Some(std::slice::from_raw_parts(null, frames * dim)) };
    match catch_unwind(AssertUnwindSafe(|| p.synth.add_voice_from_embedding(name, e, frames, dim, n))) {
        Ok(Ok(())) => true,
        Ok(Err(e)) => { set_err(e); false }
        Err(_) => { set_err("panic in pq_voice_from_emb"); false }
    }
}

/// Speech for `text` (stress as U+0301) in the voice `voice`. `*out`/`*n`: the samples, freed by pq_free_pcm.
#[no_mangle]
pub unsafe extern "C" fn pq_say(h: *mut Pq, text: *const c_char, voice: *const c_char, temperature: f32, seed: u64,
                                out: *mut *mut f32, n: *mut usize) -> bool {
    let (Some(p), Some(text), Some(voice)) = (h.as_mut(), cstr(text), cstr(voice)) else { set_err("args"); return false };
    let r = catch_unwind(AssertUnwindSafe(|| -> Result<Vec<f32>, String> {
        let mut opts = SpeechOptions::default().voice(voice).temperature(temperature);
        if seed != 0 { opts.seed = Some(seed); }
        let mut stream = p.synth.stream_with(text, &opts).map_err(|e| e.to_string())?;
        let mut pcm = Vec::new();
        while let Some(chunk) = stream.next() { pcm.extend(chunk.map_err(|e| e.to_string())?); }
        Ok(pcm)
    }));
    match r {
        Ok(Ok(v)) => {
            let mut b = v.into_boxed_slice();
            *n = b.len(); *out = b.as_mut_ptr(); std::mem::forget(b); true
        }
        Ok(Err(e)) => { set_err(e); false }
        Err(_) => { set_err("panic in pq_say"); false }
    }
}

/// 3.24: as pq_say; with `on` it goes on from the phrase said before (by pq_say_on, in the same voice) instead of
/// starting afresh. `*went_on`: whether it did (the caller says an odd take again without it).
#[no_mangle]
pub unsafe extern "C" fn pq_say_on(h: *mut Pq, text: *const c_char, voice: *const c_char, temperature: f32, seed: u64,
                                   on: bool, went_on: *mut bool, out: *mut *mut f32, n: *mut usize) -> bool {
    let (Some(p), Some(text), Some(voice)) = (h.as_mut(), cstr(text), cstr(voice)) else { set_err("args"); return false };
    let r = catch_unwind(AssertUnwindSafe(|| -> Result<(Vec<f32>, Said, bool), String> {
        let mut opts = SpeechOptions::default().voice(voice).temperature(temperature);
        if seed != 0 { opts.seed = Some(seed); }
        let after = p.said.as_ref().filter(|(v, _)| on && v == voice).map(|(_, s)| s);
        let (mut stream, said) = p.synth.stream_after(text, after, &opts).map_err(|e| e.to_string())?;
        let mut pcm = Vec::new();
        while let Some(chunk) = stream.next() { pcm.extend(chunk.map_err(|e| e.to_string())?); }
        drop(stream);
        let said = said.lock().map_err(|e| e.to_string())?.clone();
        Ok((pcm, said, after.is_some()))
    }));
    match r {
        Ok(Ok((v, said, went))) => {
            p.said = Some((voice.to_string(), said));
            if !went_on.is_null() { *went_on = went; }
            let mut b = v.into_boxed_slice();
            *n = b.len(); *out = b.as_mut_ptr(); std::mem::forget(b); true
        }
        Ok(Err(e)) => { p.said = None; set_err(e); false }
        Err(_) => { p.said = None; set_err("panic in pq_say_on"); false }
    }
}

#[no_mangle]
pub unsafe extern "C" fn pq_free_pcm(p: *mut f32, n: usize) {
    if !p.is_null() { drop(Box::from_raw(std::ptr::slice_from_raw_parts_mut(p, n))); }
}

#[no_mangle]
pub unsafe extern "C" fn pq_free(h: *mut Pq) { if !h.is_null() { drop(Box::from_raw(h)); } }

/// The last error on this thread.
#[no_mangle]
pub extern "C" fn pq_error() -> *const c_char { ERR.with(|e| e.borrow().as_ptr()) }
