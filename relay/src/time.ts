export const MINUTE = 60_000;
export const HOUR = 60 * MINUTE;
export const DAY = 24 * HOUR;

/** The UTC day of a time, as 2026-12-24. */
export const dayOf = (ms: number): string => new Date(ms).toISOString().slice(0, 10);
/** When a day began, or null when there is no such day. */
export function dayStart(day: string): number | null {
  const ms = /^[0-9]{4}-[0-9]{2}-[0-9]{2}$/.test(day) ? Date.parse(`${day}T00:00:00Z`) : NaN;
  return Number.isFinite(ms) && dayOf(ms) === day ? ms : null;
}

/** How long the ledger keeps an error after it last occurred. The issues themselves are the owner's to delete, after 90 days. */
export const KEEP_ROWS_DAYS = 30;
