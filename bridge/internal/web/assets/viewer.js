// 키록 뷰어: 웹 보관함, 녹음 하나, 목록을 같은 파일로 그린다. 계약은 WEB_LIBRARY_PLAN.md 5, 6절.
// 읽기용 HTML에 인라인으로도 들어간다. 데이터는 텍스트 노드로만 그린다.
(function () {
  "use strict";

  // ---------------------------------------------------------------- 순수한 부분 (node 시험이 부른다)

  const DAY = 864e5;
  const WEEK = "일월화수목금토";
  const BIDI = /[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]/g;
  const CTRL_LINE = /[\u0000-\u001f\u007f-\u009f\u2028\u2029]+/g;
  const CTRL_TEXT = /[\u0000-\u0008\u000b-\u001f\u007f-\u009f]+/g;
  const LIMIT = { title: 200, note: 20000, summary: 20000, tags: 10, tag: 30 };
  const FIELDS = ["title", "tags", "summary", "note"];
  const FIELD_NAME = { title: "제목", tags: "태그", note: "메모", summary: "요약" };
  const TODO_ID = /^[0-9a-f]{64}$/; // 폰이 할 일 글에서 만든 이름

  const str = (v) => (typeof v === "string" ? v : typeof v === "number" && isFinite(v) ? String(v) : "");
  const arr = (v) => (Array.isArray(v) ? v : []);
  const obj = (v) => (v && typeof v === "object" && !Array.isArray(v) ? v : {});
  const num = (v) => (typeof v === "number" && isFinite(v) && v > 0 ? v : 0);
  /** 화면에 낼 글: 줄의 방향을 뒤집는 문자를 뺀다. */
  const show = (v) => str(v).replace(BIDI, "");
  const len = (s) => s.length; // 브리지와 같이 UTF-16으로 센다
  const two = (n) => String(n).padStart(2, "0");
  const comma = (n) => Math.round(n).toLocaleString("ko-KR");
  const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);

  /** 날짜 수(1970-01-01부터). 없는 날짜는 null. */
  function dayNum(y, m, d) {
    const t = Date.UTC(y, m - 1, d), c = new Date(t);
    return c.getUTCMonth() === m - 1 && c.getUTCDate() === d ? t / DAY : null;
  }
  function parts(n) {
    const c = new Date(n * DAY);
    return { y: c.getUTCFullYear(), m: c.getUTCMonth() + 1, d: c.getUTCDate(), w: c.getUTCDay() };
  }
  const today = (now) => { const n = now || new Date(); return dayNum(n.getFullYear(), n.getMonth() + 1, n.getDate()); };

  /** 녹음 시각은 녹음한 곳의 벽시계 그대로, Z로 끝나면 이 PC의 시각으로. */
  function stamp(s) {
    s = str(s);
    if (/Z$/i.test(s)) {
      const t = new Date(s);
      return isNaN(t) ? null : { day: today(t), time: two(t.getHours()) + ":" + two(t.getMinutes()) };
    }
    const m = /^(\d{4})-(\d\d)-(\d\d)(?:T([01]\d|2[0-3]):([0-5]\d))?/.exec(s);
    const day = m && dayNum(+m[1], +m[2], +m[3]);
    return day == null ? null : { day, time: m[4] ? m[4] + ":" + m[5] : "" };
  }
  function dayText(n, now) {
    const p = parts(n), y = parts(now).y;
    return (p.y === y ? "" : p.y + "년 ") + p.m + "월 " + p.d + "일";
  }
  function relative(st, now) {
    if (!st) return "";
    const ago = now - st.day;
    return ((ago === 0 ? "오늘" : ago === 1 ? "어제" : dayText(st.day, now)) + " " + st.time).trim();
  }
  function group(st, now) {
    if (!st) return "날짜 없음";
    const ago = now - st.day, p = parts(st.day), t = parts(now);
    if (ago <= 0) return "오늘";
    if (ago === 1) return "어제";
    if (st.day >= monday(now)) return "이번 주";
    return p.y === t.y && p.m === t.m ? "이번 달" : p.y + "년 " + p.m + "월";
  }
  const monday = (n) => n - ((parts(n).w + 6) % 7);

  function clock(ms) {
    const s = Math.floor(num(ms) / 1000), h = Math.floor(s / 3600);
    return (h ? h + ":" + two(Math.floor((s % 3600) / 60)) : Math.floor(s / 60)) + ":" + two(s % 60);
  }
  function span(ms) {
    const s = Math.round(num(ms) / 1000), m = Math.round(s / 60);
    if (s < 60) return s + "초";
    return m < 60 ? m + "분" : comma(Math.floor(m / 60)) + "시간" + (m % 60 ? " " + (m % 60) + "분" : "");
  }

  function eventWhen(e, now) {
    const st = stamp(str(e.date)), last = stamp(str(e.end_date));
    const hm = (v) => (/^([01]\d|2[0-3]):[0-5]\d$/.test(v) ? v : ""), time = hm(e.time), end = hm(e.end_time), said = show(e.said);
    if (!st) return { st: null, when: said || time || "날짜 미정", said: "", far: "", past: false };
    const p = parts(st.day), many = last && last.day > st.day;
    let when = dayText(st.day, now) + " (" + WEEK[p.w] + ")" + (time ? " " + time : "");
    if (many) {
      const q = parts(last.day);
      when += " ~ " + dayText(last.day, now) + " (" + WEEK[q.w] + ")" + (end ? " " + end : "");
    } else if (time && end && end > time) when += "~" + end;
    const until = st.day - now, past = (many ? last.day : st.day) < now;
    const far = past ? "지남" : until <= 0 ? (many && until < 0 ? "진행 중" : "오늘") : until === 1 ? "내일" : until + "일 뒤";
    return { st, p, when, time, said, far, past };
  }

  /** 요약과 메모의 간단한 마크다운: 소제목, 목록, 굵게. */
  function blocks(text) {
    const out = [];
    let cur = null;
    const put = (k, v) => { if (!cur || cur.k !== k) out.push((cur = { k, v: [] })); cur.v.push(v); };
    for (const line of show(text).replace(/\r\n?/g, "\n").split("\n")) {
      let m;
      if (!line.trim()) cur = null;
      else if ((m = /^\s{0,3}#{1,6}\s+(\S.*)$/.exec(line))) { out.push({ k: "h", v: [m[1]] }); cur = null; }
      else if ((m = /^\s*[-*•]\s+(\S.*)$/.exec(line))) put("ul", m[1]);
      else if ((m = /^\s*(\d{1,3})[.)]\s+(\S.*)$/.exec(line))) put("ol", [m[1], m[2]]);
      else put("p", line);
    }
    return out;
  }
  /** "가 **나** 다" → [[false,"가 "],[true,"나"],[false," 다"]] */
  function inline(text) {
    return text.split(/\*\*([^*]+)\*\*/).map((s, i) => [i % 2 === 1, s]).filter((p) => p[1]);
  }

  /** 목록에 한 줄로 낼 때는 마크다운 표시를 뺀다. */
  const plain = (text) => blocks(text).map((b) => b.v.map((v) => (b.k === "ol" ? v[1] : v)).join(" ")).join(" ").replace(/\*\*([^*]+)\*\*/g, "$1").replace(/\*\*/g, "").replace(/(^|\s)#{1,6}\s+/g, "$1");

  /** 같은 폴더의 .html, .md만. 나머지는 링크로 만들지 않는다. */
  function fileHref(name, ext) {
    if (typeof name !== "string" || name.length > 255 || name.startsWith(".")) return null;
    // eslint-disable-next-line no-control-regex
    if (/[\\/:\u0000-\u001f\u007f-\u009f\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]/.test(name) || !name.endsWith(ext) || name === ext) return null;
    try { return "./" + encodeURIComponent(name); } catch (e) { return null; }
  }

  function normItem(raw) {
    const o = obj(raw);
    return {
      uid: str(o.uid), title: show(o.title).trim() || "제목 없음", st: stamp(o.recorded_at), ms: num(o.duration_ms),
      type: str(o.type), label: show(o.type_label), folder: show(o.folder), who: show(o.counterpart), starred: o.starred === true,
      tags: arr(o.tags).map(show).filter(Boolean), snippet: plain(o.snippet), trashed: o.trashed === true,
      todos: num(o.todo_count), done: Math.min(num(o.todo_done), num(o.todo_count)), events: num(o.event_count),
      pending: arr(o.pending).map(str), conflict: o.conflict === true, match: matchOf(o.match), file: o.file, md: o.md,
    };
  }
  /** `match`는 글 하나 또는 {field, text}. */
  const matchOf = (m) => show(typeof m === "string" ? m : obj(m).text || obj(m).snippet);

  function normDoc(raw) {
    const o = obj(raw), d = normItem(raw);
    d.note = str(o.note);
    d.raw = { title: str(o.title), tags: arr(o.tags).map(str), note: d.note, summary: "" };
    d.base = obj(o.base);
    d.summaries = arr(o.summaries).map(obj).map((s) => ({
      key: str(s.key), name: show(s.name) || "요약", primary: s.primary === true, summary: str(s.summary), one: show(s.one_liner).trim(),
      sections: arr(s.sections).map(obj).map((x) => ({ heading: show(x.heading), items: arr(x.items).map(show).filter((t) => t.trim()) })).filter((x) => x.items.length),
      todos: arr(s.todos).map(obj).filter((t) => show(t.text).trim()), events: arr(s.events).map(obj).filter((e) => show(e.title).trim()),
      map: obj(s.mindmap),
    }));
    const primary = d.summaries.find((s) => s.primary);
    d.can = FIELDS.filter((f) => str(d.base[f]) !== "" && (f !== "summary" || primary)); // base가 없는 칸은 고칠 수 없다
    d.raw.summary = primary ? primary.summary : "";
    d.lines = arr(o.transcript).map(obj).map((l) => ({ t: num(l.t), who: show(l.speaker).trim(), text: show(l.text) }));
    d.speakers = arr(o.speakers).map(obj).map((s) => ({ name: show(s.name).trim() || "이름 없음", ms: num(s.ms), chars: num(s.chars) }));
    return d;
  }

  /** 보내는 중인 체크를 먼저 보여 준다. want: 할 일 이름 → 끝냄. */
  const withTicks = (doc, want) => Object.assign({}, doc, { summaries: doc.summaries.map((s) => Object.assign({}, s, { todos: s.todos.map((t) => (want.has(t.id) ? Object.assign({}, t, { done: want.get(t.id) }) : t)) })) });
  const hasTodo = (doc, id) => doc.summaries.some((s) => s.todos.some((t) => t.id === id));

  /** 말한 시간(없으면 글자 수)의 비중. 합이 0이거나 혼자면 비운다. */
  function shares(speakers) {
    const by = speakers.some((s) => s.ms) ? "ms" : "chars", sum = speakers.reduce((a, s) => a + s[by], 0);
    if (speakers.length < 2 || !sum) return [];
    const all = speakers.map((s, i) => ({ name: s.name, color: i, v: s[by], by })).sort((a, b) => b.v - a.v);
    const top = all.length > 8 ? all.slice(0, 7) : all, rest = all.slice(top.length);
    if (rest.length) top.push({ name: "그 밖 " + rest.length + "명", color: -1, v: rest.reduce((a, s) => a + s.v, 0), by });
    return top.map((s) => Object.assign(s, { part: s.v / sum, pct: s.v && s.v / sum < 0.01 ? "1% 미만" : Math.round((s.v / sum) * 100) + "%" }));
  }

  function stats(items, now) {
    const start = monday(now) - 77, n = parts(now), nowMonth = n.y * 12 + n.m - 1;
    const weeks = Array.from({ length: 12 }, (_, i) => ({ v: 0, day: start + i * 7 }));
    const months = Array.from({ length: 12 }, (_, i) => ({ v: 0, m: nowMonth - 11 + i }));
    const tags = new Map(), types = new Map(), s = { n: items.length, ms: 0, todos: 0, done: 0, weeks, months, open: [] };
    for (const it of items) {
      s.ms += it.ms; s.todos += it.todos; s.done += it.done;
      if (it.todos > it.done) s.open.push(it);
      new Set(it.tags).forEach((t) => tags.set(t, (tags.get(t) || 0) + 1));
      const k = it.label || "기타", ty = types.get(k) || { v: 0, type: it.type };
      ty.v++; types.set(k, ty);
      if (!it.st) continue;
      const w = Math.floor((it.st.day - start) / 7), p = parts(it.st.day), m = p.y * 12 + p.m - 1 - (nowMonth - 11);
      if (weeks[w]) weeks[w].v++;
      if (months[m]) months[m].v++;
    }
    const rank = (a, b) => b.v - a.v || (a.name < b.name ? -1 : 1);
    s.tags = Array.from(tags, ([name, v]) => ({ name, v })).sort(rank);
    s.types = Array.from(types, ([name, t]) => ({ name, v: t.v, type: t.type })).sort(rank);
    return s;
  }
  const short = (n) => (n >= 1000 ? (Math.round(n / 100) / 10).toFixed(1).replace(/\.0$/, "") + "천" : String(n));

  function parseRoute(hash) {
    const r = { dev: "", uid: "", trash: false, edit: false, stats: false }, p = str(hash).replace(/^#\/?/, "").split("/");
    if (p[0] !== "d" || !p[1]) return r;
    try { r.dev = decodeURIComponent(p[1]); } catch (e) { return r; }
    let i = 2;
    if (p[i] === "stats") { r.stats = true; return r; }
    if (p[i] === "trash") { r.trash = true; i++; }
    if (/^[0-9a-f]{32}$/.test(p[i] || "")) { r.uid = p[i]; r.edit = p[i + 1] === "edit" && !r.trash; }
    return r;
  }
  const routeHash = (r) => (!r.dev ? "#/" : "#/d/" + encodeURIComponent(r.dev) + (r.stats ? "/stats" : (r.trash ? "/trash" : "") + (r.uid ? "/" + r.uid + (r.edit ? "/edit" : "") : "")));

  function tidy(field, v) {
    if (field === "tags") {
      const out = [];
      for (const t of v) { const c = t.replace(BIDI, "").replace(CTRL_LINE, " ").replace(/^[\s#]+/, "").trim(); if (c && !out.includes(c)) out.push(c); }
      return out;
    }
    return field === "title" ? v.replace(CTRL_LINE, " ").trim() : v.replace(/\r\n?/g, "\n").replace(CTRL_TEXT, "");
  }
  function changes(val, orig) {
    const set = {};
    for (const f of FIELDS) if (f in val && !same(tidy(f, val[f]), tidy(f, orig[f]))) set[f] = tidy(f, val[f]);
    return set;
  }
  function problem(set) {
    if ("title" in set && !set.title) return "제목을 써 주세요";
    for (const f of ["title", "note", "summary"]) if (f in set && len(set[f]) > LIMIT[f]) return FIELD_NAME[f] + "은 " + comma(LIMIT[f]) + "자까지예요";
    if (set.tags && set.tags.length > LIMIT.tags) return "태그는 " + LIMIT.tags + "개까지예요";
    if (set.tags && set.tags.some((t) => len(t) > LIMIT.tag)) return "태그 하나는 " + LIMIT.tag + "자까지예요";
    return "";
  }
  /** 쓰는 동안 바뀐 값을 합친다. 손대지 않은 칸은 새 값으로, 손댄 칸은 쓰던 글을 두고 새 값을 알린다. */
  function merge(val, orig, cur) {
    const next = { val: {}, orig: {}, theirs: {}, fill: {} };
    for (const f of Object.keys(val)) {
      const mine = tidy(f, val[f]), was = tidy(f, orig[f]), now = tidy(f, cur[f]);
      next.orig[f] = cur[f]; next.val[f] = val[f];
      if (same(was, now) || same(mine, now)) continue;
      if (same(mine, was)) next.val[f] = next.fill[f] = cur[f];
      else next.theirs[f] = cur[f];
    }
    return next;
  }

  const pure = { stamp, relative, group, clock, span, eventWhen, blocks, inline, fileHref, normItem, normDoc, shares, plain, stats, short, parseRoute, routeHash, tidy, changes, problem, merge, withTicks, hasTodo, today, dayNum, show };
  if (typeof document === "undefined") { globalThis.KirokViewer = pure; return; }

  // ---------------------------------------------------------------- DOM

  const ICONS = {
    event: "M160,240L280,240L280,120L360,120L360,240L600,240L600,120L680,120L680,240L800,240L800,840L160,840ZM240,460L240,760L720,760L720,460ZM240,320L240,390L720,390L720,320Z",
    chart: "M160,800L160,460L300,460L300,800ZM410,800L410,160L550,160L550,800ZM660,800L660,340L800,340L800,800Z",
    search: "M380,640Q271,640 195.5,564.5Q120,489 120,380Q120,271 195.5,195.5Q271,120 380,120Q489,120 564.5,195.5Q640,271 640,380Q640,424 626,463Q612,502 588,532L812,756Q823,767 823,784Q823,801 812,812Q801,823 784,823Q767,823 756,812L532,588Q502,612 463,626Q424,640 380,640ZM380,560Q455,560 507.5,507.5Q560,455 560,380Q560,305 507.5,252.5Q455,200 380,200Q305,200 252.5,252.5Q200,305 200,380Q200,455 252.5,507.5Q305,560 380,560Z",
    star_filled: "M480,691L314,791Q303,798 291,797Q279,796 270,789Q261,782 256,771.5Q251,761 254,748L298,559L151,432Q141,423 138.5,411.5Q136,400 140,389Q144,378 152,371Q160,364 174,362L368,345L443,167Q448,155 458.5,149Q469,143 480,143Q491,143 501.5,149Q512,155 517,167L592,345L786,362Q800,364 808,371Q816,378 820,389Q824,400 821.5,411.5Q819,423 809,432L662,559L706,748Q709,761 704,771.5Q699,782 690,789Q681,796 669,797Q657,798 646,791L480,691Z",
    delete: "M280,840Q247,840 223.5,816.5Q200,793 200,760L200,240L200,240Q183,240 171.5,228.5Q160,217 160,200Q160,183 171.5,171.5Q183,160 200,160L360,160L360,160Q360,143 371.5,131.5Q383,120 400,120L560,120Q577,120 588.5,131.5Q600,143 600,160L600,160L760,160Q777,160 788.5,171.5Q800,183 800,200Q800,217 788.5,228.5Q777,240 760,240L760,240L760,760Q760,793 736.5,816.5Q713,840 680,840L280,840ZM680,240L280,240L280,760Q280,760 280,760Q280,760 280,760L680,760Q680,760 680,760Q680,760 680,760L680,240ZM400,680Q417,680 428.5,668.5Q440,657 440,640L440,360Q440,343 428.5,331.5Q417,320 400,320Q383,320 371.5,331.5Q360,343 360,360L360,640Q360,657 371.5,668.5Q383,680 400,680ZM560,680Q577,680 588.5,668.5Q600,657 600,640L600,360Q600,343 588.5,331.5Q577,320 560,320Q543,320 531.5,331.5Q520,343 520,360L520,640Q520,657 531.5,668.5Q543,680 560,680Z",
    close: "M480,536L284,732Q273,743 256,743Q239,743 228,732Q217,721 217,704Q217,687 228,676L424,480L228,284Q217,273 217,256Q217,239 228,228Q239,217 256,217Q273,217 284,228L480,424L676,228Q687,217 704,217Q721,217 732,228Q743,239 743,256Q743,273 732,284L536,480L732,676Q743,687 743,704Q743,721 732,732Q721,743 704,743Q687,743 676,732L480,536Z",
    check: "M382,606L721,267Q733,255 749,255Q765,255 777,267Q789,279 789,295.5Q789,312 777,324L410,692Q398,704 382,704Q366,704 354,692L182,520Q170,508 170.5,491.5Q171,475 183,463Q195,451 211.5,451Q228,451 240,463L382,606Z",
    checkbox_on: "M424,536L338,450Q327,439 310,439Q293,439 282,450Q271,461 271,478Q271,495 282,506L396,620Q408,632 424,632Q440,632 452,620L678,394Q689,383 689,366Q689,349 678,338Q667,327 650,327Q633,327 622,338L424,536ZM200,840Q167,840 143.5,816.5Q120,793 120,760L120,200Q120,167 143.5,143.5Q167,120 200,120L760,120Q793,120 816.5,143.5Q840,167 840,200L840,760Q840,793 816.5,816.5Q793,840 760,840L200,840Z",
    checkbox_off: "M200,840Q167,840 143.5,816.5Q120,793 120,760L120,200Q120,167 143.5,143.5Q167,120 200,120L760,120Q793,120 816.5,143.5Q840,167 840,200L840,760Q840,793 816.5,816.5Q793,840 760,840L200,840ZM200,760L760,760Q760,760 760,760Q760,760 760,760L760,200Q760,200 760,200Q760,200 760,200L200,200Q200,200 200,200Q200,200 200,200L200,760Q200,760 200,760Q200,760 200,760Z",
    arrow_back: "M313,520L509,716Q521,728 520.5,744Q520,760 508,772Q496,783 480,783.5Q464,784 452,772L188,508Q182,502 179.5,495Q177,488 177,480Q177,472 179.5,465Q182,458 188,452L452,188Q463,177 479.5,177Q496,177 508,188Q520,200 520,216.5Q520,233 508,245L313,440L760,440Q777,440 788.5,451.5Q800,463 800,480Q800,497 788.5,508.5Q777,520 760,520L313,520Z",
    expand_more: "M480,598Q472,598 465,595.5Q458,593 452,587L268,403Q257,392 257,375Q257,358 268,347Q279,336 296,336Q313,336 324,347L480,503L636,347Q647,336 664,336Q681,336 692,347Q703,358 703,375Q703,392 692,403L508,587Q502,593 495,595.5Q488,598 480,598Z",
    edit: "M200,760L257,760L648,369L591,312L200,703L200,760ZM160,840Q143,840 131.5,828.5Q120,817 120,800L120,703Q120,687 126,672.5Q132,658 143,647L648,143Q660,132 674.5,126Q689,120 705,120Q721,120 736,126Q751,132 762,144L817,200Q829,211 834.5,226Q840,241 840,256Q840,272 834.5,286.5Q829,301 817,313L313,817Q302,828 287.5,834Q273,840 257,840L160,840ZM760,256L760,256L704,200L704,200L760,256ZM619,341L591,312L591,312L648,369L648,369L619,341Z",
    sync: "M240,482Q240,527 257,569.5Q274,612 310,648L320,658L320,600Q320,583 331.5,571.5Q343,560 360,560Q377,560 388.5,571.5Q400,583 400,600L400,760Q400,777 388.5,788.5Q377,800 360,800L200,800Q183,800 171.5,788.5Q160,777 160,760Q160,743 171.5,731.5Q183,720 200,720L270,720L254,706Q202,660 181,601Q160,542 160,482Q160,388 208,311.5Q256,235 337,194Q351,186 366.5,193Q382,200 387,216Q392,231 386.5,246Q381,261 367,269Q309,301 274.5,357.5Q240,414 240,482ZM720,478Q720,433 703,390.5Q686,348 650,312L640,302L640,360Q640,377 628.5,388.5Q617,400 600,400Q583,400 571.5,388.5Q560,377 560,360L560,200Q560,183 571.5,171.5Q583,160 600,160L760,160Q777,160 788.5,171.5Q800,183 800,200Q800,217 788.5,228.5Q777,240 760,240L690,240L706,254Q755,303 777.5,360.5Q800,418 800,478Q800,572 752,648.5Q704,725 623,766Q609,774 593.5,767Q578,760 573,744Q568,729 573.5,714Q579,699 593,691Q651,659 685.5,602.5Q720,546 720,478Z",
    warning: "M109,840Q98,840 89,834.5Q80,829 75,820Q70,811 69.5,800.5Q69,790 75,780L445,140Q451,130 460.5,125Q470,120 480,120Q490,120 499.5,125Q509,130 515,140L885,780Q891,790 890.5,800.5Q890,811 885,820Q880,829 871,834.5Q862,840 851,840L109,840ZM178,760L782,760L480,240L178,760ZM480,720Q497,720 508.5,708.5Q520,697 520,680Q520,663 508.5,651.5Q497,640 480,640Q463,640 451.5,651.5Q440,663 440,680Q440,697 451.5,708.5Q463,720 480,720ZM480,600Q497,600 508.5,588.5Q520,577 520,560L520,440Q520,423 508.5,411.5Q497,400 480,400Q463,400 451.5,411.5Q440,423 440,440L440,560Q440,577 451.5,588.5Q463,600 480,600Z",
    tag: "M856,570L570,856Q558,868 543,874Q528,880 513,880Q498,880 483,874Q468,868 456,856L103,503Q92,492 86,477.5Q80,463 80,447L80,160Q80,127 103.5,103.5Q127,80 160,80L447,80Q463,80 478,86.5Q493,93 504,104L856,457Q868,469 873.5,484Q879,499 879,514Q879,529 873.5,543.5Q868,558 856,570ZM513,800L799,514Q799,514 799,514Q799,514 799,514L446,160L160,160Q160,160 160,160Q160,160 160,160L160,446Q160,446 160,446Q160,446 160,446L513,800Q513,800 513,800Q513,800 513,800ZM260,320Q285,320 302.5,302.5Q320,285 320,260Q320,235 302.5,217.5Q285,200 260,200Q235,200 217.5,217.5Q200,235 200,260Q200,285 217.5,302.5Q235,320 260,320Z",
    mic: "M480,560Q430,560 395,525Q360,490 360,440L360,200Q360,150 395,115Q430,80 480,80Q530,80 565,115Q600,150 600,200L600,440Q600,490 565,525Q530,560 480,560ZM440,800L440,717Q348,704 282.5,639Q217,574 203,481Q201,464 212,452Q223,440 240,440Q257,440 268.5,451.5Q280,463 284,480Q298,550 353.5,595Q409,640 480,640Q552,640 607,594.5Q662,549 676,480Q680,463 691.5,451.5Q703,440 720,440Q737,440 748,452Q759,464 757,481Q743,572 678,638Q613,704 520,717L520,800Q520,817 508.5,828.5Q497,840 480,840Q463,840 451.5,828.5Q440,817 440,800ZM480,480Q497,480 508.5,468.5Q520,457 520,440L520,200Q520,183 508.5,171.5Q497,160 480,160Q463,160 451.5,171.5Q440,183 440,200L440,440Q440,457 451.5,468.5Q463,480 480,480Z",
    call: "M798,840Q673,840 551,785.5Q429,731 329,631Q229,531 174.5,409Q120,287 120,162Q120,144 132,132Q144,120 162,120L324,120Q338,120 349,129.5Q360,139 362,152L388,292Q390,308 387,319Q384,330 376,338L279,436Q299,473 326.5,507.5Q354,542 387,574Q418,605 452,631.5Q486,658 524,680L618,586Q627,577 641.5,572.5Q656,568 670,570L808,598Q822,602 831,612.5Q840,623 840,636L840,798Q840,816 828,828Q816,840 798,840ZM241,360L307,294Q307,294 307,294Q307,294 307,294L290,200Q290,200 290,200Q290,200 290,200L201,200Q201,200 201,200Q201,200 201,200Q206,241 215,281Q224,321 241,360ZM599,718Q638,735 678.5,745Q719,755 760,758Q760,758 760,758Q760,758 760,758L760,670Q760,670 760,670Q760,670 760,670L666,651Q666,651 666,651Q666,651 666,651L599,718Z",
    groups: "M40,720Q23,720 11.5,708.5Q0,697 0,680L0,657Q0,614 44,587Q88,560 160,560Q173,560 185,560.5Q197,561 208,563Q194,584 187,607Q180,630 180,655L180,720L40,720ZM280,720Q263,720 251.5,708.5Q240,697 240,680L240,655Q240,623 257.5,596.5Q275,570 307,550Q339,530 383.5,520Q428,510 480,510Q533,510 577.5,520Q622,530 654,550Q686,570 703,596.5Q720,623 720,655L720,680Q720,697 708.5,708.5Q697,720 680,720L280,720ZM780,720L780,655Q780,629 773.5,606Q767,583 754,563Q765,561 776.5,560.5Q788,560 800,560Q872,560 916,586.5Q960,613 960,657L960,680Q960,697 948.5,708.5Q937,720 920,720L780,720ZM325,640L636,640L636,640Q626,620 580.5,605Q535,590 480,590Q425,590 379.5,605Q334,620 325,640L325,640ZM160,520Q127,520 103.5,496.5Q80,473 80,440Q80,406 103.5,383Q127,360 160,360Q194,360 217,383Q240,406 240,440Q240,473 217,496.5Q194,520 160,520ZM800,520Q767,520 743.5,496.5Q720,473 720,440Q720,406 743.5,383Q767,360 800,360Q834,360 857,383Q880,406 880,440Q880,473 857,496.5Q834,520 800,520ZM480,480Q430,480 395,445Q360,410 360,360Q360,309 395,274.5Q430,240 480,240Q531,240 565.5,274.5Q600,309 600,360Q600,410 565.5,445Q531,480 480,480ZM480,400Q497,400 508.5,388.5Q520,377 520,360Q520,343 508.5,331.5Q497,320 480,320Q463,320 451.5,331.5Q440,343 440,360Q440,377 451.5,388.5Q463,400 480,400Z",
    school: "M242,711Q222,700 211,681.5Q200,663 200,640L200,448L104,395Q93,389 88,380Q83,371 83,360Q83,349 88,340Q93,331 104,325L442,141Q451,136 460.5,133.5Q470,131 480,131Q490,131 499.5,133.5Q509,136 518,141L899,349Q909,354 914.5,363.5Q920,373 920,384L920,640Q920,657 908.5,668.5Q897,680 880,680Q863,680 851.5,668.5Q840,657 840,640L840,404L760,448L760,640Q760,663 749,681.5Q738,700 718,711L518,819Q509,824 499.5,826.5Q490,829 480,829Q470,829 460.5,826.5Q451,824 442,819L242,711ZM480,508Q480,508 480,508Q480,508 480,508L754,360L480,212Q480,212 480,212Q480,212 480,212L206,360L480,508ZM480,749Q480,749 480,749Q480,749 480,749L680,641Q680,641 680,641Q680,641 680,641L680,490L519,579Q510,584 500,586.5Q490,589 480,589Q470,589 460,586.5Q450,584 441,579L280,490L280,641Q280,641 280,641Q280,641 280,641L480,749Z",
    sticky_note: "M200,760L560,760L560,600Q560,583 571.5,571.5Q583,560 600,560L760,560L760,200Q760,200 760,200Q760,200 760,200L200,200Q200,200 200,200Q200,200 200,200L200,760Q200,760 200,760Q200,760 200,760ZM200,840Q167,840 143.5,816.5Q120,793 120,760L120,200Q120,167 143.5,143.5Q167,120 200,120L760,120Q793,120 816.5,143.5Q840,167 840,200L840,567Q840,583 834,597.5Q828,612 817,623L623,817Q612,828 597.5,834Q583,840 567,840L200,840ZM440,560L320,560Q303,560 291.5,548.5Q280,537 280,520Q280,503 291.5,491.5Q303,480 320,480L440,480Q457,480 468.5,491.5Q480,503 480,520Q480,537 468.5,548.5Q457,560 440,560ZM640,400L320,400Q303,400 291.5,388.5Q280,377 280,360Q280,343 291.5,331.5Q303,320 320,320L640,320Q657,320 668.5,331.5Q680,343 680,360Q680,377 668.5,388.5Q657,400 640,400Z",
    record_voice_over: "M920,360Q920,429 895.5,491.5Q871,554 829,605Q817,619 799,620Q781,621 767,607Q754,594 755,576Q756,558 767,543Q797,505 813.5,458Q830,411 830,360Q830,309 813.5,263Q797,217 767,179Q755,164 754.5,146Q754,128 767,114Q780,100 798.5,100.5Q817,101 829,115Q871,166 895.5,228.5Q920,291 920,360ZM738,360Q738,392 728,421.5Q718,451 700,476Q689,491 670.5,491.5Q652,492 638,478Q625,465 624.5,446.5Q624,428 633,411Q639,400 642.5,387Q646,374 646,360Q646,346 642.5,333Q639,320 633,308Q624,291 624.5,273Q625,255 638,242Q652,228 670.5,228.5Q689,229 700,244Q718,269 728,298.5Q738,328 738,360ZM360,520Q294,520 247,473Q200,426 200,360Q200,294 247,247Q294,200 360,200Q426,200 473,247Q520,294 520,360Q520,426 473,473Q426,520 360,520ZM40,760L40,728Q40,695 57,666Q74,637 104,622Q155,596 219,578Q283,560 360,560Q437,560 501,578Q565,596 616,622Q646,637 663,666Q680,695 680,728L680,760Q680,793 656.5,816.5Q633,840 600,840L120,840Q87,840 63.5,816.5Q40,793 40,760ZM120,760L600,760L600,728Q600,717 594.5,708Q589,699 580,694Q544,676 487.5,658Q431,640 360,640Q289,640 232.5,658Q176,676 140,694Q131,699 125.5,708Q120,717 120,728L120,760ZM360,440Q393,440 416.5,416.5Q440,393 440,360Q440,327 416.5,303.5Q393,280 360,280Q327,280 303.5,303.5Q280,327 280,360Q280,393 303.5,416.5Q327,440 360,440Z",
    bolt: "M422,728L629,480L469,480L498,253L313,520L452,520L422,728ZM360,600L236,600Q212,600 200.5,578.5Q189,557 203,537L502,107Q512,93 528,87.5Q544,82 561,88Q578,94 586,109Q594,124 592,141L560,400L715,400Q741,400 751.5,423Q762,446 745,466L416,860Q405,873 389,877Q373,881 358,874Q343,867 334.5,852.5Q326,838 328,821L360,600Z",
    notes: "M160,720Q143,720 131.5,708.5Q120,697 120,680Q120,663 131.5,651.5Q143,640 160,640L560,640Q577,640 588.5,651.5Q600,663 600,680Q600,697 588.5,708.5Q577,720 560,720L160,720ZM160,520Q143,520 131.5,508.5Q120,497 120,480Q120,463 131.5,451.5Q143,440 160,440L800,440Q817,440 828.5,451.5Q840,463 840,480Q840,497 828.5,508.5Q817,520 800,520L160,520ZM160,320Q143,320 131.5,308.5Q120,297 120,280Q120,263 131.5,251.5Q143,240 160,240L800,240Q817,240 828.5,251.5Q840,263 840,280Q840,297 828.5,308.5Q817,320 800,320L160,320Z",
    auto_awesome: "M19,8.3Q18.875,8.3 18.738,8.225Q18.6,8.15 18.55,8L17.75,6.25L16,5.45Q15.85,5.4 15.775,5.262Q15.7,5.125 15.7,5Q15.7,4.875 15.775,4.737Q15.85,4.6 16,4.55L17.75,3.75L18.55,2Q18.6,1.85 18.738,1.775Q18.875,1.7 19,1.7Q19.125,1.7 19.263,1.775Q19.4,1.85 19.45,2L20.25,3.75L22,4.55Q22.15,4.6 22.225,4.737Q22.3,4.875 22.3,5Q22.3,5.125 22.225,5.262Q22.15,5.4 22,5.45L20.25,6.25L19.45,8Q19.4,8.15 19.263,8.225Q19.125,8.3 19,8.3ZM19,22.3Q18.875,22.3 18.738,22.225Q18.6,22.15 18.55,22L17.75,20.25L16,19.45Q15.85,19.4 15.775,19.262Q15.7,19.125 15.7,19Q15.7,18.875 15.775,18.738Q15.85,18.6 16,18.55L17.75,17.75L18.55,16Q18.6,15.85 18.738,15.775Q18.875,15.7 19,15.7Q19.125,15.7 19.263,15.775Q19.4,15.85 19.45,16L20.25,17.75L22,18.55Q22.15,18.6 22.225,18.738Q22.3,18.875 22.3,19Q22.3,19.125 22.225,19.262Q22.15,19.4 22,19.45L20.25,20.25L19.45,22Q19.4,22.15 19.263,22.225Q19.125,22.3 19,22.3ZM9,18.575Q8.725,18.575 8.475,18.425Q8.225,18.275 8.1,18L6.5,14.5L3,12.9Q2.725,12.775 2.575,12.525Q2.425,12.275 2.425,12Q2.425,11.725 2.575,11.475Q2.725,11.225 3,11.1L6.5,9.5L8.1,6Q8.225,5.725 8.475,5.575Q8.725,5.425 9,5.425Q9.275,5.425 9.525,5.575Q9.775,5.725 9.9,6L11.5,9.5L15,11.1Q15.275,11.225 15.425,11.475Q15.575,11.725 15.575,12Q15.575,12.275 15.425,12.525Q15.275,12.775 15,12.9L11.5,14.5L9.9,18Q9.775,18.275 9.525,18.425Q9.275,18.575 9,18.575ZM9,15.15 L10,13 12.15,12 10,11 9,8.85 8,11 5.85,12 8,13Z",
    account_tree: "M600,760L600,720L520,720Q487,720 463.5,696.5Q440,673 440,640L440,320L360,320L360,360Q360,393 336.5,416.5Q313,440 280,440L160,440Q127,440 103.5,416.5Q80,393 80,360L80,200Q80,167 103.5,143.5Q127,120 160,120L280,120Q313,120 336.5,143.5Q360,167 360,200L360,240L600,240L600,200Q600,167 623.5,143.5Q647,120 680,120L800,120Q833,120 856.5,143.5Q880,167 880,200L880,360Q880,393 856.5,416.5Q833,440 800,440L680,440Q647,440 623.5,416.5Q600,393 600,360L600,320L520,320L520,640Q520,640 520,640Q520,640 520,640L600,640L600,600Q600,567 623.5,543.5Q647,520 680,520L800,520Q833,520 856.5,543.5Q880,567 880,600L880,760Q880,793 856.5,816.5Q833,840 800,840L680,840Q647,840 623.5,816.5Q600,793 600,760ZM680,360L800,360L800,200L680,200L680,360ZM680,760L800,760L800,600L680,600L680,760ZM160,360L280,360L280,200L160,200L160,360Z",
    description: "M360,720L600,720Q617,720 628.5,708.5Q640,697 640,680Q640,663 628.5,651.5Q617,640 600,640L360,640Q343,640 331.5,651.5Q320,663 320,680Q320,697 331.5,708.5Q343,720 360,720ZM360,560L600,560Q617,560 628.5,548.5Q640,537 640,520Q640,503 628.5,491.5Q617,480 600,480L360,480Q343,480 331.5,491.5Q320,503 320,520Q320,537 331.5,548.5Q343,560 360,560ZM240,880Q207,880 183.5,856.5Q160,833 160,800L160,160Q160,127 183.5,103.5Q207,80 240,80L527,80Q543,80 557.5,86Q572,92 583,103L777,297Q788,308 794,322.5Q800,337 800,353L800,800Q800,833 776.5,856.5Q753,880 720,880L240,880ZM520,320L520,160L240,160Q240,160 240,160Q240,160 240,160L240,800Q240,800 240,800Q240,800 240,800L720,800Q720,800 720,800Q720,800 720,800L720,360L560,360Q543,360 531.5,348.5Q520,337 520,320Z",
    more_vert: "M480,800Q447,800 423.5,776.5Q400,753 400,720Q400,687 423.5,663.5Q447,640 480,640Q513,640 536.5,663.5Q560,687 560,720Q560,753 536.5,776.5Q513,800 480,800ZM480,560Q447,560 423.5,536.5Q400,513 400,480Q400,447 423.5,423.5Q447,400 480,400Q513,400 536.5,423.5Q560,447 560,480Q560,513 536.5,536.5Q513,560 480,560ZM480,320Q447,320 423.5,296.5Q400,273 400,240Q400,207 423.5,183.5Q447,160 480,160Q513,160 536.5,183.5Q560,207 560,240Q560,273 536.5,296.5Q513,320 480,320Z",
  };
  const TYPE_ICON = { call: "call", meeting: "groups", lecture: "school", memo: "sticky_note", interview: "record_voice_over", brief: "bolt", custom: "notes" };
  const SVG = "http://www.w3.org/2000/svg";

  function fillNode(n, kids) {
    for (const k of kids) {
      if (k == null || k === false || k === "") continue;
      if (Array.isArray(k)) fillNode(n, k);
      else n.appendChild(k instanceof Node ? k : document.createTextNode(String(k)));
    }
    return n;
  }
  function attrs(n, p) {
    for (const k in p) {
      const v = p[k];
      if (v == null || v === false) continue;
      if (k === "on") for (const e in v) n.addEventListener(e, v[e]);
      else if (k === "value" || k === "disabled" || k === "hidden") n[k] = v;
      else if (/^(on|style|srcdoc)/i.test(k)) throw new Error("attribute");
      else n.setAttribute(k, v === true ? "" : v);
    }
    return n;
  }
  const h = (tag, p, ...kids) => fillNode(attrs(document.createElement(tag), p || {}), kids);
  const g = (tag, p, ...kids) => fillNode(attrs(document.createElementNS(SVG, tag), p || {}), kids);
  const icon = (name, cls) => g("svg", { class: "ic" + (cls ? " " + cls : ""), viewBox: name === "auto_awesome" ? "0 0 24 24" : "0 0 960 960", "aria-hidden": "true" }, g("path", { d: ICONS[name] }));
  const typeIcon = (t) => icon(Object.prototype.hasOwnProperty.call(TYPE_ICON, t) ? TYPE_ICON[t] : "mic");
  const iso = (text, cls) => h("span", { class: "iso" + (cls ? " " + cls : "") }, text);
  const btn = (text, cls, click, extra) => h("button", Object.assign({ type: "button", class: "btn " + (cls || ""), on: { click } }, extra), text);
  const icb = (name, label, click, extra) => h("button", Object.assign({ type: "button", class: "icb", "aria-label": label, title: label, on: { click } }, extra), icon(name));
  const head = (title, ic, ...rest) => h("div", { class: "cardhead" }, ic && icon(ic, "s"), h("h2", { class: "grow" }, title), rest);
  const swap = (n, ...kids) => { n.replaceChildren(); return fillNode(n, kids); };
  const empty = (ic, title, body, ...more) => h("div", { class: "empty" }, h("div", { class: "disc" }, icon(ic)), h("h2", {}, title), body && h("p", { class: "sub" }, body), more);

  const toastBox = h("div", { class: "toast", role: "status" });
  let toastTimer = 0;
  function toast(text) {
    clearTimeout(toastTimer);
    toastBox.textContent = text;
    toastTimer = setTimeout(() => { toastBox.textContent = ""; }, 4500);
  }

  let asking = null;
  /** 확인 창. 닫기와 Esc는 false. */
  function ask(title, body, yes, bad, no) {
    if (asking) return Promise.resolve(false);
    return (asking = new Promise((done) => {
      const back = document.activeElement;
      const d = h("dialog", { "aria-labelledby": "ask-t", "aria-describedby": "ask-b" },
        h("h2", { id: "ask-t" }, title), h("p", { id: "ask-b", class: "sub" }, body),
        h("div", { class: "stack" }, btn(yes, bad ? "bad" : "pri", () => d.close("yes")), btn(no || "취소", "", () => d.close(""), { autofocus: true })));
      d.addEventListener("close", () => { d.remove(); asking = null; if (back && back.isConnected) back.focus(); done(d.returnValue === "yes"); });
      document.body.appendChild(d);
      d.showModal();
    }));
  }

  function rich(text) {
    const line = (t) => inline(t).map(([b, s]) => (b ? h("strong", {}, s) : s));
    return h("div", { class: "md iso" }, blocks(text).map((b) =>
      b.k === "h" ? h("h3", {}, line(b.v[0]))
        : b.k === "ul" ? h("ul", {}, b.v.map((t) => h("li", {}, h("span", {}, line(t)))))
          : b.k === "ol" ? h("ol", {}, b.v.map((t) => h("li", {}, h("span", { class: "no" }, t[0] + "."), h("span", {}, line(t[1])))))
            : h("p", { class: "md-p" }, line(b.v.join("\n")))));
  }
  /** 찾은 낱말을 모두 칠한다. */
  function marked(text, q) {
    const words = q.trim().toLowerCase().split(/\s+/).filter(Boolean), low = text.toLowerCase(), out = [];
    if (!words.length || low.length !== text.length) return [text];
    const find = new RegExp(words.map((w) => w.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")).join("|"), "g");
    let at = 0;
    for (const m of low.matchAll(find)) { out.push(text.slice(at, m.index), h("mark", {}, text.slice(m.index, m.index + m[0].length))); at = m.index + m[0].length; }
    return out.concat(text.slice(at));
  }

  // ---------------------------------------------------------------- 목록

  const S = {
    mode: "web", now: today(), devices: [], dev: "", items: [], hits: null, q: "", filter: null, route: parseRoute(""),
    detail: null, draft: null, ui: {}, online: true, ready: false, ticks: new Map(),
  };

  function card(it, o) {
    const href = o.href(it), md = o.files && fileHref(it.md, ".md");
    const line = o.q && it.match ? it.match : it.snippet;
    const title = marked(it.title, o.q);
    return h("li", { class: "card item" + (o.sel === it.uid && it.uid ? " sel" : ""), "data-uid": it.uid },
      h("div", { class: "disc" }, typeIcon(it.type)),
      h("div", { class: "grow" },
        h("div", { class: "row" },
          href ? h("a", { class: "t grow iso", href, "aria-current": o.sel === it.uid && it.uid ? "true" : null }, title) : h("span", { class: "t grow iso" }, title),
          it.starred && h("span", { class: "star" }, icon("star_filled", "s"), h("span", { class: "sr" }, "고정됨"))),
        h("p", { class: "sub num iso" }, [it.label, relative(it.st, S.now), clock(it.ms)].filter(Boolean).join(" · ")),
        line && h("p", { class: "clamp iso" }, marked(line, o.q)),
        h("div", { class: "marks" },
          it.conflict && h("span", { class: "badge warn" }, icon("warning"), "충돌"),
          !it.conflict && it.pending.length > 0 && h("span", { class: "badge info" }, icon("sync"), it.pending.includes("purge") ? "완전히 삭제 대기" : "폰에 반영 대기"),
          it.todos > 0 && h("span", { class: "badge" }, icon("checkbox_on"), it.done ? "할 일 " + it.done + "/" + it.todos : "할 일 " + it.todos),
          it.events > 0 && h("span", { class: "badge" }, icon("event"), "일정 " + it.events),
          it.tags.slice(0, 4).map((t) => h("span", { class: "badge iso" }, "#" + t)), it.tags.length > 4 && h("span", { class: "badge" }, "+" + (it.tags.length - 4)),
          md && h("a", { class: "badge md", href: md, "aria-label": it.title + " 마크다운 파일" }, ".md"))));
  }

  /** 60개씩 그린다. 끝이 보이면 더 그린다. */
  function listing(box, rows, o) {
    if (box.stop) box.stop();
    const more = h("div", { class: "end", "aria-hidden": "true" });
    let at = 0, ul = null, last = null;
    const step = () => {
      for (const end = Math.min(rows.length, at + 60); at < end; at++) {
        const it = rows[at], key = o.groups ? (it.starred && !o.q ? "고정됨" : group(it.st, S.now)) : "";
        if (!ul || key !== last) {
          if (key) box.insertBefore(h("h2", { class: "group" }, key), more);
          box.insertBefore((ul = h("ul", { class: "items" })), more);
          last = key;
        }
        ul.appendChild(card(it, o));
      }
      box.count = at;
      if (at >= rows.length) eye.disconnect();
    };
    const eye = new IntersectionObserver((e) => {
      if (!e.some((x) => x.isIntersecting)) return;
      step();
      eye.unobserve(more); if (at < rows.length) eye.observe(more);
    }, { root: o.root || null, rootMargin: "1200px" });
    box.stop = () => eye.disconnect();
    box.more = () => { if (at < rows.length) { step(); return true; } return false; };
    swap(box, more);
    do step(); while (at < Math.min(rows.length, o.min || 0));
    if (at < rows.length) eye.observe(more);
  }
  const sorted = (rows) => rows.filter((r) => r.starred).concat(rows.filter((r) => !r.starred));

  const FILTERS = {
    star: (it) => it.starred, todo: (it) => it.todos > it.done, type: (it, v) => (it.label || "기타") === v, tag: (it, v) => it.tags.includes(v),
  };
  const passes = (it) => !S.filter || FILTERS[S.filter.k](it, S.filter.v);
  function chipBar(items, pick) {
    const st = stats(items, S.now), f = S.filter, on = (k, v) => !!f && f.k === k && f.v === v;
    const chip = (text, k, v, ic) => h("button", { type: "button", class: "chip", "aria-pressed": String(k ? on(k, v) : !f), on: { click: () => pick(k && !on(k, v) ? { k, v } : null) } }, ic && icon(ic, "s"), h("span", { class: "iso" }, text));
    const tags = st.tags.slice(0, 12);
    if (f && f.k === "tag" && !tags.some((t) => t.name === f.v)) tags.unshift({ name: f.v });
    return h("div", { class: "chips bar", role: "group", "aria-label": "거르기" }, chip("전체"),
      items.some((i) => i.starred) && chip("고정", "star", undefined, "star_filled"),
      (st.todos > st.done || on("todo")) && chip("할 일 남음", "todo", undefined, "checkbox_off"),
      st.types.length > 1 && st.types.map((t) => chip(t.name, "type", t.name)), tags.map((t) => chip("#" + t.name, "tag", t.name)));
  }
  function searchBox(change) {
    let timer = 0;
    const clear = icb("close", "검색어 지우기", () => { input.value = ""; fire(); input.focus(); }, { hidden: !S.q });
    const fire = () => { clearTimeout(timer); clear.hidden = !input.value; change(input.value); };
    const input = h("input", { type: "search", "aria-label": "녹음 검색", placeholder: "검색", autocomplete: "off", enterkeyhint: "search", maxlength: "200", value: S.q, on: {
      input: () => { clear.hidden = !input.value; clearTimeout(timer); timer = setTimeout(fire, 250); },
      keydown: (e) => { if (e.key === "Escape" && input.value) { e.stopPropagation(); e.preventDefault(); input.value = ""; fire(); } else if (e.key === "Enter" && !e.isComposing) fire(); },
    } });
    return h("div", { class: "search", role: "search" }, icon("search", "s"), input, clear);
  }

  // ---------------------------------------------------------------- 개요

  const hbar = (part, cls, color) => {
    const w = Math.max(0, Math.min(1, part)) * 100;
    const f = g("rect", { class: "fill", width: (w ? Math.max(w, 1.5) : 0) + "%", height: "100%", rx: "4" });
    if (color) f.style.fill = color;
    return g("svg", { class: "hbar" + (cls ? " " + cls : ""), "aria-hidden": "true" }, g("rect", { class: color ? "track gray" : "track", width: "100%", height: "100%", rx: "4" }), f);
  };

  function columns(rows, unit) {
    const max = Math.max(...rows.map((r) => r.v)), n = rows.length;
    const plot = 128, top = 20;
    const say = rows.filter((r) => r.v).map((r) => r.full + " " + comma(r.v) + "개").join(", ");
    return g("svg", { class: "cols", role: "img", "aria-label": unit + " 녹음 수. " + (say ? say + ". 나머지는 0개." : "모두 0개.") },
      rows.map((r, i) => {
        const x = (100 / n) * i, mid = x + 50 / n + "%", hgt = r.v ? Math.max(4, (r.v / max) * plot) : 0, y = top + plot - hgt;
        return g("g", {}, g("title", {}, r.full + " · " + comma(r.v) + "개"),
          g("rect", { x: x + "%", y: 0, width: 100 / n + "%", height: top + plot, fill: "transparent" }),
          hgt && g("svg", { x: x + "%", y, width: 100 / n + "%", height: hgt }, g("rect", { class: "fill", x: "32%", width: "36%", height: hgt + 6, rx: "4" })),
          r.v > 0 && g("text", { class: "val", x: mid, y: y - 5, "text-anchor": "middle" }, short(r.v)),
          (i % 2 === (n - 1) % 2) && g("text", { x: mid, y: top + plot + 17, "text-anchor": "middle" }, r.name));
      }),
      g("line", { class: "base", x1: 0, x2: "100%", y1: top + plot + 0.5, y2: top + plot + 0.5 }));
  }

  function trend(st) {
    const weeks = st.weeks.map((w) => { const a = parts(w.day), b = parts(w.day + 6); return { v: w.v, name: a.m + "/" + a.d, full: a.m + "월 " + a.d + "일~" + b.m + "월 " + b.d + "일" }; });
    const months = st.months.map((m) => ({ v: m.v, name: (m.m % 12) + 1 + "월", full: Math.floor(m.m / 12) + "년 " + ((m.m % 12) + 1) + "월" }));
    const any = (rows) => rows.some((r) => r.v);
    if (S.ui.months == null) S.ui.months = !any(weeks) && any(months);
    const box = h("div"), seg = h("div", { class: "seg", role: "group", "aria-label": "기간" });
    const draw = () => {
      const rows = S.ui.months ? months : weeks;
      swap(seg, [["12주", false], ["12개월", true]].map(([t, m]) => h("button", { type: "button", "aria-pressed": String(S.ui.months === m), on: { click: () => { S.ui.months = m; draw(); seg.children[m ? 1 : 0].focus(); } } }, t)));
      swap(box, any(rows) ? columns(rows, S.ui.months ? "최근 12개월" : "최근 12주") : h("p", { class: "sub" }, "이 기간에는 녹음이 없어요"));
    };
    draw();
    return h("section", { class: "card" }, head("녹음 추이", null, seg), box);
  }

  function ranking(title, rows, pick, withIcon) {
    const max = rows.length ? rows[0].v : 1, top = rows.slice(0, 8), rest = rows.length - top.length;
    return h("section", { class: "card" }, head(title), h("ul", { class: "bars" }, top.map((r) => h("li", {},
      h("button", { type: "button", class: "rowbtn", "aria-label": r.name + " " + comma(r.v) + "개, 이것만 보기", on: { click: () => pick(r) } },
        h("span", { class: "n" }, withIcon && icon(TYPE_ICON[r.type] || "mic", "s"), iso((withIcon ? "" : "#") + r.name)), hbar(r.v / max), h("span", { class: "num" }, comma(r.v)))))),
      rest > 0 && h("p", { class: "cap" }, "그 밖 " + comma(rest) + "개"));
  }

  /** 할 일 남은 녹음은 여기서도 열 수 있다. */
  function overview(items, o) {
    if (!items.length) return empty("mic", "아직 녹음이 없어요", o.web ? "폰이 동기화하면 여기에 나와요" : null);
    const st = stats(items, S.now), left = st.todos - st.done;
    const tile = (label, v, unit, ...more) => h("div", { class: "card tile" }, h("p", { class: "sub" }, label), h("p", { class: "v" }, v, unit && h("small", {}, unit)), more);
    const open = st.open.slice(0, 5);
    return h("div", { class: "stack" },
      h("div", { class: "tiles" }, tile("녹음", comma(st.n), "개"), tile("총 시간", span(st.ms)),
        tile("남은 할 일", comma(left), "개", st.todos > 0 && h("p", { class: "cap" }, comma(st.todos) + "개 중 " + comma(st.done) + "개 끝냄"))),
      trend(st),
      h("div", { class: "duo" },
        st.tags.length > 0 && ranking("주요 태그", st.tags, (r) => o.pick({ k: "tag", v: r.name })),
        ranking("유형", st.types, (r) => o.pick({ k: "type", v: r.name }), true)),
      open.length > 0 && h("section", { class: "card" }, head("할 일이 남은 녹음", null, st.open.length > 5 && btn("모두 보기", "ghost sm", () => o.pick({ k: "todo" }))),
        h("ul", { class: "links" }, open.map((it) => { const href = o.href(it); return h("li", {}, h("a", { href }, iso(it.title), h("span", { class: "cap num" }, relative(it.st, S.now)), h("span", { class: "badge info" }, comma(it.todos - it.done) + "개"))); }))));
  }

  // ---------------------------------------------------------------- 상세

  /** `file`: 같은 출처의 캘린더 파일 주소. PC 웹에만 있다(내보낸 HTML에는 없다). */
  function eventsCard(events, file) {
    const rows = events.map((e) => ({ e, w: eventWhen(e, S.now) }));
    rows.sort((a, b) => (a.w.past - b.w.past) || (a.w.st ? a.w.st.day : 1e9) - (b.w.st ? b.w.st.day : 1e9));
    return h("section", { class: "card events" }, head("일정", "event", h("span", { class: "sub num" }, rows.length + "개"),
      file && rows.some(({ w }) => w.st) && h("a", { class: "btn sm ghost", href: file, download: "" }, "캘린더 파일 받기")), h("ul", {}, rows.map(({ e, w }) =>
      h("li", { class: "ev" + (w.past ? " past" : "") },
        w.st ? h("div", { class: "day", "aria-hidden": "true" }, w.p.m + "월", h("b", {}, w.p.d), WEEK[w.p.w] + "요일") : h("div", { class: "day none", "aria-hidden": "true" }, h("b", {}, "?"), "미정"),
        h("div", { class: "grow" }, h("h3", { class: "iso" }, show(e.title)), h("p", { class: "when" }, iso(w.when, "num"), w.far && h("span", { class: "badge" + (w.past ? "" : " info") }, w.far)),
          show(e.place) && h("p", { class: "sub iso" }, show(e.place)), w.said && h("p", { class: "sub iso" }, "“" + w.said + "”"))))));
  }

  /** `tick(id, done)`: PC 웹에서만 누를 수 있다. 이름이 없는 할 일(예전 앱이 보낸 것)은 보기만 한다. */
  function todosCard(todos, tick) {
    const done = todos.filter((t) => t.done === true).length;
    const row = (t) => {
      const on = t.done === true, id = tick && TODO_ID.test(str(t.id)) ? t.id : "";
      const body = [icon(on ? "checkbox_on" : "checkbox_off"), h("span", { class: "grow" }, !id && h("span", { class: "sr" }, on ? "끝냄: " : "남음: "), iso(show(t.text), "tx"),
        (show(t.owner) || show(t.due)) && h("span", { class: "marks" }, show(t.owner) && h("span", { class: "badge iso" }, show(t.owner)), show(t.due) && h("span", { class: "badge info iso" }, show(t.due))))];
      return h("li", { class: "todo" + (on ? " done" : "") }, id ? h("button", { type: "button", class: "tick", role: "checkbox", "aria-checked": String(on), "data-todo": id, on: { click: () => tick(id, !on) } }, body) : body);
    };
    return h("section", { class: "card todos" }, head("할 일", "checkbox_on", h("span", { class: "sub num", "aria-label": todos.length + "개 중 " + done + "개 끝냄" }, done + " / " + todos.length)),
      hbar(done / todos.length, "thin"), h("ul", {}, todos.map(row)));
  }

  const color = (i) => (i < 0 ? "var(--faint)" : "var(--c" + (i % 8) + ")");
  const swatch = (i) => { const s = h("span", { class: "sw", "aria-hidden": "true" }); s.style.background = color(i); return s; };

  function speakersCard(rows) {
    const max = Math.max(...rows.map((r) => r.part));
    return h("section", { class: "card" }, head("화자별 발화", "record_voice_over"), h("ul", { class: "bars" }, rows.map((r) => h("li", { class: "r" },
      h("span", { class: "n" }, swatch(r.color), iso(r.name)), hbar(r.part / max, "", color(r.color)),
      h("span", { class: "num sub" }, r.pct + (r.by === "ms" ? " · " + span(r.v) : " · " + comma(r.v) + "자"))))));
  }

  function mapTree(root) {
    let left = 400;
    const node = (raw, depth, branch) => {
      const o = obj(raw), text = show(o.label).trim();
      if (!text || depth > 8 || left-- <= 0) return null;
      const kids = arr(o.children).map((c, i) => node(c, depth + 1, depth ? branch : i)).filter(Boolean);
      const ul = kids.length > 0 && h("ul", {}, kids), li = h("li", {}, h("span", { class: "iso" + (depth ? "" : " root") }, text), ul);
      if (depth) li.style.setProperty("--line", color(branch));
      return li;
    };
    return h("ul", { class: "tree" }, node(root, 0, 0));
  }

  function fold(title, ic, note, open, make, remember) {
    const body = h("div", { hidden: true }), b = h("button", { type: "button", class: "fold", "aria-expanded": "false" }, icon(ic, "s"), h("h2", { class: "grow" }, title), note && h("span", { class: "sub num" }, note), icon("expand_more"));
    const set = (v) => { b.setAttribute("aria-expanded", String(v)); body.hidden = !v; if (v && !body.firstChild) body.appendChild(make()); remember(v); };
    b.addEventListener("click", () => set(body.hidden));
    set(open);
    return h("section", { class: "card" }, b, body);
  }

  /** 200줄씩 나눠 그린다. 모두 그려지므로 브라우저의 찾기도 된다. */
  function transcript(doc, ui) {
    const names = new Map(doc.speakers.map((s, i) => [s.name, i]));
    for (const l of doc.lines) if (l.who && !names.has(l.who)) names.set(l.who, names.size);
    const box = h("div", { class: "lines" }), count = h("p", { class: "cap", role: "status" });
    let run = 0;
    const draw = (q) => {
      const mine = ++run, word = q.trim().toLowerCase(), rows = word ? doc.lines.filter((l) => l.text.toLowerCase().includes(word)) : doc.lines;
      let at = 0, who = null;
      swap(box); count.textContent = word ? comma(rows.length) + "줄 찾음" : "";
      const step = () => {
        if (mine !== run) return;
        const f = document.createDocumentFragment();
        for (const end = Math.min(rows.length, at + 200); at < end; at++) {
          const l = rows[at], fresh = l.who && l.who !== who;
          f.appendChild(h("div", { class: "ln" }, fresh && h("div", { class: "who" }, swatch(names.get(l.who)), iso(l.who)), h("span", { class: "cap num" }, clock(l.t)), h("p", { class: "iso" }, marked(l.text, q))));
          who = l.who;
        }
        box.appendChild(f);
        if (at < rows.length) (box.isConnected && document.visibilityState === "visible" ? requestAnimationFrame : setTimeout)(step);
      };
      step();
    };
    let timer = 0;
    const input = h("input", { type: "search", "aria-label": "전사문에서 찾기", placeholder: "전사문에서 찾기", value: ui.find || "", autocomplete: "off", on: { input: () => { clearTimeout(timer); timer = setTimeout(() => { ui.find = input.value; draw(input.value); }, 200); } } });
    draw(ui.find || "");
    return h("div", { class: "stack" }, h("div", {}), doc.lines.length > 20 && h("div", { class: "search" }, icon("search", "s"), input), count, box);
  }

  function noteCard(cls, title, ...body) { return h("section", { class: "card note-card " + cls }, h("h2", {}, title), h("div", { class: "stack" }, body)); }
  const valueText = (f, v) => (f === "tags" ? arr(v).map((t) => "#" + show(t)).join(" ") : show(v)) || "(비움)";

  /** 좁은 화면에서는 아래로 밀리는 할 일과 가장 가까운 일정을 요약 위에 한 줄로. */
  function glance(sum) {
    const left = sum.todos.filter((t) => t.done !== true).length;
    const next = sum.events.map((e) => ({ e, w: eventWhen(e, S.now) })).filter((x) => x.w.st && !x.w.past).sort((a, b) => a.w.st.day - b.w.st.day)[0];
    const jump = (n) => (e) => { const c = e.target.closest("article").querySelector(n); if (c) c.scrollIntoView({ block: "start" }); };
    return (left > 0 || next) && h("div", { class: "glance" },
      left > 0 && h("button", { type: "button", class: "chip", on: { click: jump(".todos") } }, icon("checkbox_off", "s"), "할 일 " + left + "개 남음"),
      next && h("button", { type: "button", class: "chip", on: { click: jump(".events") } }, icon("event", "s"), iso(next.w.far + " " + (next.w.time ? next.w.time + " " : "") + show(next.e.title))));
  }

  /** 결론, 할 일, 일정이 먼저 보이게 한다. */
  function detail(doc, o) {
    const ui = o.ui, sum = doc.summaries.find((s) => s.key === ui.key) || doc.summaries.find((s) => s.primary) || doc.summaries[0];
    const speakers = shares(doc.speakers), pend = o.pending || [];
    const parted = sum && [
      (sum.todos.length > 0 || sum.events.length > 0) && h("div", { class: "duo" }, sum.todos.length > 0 && todosCard(sum.todos, o.tick), sum.events.length > 0 && eventsCard(sum.events, o.ics && o.ics(sum.key))),
      sum.sections.length > 0 && h("div", { class: "duo" }, sum.sections.map((s) => h("section", { class: "card" }, h("h2", { class: "iso" }, s.heading || "내용"), h("ul", { class: "dotlist" }, s.items.map((t) => h("li", {}, iso(t))))))),
    ];
    return h("article", { class: "stack" },
      h("header", { class: "stack" },
        h("div", { class: "dhead" }, o.back, h("h1", { class: "iso", tabindex: "-1" }, doc.title), h("div", { class: "acts" }, o.actions)),
        h("p", { class: "sub meta num" }, typeIcon(doc.type), iso([doc.label, relative(doc.st, S.now), clock(doc.ms), doc.who, doc.folder].filter(Boolean).join(" · ")),
          doc.starred && h("span", { class: "star row" }, icon("star_filled", "s"), h("span", { class: "sr" }, "고정됨"))),
        (doc.tags.length > 0 || pend.length > 0) && h("div", { class: "tags" }, pend.length > 0 && h("span", { class: "badge info" }, icon("sync"), "폰에 반영 대기: " + pend.join(", ")), doc.tags.map((t) => h("span", { class: "badge iso" }, "#" + t)))),
      o.notice,
      doc.summaries.length > 1 && h("div", { class: "tags", role: "group", "aria-label": "요약 고르기" }, doc.summaries.map((s) => h("button", { type: "button", class: "chip", "aria-pressed": String(s === sum), on: { click: () => { ui.key = s.key; o.redraw("key"); } } }, iso(s.name), s.primary && h("span", { class: "sr" }, "대표")))),
      sum && (sum.one || sum.summary.trim()) && h("section", { class: "card hero" }, head("핵심 요약", "auto_awesome"), glance(sum), sum.one && h("p", { class: "one iso" }, sum.one), sum.summary.trim() && sum.summary.trim() !== sum.one && rich(sum.summary)),
      parted,
      doc.note.trim() && h("section", { class: "card" }, head("메모", "edit"), rich(doc.note)),
      speakers.length > 0 && speakersCard(speakers),
      sum && arr(sum.map.children).length > 0 && show(sum.map.label).trim() && fold("마인드맵", "account_tree", "", ui.map === true, () => mapTree(sum.map), (v) => { ui.map = v; }),
      doc.lines.length > 0 && fold("전사문", "notes", comma(doc.lines.length) + "줄", ui.lines === true, () => transcript(doc, ui), (v) => { ui.lines = v; }),
      !sum && !doc.lines.length && !doc.note.trim() && empty("description", "아직 내용이 없어요"));
  }

  // ---------------------------------------------------------------- 웹

  class ApiError extends Error { constructor(status, body) { super(show(obj(body).error_message)); this.status = status; this.body = obj(body); } }
  const SAY = {
    bad_code: "코드가 맞지 않거나 시간이 지났어요", rate_limited: "여러 번 틀렸어요. 1분 뒤에 다시 해 주세요", rev_mismatch: "그사이 내용이 바뀌었어요. 다시 해 주세요", not_editable: "이 녹음에서는 고칠 수 없는 칸이에요",
    not_trashed: "휴지통에 있는 녹음만 완전히 지울 수 있어요", not_found: "지워졌거나 없는 녹음이에요", storage_failed: "PC의 저장 폴더를 읽거나 쓰지 못했어요", bad_host: "이 주소로는 열 수 없어요", bad_origin: "이 주소로는 바꿀 수 없어요",
  };
  const say = (e) => (e.status ? SAY[Object.keys(SAY).find((k) => k === e.body.error_code)] || e.message || "요청이 실패했어요 (" + e.status + ")" : "PC에 연결하지 못했어요");

  async function api(path, body, method) {
    const stop = new AbortController(), timer = setTimeout(() => stop.abort(), 20000);
    try {
      let res, text;
      try {
        res = await fetch("api/" + path, {
          method: method || (body ? "POST" : "GET"), credentials: "same-origin", cache: "no-store", redirect: "error", signal: stop.signal,
          headers: body ? { "Content-Type": "application/json", "X-Kirok": "1" } : {}, body: body && JSON.stringify(body),
        });
        text = await res.text();
      } catch (e) { S.online = false; throw new ApiError(0); }
      S.online = true;
      let data = null;
      try { data = text ? JSON.parse(text) : null; } catch (e) { if (res.ok) throw new ApiError(res.status, { error_message: "응답을 읽지 못했어요" }); }
      if (res.status === 401 && path !== "login") { showLogin(); throw new ApiError(401, { error_message: "다시 로그인해 주세요" }); }
      if (!res.ok) throw new ApiError(res.status, data);
      return { data, text };
    } finally { clearTimeout(timer); }
  }
  const at = (dev, uid, more) => "d/" + encodeURIComponent(dev) + "/items" + (uid ? "/" + uid + (more ? "/" + more : "") : "");

  let app, loginBox, listPane, mainPane, listBox, statusLine, chipBox, titleRow, searchRow;
  const go = (r, replace) => { const x = routeHash(r); if (replace) location.replace(x); else location.hash = x; };
  const narrow = () => matchMedia("(max-width: 719.98px)").matches;

  function web() {
    listBox = h("div"); statusLine = h("div", { class: "status sub" }); chipBox = h("div"); titleRow = h("div", { class: "top" }); searchRow = h("div");
    listPane = h("nav", { class: "pane list", "aria-label": "녹음 목록" }, h("div", { class: "in" }, titleRow, statusLine, searchRow, chipBox, listBox));
    mainPane = h("main", { class: "pane main" });
    app = h("div", { class: "panes", hidden: true }, listPane, mainPane);
    loginBox = h("div", { hidden: true });
    fillNode(root, [app, loginBox]);
    window.addEventListener("hashchange", onHash);
    document.addEventListener("visibilitychange", wake);
    window.addEventListener("focus", wake);
    window.addEventListener("beforeunload", (e) => { if (dirty() || S.ticks.size) { e.preventDefault(); e.returnValue = ""; } });
    setInterval(() => { if (document.visibilityState === "visible" && loginBox.hidden) refresh(); }, 20000);
    const code = takeCode();
    if (code) login(code); else begin();
  }

  /** 주소의 코드는 읽자마자 지운다. */
  function takeCode() {
    const m = /^#code=(.*)$/.exec(location.hash);
    if (!m) return "";
    history.replaceState(null, "", location.pathname + location.search + (S.ready || S.draft ? routeHash(S.route) : ""));
    try { return decodeURIComponent(m[1]); } catch (e) { return ""; }
  }

  async function begin() {
    try { await api("session"); } catch (e) {
      if (e.status !== 401) { swap(loginBox, h("div", { class: "login" }, empty("sync", say(e), null, btn("다시 시도", "pri", () => { loginBox.hidden = true; begin(); })))); loginBox.hidden = false; }
      return;
    }
    enter();
  }
  async function enter() {
    loginBox.hidden = true; app.hidden = false; swap(loginBox);
    if (S.draft && S.draft.edit.isConnected) S.draft.first.focus();
    await loadDevices(true);
    if (!S.draft) S.route = parseRoute("");
    onHash();
  }

  function showLogin(error) {
    if (!loginBox.hidden && !error) return;
    if (!dirty()) { // 쓰던 글이 없으면 화면에 남은 내용도 지운다
      Object.assign(S, { draft: null, items: [], hits: null, detail: null, devices: [], itemsText: "", sig: "", loaded: false });
      S.ticks.clear();
      swap(mainPane); if (listBox.stop) listBox.stop(); swap(listBox);
    }
    app.hidden = true;
    const wrong = h("p", { class: "warntext", role: "alert" }, error || "");
    const code = h("input", { class: "code", id: "code", autocomplete: "one-time-code", autocapitalize: "characters", spellcheck: "false", maxlength: "32", "aria-describedby": "code-help" });
    const send = btn("로그인", "pri", null, { type: "submit" });
    swap(loginBox, h("main", { class: "login" }, h("form", { class: "card", on: { submit: async (e) => {
      e.preventDefault();
      if (!code.value.trim()) { code.focus(); return; }
      send.disabled = true; wrong.textContent = "";
      await login(code.value, (t) => { wrong.textContent = t; send.disabled = false; code.select(); });
    } } },
      g("svg", { class: "logo", viewBox: "0 0 24 24", "aria-hidden": "true" }, g("path", { d: "M4 10v4M8 7v10M12 3v18M16 7v10M20 10v4", stroke: "currentColor", "stroke-width": "2.2", "stroke-linecap": "round" })),
      h("h1", {}, "키록"), h("p", { class: "sub", id: "code-help" }, "앱의 PC 웹 뷰어 화면이나 PC의 kirok-bridge web에서 코드를 받으세요"),
      S.draft && h("p", { class: "badge info" }, "쓰던 글은 그대로 있어요"),
      h("div", { class: "field" }, h("label", { for: "code" }, "로그인 코드"), code), wrong, send)));
    loginBox.hidden = false;
    code.focus();
  }

  async function login(raw, fail) {
    const c = raw.toUpperCase().replace(/[^0-9A-Z]/g, "");
    try { await api("login", { code: c.length === 8 ? c.slice(0, 4) + "-" + c.slice(4) : raw.trim() }); } catch (e) {
      if (fail) { fail(say(e)); return; }
      try { await api("session"); } catch (x) { showLogin(say(e)); return; } // 이미 로그인돼 있으면 낡은 코드는 상관없다
    }
    enter();
  }
  async function wake() {
    if (document.visibilityState !== "visible") return;
    S.now = today();
    if (loginBox.hidden) { if (S.ready) refresh(); return; }
    if (!loginBox.querySelector("form")) return;
    try { const r = await fetch("api/session", { credentials: "same-origin", cache: "no-store" }); if (r.ok) enter(); } catch (e) { /* 그대로 둔다 */ }
  }
  async function logout(all) {
    if (dirty() && !(await discard())) return;
    if (all && !(await ask("모든 기기에서 로그아웃할까요?", "이 PC 웹에 로그인한 모든 브라우저가 로그아웃돼요.", "로그아웃"))) return;
    S.draft = null;
    try { await api("logout", all ? { all: true } : {}); } catch (e) { if (e.status !== 401) { toast(say(e)); return; } }
    S.q = ""; S.filter = null; S.ready = false; S.ui = {}; S.ticks.clear();
    history.replaceState(null, "", location.pathname);
    showLogin();
  }

  // ---- 읽기

  async function loadDevices(pick) {
    try {
      const { data } = await api("devices");
      S.devices = arr(data).map(obj).map((d) => ({ id: str(d.id), name: show(d.name) || "이름 없는 기기", at: str(d.synced_at), count: num(d.count), pending: num(d.pending) })).filter((d) => d.id);
      S.ready = true;
      if (pick && !S.dev) S.dev = (S.devices.slice().sort((a, b) => (Date.parse(b.at) || 0) - (Date.parse(a.at) || 0))[0] || { id: "" }).id;
    } catch (e) { if (e.status !== 401) toast(say(e)); }
    drawStatus();
  }
  const device = () => S.devices.find((d) => d.id === S.dev);
  const signature = () => JSON.stringify(device() || null);

  let itemsRun = 0;
  async function loadItems(quiet) {
    const run = ++itemsRun, dev = S.dev;
    if (!dev) { S.items = []; drawList(); return; }
    try {
      const { data, text } = await api(at(dev));
      if (run !== itemsRun || dev !== S.dev) return;
      S.sig = signature();
      if (quiet && text === S.itemsText) return;
      S.itemsText = text; S.items = arr(obj(data).items).map(normItem); S.loaded = true;
      if (S.q.trim()) await search(S.q, true); else drawList(quiet);
      if (!S.route.uid) drawMain();
    } catch (e) { drawStatus(); if (e.status !== 401 && !quiet) { S.loaded = true; swap(listBox, empty("sync", say(e), null, btn("다시 시도", "", () => loadItems()))); } }
  }
  let searchRun = 0;
  async function search(q, quiet) {
    S.q = q;
    const run = ++searchRun, dev = S.dev;
    if (!q.trim()) { S.hits = null; drawList(quiet); return; }
    try {
      const { data } = await api(at(dev) + "?q=" + encodeURIComponent(q.trim()));
      if (run !== searchRun || dev !== S.dev) return;
      S.hits = arr(obj(data).items).map(normItem);
      drawList(quiet);
    } catch (e) { if (e.status !== 401) toast(say(e)); }
  }
  let detailRun = 0;
  async function loadDetail(quiet) {
    const { uid } = S.route, dev = S.dev, run = ++detailRun;
    if (!uid) return;
    if (!S.detail || S.detail.uid !== uid) { S.detail = null; drawMain(); }
    let next;
    try {
      next = answer(uid, (await api(at(dev, uid))).data);
    } catch (e) {
      if (run !== detailRun || e.status === 401) return;
      if (e.status === 404) { if (S.draft) { S.draft.gone = true; S.draft.tell(); } else { S.detail = { uid, gone: true }; drawMain(); } } else if (!quiet) { S.detail = { uid, error: say(e) }; drawMain(); }
      return;
    }
    if (run !== detailRun || S.route.uid !== uid || S.dev !== dev) return;
    const old = S.detail, moved = !old || !old.doc || old.text !== next.text;
    S.detail = next;
    if (S.draft) { S.draft.update(next); return; }
    if (S.route.edit) { openEdit(); return; }
    if (moved) drawMain(!!(old && old.doc));
  }
  function answer(uid, data) {
    const o = obj(data), c = obj(obj(o.conflict).set), refused = str(obj(o.conflict).action);
    return { uid, text: JSON.stringify(o), rev: typeof o.rev === "number" ? o.rev : 0, doc: normDoc(o.doc), edit: obj(o.edit), conflict: Object.keys(c).length || refused ? c : null, refused, reason: show(obj(o.conflict).reason) };
  }
  let busy = false, again = 0;
  async function refresh(force) {
    if (busy) { again = Math.max(again, force ? 2 : 1); return; } // 읽는 중에 또 부르면 끝난 뒤 한 번 더 읽는다
    busy = true;
    try {
      await loadDevices();
      if (!loginBox.hidden || (!force && S.sig === signature())) return;
      await Promise.all([loadItems(true), loadDetail(true)]);
    } finally { busy = false; if (again) { const f = again === 2; again = 0; refresh(f); } }
  }

  // ---- 주소

  let lastFocus = "";
  function onHash() {
    const code = takeCode();
    if (code) { S.pushed = false; login(code); return; }
    if (!loginBox.hidden) return;
    const target = location.hash, r = parseRoute(target);
    if (S.draft && !(r.edit && r.uid === S.draft.uid && (r.dev === S.draft.dev))) {
      if (dirty()) {
        history.pushState(null, "", routeHash(S.route)); // 쓰던 화면의 주소로 되돌리고 묻는다
        discard().then((ok) => { if (!ok) return; const mine = routeHash(Object.assign({}, S.route, { edit: false })); S.draft = null; if (target === mine) history.back(); else location.replace(target || "#/"); });
        return;
      }
      S.draft = null;
    }
    const known = S.devices.some((d) => d.id === r.dev), old = S.route;
    if (!known && S.dev && (r.dev || !target || target === "#/")) { go({ dev: S.dev }, true); if (routeHash({ dev: S.dev }) !== target) return; }
    const changed = known && r.dev !== S.dev;
    if (changed) { S.dev = r.dev; S.items = []; S.hits = null; S.q = ""; S.filter = null; S.itemsText = ""; S.loaded = false; }
    if (r.trash !== old.trash) { S.filter = null; S.q = ""; S.hits = null; searchRun++; }
    if (old.uid && !r.uid) lastFocus = old.uid;
    if (narrow() && !shown()) S.listTop = listPane.scrollTop;
    S.route = r;
    app.classList.toggle("show-main", shown());
    if (changed || !S.loaded) { drawList(); loadItems(); } else if (r.trash !== old.trash || r.uid !== old.uid) drawList(true);
    if (r.uid !== old.uid || !r.uid) { mainPane.scrollTop = 0; S.detail = r.uid === (S.detail && S.detail.uid) ? S.detail : null; }
    drawMain(); loadDetail();
    if (narrow() && !shown()) { listPane.scrollTop = S.listTop || 0; }
    if (!r.uid && lastFocus) { const a = listBox.querySelector('[data-uid="' + lastFocus + '"] a.t'); if (a) a.focus({ preventScroll: true }); lastFocus = ""; }
  }
  const shown = () => !!(S.route.uid || S.route.stats);

  // ---- 그리기

  function drawStatus() {
    const d = device(), st = d && stamp(d.at.replace(/([+-]\d\d:\d\d)$/, (z) => z)), local = d && Date.parse(d.at);
    const when = st ? relative(isNaN(local) ? st : stamp(new Date(local).toISOString()), S.now) : "";
    const pick = S.devices.length > 1 && h("select", { class: "pick iso", "aria-label": "기기", on: { change: (e) => { const to = e.target.value; e.target.value = S.dev; go({ dev: to }); } } }, S.devices.map((x) => h("option", { value: x.id, selected: x.id === S.dev }, x.name)));
    swap(statusLine, pick, h("span", { class: "dot " + (S.online ? (d ? "on" : "") : "off"), "aria-hidden": "true" }),
      h("span", {}, !S.online ? "PC에 연결하지 못했어요" : !d ? "연결된 폰이 없어요" : (when ? "마지막 동기화 " + when : "아직 동기화하지 않았어요") + (d.pending ? " · 반영 대기 " + comma(d.pending) : "")));
    const t = S.route.trash, trashed = S.items.filter((i) => i.trashed).length;
    if (titleRow.key === t + "/" + trashed) return;
    titleRow.key = t + "/" + trashed;
    swap(titleRow, t && icb("arrow_back", "녹음 목록으로", () => go({ dev: S.dev })), h("h1", {}, t ? "휴지통" : "녹음"),
      !t && icb("chart", "개요", () => go({ dev: S.dev, stats: true }), { class: "icb only-narrow" }), menu(trashed));
  }

  function menu(trashed) {
    const list = h("ul", { hidden: true }), b = icb("more_vert", "더보기", () => set(list.hidden), { "aria-expanded": "false" });
    const set = (v) => { list.hidden = !v; b.setAttribute("aria-expanded", String(v)); if (v) list.querySelector("button").focus(); };
    const item = (text, run) => h("li", {}, h("button", { type: "button", on: { click: () => { set(false); b.focus(); run(); } } }, text));
    fillNode(list, [item("휴지통" + (trashed ? " " + comma(trashed) : ""), () => go({ dev: S.dev, trash: true })), item("로그아웃", () => logout(false)), item("모든 기기에서 로그아웃", () => logout(true))]);
    return h("div", { class: "menu", on: {
      keydown: (e) => { if (e.key === "Escape" && !list.hidden) { e.stopPropagation(); set(false); b.focus(); } },
      focusout: (e) => { if (!list.hidden && !(e.relatedTarget && list.parentNode.contains(e.relatedTarget))) setTimeout(() => { if (!list.contains(document.activeElement)) set(false); }, 150); },
    } }, b, list);
  }

  function drawList(keep) {
    const t = S.route.trash, all = S.items.filter((i) => i.trashed === t), hits = S.hits ? S.hits.filter((i) => i.trashed === t) : all;
    const rows = hits.filter(passes), y = listPane.scrollTop, focus = document.activeElement && document.activeElement.closest(".item");
    drawStatus();
    if (!searchRow.firstChild) searchRow.appendChild(searchBox((q) => search(q)));
    else { const i = searchRow.querySelector("input"); if (i !== document.activeElement && i.value !== S.q) i.value = S.q; }
    const bx = chipBox.firstChild ? chipBox.firstChild.scrollLeft : 0;
    swap(chipBox, all.length > 0 && chipBar(all, setFilter));
    if (chipBox.firstChild) chipBox.firstChild.scrollLeft = bx;
    if (!rows.length) {
      if (listBox.stop) listBox.stop();
      swap(listBox, !S.loaded ? [1, 2, 3].map(() => h("div", { class: "card skel" })) : S.q || S.filter ? empty("search", "찾는 녹음이 없어요") : t ? empty("delete", "휴지통이 비어 있어요") : empty("mic", "아직 녹음이 없어요", "앱에서 PC 웹 뷰어를 켜면 여기에 나와요"));
      return;
    }
    listing(listBox, sorted(rows), { root: listPane, q: S.q, groups: true, sel: S.route.uid, min: keep ? listBox.count : 0, href: (it) => (/^[0-9a-f]{32}$/.test(it.uid) ? routeHash({ dev: S.dev, trash: t, uid: it.uid }) : null) });
    if (keep) { listPane.scrollTop = y; if (focus) { const a = listBox.querySelector('[data-uid="' + CSS.escape(focus.dataset.uid) + '"] a.t'); if (a) a.focus({ preventScroll: true }); } } else listPane.scrollTop = 0;
  }
  function setFilter(f) {
    S.filter = f; drawList(); if (S.route.stats) go({ dev: S.dev });
    const on = chipBox.querySelector('[aria-pressed="true"]'); if (on) { on.scrollIntoView({ block: "nearest", inline: "nearest" }); on.focus({ preventScroll: true }); }
  }

  function drawMain(keep) {
    const r = S.route, y = mainPane.scrollTop, put = (...k) => { swap(mainPane, h("div", { class: "in" }, k)); };
    if (S.draft) { if (!S.draft.edit.isConnected) { put(S.draft.edit); S.draft.first.focus(); } return; }
    if (!r.uid) {
      if (r.trash) put(empty("delete", "휴지통", "30일 동안 되돌릴 수 있어요"));
      else if (S.loaded) put(h("div", { class: "top" }, r.stats && icb("arrow_back", "목록으로", () => go({ dev: S.dev }), { class: "icb only-narrow" }), h("h1", {}, "개요")), overview(S.items.filter((i) => !i.trashed), { web: true, pick: setFilter, href: (it) => routeHash({ dev: S.dev, uid: it.uid }) }));
      else put();
      return;
    }
    const D = S.detail, up = icb("arrow_back", "목록으로", close);
    if (!D) { put(h("div", { class: "stack" }, h("div", { class: "dhead" }, up), h("div", { class: "card skel" }), h("div", { class: "card skel" }))); return; }
    if (!D.doc) { put(h("div", { class: "dhead" }, up), D.gone ? empty("delete", "지워졌거나 없는 녹음이에요") : empty("sync", D.error, null, btn("다시 시도", "", () => loadDetail()))); return; }
    const action = str(D.edit.action), set = obj(D.edit.set), purge = action === "purge";
    const dev = S.dev, mine = S.ticks.get(dev + "/" + D.uid), doc = mine ? withTicks(D.doc, mine.want) : D.doc;
    const held = mainPane.contains(document.activeElement) && str(document.activeElement.getAttribute("data-todo"));
    const pending = FIELDS.filter((f) => f in set).map((f) => FIELD_NAME[f]).concat("todos" in set ? "할 일 체크" : [], action === "trash" ? "삭제" : action === "restore" ? "되돌리기" : purge ? "완전히 삭제" : []);
    const ui = S.ui[D.uid] || (S.ui[D.uid] = {});
    const redraw = (k) => { drawMain(true); if (k) { const c = mainPane.querySelector('.tags [aria-pressed="true"]'); if (c) c.focus({ preventScroll: true }); } };
    put(detail(doc, {
      ui, back: up, pending, redraw, notice: D.conflict && conflictCard(D),
      ics: (key) => "api/" + at(S.dev, D.uid, "events.ics") + (key ? "?key=" + encodeURIComponent(key) : ""),
      tick: doc.trashed || purge ? null : (id, done) => tick(dev, D, id, done),
      actions: purge ? null : doc.trashed
        ? [btn("되돌리기", "sm", () => act("restore", "되돌렸어요")), icb("delete", "완전히 삭제", async () => { if (await ask("완전히 삭제할까요?", "요약, 메모, 전사문이 지워지고 되돌릴 수 없어요. 폰의 음성 파일은 그대로예요.", "완전히 삭제", true)) act("purge", "폰이 연결되면 완전히 지워져요"); })]
        : [D.doc.can.length > 0 && icb("edit", "편집", () => { S.pushed = true; go(Object.assign({}, r, { edit: true })); }), icb("delete", "삭제", async () => { if (await ask("휴지통으로 옮길까요?", "폰에서도 숨겨져요. 30일 동안 되돌릴 수 있어요.", "삭제", true)) act("trash", "휴지통으로 옮겼어요"); })],
    }));
    if (keep) mainPane.scrollTop = y; else if (document.activeElement === document.body || narrow()) mainPane.querySelector("h1").focus({ preventScroll: true });
    if (held && TODO_ID.test(held)) { const b = mainPane.querySelector('[data-todo="' + held + '"]'); if (b) b.focus({ preventScroll: true }); }
  }
  function close() { if (S.route.edit) leaveEdit(); else go({ dev: S.dev, trash: S.route.trash }); }

  async function act(name, done) {
    const D = S.detail;
    if (!D || busyAct) return;
    busyAct = true;
    try {
      await api(at(S.dev, D.uid, name), { rev: D.rev });
      toast(done);
      if (name !== "dismiss-conflict") go({ dev: S.dev, trash: S.route.trash });
    } catch (e) { toast(say(e)); }
    busyAct = false;
    refresh(true);
  }
  let busyAct = false;

  // ---- 할 일 체크: 누르는 즉시 보이고, 녹음마다 차례로 보낸다

  function tick(dev, D, id, done) {
    const key = dev + "/" + D.uid;
    let t = S.ticks.get(key);
    if (!t) S.ticks.set(key, (t = { dev, uid: D.uid, rev: D.rev, want: new Map(), busy: false }));
    t.want.set(id, done);
    drawMain(true);
    if (!t.busy) sendTicks(key, t);
  }

  async function sendTicks(key, t) {
    t.busy = true;
    const shownNow = () => S.dev === t.dev && !!S.detail && S.detail.uid === t.uid;
    const took = (next) => { t.rev = next.rev; if (shownNow()) { detailRun++; S.detail = next; } };
    let lost = 0, offline = false;
    while (t.want.size && S.ticks.get(key) === t) {
      if (shownNow() && S.detail.rev > t.rev) t.rev = S.detail.rev;
      const sent = new Map(t.want);
      try {
        took(answer(t.uid, (await api(at(t.dev, t.uid), { rev: t.rev, set: { todos: Object.fromEntries(sent) } }, "PATCH")).data));
        for (const [id, done] of sent) if (t.want.get(id) === done) t.want.delete(id);
        lost = 0;
      } catch (e) {
        if (e.status === 409 && e.body.doc && ++lost <= 3) { // 그사이 바뀌었다: 남아 있는 할 일만 다시 보낸다
          const next = answer(t.uid, e.body), gone = Array.from(t.want.keys()).filter((id) => !hasTodo(next.doc, id));
          took(next);
          gone.forEach((id) => t.want.delete(id));
          if (gone.length) toast("할 일 목록이 바뀌어 체크를 되돌렸어요. 다시 확인해 주세요");
          continue;
        }
        t.want.clear(); offline = !e.status;
        if (e.status !== 401) toast("체크를 되돌렸어요. " + say(e));
      }
    }
    if (S.ticks.get(key) !== t) return; // 로그아웃했다
    S.ticks.delete(key);
    if (!S.draft && shownNow()) drawMain(true);
    if (!offline) refresh(true); // 끊겼을 때 다시 읽으면 위의 알림을 덮는다
  }

  /** 폰에서 먼저 바뀐 값이 이긴 뒤: 내가 쓴 글을 보여 주고 고르게 한다. */
  function conflictCard(D) {
    const mine = FIELDS.filter((f) => f in D.conflict);
    const no = { trash: "폰에서 삭제하지 못했어요", restore: "폰에서 되돌리지 못했어요", purge: "폰에서 완전히 삭제하지 못했어요" }[D.refused];
    const why = D.reason && h("p", { class: "sub iso" }, "이유: " + D.reason);
    const checks = "todos" in D.conflict && h("p", { class: "sub" }, "할 일 체크는 폰의 상태로 되돌렸어요. 필요하면 다시 체크해 주세요.");
    // 삭제, 되돌리기, 완전히 삭제, 할 일 체크만 거절된 것: 남길 글이 없으니 알리기만 한다.
    if (!mine.length) return noteCard("", no || (checks ? "할 일 체크를 폰에 반영하지 못했어요" : "폰에 반영하지 못했어요"), checks, why, h("div", { class: "row wrap" }, btn("확인", "", () => act("dismiss-conflict", "확인했어요"))));
    const again = btn("다시 적용", "pri", async () => {
      const set = {};
      for (const f of mine) if (D.doc.can.includes(f)) set[f] = tidy(f, f === "tags" ? arr(D.conflict[f]).map(str) : str(D.conflict[f]));
      again.disabled = true;
      try {
        await api(at(S.dev, D.uid), { rev: D.rev, set }, "PATCH");
        const now = answer(D.uid, (await api(at(S.dev, D.uid))).data);
        if (now.conflict) await api(at(S.dev, D.uid, "dismiss-conflict"), { rev: now.rev });
        toast("다시 저장했어요. 폰이 연결되면 반영돼요");
      } catch (e) { again.disabled = false; toast(say(e)); }
      refresh(true);
    });
    return noteCard("", "폰에 반영하지 못한 내용이 있어요", h("p", { class: "sub" }, "지금은 폰의 값이에요. 내가 쓴 내용은 아래에 있어요."), no && h("p", { class: "sub" }, no + "."), checks, why,
      mine.map((f) => h("div", { class: "field" }, h("p", { class: "lab" }, "내가 쓴 " + FIELD_NAME[f]), h("p", { class: "quote iso", tabindex: "0" }, valueText(f, D.conflict[f])))),
      h("div", { class: "row wrap" }, again, btn("버리기", "", async () => { if (await ask("내가 쓴 내용을 버릴까요?", "되돌릴 수 없어요.", "버리기", true)) act("dismiss-conflict", "버렸어요"); })));
  }

  // ---- 편집

  const dirty = () => !!S.draft && Object.keys(changes(S.draft.read(), S.draft.orig)).length > 0;
  const discard = () => ask("저장하지 않고 닫을까요?", "쓰던 내용이 사라져요.", "닫기", true, "계속 쓰기");
  async function leaveEdit() {
    if (dirty() && !(await discard())) return;
    S.draft = null; endEdit();
  }
  function endEdit() { if (S.pushed) { S.pushed = false; history.back(); } else go(Object.assign({}, S.route, { edit: false }), true); }

  function openEdit() {
    const D = S.detail;
    if (!D || !D.doc) return;
    if (D.doc.trashed || !D.doc.can.length) { go(Object.assign({}, S.route, { edit: false }), true); return; }
    S.draft = editor(D);
    drawMain();
  }

  function editor(D) {
    const orig = {}, can = (f) => D.doc.can.includes(f);
    for (const f of D.doc.can) orig[f] = D.doc.raw[f];
    const inputs = {}, counts = {}, alerts = h("div", { class: "stack", role: "alert" }), wrong = h("p", { class: "warntext grow", role: "alert" });
    let tags = (orig.tags || []).slice(), sending = false;
    const count = (f) => { const n = len(inputs[f].value); counts[f].textContent = n > LIMIT[f] * 0.9 ? comma(n) + " / " + comma(LIMIT[f]) : ""; };
    const field = (f, el) => {
      inputs[f] = el; counts[f] = h("span", { class: "num" }); el.id = "e-" + f; el.value = orig[f];
      el.addEventListener("input", () => { count(f); wrong.textContent = ""; });
      return h("div", { class: "field" }, h("label", { for: el.id }, FIELD_NAME[f], counts[f]), el);
    };
    const area = (rows) => h("textarea", { rows: String(rows) });
    const tagIn = h("input", { id: "e-tags", placeholder: "태그 추가", autocomplete: "off", enterkeyhint: "done" }), tagBox = h("div", { class: "tagbox" });
    const drawTags = () => swap(tagBox, tags.map((t, i) => h("span", { class: "chip" }, iso("#" + show(t)), h("button", { type: "button", "aria-label": show(t) + " 태그 빼기", on: { click: () => { tags.splice(i, 1); drawTags(); tagIn.focus(); } } }, icon("close", "s")))), tagIn);
    const addTag = () => { const add = tidy("tags", tags.concat(tagIn.value.split(","))); if (!same(add, tags)) { tags = add; } tagIn.value = ""; drawTags(); };
    tagIn.addEventListener("keydown", (e) => {
      if (e.isComposing) return;
      if ((e.key === "Enter" || e.key === ",") && tagIn.value.trim()) { e.preventDefault(); addTag(); tagIn.focus(); }
      else if (e.key === "Enter") e.preventDefault();
      else if (e.key === "Backspace" && !tagIn.value && tags.length) { tags.pop(); drawTags(); tagIn.focus(); }
    });
    tagIn.addEventListener("input", () => { wrong.textContent = ""; });
    drawTags();
    const send = btn("저장", "pri", () => save());
    const form = h("div", { class: "stack", on: { keydown: (e) => { if ((e.ctrlKey || e.metaKey) && (e.key === "Enter" || e.key.toLowerCase() === "s")) { e.preventDefault(); save(); } } } },
      h("div", { class: "dhead" }, icb("arrow_back", "편집 닫기", leaveEdit), h("h1", {}, "편집")), alerts,
      can("title") && field("title", h("input", { autocomplete: "off" })),
      can("tags") && h("div", { class: "field" }, h("label", { for: "e-tags" }, "태그"), tagBox),
      can("summary") && field("summary", area(8)), can("note") && field("note", area(6)),
      h("div", { class: "savebar" }, wrong, btn("취소", "", leaveEdit), send));
    const draft = { uid: D.uid, dev: S.dev, rev: D.rev, orig, theirs: {}, edit: form, first: inputs.title || form.querySelector("input, textarea"), gone: false };
    draft.read = () => {
      const v = {};
      for (const f in orig) v[f] = f === "tags" ? (tagIn.value.trim() ? tags.concat(tagIn.value.split(",")) : tags) : inputs[f].value;
      return v;
    };
    const fillIn = (f, v) => { if (f === "tags") { tags = v.slice(); drawTags(); } else { inputs[f].value = v; count(f); } };
    draft.tell = () => {
      const names = Object.keys(draft.theirs);
      swap(alerts, draft.gone && noteCard("err", "폰에서 지워진 녹음이에요", h("p", { class: "sub" }, "저장할 수 없어요. 필요한 글은 복사해 두세요.")),
        names.length > 0 && noteCard("", "쓰는 동안 폰의 값이 바뀌었어요", h("p", { class: "sub" }, "쓰던 글은 그대로예요. 저장하면 내 글로 바뀌어요."),
          names.map((f) => h("div", { class: "field" }, h("p", { class: "lab" }, "지금 폰의 " + FIELD_NAME[f]), h("p", { class: "quote iso", tabindex: "0" }, valueText(f, draft.theirs[f])),
            h("div", {}, btn("이 값으로 바꾸기", "sm", () => { fillIn(f, draft.theirs[f]); delete draft.theirs[f]; draft.tell(); }))))));
      send.disabled = draft.gone;
    };
    /** 그사이 바뀐 문서를 합친다. 손댄 칸이 겹치면 true. */
    draft.update = (next) => {
      const cur = Object.assign({}, next.doc.raw);
      for (const f in orig) if (!next.doc.can.includes(f)) cur[f] = draft.orig[f];
      const m = merge(draft.read(), draft.orig, cur);
      for (const f in m.fill) fillIn(f, m.fill[f]);
      const hit = Object.keys(m.theirs).length > 0; // 이미 알린 값은 다시 막지 않는다
      for (const f in draft.theirs) if (!(f in m.theirs) && !same(tidy(f, m.val[f]), tidy(f, cur[f]))) m.theirs[f] = cur[f];
      const fresh = !same(draft.theirs, m.theirs) || draft.gone;
      Object.assign(draft, { rev: next.rev, orig: m.orig, theirs: m.theirs, gone: false });
      if (fresh) draft.tell();
      return hit;
    };
    async function save(again) {
      if (sending || draft.gone) return;
      if (tagIn.value.trim()) addTag();
      const set = changes(draft.read(), draft.orig), bad = problem(set);
      wrong.textContent = bad;
      if (bad) return;
      if (!Object.keys(set).length) { leaveEdit(); return; }
      sending = true; send.disabled = true;
      try {
        await api(at(draft.dev, draft.uid), { rev: draft.rev, set }, "PATCH");
        if (S.draft === draft) {
          // 보내는 동안 더 쓴 글이 있으면 편집을 닫지 않는다
          Object.assign(draft.orig, set); draft.theirs = {};
          if (Object.keys(changes(draft.read(), draft.orig)).length) { sending = false; draft.tell(); loadDetail(true); toast("저장했어요. 그 뒤에 쓴 글은 아직이에요"); return; }
          S.draft = null; endEdit();
        }
        toast("저장했어요. 폰이 연결되면 반영돼요");
        refresh(true);
      } catch (e) {
        sending = false; send.disabled = false;
        if (e.status === 409 && e.body.error_code !== "not_editable") {
          let next = e.body.doc ? answer(draft.uid, e.body) : null;
          if (!next) try { next = answer(draft.uid, (await api(at(draft.dev, draft.uid))).data); } catch (x) { wrong.textContent = say(x); return; }
          S.detail = next;
          if (!draft.update(next) && !again) { save(true); return; } // 다른 칸만 바뀌었으면 그대로 다시 저장한다
          wrong.textContent = "그사이 값이 바뀌었어요. 확인하고 다시 저장해 주세요";
          alerts.scrollIntoView({ block: "nearest" });
        } else if (e.status === 404) { draft.gone = true; draft.tell(); } else if (e.status !== 401) wrong.textContent = say(e);
      }
    }
    return draft;
  }

  // ---------------------------------------------------------------- 파일로 여는 두 화면

  function docPage(data) {
    const doc = normDoc(data.doc), ui = {}, box = h("main", { class: "in" }), home = fileHref(data.index, ".html");
    document.title = doc.title;
    const draw = (k) => {
      swap(box, detail(doc, { ui, redraw: draw, back: home && h("a", { class: "icb", href: home, "aria-label": "목록으로", title: "목록으로" }, icon("arrow_back")) }));
      if (k) { const c = box.querySelector('.tags [aria-pressed="true"]'); if (c) c.focus(); }
    };
    draw();
    root.appendChild(box);
  }

  function indexPage(data) {
    const items = arr(data.items).map(normItem).filter((i) => !i.trashed), href = (it) => fileHref(it.file, ".html");
    const chips = h("div"), box = h("div", { class: "grid" }), found = h("p", { class: "group", role: "status" }), made = stamp(data.generated_at);
    const saved = obj(history.state), f = obj(saved.f);
    S.q = str(saved.q); if (Object.prototype.hasOwnProperty.call(FILTERS, str(f.k))) S.filter = { k: f.k, v: f.v == null ? undefined : str(f.v) };
    listBox = box;
    const draw = (min) => {
      const q = S.q.trim(), words = q.toLowerCase().split(/\s+/), has = (i) => { const t = [i.title, i.snippet, i.who, i.folder, i.label].concat(i.tags).join("\n").toLowerCase(); return words.every((w) => t.includes(w)); };
      const rows = items.filter((i) => passes(i) && (!q || has(i)));
      swap(chips, items.length > 0 && chipBar(items, pick));
      found.textContent = q || S.filter ? comma(rows.length) + "개" : "";
      if (rows.length) listing(box, sorted(rows), { q: S.q, files: true, href, min: num(min) });
      else { if (box.stop) box.stop(); swap(box, items.length ? empty("search", "찾는 녹음이 없어요") : null); }
    };
    const pick = (x) => { S.filter = x; draw(); if (search.getBoundingClientRect().top < 0 || search.getBoundingClientRect().top > innerHeight / 2) search.scrollIntoView({ block: "start" }); const on = chips.querySelector('[aria-pressed="true"]'); if (on) on.focus({ preventScroll: true }); };
    const search = searchBox((q) => { S.q = q; draw(); });
    draw(saved.n);
    root.appendChild(h("main", { class: "in" }, h("div", { class: "top" }, h("h1", {}, "키록 녹음"), made && h("p", { class: "sub num" }, relative(made, S.now) + " 저장")),
      h("div", { class: "stack" }, overview(items, { pick, href: (it) => href(it) }), items.length > 0 && search), chips, found, box));
    addEventListener("pagehide", () => { try { history.replaceState({ q: S.q, f: S.filter, n: box.count, y: scrollY }, ""); } catch (e) { /* 되살리지 못해도 된다 */ } });
    if (num(saved.y)) scrollTo(0, saved.y);
  }

  // ---------------------------------------------------------------- 키보드와 시작

  document.addEventListener("keydown", (e) => {
    if (e.defaultPrevented || e.isComposing || e.ctrlKey || e.metaKey || e.altKey || asking || document.querySelector("dialog[open]")) return;
    const el = document.activeElement, typing = el && /^(INPUT|TEXTAREA|SELECT)$/.test(el.tagName);
    if (e.key === "Escape" && app && loginBox.hidden && shown()) { e.preventDefault(); close(); return; }
    if (e.key === "/" && !typing && listBox) {
      const i = document.querySelector(".search input");
      if (i && i.offsetParent) { e.preventDefault(); i.focus(); }
      return;
    }
    const step = e.key === "ArrowDown" || (e.key === "j" && !typing) ? 1 : e.key === "ArrowUp" || (e.key === "k" && !typing) ? -1 : 0;
    if (!step || !listBox || !listBox.isConnected) return;
    const here = el && el.closest(".item"), inSearch = el && el.closest(".search") && step > 0 && !el.closest(".main");
    if (!here && !inSearch) return;
    const links = () => Array.from(listBox.querySelectorAll("a.t"));
    let all = links(), n = here ? all.indexOf(here.querySelector("a.t")) + step : 0;
    if (n >= all.length && listBox.more()) all = links();
    e.preventDefault();
    if (all[n]) { all[n].focus(); all[n].closest(".item").scrollIntoView({ block: "nearest" }); } else if (n < 0) { const i = document.querySelector(".search input"); if (i) i.focus(); }
  });

  const root = document.getElementById("app") || document.body.appendChild(h("div", { id: "app" }));
  document.body.appendChild(toastBox);
  const island = document.getElementById("kirok-data");
  if (!island) web();
  else {
    let data = null;
    try { data = JSON.parse(island.textContent); } catch (e) { /* 아래에서 알린다 */ }
    S.mode = obj(data).mode;
    if (S.mode === "doc" && obj(data).doc) docPage(data);
    else if (S.mode === "index") indexPage(data);
    else root.appendChild(empty("warning", "파일을 읽지 못했어요"));
  }
})();
