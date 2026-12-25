import { evictDurableObject } from "cloudflare:test";
import { describe, expect, it, vi } from "vitest";
import { ended, letters, report, unlike } from "../reports.ts";
import {
  alarm, alarmAt, die, dying, github, HOUR, issue, ledger, MINUTE, NOON, pass, rows, SECOND, send, setUp, state, take, v,
} from "./relay.ts";

setUp();

describe("G3: one error, one issue", () => {
  it("100 at once make one issue of 100 with one write", async () => {
    const all = await Promise.all(Array.from({ length: 100 }, () => send(report())));
    expect(all.map((r) => r.status)).toEqual(Array(100).fill(202));
    expect(github.calls).toEqual([]);
    await pass(3 * HOUR);
    expect(github.issues).toHaveLength(1);
    expect(state().count).toBe(100);
    expect(issue().body).toContain("| 누적 | 100건 |");
    expect(github.writes).toHaveLength(1);
  });

  it("the first alone and 99 later take two writes and a comment", async () => {
    await take(report());
    await pass(2 * MINUTE);
    await Promise.all(Array.from({ length: 99 }, () => send(report())));
    await pass(3 * HOUR);
    expect(github.issues).toHaveLength(1);
    expect(state().count).toBe(100);
    expect(github.writes.map((c) => c.method)).toEqual(["POST", "PATCH", "POST"]);
    expect(github.comments).toEqual([{ issue: 1, body: "누적 100건을 넘음 (지금 100건)" }]);
  });

  it("counts a report once however often it is sent, also at the same time and after a restart", async () => {
    const r = report({ count: 3 });
    // All are told that it is done, or the app would send it again.
    await Promise.all([take(r), take(r), take(r)]);
    await evictDurableObject(ledger());
    await take(r);
    await pass(10 * HOUR);
    await take(r);
    expect(await rows("SELECT count FROM issues")).toEqual([{ count: 3 }]);
    expect(await rows("SELECT accepted FROM daily")).toEqual([{ accepted: 1 }]);
  });

  it("forgets a reportId after 24 hours and not before", async () => {
    vi.setSystemTime(NOON + 59 * MINUTE);
    const r = report();
    await take(r);
    await pass(24 * HOUR - SECOND);
    await take(r);
    expect(await rows("SELECT count FROM issues")).toEqual([{ count: 1 }]);
    await pass(HOUR + SECOND);
    expect(await rows("SELECT * FROM seen")).toEqual([]);
    // Not in what is kept either, nor in the issue.
    expect(JSON.stringify(await rows("SELECT * FROM issues")) + issue().body).not.toContain(r.reportId);
  });

  it("an alarm that dies after GitHub made the issue does not make another, nor counts twice", async () => {
    await take(report({ count: 7 }));
    github.after = (c) => { if (c.path.endsWith("/issues")) return die(); };
    await dying();
    expect(github.issues).toHaveLength(1);
    expect(await rows("SELECT issue_no, creating FROM issues")).toEqual([{ issue_no: null, creating: 1 }]);
    github.after = null;
    await take(report({ count: 5 }));
    await pass(3 * HOUR);
    expect(github.issues).toHaveLength(1);
    expect(state().count).toBe(12);
    expect(await rows("SELECT issue_no, creating, count, dirty FROM issues")).toEqual([{ issue_no: 1, creating: 0, count: 12, dirty: 0 }]);
    expect(await rows("SELECT new_issues FROM daily")).toEqual([{ new_issues: 1 }]);
  });

  it("the same when the answer is lost, broken or an error although the issue was made", async () => {
    for (const [i, broken] of [
      () => Promise.reject(new Error("reset")), () => new Response("{", { status: 201 }), () => new Response("", { status: 502 }),
      () => Response.json({ number: "1" }, { status: 201 }),
    ].entries()) {
      await take(unlike(`Lost${letters(i)}`));
      github.after = (c) => { if (c.path.endsWith("/issues")) return broken() as Response; };
      await alarm();
      github.after = null;
      await pass(3 * HOUR);
      expect(github.issues).toHaveLength(i + 1);
      expect(state(i + 1).count).toBe(1);
    }
  });

  it("an alarm that dies before GitHub got the request makes the issue later", async () => {
    await take(report());
    for (const path of [/access_tokens/, /graphql/, /issues$/]) {
      github.before = (c) => { if (path.test(c.path)) return die(); };
      await dying();
      expect(github.issues).toHaveLength(0);
      expect(await alarmAt()).not.toBeNull();
    }
    github.before = null;
    await pass(HOUR);
    expect(github.issues).toHaveLength(1);
  });

  it("goes on after more deaths than workerd would try again", async () => {
    await take(report());
    github.before = () => die();
    for (let i = 0; i < 12; i++) await dying();
    github.before = null;
    await pass(HOUR);
    expect(github.issues).toHaveLength(1);
  });

  it("an update that dies after the write is only written again", async () => {
    await take(report());
    await pass(2 * MINUTE);
    await take(report({ count: 20, ...v(25) }));
    github.after = (c) => { if (c.method === "PATCH") return die(); };
    await dying();
    github.after = null;
    await pass(3 * HOUR);
    expect(state().count).toBe(21);
    expect(github.comments).toHaveLength(1);
  });

  it("keeps the first report, and all versions, ends and devices", async () => {
    await take(ended(5, 11), ended(4, 0, { "device.maker": "xiaomi", "device.model": "2201116SG", "device.sdk": 34, "device.abi": "x86_64" }), ended(5, 11));
    await pass(2 * MINUTE);
    expect(github.issues).toHaveLength(1);
    expect(state().exits).toEqual({ "5/11": 2, "4/0": 1 });
    expect(state().devices).toEqual({ "36 arm64-v8a samsung SM-X000": 2, "34 x86_64 xiaomi 2201116SG": 1 });
    expect(state().fault.exit).toEqual({ reason: 5, status: 11 });
    expect(issue().title).toBe("[auto] native_exit crash/native_exit 71a53966");
    expect(issue().labels).toEqual(["auto-report", "domain:crash", "kind:native_exit"]);
  });
});
