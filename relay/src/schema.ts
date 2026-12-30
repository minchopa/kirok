/**
 * Error report, schema 1, as the app sends it (android/…/kirok/report/Report.kt and ReportScrub.kt). Both sides are tested
 * with testdata/report-vectors.json. Everything is a number, one of a fixed list or a checked name; anything else is refused.
 */

export const KINDS = ["crash", "native_exit", "anr", "error"] as const;
export const DOMAINS = [
  "transcribe_gemini", "transcribe_mai", "transcribe_ondevice", "transcribe_pc", "summary", "correct", "ask", "backup_drive",
  "backup_pc", "diarize", "voice", "update", "db", "crash",
] as const;
export const FLAVORS = ["github", "play"];
export const ABIS = ["arm64-v8a", "armeabi-v7a", "x86_64", "x86"];
export const STAGES = ["idle", "ondevice_stt", "diarize", "voice_embed", "audio_decode"];
export const MODELS = [
  "gemini-transcribe-1", "mai-transcribe-2.5", "sense-voice-2024-07-17", "whisper-tiny", "whisper-large-v3-turbo",
  "nemotron-3.5-asr-streaming-0.6b", "tinyasr-ko", "parakeet-tdt-0.6b-v3", "parakeet-tdt-0.6b-v2", "parakeet-unified-en-0.6b", "custom",
];
export const CODES = (
  "other wifi_wait charge_wait no_consent bridge_changed engine_not_ready too_long budget_exceeded audio_missing audio_permission " +
  "folder_hold engine_changed not_configured unsupported template_missing bad_endpoint no_space " +
  "offline auth auth_expired payment precondition rate_limited queue_full busy bad_request not_found http_4xx http_5xx " +
  "timeout bad_response body_too_large lost_response " +
  "out_of_memory interaction_failed interaction_gone empty_audio file_failed file_timeout poll_timeout " +
  "audio_too_large convert_failed converted_too_large convert_invalid invalid_audio unsupported_pcm " +
  "transcribe_disabled transcribe_busy upload_failed transcribe_failed transcribe_timeout job_missing job_failed still_running " +
  "model_unknown model_not_ready audio_decode engine_failed vad_unknown vad_missing engine_unsupported " +
  "provider_unavailable invalid_output summary_parse " +
  "backup_disabled audio_disabled backup_quota_exceeded unsupported_format suspicious_shrink length_required hash_mismatch " +
  "incomplete_body missing_objects backup_failed too_large staging export_failed corrupt secret key_lost password folder_lost " +
  "needs_reconnect quota_full no_gms auth_config auth_other session_expired file_id " +
  "failed interrupted no_model no_memory time_limit no_speakers no_audio transcript_changed has_names off cancelled " +
  "audio_open decode embed too_short inconsistent store " +
  "download_failed install_failed migration_failed uncaught native_exit anr"
).split(" ");

export type Kind = (typeof KINDS)[number];
export type Domain = (typeof DOMAINS)[number];

export interface Frame { c: string; m: string; l: number }

/** What an issue shows of the first report. */
export interface Fault {
  kind: Kind;
  app: { versionName: string; versionCode: number; flavor: string; buildId: string };
  domain: Domain;
  code: string;
  httpStatus?: number;
  engineModel?: string;
  stage?: string;
  exit?: { reason: number; status: number };
  /** The innermost cause first. */
  exceptions: string[];
  /** `l` is a position in the bytecode, not a source line. */
  frames: Frame[];
}

export interface Report extends Fault {
  schema: 1;
  reportId: string;
  device: { sdk: number; abi: string; maker: string; model: string };
  count: number;
  day: string;
}

export const MAX_BYTES = 8192;
const APP = "io.github.stopthinkingman.kirok.";
const PREFIXES = [
  APP, "android.", "androidx.", "java.", "javax.", "kotlin.", "kotlinx.", "okhttp3.", "okio.", "com.k2fsa.", "com.android.",
  "com.google.", "org.json.", "dalvik.", "libcore.", "sun.",
];

type Check = (v: unknown) => boolean;
type Fields = Record<string, Check>;

const int = (min: number, max: number): Check => (v) => Number.isInteger(v) && (v as number) >= min && (v as number) <= max;
const text = (form: RegExp, also: (s: string) => boolean = () => true): Check => (v) => typeof v === "string" && form.test(v) && also(v);
const one = (of: readonly string[]): Check => (v) => typeof v === "string" && of.includes(v);
const list = (max: number, item: Check): Check => (v) => Array.isArray(v) && v.length <= max && v.every(item);

/** An object with all of `needed`, any of `optional` and nothing else. */
export function fields(needed: Fields, optional: Fields = {}): Check {
  const all = new Map([...Object.entries(needed), ...Object.entries(optional)]);
  const must = Object.keys(needed);
  return (v) => typeof v === "object" && v !== null && !Array.isArray(v) && must.every((k) => Object.hasOwn(v, k)) &&
    Object.entries(v).every(([k, x]) => all.get(k)?.(x) === true);
}

// The last look of the app at its own report. Here it keeps the same texts out of a forged one.
const FORBIDDEN = [
  "AIza", "ghp_", "github_pat_", "ya29.", "Bearer", "://", "@", "/storage", "/data/", "/sdcard", "content:", "file:", ".ts.net", "www.",
];
const permitted = (s: string) =>
  !FORBIDDEN.some((f) => s.includes(f)) && !/\.(m4a|mp3|wav|amr|3gp|ogg)$/.test(s) && !/[0-9]{1,3}(\.[0-9]{1,3}){3}/.test(s) &&
  !/(?<![A-Za-z0-9_])sk-/.test(s);
/** Names the compiler makes do have seven digits in a row, and so do some models. */
const fewDigits = (s: string) => !/[0-9]{7}/.test(s);
const known = (s: string) => s === "other" || PREFIXES.some((p) => s.startsWith(p));

const CLASS = /^[A-Za-z0-9_.$-]{1,200}$/;
const isDevice: Fields = {
  sdk: int(33, 45),
  abi: one(ABIS),
  maker: text(/^[a-z0-9]{1,20}$/, (s) => permitted(s) && fewDigits(s)),
  model: text(/^[A-Za-z0-9 _-]{1,32}$/, (s) => permitted(s) && !/[0-9]{9}/.test(s)),
};

const FAULT: Fields = {
  kind: one(KINDS),
  app: fields({
    versionName: text(/^[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}$/),
    versionCode: int(1, 99_999),
    flavor: one(FLAVORS),
    buildId: text(/^[0-9a-f]{7,12}$/),
  }),
  domain: one(DOMAINS),
  code: one(CODES),
  exceptions: list(3, text(CLASS, (s) => known(s) && permitted(s) && fewDigits(s))),
  frames: list(30, fields({
    c: text(CLASS, (s) => known(s) && permitted(s)),
    m: text(/^[A-Za-z0-9_$<>-]{1,160}$/, permitted),
    l: int(-2, 99_999),
  })),
};
const FAULT_OPTIONAL: Fields = {
  // A 2xx is no error. The app leaves the field out then.
  httpStatus: (v) => int(100, 599)(v) && !int(200, 299)(v),
  engineModel: one(MODELS),
  stage: one(STAGES),
  exit: fields({ reason: int(0, 20), status: int(-1, 255) }),
};
const isReport = fields({
  schema: (v) => v === 1,
  reportId: text(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/),
  device: fields(isDevice),
  count: int(1, 999),
  day: text(/^[0-9]{4}-[0-9]{2}-[0-9]{2}$/),
  ...FAULT,
}, FAULT_OPTIONAL);
const isPlainFault = fields(FAULT, FAULT_OPTIONAL);

/** Only a process that ended by itself has a stage and an exit, and it has both. */
function ends(f: Fault): boolean {
  const ended = f.kind === "native_exit" || f.kind === "anr";
  return ended === (f.stage !== undefined) && ended === (f.exit !== undefined);
}

export const isFault = (v: unknown): v is Fault => isPlainFault(v) && ends(v as Fault);
/**
 * A row of the table of devices: "36 arm64-v8a samsung SM-X000". New rows always have the processor.
 * Rows without it are read only because of the issues and the ledger of the trial server, which has some from before.
 */
export const isDeviceKey = (s: string): boolean => {
  const [, sdk, name] = /^([0-9]{2}) (.+)$/.exec(s) ?? [];
  const named = (n: string) => {
    const [, maker, model] = /^([^ ]+) (.+)$/.exec(n) ?? [];
    return isDevice.maker!(maker) && isDevice.model!(model);
  };
  return name !== undefined && int(33, 45)(Number(sdk)) &&
    (named(name) || ABIS.some((abi) => name.startsWith(`${abi} `) && named(name.slice(abi.length + 1))));
};

/** The report in `body`, or null when anything about it is not schema 1 to the letter. */
export function parse(body: string): Report | null {
  let v: unknown;
  try {
    v = JSON.parse(body);
  } catch {
    return null;
  }
  if (!isReport(v) || !ends(v as Report)) return null;
  // The app writes compact JSON. A field given twice, 1.0 for 1, escapes and spaces are read as well, but never written.
  return JSON.stringify(v) === body ? (v as Report) : null;
}

/** What makes two reports the same error. */
export async function fingerprint(r: Fault): Promise<string> {
  // The compiler numbers its lambdas anew in every build.
  const numberless = (s: string) => s.replace(/[0-9]+/g, "#");
  const place = (f: Frame) => `${numberless(f.c)}#${numberless(f.m)}`;
  const first = r.exceptions[0] ?? "-";
  const own = r.frames.filter((f) => f.c.startsWith(APP));
  let s: string;
  switch (r.kind) {
    case "error":
      s = `e1|${r.domain}|${r.code}|${r.httpStatus ?? 0}|${first}|${own[0] ? place(own[0]) : "-"}`;
      break;
    case "crash":
      s = `c1|${first}|${(own.length ? own : r.frames).slice(0, 5).map(place).join("|")}`;
      break;
    default:
      s = `x1|${r.kind}|${r.stage}|${r.app.versionCode}`;
  }
  const hash = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s)));
  return Array.from(hash.subarray(0, 8), (b) => b.toString(16).padStart(2, "0")).join("");
}
