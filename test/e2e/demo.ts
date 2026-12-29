// A made-up workspace for the browser tests and the screenshots: four repos, seven
// worktrees in every state, tickets on GitHub and Jira. Nothing here is real.
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import type { RunGrove } from "grove-bridge/bridge/grove";
import type { RunGh, Fetch } from "grove-bridge/bridge/grove-actions";

const pr = (number: number, o: any = {}) => ({ number, state: "OPEN", isDraft: false, reviewDecision: "", url: `https://github.com/demo/pr/${number}`, title: o.title ?? `PR ${number}`, statusCheckRollup: o.checks ?? [{ __typename: "CheckRun", status: "COMPLETED", conclusion: "SUCCESS" }], ...o });
const ok = [{ __typename: "CheckRun", status: "COMPLETED", conclusion: "SUCCESS" }];
const row = (o: any) => ({ id: `${o.repo}\0/dev/${o.repo}/${o.folder}`, path: `/dev/${o.repo}/${o.folder}`, branch: o.folder, kind: "ticket", state: "active", agent: "idle", agent_top: "idle", workspace: null, ticket: "", status: "", summary: "", pr: null, git: { ahead: 0, behind: 0, dirty: 0 }, models: [{ model: "sonnet-5.5" }], running: [], needs_you: false, pending: false, tracker: "github", tracker_repo: `demo/${o.repo}`, mine: null, ...o });

export const DEMO_ROWS = [
  row({ repo: "acme-api", folder: "GH-139-RetryJobs", ticket: "GH-139", summary: "Retry failed export jobs with backoff", state: "active", agent: "blocked", agent_top: "blocked", workspace: "w2", needs_you: true, pr: pr(151, { title: "Retry failed export jobs", checks: [...ok, { __typename: "CheckRun", status: "COMPLETED", conclusion: "FAILURE" }] }), git: { ahead: 3, behind: 0, dirty: 1 } }),
  row({ repo: "acme-api", folder: "GH-142-RateLimiter", ticket: "GH-142", summary: "Rate limit the export endpoint", agent: "working", agent_top: "working", workspace: "w1", git: { ahead: 1, behind: 0, dirty: 4 } }),
  row({ repo: "acme-web", folder: "quick-DarkFooter", kind: "quick", summary: "Footer colours in dark mode", state: "in review", pr: pr(88, { title: "Footer colours in dark mode", reviewDecision: "APPROVED" }), mine: { number: 88, reviewers: ["sam"], review: "review requested", waiting_days: 2 } }),
  row({ repo: "ledger", folder: "LED-31-Reconcile", ticket: "LED-31", tracker: "jira", tracker_repo: "", status: "In Review", summary: "Reconcile month-end balances", state: "in review", pr: pr(12, { title: "LED-31: reconcile", checks: [{ __typename: "CheckRun", status: "IN_PROGRESS" }] }) }),
  row({ repo: "acme-web", folder: "quick-TypoFix", kind: "quick", summary: "Fix a typo in the pricing page", state: "parked", pr: pr(85, { title: "Fix pricing typo" }) }),
  row({ repo: "acme-api", folder: "GH-130-Pagination", ticket: "GH-130", summary: "Cursor pagination for /orders", state: "done", pr: pr(140, { state: "MERGED", title: "Cursor pagination" }) }),
  row({ repo: "acme-web", folder: "review-PR91", kind: "review", summary: "Add search index", state: "reviewed", pr: { number: 91, review: "PR open, approved" } }),
  // An epic: its integration branch, and a step cut from it whose PR goes there.
  row({ repo: "ledger", folder: "LED-41-MultiCurrency", ticket: "LED-41", tracker: "jira", tracker_repo: "", status: "In Progress", summary: "Multi-currency ledger: the integration branch", epic: "LED-40", epic_branch: true, base: "main", pr: pr(15, { title: "LED-41: multi-currency ledger", isDraft: true }) }),
  row({ repo: "ledger", folder: "LED-43-FxRates", ticket: "LED-43", tracker: "jira", tracker_repo: "", status: "In Review", summary: "Daily FX rates", state: "in review", epic: "LED-40", epic_branch: false, base: "LED-41-MultiCurrency", pr: pr(16, { title: "LED-43: daily FX rates", checks: [{ __typename: "CheckRun", status: "IN_PROGRESS" }] }) }),
];

// `grove epic LED-40 --json` for that epic: one step merged, one in review, one waiting on it, one ready.
const epicPr = (number: number, o: any = {}) => ({ number, state: "open", gh_state: "OPEN", draft: false, review: "", mergeable: "mergeable", checks: "passing", base: "LED-41-MultiCurrency", url: `https://github.com/demo/pr/${number}`, title: `PR ${number}`, elsewhere: false, ...o });
const epicTree = (folder: string) => [{ repo: "ledger", path: `/dev/ledger/${folder}`, folder, branch: folder, elsewhere: false, agent: "idle", pending: false }];
export const DEMO_EPIC = {
  epic: "LED-40", summary: "Multi-currency ledger", status: "In Progress", jira: true, jira_why: "",
  repo: "ledger", branch: "LED-41-MultiCurrency", branch_key: "LED-41", branch_folder: "LED-41-MultiCurrency", ahead: 6, behind: 2,
  pr: epicPr(15, { state: "draft, review required", draft: true, review: "review required", checks: "", base: "main" }), pr_why: "",
  rows: [
    { key: "LED-41", is_branch_ticket: true, status: "In Progress", summary: "Multi-currency ledger: the integration branch", worktrees: epicTree("LED-41-MultiCurrency"), pr: epicPr(15, { state: "draft, review required", draft: true, review: "review required", checks: "", base: "main" }), waits_on: [], stray: false },
    { key: "LED-42", is_branch_ticket: false, status: "Done", summary: "A currency on every account", worktrees: [], pr: epicPr(13, { state: "merged", gh_state: "MERGED", mergeable: "unknown", checks: "" }), waits_on: [], stray: false },
    { key: "LED-43", is_branch_ticket: false, status: "In Review", summary: "Daily FX rates", worktrees: epicTree("LED-43-FxRates"), pr: epicPr(16, { review: "review required", checks: "pending" }), waits_on: [["LED-42", "Done"]], stray: false },
    { key: "LED-44", is_branch_ticket: false, status: "Backlog", summary: "Revalue balances at month end", worktrees: [], pr: null, waits_on: [["LED-43", "In Review"]], stray: false },
    { key: "LED-45", is_branch_ticket: false, status: "Backlog", summary: "Currency on invoices", worktrees: [], pr: null, waits_on: [], stray: false },
  ],
  steps: 4, done: 1, open: ["LED-43", "LED-44", "LED-45"], branch_open: true, warnings: [], herdr_why: "",
};

export const DEMO_DOC = (local: boolean) => ({
  version: 1,
  at: Math.floor(Date.now() / 1000),
  remote_read: !local,
  herdr: { read: true, why: "" },
  rows: DEMO_ROWS,
  review_requests: [{ repo: "acme-web", number: 93, title: "Lazy-load the avatar images", author: { login: "sam" }, url: "https://github.com/demo/pr/93", isDraft: false }],
  my_prs: [{ repo: "ledger", number: 14, title: "LED-35: fx rate cache", url: "https://github.com/demo/pr/14", review: "none yet", isDraft: false, failing: true }],
});

export const DEMO_POLICY = [
  "REPO       FROM              SCOPE     TRACKER             DEFAULT  DIRECTPUSH  AUTOREVIEW  TICKETSFOLDER",
  "acme-api   repos.local.json  work      github:demo/acme-api ticket   false       false       -",
  "acme-web   repos.local.json  work      github:demo/acme-web quick    false       true        -",
  "ledger     repos.local.json  work      jira:LED            ticket   false       false       -",
  "dotfiles   repos.local.json  personal  none                quick    true        false       -",
  "",
  "Worktree setup: built-in",
  "REPO  SETTING  VALUE  FROM",
  "acme-api  copy  .env  built-in",
].join("\n");

export const DEMO_PANES = [
  { pane_id: "w1:p1", terminal_id: "t1", workspace_id: "w1", tab_id: "w1:t1", focused: true, agent: "claude", agent_status: "working", terminal_title_stripped: "Rate limiting the export endpoint", cwd: "/dev/acme-api/GH-142-RateLimiter" },
  { pane_id: "w2:p1", terminal_id: "t2", workspace_id: "w2", tab_id: "w2:t1", focused: false, agent: "claude", agent_status: "blocked", terminal_title_stripped: "Retry failed export jobs", cwd: "/dev/acme-api/GH-139-RetryJobs" },
  { pane_id: "w3:p1", terminal_id: "t3", workspace_id: "w3", tab_id: "w3:t1", focused: false, agent_status: "unknown", cwd: "/home/me/dev" },
];
export const DEMO_WORKSPACES = [
  { workspace_id: "w1", number: 1, label: "GH-142-RateLimiter (acme-api)", focused: true, pane_count: 1, tab_count: 1, active_tab_id: "w1:t1", agent_status: "working" },
  { workspace_id: "w2", number: 2, label: "GH-139-RetryJobs (acme-api)", focused: false, pane_count: 1, tab_count: 1, active_tab_id: "w2:t1", agent_status: "blocked" },
  { workspace_id: "w3", number: 3, label: "Launcher", focused: false, pane_count: 1, tab_count: 1, active_tab_id: "w3:t1", agent_status: "unknown" },
];

/**
 * Each grove's `grove` object (grove info --json's) in the two-grove setup. The one-grove
 * runs send none, as an older grove does. The first has everything; the second has no Jira
 * login, so no epics, and only GitHub-tracked repos.
 */
const feature = (available: boolean, why = "") => ({ available, why });
export const DEMO_SELF = {
  version: 1, name: "Desk", environment: "windows", host: "DEMO-PC", grove_version: "1.0.0+demo", contracts: { board: 1, epic: 1, info: 1, handoff: 1 },
  features: {
    trackers: ["github", "jira", "none"], epics: feature(true), herdr: feature(true), tasks: feature(true), serve: feature(true), handoff: feature(true),
    // Two plugins its pack declares: one installed, one not (grove plugin contract 1).
    plugins: [
      { id: "rooms", name: "Rooms", command: ["grove-rooms"], contract: 1, available: true, why: "" },
      { id: "pager", name: "Pager", command: ["grove-pager"], contract: 1, available: false, why: "grove-pager isn't on PATH" },
    ],
  },
};
/** `grove-rooms grove-plugin status --json`: a badge and a link on one Desk worktree, a panel, three actions. */
export const DEMO_ROOMS = {
  rows: { "acme-api/GH-142-RateLimiter": { badges: [{ text: "2 unread", tone: "attention" }], links: [{ label: "Open room", url: "https://rooms.example.test/acme-api/GH-142" }] } },
  panel: { title: "Rooms", items: [{ title: "acme-api team", subtitle: "3 agents", url: "https://rooms.example.test/acme-api", actions: ["leave"] }] },
  actions: [
    { id: "post", label: "Post to its room", scope: "row", args: [{ name: "message", label: "Message", type: "string", required: true }] },
    { id: "leave", label: "Leave the room", scope: "panel", confirm: "Leave acme-api team?" },
    { id: "invite", label: "Invite someone", scope: "global", args: [{ name: "role", label: "Role", type: "enum", options: ["reader", "writer"], required: true }] },
  ],
};
/** A fake Rooms plugin: answers status, records every action and answers it. */
export function demoRooms(calls: string[][]) {
  return async (argv: string[]) => {
    if (argv.includes("status")) return JSON.stringify(DEMO_ROOMS);
    calls.push(argv);
    if (argv.includes("leave")) throw Object.assign(new Error("exit 1"), { stdout: JSON.stringify({ error: "not_member", message: "You aren't in acme-api team." }) });
    return JSON.stringify({ ok: true, message: "Posted.", url: "https://rooms.example.test/acme-api/GH-142#last" });
  };
}
export const DEMO_SELF_B = {
  ...DEMO_SELF, name: "Box", environment: "wsl",
  features: { trackers: ["github"], epics: feature(false, "no JIRA_EMAIL / JIRA_API_TOKEN"), herdr: feature(true), tasks: feature(false, "no repo here has a task"), serve: feature(false, "no repo here has a serve task"), handoff: feature(true) },
};

/**
 * A second grove on the same machine (like WSL beside Windows): acme-web again, at Linux
 * paths, with its own herdr whose "w1" is not the first grove's "w1". It has a branch that
 * says it is an epic's, but no epics: its chip and plan don't show.
 */
const linuxRow = (o: any) => row({ ...o, id: `${o.repo}\0/home/me/dev/${o.repo}/${o.folder}`, path: `/home/me/dev/${o.repo}/${o.folder}` });
export const DEMO_DOC_B = (local: boolean) => ({
  ...DEMO_DOC(local),
  grove: DEMO_SELF_B,
  rows: [
    linuxRow({ repo: "acme-web", folder: "quick-LinuxBuild", kind: "quick", summary: "Build on Linux too", state: "active", agent: "working", agent_top: "working", workspace: "w1" }),
    linuxRow({ repo: "acme-web", folder: "quick-OldScript", kind: "quick", summary: "Drop the old build script", state: "done", pr: pr(97, { state: "MERGED" }) }),
    linuxRow({ repo: "acme-web", folder: "WEB-7-Redesign", ticket: "WEB-7", tracker: "jira", tracker_repo: "", summary: "Redesign: the integration branch", epic: "WEB-6", epic_branch: true, base: "main" }),
  ],
  review_requests: [],
  my_prs: [],
});
/** Box's own herdr: its "w1" is a different workspace from the Desk herdr's "w1". */
export const DEMO_PANES_B = [
  { pane_id: "w1:p1", terminal_id: "b1", workspace_id: "w1", tab_id: "w1:t1", focused: true, agent: "claude", agent_status: "working", terminal_title_stripped: "Building on Linux", cwd: "/home/me/dev/acme-web/quick-LinuxBuild" },
  { pane_id: "w2:p1", terminal_id: "b2", workspace_id: "w2", tab_id: "w2:t1", focused: false, agent_status: "unknown", cwd: "/home/me/dev" },
];
export const DEMO_WORKSPACES_B = [
  { workspace_id: "w1", number: 1, label: "quick-LinuxBuild (acme-web)", focused: true, pane_count: 1, tab_count: 1, active_tab_id: "w1:t1", agent_status: "working" },
  { workspace_id: "w2", number: 2, label: "Linux launcher", focused: false, pane_count: 1, tab_count: 1, active_tab_id: "w2:t1", agent_status: "unknown" },
];
export const DEMO_POLICY_B = DEMO_POLICY.split("\n").filter((l) => !/^(acme-api|ledger|dotfiles)\s/.test(l)).join("\n");

/** Two fake groves for one bridge: the demo grove as "desk", the one above as "box". */
export function demoGroves(calls: Record<string, { args: string[]; env?: Record<string, string> }[]>) {
  return (spec: { id: string }): RunGrove => {
    if (spec.id !== "box") {
      // The demo grove, this time saying who it is and what it can do.
      const run = demoGrove((calls[spec.id] ??= []));
      return async (args, opts) => (args[0] === "board" ? JSON.stringify({ grove: DEMO_SELF, ...JSON.parse(await run(args, opts)) }) : run(args, opts));
    }
    return async (args, opts) => {
      if (args[0] === "board") return JSON.stringify(DEMO_DOC_B(args.includes("--local")));
      if (args[0] === "policy" && args.length === 1) return DEMO_POLICY_B;
      (calls.box ??= []).push({ args, env: opts?.env });
      return args[0] === "new-quick" ? `Started ${args[2]}. Worktree ready.\n` : "done\n";
    };
  };
}

/** A fake grove that answers the reads and records every other call. */
export function demoGrove(calls: { args: string[]; env?: Record<string, string> }[]): RunGrove {
  return async (args, opts) => {
    if (args[0] === "board") return JSON.stringify(DEMO_DOC(args.includes("--local")));
    if (args[0] === "policy" && args.length === 1) return DEMO_POLICY;
    if (args[0] === "epic" && args.includes("--json")) return JSON.stringify(DEMO_EPIC);
    calls.push({ args, env: opts?.env });
    // grove's own refusals, which it lifts with --anyway.
    const refuse = (stderr: string) => {
      throw Object.assign(new Error("grove exited 1"), { stderr, stdout: "" });
    };
    if (args[0] === "epic" && !args.includes("--anyway")) {
      if (args.includes("--start") && args.includes("LED-44")) refuse("LED-44 waits on LED-43 (In Review): not Done yet. Start it all the same with --anyway.\n");
      if (args.includes("--merge")) refuse("#16 is not approved yet: merge it anyway with --anyway.\n");
    }
    if (args[0] === "epic" && args.includes("--start")) return `Started ${args[args.indexOf("--start") + 1]}: its agent has the step's brief.\n`;
    // grove handoff --json: refused for a worktree with unpushed commits (printed as JSON, exit 1), else the command for the other machine.
    if (args[0] === "handoff") {
      const [, repo, folder] = args;
      if (folder.startsWith("GH-142")) {
        const why = `${folder} has 1 commit(s) not on origin, which the other machine would not get. Push them first: git push`;
        throw Object.assign(new Error("grove exited 1"), { stdout: JSON.stringify({ version: 1, ok: false, why }) + "\n", stderr: `✗ ${why}\n` });
      }
      const note = (args.find((a) => a.startsWith("--note=")) ?? "").slice("--note=".length);
      const command = ["grove", "new-quick", repo, folder.replace(/^quick-/, ""), "--from-branch", ...(note ? ["--note", note] : [])];
      return JSON.stringify({ version: 1, ok: true, repo, folder, branch: folder, base: "main", head: "abcdef0123456789abcdef0123456789abcdef01", subject: "Footer colours in dark mode", behind: 0, note, command }) + "\n";
    }
    if (args[0] === "new-quick" || args[0] === "new-ticket") return `Started ${args[2]}. Worktree ready.\n`;
    return "done\n";
  };
}

export const demoGh: RunGh = async (args) => {
  if (args[1] === "create") return "https://github.com/demo/acme-api/issues/150\n";
  const repo = args[3];
  const issues: Record<string, any[]> = {
    "demo/acme-api": [
      { number: 147, title: "Document the retry policy", labels: [{ name: "docs" }], url: "https://github.com/demo/acme-api/issues/147", updatedAt: "2026-11-26T10:00:00Z" },
      { number: 145, title: "Export to CSV drops unicode", labels: [{ name: "bug" }], url: "https://github.com/demo/acme-api/issues/145", updatedAt: "2026-11-27T09:00:00Z" },
      { number: 142, title: "Rate limit the export endpoint", labels: [], url: "https://github.com/demo/acme-api/issues/142", updatedAt: "2026-11-25T09:00:00Z" },
    ],
    "demo/acme-web": [{ number: 92, title: "Footer links 404 on the pricing page", labels: [{ name: "bug" }, { name: "web" }], url: "https://github.com/demo/acme-web/issues/92", updatedAt: "2026-11-24T09:00:00Z" }],
  };
  return JSON.stringify(issues[repo] ?? []);
};

export const demoJira = { site: "demo.atlassian.net", email: "me@example.com", token: "x" };
export const demoHttp: Fetch = async () =>
  new Response(
    JSON.stringify({
      issues: [
        { key: "LED-36", fields: { summary: "FX rates: stale cache after midnight", status: { name: "In Progress" }, labels: ["finance"], updated: "2026-11-27T12:00:00Z" } },
        { key: "LED-34", fields: { summary: "Month-end close checklist", status: { name: "To Do" }, labels: [], updated: "2026-11-23T12:00:00Z" } },
        { key: "LED-31", fields: { summary: "Reconcile month-end balances", status: { name: "In Review" }, labels: [], updated: "2026-11-22T12:00:00Z" } },
      ],
    }),
    { status: 200 },
  );

/**
 * Helpers (grove helper) of GH-142-RateLimiter, in tabs of its workspace labelled as grove labels them: one at a
 * permission prompt, one waiting to start, one working. Kept apart from the rows above, which have none.
 */
export const DEMO_HELPERS = [
  { name: "tests", task: "Write the tests for the rate limiter", stage: "waiting_user", merged: false, agent: "claude", pane: "w1:p3" },
  { name: "docs", task: "Document the limits for API users", stage: "queued", merged: false, agent: "claude", pane: "" },
  { name: "bench", task: "Time the endpoint under load", stage: "working", merged: true, agent: "claude", pane: "w1:p4" },
];
const helperTab = (n: number, name: string) => ({ tab_id: `w1:t${n}`, workspace_id: "w1", number: n, label: `helper-GH-142-RateLimiter.${name}`, focused: false, pane_count: 1, agent_status: "idle" });
export const DEMO_HELPER_TABS = [helperTab(3, "tests"), helperTab(4, "bench")];
const helperPane = (n: number, status: string, title: string) => ({ pane_id: `w1:p${n}`, terminal_id: `h${n}`, workspace_id: "w1", tab_id: `w1:t${n}`, focused: false, agent: "claude", agent_status: status, terminal_title_stripped: title, cwd: `/dev/acme-api/helper-GH-142-RateLimiter.${n === 3 ? "tests" : "bench"}` });
export const demoHelperPanes = () => [helperPane(3, "blocked", "Tests for the limiter"), helperPane(4, "working", "Load timing")];
/** What the helper at its prompt has on its screen. */
export const DEMO_HELPER_SCREEN = ["Bash command", "  bun test limiter", "Do you want to proceed?", "❯ 1. Yes", "  2. No, and tell Claude what to do differently (esc)"].join("\n");

/** [run] with those helpers on GH-142's row, as `grove board --json` says it; [now] is read at each board, so a test can change them. */
export function withHelpers(run: RunGrove, now: () => any[] = () => DEMO_HELPERS): RunGrove {
  return async (args, opts) => {
    const out = await run(args, opts);
    if (args[0] !== "board") return out;
    const doc = JSON.parse(out);
    const helpers = now();
    doc.rows = doc.rows.map((r: any) => (r.folder === "GH-142-RateLimiter" && helpers.length ? { ...r, helpers, needs_you: helpers.some((h) => h.stage === "waiting_user") } : r));
    return JSON.stringify(doc);
  };
}

/** Made-up Claude Code transcripts for the task's agent and its two helpers, under [home], so their chats have words. */
export function writeDemoChats(home: string) {
  const chat = (cwd: string, turns: [string, string][]) => {
    const dir = join(home, ".claude", "projects", cwd.replace(/[^A-Za-z0-9]/g, "-"));
    mkdirSync(dir, { recursive: true });
    const lines = turns.map(([role, text], i) => JSON.stringify({ type: role, uuid: `u${i}`, timestamp: new Date(Date.UTC(2026, 0, 1, 9, i)).toISOString(), message: { role, model: "claude-sonnet-5-5", content: role === "user" ? text : [{ type: "text", text }] } }));
    writeFileSync(join(dir, "00000000-0000-4000-8000-000000000000.jsonl"), lines.join("\n") + "\n");
  };
  chat("/dev/acme-api/GH-142-RateLimiter", [["user", "Rate limit the export endpoint."], ["assistant", "I split this up: one helper writes the tests, one the docs, and one times the endpoint."]]);
  chat("/dev/acme-api/helper-GH-142-RateLimiter.tests", [["user", "Write the tests for the rate limiter."], ["assistant", "The tests are written. I need to run them once."]]);
  chat("/dev/acme-api/helper-GH-142-RateLimiter.bench", [["user", "Time the endpoint under load."], ["assistant", "At 200 requests a second the median stays under 40 ms."]]);
}
