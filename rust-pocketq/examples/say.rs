// Проверка на сервере: cargo run --release --example say -- <папка модели> <голос.wav 24 кГц> "<текст>" out.wav
use std::ffi::CString;
fn main() {
    let a: Vec<String> = std::env::args().collect();
    let mut r = hound::WavReader::open(&a[2]).unwrap();
    let spec = r.spec();
    let pcm: Vec<f32> = r.samples::<i16>().step_by(spec.channels as usize).map(|s| s.unwrap() as f32 / 32768.0).collect();
    unsafe {
        let t = std::time::Instant::now();
        let h = pocketq::pq_new(CString::new(a[1].clone()).unwrap().as_ptr(), 2);
        if h.is_null() { panic!("{:?}", std::ffi::CStr::from_ptr(pocketq::pq_error())); }
        let (mut rate, mut pr) = (0u32, 0u32);
        pocketq::pq_rates(h, &mut rate, &mut pr);
        println!("load {} ms, rate {rate}, prompt {pr}, voice wav {} Hz", t.elapsed().as_millis(), spec.sample_rate);
        assert!(pocketq::pq_voice(h, CString::new("v").unwrap().as_ptr(), pcm.as_ptr(), pcm.len()), "{:?}", std::ffi::CStr::from_ptr(pocketq::pq_error()));
        let t = std::time::Instant::now();
        let (mut out, mut n) = (std::ptr::null_mut(), 0usize);
        let ok = pocketq::pq_say(h, CString::new(a[3].clone()).unwrap().as_ptr(), CString::new("v").unwrap().as_ptr(), 0.3, 0, &mut out, &mut n);
        assert!(ok, "{:?}", std::ffi::CStr::from_ptr(pocketq::pq_error()));
        let s = std::slice::from_raw_parts(out, n);
        let dur = n as f32 / rate as f32;
        println!("say {} ms for {:.1} s, RTF {:.2}", t.elapsed().as_millis(), dur, t.elapsed().as_secs_f32() / dur);
        let mut w = hound::WavWriter::create(&a[4], hound::WavSpec { channels: 1, sample_rate: rate, bits_per_sample: 16, sample_format: hound::SampleFormat::Int }).unwrap();
        for &x in s { w.write_sample((x.clamp(-1.0, 1.0) * 32767.0) as i16).unwrap(); }
        w.finalize().unwrap();
        pocketq::pq_free_pcm(out, n); pocketq::pq_free(h);
    }
}
