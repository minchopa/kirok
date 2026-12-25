import { createInterface } from "node:readline/promises";
import { gh, issuesOf, line, repository, showUnclear } from "./gh.ts";
import { age, type Issue, KEEP_DAYS, ofRelay, sort } from "./issues.ts";

const { repo, flags } = repository("node scripts/purge.ts <소유자/저장소> [--delete]", ["--delete"]);
// Whatever is piped in was not typed by somebody who read the list.
if (flags.has("--delete") && !process.stdin.isTTY) {
  console.error("--delete는 사람이 터미널에서 직접 실행할 때만 동작합니다. 아무것도 지우지 않았습니다.");
  process.exit(1);
}
const { old, unclear } = sort(issuesOf(repo), KEEP_DAYS + 1, Date.now());
console.log(`${repo}: 마지막 발생 뒤 ${KEEP_DAYS}일이 넘은 이슈 ${old.length}개`);
for (const { issue, days } of old) console.log(line(issue, `${days}일 지남`));
showUnclear(unclear);

if (old.length > 0 && !flags.has("--delete")) {
  console.log("\n목록만 보였습니다. 지우려면 --delete를 붙여 다시 실행하세요.");
} else if (old.length > 0) {
  const expected = `${repo} ${old.length}`;
  if ((await ask(`\n지운 이슈는 되돌릴 수 없습니다. 위의 ${old.length}개를 지우려면 "${expected}"을 그대로 입력하세요: `)) !== expected) {
    console.log("\n입력이 달라 아무것도 지우지 않았습니다.");
    process.exit(1);
  }
  let left = 0;
  for (const { issue: { number } } of old) {
    try {
      // It may have occurred again, or been edited, since the list was read.
      const now = JSON.parse(gh("api", "--method", "GET", `repos/${repo}/issues/${number}`)) as Issue;
      const days = now.number === number && ofRelay(now) ? age(now, Date.now()) : null;
      if (days === null || days <= KEEP_DAYS) {
        console.log(`#${number}  그사이 바뀌어 남겨 둠`);
        left++;
        continue;
      }
      gh("issue", "delete", String(number), "--repo", repo, "--yes");
      console.log(`#${number}  지움`);
    } catch {
      console.log(`#${number}  지우지 못함`);
      left++;
    }
  }
  console.log(`${old.length - left}개를 지웠고 ${left}개가 남았습니다.`);
  if (left > 0) process.exitCode = 1;
}

async function ask(question: string): Promise<string> {
  const input = createInterface({ input: process.stdin, output: process.stdout });
  // An input that ends without an answer is a no.
  const answer = await Promise.race([input.question(question), new Promise<string>((done) => input.once("close", () => done("")))]);
  input.close();
  return answer.trim();
}
