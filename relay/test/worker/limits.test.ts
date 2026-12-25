import { describe, expect, it, vi } from "vitest";
import { readState } from "../../src/body.ts";
import { network } from "../../src/ledger.ts";
import { letters, report, unlike } from "../reports.ts";
import {
  creates, DAY, die, dying, forget, github, HOUR, MINUTE, pass, rows, SECOND, send, setting, setUp, state, take,
} from "./relay.ts";

setUp();

describe("G4: limits", () => {
  it("one sender has five reports a minute, the sixth gets 429", async () => {
    const ip = "192.0.2.7";
    for (let i = 0; i < 5; i++) {
      expect((await send(report(), { ip })).status).toBe(202);
      vi.setSystemTime(Date.now() + 5 * SECOND);
    }
    const sixth = report();
    const r = await send(sixth, { ip });
    expect([r.status, r.headers.get("Retry-After")]).toEqual([429, "35"]);
    expect((await send(report(), { ip: "192.0.2.8" })).status).toBe(202);
    vi.setSystemTime(Date.now() + 34_999);
    expect((await send(sixth, { ip })).status).toBe(429);
    vi.setSystemTime(Date.now() + 1);
    // What was refused is not taken for a repetition.
    expect((await send(sixth, { ip })).status).toBe(202);
    expect((await send(report(), { ip })).status).toBe(429);
    expect(await rows("SELECT count FROM issues")).toEqual([{ count: 7 }]);
  });

  it("six at once from one sender are five", async () => {
    const all = await Promise.all(Array.from({ length: 6 }, () => send(report(), { ip: "192.0.2.7" })));
    expect(all.map((r) => r.status).sort()).toEqual([202, 202, 202, 202, 202, 429]);
  });

  it("a repetition is not held against the sender", async () => {
    const r = report();
    for (let i = 0; i < 20; i++) expect((await send(r, { ip: "192.0.2.7" })).status).toBe(202);
  });

  it("takes an IPv6 sender by its first 64 bits", async () => {
    expect(network("2001:db8:1:2:3:4:5:6")).toBe("2001:db8:1:2");
    expect(network("2001:DB8:0001:2::1")).toBe("2001:db8:1:2");
    expect(network("2001:db8::1")).toBe("2001:db8:0:0");
    expect(network("::1")).toBe("0:0:0:0");
    expect(network("1::")).toBe("1:0:0:0");
    expect(network("::ffff:192.0.2.7")).toBe("192.0.2.7");
    expect(network("192.0.2.7")).toBe("192.0.2.7");
    const codes = [];
    for (let i = 0; i < 6; i++) codes.push((await send(report(), { ip: `2001:db8:1:2:${i}::9` })).status);
    expect(codes).toEqual([202, 202, 202, 202, 202, 429]);
    expect((await send(report(), { ip: "2001:db8:1:3::9" })).status).toBe(202);
  });

  it("a slow sender is never refused, and stays within the limits of the day", async () => {
    vi.setSystemTime(Date.parse("2031-03-11T00:00:00Z"));
    for (let i = 0; i < 24 * 180 - 1; i++) {
      expect((await send(unlike(`Slow${letters(i % 400)}`), { ip: "192.0.2.7" })).status).toBe(202);
      await pass(20 * SECOND);
    }
    expect(creates().length).toBeLessThanOrEqual(10);
    expect(github.writes.length).toBeLessThanOrEqual(50);
    expect(github.writes.length).toBeGreaterThan(40);
  }, 60_000);

  it("1,000 different errors make at most ten issues and 50 writes a day", async () => {
    await take(...Array.from({ length: 1000 }, (_, i) => unlike(`Flood${letters(i)}`)));
    expect(await rows("SELECT count(*) AS n FROM issues")).toEqual([{ n: 50 }]);
    await pass(12 * HOUR - SECOND);
    expect(creates()).toHaveLength(10);
    // What found no room is not left for the next day.
    await pass(DAY);
    expect(creates()).toHaveLength(10);
    expect(await rows("SELECT count(*) AS n FROM issues")).toEqual([{ n: 10 }]);
    expect(github.writes.length).toBeLessThanOrEqual(50);
  });

  it("ten new issues each day, by UTC", async () => {
    vi.setSystemTime(Date.parse("2031-03-11T23:50:00Z"));
    const flood = (d: string) => take(...Array.from({ length: 20 }, (_, i) => unlike(`${d}${letters(i)}`)));
    await flood("A");
    await pass(9 * MINUTE);
    expect(creates()).toHaveLength(10);
    vi.setSystemTime(Date.parse("2031-03-12T00:00:00Z"));
    await flood("B");
    await pass(9 * MINUTE);
    expect(creates()).toHaveLength(20);
    await flood("C");
    await pass(12 * HOUR);
    expect(creates()).toHaveLength(20);
  });

  it("goes on with a known issue on a day without room for new ones", async () => {
    await take(unlike("Known"));
    await pass(2 * MINUTE);
    await forget();
    await take(...Array.from({ length: 15 }, (_, i) => unlike(`Full${letters(i)}`)));
    await pass(5 * MINUTE);
    expect(creates()).toHaveLength(11);
    await take(unlike("Known"));
    await pass(5 * MINUTE);
    expect(state().count).toBe(2);
    expect(creates()).toHaveLength(11);
  });

  it("an issue whose making was cut off takes a place", async () => {
    await setting({ MAX_NEW_ISSUES_PER_DAY: "1" });
    await take(unlike("Cut"));
    github.after = (c) => { if (c.path.endsWith("/issues")) return die(); };
    await dying();
    github.after = null;
    await setting({ MAX_NEW_ISSUES_PER_DAY: "1" });
    await take(unlike("Next"));
    await pass(3 * HOUR);
    expect(creates()).toHaveLength(1);
    expect(github.issues).toHaveLength(1);
  });

  it("50 writes a day at most, the rest on the next one", async () => {
    vi.setSystemTime(Date.parse("2031-03-11T00:00:00Z"));
    for (let h = 0; h < 23; h++) {
      for (let i = 0; i < 10; i++) await take(unlike(`Busy${letters(i)}`));
      await pass(HOUR);
    }
    expect(github.writes).toHaveLength(50);
    expect(await rows("SELECT gh_writes FROM daily")).toEqual([{ gh_writes: 50 }]);
    await pass(2 * HOUR);
    expect(github.issues.map((x) => readState(x.body!)!.count)).toEqual(Array(10).fill(23));
    expect(github.writes.length).toBeLessThanOrEqual(100);
  });

  it("only counts beyond 10,000 reports, and writes nothing beyond the last limit", async () => {
    await setting({ MAX_ACCEPTED_PER_DAY: "5", MAX_COUNTED_PER_DAY: "8" });
    await take(...Array.from({ length: 5 }, () => unlike("Many")));
    await pass(2 * MINUTE);
    expect(state().count).toBe(5);
    await take(unlike("Many"), unlike("Other"), unlike("Many"));
    expect(await rows("SELECT count, dirty FROM issues")).toEqual([{ count: 7, dirty: 0 }]);
    await take(unlike("Many"));
    const all = () => Promise.all(["issues", "seen", "daily"].map((t) => rows(`SELECT * FROM ${t}`)));
    const before = await all();
    expect(before[2]).toMatchObject([{ accepted: 8 }]);
    await take(unlike("Many"), unlike("Many"), unlike("Other"));
    expect(await all()).toEqual(before);
    await pass(12 * HOUR);
    expect(github.writes).toHaveLength(1);
    await take(unlike("Many"));
    await pass(2 * HOUR);
    expect(state().count).toBe(9);
  });
});
