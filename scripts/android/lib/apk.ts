// Where the APK to test comes from: CI or a release (the app can't be built on an ARM Linux
// laptop), always checked against the checksum published beside it.
import { createHash } from "node:crypto";
import { existsSync, mkdirSync, readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";
import { type Ctx, EmuError, paths } from "./ctx";

const repo = (c: Ctx) => c.env.GM_EMU_REPO || "bareridge/grove-mobile";
const gh = (c: Ctx, args: string[]) => c.exec(c.env.GM_EMU_GH || "gh", args, { timeoutMs: 600_000 });

export const sha256 = (file: string) => createHash("sha256").update(readFileSync(file)).digest("hex");

/** "<hash>  <name>" (sha256sum's format), or just the hash. */
export function expectedHash(text: string): string | null {
  const m = /^([0-9a-f]{64})\b/i.exec(text.trim());
  return m ? m[1].toLowerCase() : null;
}

function verify(apk: string): string {
  const sum = `${apk}.sha256`;
  if (!existsSync(sum)) throw new EmuError(`${apk} has no .sha256 beside it, so it is not installed: a build without a published checksum can't be checked.`);
  const want = expectedHash(readFileSync(sum, "utf8"));
  const got = sha256(apk);
  if (!want || want !== got) throw new EmuError(`the checksum of ${apk} does not match (${got.slice(0, 12)}… against ${want?.slice(0, 12) ?? "nothing"}…): not installed.`);
  return got;
}

export interface Source {
  edge?: boolean;
  pr?: number;
  release?: string;
  file?: string;
}

export interface Resolved {
  apk: string;
  from: string;
  /** Hex digest, "" for a file given by path (no published checksum to hold it to). */
  sha: string;
}

function apkIn(dir: string): string {
  const found = existsSync(dir) ? readdirSync(dir).filter((f) => f.endsWith(".apk")) : [];
  if (found.length !== 1) throw new EmuError(`expected one .apk in ${dir}, found ${found.length}.`);
  return join(dir, found[0]);
}

export async function resolveApk(c: Ctx, src: Source): Promise<Resolved> {
  const given = [src.edge, src.pr, src.release, src.file].filter((x) => x !== undefined && x !== false).length;
  if (given !== 1) throw new EmuError("say where the APK comes from: --edge, --pr <n>, --release <tag>, or a path to an .apk.");
  if (src.file) {
    if (!existsSync(src.file)) throw new EmuError(`${src.file} does not exist.`);
    return { apk: src.file, from: src.file, sha: "" };
  }
  let tag = src.release;
  if (src.edge) {
    const r = await gh(c, ["release", "list", "-R", repo(c), "--limit", "30", "--json", "tagName,isPrerelease"]);
    if (r.code !== 0) throw new EmuError(`could not list releases (is gh logged in?): ${r.err.trim()}`);
    const edge = (JSON.parse(r.out) as { tagName: string; isPrerelease: boolean }[]).find((x) => x.isPrerelease && /-edge\.\d+$/.test(x.tagName));
    if (!edge) throw new EmuError("no edge release was found.");
    tag = edge.tagName;
  }
  const out = paths(c).apk;
  if (tag) {
    const dir = join(out, tag);
    if (!existsSync(dir) || !readdirSync(dir).some((f) => f.endsWith(".apk"))) {
      mkdirSync(dir, { recursive: true });
      const r = await gh(c, ["release", "download", tag, "-R", repo(c), "-D", dir, "-p", "*.apk", "-p", "*.sha256", "--clobber"]);
      if (r.code !== 0) throw new EmuError(`could not download ${tag}: ${r.err.trim()}`);
    }
    const apk = apkIn(dir);
    return { apk, from: `release ${tag}`, sha: verify(apk) };
  }
  // A pull request: the debug APK its CI run published (artifact "android-debug-apk"), for its latest commit.
  const n = src.pr!;
  const pr = await gh(c, ["pr", "view", String(n), "-R", repo(c), "--json", "headRefName,headRefOid"]);
  if (pr.code !== 0) throw new EmuError(`could not read PR #${n}: ${pr.err.trim()}`);
  const { headRefName, headRefOid } = JSON.parse(pr.out) as { headRefName: string; headRefOid: string };
  const runs = await gh(c, ["run", "list", "-R", repo(c), "--workflow", "Tests", "--branch", headRefName, "--limit", "20", "--json", "databaseId,headSha,status,conclusion"]);
  if (runs.code !== 0) throw new EmuError(`could not list CI runs: ${runs.err.trim()}`);
  const run = (JSON.parse(runs.out) as { databaseId: number; headSha: string; status: string; conclusion: string }[]).find((r) => r.headSha === headRefOid);
  if (!run) throw new EmuError(`CI has no run for PR #${n}'s latest commit (${headRefOid.slice(0, 7)}) yet.`);
  if (run.status !== "completed") throw new EmuError(`CI is still running for PR #${n}'s latest commit; the APK is published when its Android job finishes. Try again in a few minutes.`);
  const dir = join(out, `pr-${n}-${headRefOid.slice(0, 7)}`);
  if (!existsSync(dir) || !readdirSync(dir).some((f) => f.endsWith(".apk"))) {
    mkdirSync(dir, { recursive: true });
    const r = await gh(c, ["run", "download", String(run.databaseId), "-R", repo(c), "-n", "android-debug-apk", "-D", dir]);
    if (r.code !== 0) throw new EmuError(`CI run ${run.databaseId} has no android-debug-apk artifact (${run.conclusion}): ${r.err.trim()}`);
  }
  const apk = apkIn(dir);
  return { apk, from: `PR #${n} at ${headRefOid.slice(0, 7)}`, sha: verify(apk) };
}
