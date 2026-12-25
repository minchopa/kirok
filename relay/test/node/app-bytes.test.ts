import { readFileSync } from "node:fs";
import { expect, it } from "vitest";
import { fingerprint, MAX_BYTES, parse } from "../../src/schema.ts";

/** Reports as the app itself writes them, byte for byte. ReportBytesTest of the app makes the file and fails when it is old. */
const reports = readFileSync(new URL("../../../testdata/report-app-bytes.tsv", import.meta.url), "latin1").split("\n")
  .filter((l) => l !== "" && !l.startsWith("#")).map((l) => {
    const [name, print, body, ...more] = l.split("\t");
    if (!name || !print || !body || more.length) throw new Error(`not three parts: ${l.slice(0, 80)}`);
    return { name, print, body };
  });

it("has reports of every kind, up to the longest there may be", () => {
  expect(reports.length).toBeGreaterThan(100);
  expect(new Set(reports.map((r) => (JSON.parse(r.body) as { kind: string }).kind))).toEqual(new Set(["crash", "native_exit", "anr", "error"]));
  expect(Math.max(...reports.map((r) => r.body.length))).toBe(MAX_BYTES);
});

it("takes every report as the app writes it, and tells them apart like the app", async () => {
  const refused: string[] = [], apart: string[] = [];
  for (const { name, print, body } of reports) {
    const r = parse(body);
    if (r === null) refused.push(name);
    else if ((await fingerprint(r)) !== print) apart.push(name);
  }
  expect({ refused, apart }).toEqual({ refused: [], apart: [] });
});
