import type { Ledger } from "./ledger.ts";

export interface Env {
  LEDGER: DurableObjectNamespace<Ledger>;
  /** "1" takes reports. Anything else is the kill switch: 410, and nothing is sent to GitHub. */
  ACCEPTING: string;
  MIN_VERSION_CODE: string;
  /** owner/name */
  REPORT_REPO: string;
  /** "us", or "" for no jurisdiction. Never changed once deployed: the object of the other setting is another ledger. */
  DO_JURISDICTION?: string;
  MAX_PER_MINUTE: string;
  MAX_ACCEPTED_PER_DAY: string;
  MAX_COUNTED_PER_DAY: string;
  MAX_NEW_ISSUES_PER_DAY: string;
  MAX_GITHUB_WRITES_PER_DAY: string;
  /** Only for tests with a server that stands in for GitHub. */
  GITHUB_API?: string;
  GH_APP_ID: string;
  GH_INSTALLATION_ID: string;
  GH_PRIVATE_KEY: string;
}

/** A limit from the settings. A missing or mistyped one stops the relay rather than lifting the limit. */
export function limit(value: string | undefined): number {
  if (!/^[0-9]{1,9}$/.test(value ?? "")) throw new Error("a limit in the settings is not a number");
  return Number(value);
}
