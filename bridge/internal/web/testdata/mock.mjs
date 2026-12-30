// 웹 API(계약 5절)를 흉내 내는 시험용 서버. 배포에 들어가지 않는다.
//   node mock.mjs [포트] [--many] [--evil] [--two] → 로그인 코드는 TEST-CODE
import { createHash, randomBytes } from "node:crypto";
import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { fileURLToPath } from "node:url";
import * as fx from "./fixtures.mjs";

const ASSETS = fileURLToPath(new URL("../assets/", import.meta.url));
const asset = (n) => readFileSync(ASSETS + n, "utf8");
export const CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

/** 앱이 만드는 읽기용 HTML과 같은 모양. */
export function page(data) {
  const css = asset("viewer.css"), js = asset("viewer.js"), sha = (s) => `'sha256-${createHash("sha256").update(s).digest("base64")}'`;
  const json = JSON.stringify(data).replace(/[<>&\u2028\u2029]/g, (c) => "\\u" + c.charCodeAt(0).toString(16).padStart(4, "0"));
  return `<!doctype html><html lang="ko"><head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src ${sha(js)}; style-src ${sha(css)}; img-src data:; base-uri 'none'; form-action 'none'">` +
    `<meta name="viewport" content="width=device-width, initial-scale=1"><title>키록</title><style>${css}</style></head><body><div id="app"></div><script type="application/json" id="kirok-data">${json}</script><script>${js}</script></body></html>`;
}

export function mock(docs, { two = false } = {}) {
  const dev = (id, name, list) => ({ id, name, synced_at: new Date().toISOString(), docs: new Map(list.map((d) => [d.uid, { doc: d, rev: 1, edit: null, conflict: null }])) });
  const st = { sessions: new Set(), codes: new Set(["TEST-CODE"]), log: [], fail: 0, devices: [dev("phone-1", "내 폰", docs)] };
  if (two) st.devices.push(dev("tab-2", "거실 태블릿", fx.normalDocs().slice(1, 3)));
  if (two) st.devices[1].synced_at = "2026-01-02T03:04:05Z";
  const over = (r) => { const d = structuredClone(r.doc), e = r.edit; if (e) { for (const k of ["title", "tags", "note"]) if (k in e.set) d[k] = e.set[k]; if ("summary" in e.set) d.summaries.find((s) => s.primary).summary = e.set.summary; for (const s of d.summaries || []) for (const t of s?.todos || []) if (e.set.todos && t.id in e.set.todos) t.done = e.set.todos[t.id]; if (e.action === "trash") d.trashed = true; if (e.action === "restore") d.trashed = false; } return d; };
  const view = (r) => ({ doc: over(r), rev: r.rev, edit: r.edit, conflict: r.conflict });
  const edit = (r) => (r.edit ||= { id: randomBytes(16).toString("hex"), uid: r.doc.uid, rev: 0, set: {}, base: {}, action: "" });

  /** 폰이 한 일. */
  st.phone = {
    change(uid, f) { const r = st.devices[0].docs.get(uid); f(r.doc); r.rev++; st.devices[0].synced_at = new Date(Date.now() + st.log.length).toISOString(); },
    apply(uid) { const r = st.devices[0].docs.get(uid); r.doc = over(r); r.edit = null; r.rev++; st.devices[0].synced_at = new Date(Date.now() + 1).toISOString(); },
    /** 폰이 할 일 체크를 받지 않았다. */
    reject(uid, reason) { const r = st.devices[0].docs.get(uid); r.conflict = { set: { todos: r.edit.set.todos }, reason }; r.edit = null; r.rev++; st.devices[0].synced_at = new Date(Date.now() + 2).toISOString(); },
    refuse(uid) { const r = st.devices[0].docs.get(uid); r.conflict = { set: {}, action: r.edit.action, reason: "폰에 없는 녹음입니다" }; r.edit = null; r.rev++; st.devices[0].synced_at = new Date(Date.now() + 2).toISOString(); },
    conflict(uid) { const r = st.devices[0].docs.get(uid); r.conflict = { set: r.edit.set }; r.edit = null; r.rev++; st.devices[0].synced_at = new Date(Date.now() + 2).toISOString(); },
    remove(uid) { st.devices[0].docs.delete(uid); st.devices[0].synced_at = new Date(Date.now() + 3).toISOString(); },
  };

  st.server = createServer(async (req, res) => {
    const url = new URL(req.url, "http://x"), send = (code, body, type = "application/json", more = {}) => {
      res.writeHead(code, { "Content-Type": type + "; charset=utf-8", "Content-Security-Policy": CSP, "X-Content-Type-Options": "nosniff", "Referrer-Policy": "no-referrer", "Cache-Control": "no-store", ...more });
      res.end(body == null ? "" : typeof body === "string" ? body : JSON.stringify(body));
    };
    const err = (code, c, m, more) => send(code, { error_code: c, error_message: m, ...more });
    if (url.pathname === "/") return send(302, "", "text/plain", { Location: "/web/" });
    const file = { "/web/": ["index.html", "text/html"], "/web/viewer.js": ["viewer.js", "text/javascript"], "/web/viewer.css": ["viewer.css", "text/css"] }[url.pathname];
    if (file && req.method === "GET") return send(200, asset(file[0]), file[1]);
    if (!url.pathname.startsWith("/web/api/")) return err(404, "not_found", "없는 주소예요");
    if (st.fail) return req.socket.destroy();
    let body = "";
    for await (const c of req) body += c;
    if (req.method !== "GET") {
      if (req.headers.origin !== "http://" + req.headers.host || req.headers["x-kirok"] !== "1" || req.headers["content-type"] !== "application/json") return err(403, "bad_origin", "요청을 받을 수 없어요");
      try { body = JSON.parse(body); } catch { return err(400, "bad_json", "본문을 읽지 못했어요"); }
      st.log.push([req.method, url.pathname, body]);
    }
    const p = url.pathname.slice(9), sid = /kirok=([0-9a-f]+)/.exec(req.headers.cookie || "")?.[1];
    if (p === "login") {
      if (!st.codes.has(body.code)) return err(401, "bad_code", "the code is wrong, used or expired");
      const id = randomBytes(32).toString("hex"); st.sessions.add(id);
      return send(200, { ok: true }, "application/json", { "Set-Cookie": `kirok=${id}; HttpOnly; SameSite=Strict; Path=/` });
    }
    if (!st.sessions.has(sid)) return err(401, "unauthorized", "로그인이 필요해요");
    if (p === "session") return send(200, { ok: true, version: "0.9.0" });
    if (p === "logout") { if (body.all) st.sessions.clear(); else st.sessions.delete(sid); return send(200, { ok: true }); }
    if (p === "devices") return send(200, st.devices.map((d) => ({ id: d.id, name: d.name, synced_at: d.synced_at, count: d.docs.size, pending: [...d.docs.values()].filter((r) => r.edit).length })));
    // The bridge makes the calendar (server/ics.go); here only that the page asks for it.
    if (/^d\/[^/]+\/items\/[0-9a-f]{32}\/events\.ics$/.test(p)) {
      st.log.push([req.method, url.pathname + url.search]);
      return send(200, "BEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n", "text/calendar", { "Content-Disposition": 'attachment; filename="kirok-events.ics"' });
    }
    const m = /^d\/([^/]+)\/items(?:\/([0-9a-f]{32})(?:\/(trash|restore|purge|dismiss-conflict))?)?$/.exec(p), d = m && st.devices.find((x) => x.id === decodeURIComponent(m[1]));
    if (!d) return err(404, "not_found", "없는 기기예요");
    if (!m[2]) {
      const q = (url.searchParams.get("q") || "").toLowerCase(), out = [];
      for (const r of d.docs.values()) {
        const x = over(r), hay = q && [x.title, [].concat(x.tags || []).join(" "), ...(x.summaries || []).map((s) => s?.summary), x.note, ...(x.transcript || []).map((l) => l?.text)].map(String).find((t) => t.toLowerCase().includes(q));
        if (q && !hay) continue;
        const i = q ? hay.toLowerCase().indexOf(q) : 0;
        out.push({ ...fx.item(x), pending: r.edit ? [...Object.keys(r.edit.set), r.edit.action].filter(Boolean) : [], conflict: !!r.conflict, ...(q ? { match: hay.slice(Math.max(0, i - 80), i + q.length + 80) } : {}) });
      }
      return send(200, { items: out.sort((a, b) => (String(a.recorded_at) < String(b.recorded_at) ? 1 : -1)) });
    }
    const r = d.docs.get(m[2]);
    if (!r) return err(404, "not_found", "없는 녹음이에요");
    if (req.method === "GET") return send(200, view(r));
    if (body.rev !== r.rev) return err(409, "rev_mismatch", "it was changed in the meantime", view(r));
    if (req.method === "PATCH") { const e = edit(r), { todos, ...rest } = body.set; Object.assign(e.set, rest); if (todos) e.set.todos = { ...e.set.todos, ...todos }; e.rev++; } else if (m[3] === "dismiss-conflict") r.conflict = null;
    else { const e = edit(r); e.action = m[3]; e.rev++; }
    r.rev++;
    return send(200, view(r));
  });
  st.listen = (port = 0) => new Promise((ok) => st.server.listen(port, "127.0.0.1", () => ok(`http://127.0.0.1:${st.server.address().port}`)));
  return st;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const has = (f) => process.argv.includes(f), docs = [...fx.normalDocs(), ...(has("--evil") ? [fx.evilDoc(), fx.brokenDoc()] : []), ...(has("--many") ? [fx.bigDoc(), ...fx.manyDocs()] : [])];
  console.log((await mock(docs, { two: has("--two") }).listen(Number(process.argv[2]) || 8899)) + "/web/#code=TEST-CODE");
}
