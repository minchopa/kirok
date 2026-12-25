import { spawn } from "node:child_process";
import { createPublicKey, generateKeyPairSync, verify } from "node:crypto";
import { mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer, type IncomingMessage, type Server, type ServerResponse } from "node:http";
import type { AddressInfo } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from "vitest";

const scripts = join(import.meta.dirname, "../../scripts");
const runner = join(import.meta.dirname, "check-app-runner.ts");
const APP = "4242", INSTALLATION = 777123;
const [REAL, TRIAL] = ["minchopa/kirok-reports", "minchopa/kirok-reports-test"];
/** In every answer. Shown by the script, it would show answers. */
const CANARY = "canary-of-the-answer";
const TOKEN = "made_up_installation_token_0123456789";

// As GitHub gives it: PKCS#1. Made for this run.
const pair = () => generateKeyPairSync("rsa", { modulusLength: 2048, privateKeyEncoding: { type: "pkcs1", format: "pem" }, publicKeyEncoding: { type: "spki", format: "pem" } });
const key = pair(), otherKey = pair();

interface Call { method: string; path: string; auth: string; body: any }
type Reply = { status?: number; body?: unknown; raw?: string; headers?: Record<string, string>; delay?: number; hang?: boolean };
type Change = (c: Call) => Reply | undefined;

const permissions = { issues: "write", metadata: "read" };
const installation = { id: INSTALLATION, app_id: Number(APP), account: { login: "minchopa" }, repository_selection: "selected", permissions, events: [], suspended_at: null, note: CANARY };
const repository = (full_name: string, isPrivate = true) => ({ id: 1, full_name, private: isPrivate, note: CANARY });

let api: Server, elsewhere: Server;
let calls: Call[], strays: number, change: Change, live: Set<string>, problems: string[];
let dir: string;

function signed(jwt: string): boolean {
  const [h, c, s] = jwt.split(".");
  if (!s || !verify("sha256", Buffer.from(`${h}.${c}`), createPublicKey(key.publicKey), Buffer.from(s, "base64url"))) return false;
  const { iat, exp, iss } = JSON.parse(Buffer.from(c!, "base64url").toString());
  return iss === APP && iat < Date.now() / 1000 && exp - iat <= 600;
}

function usual({ method, path, auth, body }: Call): Reply {
  const app = ["/app", "/app/installations", `/app/installations/${INSTALLATION}/access_tokens`].includes(path.split("?")[0]!);
  if (app ? !signed(auth) : !live.has(auth)) return { status: 401, body: { message: `Bad credentials ${CANARY}` } };
  switch (`${method} ${path}`) {
    case "GET /app": return { body: { id: Number(APP), slug: CANARY, permissions, events: [] } };
    case "GET /app/installations?per_page=100&page=1": return { body: [installation] };
    case `POST /app/installations/${INSTALLATION}/access_tokens`: live.add(TOKEN); return { status: 201, body: { token: TOKEN, note: CANARY } };
    case "GET /installation/repositories?per_page=100&page=1": return { body: { total_count: 2, repositories: [repository(REAL!), repository(TRIAL!)] } };
    case "DELETE /installation/token": live.delete(auth); return { status: 204 };
    case "POST /graphql":
      if (/mutation/.test(body.query)) problems.push("mutation");
      return { body: { data: { repository: { issues: { nodes: [], pageInfo: { hasNextPage: false, endCursor: null } } } } } };
  }
  problems.push(`${method} ${path}`);
  return { status: 404, body: { message: CANARY } };
}

async function serve(q: IncomingMessage, s: ServerResponse): Promise<void> {
  let text = "";
  for await (const p of q) text += p;
  const call: Call = { method: q.method!, path: q.url!, auth: (q.headers.authorization ?? "").replace("Bearer ", ""), body: text ? JSON.parse(text) : undefined };
  calls.push(call);
  if (!q.headers["user-agent"]) problems.push("no User-Agent");
  const changed = change(call);
  const r = changed ? { ...(changed.raw === undefined && changed.body === undefined && !changed.status ? usual(call) : {}), ...changed } : usual(call);
  if (r.hang) return;
  if (r.delay) await new Promise((done) => setTimeout(done, r.delay));
  s.writeHead(r.status ?? 200, { "Content-Type": "application/json", ...r.headers }).end(r.status === 204 ? undefined : r.raw ?? JSON.stringify(r.body));
}

beforeAll(async () => {
  api = createServer((q, s) => void serve(q, s));
  elsewhere = createServer((_, s) => { strays++; s.end("{}"); });
  for (const s of [api, elsewhere]) await new Promise<void>((done) => s.listen(0, "127.0.0.1", done));
});
afterAll(() => { for (const s of [api, elsewhere]) { s.closeAllConnections(); s.close(); } });
beforeEach(() => {
  calls = []; strays = 0; change = () => undefined; live = new Set(); problems = [];
  dir = mkdtempSync(join(tmpdir(), "relay-app-"));
  writeFileSync(join(dir, "app.pem"), key.privateKey);
});
afterEach(() => rmSync(dir, { recursive: true }));

const port = (s: Server) => (s.address() as AddressInfo).port;
const LINE = new RegExp(`^(통과  .+|실패  .+|      토큰이 만들어졌는지 .+|설치 번호\\(GH_INSTALLATION_ID\\): ${INSTALLATION}|모두 통과했습니다\\.|통과하지 못했습니다\\. 시크릿을 넣지 마세요\\.|사용법: .+)$`);

async function run(o: { pem?: string; args?: string[]; kill?: (c: Call) => NodeJS.Signals | undefined; env?: Record<string, string>; left?: boolean } = {}) {
  if (o.pem !== undefined) writeFileSync(join(dir, "app.pem"), o.pem);
  const files = readdirSync(dir);
  const child = spawn(process.execPath, [runner, ...(o.args ?? [APP, join(dir, "app.pem")])], {
    cwd: dir, env: { TEST_API: `http://127.0.0.1:${port(api)}`, HOME: dir, TMPDIR: dir, ...o.env },
  });
  if (o.kill) {
    const before = change;
    change = (c) => { const s = o.kill!(c); if (s) child.kill(s); return before(c); };
  }
  let out = "";
  for (const s of [child.stdout, child.stderr]) s.on("data", (d) => (out += d));
  const status = await new Promise<number | null>((done) => child.on("close", done));

  // Whatever happened: nothing secret and nothing of an answer is shown, nothing is written, no issue is touched, no token is left.
  const secret = [CANARY, TOKEN, ...calls.map((c) => c.auth), ...calls.flatMap((c) => c.auth.split(".")), "Bearer", "PRIVATE KEY", "Error", " at "];
  for (const k of [key, otherKey]) secret.push(...k.privateKey.split("\n").filter((l) => l.length > 10 && !l.includes("KEY")));
  for (const s of secret.filter((s) => s)) expect(out).not.toContain(s);
  for (const l of out.trimEnd().split("\n")) expect(l).toMatch(LINE);
  expect(readdirSync(dir)).toEqual(files);
  expect(problems).toEqual([]);
  expect(calls.filter((c) => c.method !== "GET").every((c) => /^(POST \/app\/installations\/[0-9]+\/access_tokens|POST \/graphql|DELETE \/installation\/token)$/.test(`${c.method} ${c.path}`))).toBe(true);
  expect(strays).toBe(0);
  if (!o.left) expect([...live]).toEqual([]);
  if (status !== 0) expect(out).not.toContain("설치 번호(");
  return { status, out, failed: out.split("\n").filter((l) => l.startsWith("실패")) };
}

const on = (path: string, r: Reply): void => { change = (c) => (c.path.split("?")[0] === path ? r : undefined); };
const revoked = () => calls.filter((c) => c.method === "DELETE").length;
const TOKENS = `/app/installations/${INSTALLATION}/access_tokens`;

it("passes for an App that is set up as told, and names the installation", async () => {
  const r = await run();
  expect([r.status, r.failed]).toEqual([0, []]);
  expect(r.out).toContain(`통과  App ID ${APP}`);
  expect(r.out.trimEnd().split("\n").slice(-2)).toEqual([`설치 번호(GH_INSTALLATION_ID): ${INSTALLATION}`, "모두 통과했습니다."]);
  for (const name of [REAL, TRIAL]) expect(r.out).toContain(`통과  ${name}의 이슈 목록을 GraphQL로 읽음`);
  expect(calls.map((c) => `${c.method} ${c.path.split("?")[0]}`)).toEqual([
    "GET /app", "GET /app/installations", `POST ${TOKENS}`, "GET /installation/repositories", "POST /graphql", "POST /graphql", "DELETE /installation/token",
  ]);
  expect(calls.filter((c) => c.path === "/graphql").map((c) => c.body.variables.name)).toEqual(["kirok-reports", "kirok-reports-test"]);
});

describe("fails and says which", () => {
  const app = (x: object): Reply => ({ body: { id: Number(APP), permissions, events: [], note: CANARY, ...x } });
  const inst = (x: object): Reply => ({ body: [{ ...installation, ...x }] });
  const repos = (...r: object[]): Reply => ({ body: { total_count: r.length, repositories: r } });
  const both = [repository(REAL!), repository(TRIAL!)];

  it.each<[string, string, Reply, string]>([
    ["another App", "/app", app({ id: 1 }), `App ID ${APP}`],
    ["one permission more", "/app", app({ permissions: { ...permissions, contents: "read" } }), "App: 다른 권한 없음 (있음: contents)"],
    ["a permission without a proper name", "/app", app({ permissions: { ...permissions, [`x ${CANARY}`]: "read" } }), "App: 다른 권한 없음 (있음: ?)"],
    ["issues read only", "/app", app({ permissions: { issues: "read", metadata: "read" } }), "App: 권한 issues write"],
    ["metadata write", "/app", app({ permissions: { issues: "write", metadata: "write" } }), "App: 권한 metadata read"],
    ["no permissions told", "/app", app({ permissions: undefined }), "App: 다른 권한 없음"],
    ["an event", "/app", app({ events: ["issues"] }), "App: 구독한 이벤트 없음"],
    ["no events told", "/app", app({ events: undefined }), "App: 구독한 이벤트 없음"],
    ["no installation", "/app/installations", { body: [] }, "설치 1개 (지금 0개)"],
    ["two installations", "/app/installations", { body: [installation, { ...installation, id: 5 }] }, "설치 1개 (지금 2개)"],
    ["an installation of somebody else", "/app/installations", inst({ account: { login: "somebody" } }), "저장소 소유자의 계정에 설치됨"],
    ["all repositories", "/app/installations", inst({ repository_selection: "all" }), "선택한 저장소만으로 설치됨"],
    ["an installation with more permissions", "/app/installations", inst({ permissions: { ...permissions, actions: "write" } }), "설치: 다른 권한 없음 (있음: actions)"],
    ["an installation with an event", "/app/installations", inst({ events: ["push"] }), "설치: 구독한 이벤트 없음"],
    ["a suspended installation", "/app/installations", inst({ suspended_at: "2031-01-01T00:00:00Z" }), "멈춰 있지 않음"],
    ["an installation without a number", "/app/installations", inst({ id: "../../x" }), "설치: 확인하지 못함"],
    ["one repository more", "/installation/repositories", repos(...both, repository("minchopa/notes")), "다른 저장소 없음 (있음: minchopa/notes)"],
    ["one repository less", "/installation/repositories", repos(both[0]!), `저장소 ${TRIAL}에 설치됨`],
    ["another repository in its place", "/installation/repositories", repos(both[0]!, repository("minchopa/other")), "다른 저장소 없음 (있음: minchopa/other)"],
    ["a public repository", "/installation/repositories", repos(both[0]!, repository(TRIAL!, false)), `저장소 ${TRIAL}은 비공개`],
    ["a count that does not fit", "/installation/repositories", { body: { total_count: 3, repositories: both } }, "저장소: 확인하지 못함"],
    ["errors of GraphQL", "/graphql", { body: { errors: [{ message: CANARY }], data: { repository: { issues: { nodes: [] } } } } }, "이슈 목록을 GraphQL로 읽음"],
    ["a repository GraphQL does not know", "/graphql", { body: { data: { repository: null } } }, "이슈 목록을 GraphQL로 읽음"],
  ])("%s", async (_, path, reply, said) => {
    on(path, reply);
    const r = await run();
    expect(r.status).toBe(1);
    expect(r.failed.join("\n")).toContain(said);
    expect(r.out).toContain("통과하지 못했습니다");
    expect(revoked()).toBe(calls.some((c) => c.path === TOKENS) ? 1 : 0);
  });

  it("GraphQL that fails for the second repository only", async () => {
    change = (c) => (c.body?.variables?.name === "kirok-reports-test" ? { body: { errors: [{}] } } : undefined);
    const r = await run();
    expect([r.status, r.failed]).toEqual([1, [`실패  ${TRIAL}의 이슈 목록을 GraphQL로 읽음`]]);
  });

  it("an installation or a repository on the next page", async () => {
    const next = { link: '<https://elsewhere.invalid/?page=2>; rel="next", <https://elsewhere.invalid/?page=2>; rel="last"' };
    change = (c) => (c.path === "/app/installations?per_page=100&page=1" ? { body: [installation], headers: next }
      : c.path === "/app/installations?per_page=100&page=2" ? { body: [{ ...installation, id: 9 }] } : undefined);
    expect((await run()).failed[0]).toContain("설치 1개 (지금 2개)");
    for (const headers of [next, undefined]) {
      change = (c) => (c.path === "/installation/repositories?per_page=100&page=1" ? { body: { total_count: 3, repositories: both }, ...(headers && { headers }) }
        : c.path === "/installation/repositories?per_page=100&page=2" ? { body: { total_count: 3, repositories: [repository("minchopa/hidden")] } } : undefined);
      const r = await run();
      expect([r.status, r.failed]).toEqual([1, ["실패  다른 저장소 없음 (있음: minchopa/hidden)"]]);
    }
  });
});

describe("answers that are none", () => {
  const paths = ["/app", "/app/installations", TOKENS, "/installation/repositories", "/graphql"];
  const bad: [string, Reply][] = [
    ["401", { status: 401, body: { message: CANARY } }], ["403", { status: 403, body: { message: CANARY } }], ["500", { status: 500, raw: CANARY }],
    ["broken JSON", { raw: `{"token":"${CANARY}` }], ["null", { raw: "null" }], ["a list", { raw: `["${CANARY}"]` }], ["nothing", { raw: "" }], ["no answer in time", { hang: true }],
  ];
  it.each(paths.flatMap((p) => bad.map(([name, r]) => [p, name, r] as const)))("%s: %s", async (path, _, reply) => {
    on(path, reply);
    // Without an answer nobody can revoke the token that GitHub may have made.
    const unknown = path === TOKENS && reply.hang === true;
    const r = await run({ left: unknown });
    expect(r.status).toBe(1);
    expect(r.failed.length).toBeGreaterThan(0);
    expect(r.out.includes("토큰이 만들어졌는지 알 수 없어")).toBe(path === TOKENS && (unknown || reply.raw !== undefined && !reply.status));
    expect(revoked()).toBe(["/app", "/installation/repositories", "/graphql"].includes(path) ? 1 : 0);
  });

  it.each([...paths, "/installation/token"])("%s: a redirect is not followed", async (path) => {
    on(path, { status: 307, body: {}, headers: { location: `http://127.0.0.1:${port(elsewhere)}/` } });
    const r = await run({ left: true });
    expect(r.status).toBe(1);
    expect(r.out).toContain(path === "/installation/token" ? "설치 토큰을 폐기하지 못함" : "다른 주소로 넘기는 답");
  });

  it("says so when the token may be left", async () => {
    for (const reply of [{ hang: true }, { status: 500, body: {} }, { status: 200, body: {} }]) {
      on("/installation/token", reply);
      const r = await run({ left: true });
      expect([r.status, r.failed]).toEqual([1, ["실패  설치 토큰을 폐기하지 못함. 1시간 안에 저절로 끝나지만 그때까지는 쓸 수 있음"]]);
      live.clear();
    }
    on(TOKENS, { status: 201, raw: `{"token":"${TOKEN}` });
    expect((await run()).out).toContain("토큰이 만들어졌는지 알 수 없어");
  });

  it("revokes with a second try", async () => {
    let n = 0;
    change = (c) => (c.method === "DELETE" && n++ === 0 ? { status: 502, body: {} } : undefined);
    expect((await run()).status).toBe(0);
    expect(revoked()).toBe(2);
  });
});

describe("cut off", () => {
  it.each(["SIGINT", "SIGTERM", "SIGHUP"] as const)("by %s, it revokes the token wherever it is", async (signal) => {
    for (const path of ["/app", "/app/installations", TOKENS, "/installation/repositories", "/graphql", "/installation/token"]) {
      calls = [];
      change = () => ({ delay: 60 });
      let sent = false;
      const r = await run({ kill: (c) => { if (sent || c.path.split("?")[0] !== path) return; sent = true; return signal; } });
      expect([path, sent, r.status]).toEqual([path, true, 130]);
      expect(r.out).toContain("실패  중간에 끊음");
      expect(revoked()).toBe(["/app", "/app/installations"].includes(path) ? 0 : 1);
    }
  });

  it("twice, it still revokes", async () => {
    change = () => ({ delay: 60 });
    const r = await run({ kill: (c) => (c.path === "/installation/token" || c.path === "/graphql" ? "SIGINT" : undefined) });
    expect([r.status, revoked()]).toEqual([130, 1]);
  });
});

describe("the key", () => {
  it("of another App is refused", async () => {
    const r = await run({ pem: otherKey.privateKey });
    expect(r.status).toBe(1);
    expect(r.failed[0]).toContain("인증을 거절함");
    expect(revoked()).toBe(0);
  });

  it("that is broken, or something else, asks GitHub nothing", async () => {
    const ec = generateKeyPairSync("ec", { namedCurve: "P-256", privateKeyEncoding: { type: "pkcs8", format: "pem" }, publicKeyEncoding: { type: "spki", format: "pem" } });
    const locked = generateKeyPairSync("rsa", { modulusLength: 2048, privateKeyEncoding: { type: "pkcs8", format: "pem", cipher: "aes-256-cbc", passphrase: "x" }, publicKeyEncoding: { type: "spki", format: "pem" } });
    for (const pem of ["", "hello", key.privateKey.slice(0, 600), key.privateKey.replace(/\n.{20}/, "\n"), key.publicKey, ec.privateKey, locked.privateKey]) {
      const r = await run({ pem });
      expect([r.status, r.out]).toEqual([1, "실패  개인키 파일을 읽지 못함. GitHub에서 내려받은 RSA 개인키(.pem)인지 확인하세요\n"]);
    }
    expect((await run({ args: [APP, join(dir, "missing.pem")] })).status).toBe(1);
    expect((await run({ args: [APP, dir] })).status).toBe(1);
    expect(calls).toEqual([]);
  });

  it("may be PKCS#8 as well", async () => {
    const { createPrivateKey } = await import("node:crypto");
    expect((await run({ pem: createPrivateKey(key.privateKey).export({ type: "pkcs8", format: "pem" }) as string })).status).toBe(0);
  });

  it("is not looked at with arguments that are wrong, which are not shown", async () => {
    const file = join(dir, "app.pem");
    for (const args of [[], [APP], [file, APP], ["12x", file], ["-1", file], [APP, file, "more"], [APP, file, "--api=http://127.0.0.1:1"]]) {
      const r = await run({ args });
      expect([r.status, r.out]).toEqual([2, "사용법: node scripts/check-app.ts <App ID> <내려받은 .pem 파일>\n"]);
    }
    expect(calls).toEqual([]);
  });

  it("goes to no server but GitHub", async () => {
    expect(readFileSync(join(scripts, "check-app.ts"), "utf8").split("\n").filter((l) => l && !l.startsWith("//"))).toEqual([
      'import { main } from "./app-check.ts";', 'await main("https://api.github.com");',
    ]);
    expect(readFileSync(join(scripts, "app-check.ts"), "utf8").match(/process\.env[^\s)]*/g)).toEqual(["process.env.NODE_TLS_REJECT_UNAUTHORIZED"]);
    expect((await run({ env: { NODE_TLS_REJECT_UNAUTHORIZED: "0", NODE_NO_WARNINGS: "1" } })).status).toBe(1);
    expect(calls).toEqual([]);
    const { main } = await import("../../scripts/app-check.ts");
    for (const api of ["http://api.github.com", "https://api.github.com.example.com", "http://127.0.0.1:80@example.com", "http://localhost:1", ""]) {
      await expect(main(api)).rejects.toThrow("not a server");
    }
  });
});
