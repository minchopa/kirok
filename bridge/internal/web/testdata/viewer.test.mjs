// node --test internal/web/testdata/viewer.test.mjs : 브라우저 없이 도는 시험.
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";
import * as fx from "./fixtures.mjs";

const dir = new URL("../assets/", import.meta.url), css = readFileSync(new URL("viewer.css", dir), "utf8");
const ctx = vm.createContext({});
vm.runInContext(readFileSync(new URL("viewer.js", dir), "utf8"), ctx);
const K = vm.runInContext("KirokViewer", ctx);
const eq = (a, b, m) => assert.deepEqual(JSON.parse(JSON.stringify(a)), b, m);
const NOW = K.dayNum(2026, 12, 28);

test("파일 링크는 같은 폴더의 이름만", () => {
  assert.equal(K.fileHref("2026-12-28 1430 제목 [abcd1234].html", ".html"), "./" + encodeURIComponent("2026-12-28 1430 제목 [abcd1234].html"));
  assert.equal(K.fileHref("50% #1?.md", ".md"), "./50%25%20%231%3F.md");
  for (const bad of ["../a.html", "a/b.html", "a\\b.html", "javascript:alert(1)//.html", "//evil.example/a.html", ".html", ".a.html", "a.HTML", "a.md", "a.html\n", "\u202ea.html", "a\ud800.html", "", null, 3, {}, ["a.html"], "x".repeat(300) + ".html"]) assert.equal(K.fileHref(bad, ".html"), null, String(bad));
});

test("날짜와 길이", () => {
  const at = (s) => K.stamp(s);
  assert.equal(K.relative(at("2026-12-28T14:30:00+09:00"), NOW), "오늘 14:30");
  assert.equal(K.relative(at("2025-01-02T03:04:00+09:00"), NOW), "2025년 1월 2일 03:04");
  for (const bad of ["2026-02-30T10:00", "2026-13-01", "", null, "어제"]) assert.equal(at(bad), null);
  eq(["2026-12-28", "2026-12-27", "2026-12-26", "2026-11-30", "2027-01-05"].map((d) => K.group(at(d), NOW)), ["오늘", "어제", "이번 달", "2026년 11월", "오늘"]);
  assert.equal(K.group(at("2026-12-28"), K.dayNum(2026, 12, 31)), "이번 주");
  eq([0, 59999, 3723000, NaN, "x"].map(K.clock), ["0:00", "0:59", "1:02:03", "0:00", "0:00"]);
  eq([0, 3599000, 3600000, 5400000].map(K.span), ["0초", "1시간", "1시간", "1시간 30분"]);
});

test("일정", () => {
  const w = (e) => K.eventWhen(e, NOW);
  assert.equal(w({ date: "2026-12-30", time: "15:00", end_time: "16:00" }).when, "12월 30일 (수) 15:00~16:00");
  assert.equal(w({ date: "2026-12-30", time: "15:00", end_time: "14:00" }).when, "12월 30일 (수) 15:00");
  assert.equal(w({ date: "2026-12-27", end_date: "2027-01-02" }).far, "진행 중");
  assert.equal(w({ date: "2026-12-27" }).past, true);
  assert.equal(w({ date: "2026-02-31", said: "언젠가" }).when, "언젠가");
  assert.equal(w({}).when, "날짜 미정");
});

test("마크다운은 소제목, 목록, 굵게만", () => {
  eq(K.blocks("## 가\n- 나\n* 다\n1. 라\n\n마\n바"), [{ k: "h", v: ["가"] }, { k: "ul", v: ["나", "다"] }, { k: "ol", v: [["1", "라"]] }, { k: "p", v: ["마", "바"] }]);
  eq(K.inline("가 **나** 다 **"), [[false, "가 "], [true, "나"], [false, " 다 **"]]);
  assert.equal(K.plain("## 핵심\n- **가** 나\n1. 다"), "핵심 가 나 다"); assert.equal(K.plain("## 핵심 1. 물길 ## 더 볼 것"), "핵심 1. 물길 더 볼 것");
  const t = Date.now(); K.blocks("**".repeat(1e5)); K.inline("*".repeat(2e5)); K.inline("**a".repeat(1e5)); assert.ok(Date.now() - t < 1500);
});

test("깨진 문서도 읽는다", () => {
  for (const d of [null, 1, [], {}, fx.brokenDoc(), { summaries: 1, tags: {}, transcript: {} }]) { const n = K.normDoc(d); assert.ok(n.title); assert.equal(n.can.length, 0); }
  eq(K.normDoc({ summaries: [{ primary: true, summary: "x" }], base: { title: "t" } }).can, ["title"]); eq(K.normDoc({ summaries: [], base: { note: "n", summary: "s" } }).can, ["note"]);
  assert.equal(K.normDoc({ title: "a\u202eb" }).title, "ab");
});

test("보내는 중인 할 일 체크", () => {
  const doc = K.normDoc(fx.normalDocs()[0]), [a, b] = doc.summaries[0].todos;
  const shown = K.withTicks(doc, new Map([[a.id, false], [b.id, true]]));
  eq(shown.summaries[0].todos.map((t) => t.done), [false, true, false]);
  eq(doc.summaries[0].todos.map((t) => t.done), [true, false, false]); // 받은 문서는 그대로
  assert.equal(K.hasTodo(doc, a.id), true); assert.equal(K.hasTodo(doc, fx.todoId("없는 일")), false);
});

test("화자 비중", () => {
  eq(K.shares([{ name: "a", ms: 1, chars: 0 }]), []);
  eq(K.shares([{ name: "a", ms: 0, chars: 0 }, { name: "b", ms: 0, chars: 0 }]), []);
  eq(K.shares([{ name: "a", ms: 999, chars: 0 }, { name: "b", ms: 1, chars: 0 }, { name: "c", ms: 0, chars: 9 }]).map((s) => s.pct), ["100%", "1% 미만", "0%"]);
  const many = K.shares(fx.bigDoc().speakers);
  assert.equal(many.length, 8); assert.equal(many[7].name, "그 밖 5명"); assert.ok(Math.abs(many.reduce((a, s) => a + s.part, 0) - 1) < 1e-9);
});

test("개요의 수", () => {
  const items = ["2026-12-28", "2026-10-12", "2026-10-11", "2026-01-01", "2025-12-31"].map((d) => K.normItem({ recorded_at: d, tags: ["__proto__", "__proto__"], todo_count: 1, todo_done: 5, duration_ms: 6e4 }));
  const s = K.stats(items, NOW);
  assert.equal(s.weeks[11].v, 1); assert.equal(s.weeks[0].v, 1); assert.equal(s.weeks.reduce((a, w) => a + w.v, 0), 2);
  assert.equal(s.months[0].v, 1); assert.equal(s.months.reduce((a, w) => a + w.v, 0), 4);
  eq(s.tags, [{ name: "__proto__", v: 5 }]); assert.equal(s.done, 5); assert.equal(s.open.length, 0);
  assert.equal(K.stats([], NOW).n, 0);
});

test("주소", () => {
  const u = fx.uid(1);
  for (const h of ["#/d/a%2Fb", "#/d/a/stats", "#/d/a/trash", `#/d/a/${u}`, `#/d/a/${u}/edit`, `#/d/a/trash/${u}`]) assert.equal(K.routeHash(K.parseRoute(h)), h);
  assert.equal(K.parseRoute("#/d/%zz/x").dev, ""); assert.equal(K.parseRoute("#/d/a/<img>").uid, "");
});

test("쓰는 동안 바뀐 값", () => {
  const orig = { title: "가", note: "나", tags: ["a"], summary: "다" };
  const m = K.merge({ title: "내 제목", note: "나", tags: ["a"], summary: "다" }, orig, { title: "폰 제목", note: "폰 메모", tags: ["a"], summary: "다" });
  eq(m.theirs, { title: "폰 제목" }); eq(m.fill, { note: "폰 메모" }); assert.equal(m.val.title, "내 제목");
  eq(K.changes(m.val, m.orig), { title: "내 제목" });
  eq(K.changes({ title: "가 ", note: "나\r\n" }, { title: "가", note: "나\n" }), {});
  eq(K.changes({ title: "x\n\u0007y", note: "a\u0000\tb", tags: ["#새 ", "새", ""] }, { title: "", note: "", tags: [] }), { title: "x y", note: "a\tb", tags: ["새"] });
  assert.match(K.problem({ title: "" }), /제목/); assert.equal(K.problem({ title: "🙂".repeat(100) }), ""); assert.match(K.problem({ title: "🙂".repeat(100) + "x" }), /200/);
  assert.match(K.problem({ tags: Array.from("abcdefghijk") }), /10개/); assert.match(K.problem({ tags: ["x".repeat(31)] }), /30/);
});

test("글자와 막대의 대비 (라이트, 다크)", () => {
  const read = (s) => Object.fromEntries([...s.matchAll(/--([\w-]+):\s*(#[0-9a-f]+)/g)].map((m) => [m[1], m[2]]));
  const light = read(css.slice(0, css.indexOf("@media"))), dark = { ...light, ...read(css.slice(css.indexOf("@media"), css.indexOf("*, *::before"))) };
  const rgba = (x) => { const v = x.length === 4 ? [...x.slice(1)].map((c) => c + c) : x.slice(1).match(/../g); const n = v.map((c) => parseInt(c, 16)); return [n[0], n[1], n[2], (n[3] ?? 255) / 255]; };
  const over = (a, b) => { const p = rgba(a); return [0, 1, 2].map((i) => p[i] * p[3] + b[i] * (1 - p[3])); };
  const lum = (c) => c.map((v) => ((v /= 255) <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4)).reduce((a, v, i) => a + v * [0.2126, 0.7152, 0.0722][i], 0);
  const ratio = (a, b) => { const [x, y] = [lum(a), lum(b)].sort((p, q) => q - p); return (x + 0.05) / (y + 0.05); };
  for (const [mode, t] of [["light", light], ["dark", dark]]) {
    const need = (fg, bg, min) => { const b = bg.reduce((a, n) => over(t[n], a), [0, 0, 0]), r = ratio(over(t[fg], b), b); assert.ok(r >= min, `${mode} ${fg} on ${bg}: ${r.toFixed(2)} < ${min}`); };
    for (const bg of [["card"], ["body"], ["popover"], ["card", "muted"], ["body", "muted"], ["card", "accent-muted"], ["card", "accent-muted", "muted"]]) { need("text", bg, 4.5); need("text2", bg, 4.5); }
    for (const bg of [["card"], ["body"]]) { need("text-accent", bg, 4.5); need("err", bg, 4.5); need("control", bg, 3); }
    need("text-accent", ["card", "muted"], 4.5); need("text-accent", ["card", "accent-muted"], 3);
    need("on-accent", ["accent"], 4.5); need("on-error", ["error"], 4.5); need("star", ["card"], 3);
    for (const [fg, bg] of [["info", "info-bg"], ["warn", "warn-bg"], ["ok", "ok-bg"]]) { need(fg, ["card", bg], 4.5); need(fg, ["body", bg], 4.5); need(fg, ["card", "accent-muted", bg], 4.5); }
    need("accent", ["card"], 3); for (let i = 0; i < 8; i++) need("c" + i, ["card"], 3);
  }
});
