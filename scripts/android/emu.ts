#!/usr/bin/env bun
// A virtual Android phone an agent can drive: `bun scripts/android/emu.ts <command>`.
// The whole story, and the safety rules, are in docs/android-emulator.md.
import { accessSync, constants, existsSync, openSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { resolveApk } from "./lib/apk";
import { checkTyped, startBridge } from "./lib/bridge";
import { type Ctx, EmuError, ensureDirs, paths, realExec, settings, sleep } from "./lib/ctx";
import { pairApp } from "./lib/pair";
import { down, phoneOf, reap, status, up } from "./lib/runtime";
import { readState, touch, withLock, writeState, type PhoneState } from "./lib/state";
import { findApp, logs, pressKey, read, resolveTarget, saveShot, settle, show, swipe, tap, typeText, waitFor, type Settled } from "./lib/ui";

const USAGE = `usage: bun scripts/android/emu.ts <command> [args]

  up [--bridge] [--yes]     start the virtual phone (and a throwaway bridge to pair it with)
  status                    is it up, how long, how much memory
  install --edge | --pr <n> | --release <tag> | <file.apk> [--replace] [--no-pair]
  launch [--fresh]          open the app (--fresh: clear its data first)
  screen [--shot [name]] [--all]   what is on screen, with ids; --shot also saves a picture
  tap <id | text | X,Y> [--long]   e.g. tap 3, tap "Add bridge"
  type <text> [--into <id|text>] [--enter] [--clear]
  swipe <up|down|left|right | "x1,y1 x2,y2">
  key <name>                home back enter tab space delete esc menu recents up down left right ...
  back                      the Back button
  wait [text] [--gone] [--timeout S]   until the screen settles, or text appears / leaves
  logs [--lines N] [--all] [--level E]
  reset [--wipe]            clear the app's data (--wipe: shut the phone down and start clean next time)
  pair                      pair the app with the throwaway bridge
  down                      stop everything this tool started

After an action the new screen is printed (--quiet to skip). Everything else goes to stderr.`;

function realCtx(env = process.env): Ctx {
  const root = env.GM_EMU_HOME || join(homedir(), ".cache", "grove-android-emu");
  const here = import.meta.dir;
  return {
    exec: realExec(),
    env,
    root,
    now: () => Date.now(),
    sleep,
    log: (l) => console.error(l),
    host: {
      platform: process.platform,
      arch: process.arch,
      memAvailableMB: () => {
        try {
          const m = /MemAvailable:\s+(\d+) kB/.exec(readFileSync("/proc/meminfo", "utf8"));
          return m ? Math.round(Number(m[1]) / 1024) : 0;
        } catch {
          return 0;
        }
      },
      hasDevice: (p) => {
        try {
          accessSync(p, constants.R_OK | constants.W_OK);
          return true;
        } catch {
          return false;
        }
      },
    },
    cmdline: (pid) => {
      try {
        return readFileSync(`/proc/${pid}/cmdline`, "utf8").replace(/\0/g, " ");
      } catch {
        return null;
      }
    },
    spawnBridge: async (dir, cert, key) => {
      const log = join(dir, "bridge.log");
      const fd = openSync(log, "a");
      const proc = Bun.spawn([process.execPath, join(here, "bridge.ts"), dir, cert, key], { stdout: fd, stderr: fd, stdin: "ignore", env: { PATH: env.PATH ?? "", HOME: join(dir, "home") }, cwd: join(here, "..", "..") });
      proc.unref();
      for (let i = 0; i < 120; i++) {
        const m = /^\{"port":(\d+),"tlsPort":(\d+)\}$/m.exec(existsSync(log) ? readFileSync(log, "utf8") : "");
        if (m) return { pid: proc.pid, port: Number(m[1]), tlsPort: Number(m[2]) };
        if (proc.exitCode !== null) break;
        await sleep(500);
      }
      throw new EmuError(`the throwaway bridge did not start. Its log:\n${existsSync(log) ? readFileSync(log, "utf8").split("\n").slice(-12).join("\n") : "(none)"}`);
    },
    spawnReaper: () => {
      const p = Bun.spawn([process.execPath, join(here, "emu.ts"), "_reap"], { stdout: "ignore", stderr: "ignore", stdin: "ignore", env: process.env as Record<string, string> });
      p.unref();
      return p.pid;
    },
  };
}

export interface Args {
  pos: string[];
  flags: Record<string, string | true>;
}

const VALUE_FLAGS = new Set(["pr", "release", "into", "timeout", "lines", "level", "shot", "ms"]);
// Flags that take a value only when one follows that isn't another flag (--shot [name]).
const OPTIONAL_VALUE = new Set(["shot"]);

export function parseArgs(argv: string[]): Args {
  const pos: string[] = [];
  const flags: Record<string, string | true> = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--") {
      pos.push(...argv.slice(i + 1));
      break;
    }
    if (a.startsWith("--") && a.length > 2) {
      const [k, v] = a.slice(2).split(/=(.*)/s, 2);
      if (v !== undefined) flags[k] = v;
      else if (VALUE_FLAGS.has(k)) {
        const next = argv[i + 1];
        if (next !== undefined && !(OPTIONAL_VALUE.has(k) && next.startsWith("--"))) flags[k] = argv[++i];
        else if (OPTIONAL_VALUE.has(k)) flags[k] = true;
        else throw new EmuError(`--${k} needs a value.`);
      } else flags[k] = true;
    } else pos.push(a);
  }
  return { pos, flags };
}

const out = (s: string) => console.log(s);

async function needPhone(c: Ctx): Promise<{ s: PhoneState; phone: ReturnType<typeof phoneOf> }> {
  const s = readState(c);
  if (!s) throw new EmuError("the phone is not up. Run `up` first.");
  const phone = phoneOf(c, s);
  if ((await phone.state()) !== "device") {
    await phone.connect();
    if ((await phone.state()) !== "device") throw new EmuError("the phone is recorded as up but adb can't reach it. Run `down`, then `up`.");
  }
  return { s, phone };
}

async function afterAction(phone: ReturnType<typeof phoneOf>, line: string, a: Args, t0?: number) {
  const s = await settle(phone);
  out(line + (s.settled ? "" : " (the screen was still changing after 12 s)"));
  if (!a.flags.quiet) out(await show(phone, s));
}

export async function run(c: Ctx, argv: string[]): Promise<number> {
  const [cmd, ...rest] = argv;
  if (!cmd || cmd === "help" || cmd === "--help" || cmd === "-h") {
    out(USAGE);
    return cmd ? 0 : 2;
  }
  const a = parseArgs(rest);
  const app = () => readState(c)?.app;
  switch (cmd) {
    case "up":
      return withLock(c, "up", async () => {
        const r = await up(c, { yes: !!a.flags.yes });
        out(r.already ? `the phone is already up (${r.state.serial})` : `the phone is up in ${r.bootSeconds}s (${r.state.serial}), adb on its own server port ${r.state.adbPort}; it shuts itself down after ${r.state.idleMinutes} minutes unused`);
        if (a.flags.bridge) {
          const phone = phoneOf(c, r.state);
          const b = await startBridge(c, phone);
          out(`throwaway bridge: ${b.address} on the phone (a made-up grove and herdr, its own temp home, no login; the phone trusts only its throwaway certificate)`);
          const st = readState(c)!;
          if (st.app) out(await pairApp(phone, c));
          else out("install the app next (`install --edge`); it is paired with this bridge then.");
        }
        return 0;
      });
    case "down":
      return withLock(c, "down", async () => {
        const did = await down(c);
        out(did.length ? did.join("; ") : "nothing was running");
        return 0;
      });
    case "status": {
      const s = await status(c);
      if (!s.up) {
        out("the phone is down");
        return 0;
      }
      out(`up ${s.uptimeMin} min on ${s.serial}; idle ${s.idleMin} of ${s.idleLimitMin} min; memory ${s.memory ?? "?"}; ${s.isolated ? "no network (checked at start)" : "NETWORK NOT CHECKED"}`);
      if (s.app) out(`app: ${s.app}`);
      if (s.bridge) out(`throwaway bridge: ${s.bridge.address}, ${s.bridge.alive ? "running" : "stopped"}, ${s.bridge.paired ? "paired" : "not paired"}`);
      return 0;
    }
    case "_reap":
      await reap(c);
      return 0;
  }
  // Everything below needs the phone, and runs one command at a time.
  return withLock(c, cmd, async () => {
    const { s, phone } = await needPhone(c);
    touch(c);
    switch (cmd) {
      case "install": {
        const file = a.pos[0];
        const src = { edge: !!a.flags.edge, pr: a.flags.pr ? Number(a.flags.pr) : undefined, release: typeof a.flags.release === "string" ? a.flags.release : undefined, file };
        const r = await resolveApk(c, src);
        c.log(`installing ${r.from}${r.sha ? ` (sha256 ${r.sha.slice(0, 12)}… checked)` : " (a file given by path: no checksum to check)"}`);
        if (a.flags.replace) {
          const old = await findApp(phone);
          if (old) await phone.adb(["uninstall", old]);
        }
        const i = await phone.adb(["install", "-r", "-d", r.apk], { timeoutMs: 180_000 });
        if (i.code !== 0 || !/Success/.test(i.out)) {
          const why = (i.out + i.err).trim();
          throw new EmuError(/UPDATE_INCOMPATIBLE|signatures do not match/.test(why) ? `${why}\nA build signed differently is already installed: run again with --replace (it clears the app's data).` : `install failed: ${why}`);
        }
        const pkg = await findApp(phone);
        touch(c, { app: pkg });
        out(`installed ${pkg ?? "the app"}`);
        if (readState(c)?.bridge && !a.flags["no-pair"]) out(await pairApp(phone, c));
        return 0;
      }
      case "launch": {
        const pkg = app() ?? (await findApp(phone));
        if (!pkg) throw new EmuError("no app is installed yet: `install --edge` first.");
        if (a.flags.fresh) await phone.shell(`pm clear ${pkg}`);
        await phone.shell(`am force-stop ${pkg}; monkey -p ${pkg} -c android.intent.category.LAUNCHER 1`);
        await afterAction(phone, `launched ${pkg}`, a);
        return 0;
      }
      case "screen": {
        const sh = await settle(phone, { all: !!a.flags.all, first: true });
        out(await show(phone, sh));
        if (a.flags.shot) out(`screenshot: ${await saveShot(phone, typeof a.flags.shot === "string" ? a.flags.shot : undefined)}`);
        return 0;
      }
      case "tap": {
        if (!a.pos[0]) throw new EmuError("tap what? An id from `screen`, some of its text, or X,Y.");
        const line = await tap(phone, a.pos[0], { long: !!a.flags.long });
        await afterAction(phone, line, a);
        return 0;
      }
      case "type": {
        checkTyped(c, a.pos.join(" ")); // before anything is tapped
        if (a.flags.into) {
          const into = a.flags.into as string;
          const t = await resolveTarget(phone, into);
          await phone.shell(`input tap ${t.x} ${t.y}`);
          await settle(phone, { first: true });
        }
        const text = a.pos.join(" ");
        await typeText(phone, text, { enter: !!a.flags.enter, clear: !!a.flags.clear });
        await afterAction(phone, `typed ${text.length} character${text.length === 1 ? "" : "s"}${a.flags.enter ? " and Enter" : ""}`, a);
        return 0;
      }
      case "swipe": {
        const line = await swipe(phone, a.pos.join(" "), { ms: a.flags.ms ? Number(a.flags.ms) : undefined });
        await afterAction(phone, line, a);
        return 0;
      }
      case "key":
      case "back": {
        const name = cmd === "back" ? "back" : a.pos[0];
        if (!name) throw new EmuError("key which? (home, back, enter, tab, delete, ...)");
        await pressKey(phone, name);
        await afterAction(phone, `pressed ${name}`, a);
        return 0;
      }
      case "wait": {
        const w = await waitFor(phone, a.pos[0], { gone: !!a.flags.gone, timeoutMs: a.flags.timeout ? Number(a.flags.timeout) * 1000 : undefined });
        if (!w.found) {
          out(`"${a.pos[0]}" ${a.flags.gone ? "was still there" : "did not appear"} after ${(w.ms / 1000).toFixed(0)}s`);
          if (!a.flags.quiet) out(await show(phone, w));
          return 1;
        }
        out(a.pos[0] ? `"${a.pos[0]}" ${a.flags.gone ? "is gone" : "is on the screen"}` : "the screen has settled");
        if (!a.flags.quiet) out(await show(phone, w));
        return 0;
      }
      case "logs":
        out(await logs(phone, app(), { lines: a.flags.lines ? Number(a.flags.lines) : undefined, all: !!a.flags.all, level: a.flags.level as string | undefined }));
        return 0;
      case "reset": {
        if (a.flags.wipe) {
          await down(c);
          out("the phone is down; the next `up` starts from a clean boot");
          return 0;
        }
        const pkg = app() ?? (await findApp(phone));
        if (!pkg) throw new EmuError("no app is installed.");
        await phone.shell(`am force-stop ${pkg}; pm clear ${pkg}`);
        const st = readState(c);
        if (st?.bridge) writeState(c, { ...st, bridge: { ...st.bridge, paired: false }, lastUsed: c.now() });
        out(`cleared ${pkg}'s data${st?.bridge ? " (it is no longer paired: `pair` pairs it again)" : ""}`);
        return 0;
      }
      case "pair":
        out(await pairApp(phone, c));
        return 0;
      default:
        throw new EmuError(`unknown command "${cmd}".\n\n${USAGE}`);
    }
  });
}

if (import.meta.main) {
  const c = realCtx();
  try {
    ensureDirs(c);
    process.exit(await run(c, process.argv.slice(2)));
  } catch (e: any) {
    console.error(e instanceof EmuError ? `error: ${e.message}` : `error: ${e?.stack ?? e}`);
    process.exit(e instanceof EmuError ? e.exit : 1);
  }
}
