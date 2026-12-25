import { expect, it, onTestFinished } from "vitest";
import { readState } from "../../src/body.ts";
import { report } from "../reports.ts";
import { withGitHub } from "./relay.ts";

it("brings a hundred reports to GitHub as one issue, by an alarm that runs by itself after a minute", async () => {
  const r = await withGitHub();
  onTestFinished(r.close);
  const statuses = await Promise.all(Array.from({ length: 100 }, () => r.server.fetch("/v1/report", {
    method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(report({ domain: "summary" })),
  }).then((x) => x.status)));
  expect(new Set(statuses)).toEqual(new Set([202]));
  const mine = () => r.github.issues.filter((i) => i.title.includes(" summary/"));
  for (let i = 0; i < 90 && mine().length === 0; i++) await new Promise((done) => setTimeout(done, 1000));
  expect(mine()).toHaveLength(1);
  expect(readState(mine()[0]!.body!)!.count).toBe(100);
  expect(r.github.problems).toEqual([]);
  expect(r.github.issues).toHaveLength(1);
  expect(r.server.getLogs()).toEqual([]);
}, 100_000);
