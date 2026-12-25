import { describe, expect, it } from "vitest";
import { report, unlike } from "../reports.ts";
import {
  DAY, die, github, HOUR, issue, MINUTE, pass, rows, setUp, state, take, v,
} from "./relay.ts";

setUp();

describe("G3: closed issues", () => {
  const closedAt24 = async () => {
    await take(report(v(24)));
    await pass(2 * MINUTE);
    issue().state = "closed";
  };

  it("stays closed for the same and for lower versions, which are counted", async () => {
    await closedAt24();
    await take(report(v(24)), report({ ...v(24), count: 50 }));
    await pass(2 * DAY);
    expect(issue().state).toBe("closed");
    expect(state().count).toBe(52);
    expect(github.comments).toEqual([]);
    expect(github.of("PATCH", /./).every((c) => !("state" in c.body))).toBe(true);
    expect(await rows("SELECT closed_max_version FROM issues")).toEqual([{ closed_max_version: 24 }]);
  });

  it("is written at most once a day", async () => {
    await closedAt24();
    for (let i = 0; i < 72; i++) {
      await take(report(v(24)));
      await pass(HOUR);
    }
    expect(github.of("PATCH", /./).length).toBeLessThanOrEqual(4);
    expect(github.of("PATCH", /./).length).toBeGreaterThanOrEqual(3);
    expect(issue().state).toBe("closed");
  });

  it("opens again for a higher version, soon and with a comment", async () => {
    await closedAt24();
    await take(report(v(24)));
    await pass(2 * HOUR);
    expect(issue().state).toBe("closed");
    await take(report(v(25)));
    await pass(2 * MINUTE);
    expect(issue().state).toBe("open");
    expect(github.comments).toEqual([{ issue: 1, body: "재발: v0.25.0 (25)" }]);
    expect(await rows("SELECT closed_max_version FROM issues")).toEqual([{ closed_max_version: null }]);
  });

  it("opens again when the higher version came before the relay knew that it was closed", async () => {
    await take(report(v(24)));
    await pass(2 * MINUTE);
    await take(report(v(25)));
    issue().state = "closed";
    await pass(2 * HOUR);
    expect(issue().state).toBe("open");
    expect(github.comments.map((c) => c.body)).toEqual(["재발: v0.25.0 (25)"]);
  });

  it("stays closed when closed after the higher version was shown", async () => {
    await take(report(v(24)));
    await pass(2 * MINUTE);
    await take(report(v(25)));
    await pass(2 * HOUR);
    issue().state = "closed";
    await take(report(v(25)));
    await pass(2 * DAY);
    expect(issue().state).toBe("closed");
  });

  it("notices that the owner opened it again", async () => {
    await closedAt24();
    await take(report(v(24)));
    await pass(2 * DAY);
    issue().state = "open";
    await take(report({ ...v(24), count: 9 }));
    await pass(2 * DAY);
    expect(state().count).toBe(11);
    expect(await rows("SELECT closed_max_version FROM issues")).toEqual([{ closed_max_version: null }]);
  });

  it("an alarm that dies while opening it again still opens it", async () => {
    for (const when of ["before", "after"] as const) {
      const n = github.issues.length + 1;
      const again = (code: number) => unlike(`Closed${when}`, v(code));
      await take(again(24));
      await pass(2 * MINUTE);
      issue(n).state = "closed";
      await take(again(25));
      github[when] = (c) => { if (c.method === "PATCH") return die(); };
      await pass(2 * HOUR).catch(() => {});
      github[when] = null;
      await pass(2 * HOUR);
      expect(issue(n).state).toBe("open");
      expect(state(n).count).toBe(2);
    }
  });
});
