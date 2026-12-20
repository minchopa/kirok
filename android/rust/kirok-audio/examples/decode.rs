//! Host tool: decode a file to raw 16 kHz mono int16 LE (stdout or a path), in the app's 1600-sample reads.
//!   cargo run --release --example decode -- in.m4a out.pcm
use std::io::Write;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let file = std::fs::File::open(&args[1]).expect("open input");
    if let Err(e) = kirok_audio::probe(file.try_clone().unwrap()) {
        eprintln!("probe: {e}");
        std::process::exit(2);
    }
    let mut dec = kirok_audio::Decoder::open(file).expect("open decoder");
    let mut out: Box<dyn Write> = match args.get(2) {
        Some(p) => Box::new(std::io::BufWriter::new(std::fs::File::create(p).expect("create output"))),
        None => Box::new(std::io::BufWriter::new(std::io::stdout())),
    };
    let t = std::time::Instant::now();
    let mut buf = [0i16; 1600];
    let mut total = 0u64;
    loop {
        let n = match dec.read_i16(&mut buf) {
            Ok(n) => n,
            Err(e) => {
                eprintln!("read error after {total} samples: {e}");
                std::process::exit(3);
            }
        };
        for s in &buf[..n] {
            out.write_all(&s.to_le_bytes()).unwrap();
        }
        total += n as u64;
        if n < buf.len() {
            break;
        }
    }
    eprintln!("samples={total} skipped_packets={} ms={}", dec.skipped_packets, t.elapsed().as_millis());
}
