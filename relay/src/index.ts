import { type Env, limit } from "./config.ts";
import { fingerprint, MAX_BYTES, parse } from "./schema.ts";

export { Ledger } from "./ledger.ts";

export default {
  async fetch(request, env) {
    try {
      return await report(request, env);
    } catch {
      // Not logged: what went wrong could carry something of the request. The app tries again later.
      return answer(503);
    }
  },
} satisfies ExportedHandler<Env>;

async function report(request: Request, env: Env): Promise<Response> {
  if (new URL(request.url).pathname !== "/v1/report") return answer(404);
  if (request.method !== "POST") return answer(405, { Allow: "POST" });
  if (env.ACCEPTING !== "1") return answer(410);
  if (!/^application\/json\s*(;|$)/i.test(request.headers.get("Content-Type") ?? "")) return answer(400);
  const body = await read(request);
  if (typeof body === "number") return answer(body);
  const r = parse(body);
  if (r === null) return answer(400);
  if (r.app.versionCode < limit(env.MIN_VERSION_CODE)) return answer(202);
  const wait = await ledger(env).accept(r, await fingerprint(r), request.headers.get("CF-Connecting-IP") ?? "");
  return wait > 0 ? answer(429, { "Retry-After": String(wait) }) : answer(202);
}

/** The same answer whether the report was new, a repetition or dropped. */
const answer = (status: number, headers: Record<string, string> = {}) => Response.json({ ok: status === 202 }, { status, headers });

/** The body as text of printable ASCII, or the status to refuse it with. Never holds more than a report may have. */
async function read(request: Request): Promise<string | 400 | 413> {
  const declared = request.headers.get("Content-Length");
  if (declared !== null && !/^[0-9]+$/.test(declared)) return 400;
  if (Number(declared) > MAX_BYTES) return 413;
  if (request.body === null) return 400;
  let text = "";
  const ascii = new TextDecoder();
  try {
    for await (const chunk of request.body as ReadableStream<Uint8Array>) {
      if (text.length + chunk.length > MAX_BYTES) return 413;
      if (chunk.some((b) => b < 0x20 || b > 0x7e)) return 400;
      text += ascii.decode(chunk);
    }
  } catch {
    return 400;
  }
  return text;
}

/**
 * The one ledger. A setting that cannot be met is an error and never another object: it would be a second ledger, in a
 * place the privacy policy does not name.
 */
function ledger(env: Env) {
  const where = env.DO_JURISDICTION ?? "us";
  if (where !== "us" && where !== "") throw new Error("DO_JURISDICTION is neither us nor empty");
  // The name of an object is recorded outside its jurisdiction. This one says nothing.
  return (where === "us" ? env.LEDGER.jurisdiction("us") : env.LEDGER).getByName("ledger");
}
