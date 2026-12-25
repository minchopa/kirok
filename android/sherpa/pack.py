"""pack.py OFFICIAL.aar DIR_WITH_ABIS OUT.aar: the official AAR with its libraries replaced by ours, byte for byte repeatable."""
import sys
import zipfile
from pathlib import Path

official, libs, out = sys.argv[1], Path(sys.argv[2]), sys.argv[3]
entries = {}
with zipfile.ZipFile(official) as z:
    for name in z.namelist():
        if not name.startswith("jni/") and not name.endswith("/"):
            entries[name] = z.read(name)
for abi in ("arm64-v8a", "armeabi-v7a"):
    entries[f"jni/{abi}/libsherpa-onnx-jni.so"] = (libs / abi / "libsherpa-onnx-jni.so").read_bytes()
with zipfile.ZipFile(out, "w") as z:
    for name in sorted(entries):
        info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_DEFLATED
        info.external_attr = 0o644 << 16
        z.writestr(info, entries[name])
