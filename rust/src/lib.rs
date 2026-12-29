use jni::JNIEnv;
use jni::objects::{JClass, JString, JObject, JValue};
use jni::sys::{jlong, jint, jfloat, jbyteArray};

/// Multiplier for the pauses the engine adds at punctuation (settings slider).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_setPauseScale(
    _env: JNIEnv,
    _class: JClass,
    scale: jfloat,
) {
    crate::tera::set_pause_scale(scale);
}

/// Stability ↔ expressiveness: the spread of the sampler's starting noise (settings slider).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_setNoiseScale(
    _env: JNIEnv,
    _class: JClass,
    scale: jfloat,
) {
    crate::tera::set_noise_scale(scale);
}

/// A book's audio made beforehand (BookPrep) is made at 1×: the reading's pace is applied when it is
/// played — the same pitch-keeping stretch the engine uses. PCM 16-bit mono in, PCM out.
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_timeStretchPcm<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    pcm: jni::objects::JByteArray<'local>,
    rate: jfloat,
    sample_rate: jni::sys::jint,
) -> jni::sys::jbyteArray {
    let bytes = env.convert_byte_array(&pcm).unwrap_or_default();
    let x: Vec<f32> = bytes.chunks_exact(2).map(|b| i16::from_le_bytes([b[0], b[1]]) as f32 / 32768.0).collect();
    let y = crate::stretch::time_stretch(&x, rate, sample_rate.max(1) as u32);
    let mut out = Vec::with_capacity(y.len() * 2);
    for v in y {
        out.extend_from_slice(&((v.clamp(-1.0, 1.0) * 32767.0) as i16).to_le_bytes());
    }
    match env.byte_array_from_slice(&out) {
        Ok(a) => a.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Shtorm's brightness: dB added above 3 kHz (settings slider).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_setPocketBrightness(
    _env: JNIEnv,
    _class: JClass,
    value: jfloat,
) {
    crate::pocket::set_brightness(value);
}

/// Memory over speed for the models loaded from now on (settings): no CPU arena, no memory pattern.
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_nativeSetLeanMemory(
    _env: JNIEnv,
    _class: JClass,
    on: jni::sys::jboolean,
) {
    crate::helper::set_lean_memory(on != 0);
}

/// Pocket TTS: its finished speech cleaned by the speech-enhancement network (settings).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_setPocketDenoise(
    _env: JNIEnv,
    _class: JClass,
    on: jni::sys::jboolean,
) {
    crate::denoise::set_enabled(on != 0);
}

/// 1.81: Pocket's fast engine (q4k on ptts, libpocketq.so) — settings switch; Kotlin turns it on only when its files
/// are downloaded and the processor fits.
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_nativeSetPocketFast(
    _env: JNIEnv,
    _class: JClass,
    on: jni::sys::jboolean,
) {
    crate::pocketq::set_enabled(on != 0);
}

/// 3.24: «Слитное чтение» of Pocket's fast engine — each phrase goes on from the one before (settings switch).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_nativeSetPocketLinked(
    _env: JNIEnv,
    _class: JClass,
    on: jni::sys::jboolean,
) {
    crate::pocket::set_linked(on != 0);
}

/// 2.00: homographs by RUAccent (settings switch) and the folder with its files ("" — not downloaded).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_nativeSetRuAccent(
    mut env: JNIEnv,
    _class: JClass,
    on: jni::sys::jboolean,
    dir: JString,
) {
    let d: String = env.get_string(&dir).map(|s| s.into()).unwrap_or_default();
    crate::ruaccent::set(on != 0, &d);
}

/// 1.81: can Pocket's fast engine run here (the processor has dotprod/fp16 and libpocketq.so loads)? For Settings.
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_nativePocketFastSupported(
    _env: JNIEnv,
    _class: JClass,
) -> jni::sys::jboolean {
    crate::pocketq::available() as jni::sys::jboolean
}

/// Pocket TTS's quality: the flow head's steps for each frame (settings).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_setPocketSteps(
    _env: JNIEnv,
    _class: JClass,
    value: jni::sys::jint,
) {
    crate::pocket::set_decode_steps(value);
}

/// Shtorm's liveliness: the noise of each frame (settings slider).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_setPocketTemperature(
    _env: JNIEnv,
    _class: JClass,
    value: jfloat,
) {
    crate::pocket::set_temperature(value);
}

/// Малёк Ванёк's expressiveness: the pitch range around the phrase's mean (settings slider, 1.93).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_setVanyaPitchRange(
    _env: JNIEnv,
    _class: JClass,
    value: jfloat,
) {
    crate::vanya::set_pitch_range(value);
}

/// "Voice repair" for TeraTTS: voice file name → a native TeraTTS voice whose rhythm (style_dp)
/// it borrows. A Supertonic voice keeps its timbre (style_ttl) but its own style_dp makes TeraTTS's
/// duration predictor skip words (azimutspb, TeraTTS-GUI). Lines "file\tdonor path".
static VOICE_RHYTHM: once_cell::sync::Lazy<std::sync::Mutex<(String, std::collections::HashMap<String, String>)>> =
    once_cell::sync::Lazy::new(|| std::sync::Mutex::new((String::new(), std::collections::HashMap::new())));

/// TeraTTS: commas as quoted pauses («Замена запятых», on/off).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_setCommaQuotes(
    _env: JNIEnv,
    _class: JClass,
    on: jni::sys::jboolean,
) {
    crate::tera::set_comma_quotes(on != 0);
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_setVoiceRhythm(
    mut env: JNIEnv,
    _class: JClass,
    table: JString,
) {
    let Ok(s) = env.get_string(&table).map(String::from) else { return };
    if let Ok(mut g) = VOICE_RHYTHM.lock() {
        if g.0 != s {
            let map = s.lines().filter_map(|l| l.split_once('\t'))
                .map(|(f, d)| (f.to_string(), d.to_string())).collect();
            *g = (s, map);
        }
    }
}

/// [style] with the rhythm of the voice's donor, if the user chose one (TeraTTS only).
fn with_rhythm(mut style: Style, style_path: &str) -> Style {
    let name = std::path::Path::new(style_path).file_name().and_then(|n| n.to_str()).unwrap_or("");
    let donor = VOICE_RHYTHM.lock().ok().and_then(|g| g.1.get(name).cloned());
    if let Some(d) = donor {
        match cached_style(&d, || load_voice_style(&[d.clone()], false)) {
            Ok(ds) if ds.dp.shape() == style.dp.shape() => style.dp = ds.dp,
            Ok(_) => log::warn!("voice rhythm {d}: other shape"),
            Err(e) => log::warn!("voice rhythm {d}: {e:?}"),
        }
    }
    style
}

/// Pause after a paragraph, seconds (settings slider).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_setParagraphPause(
    _env: JNIEnv,
    _class: JClass,
    seconds: jfloat,
) {
    crate::tera::set_paragraph_pause(seconds);
}
use android_logger::Config;
use log::LevelFilter;
use std::time::Instant;

mod helper;
mod cores;
mod tera;
mod homo;
mod ruaccent;
mod rua2;
mod stressnet;
mod stretch;
mod pocket;
mod pocketq;
mod denoise;
mod vanya;
mod thermal;

use helper::{load_text_to_speech, load_voice_style, load_and_mix_voice_styles, TextToSpeech, Style};

/// Parsed voice files, so reading by roles does not re-parse JSON for every piece.
static STYLE_CACHE: once_cell::sync::Lazy<std::sync::Mutex<std::collections::HashMap<String, Style>>> =
    once_cell::sync::Lazy::new(|| std::sync::Mutex::new(std::collections::HashMap::new()));

fn style_cache_key(style_path: &str) -> String {
    let stamp: Vec<String> = style_path.split(';').take(2).map(|p| {
        std::fs::metadata(p).and_then(|m| m.modified()).map(|t| format!("{:?}", t)).unwrap_or_default()
    }).collect();
    format!("{}|{}", style_path, stamp.join("|"))
}

fn cached_style(style_path: &str, load: impl FnOnce() -> anyhow::Result<Style>) -> anyhow::Result<Style> {
    let key = style_cache_key(style_path);
    if let Ok(cache) = STYLE_CACHE.lock() {
        if let Some(s) = cache.get(&key) { return Ok(s.clone()); }
    }
    let s = load()?;
    if let Ok(mut cache) = STYLE_CACHE.lock() {
        if cache.len() >= 48 { cache.clear(); }
        cache.insert(key, s.clone());
    }
    Ok(s)
}
use thermal::{UnifiedThermalManager, SocClass};

use std::panic;

/// Transparent below 0.9, then a smooth knee instead of hard clipping
/// (hard clipping is what makes speech sound metallic and buzzy).
#[inline]
fn soft_limit(x: f32) -> f32 {
    const T: f32 = 0.9;
    let a = x.abs();
    if a <= T {
        x
    } else {
        x.signum() * (T + (1.0 - T) * ((a - T) / (1.0 - T)).tanh())
    }
}

struct SupertonicEngine {
    tts: TextToSpeech,
    thermal: UnifiedThermalManager,
    last_rtf: f32,
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_setFastCores(
    env: JNIEnv,
    _class: JClass,
    cores_arr: jni::objects::JIntArray,
) {
    let n = env.get_array_length(&cores_arr).unwrap_or(0) as usize;
    let mut buf = vec![0i32; n];
    if n > 0 && env.get_int_array_region(&cores_arr, 0, &mut buf).is_err() {
        buf.clear();
    }
    cores::set(buf.into_iter().filter(|c| *c >= 0).map(|c| c as usize).collect());
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_init(
    mut env: JNIEnv,
    _class: JClass,
    model_path: JString,
    _lib_path: JString, // Kept for signature compatibility
    ort_threads: jint,
    xnn_threads: jint,
) -> jlong {
    android_logger::init_once(
        Config::default().with_max_level(LevelFilter::Info),
    );

    // VULN-002 fix: don't log panic payload (may contain user text/PII)
    panic::set_hook(Box::new(|panic_info| {
        let location = panic_info.location()
            .map(|l| format!("{}:{}:{}", l.file(), l.line(), l.column()))
            .unwrap_or_else(|| "unknown location".to_string());
        log::error!("RUST PANIC at {}", location);
    }));

    let model_path: String = env.get_string(&model_path).expect("Couldn't get java string!").into();
    
    log::info!("Initializing Supertonic Engine (ORT: {}, XNN: {}) with model path: {}", ort_threads, xnn_threads, model_path);

    if !ort::init().with_name("supertonic-tts").commit() {
        log::warn!("ORT environment already initialized");
    }

    // XNNPACK only when compiled in (cargo feature) and requested (xnn_threads > 0)
    let use_xnnpack = cfg!(feature = "xnnpack") && xnn_threads > 0;
    log::info!("XNNPACK: {}", if use_xnnpack { "on" } else { "off" });
    log::info!("lean memory (no CPU arena, no memory pattern): {}", if crate::helper::lean_memory() { "on" } else { "off" });
    // ONNX Runtime's worker threads are created here and inherit this thread's CPU mask
    let pin = cores::pin_current();
    let loaded = load_text_to_speech(&model_path, false, use_xnnpack, ort_threads as usize, xnn_threads as usize);
    drop(pin);
    log::info!("fast cores: {:?}", cores::get());
    let tts = match loaded {
        Ok(t) => t,
        Err(e) => {
            log::error!("Failed to load TTS: {:?}", e);
            return 0;
        }
    };

    let thermal = UnifiedThermalManager::new();

    let engine = SupertonicEngine {
        tts,
        thermal,
        last_rtf: 1.0,
    };

    Box::into_raw(Box::new(engine)) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_synthesize(
    mut env: JNIEnv,
    instance: JObject,
    ptr: jlong,
    text: JString,
    lang: JString,
    style_path: JString,
    speed: jfloat,
    buffer_seconds: jfloat,
    steps: jint,
    gain: jfloat,
) -> jbyteArray {
    let engine = unsafe { &mut *(ptr as *mut SupertonicEngine) };
    // "fast cores only": the calling thread also works, keep it on the fast cluster
    let _pin = cores::pin_current();

    let text: String = env.get_string(&text).expect("Couldn't get java string!").into();
    let lang: String = env.get_string(&lang).expect("Couldn't get java string!").into();
    let style_path: String = env.get_string(&style_path).expect("Couldn't get java string!").into();

    engine.thermal.update(buffer_seconds, engine.last_rtf);

    // Shtorm: the voice is a recording (.wav); a TeraTTS voice file asked for is said in the
    // default Shtorm voice — Kotlin normally sends the right one
    // Малёк Ванёк: the voice file only names the voice (vanya_m1 / vanya_f1)
    let style = if engine.tts.kind == helper::ModelKind::Vanya {
        engine.tts.voice_path = style_path.split(';').next().unwrap_or("").to_string();
        Style { ttl: ndarray::Array3::zeros((1, 50, 256)), dp: ndarray::Array3::zeros((1, 8, 16)) }
    } else if engine.tts.kind == helper::ModelKind::Pocket {
        let voice = style_path.split(';').next().unwrap_or("").to_string();
        engine.tts.voice_path = if voice.ends_with(".wav") && std::path::Path::new(&voice).exists() {
            voice
        } else {
            log::warn!("Shtorm: no recording {voice}, the default voice instead");
            std::path::Path::new(&voice).parent().map(|d| d.join("ru_m5.wav").to_string_lossy().into_owned()).unwrap_or_default()
        };
        Style { ttl: ndarray::Array3::zeros((1, 50, 256)), dp: ndarray::Array3::zeros((1, 8, 16)) }
    } else if style_path.contains(';') {
        let parts: Vec<&str> = style_path.split(';').collect();
        if parts.len() == 3 {
            let p1 = parts[0];
            let p2 = parts[1];
            let alpha = parts[2].parse::<f32>().unwrap_or(0.5);
            match cached_style(&style_path, || load_and_mix_voice_styles(p1, p2, alpha)) {
                Ok(s) => s,
                Err(e) => {
                    log::error!("Failed to mix voice styles: {:?}", e);
                    return env.new_byte_array(0).unwrap().into_raw();
                }
            }
        } else {
            log::error!("Invalid mix format. Expected: path1;path2;alpha");
            return env.new_byte_array(0).unwrap().into_raw();
        }
    } else {
        match cached_style(&style_path, || load_voice_style(&[style_path.clone()], false)) {
            Ok(s) if engine.tts.kind == helper::ModelKind::Tera => with_rhythm(s, &style_path),
            Ok(s) => s,
            Err(e) => {
                log::error!("Failed to load voice style: {:?}", e);
                return env.new_byte_array(0).unwrap().into_raw();
            }
        }
    };

    let start = Instant::now();
    
    // Create a progress callback
    let mut last_progress_call = Instant::now();
    // 0.02 s silence between within-sentence chunks: just enough to mask the
    // vocoder boundary, but inaudible as a "pause" to a listener. The old
    // 0.1 s value was audible as choppy delivery on long Russian paragraphs.
    let result = engine.tts.call(&text, &lang, &style, steps as usize, speed, 0.02, |curr, total, audio_chunk| {
        // Check for cancellation
        let is_cancelled = env.call_method(&instance, "isCancelled", "()Z", &[]).unwrap().z().unwrap();
        if is_cancelled {
            return false;
        }

        // Send audio chunk if available
        if let Some(audio) = audio_chunk {
            let mut pcm_data = Vec::with_capacity(audio.len() * 2);
            for &sample in audio {
                let val = (soft_limit(sample * gain) * 32767.0) as i16;
                pcm_data.extend_from_slice(&val.to_le_bytes());
            }
            
            let output = env.new_byte_array(pcm_data.len() as i32).unwrap();
            env.set_byte_array_region(&output, 0, pcm_data.iter().map(|&b| b as i8).collect::<Vec<_>>().as_slice()).unwrap();
            
            let _ = env.call_method(
                &instance,
                "notifyAudioChunk",
                "([B)V",
                &[JValue::Object(&output)],
            );
        }

        // Only call Progress JNI every 100ms or at start/end/chunk
        if curr == 0 || curr == total || audio_chunk.is_some() || last_progress_call.elapsed().as_millis() > 100 {
            let _ = env.call_method(
                &instance,
                "notifyProgress",
                "(II)V",
                &[JValue::Int(curr as i32), JValue::Int(total as i32)],
            );
            last_progress_call = Instant::now();
        }
        true
    });

    match result {
        Ok((wav_data, duration)) => {
            let elapsed = start.elapsed().as_secs_f32();
            if duration > 0.0 {
                engine.last_rtf = duration / elapsed;
                log::info!("Inference RTF: {:.2}x ({}s audio in {}s)", engine.last_rtf, duration, elapsed);
                // where it ran: a slow phrase next to a fast one shows what the system changed
                log::info!("Inference where: {}", crate::cores::where_now());
            }

            let mut pcm_data = Vec::with_capacity(wav_data.len() * 2);
            for &sample in &wav_data {
                let val = (soft_limit(sample * gain) * 32767.0) as i16;
                pcm_data.extend_from_slice(&val.to_le_bytes());
            }

            let output = env.new_byte_array(pcm_data.len() as i32).unwrap();
            env.set_byte_array_region(&output, 0, pcm_data.iter().map(|&b| b as i8).collect::<Vec<_>>().as_slice()).unwrap();
            output.into_raw()
        }
        Err(e) => {
            log::error!("Synthesis failed: {:?}", e);
            env.new_byte_array(0).unwrap().into_raw()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_getSocClass(
    _env: JNIEnv,
    _class: JClass,
    ptr: jlong,
) -> jint {
    if ptr == 0 { return -1; }
    let engine = unsafe { &mut *(ptr as *mut SupertonicEngine) };
    match engine.thermal.get_soc_class() {
        SocClass::Flagship => 3,
        SocClass::HighEnd => 2,
        SocClass::MidRange => 1,
        SocClass::LowEnd => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_getSampleRate(
    _env: JNIEnv,
    _class: JClass,
    ptr: jlong,
) -> jint {
    if ptr == 0 { return 24000; }
    let engine = unsafe { &mut *(ptr as *mut SupertonicEngine) };
    engine.tts.sample_rate as jint
}

/// 2.07: the homographs of a whole sentence decided before it is cut into the pieces voiced one by
/// one; the text comes back with '+' before the stressed vowels (as the pieces will carry it).
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_nativeStress<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    ptr: jlong,
    text: JString<'local>,
    lang: JString<'local>,
) -> jni::sys::jstring {
    let text: String = env.get_string(&text).map(|s| s.into()).unwrap_or_default();
    let lang: String = env.get_string(&lang).map(|s| s.into()).unwrap_or_default();
    let out = if ptr == 0 { text } else {
        let engine = unsafe { &mut *(ptr as *mut SupertonicEngine) };
        engine.tts.stress_text(&text, &lang)
    };
    env.new_string(out).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

/// 3.25: the stress of words the dictionary does not have (stressnet.rs); needs no voice engine. [words]: lowercase,
/// one per line; the answer: a line for each, "сл+ово<tab>0.97", an empty one — nothing for it. null — failed.
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_nativeNetStress<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    words: JString<'local>,
) -> jni::sys::jstring {
    let words: String = env.get_string(&words).map(|s| s.into()).unwrap_or_default();
    // the voice may not have been started yet (a book's word list): ONNX Runtime is the same one
    let _ = ort::init().with_name("supertonic-tts").commit();
    let list: Vec<&str> = words.split('\n').collect();
    match stressnet::stress(&list) {
        Ok(r) => {
            let out: Vec<String> = r.iter().map(|m| m.as_ref().map_or(String::new(), |m| format!("{}\t{:.3}", m.word, m.sure))).collect();
            env.new_string(out.join("\n")).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
        }
        Err(e) => { log::warn!("stress network: {e:#}"); std::ptr::null_mut() }
    }
}

/// 2.07: a word's stress variants as a homograph ('+' marked, one per line); "" — not a homograph.
#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_nativeVariants<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    ptr: jlong,
    word: JString<'local>,
) -> jni::sys::jstring {
    let word: String = env.get_string(&word).map(|s| s.into()).unwrap_or_default();
    let out = if ptr == 0 { String::new() } else {
        let engine = unsafe { &mut *(ptr as *mut SupertonicEngine) };
        engine.tts.homograph_variants(&word.to_lowercase().replace('+', "")).join("\n")
    };
    env.new_string(out).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_reset(
    _env: JNIEnv,
    _class: JClass,
    ptr: jlong,
) {
    if ptr != 0 {
        let engine = unsafe { &mut *(ptr as *mut SupertonicEngine) };
        // Reset thermal state or other buffers if needed
        engine.last_rtf = 1.0;
        engine.tts.start_afresh();
        log::info!("Engine state reset (JNI Handshake)");
    }
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_isXnnpackEnabled(
    _env: JNIEnv,
    _class: JClass,
) -> bool {
    #[cfg(feature = "xnnpack")]
    {
        true
    }
    #[cfg(not(feature = "xnnpack"))]
    {
        false
    }
}

#[no_mangle]
pub extern "system" fn Java_com_brahmadeo_supertonic_tts_SupertonicTTS_close(
    _env: JNIEnv,
    _class: JClass,
    ptr: jlong,
) {
    if ptr != 0 {
        unsafe {
            let _ = Box::from_raw(ptr as *mut SupertonicEngine);
        }
    }
}
