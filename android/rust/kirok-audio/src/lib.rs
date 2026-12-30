//! Kirok decode core: one audio file in, 16 kHz mono PCM out, in fixed-size chunks.
//!
//! Formats: AAC-LC in MP4/M4A, MP3, WAV (PCM) and FLAC, via symphonia (MPL-2.0). Everything else, and AAC
//! profiles other than LC (HE-AAC v1/v2 would decode only their core band here), is rejected by [probe] so the
//! app falls back to MediaCodec.
//!
//! Samples follow the app's MediaCodec path exactly from the decoder output on: decoded audio is quantized to
//! int16, resampled by the same integer algorithm as `MonoResampler.kt` (pinned by the tests below), and handed
//! out as `i16 / 32768.0`.

use std::fs::File;
use std::io::{Seek, SeekFrom};

use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{self, CodecType, DecoderOptions};
use symphonia::core::errors::Error as SymError;
use symphonia::core::formats::{FormatOptions, FormatReader};
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;

#[cfg(target_os = "android")]
mod jni_api;
#[cfg(all(target_os = "android", target_pointer_width = "64"))]
mod jni_tiny;
mod mp4;
#[cfg(target_pointer_width = "64")]
pub mod tiny;

pub const OUT_RATE: u32 = 16_000;

#[derive(Debug)]
pub enum Error {
    Unsupported(String),
    Decode(String),
}

impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Error::Unsupported(s) => write!(f, "unsupported: {s}"),
            Error::Decode(s) => write!(f, "decode: {s}"),
        }
    }
}

impl From<SymError> for Error {
    fn from(e: SymError) -> Self {
        match e {
            SymError::Unsupported(s) => Error::Unsupported(s.to_string()),
            other => Error::Decode(other.to_string()),
        }
    }
}

const PCM_CODECS: &[CodecType] = &[
    codecs::CODEC_TYPE_PCM_S16LE, codecs::CODEC_TYPE_PCM_S16BE, codecs::CODEC_TYPE_PCM_S24LE,
    codecs::CODEC_TYPE_PCM_S24BE, codecs::CODEC_TYPE_PCM_S32LE, codecs::CODEC_TYPE_PCM_S32BE,
    codecs::CODEC_TYPE_PCM_U8, codecs::CODEC_TYPE_PCM_S8, codecs::CODEC_TYPE_PCM_F32LE,
    codecs::CODEC_TYPE_PCM_F32BE, codecs::CODEC_TYPE_PCM_F64LE, codecs::CODEC_TYPE_PCM_F64BE,
];

/// AAC AudioSpecificConfig: (audio object type, sampling frequency, SBR signalled by a backward-compatible sync
/// extension). The extension (0x2b7, extension object type 5, sbrPresentFlag) follows the GASpecificConfig and is
/// only looked for after an LC config without a program config element.
fn parse_asc(asc: &[u8]) -> Option<(u32, u32, bool)> {
    const RATES: [u32; 13] = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350];
    let mut bits = asc.iter().flat_map(|b| (0..8).rev().map(move |i| ((b >> i) & 1) as u32));
    let mut take = |n: u32| -> Option<u32> { (0..n).try_fold(0u32, |acc, _| bits.next().map(|b| (acc << 1) | b)) };
    let mut aot = take(5)?;
    if aot == 31 {
        aot = 32 + take(6)?;
    }
    let idx = take(4)?;
    let rate = if idx == 15 { take(24)? } else { *RATES.get(idx as usize)? };
    let mut sbr = false;
    if aot == 2 {
        // channelConfiguration, then GASpecificConfig: frameLengthFlag, dependsOnCoreCoder, extensionFlag.
        if let (Some(ch), Some(_), Some(core), Some(ext)) = (take(4), take(1), take(1), take(1)) {
            if ch != 0 && core == 0 && ext == 0 && take(11) == Some(0x2b7) && take(5) == Some(5) {
                sbr = take(1) == Some(1);
            }
        }
    }
    Some((aot, rate, sbr))
}

/// Why a stream cannot be decoded here, or None when it can.
fn reject_reason(params: &codecs::CodecParameters) -> Option<String> {
    let c = params.codec;
    if c == codecs::CODEC_TYPE_MP3 || c == codecs::CODEC_TYPE_FLAC || PCM_CODECS.contains(&c) {
        return None;
    }
    if c != codecs::CODEC_TYPE_AAC {
        return Some(format!("codec {c}"));
    }
    let Some((aot, _rate, sbr)) = params.extra_data.as_deref().and_then(parse_asc) else {
        return Some("aac without AudioSpecificConfig".into());
    };
    if aot != 2 {
        // 5 = SBR (HE-AAC), 29 = PS (HE-AAC v2), anything else is not LC.
        return Some(format!("aac object type {aot}"));
    }
    if sbr {
        return Some("aac-lc with SBR sync extension".into());
    }
    // Implicitly signalled HE-AAC looks like plain AAC-LC here at its core rate; the app checks the platform
    // decoder's output rate for AAC before using this core (AudioStreamDecoder), so that case goes to MediaCodec.
    None
}

fn open_format(file: File) -> Result<Box<dyn FormatReader>, Error> {
    let mss = MediaSourceStream::new(Box::new(file), Default::default());
    let opts = FormatOptions { enable_gapless: true, ..Default::default() };
    let probed = symphonia::default::get_probe()
        .format(&Hint::new(), mss, &opts, &MetadataOptions::default())
        .map_err(|e| Error::Unsupported(e.to_string()))?;
    Ok(probed.format)
}

fn audio_track(format: &dyn FormatReader) -> Result<(u32, codecs::CodecParameters), Error> {
    let t = format
        .tracks()
        .iter()
        .find(|t| t.codec_params.codec != codecs::CODEC_TYPE_NULL)
        .ok_or_else(|| Error::Unsupported("no audio track".into()))?;
    Ok((t.id, t.codec_params.clone()))
}

/// Ok(()) when [Decoder::open] would accept this file. Rewinds the file before reading.
pub fn probe(mut file: File) -> Result<(), Error> {
    file.seek(SeekFrom::Start(0)).map_err(|e| Error::Unsupported(e.to_string()))?;
    let format = open_format(file)?;
    let (_, params) = audio_track(format.as_ref())?;
    match reject_reason(&params) {
        Some(r) => Err(Error::Unsupported(r)),
        None => Ok(()),
    }
}

/// Same integer algorithm as `MonoResampler.kt`: integrate each 16 kHz output interval, keep fractional frames
/// across calls, average channels, drop a trailing partial frame of a call.
pub struct Resampler {
    rate: u32,
    channels: usize,
    phase: i64,
    sum: i64,
}

impl Resampler {
    pub fn new(rate: u32, channels: usize) -> Self {
        Resampler { rate, channels: channels.max(1), phase: 0, sum: 0 }
    }

    pub fn process(&mut self, input: &[i16], out: &mut Vec<i16>) {
        let ch = self.channels;
        let frames = input.len() / ch;
        if self.rate == OUT_RATE && ch == 1 && self.phase == 0 {
            out.extend_from_slice(&input[..frames]);
            return;
        }
        let rate = self.rate as i64;
        let (mut phase, mut sum) = (self.phase, self.sum);
        for f in 0..frames {
            let sample: i64 = input[f * ch..f * ch + ch].iter().map(|&s| s as i64).sum();
            let mut left = OUT_RATE as i64;
            while left > 0 {
                let part = (rate - phase).min(left);
                sum += sample * part;
                phase += part;
                left -= part;
                if phase == rate {
                    // Kotlin: (sum / channels / rate).toShort() — truncating division, then a 16-bit wrap.
                    out.push((sum / ch as i64 / rate) as i16);
                    phase = 0;
                    sum = 0;
                }
            }
        }
        self.phase = phase;
        self.sum = sum;
    }
}

pub struct Decoder {
    format: Box<dyn FormatReader>,
    decoder: Box<dyn codecs::Decoder>,
    track: u32,
    resampler: Option<Resampler>,
    interleaved: Option<SampleBuffer<i16>>,
    pending: Vec<i16>,
    pos: usize,
    eof: bool,
    /// Source frames still to drop at the start (MP4 edit-list encoder delay).
    skip_frames: u64,
    pub skipped_packets: u64,
    /// Text of the last read error, for the app's log (JNI `nativeLastError`).
    pub last_error: Option<String>,
}

impl Decoder {
    pub fn open(mut file: File) -> Result<Decoder, Error> {
        let delay = mp4::sound_edit_delay(&mut file);
        file.seek(SeekFrom::Start(0)).map_err(|e| Error::Unsupported(e.to_string()))?;
        let format = open_format(file)?;
        let (track, params) = audio_track(format.as_ref())?;
        if let Some(r) = reject_reason(&params) {
            return Err(Error::Unsupported(r));
        }
        // Only the leading encoder delay, for AAC in MP4: that is what this device's MediaCodec path drops. The
        // trailing padding is kept, also like MediaCodec, so both paths give the same length.
        let skip_frames = match (params.codec == codecs::CODEC_TYPE_AAC, delay, params.sample_rate) {
            (true, Some((t, scale)), Some(rate)) => t * rate as u64 / scale as u64,
            _ => 0,
        };
        let decoder = symphonia::default::get_codecs().make(&params, &DecoderOptions::default())?;
        Ok(Decoder {
            format,
            decoder,
            track,
            resampler: None,
            interleaved: None,
            pending: Vec::new(),
            pos: 0,
            eof: false,
            skip_frames,
            skipped_packets: 0,
            last_error: None,
        })
    }

    /// Decodes the next packet of the track into `pending`. Returns false at the end of the stream.
    fn refill(&mut self) -> Result<bool, Error> {
        loop {
            let packet = match self.format.next_packet() {
                Ok(p) => p,
                Err(SymError::IoError(e)) if e.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(false),
                Err(e) => return Err(e.into()),
            };
            if packet.track_id() != self.track {
                continue;
            }
            let decoded = match self.decoder.decode(&packet) {
                Ok(d) => d,
                // A corrupt packet is an error, not a gap: the app then decodes the whole file with MediaCodec, which
                // conceals damaged frames the way the rest of the platform does.
                Err(SymError::DecodeError(e)) => {
                    self.skipped_packets += 1;
                    return Err(Error::Decode(format!("corrupt packet: {e}")));
                }
                Err(e) => return Err(e.into()),
            };
            if decoded.frames() == 0 {
                continue;
            }
            let spec = *decoded.spec();
            let need = decoded.capacity() as u64;
            let buf = match &mut self.interleaved {
                Some(b) if b.capacity() >= need as usize * spec.channels.count() => b,
                slot => slot.insert(SampleBuffer::<i16>::new(need, spec)),
            };
            buf.copy_interleaved_ref(decoded);
            let ch = spec.channels.count();
            let mut samples = buf.samples();
            if self.skip_frames > 0 {
                let drop = (self.skip_frames as usize).min(samples.len() / ch);
                samples = &samples[drop * ch..];
                self.skip_frames -= drop as u64;
            }

            let rs = self
                .resampler
                .get_or_insert_with(|| Resampler::new(spec.rate, spec.channels.count()));
            self.pending.clear();
            self.pos = 0;
            rs.process(samples, &mut self.pending);
            if !self.pending.is_empty() {
                return Ok(true);
            }
        }
    }

    /// Fills `out` with 16 kHz mono samples (`i16 / 32768`). Returns the count, which is less than `out.len()`
    /// only at the end of the stream (0 = end).
    pub fn read(&mut self, out: &mut [f32]) -> Result<usize, Error> {
        let mut n = 0;
        while n < out.len() {
            if self.pos == self.pending.len() {
                if self.eof || !self.refill()? {
                    self.eof = true;
                    break;
                }
            }
            let take = (self.pending.len() - self.pos).min(out.len() - n);
            for (o, &s) in out[n..n + take].iter_mut().zip(&self.pending[self.pos..self.pos + take]) {
                *o = s as f32 / 32768.0;
            }
            self.pos += take;
            n += take;
        }
        Ok(n)
    }

    /// Same as [read] in int16 (host tools and tests).
    pub fn read_i16(&mut self, out: &mut [i16]) -> Result<usize, Error> {
        let mut n = 0;
        while n < out.len() {
            if self.pos == self.pending.len() {
                if self.eof || !self.refill()? {
                    self.eof = true;
                    break;
                }
            }
            let take = (self.pending.len() - self.pos).min(out.len() - n);
            out[n..n + take].copy_from_slice(&self.pending[self.pos..self.pos + take]);
            self.pos += take;
            n += take;
        }
        Ok(n)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Direct transcription of the original per-sample Kotlin resampler (MonoResamplerTest's reference).
    fn reference(rate: u32, ch: usize, chunks: &[Vec<i16>]) -> Vec<i16> {
        let (mut phase, mut sum) = (0i64, 0i64);
        let mut out = Vec::new();
        for c in chunks {
            for f in 0..c.len() / ch {
                let mut s = 0i64;
                for k in 0..ch {
                    s += c[f * ch + k] as i64;
                }
                let mut left = 16000i64;
                while left > 0 {
                    let part = (rate as i64 - phase).min(left);
                    sum += s * part;
                    phase += part;
                    left -= part;
                    if phase == rate as i64 {
                        out.push((sum / ch as i64 / rate as i64) as i16);
                        phase = 0;
                        sum = 0;
                    }
                }
            }
        }
        out
    }

    fn signal(n: usize, seed: u64) -> Vec<i16> {
        let mut st = seed;
        (0..n)
            .map(|_| {
                st = st.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
                (st >> 48) as i16
            })
            .collect()
    }

    #[test]
    fn resampler_matches_reference_across_rates_channels_and_ragged_buffers() {
        for &rate in &[8000u32, 11025, 16000, 22050, 32000, 44100, 48000, 96000] {
            for &ch in &[1usize, 2, 6] {
                let sizes = [1usize, 7, 160, 1024, 2047, 4096, 3];
                let chunks: Vec<Vec<i16>> =
                    sizes.iter().enumerate().map(|(i, &n)| signal(n * ch, (rate as u64) * 31 + i as u64)).collect();
                let mut rs = Resampler::new(rate, ch);
                let mut got = Vec::new();
                for c in &chunks {
                    rs.process(c, &mut got);
                }
                assert_eq!(got, reference(rate, ch, &chunks), "rate {rate} ch {ch}");
            }
        }
    }

    #[test]
    fn trailing_partial_frame_is_dropped() {
        let mut rs = Resampler::new(16000, 2);
        let mut out = Vec::new();
        rs.process(&[100, 200, 300], &mut out);
        assert_eq!(out, vec![150]);
    }

    #[test]
    fn asc_profiles() {
        assert_eq!(parse_asc(&[0x14, 0x08]), Some((2, 16000, false))); // LC 16 kHz mono
        assert_eq!(parse_asc(&[0x12, 0x10]), Some((2, 44100, false))); // LC 44.1 kHz stereo
        assert_eq!(parse_asc(&[0x2B, 0x92, 0x08, 0x00]), Some((5, 22050, false))); // SBR, core 22.05 kHz
        assert_eq!(parse_asc(&[0xEB, 0x09, 0x88, 0x00]), Some((29, 24000, false))); // PS
        // Backward-compatible signalling: LC config, then sync extension 0x2b7, object type 5, sbrPresentFlag.
        assert_eq!(parse_asc(&[0x13, 0x08, 0x56, 0xE5, 0x98]), Some((2, 24000, true))); // 24 kHz core, 48 kHz out
        assert_eq!(parse_asc(&[0x12, 0x10, 0x56, 0xE5, 0x88]), Some((2, 44100, true)));
        assert_eq!(parse_asc(&[0x12, 0x10, 0x56, 0xE5, 0x00]), Some((2, 44100, false))); // sbrPresentFlag 0
        assert_eq!(parse_asc(&[]), None);
    }
}
