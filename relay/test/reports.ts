import vectors from "../../testdata/report-vectors.json" with { type: "json" };
import type { Report } from "../src/schema.ts";
import settings from "../wrangler.toml?raw";

interface Case { name: string; set: Record<string, unknown>; fingerprint?: string }
export const accepted = vectors.accept as unknown as Case[];
export const refused = vectors.reject as unknown as Case[];

/** The base of the vectors with [set] put in, as the file says. */
export function made(set: Record<string, unknown> = {}): Report {
  const whole = (v: unknown): unknown => {
    if (Array.isArray(v)) return v.map(whole);
    if (typeof v !== "object" || v === null) return v;
    if ("join" in v) return (v.join as string[]).join("");
    return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, whole(x)]));
  };
  const r = structuredClone(vectors.base) as Record<string, any>;
  for (const [path, value] of Object.entries(set)) {
    const keys = path.split(".");
    const last = keys.pop()!;
    const parent = keys.reduce((o, k) => o[k], r);
    if (value === null) delete parent[last];
    else parent[last] = whole(value);
  }
  return r as Report;
}

/** The lowest version that every environment still counts. */
export const LOWEST = Math.max(...[...settings.matchAll(/^MIN_VERSION_CODE = "([0-9]+)"$/gm)].map((m) => Number(m[1])));

/** The settings of the trial environment, which nobody can read from inside a Worker. */
export const STAGING = Object.fromEntries([...settings.split("[env.staging.vars]")[1]!.matchAll(/^([A-Z_]+) = "([^"]*)"$/gm)].map((m) => [m[1]!, m[2]!]));

let n = 0;
/** A report of its own, as from another phone. One that is too old gets the same 202 and is dropped, so no test is to send it unawares. */
export function report(set: Record<string, unknown> = {}): Report {
  const r = made({ reportId: `00000000-0000-4000-8000-${(++n).toString(16).padStart(12, "0")}`, ...set });
  if (!(r.app.versionCode >= LOWEST)) throw new Error(`versionCode ${r.app.versionCode} is below MIN_VERSION_CODE ${LOWEST}: the relay would drop this report`);
  return r;
}

/** Of an error like no other: the place in the app names it. */
export const unlike = (name: string, set: Record<string, unknown> = {}) =>
  report({ frames: [{ c: `io.github.stopthinkingman.kirok.${name}`, m: "m", l: 1 }], ...set });

/** In letters, because digits do not count in a fingerprint. */
export const letters = (i: number): string => String(i).replace(/[0-9]/g, (d) => "abcdefghij"[Number(d)]!);

export const ended = (reason: number, status: number, set: Record<string, unknown> = {}) => report({
  kind: "native_exit", domain: "crash", code: "native_exit", httpStatus: null, engineModel: null, exceptions: [], frames: [],
  stage: "diarize", exit: { reason, status }, ...set,
});
