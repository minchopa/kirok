import { spawnSync } from "node:child_process";
import { chmodSync, closeSync, existsSync, mkdtempSync, openSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { type Issue, rebuild, sort } from "../../scripts/issues.ts";
import { labels, render, stateOf, title } from "../../src/body.ts";
import { fingerprint } from "../../src/schema.ts";
import * as before from "../issue-before-abi.ts";
import { unlike } from "../reports.ts";

const REPO = "someone/reports";
const DAY = 86_400_000;
const daysAgo = (n: number) => new Date(Date.now() - n * DAY).toISOString().slice(0, 10);

/** Stands in for the GitHub command line: the only `gh` on the path of the scripts. Anything it does not expect is an error. */
const FAKE = String.raw`
const { readFileSync, writeFileSync, appendFileSync } = require("node:fs");
const dir = process.env.FAKE_DIR, args = process.argv.slice(2);
appendFileSync(dir + "/calls", JSON.stringify(args) + "\n");
const issues = JSON.parse(readFileSync(dir + "/issues.json", "utf8"));
const later = JSON.parse(readFileSync(dir + "/later.json", "utf8"));
const out = (v) => process.stdout.write(JSON.stringify(v));
const [a, b, c] = args;
let m;
if (args.join(" ") === "api --method GET --paginate --slurp repos/${REPO}/issues?labels=auto-report&state=all&per_page=100") {
  out([issues.slice(0, 2), issues.slice(2)]);
} else if (args.length === 4 && [a, b, c].join(" ") === "api --method GET" && (m = /^repos\/someone\/reports\/issues\/([0-9]+)$/.exec(args[3]))) {
  const i = later[m[1]] ?? issues.find((x) => x.number === Number(m[1]));
  if (!i || i === "gone") process.exit(1);
  out(i);
} else if (args.length === 6 && a === "issue" && b === "delete" && args.slice(3).join(" ") === "--repo ${REPO} --yes") {
  writeFileSync(dir + "/issues.json", JSON.stringify(issues.filter((x) => x.number !== Number(c))));
} else { process.stderr.write("unexpected: " + args.join(" ")); process.exit(64); }
`;

let dir: string;
beforeEach(() => {
  dir = mkdtempSync(join(tmpdir(), "relay-gh-"));
  writeFileSync(join(dir, "gh"), `#!${process.execPath}\n${FAKE}`);
  chmodSync(join(dir, "gh"), 0o755);
});
afterEach(() => rmSync(dir, { recursive: true }));

async function made(number: number, last: string, set: Partial<Issue> = {}): Promise<Issue> {
  const r = unlike(`Class${"x".repeat(number)}`);
  const s = stateOf(r, await fingerprint(r), last);
  return { number, title: title(s), body: render(s), state: "open", updated_at: `${last}T10:00:00Z`, labels: labels(s.fault).map((name) => ({ name })), ...set };
}

function run(script: string, args: string[], issues: Issue[], o: { input?: string; typed?: string; stdin?: number; later?: Record<number, unknown> } = {}) {
  writeFileSync(join(dir, "issues.json"), JSON.stringify(issues));
  writeFileSync(join(dir, "later.json"), JSON.stringify(o.later ?? {}));
  rmSync(join(dir, "calls"), { force: true });
  // Nothing else on the path, and nothing of who is logged in here.
  const command = [process.execPath, join(import.meta.dirname, "../../scripts", script), ...args];
  const env = { PATH: dir, FAKE_DIR: dir, HOME: dir, SHELL: "/bin/sh", TERM: "dumb" };
  const io = { env, encoding: "utf8", timeout: 20_000 } as const;
  // For what is typed there is a real terminal, made by `script` of util-linux. \x04 is Ctrl+D.
  const r = o.typed !== undefined
    ? spawnSync("/usr/bin/script", ["-qec", command.map((c) => `'${c}'`).join(" "), "/dev/null"], { ...io, input: o.typed })
    : spawnSync(command[0]!, command.slice(1), o.stdin === undefined ? { ...io, input: o.input ?? "" } : { ...io, stdio: [o.stdin, "pipe", "pipe"] });
  if (r.error) throw r.error;
  const calls: string[][] = existsSync(join(dir, "calls")) ? readFileSync(join(dir, "calls"), "utf8").trim().split("\n").map((l) => JSON.parse(l)) : [];
  return {
    status: r.status, out: r.stdout, err: r.stderr, calls, deleted: calls.filter((c) => c[0] === "issue").map((c) => Number(c[2])),
    left: (JSON.parse(readFileSync(join(dir, "issues.json"), "utf8")) as Issue[]).map((i) => i.number),
  };
}

/** Issues that look old to somebody in a hurry, none of which may be deleted. */
async function doubtful(): Promise<Issue[]> {
  const old = daysAgo(200);
  const n = async (no: number, f: (i: Issue) => Partial<Issue>) => { const i = await made(no, old); return { ...i, ...f(i) }; };
  return Promise.all([
    n(20, () => ({ labels: [{ name: "domain:db" }] })),
    n(21, (i) => ({ body: i.body!.replace(/<!-- fp:.*-->/, "") })),
    n(22, (i) => ({ body: i.body!.replaceAll(old, "2031-13-01") })),
    n(23, (i) => ({ body: i.body!.replaceAll(`"last":"${old}"`, '"last":""') })),
    n(24, (i) => ({ body: i.body!.replace(/```json[\s\S]*?```/, "") })),
    n(25, () => ({ title: "[auto] error db/other 00000000" })),
    n(26, () => ({ pull_request: {} })),
    n(27, () => ({ body: null })),
    n(28, (i) => ({ body: i.body!.replaceAll(old, daysAgo(-3)) })),
    n(29, (i) => ({ body: i.body!.replace(`| 마지막 본 날 | ${old} |`, `| 마지막 본 날 | ${daysAgo(1)} |`) })),
    n(30, () => ({ title: "Notes of the owner" })),
  ]);
}

describe("expiring", () => {
  it("lists from day 80 on, and only reads", async () => {
    const issues = [await made(1, daysAgo(79)), await made(2, daysAgo(80)), await made(3, daysAgo(90)), await made(4, daysAgo(91), { state: "closed" }), ...await doubtful()];
    const r = run("expiring.ts", [REPO], issues);
    expect([r.status, r.err]).toEqual([0, ""]);
    expect(r.out).toContain("이슈 3개");
    expect(r.out.match(/^#[0-9]+  .*(?=  ")/gm)?.slice(0, 3)).toEqual(["#4  91일 지남, 지울 때가 됨", "#3  90일 지남, 1일 뒤 지울 대상", "#2  80일 지남, 11일 뒤 지울 대상"]);
    expect(r.out).not.toContain("#1 ");
    for (let n = 20; n <= 30; n++) expect(r.out).toContain(`#${n}  확인 필요`);
    expect(r.calls).toHaveLength(1);
    expect(r.calls[0]!.slice(0, 3)).toEqual(["api", "--method", "GET"]);
  });
});

describe("purge", () => {
  const old = async () => [await made(1, daysAgo(89)), await made(2, daysAgo(90)), await made(3, daysAgo(91)), await made(4, daysAgo(400), { state: "closed" })];

  it("shows a list and deletes nothing unless asked", async () => {
    for (const input of ["", `${REPO} 2\n`]) {
      const r = run("purge.ts", [REPO], [...await old(), ...await doubtful()], { input });
      expect([r.status, r.deleted, r.calls.length]).toEqual([0, [], 1]);
      expect(r.out).toContain("이슈 2개");
      expect(r.out).toContain("목록만 보였습니다");
    }
  });

  it.each(["\x04", "\n", "y\n", "yes\n", `${REPO}\n`, `${REPO} 3\n`, "someone/other 2\n"])("deletes nothing for the answer %j", async (typed) => {
    const r = run("purge.ts", [REPO, "--delete"], await old(), { typed });
    expect([r.status, r.deleted, r.left]).toEqual([1, [], [1, 2, 3, 4]]);
    // It was asked for, and refused for what it says.
    expect(r.out).toContain("입력이 달라 아무것도 지우지 않았습니다");
  });

  it("takes the right answer from a terminal only", async () => {
    const answer = `${REPO} 2\n`;
    writeFileSync(join(dir, "answer"), answer);
    const file = openSync(join(dir, "answer"), "r"), nothing = openSync("/dev/null", "r");
    for (const o of [{ input: answer }, { stdin: file }, { stdin: nothing }]) {
      const r = run("purge.ts", [REPO, "--delete"], await old(), o);
      expect([r.status, r.calls, r.left]).toEqual([1, [], [1, 2, 3, 4]]);
      expect(r.err).toContain("터미널에서 직접");
    }
    closeSync(file);
    closeSync(nothing);
    // Also with nothing to delete: whoever set this up is to learn of it at once.
    expect(run("purge.ts", [REPO, "--delete"], [], { input: answer }).status).toBe(1);
  });

  it("deletes what is over 90 days and nothing doubtful", async () => {
    const issues = [...await old(), ...await doubtful()];
    const r = run("purge.ts", [REPO, "--delete"], issues, { typed: `${REPO} 2\n` });
    expect(r.status).toBe(0);
    expect(r.deleted.sort()).toEqual([3, 4]);
    expect(r.left).toEqual(issues.map((i) => i.number).filter((n) => n !== 3 && n !== 4));
  });

  it("looks again before each one", async () => {
    const issues = await Promise.all([1, 2, 3, 4, 5].map((n) => made(n, daysAgo(100))));
    const later = { 1: await made(1, daysAgo(0)), 2: { ...issues[1], body: "edited" }, 3: "gone", 4: { ...issues[3], number: 5 } };
    const r = run("purge.ts", [REPO, "--delete"], issues, { typed: `${REPO} 5\n`, later });
    expect([r.status, r.deleted]).toEqual([1, [5]]);
    expect(r.out).toContain("1개를 지웠고 4개가 남았습니다");
  });
});

describe("rebuild", () => {
  it("prints nothing but SQL, for the last 30 days", async () => {
    const r = run("rebuild.ts", [REPO], [await made(1, daysAgo(0)), await made(2, daysAgo(29), { state: "closed" }), await made(3, daysAgo(30)), await made(4, daysAgo(1), { body: "edited" })]);
    expect([r.status, r.calls.length]).toEqual([0, 1]);
    const lines = r.out.trimEnd().split("\n");
    expect(lines).toHaveLength(2);
    for (const l of lines) expect(l).toMatch(/^INSERT INTO issues\(fp,.*\) VALUES\('[0-9a-f]{16}',.*\) ON CONFLICT DO NOTHING;$/);
    expect(r.err).toContain("#4");
  });
});

it("an issue from before the table of devices had the processor is sorted and put back like any other", () => {
  const issue: Issue = { number: 1, title: before.TITLE, body: before.BODY, state: "open", updated_at: "2026-12-24T10:00:00Z", labels: [{ name: "auto-report" }] };
  const after = (days: number) => Date.parse("2026-12-24T12:00:00Z") + days * DAY;
  expect(sort([issue], 91, after(91))).toEqual({ old: [{ issue, days: 91 }], unclear: [] });
  const { sql, left } = rebuild([issue], 30, after(1));
  expect([sql.length, left]).toEqual([1, []]);
  expect(sql[0]).toContain('"36 samsung SM-X000":5');
});

it.each(["expiring.ts", "purge.ts", "rebuild.ts"])("%s wants a repository by name, and knows its options", (script) => {
  for (const args of [[], ["reports"], [REPO, "x/y"], [REPO, "--force"], ["--repo", REPO], ["a/b?c"], ["../x/y"]]) {
    const r = run(script, args, []);
    expect([r.status, r.calls]).toEqual([2, []]);
  }
  // An answer that is not a list of pages is not "no issues".
  writeFileSync(join(dir, "gh"), `#!${process.execPath}\nprocess.stdout.write('{"message":"Not Found"}');`);
  expect(run(script, [REPO], []).status).toBe(1);
});
