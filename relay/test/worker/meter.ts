import { runInDurableObject } from "cloudflare:test";
import { expect, vi } from "vitest";
import { fingerprint } from "../../src/schema.ts";
import { letters, unlike } from "../reports.ts";
import { DAY, github, inside, ledger, MINUTE, pass, rows } from "./relay.ts";

/** An account may write this many rows a day for free, and everything stops beyond: both environments together. */
const ACCOUNT = 100_000;
/** For production. The rest is for the trial environment, which may be attacked on the same days. */
export const BUDGET = 80_000;
export const STAGING_BUDGET = ACCOUNT - BUDGET;

/** Counts as Cloudflare bills: rows written by SQL, deleted ones and those of an index too, and one for every setAlarm. */
export const meter = () => inside((l, ctx) => {
  const n = { sql: 0, alarms: 0 };
  l.meter = n;
  const { sql, storage } = { sql: ctx.storage.sql, storage: ctx.storage };
  const exec = sql.exec.bind(sql);
  l.sql = {
    exec(query: string, ...values: unknown[]) {
      const c = exec(query, ...values as never[]);
      const before = c.rowsWritten;
      n.sql += before;
      const { toArray, one } = c;
      const late = (f: () => unknown) => () => { const r = f.call(c); n.sql += c.rowsWritten - before; return r; };
      return Object.assign(Object.create(c), { toArray: late(toArray), one: late(one) });
    },
  };
  l.setAlarm = (at: number) => { l.alarmAt = at; n.alarms++; void storage.setAlarm(at); };
});
export const metered = async () => {
  const n: { sql: number; alarms: number } = await inside((l) => ({ ...l.meter }));
  await inside((l) => { l.meter.sql = 0; l.meter.alarms = 0; });
  return { ...n, all: n.sql + n.alarms };
};

/** Two days on which anybody sends more than is counted, about [errors] known errors in the first [steps] times five minutes. */
export async function attack(name: string, errors: number, steps: number, budget = BUDGET): Promise<void> {
  vi.setSystemTime(Date.parse("2031-03-11T00:00:00Z"));
  await meter();
  const counted: number = await inside((l) => Number(l.env.MAX_COUNTED_PER_DAY));
  // More than is counted, of the errors that got an issue, and new ones in between.
  const perDay = counted + 3000;
  const known = await Promise.all(Array.from({ length: errors }, async (_, i) => { const r = unlike(`Known${letters(i)}`); return [r, await fingerprint(r)] as const; }));
  let sender = 0;
  const days = [];
  for (let day = 0; day < 2; day++) {
    for (let step = 0; step < steps; step++) {
      const fresh = await Promise.all(Array.from({ length: 2 }, async (_, i) => { const r = unlike(`N${letters(day)}x${letters(step)}x${letters(i)}`); return [r, await fingerprint(r)] as const; }));
      await runInDurableObject(ledger(), async (l) => {
        for (let i = 0; i < Math.ceil(perDay / steps); i++) {
          const [r, fp] = i < 2 ? fresh[i]! : known[i % known.length]!;
          expect(await l.accept({ ...r, reportId: crypto.randomUUID() }, fp, `${sender++}`)).toBe(0);
        }
      });
      await pass(5 * MINUTE - 1);
      vi.setSystemTime(Date.now() + 1);
    }
    await pass(Date.parse("2031-03-12T00:00:00Z") + day * DAY - Date.now() - 1);
    expect(await rows("SELECT accepted FROM daily")).toEqual([{ accepted: counted }]);
    days.push(await metered());
    vi.setSystemTime(Date.now() + 1);
  }
  console.info(`rows written on two days of attack ${name}: ${JSON.stringify(days)}`);
  expect(days[1]!.all).toBeLessThanOrEqual(budget);
  expect(days[1]!.all).toBeGreaterThan(days[0]!.all);
  expect(github.of("POST", /\/issues$/).length).toBeLessThanOrEqual(20);
  expect(github.writes.length).toBeLessThanOrEqual(100);
}
