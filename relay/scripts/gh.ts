import { execFileSync } from "node:child_process";
import type { Issue } from "./issues.ts";

/** The `gh` of the owner, who is logged in there. These scripts hold no key of their own. */
export const gh = (...args: string[]): string =>
  execFileSync("gh", args, { encoding: "utf8", maxBuffer: 512 * 1024 * 1024, stdio: ["ignore", "pipe", "inherit"] });

/** owner/name from the command line, always named so that nobody works on the wrong one. */
export function repository(usage: string, flags: string[] = []): { repo: string; flags: Set<string> } {
  const args = process.argv.slice(2);
  const repos = args.filter((a) => !a.startsWith("-"));
  const given = args.filter((a) => a.startsWith("-"));
  if (repos.length !== 1 || !/^[A-Za-z0-9-]+\/[A-Za-z0-9._-]+$/.test(repos[0]!) || given.some((f) => !flags.includes(f))) {
    console.error(`사용법: ${usage}`);
    process.exit(2);
  }
  return { repo: repos[0]!, flags: new Set(given) };
}

/** All issues with the label of the relay, open and closed. */
export function issuesOf(repo: string): Issue[] {
  const pages: unknown = JSON.parse(gh("api", "--method", "GET", "--paginate", "--slurp", `repos/${repo}/issues?labels=auto-report&state=all&per_page=100`));
  if (!Array.isArray(pages) || !pages.every(Array.isArray)) throw new Error("gh did not answer with pages of issues");
  return pages.flat() as Issue[];
}

export const line = (i: Issue, note: string): string => `#${i.number}  ${note}  ${JSON.stringify(i.title ?? "")}`;

export function showUnclear(issues: Issue[]): void {
  if (issues.length === 0) return;
  console.log(`\n형식이 달라 날짜를 믿을 수 없는 이슈 ${issues.length}개. 자동으로 지우지 않으니 직접 확인하세요.`);
  for (const i of issues) console.log(line(i, "확인 필요"));
}
