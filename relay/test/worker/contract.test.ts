import { env as bound } from "cloudflare:workers";
import { describe, expect, it, vi } from "vitest";
import type { Env } from "../../src/config.ts";
import worker from "../../src/index.ts";
import { fingerprint, parse } from "../../src/schema.ts";
import { accepted, made, refused, report } from "../reports.ts";
import { env, github, rows, send, setUp } from "./relay.ts";

setUp();

describe("the vectors shared with the app", () => {
  it.each(accepted)("takes: $name", async ({ set, fingerprint: expected }) => {
    const r = made(set);
    expect(parse(JSON.stringify(r))).toEqual(r);
    expect(await fingerprint(r)).toBe(expected);
    expect((await send(r)).status).toBe(202);
    expect(await rows("SELECT fp FROM issues")).toEqual([{ fp: expected }]);
  });

  it.each(refused)("refuses: $name", async ({ set }) => {
    const text = JSON.stringify(made(set));
    expect((await send(text)).status).toBe(text.length > 8192 ? 413 : 400);
    // Not only for its size.
    if (text.length > 8192) expect(parse(text)).not.toBeNull();
    else expect(parse(text)).toBeNull();
    expect(await rows("SELECT * FROM daily")).toEqual([]);
  });
});

describe("requests", () => {
  const lowest = Number(env.MIN_VERSION_CODE);
  const tooOld = () => made({ "app.versionCode": lowest - 1 });
  const ask = (path: string, init: RequestInit = {}, more: Partial<Env> = {}) =>
    worker.fetch(new Request(`https://relay.example${path}`, init) as never, { ...env, ...more });

  it("knows one path and one method", async () => {
    for (const path of ["/", "/v1", "/v1/report/", "/v1/reports", "/admin", "//v1/report"]) {
      expect((await ask(path, { method: "POST", body: "{}" })).status).toBe(404);
    }
    for (const method of ["GET", "HEAD", "PUT", "PATCH", "DELETE", "OPTIONS"]) {
      const r = await ask("/v1/report", { method });
      expect(r.status).toBe(405);
      expect([...r.headers.keys()].filter((k) => k.startsWith("access-control"))).toEqual([]);
    }
  });

  it("answers the same for a new, a repeated, an old and a dropped report", async () => {
    const r = report();
    const texts = [];
    for (const x of [r, r, tooOld()]) {
      const a = await send(x);
      texts.push([a.status, await a.text(), JSON.stringify([...a.headers])]);
    }
    expect(texts[0]!.slice(0, 2)).toEqual([202, '{"ok":true}']);
    expect(new Set(texts.map((t) => t.join())).size).toBe(1);
  });

  it("drops reports of versions below the lowest one", async () => {
    expect((await send(tooOld())).status).toBe(202);
    expect(await rows("SELECT * FROM daily")).toEqual([]);
    expect((await send(made({ "app.versionCode": lowest }))).status).toBe(202);
    expect(await rows("SELECT accepted FROM daily")).toEqual([{ accepted: 1 }]);
  });

  it("answers 410 before looking at anything else when switched off", async () => {
    for (const ACCEPTING of ["0", "", "true", undefined as never]) {
      expect((await send("not json", { env: { ACCEPTING }, headers: { "Content-Length": "x" } })).status).toBe(410);
    }
  });

  it("takes JSON only", async () => {
    for (const type of ["text/plain", "", "application/jsonp", "application/x-www-form-urlencoded", "multipart/form-data"]) {
      expect((await send(report(), { headers: { "Content-Type": type } })).status).toBe(400);
    }
    for (const type of ["application/json; charset=utf-8", "Application/JSON", "application/json ;x"]) {
      expect((await send(report(), { headers: { "Content-Type": type } })).status).toBe(202);
    }
  });

  it("stops instead of lifting a limit that is missing or mistyped", async () => {
    for (const MIN_VERSION_CODE of ["", "x", "-1", "1e9", "23 ", undefined as never]) {
      expect((await send(report(), { env: { MIN_VERSION_CODE } })).status).toBe(503);
    }
  });
});

describe("bodies", () => {
  const padded = (n: number) => {
    const text = JSON.stringify(report());
    return text + " ".repeat(n - text.length);
  };

  it("is stopped at 8192 bytes, whatever the header says", async () => {
    // Spaces are refused as well, so the status tells whether the size was looked at first.
    expect((await send(padded(8192))).status).toBe(400);
    expect((await send(padded(8193))).status).toBe(413);
    expect((await send("x".repeat(9 * 1024))).status).toBe(413);
    const text = JSON.stringify(report());
    expect((await send(text, { headers: { "Content-Length": "8193" } })).status).toBe(413);
    expect((await send(text, { headers: { "Content-Length": "99999999999999999999999" } })).status).toBe(413);
    for (const odd of ["-1", "1e3", "0x10", "abc", "12, 12", "1.5"]) {
      expect((await send(text, { headers: { "Content-Length": odd } })).status).toBe(400);
    }
  });

  const streamed = (body: ReadableStream) => worker.fetch(
    new Request("https://relay.example/v1/report", { method: "POST", headers: { "Content-Type": "application/json" }, body }) as never, env,
  );

  it("does not read on once there is too much", async () => {
    let given = 0;
    const endless = new ReadableStream({ pull(c) { given++; c.enqueue(new Uint8Array(1024).fill(0x20 + 1)); } });
    expect((await streamed(endless)).status).toBe(413);
    expect(given).toBeLessThan(12);
  });

  it("refuses a body that breaks off, and takes one in small pieces", async () => {
    const bytes = new TextEncoder().encode(JSON.stringify(report()));
    let i = 0;
    const broken = new ReadableStream({ pull(c) { if (i++ === 0) c.enqueue(bytes.slice(0, 100)); else c.error(new Error("gone")); } });
    expect((await streamed(broken)).status).toBe(400);
    let at = 0;
    const slow = new ReadableStream({ pull(c) { if (at < bytes.length) c.enqueue(bytes.slice(at, (at += 7))); else c.close(); } });
    expect((await streamed(slow)).status).toBe(202);
  });

  it("refuses everything but printable ASCII", async () => {
    const text = JSON.stringify(report());
    for (const odd of ["전", "é", "\u0000", "\n", "\t", "\u007f", "\ud83d\ude00"]) {
      expect((await send(text.replace("SM-X000", `SM${odd}`))).status).toBe(400);
      expect((await send(text + odd)).status).toBe(400);
    }
    expect((await send(new Uint8Array([0xef, 0xbb, 0xbf, ...new TextEncoder().encode(text)]))).status).toBe(400);
  });

  it("refuses what is not one compact report", async () => {
    const text = JSON.stringify(report());
    const odd = [
      "", " ", "{", "null", "1", '"x"', "[]", "{}", `[${text}]`, text + text, text.slice(0, -1), `${text} `, ` ${text}`,
      text.replace('"schema":1', '"schema":1.0'), text.replace('"schema":1', '"schema":1e0'), text.replace('"schema":1', '"schema": 1'),
      text.replace('"count":1', '"count":true'), text.replace("samsung", "s\\u0061msung"),
      text.replace('"stage"', '"stage"').replace("}", ',"__proto__":{}}'), text.replace('"schema":1', '"schema":1,"stage":null'),
      text.replace('"schema":1', '"schema":1,"constructor":1'), text.replace('"schema":1', '"schema":1,"toString":1'),
    ];
    for (const t of odd) expect([t.slice(0, 60), (await send(t)).status]).toEqual([t.slice(0, 60), 400]);
  });

  it("refuses a field that is given twice, first or last", async () => {
    const text = JSON.stringify(report());
    for (const [a, b] of [
      ['"count":1', '"count":1,"count":1'], ['"count":1', '"count":"a sentence","count":1'], ['"sdk":36', '"sdk":36,"sdk":35'],
      ['"schema":1', '"domain":"summary","schema":1'],
    ]) {
      expect(text).toContain(a);
      expect((await send(text.replace(a!, b!))).status).toBe(400);
    }
  });

  it("survives deep nesting", async () => {
    for (const t of ["[".repeat(8192), "[".repeat(4096) + "]".repeat(4096), '{"a":'.repeat(1600), `{"schema":${"[".repeat(4000)}${"]".repeat(4000)}}`,
      `${'{"a":'.repeat(1300)}1${"}".repeat(1300)}`]) {
      expect((await send(t)).status).toBe(400);
    }
  });
});

describe("the place of the ledger", () => {
  /** Notes what is asked of the namespace. */
  const namespace = (jurisdictionWorks: boolean) => {
    const asked: string[] = [];
    const objects = (where: string) => ({
      getByName: (name: string) => ({ accept: async () => { asked.push(`${where}:${name}`); return 0; } }),
      idFromName: () => { throw new Error("not used"); },
    });
    const LEDGER = { ...objects("none"), jurisdiction: (j: string) => { if (!jurisdictionWorks) throw new Error("no"); return objects(j); } };
    return { asked, LEDGER: LEDGER as unknown as Env["LEDGER"] };
  };

  it("is the US unless the settings say otherwise", async () => {
    for (const DO_JURISDICTION of ["us", undefined]) {
      const n = namespace(true);
      expect((await send(report(), { env: { LEDGER: n.LEDGER, DO_JURISDICTION: DO_JURISDICTION as string } })).status).toBe(202);
      expect(n.asked).toEqual(["us:ledger"]);
    }
    const n = namespace(true);
    expect((await send(report(), { env: { LEDGER: n.LEDGER, DO_JURISDICTION: "" } })).status).toBe(202);
    expect(n.asked).toEqual(["none:ledger"]);
  });

  it("answers 503 and asks no other object when the US cannot be had", async () => {
    const n = namespace(false);
    expect((await send(report(), { env: { LEDGER: n.LEDGER, DO_JURISDICTION: "us" } })).status).toBe(503);
    expect(n.asked).toEqual([]);
    for (const DO_JURISDICTION of ["eu", "US", " ", "none"]) {
      const m = namespace(true);
      expect((await send(report(), { env: { LEDGER: m.LEDGER, DO_JURISDICTION } })).status).toBe(503);
      expect(m.asked).toEqual([]);
    }
  });

  it("the same with the real workerd, which has no jurisdictions", async () => {
    expect((await send(report(), { env: { DO_JURISDICTION: "us" } })).status).toBe(503);
    expect(await rows("SELECT * FROM daily")).toEqual([]);
    expect((await send(report(), { env: { DO_JURISDICTION: "" } })).status).toBe(202);
    expect(await rows("SELECT accepted FROM daily")).toEqual([{ accepted: 1 }]);
  });
});

it("answers without asking GitHub, and logs nothing", async () => {
  const spies = (["log", "info", "warn", "error", "debug"] as const).map((k) => vi.spyOn(console, k));
  await send(report());
  await send("{");
  await send(report(), { env: { DO_JURISDICTION: "us" } });
  expect(github.calls).toEqual([]);
  for (const s of spies) expect(s).not.toHaveBeenCalled();
  expect(Object.keys(bound as object)).toContain("LEDGER");
});
