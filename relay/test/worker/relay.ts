import { abortAllDurableObjects, reset, runDurableObjectAlarm, runInDurableObject } from "cloudflare:test";
import { env as bound } from "cloudflare:workers";
import { afterEach, beforeEach, expect, vi } from "vitest";
import { readState } from "../../src/body.ts";
import type { Env } from "../../src/config.ts";
import worker from "../../src/index.ts";
import type { Ledger } from "../../src/ledger.ts";
import { FakeGitHub } from "../fake-github.ts";

export const env = bound as unknown as Env & { TEST_PUBLIC_KEY: string };
export let github: FakeGitHub;
export const ledger = () => env.LEDGER.getByName("ledger");

export const SECOND = 1000, MINUTE = 60_000, HOUR = 3_600_000, DAY = 86_400_000;
/** Far ahead, so that the alarms of workerd, which go by the real clock, never run by themselves. */
export const NOON = Date.parse("2031-03-10T12:00:00Z");
export const today = () => new Date().toISOString().slice(0, 10);
export const daysAgo = (n: number) => new Date(Date.now() - n * DAY).toISOString().slice(0, 10);

export function setUp(): void {
  beforeEach(async () => {
    vi.useFakeTimers({ toFake: ["Date"], now: NOON });
    github = new FakeGitHub(env.REPORT_REPO, env.TEST_PUBLIC_KEY);
    vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
      const r = new Request(input as string, init as RequestInit);
      expect(new URL(r.url).host).toBe("github.invalid");
      expect((init as RequestInit).redirect).toBe("manual");
      return github.handle(r);
    });
    vi.spyOn(console, "warn").mockImplementation(() => {});
  });
  afterEach(async () => {
    expect(github.problems).toEqual([]);
    vi.restoreAllMocks();
    vi.useRealTimers();
    await reset();
  });
}

let sender = 0;
const address = () => `10.${(++sender >> 16) & 255}.${(sender >> 8) & 255}.${sender & 255}`;

/** Sends as a phone would. Without [ip], from an address of its own. */
export async function send(body: unknown, o: { ip?: string; headers?: Record<string, string>; env?: Partial<Env> } = {}): Promise<Response> {
  const request = new Request("https://relay.example/v1/report", {
    method: "POST",
    headers: { "Content-Type": "application/json", "CF-Connecting-IP": o.ip ?? address(), ...o.headers },
    body: typeof body === "string" || body instanceof Uint8Array ? body : JSON.stringify(body),
  });
  return worker.fetch(request as never, { ...env, ...o.env });
}

export async function take(...reports: unknown[]): Promise<void> {
  for (const r of reports) expect((await send(r)).status).toBe(202);
}

export const inside = <T>(f: (l: any, ctx: DurableObjectState) => T | Promise<T>): Promise<T> =>
  runInDurableObject(ledger() as unknown as DurableObjectStub<Ledger>, f as never) as Promise<T>;
export const rows = (sql: string): Promise<any[]> => inside((_, ctx) => ctx.storage.sql.exec(sql).toArray());
export const alarmAt = () => inside((_, ctx) => ctx.storage.getAlarm());
/** Another setting for the ledger, until it starts anew. */
export const setting = (o: Partial<Env>) => inside((l) => { l.env = { ...l.env, ...o }; });

/** Goes to the time of the alarm and runs it. */
export async function alarm(): Promise<void> {
  const at = await alarmAt();
  expect(at).not.toBeNull();
  if (at! > Date.now()) vi.setSystemTime(at!);
  await runDurableObjectAlarm(ledger());
}

/** Lets [ms] pass, with every alarm in it. */
export async function pass(ms: number): Promise<void> {
  const end = Date.now() + ms;
  for (let i = 0; ; i++) {
    const at = await alarmAt();
    if (at === null || at > end) break;
    if (i > 2000) throw new Error("the alarm does not come to rest");
    await alarm();
  }
  vi.setSystemTime(end);
}

export const issue = (n = 1) => github.issues[n - 1]!;
export const state = (n = 1) => readState(issue(n).body!)!;
export const v = (code: number) => ({ "app.versionCode": code, "app.versionName": `0.${code}.0` });
export const creates = () => github.of("POST", /\/issues$/);
export const lists = () => github.of("POST", /^\/graphql/);
/** Cuts the running alarm off, as when the machine goes away. The call never returns. */
export const die = async () => { await abortAllDurableObjects(); return new Promise<never>(() => {}); };
export const dying = () => alarm().then(() => { throw new Error("still alive"); }, () => {});
/** Lets the ledger forget its rows, as after 30 days, without the time going by for GitHub. */
export const forget = async () => { await pass(31 * DAY); expect(await rows("SELECT * FROM issues")).toEqual([]); };

