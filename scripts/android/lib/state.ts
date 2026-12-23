// The one virtual phone's record on disk, and the lock that keeps one agent's command from
// running into another's.
import { existsSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname } from "node:path";
import { mkdirSync } from "node:fs";
import { type Ctx, EmuError, ensureDirs, paths } from "./ctx";
import type { Element } from "./screen";

export interface PhoneState {
  /** The phone's adb address, always 127.0.0.1:<port>: the only device this tool talks to. */
  serial: string;
  adbPort: number;
  container: string;
  startedAt: number;
  lastUsed: number;
  idleMinutes: number;
  /** The package of the app under test, once installed. */
  app?: string;
  bridge?: BridgeState;
  /** The last `screen`, so `tap 3` knows what 3 was. */
  screen?: { at: number; elements: Element[] };
  reaperPid?: number;
}

export interface BridgeState {
  pid: number;
  dir: string;
  /** What the app is given to pair with: https://localhost:<phonePort>, reached through adb reverse. */
  address: string;
  phonePort: number;
  tlsPort: number;
  paired?: boolean;
}

export function readState(c: Ctx): PhoneState | null {
  const f = paths(c).state;
  if (!existsSync(f)) return null;
  try {
    return JSON.parse(readFileSync(f, "utf8")) as PhoneState;
  } catch {
    return null;
  }
}

export function writeState(c: Ctx, s: PhoneState) {
  ensureDirs(c);
  writeFileSync(paths(c).state, JSON.stringify(s, null, 2));
}

export function clearState(c: Ctx) {
  rmSync(paths(c).state, { force: true });
}

export function touch(c: Ctx, patch: Partial<PhoneState> = {}) {
  const s = readState(c);
  if (s) writeState(c, { ...s, ...patch, lastUsed: c.now() });
}

/** Is a process alive? (signal 0 only asks.) */
export function alive(pid: number | undefined): boolean {
  if (!pid) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch (e: any) {
    return e?.code === "EPERM";
  }
}

/**
 * One command at a time on the one phone. A second command waits for the first (a few seconds is
 * a tap and a screen); a lock whose owner died, or that is older than two minutes, is taken over.
 */
export async function withLock<T>(c: Ctx, name: string, fn: () => Promise<T>): Promise<T> {
  ensureDirs(c);
  const f = paths(c).lock;
  mkdirSync(dirname(f), { recursive: true });
  const give = c.now() + 60_000;
  for (;;) {
    try {
      writeFileSync(f, JSON.stringify({ pid: process.pid, name, at: c.now() }), { flag: "wx" });
      break;
    } catch {
      let held: { pid?: number; name?: string; at?: number } = {};
      try {
        held = JSON.parse(readFileSync(f, "utf8"));
      } catch {}
      const stale = !alive(held.pid) || c.now() - (held.at ?? 0) > 120_000;
      if (stale) {
        rmSync(f, { force: true });
        continue;
      }
      if (c.now() > give) throw new EmuError(`another command ("${held.name}", pid ${held.pid}) has held the phone for over a minute. If it is stuck, \`down\` resets everything.`);
      await c.sleep(250);
    }
  }
  try {
    return await fn();
  } finally {
    rmSync(f, { force: true });
  }
}
