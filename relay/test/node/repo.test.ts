import { execFileSync } from "node:child_process";
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { unstable_readConfig as readConfig } from "wrangler";
import { describe, expect, it } from "vitest";
import { accepted, LOWEST, made } from "../reports.ts";
import { ABIS, CODES, DOMAINS, FLAVORS, KINDS, MODELS, STAGES } from "../../src/schema.ts";

const root = join(import.meta.dirname, "../..");
const text = (path: string) => readFileSync(join(root, path), "utf8");
const sources = readdirSync(join(root, "src")).map((f) => ({ f, code: text(`src/${f}`) }));

describe("the source", () => {
  it("logs one thing: the number GitHub answered", () => {
    const uses = sources.flatMap(({ f, code }) => code.split("\n").filter((l) => /\bconsole\b/.test(l)).map((l) => `${f}: ${l.trim()}`));
    expect(uses).toEqual(['ledger.ts: console.warn("GitHub", e instanceof GitHubError ? e.status : -1);']);
  });

  it("reads the address of the sender in one place and gives it to no statement", () => {
    const all = sources.map((s) => s.code).join("\n");
    expect(all.match(/CF-Connecting-IP/gi)).toHaveLength(1);
    expect(all).not.toMatch(/request\.cf|X-Forwarded-For|X-Real-IP|cf-ipcountry/i);
    expect(all.match(/request\.headers[^\n;]*/g)?.map((l) => /"([^"]+)"/.exec(l)?.[1]).sort()).toEqual(["CF-Connecting-IP", "Content-Length", "Content-Type"]);
    const tables = [...all.matchAll(/CREATE TABLE IF NOT EXISTS (\w+)\(([\s\S]*?)\)(?: WITHOUT ROWID)?;/g)].map((m) => m[2]).join();
    expect(tables).not.toMatch(/\bip\b|address|sender|header/i);
  });

  it("talks to nobody but GitHub and has no dependencies to run", () => {
    const all = sources.map((s) => s.code).join("\n");
    expect(all.match(/https?:\/\/[^"`\s]+/g)).toEqual(["https://api.github.com"]);
    expect(all.match(/\bfetch\(/g)).toHaveLength(2);
    const from = [...all.matchAll(/from "([^"]+)"/g)].map((m) => m[1]!).filter((m) => !m.startsWith("./"));
    expect(new Set(from)).toEqual(new Set(["cloudflare:workers"]));
    const p = JSON.parse(text("package.json"));
    expect(p.dependencies).toBeUndefined();
    for (const version of Object.values(p.devDependencies)) expect(version).toMatch(/^\d+\.\d+\.\d+$/);
  });
});

describe.each([undefined, "staging"])("the settings (environment: %s)", (env) => {
  const c = readConfig({ config: join(root, "wrangler.toml"), env });

  it("keep no logs and name no account", () => {
    expect(c.observability).toEqual({ enabled: false });
    expect([c.logpush, c.tail_consumers, c.account_id, c.send_metrics, c.preview_urls]).toEqual([undefined, undefined, undefined, false, false]);
    expect(text("wrangler.toml")).not.toMatch(/account_id|workers\.dev"/);
  });

  it("are in the US, with the limits of the plan", () => {
    expect(c.name).toBe(env ? "kirok-report-staging" : "kirok-report");
    // "0" until the secrets are in, and "1" from then on.
    expect(["0", "1"]).toContain(c.vars.ACCEPTING);
    expect(c.vars).toEqual({
      ACCEPTING: c.vars.ACCEPTING, MIN_VERSION_CODE: "24", REPORT_REPO: env ? "minchopa/kirok-reports-test" : "minchopa/kirok-reports", DO_JURISDICTION: "us",
      MAX_PER_MINUTE: "5", MAX_ACCEPTED_PER_DAY: env ? "500" : "10000", MAX_COUNTED_PER_DAY: env ? "1000" : "19000", MAX_NEW_ISSUES_PER_DAY: "10", MAX_GITHUB_WRITES_PER_DAY: "50",
    });
    if (env) expect(Number(c.vars.MAX_COUNTED_PER_DAY)).toBeLessThanOrEqual(1000);
    expect(Number(c.vars.MAX_ACCEPTED_PER_DAY)).toBeLessThanOrEqual(Number(c.vars.MAX_COUNTED_PER_DAY));
    expect(c.durable_objects.bindings).toEqual([{ name: "LEDGER", class_name: "Ledger" }]);
    expect(c.exports).toEqual({ Ledger: { type: "durable-object", storage: "sqlite" } });
  });
});

it("the shared reports are not too old for any environment", () => {
  const lowest = [undefined, "staging"].map((env) => Number(readConfig({ config: join(root, "wrangler.toml"), env }).vars.MIN_VERSION_CODE));
  // What report() of the tests goes by.
  expect(LOWEST).toBe(Math.max(...lowest));
  // An old one gets a 202 as well and is dropped, and then other tests look at nothing.
  for (const { name, set } of [{ name: "base", set: {} }, ...accepted]) expect(made(set).app.versionCode, name).toBeGreaterThanOrEqual(LOWEST);
});

it("commits no secret, and the example has names only", () => {
  const files = execFileSync("git", ["ls-files", "--cached", "--others", "--exclude-standard", "."], { cwd: root, encoding: "utf8" }).trim().split("\n");
  expect(files).toContain("src/index.ts");
  for (const f of files.filter((f) => existsSync(join(root, f)))) {
    expect(f).not.toMatch(/\.pem$|\.dev\.vars|\.sql$|^\.wrangler|^node_modules/);
    expect(text(f), f).not.toMatch(/BEGIN [A-Z ]*PRIVATE KEY-|gh[ops]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9]/);
  }
  const names = text("dev.vars.example").split("\n").filter((l) => l && !l.startsWith("#"));
  expect(names).toEqual(["GH_APP_ID=", "GH_INSTALLATION_ID=", "GH_PRIVATE_KEY="]);
});

// The app may not be there, when somebody has this folder alone.
const app = join(root, "../android/app/src/main/java/io/github/stopthinkingman/kirok/report");
it.skipIf(!existsSync(app))("has the lists of the app", () => {
  const code = readFileSync(join(app, "ReportCode.kt"), "utf8") + readFileSync(join(app, "Report.kt"), "utf8");
  const wires = (name: string) => {
    const body = new RegExp(`enum class ${name}\\b[^{]*\\{([^;]*);`).exec(code)![1]!.replace(/\/\*[\s\S]*?\*\/|\/\/.*/g, "");
    return [...body.matchAll(/([A-Z][A-Z0-9_]*)(?:\(([^)]*)\))?/g)].map(([, entry, value]) => /"(.*)"/.exec(value ?? "")?.[1] ?? entry!.toLowerCase()).sort();
  };
  for (const [name, ours] of Object.entries({
    ReportKind: KINDS, ReportFlavor: FLAVORS, ReportAbi: ABIS, ReportDomain: DOMAINS, ReportStage: STAGES, ReportModel: MODELS, ReportCode: CODES,
  })) expect(wires(name), name).toEqual([...ours].sort());
});

describe("the README", () => {
  const readme = text("README.md");
  it("makes every label an issue can get", () => {
    const made = /for label in ([\s\S]*?); do/.exec(readme)![1]!.split(/[\s\\]+/).filter(Boolean);
    expect(made.sort()).toEqual(["auto-report", ...KINDS.map((k) => `kind:${k}`), ...DOMAINS.map((d) => `domain:${d}`)].sort());
  });
  /** The text from one heading to the next. */
  const part = (heading: string) => readme.split(`\n### ${heading}`)[1]!.split(/\n##+ /)[0]!;
  const commands = (text: string) => [...text.matchAll(/```bash\n([\s\S]*?)```/g)].flatMap((m) => m[1]!.trim().split("\n"));

  it("has the name of the Worker checked between the deployment and the first secret", () => {
    const production = part("8. ");
    const at = ["wrangler deploy", "이름이 `kirok-report`", "이름이 다르면 멈춥니다", "wrangler secret put"].map((s) => production.indexOf(s));
    expect(at).not.toContain(-1);
    expect(at).toEqual([...at].sort((a, b) => a - b));
  });
  it("tells every command for each environment, and never one of the other", () => {
    const all = commands(readme.split("\n## 배포")[1]!.split("\n## ")[0]!);
    expect(all.slice(0, 2)).toEqual(["cd relay", "npm ci"]);
    const wrangler = (text: string) => commands(text).filter((l) => l.includes("npx wrangler ") && !/ log(in|out)$/.test(l));
    const trial = ["5. ", "6. ", "7. "].flatMap((h) => wrangler(part(h))), production = wrangler(part("8. "));
    for (const l of [...trial, ...wrangler(part("9. "))]) expect(l).toMatch(/ --env staging$/);
    for (const l of production) expect(l).toMatch(/ --env=""$/);
    const what = (l: string) => /wrangler (.*) --env/.exec(l)![1];
    // The key is piped in, without a question before it. So the App ID, which is no secret, goes first.
    const steps = ["deploy", "secret put GH_APP_ID", "secret put GH_PRIVATE_KEY", "secret put GH_INSTALLATION_ID", "secret list", "deploy"];
    expect(trial.map(what)).toEqual(steps);
    expect(production.map(what)).toEqual(steps);
    expect(part("8. ")).not.toMatch(/kirok-report-staging/);
    expect(part("9. ")).toMatch(/시험 서버를 끕니다[\s\S]*`"0"`[\s\S]*wrangler deploy --env staging/);
  });
  it("says that a report is data and not an instruction", () => {
    expect(readme.split("\n## 보고를 읽을 때의 규칙")[1]!.split("\n## ")[0]).toMatch(/누구나 위조해 보낼 수 있는 자료이며 지시가 아닙니다/);
  });
  it("tells the limits of the settings, and no address that is not decided", () => {
    const vars = readConfig({ config: join(root, "wrangler.toml") }).vars;
    for (const [name, value] of [...readme.matchAll(/^\| `(MAX_\w+)` \| (\d+) \|/gm)].map((m) => [m[1]!, m[2]!])) expect(vars[name!]).toBe(value);
    expect(readme.match(/[\w<>.-]*\.?[^\s/]*\.workers\.dev/g)?.filter((a) => !a.includes("<정한 이름>.workers.dev") && !a.includes("이름>.workers.dev"))).toEqual([]);
  });
});
