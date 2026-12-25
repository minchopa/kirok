/**
 * Stands in for api.github.com, as documented for version 2026-03-10. Runs in the worker tests in place of `fetch` and in
 * the server tests behind a socket. Refuses whatever GitHub would refuse, and what the relay is never to do.
 */
export interface FakeIssue { number: number; title: string; body: string | null; labels: string[]; state: "open" | "closed"; updatedAt: string; deleted?: boolean }
export interface Call { method: string; path: string; body: any }

export class FakeGitHub {
  issues: FakeIssue[] = [];
  comments: { issue: number; body: string }[] = [];
  calls: Call[] = [];
  tokens = new Map<string, number>();
  problems: string[] = [];
  /** Answers instead of the usual one, before anything was done. */
  before: ((c: Call) => Response | undefined | void | Promise<Response | undefined | void>) | null = null;
  /** The same, after it was done. */
  after: ((c: Call) => Response | undefined | void | Promise<Response | undefined | void>) | null = null;

  readonly repo: string;
  readonly publicKey: string;

  /** [publicKey]: SPKI in base64. */
  constructor(repo: string, publicKey: string) {
    this.repo = repo;
    this.publicKey = publicKey;
  }

  /** What the limits of the relay are about. */
  get writes(): Call[] {
    return this.calls.filter((c) => c.method !== "GET" && c.path.startsWith("/repos/"));
  }

  of(method: string, path: RegExp): Call[] {
    return this.calls.filter((c) => c.method === method && path.test(c.path));
  }

  async handle(request: Request): Promise<Response> {
    const url = new URL(request.url);
    const text = await request.text();
    const call: Call = { method: request.method, path: url.pathname + url.search, body: text ? JSON.parse(text) : undefined };
    this.calls.push(call);
    if (!request.headers.get("user-agent")) return this.problem("no User-Agent", 403);
    if (request.headers.get("x-github-api-version") !== "2026-03-10") return this.problem("version", 400);
    const early = await this.before?.(call);
    if (early) return early;
    const answer = await this.answer(call, /^Bearer (.+)$/.exec(request.headers.get("authorization") ?? "")?.[1] ?? "");
    return (await this.after?.(call)) ?? answer;
  }

  private problem(what: string, status: number): Response {
    this.problems.push(what);
    return Response.json({ message: what }, { status });
  }

  private async answer({ method, path, body }: Call, token: string): Promise<Response> {
    if (/^\/app\/installations\/77\/access_tokens$/.test(path) && method === "POST") {
      if (!(await this.signed(token))) return this.problem("JWT", 401);
      const name = this.repo.split("/")[1];
      if (JSON.stringify(body) !== JSON.stringify({ repositories: [name], permissions: { issues: "write" } })) return this.problem("wide token", 422);
      const value = `ghs_test_${this.tokens.size + 1}`;
      this.tokens.set(value, Date.now() + 3_600_000);
      return Response.json({ token: value, expires_at: new Date(Date.now() + 3_600_000).toISOString() }, { status: 201 });
    }
    if ((this.tokens.get(token) ?? 0) <= Date.now()) return Response.json({ message: "Bad credentials" }, { status: 401 });
    if (path === "/graphql" && method === "POST") return this.graphql(body);
    const [, no, comments] = new RegExp(`^/repos/${this.repo}/issues(?:/([0-9]+)(/comments)?)?$`).exec(path) ?? [null];
    if (no === null) return this.problem(`${method} ${path}`, 404);
    if (no === undefined) {
      if (method !== "POST") return this.problem(`${method} ${path}`, 404);
      this.only(body, ["title", "body", "labels"]);
      if (body.body.length > 65_536) return this.problem("long body", 422);
      const issue: FakeIssue = { number: this.issues.length + 1, title: body.title, body: body.body, labels: body.labels, state: "open", updatedAt: new Date().toISOString() };
      this.issues.push(issue);
      return Response.json(this.show(issue), { status: 201 });
    }
    const issue = this.issues.find((i) => i.number === Number(no));
    if (!issue) return Response.json({ message: "Not Found" }, { status: 404 });
    if (issue.deleted) return Response.json({ message: "This issue was deleted" }, { status: 410 });
    if (comments) {
      if (method !== "POST") return this.problem(`${method} ${path}`, 404);
      this.only(body, ["body"]);
      issue.updatedAt = new Date().toISOString();
      this.comments.push({ issue: issue.number, body: body.body });
      return Response.json({ id: this.comments.length }, { status: 201 });
    }
    if (method === "PATCH") {
      this.only(body, ["body", "state"]);
      if (body.body.length > 65_536) return this.problem("long body", 422);
      Object.assign(issue, body, { updatedAt: new Date().toISOString() });
    } else if (method !== "GET") return this.problem(`${method} ${path}`, 404);
    return Response.json(this.show(issue));
  }

  private show({ number, title, body, labels, state }: FakeIssue) {
    return { number, title, body, state, labels: labels.map((name) => ({ name })) };
  }

  private only(body: object, fields: string[]): void {
    for (const k of Object.keys(body)) if (!fields.includes(k)) this.problems.push(`field ${k}`);
  }

  private graphql({ query, variables }: any): Response {
    const [owner, name] = this.repo.split("/");
    if (variables.owner !== owner || variables.name !== name) return this.problem("another repository", 200);
    if (!/labels:\["auto-report"\]/.test(query) || !/field:UPDATED_AT,direction:DESC/.test(query) || /body/.test(query)) this.problems.push("query");
    const all = this.issues.filter((i) => !i.deleted && i.labels.includes("auto-report"))
      .sort((a, b) => (a.updatedAt < b.updatedAt ? 1 : a.updatedAt > b.updatedAt ? -1 : b.number - a.number));
    const from = variables.after === null ? 0 : Number(variables.after);
    const more = from + 100 < all.length;
    return Response.json({
      data: { repository: { issues: {
        nodes: all.slice(from, from + 100).map(({ number, title, updatedAt }) => ({ number, title, updatedAt })),
        pageInfo: { hasNextPage: more, endCursor: String(from + 100) },
      } } },
    });
  }

  private async signed(jwt: string): Promise<boolean> {
    const [head, claims, signature] = jwt.split(".");
    if (!head || !claims || !signature) return false;
    const bytes = (s: string) => Uint8Array.from(atob(s.replaceAll("-", "+").replaceAll("_", "/")), (c) => c.charCodeAt(0));
    const read = (s: string) => JSON.parse(new TextDecoder().decode(bytes(s)));
    const rsa = { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" };
    const key = await crypto.subtle.importKey("spki", bytes(this.publicKey), rsa, false, ["verify"]);
    const now = Date.now() / 1000;
    const { iat, exp, iss } = read(claims);
    return read(head).alg === "RS256" && iss === "4242" && iat <= now - 59 && exp > now && exp <= now + 600 &&
      await crypto.subtle.verify(rsa.name, key, bytes(signature), new TextEncoder().encode(`${head}.${claims}`));
  }
}
