import { abortAllDurableObjects } from "cloudflare:test";
import { describe, expect, it, vi } from "vitest";
import { fingerprint } from "../../src/schema.ts";
import { letters, made, report, unlike } from "../reports.ts";
import {
  alarm, alarmAt, DAY, daysAgo, github, HOUR, inside, lists, MINUTE, NOON, pass, rows, SECOND, send, setting, setUp, take, today,
} from "./relay.ts";

setUp();

describe("what is kept, and for how long", () => {
  it("a row for 30 days after the error last occurred", async () => {
    for (const [days, left] of [[29, 1], [30, 0], [31, 0]] as const) {
      vi.setSystemTime(NOON);
      await take(report());
      await pass(2 * MINUTE);
      // To the last second before the day is over, then into the next one.
      await pass(Date.parse(`${today()}T00:00:00Z`) + (days + 1) * DAY - Date.now() - SECOND);
      expect([days, (await rows("SELECT fp FROM issues")).length]).toEqual([days, left]);
      await pass(40 * DAY);
      expect(await rows("SELECT fp FROM issues")).toEqual([]);
    }
  });

  it("goes at midnight of the 30th day, on its own", async () => {
    await take(report());
    await pass(12 * HOUR + 29 * DAY - SECOND);
    expect(await rows("SELECT fp FROM issues")).toHaveLength(1);
    await pass(SECOND);
    expect(await rows("SELECT fp FROM issues")).toEqual([]);
    expect(await alarmAt()).toBeNull();
    for (const t of ["seen", "daily", "token"]) expect(await rows(`SELECT * FROM ${t}`)).toEqual([]);
  });

  it("goes as well when GitHub never took it, or the relay is switched off", async () => {
    github.before = () => new Response("", { status: 503 });
    await take(report());
    await pass(31 * DAY);
    expect(await rows("SELECT * FROM issues")).toEqual([]);
    await take(report());
    await setting({ ACCEPTING: "0" });
    await pass(31 * DAY);
    expect(await rows("SELECT * FROM issues")).toEqual([]);
    expect(await rows("SELECT * FROM seen")).toEqual([]);
  });

  it("does not let a report say how long", async () => {
    for (const [i, [day, kept]] of ([
      ["9999-12-31", 0], ["2031-03-11", 0], ["2031-02-30", 0], ["2031-99-99", 0], ["0000-00-00", 0], ["2031-02-22", 0], ["2031-02-23", 15], ["2031-03-10", 0],
    ] as const).entries()) {
      await take(unlike(`Day${letters(i)}`, { day }));
      expect((await rows("SELECT last_day FROM issues ORDER BY next_at, last_day")).length).toBe(i + 1);
      const [{ last_day }] = await rows(`SELECT last_day FROM issues WHERE fp = '${await fingerprint(unlike(`Day${letters(i)}`))}'`);
      expect([day, last_day]).toEqual([day, daysAgo(kept)]);
    }
  });

  it("a late report does not move the last day back", async () => {
    await take(report({ day: today() }), report({ day: daysAgo(10) }));
    expect(await rows("SELECT first_day, last_day FROM issues")).toEqual([{ first_day: daysAgo(10), last_day: today() }]);
  });

  it("neither an address nor its hash, anywhere", async () => {
    const ip = "198.51.100.23";
    const text = report();
    await send(text, { ip, headers: { "X-Test": "header-canary", "User-Agent": "agent-canary" } });
    await pass(2 * MINUTE);
    await send(report(), { ip });
    const key = await inside((l) => l.anonymous(ip));
    expect(await inside((l) => [...l.recent.keys()])).toContain(key);
    const forms = [
      ip, "header-canary", "agent-canary", key, btoa(key), [...key].map((c) => c.charCodeAt(0).toString(16).padStart(2, "0")).join(""),
      ...await Promise.all(["SHA-1", "SHA-256", "SHA-512"].map(async (h) =>
        [...new Uint8Array(await crypto.subtle.digest(h, new TextEncoder().encode(ip)))].map((b) => b.toString(16).padStart(2, "0")).join(""))),
    ];
    const tables = await rows("SELECT name FROM sqlite_master WHERE type = 'table'");
    expect(tables.map((t) => t.name).filter((n) => !n.startsWith("_cf")).sort()).toEqual(["daily", "issues", "pause", "seen", "token"]);
    const stored = await inside(async (_, ctx) => JSON.stringify([...await ctx.storage.list()])) + JSON.stringify(await Promise.all(["daily", "issues", "pause", "seen", "token"].map((t) => rows(`SELECT * FROM ${t}`))));
    const sent = JSON.stringify([github.calls, github.issues]);
    for (const f of forms) {
      expect(stored).not.toContain(f);
      expect(sent).not.toContain(f);
    }
    // After a restart the same address has another key.
    await abortAllDurableObjects();
    expect(await inside((l) => l.recent.size)).toBe(0);
    expect(await inside((l) => l.anonymous(ip))).not.toBe(key);
  });
});

describe("the kill switch", () => {
  it("sends nothing to GitHub, not even what waits", async () => {
    await take(report());
    await setting({ ACCEPTING: "0" });
    expect((await send(report(), { env: { ACCEPTING: "0" } })).status).toBe(410);
    await pass(5 * DAY);
    expect(github.calls).toEqual([]);
    await setting({ ACCEPTING: "1" });
    await pass(2 * HOUR);
    expect(github.issues).toHaveLength(1);
  });
});

it("logs nothing but the number GitHub answered", async () => {
  const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
  const others = (["log", "info", "error", "debug"] as const).map((k) => vi.spyOn(console, k));
  await take(report());
  github.before = (c) => (c.path === "/graphql" ? new Response("secret text", { status: 502 }) : undefined);
  await alarm();
  expect(warn.mock.calls).toEqual([["GitHub", 502]]);
  for (const s of others) expect(s).not.toHaveBeenCalled();
  expect(made().schema).toBe(1);
  expect(lists()).toHaveLength(1);
});
