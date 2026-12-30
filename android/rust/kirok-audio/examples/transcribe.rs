//! Measurement helper: transcribe MODEL VAD THREADS LIST -> one JSON line per 16 kHz mono 16-bit WAV named in LIST.

use std::time::Instant;

use kirok_audio::tiny::{lines, Tiny};

fn peak() -> u64 {
    let s = std::fs::read_to_string("/proc/self/status").unwrap_or_default();
    s.lines().find(|l| l.starts_with("VmHWM")).and_then(|l| l.split_whitespace().nth(1)?.parse().ok()).unwrap_or(0)
}

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let t = Tiny::load(a[1].as_ref(), a[2].as_ref(), a[3].parse().unwrap()).unwrap();
    for f in std::fs::read_to_string(&a[4]).unwrap().lines() {
        let mut d = kirok_audio::Decoder::open(std::fs::File::open(f).unwrap()).unwrap();
        let (mut x, mut b) = (Vec::new(), vec![0.0; 16_000]);
        loop {
            let n = d.read(&mut b).unwrap();
            x.extend_from_slice(&b[..n]);
            if n < b.len() {
                break;
            }
        }
        let s = Instant::now();
        let words = t.segment(&x).unwrap();
        let text: String = lines(&words).lines().map(|l| l.split_once('\t').unwrap().1).collect();
        println!(
            "{{\"file\":{:?},\"sec\":{:.2},\"ms\":{},\"peakKb\":{},\"text\":{:?}}}",
            f.rsplit('/').next().unwrap(), x.len() as f64 / 16_000.0, s.elapsed().as_millis(), peak(), text.trim(),
        );
    }
}
