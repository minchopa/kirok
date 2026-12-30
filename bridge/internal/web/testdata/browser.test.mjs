// 실제 브라우저 시험. PLAYWRIGHT_CORE에 playwright-core의 index.mjs 경로를 주면 돌고, 없으면 건너뛴다.
import { after, before, describe, test } from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import * as fx from "./fixtures.mjs";
import { mock, page as inlined } from "./mock.mjs";

const lib = process.env.PLAYWRIGHT_CORE, skip = lib ? false : "PLAYWRIGHT_CORE 없음";
let browser, dir;
before(async () => { if (skip) return; browser = await (await import(pathToFileURL(lib))).chromium.launch(); dir = mkdtempSync(join(tmpdir(), "kirok-viewer-")); });
after(async () => { await browser?.close(); if (dir) rmSync(dir, { recursive: true }); });

const U = (n, more = "") => `#/d/phone-1/${fx.uid(n)}${more}`;
async function tab(o = {}) {
  const c = await browser.newContext({ viewport: { width: 1280, height: 900 }, locale: "ko-KR", ...o }), p = await c.newPage();
  p.setDefaultTimeout(5000);
  p.bad = [];
  p.on("pageerror", (e) => p.bad.push(String(e.stack)));
  p.on("console", (m) => { if (m.type() === "error" && !/status of (401|404|409)|ERR_EMPTY_RESPONSE/.test(m.text())) p.bad.push(m.text()); });
  p.on("dialog", (d) => { p.bad.push("dialog " + d.message()); d.dismiss(); });
  return p;
}
async function web(docs, o = {}, two = false) {
  const st = mock(docs, { two }), url = await st.listen(), p = await tab(o);
  await p.goto(url + "/web/#code=TEST-CODE"); await p.waitForSelector(".item");
  return { st, url, p, done: async () => { assert.deepEqual(p.bad, []); await p.context().close(); st.server.closeAllConnections(); st.server.close(); } };
}
const text = (p, s) => p.locator(s).innerText();
const toast = (p, t) => p.locator(".toast", { hasText: t }).waitFor();
async function clean(p, where) {
  await p.waitForTimeout(120);
  const r = await p.evaluate(() => ({ pwned: window.pwned, img: document.querySelectorAll("img,iframe,object,embed,form[action]").length, scripts: document.scripts.length, on: [...document.querySelectorAll("*")].filter((e) => [...e.attributes].some((a) => /^on|^style$/i.test(a.name) && !/^(sw|fill)$/.test(e.getAttribute("class") || "") && a.name !== "style")).length, js: [...document.querySelectorAll("[href]")].map((a) => a.getAttribute("href")).filter((h) => !/^(#\/|\.\/|viewer\.css$|data:image|api\/d\/[\w%-]+\/items\/[0-9a-f]{32}\/events\.ics(\?key=[\w%.!~*'()-]*)?$)/.test(h)), bidi: /[\u202a-\u202e\u2066-\u2069]/.test(document.body.innerText) }));
  assert.deepEqual({ ...r, scripts: 0 }, { img: 0, scripts: 0, on: 0, js: [], bidi: false, ...(r.pwned === undefined ? { pwned: undefined } : {}) }, where);
}

// 서로 기대지 않으므로 넷씩 함께 돌린다.
describe("브라우저", { concurrency: 4 }, () => {
test("XSS: 웹", { skip }, async () => {
  const { st, p, done } = await web([fx.evilDoc(), fx.brokenDoc(), ...fx.normalDocs()], {}, true);
  st.devices[0].name = fx.EVIL; st.devices[1].name = "</option><script>window.pwned=1</script>";
  await p.reload(); await p.waitForSelector(".item"); await clean(p, "목록");
  await p.fill(".search input", "window.pwned"); await p.waitForSelector(".item mark"); await clean(p, "검색");
  await p.click(".item a.t"); await p.waitForSelector(".hero");
  for (const f of await p.$$(".fold")) await f.click();
  await clean(p, "상세"); assert.match(await text(p, "h1.iso"), /<\/script><script>/);
  await p.evaluate(() => { for (const e of document.querySelectorAll("*")) e.dispatchEvent(new MouseEvent("mouseover")); }); await clean(p, "마우스");
  await p.click('[aria-label="편집"]'); await p.fill("#e-title", "x" + fx.EVIL.slice(0, 150)); await clean(p, "편집"); await p.click(".savebar .pri"); await toast(p, "저장했어요");
  st.phone.conflict(fx.uid(90)); await p.evaluate(() => window.dispatchEvent(new Event("focus"))); await p.waitForSelector(".note-card"); await clean(p, "충돌");
  await p.evaluate((h) => { location.hash = h; }, U(91)); await p.waitForSelector("h1.iso"); assert.equal(await text(p, "h1.iso"), "7"); await clean(p, "깨진 문서");
  await done();
});

test("XSS: 파일", { skip }, async () => {
  const p = await tab(), bad = ["javascript:window.pwned=1//.html", "../x.html", "https://evil.example/a.html", "a/b.html"];
  writeFileSync(join(dir, "doc.html"), inlined({ mode: "doc", doc: fx.evilDoc(), index: "javascript:1//.html" }));
  writeFileSync(join(dir, "good [1].html"), inlined({ mode: "doc", doc: fx.normalDocs()[0], index: "index.html" }));
  writeFileSync(join(dir, "index.html"), inlined({ mode: "index", generated_at: fx.EVIL, items: [...bad.map((file) => ({ ...fx.item(fx.evilDoc()), file, md: file.replace("html", "md") })), { ...fx.item(fx.normalDocs()[0]), file: "good [1].html", md: "good [1].md" }] }));
  const at = (f) => pathToFileURL(join(dir, f)).href;
  await p.goto(at("doc.html")); await p.waitForSelector(".hero"); for (const f of await p.$$(".fold")) await f.click(); await clean(p, "녹음 하나"); assert.equal(await p.locator('[aria-label="목록으로"]').count(), 0);
  await p.goto(at("index.html")); await p.waitForSelector(".item"); await clean(p, "목록");
  assert.equal(await p.locator(".item a").count(), 2);
  await p.click(".item a.t"); await p.waitForSelector(".hero"); assert.match(decodeURIComponent(p.url()), /good \[1\]\.html$/);
  await p.click('[aria-label="목록으로"]'); await p.waitForSelector(".item"); assert.deepEqual(p.bad, []);
  writeFileSync(join(dir, "broken.html"), inlined({ mode: "??" })); await p.goto(at("broken.html")); assert.match(await text(p, "#app"), /읽지 못했어요/);
  await p.context().close();
});

test("캘린더 파일: 웹에서는 받고, 내보낸 파일에는 없다", { skip }, async () => {
  const doc = fx.normalDocs()[0];
  const { p, st, done } = await web([doc]);
  await p.click(".item .t"); await p.waitForSelector(".card.events a");
  const [file] = await Promise.all([p.waitForEvent("download"), p.click(".card.events a")]);
  assert.equal(file.suggestedFilename(), "kirok-events.ics");
  assert.deepEqual(st.log.at(-1), ["GET", `/web/api/d/phone-1/items/${doc.uid}/events.ics?key=${encodeURIComponent(doc.summaries[0].key)}`]);
  await done();
  writeFileSync(join(dir, "events.html"), inlined({ mode: "doc", doc }));
  const f = await tab();
  await f.goto(pathToFileURL(join(dir, "events.html")).href); await f.waitForSelector(".card.events");
  assert.equal(await f.locator(".card.events a").count(), 0);
  await f.context().close();
});

test("폰이 거절한 삭제는 안내가 남고, 확인하면 사라진다", { skip }, async () => {
  const doc = fx.normalDocs()[0];
  const { p, st, done } = await web([doc]);
  await p.click(".item .t"); await p.waitForSelector("h1.iso");
  await p.click('.dhead [aria-label="삭제"]'); await p.click(".btn.bad"); await toast(p, "휴지통으로 옮겼어요");
  st.phone.refuse(doc.uid);
  await p.evaluate((h) => { location.hash = h; }, `#/d/phone-1/${doc.uid}`); await p.evaluate(() => window.dispatchEvent(new Event("focus")));
  await p.waitForSelector(".note-card");
  const card = await text(p, ".note-card");
  assert.match(card, /폰에서 삭제하지 못했어요/); assert.match(card, /폰에 없는 녹음입니다/); assert.doesNotMatch(card, /다시 적용/);
  await p.click(".note-card .btn"); await p.waitForSelector(".note-card", { state: "detached" });
  await done();
});

const boxes = (p) => p.locator(".todos [role=checkbox]").evaluateAll((l) => l.map((e) => e.getAttribute("aria-checked")));
const patched = (st) => st.log.filter((l) => l[0] === "PATCH").map((l) => l[2].set.todos);

test("할 일 체크: 바로 보이고 폰에 보낸다", { skip }, async () => {
  const doc = fx.normalDocs()[0], [a, b, c] = doc.summaries[0].todos;
  const { p, st, done } = await web([doc]), r = st.devices[0].docs.get(doc.uid);
  await p.click(".item .t"); await p.waitForSelector(".todos .tick");
  assert.deepEqual(await boxes(p), ["true", "false", "false"]);
  // 답이 늦어도 화면은 바로 바뀌고, 그동안 더 누른 것은 다음에 함께 보낸다.
  let release; const held = new Promise((ok) => { release = ok; });
  await p.route("**/api/d/*/items/*", async (route) => { if (route.request().method() === "PATCH") await held; await route.continue(); });
  await p.click(`[data-todo="${b.id}"]`); assert.deepEqual(await boxes(p), ["true", "true", "false"]);
  assert.equal(await text(p, ".todos .num"), "2 / 3");
  await p.click(`[data-todo="${c.id}"]`); await p.click(`[data-todo="${a.id}"]`); assert.deepEqual(await boxes(p), ["false", "true", "true"]);
  assert.equal(await p.evaluate(() => document.activeElement.dataset.todo), a.id); // 다시 그려도 초점이 남는다
  await p.keyboard.press("Space"); assert.deepEqual(await boxes(p), ["true", "true", "true"]);
  release(); await p.waitForSelector("text=폰에 반영 대기: 할 일 체크");
  assert.deepEqual(r.edit.set.todos, { [b.id]: true, [c.id]: true, [a.id]: true });
  assert.equal(patched(st)[0][b.id], true); assert.equal(Object.keys(patched(st)[0]).length, 1);
  assert.equal(patched(st).length, 2);
  await p.waitForSelector(".item >> text=할 일 3/3");
  assert.deepEqual(await boxes(p), ["true", "true", "true"]);
  await done();
});

test("할 일 체크: 폰이 거절하면 되돌리고 알린다", { skip }, async () => {
  const doc = fx.normalDocs()[0], b = doc.summaries[0].todos[1];
  const { p, st, done } = await web([doc]);
  await p.click(".item .t"); await p.click(`[data-todo="${b.id}"]`); await p.waitForSelector("text=폰에 반영 대기: 할 일 체크");
  st.phone.reject(doc.uid, "다시 요약되어 할 일 목록이 바뀌었습니다"); await p.evaluate(() => window.dispatchEvent(new Event("focus")));
  await p.waitForSelector(".note-card");
  const card = await text(p, ".note-card");
  assert.match(card, /할 일 체크를 폰에 반영하지 못했어요/); assert.match(card, /다시 요약되어/); assert.doesNotMatch(card, /다시 적용/);
  assert.deepEqual(await boxes(p), ["true", "false", "false"]);
  await p.click(".note-card .btn"); await p.waitForSelector(".note-card", { state: "detached" });
  await done();
});

test("할 일 체크: 저장하지 못하면 되돌리고, 그사이 바뀐 녹음에는 다시 보낸다", { skip }, async () => {
  const doc = fx.normalDocs()[0], [, b, c] = doc.summaries[0].todos;
  const { p, st, done } = await web([doc]), r = st.devices[0].docs.get(doc.uid);
  await p.click(".item .t"); await p.waitForSelector(".todos .tick");
  st.fail = 1; await p.click(`[data-todo="${b.id}"]`); await toast(p, "체크를 되돌렸어요");
  await p.waitForFunction((id) => document.querySelector(`[data-todo="${id}"]`).getAttribute("aria-checked") === "false", b.id);
  st.fail = 0;
  // 알림 없이 바뀐 녹음: 409 뒤에 새 번호로 다시 보낸다.
  r.doc.note = "폰에서 고친 메모"; r.rev++;
  await p.click(`[data-todo="${b.id}"]`); await p.waitForSelector("text=폰에 반영 대기: 할 일 체크");
  assert.deepEqual(r.edit.set.todos, { [b.id]: true }); await p.waitForSelector("text=폰에서 고친 메모");
  // 다시 요약되어 그 할 일이 없어졌으면 보내지 않고 알린다.
  const before = patched(st).length;
  r.doc.summaries[0].todos = r.doc.summaries[0].todos.filter((t) => t.id !== c.id); r.edit = null; r.rev++;
  await p.click(`[data-todo="${c.id}"]`); await toast(p, "할 일 목록이 바뀌어");
  await p.waitForSelector(`[data-todo="${c.id}"]`, { state: "detached" });
  assert.equal(r.edit, null); assert.equal(patched(st).length, before + 1);
  await done();
});

test("할 일 체크: 휴지통, 파일, 이름 없는 할 일은 보기만 한다", { skip }, async () => {
  const [doc, old] = fx.normalDocs(), bin = { ...fx.normalDocs()[0], uid: fx.uid(30), title: "버린 회의", trashed: true };
  delete old.summaries[0].todos[0].id;
  const { p, done } = await web([doc, old, bin]);
  await p.evaluate((h) => { location.hash = h; }, `#/d/phone-1/${old.uid}`); await p.waitForSelector(".todos .todo");
  assert.equal(await p.locator(".todos button").count(), 0);
  await p.evaluate((h) => { location.hash = h; }, `#/d/phone-1/trash/${bin.uid}`); await p.waitForSelector("text=버린 회의 >> nth=1"); await p.waitForSelector(".todos .todo");
  assert.equal(await p.locator(".todos button").count(), 0);
  await done();
  writeFileSync(join(dir, "todos.html"), inlined({ mode: "doc", doc }));
  const f = await tab();
  await f.goto(pathToFileURL(join(dir, "todos.html")).href); await f.waitForSelector(".todos .todo");
  assert.equal(await f.locator(".todos button").count(), 0);
  assert.match(await text(f, ".todos"), /공개 일정 확정/);
  await f.context().close();
});

test("많은 자료: 녹음 2,000개, 전사문 5,000줄", { skip }, async (t) => {
  const { p, done } = await web([fx.bigDoc(), ...fx.manyDocs()]);
  assert.ok(await p.locator(".item").count() <= 180);
  await p.evaluate(() => { window.long = []; new PerformanceObserver((l) => l.getEntries().forEach((e) => window.long.push(Math.round(e.duration)))).observe({ type: "longtask" }); });
  for (let i = 0; i < 60 && await p.locator(".item").count() < 2001; i++) { await p.evaluate(() => { const l = document.querySelector(".pane.list"); l.scrollTop = l.scrollHeight; }); await p.waitForTimeout(40); }
  assert.equal(await p.locator(".item").count(), 2001);
  await p.evaluate((h) => { location.hash = h; }, U(92)); await p.waitForSelector(".hero"); await p.locator(".fold", { hasText: "전사문" }).click();
  await p.waitForFunction(() => document.querySelectorAll(".ln").length === 5000);
  await p.fill('[aria-label="전사문에서 찾기"]', "가격 표"); await p.waitForFunction(() => document.querySelectorAll(".ln").length === 1000);
  await p.fill(".pane.list .search input", "기록 1999"); await p.waitForFunction(() => document.querySelectorAll(".item").length === 1);
  const long = await p.evaluate(() => window.long); t.diagnostic("50ms를 넘긴 작업(ms): " + long.join(" ")); assert.ok(Math.max(0, ...long) < 600);
  await done();
});

test("쓰는 동안 폰의 값이 바뀌어도 글을 지킨다", { skip }, async () => {
  const { st, p, done } = await web(fx.normalDocs()), id = fx.uid(0), sync = () => p.evaluate(() => window.dispatchEvent(new Event("focus")));
  await p.evaluate((h) => { location.hash = h; }, U(0)); await p.click('[aria-label="편집"]');
  await p.fill("#e-title", "내가 쓴 제목");
  st.phone.change(id, (d) => { d.note = "폰에서 고친 메모"; }); await sync(); await p.waitForFunction(() => document.querySelector("#e-note").value === "폰에서 고친 메모");
  assert.equal(await p.inputValue("#e-title"), "내가 쓴 제목"); assert.equal(await p.locator(".note-card").count(), 0);
  st.phone.change(id, (d) => { d.title = "폰 제목"; }); await sync(); await p.waitForSelector(".note-card"); assert.match(await text(p, ".note-card"), /폰 제목/); assert.equal(await p.inputValue("#e-title"), "내가 쓴 제목");
  // 알림 없이 바뀐 값: 저장할 때 409. 겹치지 않는 칸이면 저절로 다시 저장한다.
  st.devices[0].docs.get(id).doc.note = "또 고친 메모"; st.devices[0].docs.get(id).rev++;
  await p.click(".savebar .pri"); await toast(p, "저장했어요");
  assert.deepEqual(st.log.filter((l) => l[0] === "PATCH").map((l) => l[2].set), [{ title: "내가 쓴 제목" }, { title: "내가 쓴 제목" }]);
  // 겹치는 칸이면 멈추고 묻는다.
  await p.click('[aria-label="편집"]'); await p.fill("#e-note", "내 메모"); st.phone.apply(id); const r = st.devices[0].docs.get(id); r.doc.note = "폰의 새 메모"; r.rev++;
  await p.click(".savebar .pri"); await p.waitForSelector(".note-card"); assert.equal(await p.inputValue("#e-note"), "내 메모"); assert.equal(r.edit, null);
  await p.click(".savebar .pri"); await toast(p, "저장했어요"); assert.equal(r.edit.set.note, "내 메모");
  // 충돌 뒤 다시 적용
  await p.waitForSelector(".savebar", { state: "detached" }); st.phone.conflict(id); await sync(); await p.waitForSelector(".note-card"); assert.match(await text(p, ".note-card"), /내 메모/);
  await p.click("text=다시 적용"); await p.waitForSelector(".note-card", { state: "detached" }); assert.equal(r.edit.set.note, "내 메모"); assert.equal(r.conflict, null);
  st.phone.remove(id); await sync(); await p.waitForSelector("text=지워졌거나 없는 녹음이에요");
  await done();
});

test("로그인이 풀려도 쓰던 글이 남는다", { skip }, async () => {
  const { st, p, done } = await web(fx.normalDocs());
  assert.equal(await p.evaluate(() => location.href.includes("code")), false); assert.equal(await p.evaluate(() => history.length <= 3), true);
  await p.evaluate((h) => { location.hash = h; }, U(1)); await p.click('[aria-label="편집"]'); await p.fill("#e-note", "쓰던 글"); await p.fill("#e-tags", "쓰던태그");
  st.sessions.clear(); await p.click(".savebar .pri"); await p.waitForSelector("form"); assert.match(await text(p, "form"), /쓰던 글은 그대로/); assert.equal(await p.locator(".panes").isVisible(), false);
  await p.fill("#code", "wrong"); await p.click("form .pri"); await p.waitForSelector("text=코드가 맞지 않거나");
  await p.evaluate(() => { location.hash = "#code=TEST-CODE"; }); await p.waitForSelector("#e-note"); assert.equal(await p.inputValue("#e-note"), "쓰던 글"); assert.equal(await p.evaluate(() => location.hash), U(1, "/edit"));
  await p.click(".savebar .pri"); await toast(p, "저장했어요"); assert.deepEqual(st.devices[0].docs.get(fx.uid(1)).edit.set, { tags: ["일정", "쓰던태그"], note: "쓰던 글" });
  // 쓰던 글이 없으면 화면의 내용도 지운다
  st.sessions.clear(); await p.evaluate(() => window.dispatchEvent(new Event("focus"))); await p.waitForSelector("form"); assert.equal(await p.locator(".item, article").count(), 0);
  await p.fill("#code", "testcode"); await p.keyboard.press("Enter"); await p.waitForSelector(".hero");
  st.fail = 1; await p.evaluate(() => window.dispatchEvent(new Event("focus"))); await p.waitForSelector("text=PC에 연결하지 못했어요"); assert.equal(await p.locator(".hero").count(), 1); st.fail = 0;
  await done();
});

test("뒤로 가기와 키보드", { skip }, async () => {
  const { p, done } = await web(fx.normalDocs(), { viewport: { width: 360, height: 740 } }), hash = () => p.evaluate(() => location.hash);
  await p.keyboard.press("/"); await p.keyboard.press("ArrowDown"); await p.keyboard.press("ArrowDown"); await p.keyboard.press("Enter"); await p.waitForSelector(".hero"); assert.equal(await hash(), U(1));
  await p.keyboard.press("Escape"); await p.waitForFunction(() => document.activeElement.matches(".item a.t")); assert.equal(await text(p, ":focus"), "일정 조율 통화");
  await p.keyboard.press("Enter"); await p.waitForSelector(".hero"); await p.goBack(); await p.waitForSelector(".item >> visible=true");
  await p.goForward(); await p.click('[aria-label="편집"]'); await p.fill("#e-title", "아직");
  await p.goBack(); await p.waitForSelector("dialog"); assert.equal(await hash(), U(1, "/edit")); await p.keyboard.press("Escape"); await p.waitForSelector("dialog", { state: "detached" }); assert.equal(await p.inputValue("#e-title"), "아직");
  await p.keyboard.press("Escape"); await p.waitForSelector("dialog"); await p.click("dialog >> text=계속 쓰기"); await p.waitForSelector("dialog", { state: "detached" }); assert.equal(await p.inputValue("#e-title"), "아직");
  await p.goBack(); await p.click("dialog .bad"); await p.waitForSelector(".hero"); assert.equal(await hash(), U(1));
  await done();
});

test("삭제, 되돌리기, 완전히 삭제, 로그아웃, 기기", { skip }, async () => {
  const { st, p, done } = await web(fx.normalDocs(), {}, true), r = st.devices[0].docs.get(fx.uid(2));
  await p.evaluate((h) => { location.hash = h; }, U(2)); await p.click('.acts [aria-label="삭제"]'); await p.keyboard.press("Escape"); assert.equal(r.edit, null);
  await p.click('.acts [aria-label="삭제"]'); await p.click("dialog .bad"); await toast(p, "휴지통으로"); assert.equal(r.edit.action, "trash");
  await p.click('[aria-label="더보기"]'); await p.click("text=휴지통 2"); await p.click(".item >> text=도시와 물길"); await p.click("text=되돌리기"); await toast(p, "되돌렸어요"); assert.equal(r.edit.action, "restore");
  await p.click(".item >> text=버린 녹음"); await p.click('[aria-label="완전히 삭제"]'); await p.click("dialog .bad"); await toast(p, "완전히"); assert.equal(st.devices[0].docs.get(fx.uid(7)).edit.action, "purge");
  await p.selectOption(".pick", "tab-2"); await p.waitForFunction(() => document.querySelectorAll(".item").length === 2);
  await p.click('[aria-label="더보기"]'); await p.click("text=모든 기기에서 로그아웃"); await p.click("dialog .pri"); await p.waitForSelector("form"); assert.equal(st.sessions.size, 0); assert.deepEqual(st.log.at(-1)[2], { all: true });
  await done();
});

test("360px와 글자 200%에서 옆으로 넘치지 않는다", { skip }, async () => {
  const { p, done } = await web([fx.evilDoc(), ...fx.normalDocs(), fx.bigDoc()], { viewport: { width: 360, height: 740 } }, true);
  for (const size of ["100%", "200%"]) for (const h of ["#/d/phone-1", "#/d/phone-1/stats", U(0), U(90), U(92), U(0, "/edit")]) {
    await p.evaluate(([s, x]) => { document.documentElement.style.fontSize = s; location.hash = x; }, [size, h]); await p.waitForTimeout(150);
    const wide = await p.evaluate(() => [...document.querySelectorAll(".pane")].filter((x) => x.offsetParent !== null || getComputedStyle(x).display !== "none").flatMap((x) => [...x.querySelectorAll("*")].filter((e) => !e.closest(".bar, .sr, svg") && e.getBoundingClientRect().right > innerWidth + 1).map((e) => e.tagName + "." + e.getAttribute("class"))));
    assert.deepEqual(wide.slice(0, 3), [], size + " " + h);
  }
  await done();
});
});
