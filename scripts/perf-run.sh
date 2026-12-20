#!/usr/bin/env bash
# On-device transcription performance run (docs/perf/README.md).
#
# Needs the perf build type installed on the adb device (it reuses the .debug application id and keeps
# the debug app's models and files/e2e samples):
#   ./gradlew assembleGithubPerf && adb install -r app/build/outputs/apk/github/perf/app-github-perf.apk
#
# Usage: scripts/perf-run.sh <label> [name=long60.m4a] [durationMs=3605800] [diarize=true] [decoder=auto|mediacodec]
# Output: docs/perf/raw/<label>/ (samples.tsv, logcat.txt, simpleperf reports) and docs/perf/raw/<label>/summary.md
set -euo pipefail

LABEL=${1:?label}
NAME=${2:-long60.m4a}
DURATION_MS=${3:-3605800}
DIARIZE=${4:-true}
DECODER=${5:-auto}  # R1: mediacodec forces MediaCodec, auto lets the Rust core take supported files
PKG=${PKG:-io.github.stopthinkingman.kirok.debug}
TRIGGER="$PKG/io.github.stopthinkingman.kirok.perf.PerfActivity"
SP_FREQ=${SP_FREQ:-100}
TIMEOUT_S=${TIMEOUT_S:-7200}
COMPILE=${COMPILE:-speed}
ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT="$ROOT/docs/perf/raw/$LABEL"
mkdir -p "$OUT"
ADB=${ADB:-adb}
CODECS=(media.swcodec media.codec android.hardware.media.c2@1.2-mediatek)

LOGCAT_PID=""
SP_PID=""
cleanup() {
  set +e
  [[ -n "$SP_PID" ]] && { $ADB shell pkill -INT simpleperf >/dev/null 2>&1; wait "$SP_PID" 2>/dev/null; }
  [[ -n "$LOGCAT_PID" ]] && kill "$LOGCAT_PID" 2>/dev/null
  $ADB shell dumpsys battery reset
  echo "battery state reset"
}
trap cleanup EXIT

$ADB shell pm list packages | grep -q "package:$PKG\$" || { echo "$PKG not installed" >&2; exit 1; }
$ADB shell dumpsys package "$PKG" | grep -q "versionName=.*-perf" || { echo "$PKG is not the perf build" >&2; exit 1; }

# Same compile state for every run, so the ART/JIT share is comparable.
[[ "$COMPILE" != none ]] && $ADB shell cmd package compile -m "$COMPILE" -f "$PKG" >/dev/null
$ADB shell am force-stop "$PKG"
$ADB shell dumpsys battery unplug
sleep 2
$ADB logcat -G 16M >/dev/null 2>&1 || true
$ADB logcat -c
start_logcat() { $ADB logcat -v epoch >> "$OUT/logcat.txt" & LOGCAT_PID=$!; }
start_logcat

ticks() { # pid -> utime+stime in clock ticks (100/s)
  $ADB shell cat "/proc/$1/stat" 2>/dev/null | awk '{ sub(/^.*\) /, ""); print $12 + $13 }'
}
codec_pids=()
for c in "${CODECS[@]}"; do codec_pids+=("$($ADB shell pidof "$c" | tr -d '\r' | awk '{print $1}')"); done

$ADB shell am start -n "$TRIGGER" -a queue --es name "$NAME" --el durationMs "$DURATION_MS" --ez diarize "$DIARIZE" --es decoder "$DECODER" >/dev/null

# Markers come from the stream and, in case it dropped, from a dump of the KirokPerf tag.
marker() {
  grep -aq "PERF|$1|" "$OUT/logcat.txt" && return 0
  $ADB logcat -d -v epoch -s KirokPerf:I 2>/dev/null | grep -aq "PERF|$1|"
}
start_sp() { # phase
  $ADB shell simpleperf record --app "$PKG" -f "$SP_FREQ" -o "/data/local/tmp/kp-$1.data" > "$OUT/simpleperf-$1.log" 2>&1 &
  SP_PID=$!
}
stop_sp() {
  [[ -z "$SP_PID" ]] && return
  $ADB shell pkill -INT simpleperf >/dev/null 2>&1 || true
  wait "$SP_PID" 2>/dev/null || true
  SP_PID=""
}

t0=$(date +%s)
until marker job_start; do
  sleep 1
  (( $(date +%s) - t0 > 120 )) && { echo "job did not start" >&2; exit 1; }
done
APP_PID=$($ADB shell pidof "$PKG" | tr -d '\r')
echo "job started, pid=$APP_PID"
start_sp transcribe
phase=transcribe

printf 'epoch\tphase\tapp_ticks\tswcodec_ticks\tcodec_ticks\tc2hal_ticks\ttotal_rss_kb\ttotal_pss_kb\tnative_alloc_kb\tjava_alloc_kb\tjava_size_kb\tbatt_temp_dc\n' > "$OUT/samples.tsv"
sample() {
  local now app mem bt c=()
  now=$(date +%s)
  app=$(ticks "$APP_PID")
  for p in "${codec_pids[@]}"; do c+=("$(ticks "$p")"); done
  mem=$($ADB shell dumpsys meminfo "$APP_PID" 2>/dev/null | awk '
    /^ *Native Heap /{na=$(NF-1)} /^ *Dalvik Heap /{ja=$(NF-1); js=$(NF-2)}
    /TOTAL RSS:/{for(i=1;i<=NF;i++) if($i=="RSS:") rss=$(i+1)}
    /TOTAL PSS:/{for(i=1;i<=NF;i++) if($i=="PSS:" && $(i-1)=="TOTAL") pss=$(i+1)}
    END{printf "%s\t%s\t%s\t%s\t%s", rss, pss, na, ja, js}')
  bt=$($ADB shell dumpsys battery | awk '/temperature/{print $2}' | tr -d '\r')
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$now" "$phase" "$app" "${c[0]}" "${c[1]}" "${c[2]}" "$mem" "$bt" >> "$OUT/samples.tsv"
}

while true; do
  kill -0 "$LOGCAT_PID" 2>/dev/null || { echo "logcat stream restarted" >> "$OUT/notes.txt"; start_logcat; }
  sample
  if [[ "$phase" == transcribe ]] && marker transcribe_end; then
    stop_sp
    if marker diar_start || [[ "$DIARIZE" == true ]]; then start_sp diar; fi
    phase=diar
  fi
  if marker job_end || marker job_fail || marker job_cancel; then break; fi
  if ! $ADB shell pidof "$PKG" >/dev/null 2>&1; then echo "app process died" | tee "$OUT/died.txt"; break; fi
  (( $(date +%s) - t0 > TIMEOUT_S )) && { echo "timeout" | tee "$OUT/timeout.txt"; break; }
  sleep 10
done
phase=end
sample
stop_sp
sleep 2
kill "$LOGCAT_PID" 2>/dev/null || true
LOGCAT_PID=""

for ph in transcribe diar; do
  $ADB shell test -f "/data/local/tmp/kp-$ph.data" || continue
  $ADB shell simpleperf report -i "/data/local/tmp/kp-$ph.data" --sort dso > "$OUT/sp-$ph-dso.txt" 2>/dev/null || true
  $ADB shell simpleperf report -i "/data/local/tmp/kp-$ph.data" --sort comm > "$OUT/sp-$ph-comm.txt" 2>/dev/null || true
  $ADB shell simpleperf report -i "/data/local/tmp/kp-$ph.data" --sort comm,dso > "$OUT/sp-$ph-comm-dso.txt" 2>/dev/null || true
  $ADB shell simpleperf report -i "/data/local/tmp/kp-$ph.data" --sort comm,dso,symbol 2>/dev/null | head -200 > "$OUT/sp-$ph-symbol.txt" || true
  $ADB shell rm -f "/data/local/tmp/kp-$ph.data"
done

{ grep -aE "PERF\||OutOfMemoryError|FATAL EXCEPTION" "$OUT/logcat.txt"
  $ADB logcat -d -v epoch | grep -aE "PERF\||OutOfMemoryError|FATAL EXCEPTION"; } | sort -u > "$OUT/markers.txt" || true
gzip -f "$OUT/logcat.txt"
python3 "$ROOT/scripts/perf-summary.py" "$OUT" | tee "$OUT/summary.md"
