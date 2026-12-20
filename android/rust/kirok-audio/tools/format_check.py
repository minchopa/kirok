#!/usr/bin/env python3
"""R1 host check: every format the Rust core claims decodes to the same 16 kHz mono signal as ffmpeg's decoder
followed by the app's resampler; formats it must refuse are refused (probe exit code 2).

Fixtures are generated into a temporary folder with ffmpeg (two tones + noise), never stored in the repository.
Usage: tools/format_check.py [ffmpeg]   (run from the crate; builds the `decode` example first)
"""
import math
import os
import struct
import subprocess
import sys
import tempfile

FFMPEG = sys.argv[1] if len(sys.argv) > 1 else "ffmpeg"
CRATE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DECODE = os.path.join(CRATE, "target", "release", "examples", "decode")
SRC = "aevalsrc=0.3*sin(2*PI*440*t)+0.2*sin(2*PI*1270*t)+0.05*(random(0)-0.5):s={rate}:c={layout}:d=4"

# name, ffmpeg output args, rate, layout, expected: True = decoded by the Rust core, False = refused
CASES = [
    ("pcm16-mono-16k.wav", ["-c:a", "pcm_s16le"], 16000, "mono", True),
    ("pcm16-stereo-44k.wav", ["-c:a", "pcm_s16le"], 44100, "stereo", True),
    ("pcm24-stereo-48k.wav", ["-c:a", "pcm_s24le"], 48000, "stereo", True),
    ("f32-mono-22k.wav", ["-c:a", "pcm_f32le"], 22050, "mono", True),
    ("flac-stereo-44k.flac", ["-c:a", "flac"], 44100, "stereo", True),
    ("flac-mono-8k.flac", ["-c:a", "flac"], 8000, "mono", True),
    ("mp3-stereo-44k.mp3", ["-c:a", "libmp3lame", "-b:a", "128k"], 44100, "stereo", True),
    ("mp3-mono-16k.mp3", ["-c:a", "libmp3lame", "-b:a", "48k"], 16000, "mono", True),
    ("aaclc-stereo-48k.m4a", ["-c:a", "aac", "-b:a", "128k"], 48000, "stereo", True),
    ("aaclc-mono-32k.m4a", ["-c:a", "aac", "-b:a", "48k"], 32000, "mono", True),
    ("aaclc-mono-44k.m4a", ["-c:a", "aac", "-b:a", "96k"], 44100, "mono", True),
    # Low core rates decode here too; implicit SBR is caught by the app's MediaCodec output-rate check.
    ("aaclc-mono-16k.m4a", ["-c:a", "aac", "-b:a", "24k"], 16000, "mono", True),
    ("aaclc-mono-24k.m4a", ["-c:a", "aac", "-b:a", "32k"], 24000, "mono", True),
    ("aaclc-mono-8k.m4a", ["-c:a", "aac", "-b:a", "16k"], 8000, "mono", True),
    ("amrnb-8k.3gp", ["-c:a", "libopencore_amrnb", "-b:a", "12.2k"], 8000, "mono", False),
    ("opus-48k.ogg", ["-c:a", "libopus", "-b:a", "32k"], 48000, "mono", False),
    ("opus-48k.webm", ["-c:a", "libopus", "-b:a", "32k"], 48000, "mono", False),
]


def resample(samples, rate, ch):
    """Reference of MonoResampler.kt / Resampler (integer box integration)."""
    out, phase, acc = [], 0, 0
    for f in range(len(samples) // ch):
        s = sum(samples[f * ch:(f + 1) * ch])
        left = 16000
        while left > 0:
            part = min(rate - phase, left)
            acc += s * part
            phase += part
            left -= part
            if phase == rate:
                q = abs(acc) // ch // rate
                out.append(q if acc >= 0 else -q)  # truncating division, as Kotlin/Rust
                phase, acc = 0, 0
    return out


def s16(path):
    data = open(path, "rb").read()
    return list(struct.unpack("<%dh" % (len(data) // 2), data))


def main():
    subprocess.run(["cargo", "build", "--release", "--example", "decode", "-j", "3"], cwd=CRATE, check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    failed = 0
    with tempfile.TemporaryDirectory() as tmp:
        for name, args, rate, layout, expect in CASES:
            src = os.path.join(tmp, name)
            ch = 1 if layout == "mono" else 2
            subprocess.run([FFMPEG, "-v", "error", "-y", "-f", "lavfi", "-i", SRC.format(rate=rate, layout=layout),
                            "-ar", str(rate), "-ac", str(ch), *args, src], check=True)
            out = src + ".rust.pcm"
            r = subprocess.run([DECODE, src, out], capture_output=True, text=True)
            if not expect:
                ok = r.returncode == 2
                print(f"{'ok ' if ok else 'BAD'} {name}: refused={r.returncode == 2} ({r.stderr.strip()[:70]})")
                failed += not ok
                continue
            if r.returncode != 0:
                print(f"BAD {name}: {r.stderr.strip()[:120]}")
                failed += 1
                continue
            ref_raw = src + ".ref.s16"
            subprocess.run([FFMPEG, "-v", "error", "-y", "-i", src, "-f", "s16le", "-acodec", "pcm_s16le", ref_raw],
                           check=True)
            ref = resample(s16(ref_raw), rate, ch)
            got = s16(out)
            # Align (decoders may differ in priming) and compare the overlap.
            best = None
            for lag in range(-2200, 2201, 1):
                a = ref[8000 + lag:8000 + lag + 4000] if 8000 + lag >= 0 else []
                b = got[8000:12000]
                if len(a) < 4000:
                    continue
                e = sum((x - y) ** 2 for x, y in zip(a, b))
                if best is None or e < best[1]:
                    best = (lag, e)
            lag = best[0]
            n = min(len(got), len(ref) - lag) - 1000
            sig = sum(x * x for x in ref[lag + 1000:lag + n]) / max(1, n - 1000)
            err = sum((ref[lag + i] - got[i]) ** 2 for i in range(1000, n)) / max(1, n - 1000)
            snr = 10 * math.log10(sig / err) if err > 0 else float("inf")
            ok = snr > 30 and abs(len(got) - len(ref)) <= 2200
            print(f"{'ok ' if ok else 'BAD'} {name}: samples rust={len(got)} ffmpeg={len(ref)} lag={lag} snr={snr:.1f} dB")
            failed += not ok
    print("FAILED" if failed else "all passed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
