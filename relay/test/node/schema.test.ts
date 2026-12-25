import { expect, it } from "vitest";
import { readState, render, stateOf } from "../../src/body.ts";
import { ABIS, CODES, DOMAINS, FLAVORS, isDeviceKey, KINDS, MAX_BYTES, MODELS, parse, type Report, STAGES } from "../../src/schema.ts";

/** The same numbers in every run. */
function random(seed: number) {
  const next = () => {
    seed = (seed + 0x6d2b79f5) | 0;
    let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
  const int = (min: number, max: number) => min + Math.floor(next() * (max - min + 1));
  const of = <T>(a: readonly T[]) => a[int(0, a.length - 1)]!;
  const word = (alphabet: string, min: number, max: number) => Array.from({ length: int(min, max) }, () => alphabet[int(0, alphabet.length - 1)]!).join("");
  return { int, of, word };
}

function valid(r: ReturnType<typeof random>): Report {
  const { int, of, word } = r;
  const hex = (n: number) => word("0123456789abcdef", n, n);
  const letters = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
  // Digits in short runs, as the compiler writes them.
  const name = (extra = ""): string => {
    const s = Array.from({ length: int(1, 3) }, () => word(letters + extra, 1, 12) + (int(0, 2) ? "" : word("0123456789", 1, 6))).join("$");
    // The one thing chance brings about that looks like a key. The app replaces such a name before it sends.
    return /(^|[^A-Za-z0-9_])sk-/.test(s) ? name(extra) : s;
  };
  const cls = () => of(["io.github.stopthinkingman.kirok.", "android.", "androidx.", "java.", "kotlin.", "okhttp3.", "com.k2fsa.", "com.google.", "sun."]) + name("_-");
  const kind = of(KINDS), ended = kind === "native_exit" || kind === "anr";
  return {
    schema: 1, reportId: `${hex(8)}-${hex(4)}-4${hex(3)}-${of([..."89ab"])}${hex(3)}-${hex(12)}`, kind,
    app: { versionName: `${int(0, 999)}.${int(0, 999)}.${int(0, 999)}`, versionCode: int(1, 99_999), flavor: of(FLAVORS), buildId: word("0123456789abcdef", 7, 12) },
    device: { sdk: int(33, 45), abi: of(ABIS), maker: word("abcdefghijklmnopqrstuvwxyz", 1, 20), model: `${word(letters, 1, 10)}${of(["-", " ", "_", ""])}${word("0123456789", 1, 8)}` },
    domain: of(DOMAINS), code: of(CODES),
    ...(int(0, 1) ? { httpStatus: of([100, 199, 300, 400, 503, 599]) } : {}), ...(int(0, 1) ? { engineModel: of(MODELS) } : {}),
    ...(ended ? { stage: of(STAGES), exit: { reason: int(0, 20), status: int(-1, 255) } } : {}),
    exceptions: Array.from({ length: int(0, 3) }, () => of([cls(), "other"])),
    frames: Array.from({ length: int(0, 30) }, () => ({ c: of([cls(), cls(), "other"]), m: of([name("_-"), "<init>", "<clinit>", "other"]), l: int(-2, 99_999) })),
    count: int(1, 999), day: `2031-0${int(1, 9)}-${int(10, 28)}`,
  } as Report;
}

it("refuses none of 10,000 valid reports, and reads every one back from the body of its issue", () => {
  const r = random(20261224);
  let longest = 0;
  for (let i = 0; i < 10_000; i++) {
    const report = valid(r), text = JSON.stringify(report);
    longest = Math.max(longest, text.length);
    if (parse(text) === null) throw new Error(`refused: ${text}`);
    const s = stateOf(report, "0123456789abcdef", report.day);
    // Rows without the processor are read, but never written.
    const { sdk, abi, maker, model } = report.device;
    if (Object.keys(s.devices).join() !== `${sdk} ${abi} ${maker} ${model}`) throw new Error(`a row without the processor: ${text}`);
    const body = render(s);
    if (JSON.stringify(readState(body)) !== JSON.stringify(s)) throw new Error(`not read back: ${text}`);
    // Names of the app stand in code only: outside of it there is nothing they could be a part of.
    const plain = body.replace(/```[\s\S]*?```/g, "");
    for (const x of [report.device.model, ...report.exceptions, ...report.frames.map((f) => f.c)]) if (x !== "other" && x.length > 12 && plain.includes(x)) throw new Error(`outside: ${x}`);
  }
  expect(longest).toBeLessThan(MAX_BYTES);
});

it("knows the rows of the table of devices, with the processor and from before", () => {
  for (const abi of ABIS) expect(isDeviceKey(`36 ${abi} samsung SM-X000`), abi).toBe(true);
  for (const s of ["36 samsung SM-X000", "34 xiaomi Redmi Note 9", "36 x86 other other", "36 x86_64 google sdk gphone64 x86_64"]) expect(isDeviceKey(s), s).toBe(true);
  for (const s of [
    "", "36", "36 samsung", "36 arm64-v8a", "36 arm64-v8a samsung", "36 arm64-v7a samsung SM-X000", "32 arm64-v8a samsung SM-X000", "36 arm64-v8a Samsung SM-X000",
    "36 arm64-v8a samsung <b>", "36 arm64-v8a arm64-v8a samsung SM-X000", "arm64-v8a samsung SM-X000", "36 armeabi samsung www.x.com",
  ]) expect(isDeviceKey(s), s).toBe(false);
});

it("refuses 10,000 reports with one thing wrong", () => {
  const r = random(4242);
  for (let i = 0; i < 10_000; i++) {
    const report = valid(r) as any;
    const holder = r.of([report, report.app, report.device, ...(report.exit ? [report.exit] : []), ...report.frames.slice(0, 1)]);
    const key = r.of(Object.keys(holder));
    // Half a field too many, half a value of another kind. An empty list would be fine, so there is none.
    if (r.int(0, 1)) holder[r.word("abcdefgh", 9, 12)] = 1;
    else holder[key] = r.of(["전사문", null, true, { a: 1 }, [1], 1.5, -7, "https://x.example/a.m4a", "a@b", "`", "\n", ""]);
    if (parse(JSON.stringify(report)) !== null) throw new Error(`taken: ${JSON.stringify(report)}`);
  }
});
