import { expect, it } from "vitest";
import { STAGING } from "../reports.ts";
import { attack, STAGING_BUDGET } from "./meter.ts";
import { setting, setUp } from "./relay.ts";

setUp();

// Production has 80,000 of the 100,000 rows of the account, see budget.test.ts. So both stay within them on the same days.
it.each([
  ["with 10 errors, all day long", 10, 288], ["with 50 errors, all day long", 50, 288], ["with 50 errors, in the first hour", 50, 12],
])("G4: two days of attack on the trial environment %s: what production leaves is enough", async (name, errors, steps) => {
  expect(Number(STAGING.MAX_COUNTED_PER_DAY)).toBeGreaterThan(0);
  await setting(STAGING);
  // Without its place in the US, which workerd does not have. The ledger does not look at it.
  await attack(`on the trial environment ${name}`, errors, steps, STAGING_BUDGET);
}, 120_000);
