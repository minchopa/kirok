import { it } from "vitest";
import { attack } from "./meter.ts";
import { setUp } from "./relay.ts";

setUp();

// Forty of these find no room for an issue and stay without a number.
it.each([
  ["with 50 errors, all day long", 50, 288], ["with 50 errors, in the first hour", 50, 12],
])("G4: two days of attack %s: the second day stays within the rows of a day", attack, 120_000);
