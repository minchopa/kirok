import { issuesOf, line, repository, showUnclear } from "./gh.ts";
import { KEEP_DAYS, sort, WARN_DAYS } from "./issues.ts";

// Only reads.
const { repo } = repository("node scripts/expiring.ts <소유자/저장소>");
const { old, unclear } = sort(issuesOf(repo), WARN_DAYS, Date.now());
console.log(`${repo}: 마지막 발생 뒤 ${WARN_DAYS}일이 지난 이슈 ${old.length}개`);
for (const { issue, days } of old) {
  console.log(line(issue, days > KEEP_DAYS ? `${days}일 지남, 지울 때가 됨` : `${days}일 지남, ${KEEP_DAYS + 1 - days}일 뒤 지울 대상`));
}
showUnclear(unclear);
