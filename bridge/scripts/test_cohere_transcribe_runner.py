#!/usr/bin/env python3
"""Regression tests for the Cohere runner's ffmpeg input handling (no ML deps needed)."""

from __future__ import annotations

import contextlib
import importlib.util
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import types
import unittest
from pathlib import Path

RUNNER_PATH = Path(__file__).with_name("cohere-transcribe-runner.py")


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
    raise unittest.SkipTest("ffmpeg is not installed")


def _make_stubs() -> dict[str, types.ModuleType]:
    numpy = types.ModuleType("numpy")
    numpy.ndarray = object

    torch = types.ModuleType("torch")
    torch.float32 = object()
    torch.bfloat16 = object()
    torch.LongTensor = torch.FloatTensor = torch.Tensor = object
    torch.set_num_threads = lambda _n: None
    torch.get_num_threads = lambda: 1
    torch.inference_mode = contextlib.nullcontext

    uvicorn = types.ModuleType("uvicorn")
    uvicorn.run = lambda *_args, **_kwargs: None

    fastapi = types.ModuleType("fastapi")

    class HTTPException(Exception):
        def __init__(self, status_code: int, detail: object = None, headers: object = None) -> None:
            super().__init__(detail)
            self.status_code = status_code
            self.detail = detail
            self.headers = headers

    class FastAPI:
        def __init__(self, *_args, **_kwargs) -> None:
            pass

        def get(self, *_args, **_kwargs):
            return lambda fn: fn

        def post(self, *_args, **_kwargs):
            return lambda fn: fn

    fastapi.FastAPI = FastAPI
    fastapi.HTTPException = HTTPException
    fastapi.File = lambda *_args, **_kwargs: None
    fastapi.Form = lambda *_args, **_kwargs: None
    fastapi.Header = lambda *_args, **_kwargs: None
    fastapi.Request = object
    fastapi.UploadFile = object

    transformers = types.ModuleType("transformers")

    class StoppingCriteria:
        pass

    transformers.AutoModelForSpeechSeq2Seq = object
    transformers.AutoProcessor = object
    transformers.StoppingCriteria = StoppingCriteria
    transformers.StoppingCriteriaList = lambda items: list(items)

    return {
        "numpy": numpy,
        "torch": torch,
        "uvicorn": uvicorn,
        "fastapi": fastapi,
        "transformers": transformers,
    }


def _load_runner() -> types.ModuleType:
    stubs = _make_stubs()
    saved = {name: sys.modules.get(name) for name in [*stubs, "cohere_runner_test_target"]}
    old_bytecode = sys.dont_write_bytecode
    sys.dont_write_bytecode = True
    try:
        sys.modules.update(stubs)
        spec = importlib.util.spec_from_file_location("cohere_runner_test_target", RUNNER_PATH)
        assert spec is not None and spec.loader is not None
        module = importlib.util.module_from_spec(spec)
        sys.modules[spec.name] = module
        spec.loader.exec_module(module)
        return module
    finally:
        sys.dont_write_bytecode = old_bytecode
        for name, old in saved.items():
            if old is None:
                sys.modules.pop(name, None)
            else:
                sys.modules[name] = old


class RunnerDecodeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.ffmpeg = _find_ffmpeg()
        cls.runner = _load_runner()
        cls.tmp = tempfile.TemporaryDirectory(prefix="runner-decode-test-")
        cls.dir = Path(cls.tmp.name)
        cls.secret = cls.dir / "secret.m4a"
        cls._generate("-c:a", "aac", "-f", "ipod", out=cls.secret)

    @classmethod
    def tearDownClass(cls) -> None:
        cls.tmp.cleanup()

    @classmethod
    def _generate(cls, *args: str, out: Path) -> None:
        cmd = [
            cls.ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
            "-f", "lavfi", "-i", "sine=frequency=440:duration=0.5",
            *args, str(out),
        ]
        subprocess.run(cmd, check=True, timeout=30)

    def _decode(self, src: Path, name: str) -> float:
        dst = self.dir / f"{name}.wav"
        dst.unlink(missing_ok=True)
        return self.runner.decode_to_wav16k(
            self.ffmpeg, str(src), str(dst), threading.Event()
        )

    def _assert_rejected(self, playlist: Path) -> None:
        with self.assertRaises(self.runner.HTTPException) as caught:
            self._decode(playlist, playlist.stem)
        self.assertEqual(caught.exception.status_code, 400)

    def test_rejects_hls_dash_and_concat_playlists(self) -> None:
        uri = self.secret.as_uri()
        hls = self.dir / "playlist.m3u8"
        hls.write_text(
            "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n"
            f"#EXTINF:1.0,\n{uri}\n#EXT-X-ENDLIST\n",
            encoding="utf-8",
        )
        dash = self.dir / "manifest.bin"
        dash.write_text(
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" '
            'profiles="urn:mpeg:dash:profile:isoff-on-demand:2011" '
            'type="static" mediaPresentationDuration="PT1S" minBufferTime="PT1S">\n'
            '  <Period id="1">\n'
            '    <AdaptationSet mimeType="audio/mp4" segmentAlignment="true">\n'
            '      <Representation id="1" bandwidth="128000">\n'
            f'        <BaseURL>{uri}</BaseURL>\n'
            '      </Representation>\n'
            '    </AdaptationSet>\n'
            '  </Period>\n'
            '</MPD>\n',
            encoding="utf-8",
        )
        hls_bin = self.dir / "playlist.bin"
        hls_bin.write_bytes(hls.read_bytes())
        concat = self.dir / "concat.bin"
        concat.write_text(
            f"ffconcat version 1.0\nfile '{self.secret.name}'\n", encoding="utf-8"
        )
        for playlist in (hls, hls_bin, dash, concat):
            with self.subTest(playlist=playlist.name):
                self._assert_rejected(playlist)

    def test_accepts_allowed_extensions_and_common_audio_by_content(self) -> None:
        cases = [
            ("m4a", ("-c:a", "aac", "-f", "ipod")),
            ("mp4", ("-c:a", "aac", "-f", "mp4")),
            ("mp3", ("-c:a", "libmp3lame", "-f", "mp3")),
            ("wav", ("-c:a", "pcm_s16le", "-f", "wav")),
            ("ogg", ("-c:a", "libvorbis", "-f", "ogg")),
            ("opus", ("-c:a", "libopus", "-f", "ogg")),
            ("flac", ("-c:a", "flac", "-f", "flac")),
            ("aac", ("-c:a", "aac", "-f", "adts")),
            ("amr", ("-c:a", "libopencore_amrnb", "-ar", "8000", "-ac", "1", "-f", "amr")),
            ("3gp", ("-c:a", "aac", "-ar", "8000", "-ac", "1", "-f", "3gp")),
            ("webm", ("-c:a", "libopus", "-f", "webm")),
            ("mka", ("-c:a", "flac", "-f", "matroska")),
            ("wma", ("-c:a", "wmav2", "-f", "asf")),
            ("aiff", ("-c:a", "pcm_s16be", "-f", "aiff")),
            ("caf", ("-c:a", "pcm_s16be", "-f", "caf")),
            ("w64", ("-c:a", "pcm_s16le", "-f", "w64")),
            ("ac3", ("-c:a", "ac3", "-ar", "48000", "-ac", "2", "-b:a", "128k", "-f", "ac3")),
            ("eac3", ("-c:a", "eac3", "-ar", "48000", "-ac", "2", "-b:a", "128k", "-f", "eac3")),
            ("mpegts", ("-c:a", "mp2", "-f", "mpegts")),
        ]
        normalized = {ext: self.runner._sanitize_extension(f"voice.{ext}") for ext, _ in cases[:14]}
        for ext, _ in cases[:14]:
            self.assertEqual(normalized[ext], f".{ext}")
        self.assertEqual(self.runner._sanitize_extension("voice.m3u8"), ".bin")
        self.assertEqual(self.runner._sanitize_extension("manifest.mpd"), ".bin")

        for ext, args in cases:
            with self.subTest(format=ext):
                original = self.dir / f"sample.{ext}"
                self._generate(*args, out=original)
                uploaded = self.dir / f"upload-{ext}.bin"
                shutil.copyfile(original, uploaded)
                duration = self._decode(uploaded, f"accepted-{ext}")
                self.assertGreater(duration, 0.0)


if __name__ == "__main__":
    unittest.main()
