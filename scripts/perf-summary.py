#!/usr/bin/env python3
"""Summarize one scripts/perf-run.sh output directory as Markdown (docs/perf/README.md defines the buckets)."""
import csv
import re
import sys
from pathlib import Path

HZ = 100  # USER_HZ on the device (getconf CLK_TCK)

# simpleperf dso buckets. "Kotlin" = ART runtime + JIT code + AOT-compiled app/framework code.
KOTLIN = re.compile(r"(libart(base|-compiler)?\.so|libart-|jit|JIT|\.odex|\.oat|\.vdex|\.art\b|base\.apk|\.dex|boot-?[\w-]*\.(oat|art|vdex)|\.jar)")
NATIVE_INFER = re.compile(r"(libsherpa|libonnxruntime)")
MEDIA = re.compile(r"(libstagefright|libmedia|libcodec2|libhidl|libhwbinder|libbinder|libaudio|libsfplugin|android\.hardware\.media)")
KERNEL = re.compile(r"kernel\.kallsyms")
RUST_DECODE = re.compile(r"libkirok_audio")


def bucket(dso: str) -> str:
    if KERNEL.search(dso):
        return "kernel"
    if NATIVE_INFER.search(dso):
        return "sherpa/onnx (native inference)"
    if RUST_DECODE.search(dso):
        return "Rust decode core (libkirok_audio)"
    if MEDIA.search(dso):
        return "media/binder libs"
    if KOTLIN.search(dso):
        return "Kotlin (ART+JIT+app/framework code)"
    return "other native (libc/libm/...)"


def parse_report(path: Path):
    rows = []
    if not path.is_file():
        return rows
    for line in path.read_text(errors="replace").splitlines():
        m = re.match(r"^\s*([\d.]+)%\s+(.+?)\s*$", line)
        if m:
            rows.append((float(m.group(1)), m.group(2)))
    return rows


def markers(out: Path):
    ev = {}
    f = out / "markers.txt"
    if not f.is_file():
        return ev, []
    lines = f.read_text(errors="replace").splitlines()
    for line in lines:
        m = re.search(r"PERF\|(\w+)\|t=(\d+)\|?(.*)$", line)
        if m:
            ev.setdefault(m.group(1), (int(m.group(2)), m.group(3)))
    ooms = [l for l in lines if "OutOfMemoryError" in l]
    return ev, ooms


def fmt_s(ms):
    if ms is None:
        return "-"
    s = ms / 1000
    return f"{int(s // 60)}m{s % 60:04.1f}s ({s:.0f}s)"


def main(out: Path):
    ev, ooms = markers(out)
    samples = list(csv.DictReader((out / "samples.tsv").open(), delimiter="\t")) if (out / "samples.tsv").is_file() else []

    def t(name):
        return ev.get(name, (None,))[0]

    start, tr_end, d0, d1 = t("job_start"), t("transcribe_end"), t("diar_start"), t("diar_end")
    end = t("job_end") or t("job_fail") or t("job_cancel")
    print(f"# perf run: {out.name}\n")
    detail = (ev.get("job_end") or ev.get("job_fail") or ev.get("job_cancel") or (0, "no end marker"))[1]
    print(f"- result: {detail}")
    if "diar_error" in ev:
        print(f"- diarization error: {ev['diar_error'][1]}")
    print(f"- OutOfMemoryError lines in logcat: {len(ooms)}")
    for extra in ("diar_skip", "pcm", "diar_info"):
        if extra in ev:
            print(f"- {extra}: {ev[extra][1]}")
    print()
    print("| metric | value |\n|---|---|")
    print(f"| total job time | {fmt_s(end - start if start and end else None)} |")
    print(f"| transcription pass | {fmt_s(tr_end - start if start and tr_end else None)} |")
    print(f"| diarization | {fmt_s(d1 - d0 if d0 and d1 else None)} |")

    def cpu(col, phase=None):
        rows = [r for r in samples if r.get(col, "").strip().isdigit()]
        if not rows:
            return None
        if phase is None:
            return (int(rows[-1][col]) - int(rows[0][col])) / HZ
        idx = [i for i, r in enumerate(rows) if r["phase"] == phase]
        if not idx:
            return None
        lo, hi = idx[0], min(idx[-1] + 1, len(rows) - 1)
        return (int(rows[hi][col]) - int(rows[lo][col])) / HZ

    for label, col in (("app process CPU", "app_ticks"), ("media.swcodec CPU", "swcodec_ticks"),
                       ("media.codec CPU", "codec_ticks"), ("c2 HAL (mediatek) CPU", "c2hal_ticks")):
        parts = []
        for ph in ("transcribe", "diar"):
            v = cpu(col, ph)
            if v is not None:
                parts.append(f"{ph} {v:.0f}s")
        tot = cpu(col)
        print(f"| {label} | {tot:.0f}s ({', '.join(parts)}) |" if tot is not None else f"| {label} | - |")

    def peak(col, phase=None):
        vals = [int(r[col]) for r in samples if r.get(col, "").strip().isdigit() and (phase is None or r["phase"] == phase)]
        return max(vals) / 1024 if vals else None

    for label, col in (("RSS max", "total_rss_kb"), ("native heap alloc max", "native_alloc_kb"),
                       ("Java heap alloc max", "java_alloc_kb"), ("Java heap size max", "java_size_kb")):
        parts = [f"{ph} {peak(col, ph):.0f}MB" for ph in ("transcribe", "diar") if peak(col, ph) is not None]
        p = peak(col)
        print(f"| {label} | {p:.0f}MB ({', '.join(parts)}) |" if p is not None else f"| {label} | - |")
    ck = re.search(r"ckptBytes=(\d+)", detail or "")
    print(f"| checkpoint bytes written | {int(ck.group(1)) / 1e6:.1f}MB |" if ck else "| checkpoint bytes written | - |")
    cf = re.search(r"ckptFile=(\d+)", detail or "")
    if cf:
        print(f"| final checkpoint file | {int(cf.group(1)) / 1e6:.2f}MB |")
    temps = [int(r["batt_temp_dc"]) for r in samples if r.get("batt_temp_dc", "").strip().isdigit()]
    if temps:
        print(f"| battery temp | {min(temps) / 10:.1f}-{max(temps) / 10:.1f}°C |")
    print()

    # Verdict numbers for the transcription pass (README.md "Decode cost").
    comm_t = parse_report(out / "sp-transcribe-comm.txt")
    dso_t = parse_report(out / "sp-transcribe-dso.txt")
    app_t = cpu("app_ticks", "transcribe")
    codec_t = sum(v for v in (cpu(c, "transcribe") for c in ("swcodec_ticks", "codec_ticks", "c2hal_ticks")) if v)
    if comm_t and dso_t and app_t:
        dec_threads = sum(p for p, n in comm_t if n.startswith("MediaCodec") or n.startswith("HwBinder") or n.startswith("CodecLooper"))
        kotlin = sum(p for p, n in dso_t if bucket(n).startswith("Kotlin"))
        rust = sum(p for p, n in dso_t if bucket(n).startswith("Rust"))
        dec_lo = app_t * (dec_threads + rust) / 100 + codec_t
        dec_hi = dec_lo + app_t * kotlin / 100
        total = app_t + codec_t
        print("## verdict numbers (transcription pass)\n")
        print("| number | value |\n|---|---|")
        print(f"| Kotlin share of app samples (ART+JIT+app/framework code) | {kotlin:.1f}% |")
        print(f"| decode threads in app (MediaCodec_loop + HwBinder) | {dec_threads:.1f}% of {app_t:.0f}s = {app_t * dec_threads / 100:.0f}s |")
        print(f"| Rust decode core (libkirok_audio) | {rust:.1f}% of {app_t:.0f}s = {app_t * rust / 100:.0f}s |")
        print(f"| app + codec processes CPU | {total:.0f}s |")
        print(f"| codec processes CPU | {codec_t:.0f}s |")
        print(f"| decode cost / transcription CPU (app + codec processes) | {100 * dec_lo / total:.1f}% "
              f"(up to {100 * dec_hi / total:.1f}% if all Kotlin samples were decode code) |")
        print()

    for ph in ("transcribe", "diar"):
        dso = parse_report(out / f"sp-{ph}-dso.txt")
        if not dso:
            continue
        b = {}
        for pct, name in dso:
            b[bucket(name)] = b.get(bucket(name), 0) + pct
        print(f"## simpleperf {ph}: share by bucket\n")
        print("| bucket | share |\n|---|---|")
        for k, v in sorted(b.items(), key=lambda kv: -kv[1]):
            print(f"| {k} | {v:.1f}% |")
        print(f"\n### {ph}: top shared objects\n")
        print("| share | dso |\n|---|---|")
        for pct, name in dso[:15]:
            print(f"| {pct:.2f}% | `{name.split('/')[-1]}` |")
        comm = parse_report(out / f"sp-{ph}-comm.txt")
        if comm:
            print(f"\n### {ph}: top threads\n")
            print("| share | thread |\n|---|---|")
            for pct, name in comm[:12]:
                print(f"| {pct:.2f}% | `{name}` |")
        print()


if __name__ == "__main__":
    main(Path(sys.argv[1]))
