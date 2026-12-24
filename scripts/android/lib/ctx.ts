// What every part shares: how to run a program (replaceable, so tests need no phone), where
// things live, and the versions this tool is pinned to. See docs/android-emulator.md.
import { existsSync, mkdirSync } from "node:fs";
import { join } from "node:path";

export interface ExecResult {
  code: number;
  out: string;
  err: string;
  /** The raw stdout, only when asked for (a screenshot). */
  bytes?: Uint8Array;
}
export interface ExecOpts {
  binary?: boolean;
  env?: Record<string, string>;
  /** Written to the program's stdin, which is closed after it. */
  input?: string;
  timeoutMs?: number;
}
export type Exec = (cmd: string, args: string[], opts?: ExecOpts) => Promise<ExecResult>;

export class EmuError extends Error {
  constructor(
    message: string,
    /** 2 for "this host can't do it", 1 for everything else. */
    readonly exit = 1,
  ) {
    super(message);
  }
}

/** The container image and the phone image this tool was tried with: never "latest". */
export const PINS = {
  /** Google's Cuttlefish host tools (cvd 1.60.2); the manifest list, so each architecture gets its own. */
  image: "us-docker.pkg.dev/android-cuttlefish-artifacts/cuttlefish-orchestration/cuttlefish-orchestration@sha256:d1373680e6c1dcdb5321cee503158e73a0add4f50142bb1deeb253724a501c91",
  imageGB: 1.9,
  /** The ci.android.com build of AOSP's Cuttlefish phone (Android 17, userdebug), tried on ARM64. */
  phoneBuild: "17174557",
  phoneGB: 2.8,
};

export interface Ctx {
  exec: Exec;
  env: Record<string, string | undefined>;
  /** Everything this tool downloads or writes: images, state, shots. Easy to delete. */
  root: string;
  now: () => number;
  sleep: (ms: number) => Promise<void>;
  /** Printed to the person: progress and results go here, never to stdout of a command that prints data. */
  log: (line: string) => void;
  /** Free memory, MB, and the host's facts, read through here so tests can set them. */
  host: { platform: string; arch: string; memAvailableMB: () => number; hasDevice: (path: string) => boolean };
  /** The command line of a process, or null when it can't be read (gone, or no /proc). Used before a saved pid is signalled or trusted. */
  cmdline: (pid: number) => string | null;
  /** Start the throwaway bridge (bridge.ts) and say where it listens; replaced in tests. */
  spawnBridge: (dir: string, cert: string, key: string) => Promise<{ pid: number; port: number; tlsPort: number }>;
  /** Start the watcher that shuts an unused phone down; replaced in tests. */
  spawnReaper: () => number | undefined;
}

export const paths = (c: Ctx) => ({
  root: c.root,
  containers: join(c.root, "containers"),
  images: join(c.root, "images"),
  apk: join(c.root, "apk"),
  shots: join(c.root, "shots"),
  run: join(c.root, "run"),
  state: join(c.root, "run", "state.json"),
  lock: join(c.root, "run", "lock"),
  bridge: join(c.root, "run", "bridge"),
});

export function ensureDirs(c: Ctx) {
  for (const d of Object.values(paths(c))) if (!d.endsWith(".json") && !d.endsWith("lock") && !existsSync(d)) mkdirSync(d, { recursive: true });
}

/** The knobs, all optional (docs/android-emulator.md). */
export const settings = (c: Ctx) => ({
  /** Our own adb server. Never 5037: that one may hold the person's phones. */
  adbPort: Number(c.env.GM_EMU_ADB_PORT) || 5599,
  /** Where the phone's adb is published on this machine. */
  devicePort: Number(c.env.GM_EMU_DEVICE_PORT) || 16520,
  podman: c.env.GM_EMU_PODMAN || "podman",
  adb: c.env.GM_EMU_ADB || "adb",
  grove: c.env.GM_EMU_GROVE || "grove",
  memoryMB: 3072,
  cpus: 4,
  containerMemory: "4g",
  /** Minutes without a command before the phone shuts itself down. */
  idleMinutes: Number(c.env.GM_EMU_IDLE_MINUTES) || 20,
  phoneBuild: c.env.GM_EMU_PHONE_BUILD || PINS.phoneBuild,
});

export const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

export function realExec(): Exec {
  return async (cmd, args, opts = {}) => {
    let proc;
    try {
      proc = Bun.spawn([cmd, ...args], {
        env: { ...process.env, ...opts.env } as Record<string, string>,
        stdin: opts.input === undefined ? "ignore" : new Blob([opts.input]),
        stdout: "pipe",
        stderr: "pipe",
      });
    } catch (e: any) {
      return { code: 127, out: "", err: `${cmd}: ${e?.message ?? e}` };
    }
    const timer = opts.timeoutMs ? setTimeout(() => proc.kill(), opts.timeoutMs) : null;
    const [raw, err] = await Promise.all([new Response(proc.stdout).arrayBuffer(), new Response(proc.stderr).text()]);
    const code = await proc.exited;
    if (timer) clearTimeout(timer);
    const bytes = new Uint8Array(raw);
    return { code, out: opts.binary ? "" : new TextDecoder().decode(bytes), err, ...(opts.binary ? { bytes } : {}) };
  };
}
