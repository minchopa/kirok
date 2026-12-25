import { describe, expect, it } from "vitest";
import { readState, WARNING } from "../../src/body.ts";
import { fingerprint } from "../../src/schema.ts";
import * as before from "../issue-before-abi.ts";
import { letters, report, unlike } from "../reports.ts";
import {
  alarm, creates, DAY, daysAgo, die, dying, forget, github, HOUR, inside, issue, MINUTE, pass, rows, setUp, state, take, today, v,
} from "./relay.ts";

setUp();

describe("G3: errors that come back after the ledger forgot them", () => {
  it("goes on with the open issue", async () => {
    const first = daysAgo(0);
    await take(report({ ...v(24), count: 5 }));
    await pass(2 * MINUTE);
    const stack = issue().body!.match(/versionCode 24, build.*/)![0];
    await forget();
    await take(report({ ...v(25), count: 2, "device.model": "SM-S000" }));
    await pass(2 * MINUTE);
    expect(github.issues).toHaveLength(1);
    expect(state()).toMatchObject({
      count: 7, first, last: today(), maxVersion: 25, versions: { "24 0.24.0": 5, "25 0.25.0": 2 },
      devices: { "36 arm64-v8a samsung SM-X000": 5, "36 arm64-v8a samsung SM-S000": 2 },
    });
    expect(issue().body).toContain(stack);
    expect(github.comments.map((c) => c.body)).toEqual(["새 버전에서 처음 나옴: v0.25.0 (25)"]);
    // A place for a new issue was not used.
    expect(await rows("SELECT new_issues FROM daily")).toEqual([{ new_issues: 0 }]);
    await take(report({ ...v(25) }));
    await pass(2 * HOUR);
    expect(state().count).toBe(8);
  });

  describe("with an issue from before the table of devices had the processor", () => {
    const were = { "36 samsung SM-X000": 5, "34 xiaomi 2201116SG": 2 };
    const old = (state: "open" | "closed") => github.issues.push({
      number: 1, title: before.TITLE, body: before.BODY, labels: ["auto-report", "domain:transcribe_mai", "kind:error"], state, updatedAt: new Date().toISOString(),
    });

    it("goes on counting in it", async () => {
      old("open");
      await take(report({ count: 3 }));
      await pass(2 * MINUTE);
      expect(before.BODY).not.toContain(WARNING);
      expect(issue().body!.startsWith(`${WARNING}\n`)).toBe(true);
      expect(state()).toMatchObject({ count: 10, first: "2026-12-24", last: today(), devices: { ...were, "36 arm64-v8a samsung SM-X000": 3 } });
      await forget();
      await take(report());
      await pass(2 * MINUTE);
      expect(state()).toMatchObject({ count: 11, devices: { ...were, "36 arm64-v8a samsung SM-X000": 4 } });
      expect([github.issues.length, creates().length]).toEqual([1, 0]);
      expect(await rows("SELECT new_issues FROM daily")).toEqual([{ new_issues: 0 }]);
    });

    it("leaves it closed for the same version and opens it for a higher one", async () => {
      old("closed");
      await take(report(v(24)));
      await pass(2 * MINUTE);
      expect([issue().state, state().count]).toEqual(["closed", 8]);
      await take(report(v(25)));
      await pass(2 * MINUTE);
      expect([issue().state, state().count]).toEqual(["open", 9]);
      expect([github.issues.length, creates().length]).toEqual([1, 0]);
    });

    it("goes on with a row of the ledger from then", async () => {
      await take(report({ count: 7 }));
      await pass(2 * MINUTE);
      issue().body = before.BODY;
      await inside((_, ctx) => void ctx.storage.sql.exec("UPDATE issues SET tallies = json_set(tallies, '$.devices', json(?))", JSON.stringify(were)));
      await take(report());
      await pass(2 * HOUR);
      expect(state()).toMatchObject({ count: 8, devices: { ...were, "36 arm64-v8a samsung SM-X000": 1 } });
      await forget();
      await take(report());
      await pass(2 * MINUTE);
      expect([state().count, github.issues.length, creates().length]).toEqual([9, 1, 1]);
    });
  });

  it("an alarm that dies between finding and writing does not count twice", async () => {
    await take(report({ count: 5 }));
    await pass(2 * MINUTE);
    for (const when of ["before", "after"] as const) {
      const { count } = state();
      await forget();
      await take(report());
      github[when] = (c) => { if (c.method === "PATCH") return die(); };
      await dying();
      github[when] = null;
      await pass(2 * HOUR);
      expect(github.issues).toHaveLength(1);
      expect(state().count).toBe(count + 1);
    }
  });

  it("leaves a closed one closed for the same or a lower version, and opens it for a higher one", async () => {
    await take(report(v(24)));
    await pass(2 * MINUTE);
    issue().state = "closed";
    await take(report(v(24)));
    await pass(DAY);
    await forget();
    await take(report(v(24)));
    await pass(2 * MINUTE);
    expect([issue().state, state().count]).toEqual(["closed", 3]);
    await forget();
    await take(report(v(25)));
    await pass(2 * MINUTE);
    expect([issue().state, state().count]).toEqual(["open", 4]);
    expect(github.comments.map((c) => c.body)).toEqual(["재발: v0.25.0 (25)"]);
    expect(github.issues).toHaveLength(1);
  });

  it("makes nothing while the list cannot be read to its end", async () => {
    await take(unlike("Old"));
    await pass(2 * MINUTE);
    for (let i = 0; i < 150; i++) {
      github.issues.push({ number: i + 2, title: `[auto] error db/other ${i}`, body: "", labels: ["auto-report"], state: "open", updatedAt: new Date(Date.now() + 20 * DAY).toISOString() });
    }
    await pass(31 * DAY);
    const before = creates().length;
    await take(unlike("Old"));
    let bad = 0;
    for (const broken of [
      () => new Response("", { status: 502 }), () => { throw new Error("reset"); }, () => new Response("{", { status: 200 }),
      () => Response.json({ data: null, errors: [{ message: "x" }] }), () => Response.json({ data: { repository: null } }),
      () => Response.json({ data: { repository: { issues: { nodes: [] } } } }),
      () => Response.json({ errors: [{}], data: { repository: { issues: { nodes: [], pageInfo: { hasNextPage: false } } } } }),
    ]) {
      // The first page is good, the second is not.
      github.before = (c) => { if (c.body?.variables?.after) { bad++; return broken(); } };
      await alarm();
      expect(creates()).toHaveLength(before);
    }
    expect(bad).toBe(7);
    github.before = null;
    await pass(3 * HOUR);
    expect(creates()).toHaveLength(before);
    expect(state().count).toBe(2);
  });

  it("does not take an issue whose title only looks alike", async () => {
    const r = unlike("Alike");
    const fp = await fingerprint(r);
    const other = `${fp.slice(0, 8)}ffffffff`;
    await take(unlike("Another"));
    await pass(2 * MINUTE);
    issue().title = `[auto] error transcribe_mai/http_5xx ${fp.slice(0, 8)}`;
    issue().body = issue().body!.replaceAll(state().fp, other);
    const before = issue().body;
    await take(r);
    await pass(2 * MINUTE);
    expect(github.issues).toHaveLength(2);
    expect(issue(1).body).toBe(before);
    expect(state(2).fp).toBe(fp);
    // And finds its own among both.
    await forget();
    await take(unlike("Alike"));
    await pass(2 * MINUTE);
    expect(github.issues).toHaveLength(2);
    expect(state(2).count).toBe(2);
    expect(issue(1).body).toBe(before);
  });

  it("starts the numbers anew when somebody edited the body, but not the issue", async () => {
    const edits: ((b: string) => string)[] = [
      (b) => b.replace('"count":1', '"count":-1'), (b) => b.replace('"count":1', '"count":1,"note":"x"'), (b) => b.replace(/```json[^]*?```/, ""),
      (b) => `${b}\nseen on my phone`, () => "", (b) => b.replace(/<!-- fp.*/, ""), (b) => b.replace("java.lang.Ill", "www.x.com.Ill").replace('["java.lang.Ill', '["www.x.com.Ill'),
      (b) => b.replace(/"last":"[^"]*"/, '"last":"2031-02-30"'), (b) => b.replace('"36 arm64-v8a samsung SM-X000":1', '"36 arm64-v8a samsung <b>x</b>":1'),
    ];
    for (const [i, edit] of edits.entries()) {
      const n = i + 1;
      await take(unlike(`Edited${letters(i)}`));
      await pass(2 * MINUTE);
      const was = issue(n).body!;
      issue(n).body = edit(was);
      expect(issue(n).body).not.toBe(was);
      issue(n).state = "closed";
      await forget();
      await take(unlike(`Edited${letters(i)}`, { ...v(30), count: 4 }));
      await pass(2 * MINUTE);
      expect(github.issues).toHaveLength(n);
      expect(state(n).count).toBe(4);
      expect(issue(n).body).not.toMatch(/www\.x|<b>|note/);
      expect(issue(n).state).toBe("closed");
    }
  });

  it("reads what a browser saved with other line ends", async () => {
    await take(report());
    await pass(2 * MINUTE);
    issue().body = issue().body!.replaceAll("\n", "\r\n") + "\r\n";
    await forget();
    await take(report());
    await pass(2 * MINUTE);
    expect(state().count).toBe(2);
  });

  it("reads 900 issues in one alarm of at most 40 requests, and stops at 90 days", async () => {
    const old = (i: number, days: number) => github.issues.push({
      number: github.issues.length + 1, title: `[auto] error db/other ${String(i).padStart(8, "0")}`, body: "", labels: ["auto-report"], state: "open",
      updatedAt: new Date(Date.now() - days * DAY).toISOString(),
    });
    for (let i = 0; i < 900; i++) old(i, i / 10);
    for (let i = 900; i < 1500; i++) old(i, 91 + i / 10);
    await take(...Array.from({ length: 12 }, (_, i) => unlike(`New${letters(i)}`)));
    const used: number[] = [];
    while (creates().length < 10) {
      const n = github.calls.length;
      await alarm();
      used.push(github.calls.length - n);
      expect(github.calls.filter((c) => c.path === "/graphql")).toHaveLength(used.length * 10);
    }
    expect(Math.max(...used)).toBeLessThanOrEqual(40);
    expect(used.length).toBeLessThanOrEqual(3);
  });

  it("at most 40 requests at the worst: 2,000 issues, a refused token, look-alikes, and comments", async () => {
    const name = (i: number) => `Worst${letters(i)}`;
    for (let i = 0; i < 8; i++) await take(unlike(name(i), v(24)));
    await pass(5 * MINUTE);
    expect(github.issues).toHaveLength(8);
    for (const x of [...github.issues]) {
      for (let k = 0; k < 2; k++) {
        github.issues.push({ ...x, number: github.issues.length + 1, body: x.body!.replaceAll(readState(x.body!)!.fp, `${readState(x.body!)!.fp.slice(0, 8)}00000000`) });
      }
    }
    await pass(31 * DAY);
    for (const x of github.issues) x.updatedAt = new Date(Date.now() - (x.number > 8 ? 0 : HOUR)).toISOString();
    for (let i = 0; i < 2100; i++) {
      github.issues.push({ number: github.issues.length + 1, title: "x", body: "", labels: ["auto-report"], state: "open", updatedAt: new Date(Date.now() - 2 * HOUR).toISOString() });
    }
    for (let i = 0; i < 8; i++) await take(unlike(name(i), v(25)));
    await inside((_, ctx) => void ctx.storage.sql.exec("INSERT OR REPLACE INTO token VALUES(1, 'revoked', ?)", Date.now() + HOUR));
    const used: number[] = [];
    for (let i = 0; i < 8 && github.comments.length < 8; i++) {
      const n = github.calls.length;
      await alarm();
      used.push(github.calls.length - n);
    }
    expect(github.comments).toHaveLength(8);
    expect(creates()).toHaveLength(8);
    expect(Math.max(...used)).toBeGreaterThan(30);
    expect(Math.max(...used)).toBeLessThanOrEqual(40);
  });
});
