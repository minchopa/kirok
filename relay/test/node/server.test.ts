import { connect } from "node:net";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import { report } from "../reports.ts";
import { relay, withGitHub } from "./relay.ts";

/** Sends bytes as they are, which no HTTP client would do, and returns the status, 0 for a line that is cut or -1 for no answer. */
function raw(url: URL, head: string[], body: string, end = false): Promise<number> {
  return new Promise((done) => {
    const socket = connect(Number(url.port), url.hostname, () => {
      socket.write([`POST /v1/report HTTP/1.1`, "Host: relay.example", "Content-Type: application/json", ...head, "", body].join("\r\n"));
      if (end) socket.end();
    });
    let text = "";
    socket.setTimeout(4000, () => { socket.destroy(); done(-1); });
    socket.on("data", (d) => {
      text += d.toString("latin1");
      const status = /^HTTP\/1\.1 ([0-9]{3})/.exec(text)?.[1];
      if (status) { socket.destroy(); done(Number(status)); }
    });
    socket.on("close", () => done(0));
    socket.on("error", () => done(0));
  });
}

describe.each([undefined, "staging"])("the first deployment, ACCEPTING=0 and not one secret (environment: %s)", (env) => {
  const server = relay({ env, vars: { ACCEPTING: "0" } });
  beforeAll(async () => { await server.listen(); }, 30_000);
  afterAll(() => server.close());

  it("answers 410, never an error, and wakes no ledger", async () => {
    const names = Object.keys(await server.getWorker().getEnv());
    expect(names).toContain("LEDGER");
    // What a .dev.vars of this folder could put in would make the test worthless.
    expect(names.filter((n) => n.startsWith("GH_") || n === "GITHUB_API")).toEqual([]);
    const post = (body: string, headers: Record<string, string> = { "Content-Type": "application/json" }) =>
      server.fetch("/v1/report", { method: "POST", headers, body });
    for (const r of [await post(JSON.stringify(report())), await post(JSON.stringify(report())), await post("{"), await post(""), await post("x".repeat(9000)), await post("x", {})]) {
      expect([r.status, await r.text()]).toEqual([410, '{"ok":false}']);
    }
    const other = [await server.fetch("/v1/report"), await server.fetch("/"), await server.fetch("/v1/report/")];
    expect(other.map((r) => r.status)).toEqual([405, 404, 404]);
    expect(await server.getWorker().listDurableObjectIds("LEDGER")).toEqual([]);
    expect(server.getLogs()).toEqual([]);
  });
});

describe("over a socket", () => {
  let r: Awaited<ReturnType<typeof withGitHub>>;
  beforeAll(async () => { r = await withGitHub(); }, 30_000);
  afterAll(() => r.close());

  const accepted = async () => {
    const storage = await r.server.getWorker().getDurableObjectStorage("LEDGER", { name: "ledger" });
    return ((await storage.exec("SELECT coalesce(sum(accepted), 0) AS n FROM daily")) as unknown as { n: number }[])[0]!.n;
  };

  it("counts only what arrived whole", async () => {
    const text = () => JSON.stringify(report());
    const n = text().length;
    const chunked = (t: string, size: number) => (t.match(new RegExp(`.{1,${size}}`, "g")) ?? []).map((c) => `${c.length.toString(16)}\r\n${c}\r\n`).join("");
    const T = "Transfer-Encoding: chunked";
    const before = await accepted();
    expect(await raw(r.url, [`Content-Length: ${n}`], text())).toBe(202);
    expect(await raw(r.url, [T], `${chunked(text(), 100)}0\r\n\r\n`)).toBe(202);
    expect(await accepted()).toBe(before + 2);

    const refused = {
      "no length and no body": await raw(r.url, [], ""),
      "length 0": await raw(r.url, ["Content-Length: 0"], ""),
      "a length that is too small": await raw(r.url, [`Content-Length: ${n - 1}`], text()),
      "a length that is too large, and the end": await raw(r.url, [`Content-Length: ${n + 1}`], text(), true),
      "9 KB": await raw(r.url, ["Content-Length: 9216"], "x".repeat(9216)),
      "9 KB announced, nothing sent": await raw(r.url, ["Content-Length: 9216"], ""),
      "9 KB in chunks without a length": await raw(r.url, [T], `${chunked("x".repeat(9216), 512)}0\r\n\r\n`),
      "chunks without a last one": await raw(r.url, [T], chunked("x".repeat(20_000), 1000)),
      "a chunk that is cut": await raw(r.url, [T], `${n.toString(16)}\r\n${text().slice(0, 100)}`, true),
      "a length that is no number": await raw(r.url, ["Content-Length: abc"], text()),
      "a negative length": await raw(r.url, ["Content-Length: -5"], text()),
      "two lengths": await raw(r.url, [`Content-Length: ${n}`, "Content-Length: 5"], text()),
      "a compressed body": await raw(r.url, [`Content-Length: ${n}`, "Content-Encoding: gzip"], text().replace("{", "\x1f")),
    };
    console.info("over a socket:", JSON.stringify(refused));
    expect(refused["9 KB"]).toBe(413);
    expect(refused["9 KB announced, nothing sent"]).toBe(413);
    expect(refused["9 KB in chunks without a length"]).toBe(413);
    expect(refused["chunks without a last one"]).toBe(413);
    // Where the sender hung up, the server in front of the relay may answer by itself: nobody is there to read it.
    for (const [what, status] of Object.entries(refused)) expect(/end$|cut$/.test(what) ? [0, 400, 500] : [400, 413], what).toContain(status);
    expect(await accepted()).toBe(before + 2);
    // So a 500 was not the relay's.
    expect(r.server.getLogs()).toEqual([]);
  });
});
