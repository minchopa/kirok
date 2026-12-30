// 시험용으로 지어낸 녹음. 실제 사람, 회사와 관계없다.
import { createHash } from "node:crypto";

export const uid = (n) => createHash("sha256").update("fixture " + n).digest("hex").slice(0, 32);
const pad = (n) => String(n).padStart(2, "0");
/** days일 전(음수면 뒤)의 날짜. */
export function day(days) {
  const d = new Date(Date.now() - days * 864e5);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}
const base = (n) => ({ title: `t${n}`, note: `n${n}`, tags: `g${n}`, summary: `builtin:meeting:${n}` });
/** 할 일 이름: 앱은 요약 틀과 할 일 글로 만든다. */
export const todoId = (text) => createHash("sha256").update("todo " + text).digest("hex");
const todo = (text, owner, due, done) => ({ id: todoId(text), text, owner, due, done });
const summary = (o) => ({ key: "builtin:meeting", name: "회의", primary: true, summary: "", one_liner: "", sections: [], todos: [], events: [], mindmap: { label: "", children: [] }, ...o });
const doc = (n, o) => ({
  v: 1, uid: uid(n), title: "", title_auto: false, recorded_at: `${day(n)}T14:30:00+09:00`, duration_ms: 1476000, type: "meeting", type_label: "회의", folder: "", counterpart: "", starred: false,
  tags: [], note: "", trashed: false, summaries: [], speakers: [], transcript: [], base: base(n), ...o,
});

const TALK = ["소개 페이지는 금요일까지 초안을 볼 수 있을 것 같아요.", "좋아요. 그럼 다음 주 수요일에 공개하는 걸로 할까요?", "네, 그 전에 시험해 볼 분을 다섯 명 정도 모으면 좋겠어요.", "그건 제가 맡을게요. 안내 글도 같이 써 둘게요.", "가격 표는 이번에는 빼고, 자주 묻는 질문을 먼저 넣죠."];
export const lines = (n, who = ["가람", "나래", "다온"]) => Array.from({ length: n }, (_, i) => ({ t: i * 5200, speaker: who[Math.floor(i / 2) % who.length] || "", text: TALK[i % TALK.length] }));

export function normalDocs() {
  return [
    doc(0, {
      title: "프로젝트 주간 회의", starred: true, folder: "새 서비스", tags: ["새서비스", "주간회의", "소개페이지"], note: "- 발표 화면은 **두 장**으로 줄이기\n- 안내 글 말투 맞추기",
      summaries: [
        summary({
          one_liner: "새 서비스는 다음 주 수요일에 공개하고, 소개 페이지 초안은 금요일까지 만든다.",
          summary: "새 서비스의 공개 일정을 정했습니다. **소개 페이지 초안**은 금요일까지 만들고, 시험해 볼 사람 다섯 명을 먼저 모읍니다.\n\n가격 표는 이번 공개에서 빼고 자주 묻는 질문을 먼저 넣습니다.",
          sections: [{ heading: "결정 사항", items: ["다음 주 수요일에 공개", "가격 표는 이번에 넣지 않음", "자주 묻는 질문을 먼저 넣음"] }, { heading: "논의한 내용", items: ["시험 참여자를 모으는 방법", "소개 페이지의 첫 문장"] }],
          todos: [todo("공개 일정 확정", "가람", "", true), todo("소개 페이지 초안 쓰기", "나래", "금요일", false), todo("시험 참여자 다섯 명 모으기", "다온", "다음 주 월요일", false)],
          events: [{ title: "새 서비스 공개", date: day(-5), end_date: "", time: "10:00", end_time: "11:00", place: "온라인", said: "다음 주 수요일 오전" }, { title: "초안 함께 보기", date: day(-1), end_date: "", time: "15:00", end_time: "", place: "3층 회의실", said: "" }, { title: "시험 기간", date: day(-2), end_date: day(-4), time: "", end_time: "", place: "", said: "" }, { title: "회식", date: "", end_date: "", time: "", end_time: "", place: "", said: "다음 달 언젠가" }],
          mindmap: { label: "새 서비스", children: [{ label: "공개 일정", children: [{ label: "금요일 초안", children: [] }, { label: "수요일 공개", children: [] }] }, { label: "소개 페이지", children: [{ label: "첫 문장", children: [] }, { label: "자주 묻는 질문", children: [{ label: "가격", children: [] }] }] }, { label: "시험 참여자", children: [] }] },
        }),
        summary({ key: "builtin:brief", name: "핵심요약", primary: false, one_liner: "수요일 공개, 금요일 초안.", summary: "세 줄로 줄인 요약입니다." }),
      ],
      speakers: [{ name: "가람", ms: 640000, chars: 3100 }, { name: "나래", ms: 520000, chars: 2500 }, { name: "다온", ms: 190000, chars: 900 }], transcript: lines(140),
    }),
    doc(1, { title: "일정 조율 통화", type: "call", type_label: "통화", counterpart: "나래", duration_ms: 312000, tags: ["일정"], recorded_at: `${day(0)}T09:12:00+09:00`, summaries: [summary({ key: "builtin:call", name: "통화", summary: "다음 주 수요일 오후에 다시 이야기하기로 했습니다.", todos: [{ text: "자료 먼저 보내기", owner: "", due: "내일", done: false }] })], speakers: [{ name: "나", ms: 160000, chars: 700 }, { name: "나래", ms: 150000, chars: 690 }], transcript: lines(24, ["나", "나래"]) }),
    doc(2, { title: "도시와 물길 강의", type: "lecture", type_label: "강의", duration_ms: 2900000, tags: ["도시", "물길", "강의노트"], recorded_at: `${day(1)}T11:00:00+09:00`, summaries: [summary({ key: "builtin:lecture", name: "강의", summary: "## 핵심\n1. 물길은 길보다 먼저 있었습니다.\n2. 덮인 물길이 동네의 경계가 됩니다.\n\n## 더 볼 것\n- 옛 지도 비교\n- 비가 많이 온 해의 기록", sections: [{ heading: "시험에 나올 내용", items: ["물길과 경계의 관계"] }] })], transcript: lines(60, [""]) }),
    doc(3, { title: "아이디어 메모", type: "memo", type_label: "메모", duration_ms: 85000, recorded_at: `${day(3)}T21:15:00+09:00`, tags: ["아이디어"], summaries: [summary({ key: "builtin:memo", name: "메모", summary: "첫 화면에 최근 기록을 보여 주기." })], transcript: lines(4, [""]) }),
    doc(4, { title: "", type: "memo", type_label: "메모", duration_ms: 0, recorded_at: `${day(20)}T08:00:00+09:00`, base: { title: "t4", note: "n4", tags: "g4" } }),
    doc(5, { title: "카페 사장님 인터뷰", type: "interview", type_label: "인터뷰", duration_ms: 3720000, recorded_at: `${day(33)}T16:00:00+09:00`, tags: ["인터뷰", "새서비스"], summaries: [summary({ key: "builtin:interview", name: "인터뷰", summary: "아침 손님이 가장 많고, 주문을 받아 적는 일이 가장 번거롭다고 했습니다.", todos: Array.from({ length: 6 }, (_, i) => ({ text: `질문 ${i + 1} 정리`, owner: "", due: "", done: i < 6 })) })], speakers: [{ name: "가람", ms: 0, chars: 1200 }, { name: "사장님", ms: 0, chars: 7800 }], transcript: lines(30, ["가람", "사장님"]) }),
    doc(6, { title: "지난 회의", recorded_at: `${day(400)}T10:00:00+09:00`, tags: ["주간회의"], summaries: [summary({ summary: "작년에 한 회의입니다." })] }),
    doc(7, { title: "버린 녹음", trashed: true, recorded_at: `${day(6)}T10:00:00+09:00`, summaries: [summary({ summary: "휴지통에 있는 녹음입니다." })] }),
  ];
}

/** 실행되면 window.pwned를 바꾸는 글을 모든 칸에 넣은 녹음. */
export const EVIL = `</script><script>window.pwned=1</script><img src=x onerror="window.pwned=2"><svg onload="window.pwned=3"> --> <!-- javascript:window.pwned=4 "' onmouseover=window.pwned=5 \u202Egnp.exe\u2066 {{7*7}} \${window.pwned=6}`;
export function evilDoc(n = 90) {
  const e = (tag) => `${tag} ${EVIL}`;
  return doc(n, {
    title: e("제목"), type: "__proto__", type_label: e("유형"), folder: e("폴더"), counterpart: e("상대"), starred: true, tags: [EVIL, "javascript:window.pwned=7", "__proto__", "constructor"], note: e("메모") + "\n# " + EVIL + "\n- **" + EVIL + "**\n[눌러](javascript:window.pwned=8)",
    summaries: [summary({
      key: EVIL, name: e("이름"), one_liner: e("결론"), summary: e("요약") + "\n1. " + EVIL, sections: [{ heading: e("섹션"), items: [EVIL, "javascript:window.pwned=9"] }],
      todos: [{ text: EVIL, owner: EVIL, due: EVIL, done: false }], events: [{ title: EVIL, date: day(-1), time: EVIL, end_time: EVIL, end_date: EVIL, place: EVIL, said: EVIL }, { title: EVIL, date: EVIL, said: EVIL }],
      mindmap: { label: EVIL, children: [{ label: EVIL, children: [{ label: EVIL }] }] },
    }), summary({ key: "b", name: e("둘째"), primary: false, summary: "x" })],
    speakers: [{ name: EVIL, ms: 5, chars: 1 }, { name: "javascript:1", ms: 7, chars: 1 }], transcript: [{ t: 0, speaker: EVIL, text: EVIL }, { t: 1000, speaker: "javascript:1", text: "https://example.com" }],
  });
}
/** 모양이 깨진 녹음: 그리다가 멈추면 안 된다. */
export const brokenDoc = (n = 91) => ({ uid: uid(n), title: 7, recorded_at: "2026-99-99T99:99", duration_ms: "x", tags: "a", note: null, summaries: [null, { summary: 3, todos: [null, {}], events: {}, sections: [{ items: "x" }], mindmap: 1 }], speakers: null, transcript: [null, { t: -5, text: null }], base: null });

export const bigDoc = (n = 92) => doc(n, { title: "아주 긴 회의", recorded_at: `${day(0)}T08:00:00+09:00`, duration_ms: 26000000, summaries: [summary({ summary: "전사문이 5,000줄인 녹음입니다." })], speakers: Array.from({ length: 12 }, (_, i) => ({ name: `화자 ${i + 1}`, ms: (12 - i) ** 3 * 9000, chars: 10 })), transcript: lines(5000, Array.from({ length: 12 }, (_, i) => `화자 ${i + 1}`)) });

export function manyDocs(count = 2000) {
  const type = [["meeting", "회의"], ["call", "통화"], ["lecture", "강의"], ["memo", "메모"], ["interview", "인터뷰"]];
  return Array.from({ length: count }, (_, i) => doc(1000 + i, {
    title: `${type[i % 5][1]} 기록 ${i + 1}`, type: type[i % 5][0], type_label: type[i % 5][1], recorded_at: `${day(Math.floor(i / 3))}T${pad(9 + (i % 9))}:00:00+09:00`, duration_ms: 60000 * (1 + (i % 90)),
    tags: [`주제${i % 37}`, `모임${i % 11}`], summaries: [summary({ summary: `지어낸 요약 ${i + 1}. 다음에 할 일을 정했습니다.`, todos: [{ text: "정리하기", done: i % 2 === 0 }] })], transcript: lines(3),
  }));
}

export function item(d) {
  const { summaries, transcript, note, base: _, ...rest } = d, p = (summaries || []).find((s) => s && s.primary) || {}, list = (v) => (Array.isArray(v) ? v : []);
  return { ...rest, snippet: String(p.summary || "").slice(0, 160), todo_count: list(p.todos).length, todo_done: list(p.todos).filter((t) => t.done).length, event_count: list(p.events).length };
}
