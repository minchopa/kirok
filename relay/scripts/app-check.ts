import { createPrivateKey, type KeyObject, sign } from "node:crypto";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { LIST } from "../src/query.ts";

/** What the App may do, and no more. GitHub adds the reading of metadata by itself. */
const PERMISSIONS = { issues: "write", metadata: "read" };
const MAX_PAGES = 20;

const REASON = {
  refused: "GitHub가 인증을 거절함. App ID와 개인키가 같은 App의 것인지, PC 시계가 맞는지 확인하세요",
  status: "GitHub가 요청을 받아들이지 않음",
  moved: "다른 주소로 넘기는 답이 와서 따라가지 않음",
  silent: "답이 없거나 시간이 넘음",
  odd: "답의 형식이 다름",
  stopped: "사용자가 끊음",
};
/** Carries one of our own sentences. The error behind it could quote a header or an answer, so it is dropped. */
class Failed extends Error {}

type Answer = { body: any; more: boolean };

/**
 * Checks the App with [api], which is GitHub, or a server on this machine in the tests. Prints which checks passed, numbers,
 * and the names of repositories and permissions; never the key, a token, an answer or an error.
 */
export async function main(api: string, timeout = 15_000): Promise<void> {
  if (api !== "https://api.github.com" && !/^http:\/\/127\.0\.0\.1:[0-9]+$/.test(api)) throw new Error("not a server for this");
  // A closed pipe must not end the program before the token is revoked.
  process.stdout.on("error", () => {});
  process.exitCode = 1;
  const [appId, file, ...rest] = process.argv.slice(2);
  if (!/^[1-9][0-9]{0,15}$/.test(appId ?? "") || !file || rest.length > 0) {
    console.log("사용법: node scripts/check-app.ts <App ID> <내려받은 .pem 파일>");
    process.exitCode = 2;
    return;
  }
  if (process.env.NODE_TLS_REJECT_UNAUTHORIZED === "0") {
    console.log("실패  NODE_TLS_REJECT_UNAUTHORIZED=0이면 상대가 GitHub인지 알 수 없어 실행하지 않음");
    return;
  }
  const repos = repositories();
  if (repos === null) return console.log("실패  wrangler.toml에서 한 소유자의 REPORT_REPO 두 개를 읽지 못함");
  const key = privateKey(file);
  if (key === null) return console.log("실패  개인키 파일을 읽지 못함. GitHub에서 내려받은 RSA 개인키(.pem)인지 확인하세요");

  const stop = new AbortController();
  const signals = ["SIGINT", "SIGTERM", "SIGHUP"] as const;
  // Kept until the end, so that a second Ctrl+C does not cut off the revoking.
  for (const s of signals) process.on(s, () => stop.abort());
  const ok = await new Check(api, timeout, appId!, key, repos, stop.signal).run();
  if (stop.signal.aborted) console.log("실패  중간에 끊음");
  console.log(ok && !stop.signal.aborted ? "모두 통과했습니다." : "통과하지 못했습니다. 시크릿을 넣지 마세요.");
  process.exitCode = stop.signal.aborted ? 130 : ok ? 0 : 1;
  for (const s of signals) process.removeAllListeners(s);
}

/** The two values of REPORT_REPO, so that the names stand in one place only. */
function repositories(): string[] | null {
  let toml: string;
  try {
    toml = readFileSync(join(import.meta.dirname, "../wrangler.toml"), "utf8");
  } catch {
    return null;
  }
  const found = [...toml.matchAll(/^REPORT_REPO = "([A-Za-z0-9-]+\/[A-Za-z0-9._-]+)"$/gm)].map((m) => m[1]!);
  return found.length === 2 && found[0] !== found[1] && owner(found[0]!) === owner(found[1]!) ? found : null;
}

const owner = (repo: string) => repo.split("/")[0]!;
const same = (a: unknown, b: string) => typeof a === "string" && a.toLowerCase() === b.toLowerCase();

function privateKey(file: string): KeyObject | null {
  try {
    const key = createPrivateKey(readFileSync(file));
    return key.asymmetricKeyType === "rsa" ? key : null;
  } catch {
    return null;
  }
}

class Check {
  private readonly api: string;
  private readonly timeout: number;
  private readonly appId: string;
  private readonly key: KeyObject;
  private readonly repos: string[];
  private readonly stop: AbortSignal;
  private ok = true;

  constructor(api: string, timeout: number, appId: string, key: KeyObject, repos: string[], stop: AbortSignal) {
    this.api = api;
    this.timeout = timeout;
    this.appId = appId;
    this.key = key;
    this.repos = repos;
    this.stop = stop;
  }

  async run(): Promise<boolean> {
    await this.group("App", async () => {
      const app = (await this.ask("GET", "/app", this.jwt())).body;
      this.item(app?.id === Number(this.appId), `App ID ${this.appId}`);
      this.permissions("App", app);
    });
    let installation: number | null = null;
    await this.group("설치", async () => {
      const all = await this.pages("/app/installations", (b) => b);
      if (!this.item(all.length === 1, `설치 1개 (지금 ${all.length}개)`)) return;
      const i = all[0];
      if (!Number.isSafeInteger(i?.id) || i.id <= 0) throw new Failed(REASON.odd);
      this.item(String(i.app_id) === this.appId, "이 App의 설치");
      this.item(same(i.account?.login, owner(this.repos[0]!)), "저장소 소유자의 계정에 설치됨");
      this.item(i.repository_selection === "selected", "선택한 저장소만으로 설치됨");
      this.item(i.suspended_at === null, "멈춰 있지 않음");
      this.permissions("설치", i);
      installation = i.id;
    });
    if (installation === null) {
      this.item(false, "저장소와 이슈 목록: 설치를 몰라 확인하지 못함");
      return this.ok;
    }
    await this.group("설치 토큰", () => this.withToken(installation!));
    // Last and by itself: the number to be typed in.
    if (this.ok && !this.stop.aborted) console.log(`설치 번호(GH_INSTALLATION_ID): ${installation}`);
    return this.ok;
  }

  private async withToken(installation: number): Promise<void> {
    if (this.stop.aborted) throw new Failed(REASON.stopped);
    let token: unknown;
    try {
      // Not cut off by Ctrl+C: then GitHub might have made a token that nobody here knows.
      token = (await this.ask("POST", `/app/installations/${installation}/access_tokens`, this.jwt(), undefined, false)).body?.token;
      if (typeof token !== "string" || !/^[\x21-\x7e]+$/.test(token)) throw new Failed(REASON.odd);
    } catch (e) {
      if (e instanceof Failed && (e.message === REASON.silent || e.message === REASON.odd)) {
        console.log("      토큰이 만들어졌는지 알 수 없어 폐기하지 못함. 만들어졌다면 1시간 안에 저절로 끝남");
      }
      throw e;
    }
    try {
      await this.group("저장소", async () => {
        const all = await this.pages("/installation/repositories", (b) => b?.repositories, token as string);
        const names = all.map((r) => r?.full_name);
        for (const r of this.repos) {
          const found = all.find((x) => same(x?.full_name, r));
          this.item(found !== undefined, `저장소 ${r}에 설치됨`);
          this.item(found?.private === true, `저장소 ${r}은 비공개`);
        }
        const others = names.filter((n) => !this.repos.some((r) => same(n, r)));
        this.item(others.length === 0 && all.length === this.repos.length, `다른 저장소 없음${listed(others, /^[A-Za-z0-9-]{1,39}\/[A-Za-z0-9._-]{1,100}$/)}`);
      });
      for (const r of this.repos) {
        await this.group(`${r}의 이슈 목록`, async () => {
          const [o, name] = r.split("/");
          const { body } = await this.ask("POST", "/graphql", token as string, { query: LIST, variables: { owner: o, name, after: null } });
          this.item(!body?.errors && Array.isArray(body?.data?.repository?.issues?.nodes), `${r}의 이슈 목록을 GraphQL로 읽음`);
        });
      }
    } finally {
      await this.revoke(token as string);
    }
  }

  private async revoke(token: string): Promise<void> {
    for (let i = 0; i < 2; i++) {
      try {
        await this.ask("DELETE", "/installation/token", token, undefined, false);
        this.item(true, "설치 토큰을 폐기함");
        return;
      } catch {
        // Once more.
      }
    }
    this.item(false, "설치 토큰을 폐기하지 못함. 1시간 안에 저절로 끝나지만 그때까지는 쓸 수 있음");
  }

  /** Runs the checks of one kind. Whatever goes wrong there is a check that failed. */
  private async group(name: string, f: () => Promise<void>): Promise<void> {
    try {
      await f();
    } catch (e) {
      this.item(false, `${name}: 확인하지 못함. ${e instanceof Failed ? e.message : REASON.odd}`);
    }
  }

  private item(passed: boolean, text: string): boolean {
    console.log(`${passed ? "통과" : "실패"}  ${text}`);
    this.ok &&= passed;
    return passed;
  }

  private permissions(of: string, x: any): void {
    const given: Record<string, unknown> = x?.permissions ?? {};
    const others = Object.keys(given).filter((k) => !(k in PERMISSIONS));
    for (const [name, level] of Object.entries(PERMISSIONS)) this.item(given[name] === level, `${of}: 권한 ${name} ${level}`);
    this.item(x?.permissions instanceof Object && others.length === 0, `${of}: 다른 권한 없음${listed(others, /^[a-z_]{1,60}$/)}`);
    this.item(Array.isArray(x?.events) && x.events.length === 0, `${of}: 구독한 이벤트 없음`);
  }

  /** All entries. The address of the next page is made here and not taken from the answer. */
  private async pages(path: string, entries: (body: any) => unknown, token?: string): Promise<any[]> {
    const all: unknown[] = [];
    for (let page = 1; page <= MAX_PAGES; page++) {
      const { body, more } = await this.ask("GET", `${path}?per_page=100&page=${page}`, token ?? this.jwt());
      const part = entries(body);
      if (!Array.isArray(part)) throw new Failed(REASON.odd);
      all.push(...part);
      const total: unknown = body.total_count;
      if (more || (typeof total === "number" && all.length < total && part.length > 0)) continue;
      if (total !== undefined && total !== all.length) throw new Failed(REASON.odd);
      return all;
    }
    throw new Failed(REASON.odd);
  }

  private jwt(): string {
    const s = Math.floor(Date.now() / 1000);
    const part = (v: unknown) => Buffer.from(JSON.stringify(v)).toString("base64url");
    const text = `${part({ alg: "RS256", typ: "JWT" })}.${part({ iat: s - 60, exp: s + 540, iss: this.appId })}`;
    return `${text}.${sign("sha256", Buffer.from(text), this.key).toString("base64url")}`;
  }

  private async ask(method: string, path: string, token: string, body?: unknown, stoppable = true): Promise<Answer> {
    const signals = [AbortSignal.timeout(this.timeout), ...(stoppable ? [this.stop] : [])];
    let status: number, text: string, more: boolean;
    try {
      const r = await fetch(this.api + path, {
        method,
        headers: {
          Accept: "application/vnd.github+json", Authorization: `Bearer ${token}`, "User-Agent": "kirok-relay", "X-GitHub-Api-Version": "2026-03-10",
          ...(body === undefined ? {} : { "Content-Type": "application/json" }),
        },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
        redirect: "manual",
        signal: AbortSignal.any(signals),
      });
      status = r.status;
      more = /rel="next"/.test(r.headers.get("link") ?? "");
      text = await r.text();
    } catch {
      throw new Failed(stoppable && this.stop.aborted ? REASON.stopped : REASON.silent);
    }
    if (status === 401) throw new Failed(REASON.refused);
    if (status >= 300 && status < 400) throw new Failed(REASON.moved);
    if (method === "DELETE") {
      if (status !== 204) throw new Failed(REASON.status);
      return { body: null, more };
    }
    if (status !== 200 && status !== 201) throw new Failed(REASON.status);
    try {
      return { body: JSON.parse(text), more };
    } catch {
      throw new Failed(REASON.odd);
    }
  }
}

/** The names that should not be there, if they look like names. */
function listed(names: unknown[], form: RegExp): string {
  if (names.length === 0) return "";
  const shown = names.slice(0, 10).map((n) => (typeof n === "string" && form.test(n) ? n : "?"));
  return ` (있음: ${shown.join(", ")}${names.length > shown.length ? ` 밖에 ${names.length - shown.length}개` : ""})`;
}
