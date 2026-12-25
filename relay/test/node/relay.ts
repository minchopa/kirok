import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import { join } from "node:path";
import { createTestHarness } from "wrangler";
import { FakeGitHub } from "../fake-github.ts";
import { testKey } from "../keys.ts";

/** The relay as wrangler builds it, in a workerd with a socket. */
export const relay = (o: { env?: string; vars?: Record<string, string>; secrets?: Record<string, string> }) =>
  createTestHarness({ root: join(import.meta.dirname, "../.."), workers: [{ configPath: "wrangler.toml", ...o }] });

/** The trial environment with its secrets, and a server that stands in for GitHub. */
export async function withGitHub() {
  const { privateKey, publicKey } = testKey();
  const github = new FakeGitHub("minchopa/kirok-reports-test", publicKey);
  const api = createServer(async (q, s) => {
    const parts: Buffer[] = [];
    for await (const p of q) parts.push(p as Buffer);
    const body = Buffer.concat(parts);
    const r = await github.handle(new Request(`http://github.invalid${q.url}`, {
      method: q.method!, headers: q.headers as Record<string, string>, ...(body.length ? { body } : {}),
    }));
    s.writeHead(r.status, { "Content-Type": "application/json" }).end(await r.text());
  });
  await new Promise<void>((done) => api.listen(0, "127.0.0.1", done));
  const server = relay({
    env: "staging",
    vars: { ACCEPTING: "1", DO_JURISDICTION: "", MAX_PER_MINUTE: "1000", GITHUB_API: `http://127.0.0.1:${(api.address() as AddressInfo).port}` },
    secrets: { GH_APP_ID: "4242", GH_INSTALLATION_ID: "77", GH_PRIVATE_KEY: privateKey },
  });
  const { url } = await server.listen();
  return { github, server, url, close: async () => { await server.close(); api.close(); } };
}
