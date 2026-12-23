// The one virtual phone's record on disk, and the lock that keeps one agent's command from
// running into another's.
import { existsSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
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
  /** When `up` last proved that the phone has no network but the throwaway bridge's adb. */
  isolatedAt?: number;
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
  // Written whole or not at all: the idle watcher reads this file while a command writes it, and a
  // half-written file would read as "no phone" and make the watcher give up for good.
  const tmp = `${paths(c).state}.${process.pid}.tmp`;
  writeFileSync(tmp, JSON.stringify(s, null, 2));
  renameSync(tmp, paths(c).state);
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

/** Is this pid still the program we saved it for, not an unrelated process that was given the same number since (a reboot, a long gap)? */
export function isOurs(c: Ctx, pid: number | undefined, needle: string): boolean {
  if (!pid || !alive(pid)) return false;
  const cmd = c.cmdline(pid);
  return cmd !== null && cmd.includes(needle);
}

/** SIGTERM to a saved pid, only if its command line still says it is ours (`bridge.ts`, `emu.ts`). True if it was signalled. */
export function stopOurs(c: Ctx, pid: number | undefined, needle: string): boolean {
  if (!pid || pid === process.pid || !isOurs(c, pid, needle)) return false;
  try {
    process.kill(pid, "SIGTERM");
    return true;
  } catch {
    return false;
  }
}

/**
 * One command at a time on the one phone. A second command waits for the first (a tap and a
 * screen take seconds; `up` can take many minutes, for an approval and a download); it is never
 * let in while the owner is alive, however long that is. A lock whose owner is gone (or whose pid
 * now belongs to another program) is taken over, and a lock is only ever removed by its owner.
 */
export async function withLock<T>(c: Ctx, name: string, fn: () => Promise<T>): Promise<T> {
  ensureDirs(c);
  const f = paths(c).lock;
  mkdirSync(dirname(f), { recursive: true });
  const give = c.now() + 60_000;
  const token = `${process.pid}-${Math.random().toString(36).slice(2)}`;
  for (;;) {
    try {
      writeFileSync(f, JSON.stringify({ pid: process.pid, token, name, at: c.now() }), { flag: "wx" });
      break;
    } catch {
      let held: { pid?: number; name?: string } = {};
      try {
        held = JSON.parse(readFileSync(f, "utf8"));
      } catch {}
      if (!isOurs(c, held.pid, "emu.ts")) {
        rmSync(f, { force: true });
        continue;
      }
      if (c.now() > give) throw new EmuError(`another command ("${held.name}", pid ${held.pid}) is still running and holds the phone; try again when it is done. If it is stuck, \`down\` from another shell stops it.`);
      await c.sleep(250);
    }
  }
  try {
    return await fn();
  } finally {
    try {
      if (JSON.parse(readFileSync(f, "utf8")).token === token) rmSync(f, { force: true });
    } catch {}
  }
}
