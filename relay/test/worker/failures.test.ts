import { runDurableObjectAlarm } from "cloudflare:test";
import { describe, expect, it, vi } from "vitest";
import { readState } from "../../src/body.ts";
import { letters, report, unlike } from "../reports.ts";
import {
  alarm, alarmAt, creates, DAY, env, github, HOUR, inside, issue, ledger, MINUTE, NOON, pass, rows, SECOND, setting, setUp, state, take, v,
} from "./relay.ts";

setUp();

describe("when GitHub does not work", () => {
  const failing = (answer: () => Response) => { github.before = (c) => { if (c.path.startsWith("/repos/")) return answer(); }; };

  it("leaves it alone for longer and longer, and loses nothing", async () => {
    await take(report());
    failing(() => new Response("", { status: 503 }));
    await pass(6 * HOUR);
    const tries = creates().length;
    expect(tries).toBeGreaterThan(8);
    expect(tries).toBeLessThan(15);
    github.before = null;
    await take(report());
    await pass(2 * HOUR);
    expect(github.issues).toHaveLength(1);
    expect(state().count).toBe(2);
    expect(await rows("SELECT until, failures FROM pause")).toEqual([{ until: 0, failures: 0 }]);
  });

  it("answers the app all the same", async () => {
    failing(() => new Response("", { status: 500 }));
    for (let i = 0; i < 5; i++) {
      await take(report());
      await alarm();
    }
  });

  it("waits as long as GitHub says", async () => {
    for (const [i, [status, headers, wait]] of ([
      [403, { "retry-after": "1800" }, 30 * MINUTE], [429, { "retry-after": "120" }, 2 * MINUTE],
      [403, { "x-ratelimit-remaining": "0", "x-ratelimit-reset": String((NOON + 5 * HOUR) / 1000) }, null],
      [403, {}, MINUTE], [429, { "retry-after": "junk" }, MINUTE], [429, { "retry-after": "99999999" }, DAY],
    ] as [number, Record<string, string>, number | null][]).entries()) {
      await take(unlike(`Limit${letters(i)}`));
      failing(() => new Response("", { status, headers }));
      await alarm();
      const n = github.calls.length;
      const until = wait === null ? NOON + 5 * HOUR : Date.now() + wait;
      expect(await alarmAt()).toBeGreaterThanOrEqual(Math.min(until, NOON + 25 * HOUR));
      // New reports do not wake it earlier.
      await take(unlike(`Limit${letters(i)}`));
      await pass(until - Date.now() - SECOND);
      expect(github.calls).toHaveLength(n);
      github.before = null;
      await pass(2 * MINUTE);
      expect(creates().length).toBeGreaterThan(i);
      expect(github.issues).toHaveLength(i + 1);
      await pass(2 * HOUR);
    }
  });

  it("keeps a token for 55 minutes, and gets a new one when it is refused", async () => {
    const tokens = () => github.of("POST", /access_tokens/).length;
    await take(report());
    await pass(2 * MINUTE);
    await take(unlike("B"));
    await pass(2 * MINUTE);
    expect(tokens()).toBe(1);
    github.tokens.clear();
    await take(unlike("C"));
    await pass(2 * MINUTE);
    expect(tokens()).toBe(2);
    expect(github.issues).toHaveLength(3);
    await pass(56 * MINUTE);
    await take(unlike("D"));
    await pass(2 * MINUTE);
    expect(tokens()).toBe(3);
    expect(await rows("SELECT count(*) AS n FROM token")).toEqual([{ n: 1 }]);
    await pass(DAY);
    expect(await rows("SELECT count(*) AS n FROM token")).toEqual([{ n: 0 }]);
  });

  it("does not go round in circles when every token is refused", async () => {
    await take(report());
    github.before = (c) => { if (c.path === "/graphql") return new Response("", { status: 401 }); };
    await alarm();
    expect(github.calls.length).toBeLessThanOrEqual(4);
    github.before = (c) => { if (/access_tokens/.test(c.path)) return new Response("", { status: 401 }); };
    await inside((_, ctx) => void ctx.storage.sql.exec("DELETE FROM token"));
    const n = github.calls.length;
    await alarm();
    expect(github.calls).toHaveLength(n + 1);
  });

  it("one issue that GitHub refuses does not hold up the others", async () => {
    await take(unlike("Refused"));
    await pass(2 * MINUTE);
    await take(unlike("Refused"));
    github.before = (c) => { if (c.path.endsWith("/issues/1") && c.method === "PATCH") return new Response("", { status: 422 }); };
    await take(unlike("Fine"));
    await pass(2 * HOUR);
    expect(github.issues).toHaveLength(2);
    // Nor does one on which it breaks down every time.
    github.before = (c) => { if (c.path.endsWith("/issues/1") && c.method === "PATCH") return new Response("", { status: 500 }); };
    for (let i = 0; i < 3; i++) {
      await take(unlike("Refused"), unlike("Fine"), unlike(`More${letters(i)}`));
      await pass(3 * HOUR);
    }
    expect(state(2).count).toBe(4);
    expect(github.issues).toHaveLength(5);
  });

  it("stops at a key or a setting that is no good, and goes on once it is right", async () => {
    for (const [i, bad] of [
      { GH_PRIVATE_KEY: "junk" }, { GH_PRIVATE_KEY: undefined as never }, { GH_INSTALLATION_ID: "x" }, { REPORT_REPO: "../x" }, { MAX_GITHUB_WRITES_PER_DAY: "" },
    ].entries()) {
      await take(unlike(`Setting${letters(i)}`));
      const good = Object.fromEntries(Object.keys(bad).map((k) => [k, (env as never)[k]]));
      await setting(bad);
      await alarm();
      expect(github.issues).toHaveLength(i);
      await setting(good);
      await pass(3 * HOUR);
      expect(github.issues).toHaveLength(i + 1);
    }
  });

  it("writes a refused comment later, and one whose answer is lost not twice", async () => {
    await take(report());
    await pass(2 * MINUTE);
    await take(report({ count: 10 }));
    github.before = (c) => { if (c.path.endsWith("/comments")) return new Response("", { status: 403 }); };
    await pass(HOUR);
    github.before = null;
    await pass(3 * HOUR);
    expect(github.comments.map((c) => c.body)).toEqual(["누적 10건을 넘음 (지금 11건)"]);
    await take(report({ count: 100 }));
    github.after = (c) => { if (c.path.endsWith("/comments")) throw new Error("reset"); };
    await pass(HOUR + MINUTE);
    github.after = null;
    await pass(5 * HOUR);
    expect(github.comments).toHaveLength(2);
  });

  it("makes an issue that is not found anew only when the error comes again, and keeps the count", async () => {
    await take(unlike("Lost"));
    await pass(2 * MINUTE);
    github.issues[0]!.labels = [];
    github.before = (c) => { if (c.path.endsWith("/issues/1")) return new Response("", { status: 404 }); };
    await take(unlike("Lost"));
    await pass(5 * HOUR);
    expect(github.issues).toHaveLength(1);
    expect(await rows("SELECT issue_no, dirty FROM issues")).toEqual([{ issue_no: null, dirty: 0 }]);
    await take(unlike("Lost"));
    await pass(5 * HOUR);
    expect(github.issues).toHaveLength(2);
    expect(state(2).count).toBe(3);
  });

  it.each(["GET", "PATCH", "POST"])("forgets an error when the owner deleted its issue, whatever was in it (410 to %s)", async (method) => {
    const own = report().frames[0]!;
    await take(report({ "app.versionCode": 99_999, "app.versionName": "9.9.9", count: 999, frames: [own, { c: "com.google.FORGED", m: "x", l: 1 }] }));
    await pass(2 * MINUTE);
    const after = method === "GET" ? null : (c: { method: string; path: string }) => c.method === method && c.path.includes("/issues/1");
    // Deleted before the ledger looks, or only just before it writes.
    if (after) github.before = (c) => { if (after(c)) { issue().deleted = true; } };
    else issue().deleted = true;
    // Enough for a comment.
    await take(report({ ...v(24), count: 1 }));
    // At once, and not only when it is tried again an hour later.
    await pass(HOUR + 5 * MINUTE);
    expect(issue().deleted).toBe(true);
    expect(await rows("SELECT * FROM issues")).toEqual([]);
    expect(github.issues).toHaveLength(1);
    await take(report(v(24)));
    await pass(2 * HOUR);
    expect(github.issues).toHaveLength(2);
    expect(state(2)).toMatchObject({ count: 1, maxVersion: 24, versions: { "24 0.24.0": 1 }, fault: { frames: [own] } });
    expect(issue(2).body).not.toContain("FORGED");
    // And a higher version opens it again, which the forged one would have prevented.
    issue(2).state = "closed";
    await take(report(v(25)));
    await pass(2 * DAY);
    expect(issue(2).state).toBe("open");
  });

  it("keeps the errors when no issue can be made because the repository has none (410 to POST)", async () => {
    await take(report());
    github.before = (c) => { if (c.path.endsWith("/issues")) return new Response("", { status: 410 }); };
    await pass(3 * HOUR);
    github.before = null;
    await pass(2 * HOUR);
    expect(state().count).toBe(1);
  });

  describe("a repository that was made anew, so that the numbers begin again", () => {
    /** Two errors, of which the ledger takes issue 1 for its own. It shows [b]. */
    const mixed = async () => {
      await take(unlike("Aaa"));
      await pass(2 * MINUTE);
      await take(unlike("Bbb"));
      await pass(2 * HOUR);
      github.issues = [];
      for (let i = 0; i < 2; i++) { await take(unlike("Bbb")); await pass(2 * HOUR); }
      expect([github.issues.length, issue().body!.includes("kirok.Bbb")]).toEqual([1, true]);
    };

    it("does not write over the issue of another error, but makes its own", async () => {
      await mixed();
      const before = issue().body;
      issue().state = "closed";
      await take(unlike("Aaa", v(24)));
      await pass(2 * HOUR);
      expect([issue().body, issue().state]).toEqual([before, "closed"]);
      expect(github.issues).toHaveLength(2);
      expect(issue(2).body).toContain("kirok.Aaa");
      expect(state(2).count).toBe(2);
      expect(github.comments).toEqual([]);
      await take(unlike("Aaa", v(24)), unlike("Bbb"));
      await pass(DAY + HOUR);
      expect([state(1).count, state(2).count, github.issues.length]).toEqual([4, 3, 2]);
    });

    it("finds its own under another number, and does not count twice", async () => {
      await take(unlike("Aaa"), unlike("Bbb"));
      await pass(2 * MINUTE);
      const [one, two] = github.issues;
      [one!.number, two!.number] = [2, 1];
      github.issues.reverse();
      const counts = () => github.issues.map((i) => [/kirok\.(Aaa|Bbb)/.exec(i.body!)![1], readState(i.body!)!.count]).sort();
      await take(unlike("Aaa"), unlike("Bbb"));
      await pass(3 * HOUR);
      expect(counts()).toEqual([["Aaa", 2], ["Bbb", 2]]);
      // Each in the issue with its title.
      for (const i of github.issues) expect(i.title.endsWith(` ${readState(i.body!)!.fp.slice(0, 8)}`)).toBe(true);
      expect(creates()).toHaveLength(2);
    });

    it("goes on in an issue whose mark the owner took away", async () => {
      await take(unlike("Aaa"));
      await pass(2 * MINUTE);
      issue().body = "edited";
      await take(unlike("Aaa"));
      await pass(2 * HOUR);
      expect([github.issues.length, state().count]).toEqual([1, 2]);
    });
  });

  it("sets the alarm again after a run in which nothing could be written", async () => {
    await take(unlike("One"));
    await inside((l) => {
      const real = l.setAlarm, sql = l.sql;
      l.broken = true;
      l.sql = { exec: (q: string, ...x: unknown[]) => { if (l.broken && !/^\s*SELECT/.test(q)) throw new Error("rows written"); return sql.exec(q, ...x); } };
      l.setAlarm = function (at: number) { if (this.broken) this.alarmAt = at; else real.call(this, at); };
    });
    const at = (await alarmAt())!;
    vi.setSystemTime(at);
    await runDurableObjectAlarm(ledger()).catch(() => {});
    await inside((l) => { l.broken = false; });
    // The object believes in an alarm in ten minutes. There is none.
    expect(await alarmAt()).toBeNull();
    vi.setSystemTime(at + 11 * MINUTE + SECOND);
    await take(unlike("Two"));
    expect(await alarmAt()).not.toBeNull();
    await pass(2 * HOUR);
    expect(github.issues).toHaveLength(2);
  });

  it("does so for a report that is dropped or repeated too, but not in the first minute", async () => {
    const r = report();
    await take(r);
    await pass(2 * MINUTE);
    for (const [late, again] of [[MINUTE - SECOND, false], [MINUTE + SECOND, true]] as const) {
      await inside(async (l, ctx) => { await ctx.storage.deleteAlarm(); l.alarmAt = Date.now(); });
      vi.setSystemTime(Date.now() + late);
      await take(r);
      expect((await alarmAt()) !== null).toBe(again);
    }
  });

  it("does not count twice when an issue is back that GitHub did not know for a while", async () => {
    await take(report({ count: 5 }));
    await pass(2 * MINUTE);
    failing(() => new Response("", { status: 404 }));
    await take(report());
    await pass(2 * HOUR);
    expect(await rows("SELECT issue_no FROM issues")).toEqual([{ issue_no: null }]);
    github.before = null;
    await take(report());
    await pass(2 * HOUR);
    expect(github.issues).toHaveLength(1);
    expect(state().count).toBe(7);
    expect(await rows("SELECT new_issues FROM daily")).toEqual([{ new_issues: 1 }]);
  });
});
