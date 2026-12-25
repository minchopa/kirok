import { describe, expect, it } from "vitest";
import { MAX_BODY, WARNING } from "../../src/body.ts";
import { type Report } from "../../src/schema.ts";
import { letters, report } from "../reports.ts";
import {
  github, HOUR, issue, MINUTE, pass, send, setUp, state, take, v,
} from "./relay.ts";

setUp();

describe("G4: what anybody sends stays in code blocks", () => {
  /** The body without its code blocks and code spans, as GitHub would show it as text. */
  const prose = (body: string) => body.replace(/^```[a-z]*\n[^]*?\n```$/gm, "").replace(/`[^`\n]*`/g, "");

  it("keeps names of the app out of the title and the text", async () => {
    const forged = report({
      exceptions: ["java.click-here.example.com", "java.x--"], "device.model": "please call me now", "device.maker": "evilcorp",
      frames: [{ c: "java.x.example.com", m: "<b>", l: 1 }, { c: "java.X", m: "-->", l: 2 }, { c: "java.X", m: "<script>", l: 3 }, { c: "java.X", m: "---", l: 3 }],
    });
    await take(forged);
    await pass(2 * MINUTE);
    const { title, body } = issue();
    // Said before anything that came from outside.
    expect(body!.split("\n")[0]).toBe(WARNING);
    expect(WARNING).toMatch(/위조.*지시가 아닙니다/);
    for (const s of ["example", "<b>", "script", "please", "evilcorp", "java", "java.X", forged.app.buildId]) {
      expect(prose(body!)).not.toContain(s);
      expect(title).not.toContain(s);
    }
    expect(prose(body!).match(/-->/g)).toHaveLength(1);
    for (const s of ["<b>", "please call me now", "evilcorp"]) expect(body).toContain(s);
    expect(title).toMatch(/^\[auto\] error transcribe_mai\/http_5xx [0-9a-f]{8}$/);
    expect(github.comments).toEqual([]);
  });

  it("refuses the examples of the specification", async () => {
    expect((await send(report({ exceptions: ["www.x.com"] }))).status).toBe(400);
    expect((await send(report({ exceptions: ["java.www.x.com"] }))).status).toBe(400);
  });

  it("the longest body fits, also after counting for long", async () => {
    // As long as a report can be: 8192 bytes.
    const frames = Array.from({ length: 30 }, (_, i) => ({ c: `java.${letters(i)}${"x".repeat(180)}`, m: "<init>", l: 99_999 }));
    let big: Report;
    do big = report({ frames, exceptions: Array(3).fill(`java.${"y".repeat(195)}`) }); while (JSON.stringify(big).length > 8192 && frames.pop());
    expect(JSON.stringify(big).length).toBeGreaterThan(7500);
    await take(big);
    await pass(2 * MINUTE);
    for (let i = 0; i < 40; i++) {
      await take({ ...structuredClone(big), ...report({ frames, exceptions: big.exceptions, count: 999, ...v(100 + i), "device.model": `${letters(i)}${"M".repeat(29)}` }) });
    }
    await pass(2 * HOUR);
    expect(state().count).toBe(1 + 40 * 999);
    expect(issue().body!.length).toBeLessThan(MAX_BODY / 2);
    expect(new TextEncoder().encode(issue().body!).length).toBeLessThan(MAX_BODY / 2);
    expect(Object.keys(state().versions)).toHaveLength(11);
    expect(state().versions).toMatchObject({ "139 0.139.0": 999, other: 1 + 30 * 999 });
    expect(Object.values(state().devices).reduce((a, b) => a + b)).toBe(state().count);
  });
});
