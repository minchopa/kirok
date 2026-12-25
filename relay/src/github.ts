import type { Env } from "./config.ts";
import { LIST } from "./query.ts";
import { DAY, MINUTE } from "./time.ts";

/**
 * A call that did not succeed. [status] is 0 when no usable answer came, and then it is not known whether GitHub did it.
 * [whole]: the next call would fail as well. Otherwise it is about this one issue.
 */
export class GitHubError extends Error {
  readonly status: number;
  readonly whole: boolean;
  /** When GitHub said to come back, or 0. */
  readonly retryAt: number;

  constructor(status: number, whole: boolean, retryAt = 0) {
    super(`GitHub ${status}`);
    this.status = status;
    this.whole = whole;
    this.retryAt = retryAt;
  }
}

/** What this needs of the ledger. */
export interface Store {
  /** The installation token of an earlier alarm. */
  token(): string | null;
  keepToken(value: string, expires: number): void;
  /** Done when all that was written before is on the disk. */
  saved(): Promise<void>;
}

export interface Listed { number: number; title: string }
export interface Issue { closed: boolean; body: string }

/** GitHub ends a token after an hour. */
const TOKEN_LIFE = 55 * MINUTE;
const TIMEOUT = 10_000;
/** 2,000 issues, only in case. With at most ten new ones a day there are 900 in the days that are read. */
const MAX_PAGES = 20;
/** The owner deletes an issue when its error last occurred this long ago, so what is older is about to go. */
const LIST_DAYS = 90;

/** The issues of one repository, as a GitHub App. Used by the alarm only, one call after the other. */
export class GitHub {
  private readonly env: Env;
  private readonly store: Store;
  private readonly owner: string;
  private readonly name: string;
  /** Requests made so far. An alarm may make 50. */
  used = 0;

  constructor(env: Env, store: Store) {
    const [, owner, name] = /^([A-Za-z0-9-]+)\/([A-Za-z0-9._-]+)$/.exec(env.REPORT_REPO) ?? [];
    if (!owner || !name) throw new Error("REPORT_REPO is not owner/name");
    this.env = env;
    this.store = store;
    this.owner = owner;
    this.name = name;
  }

  /**
   * Number and title of the issues of the relay that changed in the last 90 days, the latest first. By GraphQL, because the
   * list of the REST API brings the bodies along: reading 900 of them takes longer than an alarm may compute. All or
   * nothing: with a part of it an issue could be made a second time.
   */
  async list(): Promise<Listed[]> {
    const all: Listed[] = [];
    const oldest = new Date(Date.now() - LIST_DAYS * DAY).toISOString();
    let after: string | null = null;
    for (let page = 0; page < MAX_PAGES; page++) {
      const r = await this.call("POST", "/graphql", { query: LIST, variables: { owner: this.owner, name: this.name, after } });
      const issues = r?.data?.repository?.issues;
      if (r?.errors || !Array.isArray(issues?.nodes)) throw new GitHubError(0, true);
      all.push(...issues.nodes);
      if (typeof issues.pageInfo?.hasNextPage !== "boolean") throw new GitHubError(0, true);
      if (!issues.pageInfo.hasNextPage || issues.nodes.at(-1)?.updatedAt < oldest) break;
      after = issues.pageInfo.endCursor;
    }
    return all;
  }

  /** Or how GitHub says that there is none: 410 when it was deleted, 404 when it is not found or not to be seen. */
  async read(no: number): Promise<Issue | 404 | 410> {
    try {
      const r = await this.call("GET", this.issues(`/${no}`));
      return { closed: r.state === "closed", body: typeof r.body === "string" ? r.body : "" };
    } catch (e) {
      if (e instanceof GitHubError && (e.status === 404 || e.status === 410)) return e.status;
      throw e;
    }
  }

  async create(title: string, body: string, labels: string[]): Promise<number> {
    const r = await this.call("POST", this.issues(), { title, body, labels });
    if (!Number.isInteger(r?.number)) throw new GitHubError(0, true);
    return r.number;
  }

  async update(no: number, body: string, reopen: boolean): Promise<void> {
    await this.call("PATCH", this.issues(`/${no}`), reopen ? { body, state: "open" } : { body });
  }

  async comment(no: number, body: string): Promise<void> {
    await this.call("POST", this.issues(`/${no}/comments`), { body });
  }

  private issues(rest = ""): string {
    return `/repos/${this.owner}/${this.name}/issues${rest}`;
  }

  // The answers are read only where their shape is checked.
  private async call(method: string, path: string, body?: unknown): Promise<any> {
    const stored = this.store.token();
    let r = await this.send(method, path, stored ?? await this.newToken(), body);
    if (r.status === 401 && stored !== null) {
      await r.body?.cancel();
      r = await this.send(method, path, await this.newToken(), body);
    }
    if (r.ok) return json(r);
    await r.body?.cancel();
    throw failure(r);
  }

  /** For this repository and its issues only, whatever the App was given. */
  private async newToken(): Promise<string> {
    if (!/^[0-9]+$/.test(this.env.GH_INSTALLATION_ID ?? "")) throw new Error("GH_INSTALLATION_ID is not a number");
    const now = Date.now();
    const r = await this.send("POST", `/app/installations/${this.env.GH_INSTALLATION_ID}/access_tokens`, await this.jwt(now), {
      repositories: [this.name],
      permissions: { issues: "write" },
    });
    if (!r.ok) {
      await r.body?.cancel();
      throw new GitHubError(r.status, true, failure(r).retryAt);
    }
    const token = (await json(r))?.token;
    if (typeof token !== "string") throw new GitHubError(0, true);
    this.store.keepToken(token, now + TOKEN_LIFE);
    return token;
  }

  private async jwt(now: number): Promise<string> {
    const pem = this.env.GH_PRIVATE_KEY.replaceAll("\\n", "\n").replace(/-----[^-]+-----/g, "").replace(/\s/g, "");
    const rsa = { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" };
    const key = await crypto.subtle.importKey("pkcs8", Uint8Array.from(atob(pem), (c) => c.charCodeAt(0)), rsa, false, ["sign"]);
    const s = Math.floor(now / 1000);
    const encoder = new TextEncoder();
    const part = (v: unknown) => base64url(encoder.encode(JSON.stringify(v)));
    const text = `${part({ alg: "RS256", typ: "JWT" })}.${part({ iat: s - 60, exp: s + 540, iss: this.env.GH_APP_ID })}`;
    return `${text}.${base64url(new Uint8Array(await crypto.subtle.sign(rsa.name, key, encoder.encode(text))))}`;
  }

  private async send(method: string, path: string, token: string, body?: unknown): Promise<Response> {
    this.used++;
    // What the ledger noted about this request has to be there if the alarm is cut off while GitHub does it.
    await this.store.saved();
    try {
      return await fetch((this.env.GITHUB_API ?? "https://api.github.com") + path, {
        method,
        headers: {
          Accept: "application/vnd.github+json",
          Authorization: `Bearer ${token}`,
          "User-Agent": "kirok-relay",
          "X-GitHub-Api-Version": "2026-03-10",
          ...(body === undefined ? {} : { "Content-Type": "application/json" }),
        },
        body: body === undefined ? null : JSON.stringify(body),
        // The token goes nowhere else.
        redirect: "manual",
        signal: AbortSignal.timeout(TIMEOUT),
      });
    } catch {
      throw new GitHubError(0, true);
    }
  }
}

async function json(r: Response): Promise<any> {
  try {
    return await r.json();
  } catch {
    throw new GitHubError(0, true);
  }
}

function failure(r: Response): GitHubError {
  // 403 and 429 are how GitHub says that a limit was reached.
  if (r.status !== 403 && r.status !== 429) return new GitHubError(r.status, r.status === 401 || r.status >= 500);
  const after = Number(r.headers.get("retry-after"));
  const reset = r.headers.get("x-ratelimit-remaining") === "0" ? Number(r.headers.get("x-ratelimit-reset")) : 0;
  return new GitHubError(r.status, true, after > 0 ? Date.now() + after * 1000 : reset > 0 ? reset * 1000 : 0);
}

const base64url = (b: Uint8Array) => btoa(String.fromCharCode(...b)).replaceAll("+", "-").replaceAll("/", "_").replaceAll("=", "");
