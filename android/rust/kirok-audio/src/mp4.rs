//! Minimal MP4 reader for the one thing symphonia 0.5's isomp4 does not apply: the edit list's leading media time
//! (AAC encoder delay, usually 1024 or 2112 frames). Android's MediaExtractor trims it, so the decode core does the
//! same to produce the same sample positions.

use std::io::{Read, Seek, SeekFrom};

const MAX_MOOV: u64 = 64 << 20;

fn be32(b: &[u8]) -> u32 {
    u32::from_be_bytes([b[0], b[1], b[2], b[3]])
}

fn be64(b: &[u8]) -> u64 {
    u64::from_be_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]])
}

/// Child boxes of `data` as (type, payload).
fn boxes(data: &[u8]) -> Vec<([u8; 4], &[u8])> {
    let mut out = Vec::new();
    let mut p = 0usize;
    while p + 8 <= data.len() {
        let size32 = be32(&data[p..]) as u64;
        let kind = [data[p + 4], data[p + 5], data[p + 6], data[p + 7]];
        let (hdr, size) = match size32 {
            0 => (8u64, (data.len() - p) as u64),
            1 if p + 16 <= data.len() => (16u64, be64(&data[p + 8..])),
            1 => break,
            s => (8u64, s),
        };
        if size < hdr || p as u64 + size > data.len() as u64 {
            break;
        }
        out.push((kind, &data[p + hdr as usize..p + size as usize]));
        p += size as usize;
    }
    out
}

fn child<'a>(data: &'a [u8], kind: &[u8; 4]) -> Option<&'a [u8]> {
    boxes(data).into_iter().find(|(k, _)| k == kind).map(|(_, d)| d)
}

/// Reads the top-level `moov` box (bounded), leaving the file position unspecified.
fn read_moov<R: Read + Seek>(r: &mut R) -> Option<Vec<u8>> {
    let mut pos = 0u64;
    let end = r.seek(SeekFrom::End(0)).ok()?;
    let mut hdr = [0u8; 16];
    while pos + 8 <= end {
        r.seek(SeekFrom::Start(pos)).ok()?;
        r.read_exact(&mut hdr[..8]).ok()?;
        let size32 = be32(&hdr) as u64;
        let (h, size) = match size32 {
            0 => (8, end - pos),
            1 => {
                r.read_exact(&mut hdr[8..16]).ok()?;
                (16, be64(&hdr[8..]))
            }
            s => (8, s),
        };
        if size < h {
            return None;
        }
        if &hdr[4..8] == b"moov" {
            let len = size - h;
            if len > MAX_MOOV {
                return None;
            }
            let mut buf = vec![0u8; len as usize];
            r.read_exact(&mut buf).ok()?;
            return Some(buf);
        }
        pos += size;
    }
    None
}

/// Leading media time of the first sound track's edit list, as (media_time, media timescale). None when the file
/// is not MP4, has no edit list, or starts with an empty edit (only the first edit is used, like MediaExtractor's
/// encoder-delay key).
pub fn sound_edit_delay<R: Read + Seek>(r: &mut R) -> Option<(u64, u32)> {
    let moov = read_moov(r)?;
    for (kind, trak) in boxes(&moov) {
        if &kind != b"trak" {
            continue;
        }
        let mdia = child(trak, b"mdia")?;
        let hdlr = child(mdia, b"hdlr")?;
        if hdlr.len() < 12 || &hdlr[8..12] != b"soun" {
            continue;
        }
        let mdhd = child(mdia, b"mdhd")?;
        let timescale = match mdhd.first()? {
            1 if mdhd.len() >= 24 => be32(&mdhd[20..]),
            0 if mdhd.len() >= 16 => be32(&mdhd[12..]),
            _ => return None,
        };
        let elst = child(child(trak, b"edts")?, b"elst")?;
        if elst.len() < 8 || be32(&elst[4..]) == 0 {
            return None;
        }
        let media_time = match elst[0] {
            1 if elst.len() >= 8 + 20 => be64(&elst[8 + 8..]) as i64,
            0 if elst.len() >= 8 + 12 => be32(&elst[8 + 4..]) as i32 as i64,
            _ => return None,
        };
        return if media_time > 0 && timescale > 0 { Some((media_time as u64, timescale)) } else { None };
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    fn bx(kind: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        let mut v = ((payload.len() + 8) as u32).to_be_bytes().to_vec();
        v.extend_from_slice(kind);
        v.extend_from_slice(payload);
        v
    }

    fn file(handler: &[u8; 4], media_time: i32) -> Vec<u8> {
        let mut mdhd = vec![0u8; 24];
        mdhd[12..16].copy_from_slice(&16000u32.to_be_bytes());
        let mut hdlr = vec![0u8; 24];
        hdlr[8..12].copy_from_slice(handler);
        let mut elst = vec![0, 0, 0, 0, 0, 0, 0, 1];
        elst.extend_from_slice(&1000u32.to_be_bytes());
        elst.extend_from_slice(&media_time.to_be_bytes());
        elst.extend_from_slice(&[0, 1, 0, 0]);
        let mdia = bx(b"mdia", &[bx(b"mdhd", &mdhd), bx(b"hdlr", &hdlr)].concat());
        let trak = bx(b"trak", &[bx(b"edts", &bx(b"elst", &elst)), mdia].concat());
        [bx(b"ftyp", b"M4A \0\0\0\0"), bx(b"mdat", &[0u8; 32]), bx(b"moov", &trak)].concat()
    }

    #[test]
    fn reads_the_sound_track_delay() {
        assert_eq!(sound_edit_delay(&mut Cursor::new(file(b"soun", 1024))), Some((1024, 16000)));
        assert_eq!(sound_edit_delay(&mut Cursor::new(file(b"soun", -1))), None);
        assert_eq!(sound_edit_delay(&mut Cursor::new(file(b"vide", 1024))), None);
        assert_eq!(sound_edit_delay(&mut Cursor::new(b"RIFF\0\0\0\0WAVE".to_vec())), None);
    }
}
