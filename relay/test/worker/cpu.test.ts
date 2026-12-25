import { expect, it, vi } from "vitest";
import { stateOf, readState, render } from "../../src/body.ts";
import { GitHub } from "../../src/github.ts";
import { fingerprint, parse } from "../../src/schema.ts";
import { letters, report, unlike } from "../reports.ts";
import { alarm, DAY, env, github, inside, MINUTE, rows, setUp, take } from "./relay.ts";

setUp();

/** What an invocation may compute on Workers Free, in ms. Here nothing is waited for, so the time that passes is computing. */
const LIMIT = 10;

async function each(name: string, times: number, f: (i: number) => unknown): Promise<number> {
  const t: number[] = [];
  // The clock of workerd goes in whole milliseconds, so in groups of ten.
  for (let i = 0; i < times; i += 10) {
    const start = performance.now();
    for (let k = 0; k < 10; k++) await f(i + k);
    t.push((performance.now() - start) / 10);
  }
  const mean = t.reduce((a, b) => a + b) / t.length;
  console.info(`computing, ${name}: ${mean.toFixed(2)} ms each, the first ten ${t[0]!.toFixed(2)}, the slowest ten ${Math.max(...t).toFixed(2)}`);
  return mean;
}

const pages = (issues: number) => Array.from({ length: issues / 100 }, (_, p) => JSON.stringify({ data: { repository: { issues: {
  nodes: Array.from({ length: 100 }, (_, i) => ({
    number: p * 100 + i, title: `[auto] error transcribe_ondevice/converted_too_large ${(p * 100 + i).toString(16).padStart(8, "0")}`, updatedAt: "2031-03-10T11:00:00Z",
  })),
  pageInfo: { hasNextPage: p + 1 < issues / 100, endCursor: "Y3Vyc29yOnYyOpK5MjAzMS0wMy0xMFQxMTowMDowMFrOAAAAAA==" },
} } } }));

const longest = () => report({
  frames: Array.from({ length: 30 }, (_, i) => ({ c: `java.${letters(i)}${"x".repeat(180)}`, m: "<init>", l: 99_999 })), exceptions: Array(3).fill("java.lang.Error"),
});

it.each([900, 2000])("reads the titles of %i issues well within the limit", async (n) => {
  const texts = pages(n);
  let page = 0;
  vi.mocked(fetch).mockImplementation(async () => new Response(texts[page++ % texts.length]));
  const gh = new GitHub(env, { token: () => "t", keepToken: () => {}, saved: async () => {} });
  const mean = await each(`list of ${n} issues`, 100, async () => expect(await gh.list()).toHaveLength(n));
  expect(mean).toBeLessThan(LIMIT / 2);
});

it("a whole alarm with 900 issues to read and five of the longest to make", async () => {
  const texts = pages(900);
  let page = 0, no = 0;
  vi.mocked(fetch).mockImplementation(async (url) =>
    String(url).endsWith("/graphql") ? new Response(texts[page++ % texts.length]) : String(url).endsWith("/access_tokens")
      ? Response.json({ token: "t" }) : Response.json({ number: ++no, title: "x", body: "y".repeat(16_000), state: "open" }, { status: 201 }));
  const t: number[] = [];
  for (let day = 0; day < 10; day++) {
    // Each with a new token, so with a signature as well.
    await take(...Array.from({ length: 5 }, (_, i) => ({ ...longest(), kind: "error", exceptions: [`java.${letters(day)}x${letters(i)}`] })));
    // Past the alarm that deletes the ids of the day before.
    vi.setSystemTime(Date.now() + MINUTE);
    const start = performance.now();
    await alarm();
    t.push(performance.now() - start);
    expect(await rows("SELECT count(*) AS n FROM issues WHERE issue_no IS NULL")).toEqual([{ n: 0 }]);
    vi.setSystemTime(Date.now() + DAY);
  }
  console.info(`computing, whole alarms, the test around them included: ${t.map((x) => x.toFixed(0)).join(", ")} ms`);
  // The middle one: this shows what an alarm costs, not that every one stays below the limit. That is for the dashboard.
  expect(t.sort((a, b) => a - b)[5]).toBeLessThan(LIMIT);
  expect(github.calls).toEqual([]);
});

it("takes the longest report well within the limit", async () => {
  const text = JSON.stringify(longest());
  expect(text.length).toBeGreaterThan(6000);
  expect(await each(`checking a report of ${text.length} bytes`, 500, async () => fingerprint(parse(text)!))).toBeLessThan(LIMIT / 4);
  const r = unlike("Cpu");
  const fp = await fingerprint(r);
  await inside((l) => each("counting a report", 500, (i) => l.accept({ ...r, reportId: crypto.randomUUID() }, fp, `${i}`)));
  const s = stateOf(longest(), fp, "2031-03-10");
  const body = render(s);
  expect(readState(body)).toEqual(s);
  await each(`writing and reading a body of ${body.length} characters`, 500, () => readState(render(s)));
});
