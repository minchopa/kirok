import { expect, it } from "vitest";
import { fingerprint } from "../../src/schema.ts";
import { report } from "../reports.ts";
import { attack, meter, metered } from "./meter.ts";
import { DAY, inside, MINUTE, pass, rows, setUp } from "./relay.ts";

setUp();

it("a report writes three rows, and one more is deleted a day later", async () => {
  await meter();
  const accept = async (...r: ReturnType<typeof report>[]) => {
    for (const x of r) await inside(async (l) => l.accept(x, await fingerprint(x), `${Math.random()}`));
    return metered();
  };
  const r = report();
  // The row, its place in the index, the day, the reportId, the alarm.
  expect(await accept(r)).toEqual({ sql: 4, alarms: 1, all: 5 });
  expect(await accept(report())).toEqual({ sql: 3, alarms: 0, all: 3 });
  expect(await accept(r, r, r)).toEqual({ sql: 0, alarms: 0, all: 0 });
  await pass(2 * MINUTE);
  await metered();
  await pass(2 * DAY);
  console.info(`rows written to forget 2 reports: ${JSON.stringify(await metered())}`);
  expect(await rows("SELECT * FROM seen")).toEqual([]);
});

it.each([
  ["with known errors, all day long", 10, 288], ["with known errors, in the first hour", 10, 12],
])("G4: two days of attack %s: the second day stays within the rows of a day", attack, 120_000);
