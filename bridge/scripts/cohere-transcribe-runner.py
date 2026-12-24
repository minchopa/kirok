#!/usr/bin/env python3
"""Production local CPU HTTP runner for Cohere Transcribe 2.0 Nano.

Exposes an OpenAI-compatible POST /v1/audio/transcriptions endpoint bound strictly
to loopback (127.0.0.1) for kirok-bridge. Designed for CPU-only hosts with tight RAM:
- Uses float32 by default (fast on AVX2 CPUs without AVX-512 BF16)
- Lazy-loads the model on demand and unloads it after idle_unload_sec (default 150s)
  with gc.collect() + glibc malloc_trim(0) so idle memory returns to the OS
- Enforces admission concurrency/queue limit BEFORE reading uploads or decoding
- Enforces upload byte cap (COHERE_MAX_UPLOAD_MB) and decoded duration/PCM cap
  (COHERE_MAX_DURATION_SEC), returning HTTP 413 on overflow
- Hardens ffmpeg invocation (-nostdin -vn -sn -dn -protocol_whitelist file and an
  audio-only -format_whitelist) and keeps only known audio container extensions
- Streams 16kHz PCM in <=35s energy-split windows and extracts features per chunk
  under a single inference lock to prevent OOM on long recordings
- Stops ffmpeg/inference promptly on client disconnect and cleans up temp files
- Normalizes/validates language codes (400 on unsupported) and falls back cleanly
  if word alignment fails so segments always match top-level text
- Supports transcript_mode ("clean" default, or "verbatim")
"""

from __future__ import annotations

import asyncio
import contextlib
import ctypes
import gc
import hmac
import ipaddress
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import wave
from typing import Any, Optional

import numpy as np
import torch
import uvicorn
from fastapi import FastAPI, File, Form, Header, HTTPException, Request, UploadFile
from transformers import AutoModelForSpeechSeq2Seq, AutoProcessor, StoppingCriteria, StoppingCriteriaList


def _env_int(name: str, default: int, minimum: int = 0) -> int:
    raw = os.environ.get(name, "").strip()
    if not raw:
        return default
    try:
        val = int(raw)
    except ValueError as exc:
        raise SystemExit(f"Invalid integer for {name}: {raw!r}") from exc
    return max(minimum, val)


MODEL_ID = os.environ.get("COHERE_MODEL_ID", "CohereLabs/cohere-transcribe-2.0-nano").strip()
DTYPE_NAME = os.environ.get("COHERE_DTYPE", "float32").strip().lower()
if DTYPE_NAME not in ("float32", "bfloat16"):
    raise SystemExit(f"Unsupported COHERE_DTYPE={DTYPE_NAME!r}; use 'float32' or 'bfloat16'")
DTYPE = torch.bfloat16 if DTYPE_NAME == "bfloat16" else torch.float32

DEFAULT_TRANSCRIPT_MODE = os.environ.get("COHERE_TRANSCRIPT_MODE", "clean").strip().lower()
if DEFAULT_TRANSCRIPT_MODE not in ("clean", "verbatim"):
    raise SystemExit(f"Unsupported COHERE_TRANSCRIPT_MODE={DEFAULT_TRANSCRIPT_MODE!r}; use 'clean' or 'verbatim'")

IDLE_UNLOAD_SEC = _env_int("COHERE_IDLE_UNLOAD_SEC", 150, minimum=0)
TORCH_THREADS = _env_int("COHERE_THREADS", 0, minimum=0)
HOST = os.environ.get("COHERE_HOST", "127.0.0.1").strip()
PORT = _env_int("COHERE_PORT", 8000, minimum=1)
API_KEY = os.environ.get("COHERE_API_KEY", "").strip()
PRELOAD = os.environ.get("COHERE_PRELOAD", "0").strip().lower() in ("1", "true", "yes")
FFMPEG_TIMEOUT_SEC = _env_int("COHERE_FFMPEG_TIMEOUT_SEC", 120, minimum=10)
MAX_UPLOAD_MB = _env_int("COHERE_MAX_UPLOAD_MB", 100, minimum=1)
MAX_UPLOAD_BYTES = MAX_UPLOAD_MB * (1 << 20)
MAX_DURATION_SEC = _env_int("COHERE_MAX_DURATION_SEC", 7200, minimum=1)
SAMPLE_RATE = 16000
MAX_PCM_BYTES = MAX_DURATION_SEC * SAMPLE_RATE * 2
MAX_INFLIGHT = _env_int("COHERE_MAX_INFLIGHT", 2, minimum=1)
SEGMENT_PAUSE_SEC = 1.5
SENTENCE_ENDINGS = (".", "?", "!", "。", "？", "！")
AUDIO_EXTENSIONS = frozenset(
    {".m4a", ".mp4", ".mp3", ".wav", ".ogg", ".opus", ".flac", ".aac", ".amr", ".3gp", ".webm", ".mka", ".wma", ".aiff"}
)
# Demuxers for real audio (and common audio-capable media) containers. Reference-carrying
# playlist/script formats such as hls, dash, concat, sdp, rtp and webm_dash_manifest are
# deliberately absent. Names are those shown by `ffmpeg -demuxers`.
FFMPEG_FORMAT_WHITELIST = ",".join(
    (
        "aac", "ac3", "ac4", "aiff", "alaw", "amr", "amrnb", "amrwb", "ape", "asf", "asf_o",
        "au", "avi", "bfstm", "brstm", "caf", "dsf", "dts", "dtshd", "eac3", "flac", "flv",
        "gsm", "hca", "ilbc", "loas", "matroska", "mlp", "mov", "mp3", "mpc", "mpc8", "mpeg",
        "mpegts", "mpegtsraw", "mulaw", "nut", "ogg", "oma", "qoa", "s16be", "s16le", "s24be",
        "s24le", "s32be", "s32le", "s8", "sox", "s337m", "spdif", "tak", "truehd", "tta",
        "u16be", "u16le", "u24be", "u24le", "u32be", "u32le", "u8", "voc", "w64", "wav",
        "wavarc", "wv", "wve",
    )
)

# Official language set supported by CohereLabs/cohere-transcribe-2.0-nano.
SUPPORTED_LANGUAGES = frozenset(
    {"ar", "de", "el", "en", "es", "fr", "it", "ja", "ko", "nl", "pl", "pt", "vi", "zh"}
)

if TORCH_THREADS > 0:
    torch.set_num_threads(TORCH_THREADS)


class ClientCancelledError(Exception):
    """Raised when the client disconnects before work completes."""


class _CancelStoppingCriteria(StoppingCriteria):
    """Abort model.generate() on the next decoder step once cancel_event is set."""

    def __init__(self, cancel_event: threading.Event) -> None:
        self._cancel_event = cancel_event

    def __call__(self, input_ids: torch.LongTensor, scores: torch.FloatTensor, **kwargs: Any) -> bool:
        return self._cancel_event.is_set()


def _validate_loopback_host(host: str) -> str:
    try:
        addr = ipaddress.ip_address(host)
    except ValueError as exc:
        raise SystemExit(f"COHERE_HOST must be a literal loopback IP (e.g. 127.0.0.1), got {host!r}") from exc
    if not addr.is_loopback:
        raise SystemExit(f"Refusing to bind non-loopback COHERE_HOST={host!r}; local loopback only")
    return str(addr)


def _find_ffmpeg() -> str:
    candidates = [
        os.environ.get("COHERE_FFMPEG_BIN", "").strip(),
        shutil.which("ffmpeg") or "",
        os.path.expanduser("~/.local/opt/ffmpeg/ffmpeg"),
        os.path.expanduser("~/.local/bin/ffmpeg"),
    ]
    for path in candidates:
        if path and os.path.isfile(path) and os.access(path, os.X_OK):
            return path
    raise RuntimeError("ffmpeg binary not found (checked COHERE_FFMPEG_BIN, PATH, ~/.local/opt/ffmpeg, ~/.local/bin)")


def _sanitize_extension(filename: Optional[str]) -> str:
    cleaned = (filename or "").replace("\x00", "")
    ext = os.path.splitext(os.path.basename(cleaned))[1].lower()
    if ext in AUDIO_EXTENSIONS:
        return ext
    return ".bin"


def normalize_language(raw: Optional[str]) -> Optional[str]:
    """Normalize language tag ('auto' -> None, 'ko-KR' -> 'ko') and validate against supported codes."""
    val = (raw or "").strip().lower()
    if not val or val == "auto":
        return None
    primary = val.replace("_", "-").split("-", 1)[0]
    if primary in SUPPORTED_LANGUAGES:
        return primary
    raise HTTPException(status_code=400, detail="unsupported language")


def _get_rss_mb() -> float:
    try:
        with open("/proc/self/status", "r", encoding="utf-8") as fh:
            for line in fh:
                if line.startswith("VmRSS:"):
                    return round(int(line.split()[1]) / 1024.0, 1)
    except OSError:
        pass
    return 0.0


def _malloc_trim() -> None:
    if sys.platform != "linux":
        return
    try:
        libc = ctypes.CDLL("libc.so.6")
        libc.malloc_trim(0)
    except Exception:
        pass


def _find_quiet_split_point(samples: np.ndarray, start_idx: int, end_idx: int, win_samples: int) -> int:
    """Locate the lowest-RMS window inside samples[start_idx:end_idx], matching CohereAsrFeatureExtractor."""
    segment = samples[start_idx:end_idx]
    if segment.shape[0] <= win_samples:
        return (start_idx + end_idx) // 2
    upper = segment.shape[0] - win_samples
    min_energy = float("inf")
    quietest = start_idx
    for offset in range(0, upper, win_samples):
        window = segment[offset : offset + win_samples]
        energy = float(np.mean(window * window))
        if energy < min_energy:
            min_energy = energy
            quietest = start_idx + offset
    return quietest


def _iter_wav_chunks(
    wav_path: str,
    max_clip_s: float = 35.0,
    overlap_s: float = 5.0,
    min_energy_window_samples: int = 1600,
):
    """Yield (chunk_float32_audio, start_sec, end_sec) sequentially without loading the whole file."""
    with wave.open(wav_path, "rb") as wav:
        rate = wav.getframerate()
        channels = wav.getnchannels()
        sampwidth = wav.getsampwidth()
        total_samples = wav.getnframes()
        if rate != SAMPLE_RATE or channels != 1 or sampwidth != 2 or total_samples <= 0:
            raise HTTPException(status_code=400, detail="invalid decoded wav format")

        chunk_size = max(1, int(round(max_clip_s * rate)))
        boundary_ctx = max(1, int(round(overlap_s * rate)))
        cursor = 0

        while cursor < total_samples:
            wav.setpos(cursor)
            to_read = min(chunk_size, total_samples - cursor)
            raw = wav.readframes(to_read)
            if not raw:
                break
            samples = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
            got = samples.shape[0]
            if got == 0:
                break

            if cursor + got >= total_samples or got <= boundary_ctx:
                split = got
            else:
                search_start = max(0, got - boundary_ctx)
                split = _find_quiet_split_point(samples, search_start, got, min_energy_window_samples)
                split = max(1, min(split, got))

            chunk = samples[:split]
            start_s = cursor / float(rate)
            end_s = (cursor + split) / float(rate)
            cursor += split
            yield chunk, start_s, end_s


class ModelManager:
    """Thread-safe lazy loader with automatic idle unloading."""

    def __init__(self, model_id: str, dtype: torch.dtype, idle_unload_sec: int) -> None:
        self.model_id = model_id
        self.dtype = dtype
        self.idle_unload_sec = idle_unload_sec

        self._lock = threading.Lock()
        self._processor: Any = None
        self._model: Any = None
        self._max_audio_clip_s: float = 35.0
        self._overlap_chunk_s: float = 5.0
        self._min_energy_win: int = 1600
        self._last_used: float = 0.0
        self._in_flight: bool = False
        self._stop_event = threading.Event()
        self._watchdog_thread: Optional[threading.Thread] = None

    def start_watchdog(self) -> None:
        if self.idle_unload_sec <= 0:
            return
        self._stop_event.clear()
        self._watchdog_thread = threading.Thread(
            target=self._watchdog_loop,
            name="cohere-idle-unload",
            daemon=True,
        )
        self._watchdog_thread.start()

    def stop_watchdog(self) -> None:
        self._stop_event.set()
        if self._watchdog_thread is not None:
            self._watchdog_thread.join(timeout=2.0)
            self._watchdog_thread = None

    def _watchdog_loop(self) -> None:
        interval = min(5.0, max(1.0, self.idle_unload_sec / 4.0))
        while not self._stop_event.wait(interval):
            self.maybe_unload_if_idle()

    def _load_locked(self) -> None:
        if self._model is not None and self._processor is not None:
            return
        t0 = time.perf_counter()
        rss_before = _get_rss_mb()
        processor = AutoProcessor.from_pretrained(self.model_id)
        model = AutoModelForSpeechSeq2Seq.from_pretrained(
            self.model_id,
            dtype=self.dtype,
            device_map="cpu",
        )
        model.eval()
        fe = processor.feature_extractor
        self._processor = processor
        self._model = model
        self._max_audio_clip_s = float(getattr(fe, "max_audio_clip_s", 35.0))
        self._overlap_chunk_s = float(getattr(fe, "overlap_chunk_second", 5.0))
        self._min_energy_win = int(getattr(fe, "min_energy_window_samples", 1600))
        self._last_used = time.monotonic()
        rss_after = _get_rss_mb()
        print(
            f"[cohere-runner] loaded {self.model_id} dtype={model.dtype} "
            f"threads={torch.get_num_threads()} clip_s={self._max_audio_clip_s:.1f} "
            f"in {time.perf_counter() - t0:.2f}s (rss {rss_before:.1f} -> {rss_after:.1f} MiB)",
            flush=True,
        )

    def _unload_locked(self, reason: str) -> None:
        if self._model is None and self._processor is None:
            return
        rss_before = _get_rss_mb()
        self._model = None
        self._processor = None
        self._last_used = 0.0
        gc.collect()
        _malloc_trim()
        rss_after = _get_rss_mb()
        print(
            f"[cohere-runner] unloaded model ({reason}) rss {rss_before:.1f} -> {rss_after:.1f} MiB",
            flush=True,
        )

    def preload(self) -> None:
        with self._lock:
            self._load_locked()

    def maybe_unload_if_idle(self) -> bool:
        if self.idle_unload_sec <= 0:
            return False
        if not self._lock.acquire(blocking=False):
            return False
        try:
            if self._model is None or self._in_flight:
                return False
            idle_for = time.monotonic() - self._last_used
            if idle_for >= self.idle_unload_sec:
                self._unload_locked(f"idle {idle_for:.1f}s >= {self.idle_unload_sec}s")
                return True
            return False
        finally:
            self._lock.release()

    def shutdown(self) -> None:
        self.stop_watchdog()
        with self._lock:
            self._unload_locked("shutdown")

    def status(self) -> dict[str, Any]:
        loaded = self._model is not None
        last_used = self._last_used
        idle_age = round(max(0.0, time.monotonic() - last_used), 1) if loaded and last_used > 0 else None
        return {
            "status": "ok",
            "model": self.model_id,
            "dtype": DTYPE_NAME,
            "loaded": loaded,
            "idle_unload_sec": self.idle_unload_sec,
            "idle_age_sec": idle_age,
            "default_transcript_mode": DEFAULT_TRANSCRIPT_MODE,
            "max_upload_mb": MAX_UPLOAD_MB,
            "max_duration_sec": MAX_DURATION_SEC,
            "max_inflight": MAX_INFLIGHT,
            "threads": torch.get_num_threads(),
            "rss_mb": _get_rss_mb(),
        }

    def transcribe_wav(
        self,
        wav_path: str,
        duration: float,
        language: Optional[str],
        transcript_mode: str,
        want_timestamps: bool,
        cancel_event: threading.Event,
    ) -> dict[str, Any]:
        while not self._lock.acquire(timeout=0.1):
            if cancel_event.is_set():
                raise ClientCancelledError()
        self._in_flight = True
        try:
            if cancel_event.is_set():
                raise ClientCancelledError()
            self._load_locked()
            processor = self._processor
            model = self._model

            all_texts: list[str] = []
            all_words: list[dict[str, Any]] = []
            all_segments: list[dict[str, Any]] = []
            chunk_count = 0

            stopping = StoppingCriteriaList([_CancelStoppingCriteria(cancel_event)])

            with torch.inference_mode():
                for chunk_audio, start_s, end_s in _iter_wav_chunks(
                    wav_path,
                    max_clip_s=self._max_audio_clip_s,
                    overlap_s=self._overlap_chunk_s,
                    min_energy_window_samples=self._min_energy_win,
                ):
                    if cancel_event.is_set():
                        raise ClientCancelledError()
                    chunk_count += 1

                    # Per-chunk feature extraction so long recordings never allocate full-file mel tensors.
                    inputs = processor.apply_transcription_request(
                        chunk_audio,
                        language=language,
                        transcript_mode=transcript_mode,
                    )
                    chunk_inputs: dict[str, torch.Tensor] = {}
                    for key, val in inputs.items():
                        if isinstance(val, torch.Tensor):
                            tensor = val.to(model.device)
                            if tensor.is_floating_point():
                                tensor = tensor.to(dtype=model.dtype)
                            chunk_inputs[key] = tensor
                    del inputs

                    chunk_words: list[dict[str, Any]] = []
                    aligned_complete = False

                    if want_timestamps:
                        outputs = model.generate(
                            **chunk_inputs,
                            return_alignment_logits=True,
                            stopping_criteria=stopping,
                        )
                        if cancel_event.is_set():
                            del outputs
                            raise ClientCancelledError()
                        chunk_text = processor.decode(outputs.sequences, skip_special_tokens=True)[0].strip()
                        if chunk_text:
                            try:
                                aligned = processor.align_word_timestamps(
                                    [chunk_text],
                                    outputs.alignment_logits,
                                    chunk_inputs["attention_mask"],
                                    language=language,
                                )
                                row = aligned[0] if isinstance(aligned, list) else aligned
                                for item in row.get("chunks", []):
                                    w_start, w_end = item["timestamp"]
                                    word_entry = {
                                        "word": item["text"],
                                        "start": round(float(w_start) + start_s, 3),
                                        "end": round(float(w_end) + start_s, 3),
                                    }
                                    chunk_words.append(word_entry)
                                unaligned = row.get("unaligned_words") or []
                                align_err = row.get("alignment_error")
                                aligned_complete = bool(chunk_words) and not unaligned and align_err is None
                                del aligned
                            except Exception as exc:
                                print(
                                    f"[cohere-runner] word alignment fallback chunk={chunk_count} err={type(exc).__name__}",
                                    flush=True,
                                )
                        del outputs
                    else:
                        outputs = model.generate(**chunk_inputs, stopping_criteria=stopping)
                        if cancel_event.is_set():
                            del outputs
                            raise ClientCancelledError()
                        chunk_text = processor.decode(outputs, skip_special_tokens=True)[0].strip()
                        del outputs

                    if chunk_text:
                        all_texts.append(chunk_text)
                        all_words.extend(
                            _chunk_word_entries(
                                chunk_words, aligned_complete, chunk_text, start_s, min(duration, end_s)
                            )
                            if want_timestamps
                            else []
                        )
                        _append_chunk_segments(
                            all_segments,
                            chunk_words=chunk_words if aligned_complete else [],
                            chunk_text=chunk_text,
                            chunk_start=chunk_words[0]["start"] if chunk_words else start_s,
                            chunk_end=chunk_words[-1]["end"] if chunk_words else min(duration, end_s),
                        )

                    del chunk_inputs
                    del chunk_audio

            if chunk_count > 1:
                gc.collect()

            return {
                "text": " ".join(all_texts),
                "language": language or "",
                "duration": round(duration, 3),
                "transcript_mode": transcript_mode,
                "words": all_words,
                "segments": all_segments,
            }
        finally:
            self._in_flight = False
            self._last_used = time.monotonic()
            self._lock.release()


def _chunk_word_entries(
    chunk_words: list[dict[str, Any]],
    aligned_complete: bool,
    chunk_text: str,
    start_s: float,
    end_s: float,
) -> list[dict[str, Any]]:
    """Words of one chunk. The app builds its transcript from words only, so a chunk whose
    alignment failed or is partial becomes one entry with the whole text instead of losing speech."""
    if aligned_complete:
        return chunk_words
    return [{"word": chunk_text, "start": round(start_s, 3), "end": round(max(start_s, end_s), 3)}]


def _append_chunk_segments(
    segments: list[dict[str, Any]],
    chunk_words: list[dict[str, Any]],
    chunk_text: str,
    chunk_start: float,
    chunk_end: float,
) -> None:
    """Group aligned words into sentence/pause segments (10ms precision), falling back to full chunk text."""
    if not chunk_words:
        segments.append(
            {
                "id": len(segments),
                "start": round(chunk_start, 3),
                "end": round(max(chunk_start, chunk_end), 3),
                "text": chunk_text,
            }
        )
        return

    buf: list[dict[str, Any]] = []
    for word in chunk_words:
        if buf and (word["start"] - buf[-1]["end"]) >= SEGMENT_PAUSE_SEC:
            segments.append(
                {
                    "id": len(segments),
                    "start": buf[0]["start"],
                    "end": buf[-1]["end"],
                    "text": " ".join(w["word"] for w in buf),
                }
            )
            buf = []
        buf.append(word)
        if word["word"].rstrip().endswith(SENTENCE_ENDINGS):
            segments.append(
                {
                    "id": len(segments),
                    "start": buf[0]["start"],
                    "end": buf[-1]["end"],
                    "text": " ".join(w["word"] for w in buf),
                }
            )
            buf = []
    if buf:
        segments.append(
            {
                "id": len(segments),
                "start": buf[0]["start"],
                "end": buf[-1]["end"],
                "text": " ".join(w["word"] for w in buf),
            }
        )


def decode_to_wav16k(
    ffmpeg_bin: str,
    src_path: str,
    dst_path: str,
    cancel_event: threading.Event,
) -> float:
    cmd = [
        ffmpeg_bin,
        "-nostdin",
        "-y",
        "-v",
        "error",
        "-protocol_whitelist",
        "file",
        "-format_whitelist",
        FFMPEG_FORMAT_WHITELIST,
        "-i",
        src_path,
        "-vn",
        "-sn",
        "-dn",
        "-t",
        str(MAX_DURATION_SEC + 1),
        "-ar",
        str(SAMPLE_RATE),
        "-ac",
        "1",
        "-c:a",
        "pcm_s16le",
        "-f",
        "wav",
        dst_path,
    ]
    proc = subprocess.Popen(
        cmd,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
    )
    deadline = time.monotonic() + FFMPEG_TIMEOUT_SEC
    try:
        while True:
            rc = proc.poll()
            if rc is not None:
                break
            if cancel_event.is_set():
                proc.kill()
                proc.wait(timeout=5)
                raise ClientCancelledError()
            if time.monotonic() >= deadline:
                proc.kill()
                proc.wait(timeout=5)
                raise HTTPException(status_code=504, detail="audio decode timed out")
            time.sleep(0.05)
    finally:
        if proc.stderr is not None:
            proc.stderr.close()

    if proc.returncode != 0:
        raise HTTPException(status_code=400, detail="audio decode failed")
    try:
        with wave.open(dst_path, "rb") as wav:
            frames = wav.getnframes()
            rate = wav.getframerate()
            sampwidth = wav.getsampwidth()
            channels = wav.getnchannels()
    except wave.Error as exc:
        raise HTTPException(status_code=400, detail="invalid decoded wav") from exc
    if frames <= 0 or rate <= 0:
        raise HTTPException(status_code=400, detail="empty audio")
    pcm_bytes = frames * sampwidth * channels
    duration = frames / float(rate)
    if duration > MAX_DURATION_SEC or pcm_bytes > MAX_PCM_BYTES:
        raise HTTPException(status_code=413, detail="audio exceeds duration or PCM limit")
    return duration


def _check_auth(authorization: Optional[str]) -> None:
    if not API_KEY:
        return
    if not authorization or not authorization.lower().startswith("bearer "):
        raise HTTPException(status_code=401, detail="unauthorized")
    token = authorization[7:].strip()
    if not hmac.compare_digest(token, API_KEY):
        raise HTTPException(status_code=401, detail="unauthorized")


manager = ModelManager(MODEL_ID, DTYPE, IDLE_UNLOAD_SEC)
FFMPEG_BIN = _find_ffmpeg()
_admission_sem = threading.BoundedSemaphore(MAX_INFLIGHT)


@contextlib.asynccontextmanager
async def _lifespan(_app: FastAPI):
    manager.start_watchdog()
    if PRELOAD:
        manager.preload()
    print(
        f"[cohere-runner] ready model={MODEL_ID} dtype={DTYPE_NAME} "
        f"default_mode={DEFAULT_TRANSCRIPT_MODE} idle_unload_sec={IDLE_UNLOAD_SEC} "
        f"max_upload_mb={MAX_UPLOAD_MB} max_duration_sec={MAX_DURATION_SEC} "
        f"max_inflight={MAX_INFLIGHT} ffmpeg={FFMPEG_BIN}",
        flush=True,
    )
    try:
        yield
    finally:
        manager.shutdown()


app = FastAPI(title="Cohere Transcribe 2.0 Nano Local CPU Runner", lifespan=_lifespan)


@app.get("/health")
def health() -> dict[str, Any]:
    return manager.status()


@app.post("/v1/audio/transcriptions")
async def transcriptions(
    request: Request,
    file: UploadFile = File(...),
    model_name: str = Form(default=MODEL_ID, alias="model"),
    language: Optional[str] = Form(default=None),
    response_format: str = Form(default="verbose_json"),
    timestamp_granularities: Optional[list[str]] = Form(default=None, alias="timestamp_granularities[]"),
    transcript_mode: Optional[str] = Form(default=None),
    authorization: Optional[str] = Header(default=None),
) -> dict[str, Any]:
    _check_auth(authorization)

    lang = normalize_language(language)
    mode = (transcript_mode or "").strip().lower() or DEFAULT_TRANSCRIPT_MODE
    if mode not in ("clean", "verbatim"):
        raise HTTPException(status_code=400, detail="transcript_mode must be clean or verbatim")

    granularities = {g.strip().lower() for g in (timestamp_granularities or []) if g and g.strip()}
    want_timestamps = (
        "word" in granularities
        or "segment" in granularities
        or (not granularities and response_format.strip().lower() == "verbose_json")
    )

    if not _admission_sem.acquire(blocking=False):
        raise HTTPException(
            status_code=429,
            detail="runner busy",
            headers={"Retry-After": "5"},
        )

    cancel_event = threading.Event()
    done_event = asyncio.Event()

    async def _watch_disconnect() -> None:
        while not done_event.is_set():
            if await request.is_disconnected():
                cancel_event.set()
                return
            try:
                await asyncio.wait_for(done_event.wait(), timeout=0.2)
            except asyncio.TimeoutError:
                continue

    watcher = asyncio.create_task(_watch_disconnect())
    t0 = time.perf_counter()
    try:
        with tempfile.TemporaryDirectory(prefix="cohere-stt-") as tmp:
            ext = _sanitize_extension(file.filename)
            raw_path = os.path.join(tmp, "input" + ext)
            wav_path = os.path.join(tmp, "audio_16k.wav")
            written = 0
            with open(raw_path, "wb") as out:
                while True:
                    if cancel_event.is_set():
                        raise ClientCancelledError()
                    chunk = await file.read(1 << 20)
                    if not chunk:
                        break
                    written += len(chunk)
                    if written > MAX_UPLOAD_BYTES:
                        raise HTTPException(status_code=413, detail="upload too large")
                    out.write(chunk)
            if written == 0:
                raise HTTPException(status_code=400, detail="empty upload")

            duration = await asyncio.to_thread(
                decode_to_wav16k, FFMPEG_BIN, raw_path, wav_path, cancel_event
            )
            # Remove compressed source immediately once decoded to save disk space.
            with contextlib.suppress(OSError):
                os.unlink(raw_path)

            result = await asyncio.to_thread(
                manager.transcribe_wav,
                wav_path,
                duration,
                lang,
                mode,
                want_timestamps,
                cancel_event,
            )

        elapsed = time.perf_counter() - t0
        rtf = (elapsed / duration) if duration > 0 else 0.0
        print(
            f"[cohere-runner] transcribed dur={duration:.2f}s elapsed={elapsed:.2f}s "
            f"rtf={rtf:.3f} mode={mode} words={len(result['words'])} segments={len(result['segments'])} "
            f"rss={_get_rss_mb():.1f}MiB",
            flush=True,
        )
        return result
    except ClientCancelledError:
        print("[cohere-runner] request cancelled by client; cleaned up temp files", flush=True)
        raise HTTPException(status_code=499, detail="client closed request")
    finally:
        done_event.set()
        cancel_event.set()
        watcher.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await watcher
        with contextlib.suppress(Exception):
            await file.close()
        _admission_sem.release()


def main() -> None:
    bind_host = _validate_loopback_host(HOST)
    uvicorn.run(
        app,
        host=bind_host,
        port=PORT,
        log_level=os.environ.get("COHERE_LOG_LEVEL", "warning").strip().lower() or "warning",
        access_log=False,
    )


if __name__ == "__main__":
    main()
