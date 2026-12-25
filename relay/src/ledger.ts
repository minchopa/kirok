import { DurableObject } from "cloudflare:workers";
import { columns, comment, labels, markOf, merge, readState, render, type State, stateOf, title } from "./body.ts";
import { type Env, limit } from "./config.ts";
import { DAY, dayOf, dayStart, HOUR, KEEP_ROWS_DAYS, MINUTE } from "./time.ts";
import { GitHub, GitHubError, type Listed } from "./github.ts";
import type { Report } from "./schema.ts";

/** A report waits on a phone for up to 14 days and is then tried for a while. A day further back was not told by our app. */
const OLDEST_REPORT_DAYS = 15;
const SEEN_HOURS = 24;
const SEEN_PER_ALARM = 2000;
const ISSUES_PER_ALARM = 5;
/** Workers Free stops an alarm at 50 requests to other servers. */
const REQUESTS_PER_ALARM = 40;
/** Issues whose title fits that are looked into. */
const MAX_ALIKE = 3;
/** For one error: these, a new body, a comment, and a new token with a second try. */
const REQUESTS_PER_ISSUE = MAX_ALIKE + 4;
/** Errors that wait to be looked for on GitHub. More of them on one day are an attack. */
const MAX_WANTED = 50;
const FIRST_WAIT = MINUTE;
const OPEN_WAIT = HOUR;
const CLOSED_WAIT = DAY;
const FALLBACK = 10 * MINUTE;
const MAX_PAUSE = DAY;

/** A row of `issues`: the state shown by the issue, taken apart where SQL looks at it. */
type Row = {
  fp: string;
  issue_no: number | null;
  first_report: string;
  count: number;
  first_day: string;
  last_day: string;
  max_version: number;
  /** The highest version when the issue was closed. Only a higher one opens it again. */
  closed_max_version: number | null;
  dirty: number;
  /**
   * For a row without a number, what an issue that is found has to do with it. 0: it is from before the row was deleted, and
   * what it says is added. 1: this row asked for it, so all it says is counted here. 2: this row had a number that GitHub
   * did not find any more, or that is another error's by now; the same, if it is back.
   */
  creating: number;
  /**
   * For a row without a number: "" while it waits to be looked for, or the day on which there was no issue and no more room
   * for a new one. Null if nothing is to be done until the error occurs again.
   */
  wanted: string | null;
  tallies: string;
  /** What the body of the issue said when it was last written. */
  shown_version: number;
  shown_count: number;
  /** Not to be taken to GitHub before. */
  next_at: number;
};

/** No more writes to GitHub today. */
class Spent extends Error {}

/**
 * Every report passes this one object. The request path only touches SQLite, without waiting for anything in between, so
 * reports are counted one after the other. All of GitHub happens in the alarm, of which only one runs at a time.
 */
export class Ledger extends DurableObject<Env> {
  private readonly sql: SqlStorage;
  /** When the alarm is due, or null. Kept here because asking for it is not possible without waiting. */
  private alarmAt: number | null = null;
  /** Who sent how much in the last minute. Only in memory, under a key that is made up whenever the object starts. */
  private readonly recent = new Map<string, number[]>();
  private readonly secret = crypto.subtle.generateKey({ name: "HMAC", hash: "SHA-256" }, false, ["sign"]) as Promise<CryptoKey>;

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    // WITHOUT ROWID: a table with its own rowid writes a second row for the key.
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS issues(
        fp TEXT PRIMARY KEY, issue_no INTEGER, first_report TEXT NOT NULL, count INTEGER NOT NULL, first_day TEXT NOT NULL,
        last_day TEXT NOT NULL, max_version INTEGER NOT NULL, closed_max_version INTEGER, dirty INTEGER NOT NULL,
        creating INTEGER NOT NULL, wanted TEXT, tallies TEXT NOT NULL, shown_version INTEGER NOT NULL, shown_count INTEGER NOT NULL,
        next_at INTEGER NOT NULL
      ) WITHOUT ROWID;
      CREATE INDEX IF NOT EXISTS wanted ON issues(fp) WHERE wanted IS NOT NULL;
      CREATE TABLE IF NOT EXISTS seen(expires INTEGER NOT NULL, report_id TEXT NOT NULL, PRIMARY KEY(expires, report_id)) WITHOUT ROWID;
      CREATE TABLE IF NOT EXISTS daily(
        day TEXT PRIMARY KEY, new_issues INTEGER NOT NULL, gh_writes INTEGER NOT NULL, accepted INTEGER NOT NULL
      ) WITHOUT ROWID;
      CREATE TABLE IF NOT EXISTS token(id INTEGER PRIMARY KEY, value TEXT NOT NULL, expires INTEGER NOT NULL);
      CREATE TABLE IF NOT EXISTS pause(id INTEGER PRIMARY KEY, until INTEGER NOT NULL, failures INTEGER NOT NULL);
    `);
    ctx.blockConcurrencyWhile(async () => {
      this.alarmAt = await ctx.storage.getAlarm();
    });
  }

  // ---- Requests

  /** Counts a checked report. Returns 0, or the seconds after which this sender may try again. */
  async accept(r: Report, fp: string, ip: string): Promise<number> {
    const sender = await this.anonymous(ip);
    // No waiting from here on.
    let wake: number | null = null;
    const wait = this.ctx.storage.transactionSync(() => {
      const now = Date.now();
      if (this.seen(r.reportId, now)) return 0;
      const wait = this.throttle(sender, now);
      if (wait === 0) wake = this.count(r, fp, now);
      return wait;
    });
    // An alarm in which nothing could be written was not set again either, whatever is remembered here. Only after a minute,
    // because one that is merely a little late runs by itself.
    if (this.alarmAt !== null && this.alarmAt < Date.now() - MINUTE) this.setAlarm(Date.now());
    else if (wake !== null && (this.alarmAt === null || wake < this.alarmAt)) this.setAlarm(wake);
    return wait;
  }

  /** Returns when the alarm has to run for this report, or null if it was dropped. */
  private count(r: Report, fp: string, now: number): number | null {
    const today = dayOf(now);
    const { accepted } = this.today(today);
    // Beyond this even counting would use up the rows an account may write in a day, and then the ledger stops for all.
    if (accepted >= limit(this.env.MAX_COUNTED_PER_DAY)) return null;
    const onlyCount = accepted >= limit(this.env.MAX_ACCEPTED_PER_DAY);
    let row = this.row(fp);
    if (row && (row.last_day <= lastDayGone(now) || (row.wanted && row.wanted < today))) {
      // The alarm is late.
      this.sql.exec("DELETE FROM issues WHERE fp = ?", fp);
      row = null;
    }
    if (row === null && onlyCount) return null;
    this.sql.exec("INSERT INTO daily VALUES(?, 0, 0, 1) ON CONFLICT(day) DO UPDATE SET accepted = accepted + 1", today);
    if (row === null && this.countRows("wanted IS NOT NULL") >= MAX_WANTED) return null;
    const expires = (Math.floor(now / HOUR) + SEEN_HOURS + 1) * HOUR;
    this.sql.exec("INSERT INTO seen(expires, report_id) VALUES(?, ?)", expires, r.reportId);

    const state = stateOf(r, fp, occurred(r.day, now));
    const soon = now + FIRST_WAIT;
    if (row === null) {
      this.insert({
        ...columns(state), issue_no: null, closed_max_version: null, dirty: 1, creating: 0, wanted: "", shown_version: 0, shown_count: 0,
        next_at: soon,
      });
      return Math.min(this.unpaused(soon), expires);
    }
    const next = { ...row, ...columns(merge(toState(row), state)) };
    // Whatever has no room today goes at midnight.
    if (!onlyCount && !row.wanted) {
      if (row.closed_max_version !== null && next.max_version > row.closed_max_version) next.next_at = Math.min(row.next_at, soon);
      // What comes with this report, such as the rest of a hundred, goes to GitHub together with it.
      if (row.dirty === 0) next.next_at = Math.max(next.next_at, soon);
      next.dirty = 1;
      if (row.issue_no === null) next.wanted = "";
    }
    this.update(row, next);
    return next.dirty ? Math.min(this.unpaused(next.next_at), expires) : expires;
  }

  /** A second try of a report that was counted. */
  private seen(id: string, now: number): boolean {
    // The table is ordered by the hour, for deleting. A row that is still there has one of these.
    const hour = Math.floor(now / HOUR);
    const hours = Array.from({ length: SEEN_HOURS + 1 }, (_, i) => (hour + i + 1) * HOUR);
    return this.sql.exec(`SELECT 1 FROM seen WHERE expires IN (${hours.join()}) AND report_id = ?`, id).toArray().length > 0;
  }

  private throttle(sender: string, now: number): number {
    const old = now - MINUTE;
    if (this.recent.size >= 1000) for (const [k, t] of this.recent) if (t.at(-1)! <= old) this.recent.delete(k);
    // Whoever has this many addresses is stopped by the limits of the day.
    if (this.recent.size >= 20_000) this.recent.clear();
    const times = (this.recent.get(sender) ?? []).filter((t) => t > old);
    if (times.length >= limit(this.env.MAX_PER_MINUTE)) return Math.max(1, Math.ceil((times[0]! - old) / 1000));
    this.recent.set(sender, [...times, now]);
    return 0;
  }

  private async anonymous(ip: string): Promise<string> {
    const mac = await crypto.subtle.sign("HMAC", await this.secret, new TextEncoder().encode(network(ip)));
    return String.fromCharCode(...new Uint8Array(mac));
  }

  // ---- The alarm

  override async alarm(): Promise<void> {
    // Should this run be cut off, the next one is already set, however often that happens.
    this.setAlarm(Date.now() + FALLBACK);
    this.expire(Date.now());
    if (this.env.ACCEPTING === "1") await this.toGitHub();
    const next = this.nextAlarm(Date.now());
    if (next !== null) {
      this.setAlarm(next);
    } else {
      this.alarmAt = null;
      await this.ctx.storage.deleteAlarm();
    }
  }

  private setAlarm(at: number): void {
    this.alarmAt = at;
    // Written together with the rows of this turn. If that fails the object starts anew, so there is nothing to handle.
    void this.ctx.storage.setAlarm(at);
  }

  private expire(now: number): void {
    // A part at a time: a run that takes too long is stopped, and would be stopped again at the same place.
    this.sql.exec(
      "DELETE FROM seen WHERE (expires, report_id) IN (SELECT expires, report_id FROM seen WHERE expires <= ? LIMIT ?)", now, SEEN_PER_ALARM,
    );
    // Also what never got to GitHub.
    this.sql.exec("DELETE FROM issues WHERE last_day <= ?", lastDayGone(now));
    this.sql.exec("DELETE FROM issues WHERE wanted <> '' AND wanted < ?", dayOf(now));
    this.sql.exec("DELETE FROM daily WHERE day < ?", dayOf(now));
    this.sql.exec("DELETE FROM token WHERE expires <= ?", now);
  }

  private nextAlarm(now: number): number | null {
    type Next = { seen: number | null; work: number | null; last: string | null; wanted: string | null };
    const { seen, work, last, wanted } = this.sql.exec<Next>(`SELECT
      (SELECT min(expires) FROM seen) AS seen,
      (SELECT min(next_at) FROM issues WHERE dirty = 1) AS work,
      (SELECT min(last_day) FROM issues) AS last,
      (SELECT min(wanted) FROM issues WHERE wanted <> '') AS wanted`).one();
    const times: number[] = [];
    if (seen !== null) times.push(seen);
    if (last !== null) times.push(dayStart(last)! + KEEP_ROWS_DAYS * DAY);
    if (wanted !== null) times.push(dayStart(wanted)! + DAY);
    if (work !== null) times.push(this.env.ACCEPTING === "1" ? this.unpaused(work) : now + HOUR);
    return times.length ? Math.max(Math.min(...times), now + 1000) : null;
  }

  private async toGitHub(): Promise<void> {
    if (this.pause().until > Date.now()) return;
    // New errors come first, so that known ones cannot use up the day's writes before them. One that failed waits its turn
    // like the others, or it would hold them up for good. Closed issues are last.
    const due = this.sql.exec<{ fp: string }>(
      `SELECT fp FROM issues WHERE dirty = 1 AND next_at <= ?
       ORDER BY issue_no IS NULL AND creating <> 1 DESC, closed_max_version IS NOT NULL, next_at LIMIT ?`, Date.now(), ISSUES_PER_ALARM,
    ).toArray();
    let gh: GitHub | null = null;
    let list: Listed[] | null = null;
    for (const { fp } of due) {
      if (gh && gh.used + REQUESTS_PER_ISSUE > REQUESTS_PER_ALARM) return;
      try {
        gh ??= new GitHub(this.env, this.store);
        const row = this.row(fp);
        if (row?.issue_no === null) await this.open(gh, row, (list ??= await gh.list()));
        else if (row) await this.refresh(gh, row);
        if (this.pause().failures > 0) this.setPause(0, 0);
      } catch (e) {
        const now = Date.now();
        if (e instanceof Spent) return this.setPause(dayStart(dayOf(now))! + DAY, this.pause().failures);
        // The only thing the relay ever logs: a number that GitHub answered.
        console.warn("GitHub", e instanceof GitHubError ? e.status : -1);
        if (e instanceof GitHubError && !e.whole) {
          if ((e.status === 404 || e.status === 410) && this.row(fp)?.issue_no != null) this.lost(fp, e.status);
          else this.change(fp, (r) => ({ ...r, next_at: now + HOUR }));
          continue;
        }
        const failures = this.pause().failures + 1;
        const wait = Math.min(MINUTE * 2 ** Math.min(failures - 1, 10), HOUR);
        const until = Math.min(Math.max(now + wait, e instanceof GitHubError ? e.retryAt : 0), now + MAX_PAUSE);
        this.setPause(until, failures);
        this.change(fp, (r) => ({ ...r, next_at: Math.max(r.next_at, until) }));
        return;
      }
    }
  }

  /** Finds the issue of an error the ledger does not know the number of, or makes one. */
  private async open(gh: GitHub, row: Row, list: Listed[]): Promise<void> {
    // Eight digits of the title only point at an issue. The whole fingerprint is in its body, unless somebody edited it away.
    const like = list.filter((i) => typeof i?.title === "string" && i.title.endsWith(` ${row.fp.slice(0, 8)}`)).slice(0, MAX_ALIKE);
    for (const { number } of like) {
      const issue = await gh.read(number);
      if (typeof issue === "number" || (markOf(issue.body) ?? row.fp) !== row.fp) continue;
      const old = readState(issue.body);
      this.change(row.fp, (r) => {
        if (r.creating) return this.numbered(r, number, old?.maxVersion ?? r.max_version, old?.count ?? r.count);
        // What somebody edited is not taken over, and then nothing is known of a recurrence.
        const s = old ? merge(old, toState(r)) : toState(r);
        const shown = old ? { shown_version: old.maxVersion, shown_count: old.count } : { shown_version: s.maxVersion, shown_count: s.count };
        return { ...r, ...columns(s), ...shown, issue_no: number, wanted: null, dirty: 1, next_at: Date.now() };
      });
      const found = this.row(row.fp);
      if (found && !row.creating) await this.refresh(gh, found, issue.closed);
      return;
    }
    // Only a new issue takes a place of the day, and so does one that may have been made without its number being noted.
    const others = this.countRows("creating = 1 AND fp <> ?", row.fp);
    if (this.today(dayOf(Date.now())).new_issues + others >= limit(this.env.MAX_NEW_ISSUES_PER_DAY)) {
      this.change(row.fp, (r) => ({ ...r, creating: 0, dirty: 0, wanted: dayOf(Date.now()) }));
      return;
    }
    this.spend(1);
    this.change(row.fp, (r) => ({ ...r, creating: 1 }));
    const s = toState(row);
    const no = await gh.create(title(s), render(s), labels(s.fault));
    this.change(row.fp, (r) => this.numbered(r, no, s.maxVersion, s.count));
  }

  /** [r] with the number of its issue, which shows [version] and [count]. */
  private numbered(r: Row, no: number, version: number, count: number): Row {
    if (r.creating === 1) this.ofToday("new_issues", 1);
    return {
      ...r, issue_no: no, creating: 0, wanted: null, shown_version: version, shown_count: count, dirty: r.count === count ? 0 : 1,
      next_at: Date.now() + OPEN_WAIT,
    };
  }

  /** Writes the body of a known issue anew. */
  private async refresh(gh: GitHub, row: Row, known?: boolean): Promise<void> {
    const no = row.issue_no!;
    let closed = known;
    if (closed === undefined) {
      const issue = await gh.read(no);
      if (typeof issue === "number") return this.lost(row.fp, issue);
      // The number is another error's, as after the repository was made anew. Its own issue may be there as well.
      if ((markOf(issue.body) ?? row.fp) !== row.fp) return this.change(row.fp, strayed);
      closed = issue.closed;
    }
    // Whoever closed it had seen the versions in the body, and not one that was reported since.
    const base = closed ? row.closed_max_version ?? row.shown_version : null;
    const recurs = base !== null && row.max_version > base;
    const s = toState(row);
    const text = closed && !recurs ? null : comment(s, { version: row.shown_version, count: row.shown_count }, recurs);
    this.spend(text === null ? 1 : 2);
    // Kept before the issue is opened: a run that is cut off then still knows.
    if (base !== row.closed_max_version) this.change(row.fp, (r) => ({ ...r, closed_max_version: base }));
    await gh.update(no, render(s), recurs);
    // Noted before the comment, so that no comment is made twice. One that GitHub refused is tried again.
    this.change(row.fp, (r) => ({
      ...r, shown_version: s.maxVersion, shown_count: s.count, closed_max_version: recurs ? null : base,
      dirty: r.count === s.count ? 0 : 1, next_at: Date.now() + (closed && !recurs ? CLOSED_WAIT : OPEN_WAIT),
    }));
    if (text === null) return;
    try {
      await gh.comment(no, text);
    } catch (e) {
      if (e instanceof GitHubError && e.status !== 0) {
        this.change(row.fp, (r) => ({ ...r, shown_version: row.shown_version, shown_count: row.shown_count, dirty: 1 }));
      }
      throw e;
    }
  }

  /**
   * The issue of an error is not there. One the owner deleted (410) is forgotten with all that was in it, which may have been
   * forged. A 404 may also be a matter of permissions or pass, so what was counted is kept.
   */
  private lost(fp: string, status: 404 | 410): void {
    if (status === 410) this.sql.exec("DELETE FROM issues WHERE fp = ?", fp);
    else this.change(fp, orphan);
  }

  /** Takes [n] writes off today's. Before they are made, so that a run that is cut off has paid for them. */
  private spend(n: number): void {
    if (this.today(dayOf(Date.now())).gh_writes + n > limit(this.env.MAX_GITHUB_WRITES_PER_DAY)) throw new Spent();
    this.ofToday("gh_writes", n);
  }

  // ---- Rows

  private row(fp: string): Row | null {
    return this.sql.exec<Row>("SELECT * FROM issues WHERE fp = ?", fp).toArray()[0] ?? null;
  }

  /** Changes the row as it is now: reports went on arriving while GitHub was asked. */
  private change(fp: string, f: (r: Row) => Row): void {
    const r = this.row(fp);
    if (r) this.update(r, f(r));
  }

  private insert(r: Row): void {
    const names = Object.keys(r);
    this.sql.exec(`INSERT INTO issues(${names.join()}) VALUES(${names.map(() => "?").join()})`, ...Object.values(r));
  }

  /** Writes what is different. An index is billed as another row whenever its columns are written, even with the same value. */
  private update(old: Row, r: Row): void {
    const names = (Object.keys(r) as (keyof Row)[]).filter((k) => r[k] !== old[k]);
    if (names.length === 0) return;
    this.sql.exec(`UPDATE issues SET ${names.map((k) => `${k} = ?`).join()} WHERE fp = ?`, ...names.map((k) => r[k]), old.fp);
  }

  private today(day: string): { new_issues: number; gh_writes: number; accepted: number } {
    return this.sql.exec<{ new_issues: number; gh_writes: number; accepted: number }>(
      "SELECT new_issues, gh_writes, accepted FROM daily WHERE day = ?", day,
    ).toArray()[0] ?? { new_issues: 0, gh_writes: 0, accepted: 0 };
  }

  private countRows(where: string, ...values: string[]): number {
    return this.sql.exec<{ n: number }>(`SELECT count(*) AS n FROM issues WHERE ${where}`, ...values).one().n;
  }

  private ofToday(what: "new_issues" | "gh_writes", n: number): void {
    const values = what === "new_issues" ? "?1, ?2, 0, 0" : "?1, 0, ?2, 0";
    this.sql.exec(`INSERT INTO daily VALUES(${values}) ON CONFLICT(day) DO UPDATE SET ${what} = ${what} + ?2`, dayOf(Date.now()), n);
  }

  private readonly store = {
    token: (): string | null =>
      this.sql.exec<{ value: string }>("SELECT value FROM token WHERE expires > ?", Date.now()).toArray()[0]?.value ?? null,
    keepToken: (value: string, expires: number): void => {
      this.sql.exec("INSERT OR REPLACE INTO token VALUES(1, ?, ?)", value, expires);
    },
    saved: (): Promise<void> => this.ctx.storage.sync(),
  };

  /** Until when GitHub is left alone, and how many times in a row it failed. */
  private pause(): { until: number; failures: number } {
    return this.sql.exec<{ until: number; failures: number }>("SELECT until, failures FROM pause").toArray()[0] ?? { until: 0, failures: 0 };
  }

  private setPause(until: number, failures: number): void {
    this.sql.exec("INSERT OR REPLACE INTO pause VALUES(1, ?, ?)", until, failures);
  }

  private unpaused(at: number): number {
    return Math.max(at, this.pause().until);
  }
}

const toState = (r: Row): State => ({
  fp: r.fp, count: r.count, first: r.first_day, last: r.last_day, maxVersion: r.max_version, fault: JSON.parse(r.first_report),
  ...JSON.parse(r.tallies),
});

/** An issue that is not found. The error gets a new one if it occurs again, and not because of what was counted before. */
const orphan = (r: Row): Row => ({ ...r, issue_no: null, closed_max_version: null, creating: 2, wanted: null, dirty: 0 });
/** The same, but there is something to tell now: the next alarm looks for the issue or makes one. */
const strayed = (r: Row): Row => ({ ...orphan(r), wanted: "", dirty: 1, next_at: Date.now() });

/** Rows that last changed on this day or before are deleted. */
const lastDayGone = (now: number) => dayOf(now - KEEP_ROWS_DAYS * DAY);

/** The day a report names, if it can be true. It decides how long a row is kept, and anybody can send a report. */
function occurred(day: string, now: number): string {
  return dayStart(day) !== null && day <= dayOf(now) && day >= dayOf(now - OLDEST_REPORT_DAYS * DAY) ? day : dayOf(now);
}

/** The part of an address that stands for one sender: all of IPv4, the first 64 bits of IPv6. */
export function network(ip: string): string {
  const v4 = /^::ffff:([0-9.]+)$/i.exec(ip)?.[1];
  if (v4 || !ip.includes(":")) return v4 ?? ip;
  const [left, right] = ip.split("::").map((s) => (s ? s.split(":") : []));
  const groups = right ? [...left!, ...Array<string>(Math.max(0, 8 - left!.length - right.length)).fill("0"), ...right] : left!;
  return groups.slice(0, 4).map((g) => parseInt(g, 16).toString(16)).join(":");
}
