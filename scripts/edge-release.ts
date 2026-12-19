// The edge channel's release logic, for .github/workflows/edge-release.yml: what an edge
// build is called, and which old edge pre-releases to delete. Kept here, not in the
// workflow's shell, so `bun test` checks it and it can be tried without pushing (--dry-run).
//
//   bun scripts/edge-release.ts version                 prints e.g. 0.4.1-edge.3 (next for the base, from the git tags)
//   bun scripts/edge-release.ts prune [--keep 5] [--dry-run]
//
// `version` reads the stable tags from git (the checkout needs them: fetch-depth 0).
// `prune` reads and deletes releases with gh, for the repo gh is pointed at (GH_REPO in CI).
import { execFileSync } from "node:child_process";

/** A stable release's tag: v1.2.3, nothing after it. */
const STABLE = /^v(\d+)\.(\d+)\.(\d+)$/;
/** An edge pre-release's tag: v1.2.3-edge.<run>. The release workflow ignores tags with a hyphen. */
export const EDGE_TAG = /^v\d+\.\d+\.\d+-edge\.\d+$/;
/** How many edge pre-releases stay; older ones are deleted with their tags. */
export const KEEP = 5;

/**
 * The version name of an edge build: the patch after the newest stable tag, as a pre-release
 * of it, numbered per base version: one more than the highest `v<base>-edge.N` tag already
 * there, or 1 for the first (0.4.0 is out and nothing is on 0.4.1 yet: 0.4.1-edge.1, then
 * 0.4.1-edge.2). Semver sorts these after 0.4.0 and before 0.4.1. The counter starts again
 * when the base moves; it is not Android's version code, which the workflow keeps separately
 * and monotonic. No stable tag yet: 0.0.1-edge.1.
 */
export function edgeVersion(tags: string[]): string {
  const clean = tags.map((t) => t.trim());
  const newest = clean
    .map((t) => STABLE.exec(t))
    .filter((m): m is RegExpExecArray => !!m)
    .map((m) => [Number(m[1]), Number(m[2]), Number(m[3])])
    .sort((a, b) => b[0] - a[0] || b[1] - a[1] || b[2] - a[2])[0] ?? [0, 0, 0];
  const base = `${newest[0]}.${newest[1]}.${newest[2] + 1}`;
  const prefix = `v${base}-edge.`;
  const last = clean
    .filter((t) => EDGE_TAG.test(t) && t.startsWith(prefix))
    .map((t) => Number(t.slice(prefix.length)))
    .reduce((m, n) => Math.max(m, n), 0);
  return `${base}-edge.${last + 1}`;
}

export interface ReleaseRow {
  tagName: string;
  isPrerelease: boolean;
  createdAt: string;
}

/**
 * The edge pre-releases to delete: every one but the newest `keep`. Only pre-releases with an
 * edge tag are ever picked, so a stable release (or any other pre-release) is never touched.
 */
export function toPrune(releases: ReleaseRow[], keep = KEEP): string[] {
  return releases
    .filter((r) => r.isPrerelease && EDGE_TAG.test(r.tagName))
    .sort((a, b) => Date.parse(b.createdAt) - Date.parse(a.createdAt))
    .slice(Math.max(0, keep))
    .map((r) => r.tagName);
}

const run = (cmd: string, args: string[]) => execFileSync(cmd, args, { encoding: "utf8", stdio: ["ignore", "pipe", "inherit"] });

function main(argv: string[]): void {
  const [cmd, ...rest] = argv;
  const flag = (name: string) => rest.includes(name);
  const value = (name: string) => {
    const i = rest.indexOf(name);
    return i >= 0 ? rest[i + 1] : undefined;
  };
  if (cmd === "version") {
    const tags = run("git", ["tag", "--list", "v*"]).split("\n").filter(Boolean);
    console.log(edgeVersion(tags));
    return;
  }
  if (cmd === "prune") {
    const keep = Number(value("--keep") ?? KEEP);
    if (!Number.isInteger(keep) || keep < 1) throw new Error(`--keep must be at least 1: ${value("--keep")}`);
    const rows: ReleaseRow[] = JSON.parse(run("gh", ["release", "list", "--limit", "200", "--json", "tagName,isPrerelease,createdAt"]));
    const old = toPrune(rows, keep);
    if (!old.length) return void console.log(`Nothing to prune: ${keep} or fewer edge pre-releases.`);
    for (const tag of old) {
      console.log(`${flag("--dry-run") ? "Would delete" : "Deleting"} ${tag}`);
      if (!flag("--dry-run")) run("gh", ["release", "delete", tag, "--cleanup-tag", "--yes"]);
    }
    return;
  }
  console.error("usage: bun scripts/edge-release.ts version | prune [--keep N] [--dry-run]");
  process.exit(2);
}

if (import.meta.main) main(process.argv.slice(2));
