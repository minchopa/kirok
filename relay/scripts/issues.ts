import { columns, markOf, readState, type State } from "../src/body.ts";
import { DAY, dayStart } from "../src/time.ts";

/** An issue as `gh api` prints it. Nothing in it is certain: it can be anybody's, and edited. */
export interface Issue {
  number: number;
  title?: string | null;
  body?: string | null;
  state?: string;
  updated_at?: string;
  labels?: ({ name?: string } | string)[];
  pull_request?: unknown;
}

/** With this many days since the error last occurred the owner deletes the issue. */
export const KEEP_DAYS = 90;
export const WARN_DAYS = 80;

/** Whether the relay made the issue, as far as one can tell from outside: label, mark and title agree. */
export function ofRelay(i: Issue): boolean {
  const fp = markOf(i.body ?? "");
  return !i.pull_request && Number.isInteger(i.number) && !!i.labels?.some((l) => (typeof l === "string" ? l : l.name) === "auto-report") &&
    fp !== null && !!i.title?.startsWith("[auto] ") && i.title.endsWith(` ${fp.slice(0, 8)}`);
}

/** Whole days since the day on which the error last occurred, or null if the issue does not say it clearly. */
export function age(i: Issue, now: number): number | null {
  const last = readState(i.body ?? "")?.last;
  const start = last === undefined ? null : dayStart(last);
  // What the person who reads the issue sees has to say the same.
  if (start === null || start > now || !i.body!.includes(`| 마지막 본 날 | ${last} |`)) return null;
  return Math.floor((now - start) / DAY);
}

export interface Sorted { old: { issue: Issue; days: number }[]; unclear: Issue[] }

/** The issues of the relay from [days] days on, the oldest first, and those somebody has to look at. */
export function sort(issues: Issue[], days: number, now: number): Sorted {
  const r: Sorted = { old: [], unclear: [] };
  for (const issue of issues) {
    const a = ofRelay(issue) ? age(issue, now) : null;
    if (a === null) r.unclear.push(issue);
    else if (a >= days) r.old.push({ issue, days: a });
  }
  r.old.sort((a, b) => b.days - a.days);
  return r;
}

/** SQL that puts the errors of [issues] into an empty ledger. What the ledger already knows stays as it is. */
export function rebuild(issues: Issue[], keepDays: number, now: number): { sql: string[]; left: Issue[] } {
  const sql: string[] = [], left: Issue[] = [];
  const done = new Set<string>();
  // Of two issues for one error the relay uses the one that changed last, so it is the one here.
  const byChange = [...issues].sort((a, b) => ((a.updated_at ?? "") < (b.updated_at ?? "") ? 1 : -1));
  for (const i of byChange) {
    const s = ofRelay(i) ? readState(i.body ?? "") : null;
    const days = age(i, now);
    if (s === null || days === null) {
      left.push(i);
    } else if (days < keepDays && !done.has(s.fp)) {
      done.add(s.fp);
      sql.push(insert(s, i));
    }
  }
  return { sql, left };
}

function insert(s: State, i: Issue): string {
  const row = {
    ...columns(s), issue_no: i.number, closed_max_version: i.state === "closed" ? s.maxVersion : null, dirty: 0, creating: 0, wanted: null,
    shown_version: s.maxVersion, shown_count: s.count, next_at: 0,
  };
  const value = (v: string | number | null) => (typeof v === "string" ? `'${v.replaceAll("'", "''")}'` : String(v));
  return `INSERT INTO issues(${Object.keys(row).join()}) VALUES(${Object.values(row).map(value).join()}) ON CONFLICT DO NOTHING;`;
}
