import { expect, it, vi } from "vitest";
import { type Issue, rebuild } from "../../scripts/issues.ts";
import { KEEP_ROWS_DAYS } from "../../src/time.ts";
import { ended, unlike } from "../reports.ts";
import { alarm, DAY, github, HOUR, inside, issue, lists, pass, rows, setUp, state, take, v } from "./relay.ts";

setUp();

const shown = (): Issue[] => github.issues.map((i) => ({ ...i, updated_at: i.updatedAt, labels: i.labels.map((name) => ({ name })) }));
const run = (sql: string[]) => inside((_, ctx) => { for (const s of sql) ctx.storage.sql.exec(s); });
const LEFT_OUT = ({ next_at, ...r }: any) => r;

it("puts back what the ledger knew", async () => {
  await take(unlike("A"), unlike("A", v(25)), unlike("B"), ended(5, 11));
  await pass(2 * HOUR);
  // Issues are made in no order of their own.
  const no = (name: string) => github.issues.findIndex((i) => i.body!.includes(`kirok.${name}.m`)) + 1;
  const a = no("A"), b = no("B");
  issue(b).state = "closed";
  await take(unlike("B"));
  await pass(2 * HOUR);
  const before = await rows("SELECT * FROM issues ORDER BY fp");
  expect(before).toHaveLength(3);
  expect(before.map((r) => r.dirty)).toEqual([0, 0, 0]);

  const { sql, left } = rebuild(shown(), KEEP_ROWS_DAYS, Date.now());
  expect([sql.length, left]).toEqual([3, []]);
  await rows("DELETE FROM issues");
  await run(sql);
  expect((await rows("SELECT * FROM issues ORDER BY fp")).map(LEFT_OUT)).toEqual(before.map(LEFT_OUT));

  // It goes on from there: no looking for issues, no new one, and the closed one opens for a higher version only.
  const looked = lists().length;
  await take(unlike("A"), unlike("B"));
  await pass(DAY + 2 * HOUR);
  expect([state(a).count, state(b).count, issue(b).state]).toEqual([3, 3, "closed"]);
  await take(unlike("B", v(25)));
  await alarm();
  await pass(2 * HOUR);
  expect([state(b).count, issue(b).state, github.issues.length, lists().length]).toEqual([4, "open", 3, looked]);
});

it("changes nothing that is there, and leaves out what is old, double or edited", async () => {
  await take(unlike("A"), unlike("B"), unlike("C"));
  await pass(2 * HOUR);
  const all = shown();
  await run(rebuild(all.map((i) => ({ ...i, number: i.number + 100 })), KEEP_ROWS_DAYS, Date.now()).sql);
  expect(await rows("SELECT issue_no FROM issues ORDER BY issue_no")).toEqual([1, 2, 3].map((issue_no) => ({ issue_no })));

  all[1]!.body = all[1]!.body!.replace('"count":1', '"count":"1"');
  all.push({ ...all[0]!, number: 9, updated_at: "2031-03-11T00:00:00Z" });
  const { sql, left } = rebuild(all, KEEP_ROWS_DAYS, Date.now());
  expect(left.map((i) => i.number)).toEqual([2]);
  await rows("DELETE FROM issues");
  await run(sql);
  expect(await rows("SELECT issue_no FROM issues ORDER BY issue_no")).toEqual([{ issue_no: 3 }, { issue_no: 9 }]);
  vi.setSystemTime(Date.now() + KEEP_ROWS_DAYS * DAY);
  expect(rebuild(all, KEEP_ROWS_DAYS, Date.now()).sql).toEqual([]);
});
