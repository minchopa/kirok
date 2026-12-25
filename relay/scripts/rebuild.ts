import { KEEP_ROWS_DAYS } from "../src/time.ts";
import { issuesOf, repository } from "./gh.ts";
import { rebuild } from "./issues.ts";

// Only reads. Prints SQL for the console of the Durable Object; the relay has no way in for this.
const { repo } = repository("node scripts/rebuild.ts <소유자/저장소> > ledger.sql");
const { sql, left } = rebuild(issuesOf(repo), KEEP_ROWS_DAYS, Date.now());
for (const s of sql) console.log(s);
console.error(`${repo}: ${sql.length}개 오류의 SQL을 냈습니다.`);
if (left.length > 0) console.error(`본문이 바뀌어 뺀 이슈: ${left.map((i) => `#${i.number}`).join(", ")}`);
