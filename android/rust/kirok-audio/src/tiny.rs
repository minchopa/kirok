//! TinyASR (Korean) on one voice segment at a time.
//!
//! The app cuts the recording into segments itself, so that a stopped job goes on where it was. The recognizer
//! sometimes gives nothing at all for a segment of plain speech, and gives all of it when the same audio starts a
//! moment earlier or later. So a stretch without words is read again, a few ways, before it counts as silence. The
//! recognizer's own voice detector hears each try first: a stretch without a voice stays empty.

use std::path::Path;

const RATE: usize = 16_000;
const LANG: &str = "ko";
/// A stretch of a segment without words that is worth another look (s).
const GAP: f32 = 2.5;
/// A whole segment shorter than this without words is let go (s).
const SHORT: f32 = 0.6;

pub struct Word {
    pub text: String,
    /// Seconds from the start of the segment.
    pub start: f32,
    /// Written without a space before it.
    pub join: bool,
}

pub struct Tiny {
    models: tinyasr::Models,
}

impl Tiny {
    pub fn load(asr: &Path, vad: &Path, threads: usize) -> Result<Tiny, String> {
        let mut models = tinyasr::Models::load_file(asr, vad)?;
        if !models.langs().contains(&LANG) {
            return Err("the model does not know Korean".into());
        }
        models.set_threads(threads);
        Ok(Tiny { models })
    }

    pub fn segment(&self, pcm: &[f32]) -> Result<Vec<Word>, String> {
        let words = self.read(pcm, 0.0)?;
        let len = pcm.len() as f32 / RATE as f32;
        if words.is_empty() {
            return if len < SHORT { Ok(Vec::new()) } else { self.again(pcm, 0.0) };
        }
        let mut out = Vec::with_capacity(words.len());
        let mut from = 0.0;
        for (w, end) in words {
            if w.start - from >= GAP {
                out.extend(self.again(cut(pcm, from, w.start), from)?);
            }
            from = end.max(from);
            out.push(w);
        }
        if len - from >= GAP {
            out.extend(self.again(cut(pcm, from, len), from)?);
        }
        Ok(out)
    }

    /// Other starts for a stretch that gave nothing; the first one with words is taken.
    fn again(&self, pcm: &[f32], at: f32) -> Result<Vec<Word>, String> {
        let lead = RATE / 2;
        let mut led = vec![0.0; lead];
        led.extend_from_slice(pcm);
        let mut words = self.read(&led, at - 0.5)?;
        if words.is_empty() && pcm.len() > RATE {
            words = self.read(&pcm[RATE / 5..], at + 0.2)?;
        }
        Ok(words.into_iter().map(|(w, _)| Word { start: w.start.max(at), ..w }).collect())
    }

    /// Words with their ends; `at` is where `pcm` starts.
    fn read(&self, pcm: &[f32], at: f32) -> Result<Vec<(Word, f32)>, String> {
        let mut t = tinyasr::Transcription::new(&self.models, LANG, tinyasr::DEFAULT_BEAM)?;
        t.push(pcm);
        t.finish();
        Ok(t.flatten().map(|w| (Word { text: w.text, start: at + w.start, join: w.join }, at + w.end)).collect())
    }
}

fn cut(pcm: &[f32], from: f32, to: f32) -> &[f32] {
    let i = ((from.max(0.0) * RATE as f32) as usize).min(pcm.len());
    let j = ((to.max(0.0) * RATE as f32) as usize).clamp(i, pcm.len());
    &pcm[i..j]
}

/// One line per piece of a word: milliseconds, tab, the piece; a piece that starts a word begins with a space.
pub fn lines(words: &[Word]) -> String {
    let mut s = String::new();
    for w in words {
        let text = w.text.replace(['\n', '\t', '\r'], " ");
        let text = text.trim();
        if text.is_empty() {
            continue;
        }
        if !s.is_empty() {
            s.push('\n');
        }
        s.push_str(&format!("{}\t{}{}", (w.start.max(0.0) * 1000.0) as i64, if w.join { "" } else { " " }, text));
    }
    s
}

#[cfg(test)]
mod tests {
    use super::*;

    fn w(text: &str, start: f32, join: bool) -> Word {
        Word { text: text.into(), start, join }
    }

    #[test]
    fn lines_keep_word_starts_and_times() {
        assert_eq!(lines(&[w("바", -0.1, false), w("울", 0.56, true), w("자\n신", 0.88, false), w(" ", 1.0, false)]), "0\t 바\n560\t울\n880\t 자 신");
        assert_eq!(lines(&[]), "");
    }

    #[test]
    fn cut_stays_inside() {
        let x = vec![0.0; RATE];
        assert_eq!(cut(&x, 0.5, 9.0).len(), RATE / 2);
        assert_eq!(cut(&x, 2.0, 1.0).len(), 0);
        assert_eq!(cut(&x, -1.0, 0.25).len(), RATE / 4);
    }

    #[test]
    fn a_broken_model_is_an_error() {
        let d = std::env::temp_dir().join(format!("kirok-tiny-{}", std::process::id()));
        std::fs::create_dir_all(&d).unwrap();
        let p = d.join("m");
        for bytes in [&b""[..], b"TZF7", &[0xffu8; 4096]] {
            std::fs::write(&p, bytes).unwrap();
            assert!(Tiny::load(&p, &p, 2).is_err());
        }
        assert!(Tiny::load(&d.join("none"), &p, 2).is_err());
        std::fs::remove_dir_all(&d).unwrap();
    }
}
