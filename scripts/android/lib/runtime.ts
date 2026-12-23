// The virtual phone itself: Google's Cuttlefish in a rootless podman container, on KVM.
// What was needed on the host: nothing but podman, adb and /dev/kvm (no sudo, no packages, no
// kernel modules). See docs/android-emulator.md for what was found out getting here.
import { existsSync, rmSync } from "node:fs";
import { join } from "node:path";
import { Phone } from "./adb";
import { type Ctx, EmuError, PINS, ensureDirs, paths, settings } from "./ctx";
import { alive, clearState, readState, touch, writeState, type PhoneState } from "./state";

const CONTAINER = "grove-emu";

export const pm = (c: Ctx, args: string[], opts: { timeoutMs?: number } = {}) => c.exec(settings(c).podman, ["--root", paths(c).containers, ...args], { timeoutMs: opts.timeoutMs ?? 120_000 });

export const phoneDir = (c: Ctx) => join(paths(c).images, settings(c).phoneBuild);

/** The things that make this host unable to run the phone, said plainly, before anything is downloaded or started. */
export async function preflight(c: Ctx): Promise<void> {
  if (c.host.platform !== "linux") throw new EmuError(`the virtual phone needs Linux with KVM; this is ${c.host.platform}.`, 2);
  if (!c.host.hasDevice("/dev/kvm")) throw new EmuError("there is no usable /dev/kvm: the virtual phone needs hardware virtualization (KVM), and this machine has none, or this user may not open it (`ls -l /dev/kvm`).", 2);
  const p = await c.exec(settings(c).podman, ["--version"]);
  if (p.code !== 0) throw new EmuError("podman was not found. Install podman (rootless is fine, no sudo is used afterwards): the phone runs in a container.", 2);
  const a = await c.exec(settings(c).adb, ["version"]);
  if (a.code !== 0) throw new EmuError("adb was not found. Install Android's platform-tools (the `adb` command).", 2);
  const free = c.host.memAvailableMB();
  if (free < 5000) throw new EmuError(`only ${free} MB of memory is free; the phone needs about 4 GB and the machine some headroom. Free some memory, or wait for other work to finish.`, 2);
}

const gb = (n: number) => `${n.toFixed(1)} GB`;

/** What first use has to download, empty if all is here. */
export async function missingAssets(c: Ctx): Promise<{ what: string; gb: number }[]> {
  const out: { what: string; gb: number }[] = [];
  if ((await pm(c, ["image", "exists", PINS.image])).code !== 0) out.push({ what: `Cuttlefish container image (Google, pinned ${PINS.image.split("@")[1].slice(0, 19)}…)`, gb: PINS.imageGB });
  if (!existsSync(join(phoneDir(c), "boot.img"))) out.push({ what: `Android phone image, ci.android.com build ${settings(c).phoneBuild} (aosp_cf_arm64_only_phone-userdebug)`, gb: PINS.phoneGB });
  return out;
}

/** Downloads what is missing, after saying how big it is, and asking `grove approve` where there is one (else `--yes`). */
export async function ensureAssets(c: Ctx, opts: { yes?: boolean } = {}): Promise<void> {
  const missing = await missingAssets(c);
  if (!missing.length) return;
  const total = missing.reduce((n, m) => n + m.gb, 0);
  const lines = missing.map((m) => `  ${m.what}: about ${gb(m.gb)}`);
  c.log(`First use: downloading about ${gb(total)} into ${c.root} (delete that folder to undo):\n${lines.join("\n")}`);
  if (!opts.yes) {
    const g = await c.exec(settings(c).grove, ["--version"]);
    if (g.code === 0) {
      const ask = await c.exec(settings(c).grove, [
        "approve",
        `Download the virtual Android phone (${gb(total)})`,
        "--detail",
        `${missing.map((m) => `${m.what}: ~${gb(m.gb)}`).join("; ")}. Stored in ${c.root}. From Google (us-docker.pkg.dev, ci.android.com).`,
        "--timeout",
        "30m",
      ]);
      if (ask.code !== 0) throw new EmuError("the download was not approved, so nothing was downloaded.");
    } else {
      throw new EmuError(`this needs a download of about ${gb(total)}. Run again with --yes to allow it.`);
    }
  }
  ensureDirs(c);
  if ((await pm(c, ["image", "exists", PINS.image])).code !== 0) {
    c.log("pulling the container image…");
    const r = await pm(c, ["pull", PINS.image], { timeoutMs: 1_800_000 });
    if (r.code !== 0) throw new EmuError(`pulling the container image failed:\n${r.err.trim().split("\n").slice(-4).join("\n")}`);
  }
  if (!existsSync(join(phoneDir(c), "boot.img"))) {
    c.log("fetching the phone image (about a minute or two)…");
    const dir = phoneDir(c);
    const r = await c.exec(settings(c).podman, [
      "--root", paths(c).containers, "run", "--rm", "--entrypoint", "", "-v", `${dir}:/cvd:Z`, "-w", "/cvd", PINS.image,
      "cvd", "fetch", `--default_build=${settings(c).phoneBuild}/aosp_cf_arm64_only_phone-userdebug`, "--target_directory=/cvd",
    ], { timeoutMs: 1_800_000 });
    if (r.code !== 0) throw new EmuError(`fetching the phone image failed (build ${settings(c).phoneBuild} may no longer be on ci.android.com; GM_EMU_PHONE_BUILD picks another):\n${(r.err || r.out).trim().split("\n").slice(-4).join("\n")}`);
  }
}

export const phoneOf = (c: Ctx, s: Pick<PhoneState, "serial" | "adbPort">) => new Phone(c, s.serial, s.adbPort);

export interface UpResult {
  state: PhoneState;
  already: boolean;
  bootSeconds: number;
}

/** Starts the phone (or says it is already up). One at a time: a second `up` finds the first one's state. */
export async function up(c: Ctx, opts: { yes?: boolean } = {}): Promise<UpResult> {
  const cfg = settings(c);
  const existing = readState(c);
  if (existing) {
    const running = (await pm(c, ["ps", "--filter", `name=^${CONTAINER}$`, "--format", "{{.Names}}"])).out.trim() === CONTAINER;
    if (running) {
      touch(c);
      return { state: existing, already: true, bootSeconds: 0 };
    }
    clearState(c); // a record of a phone that is gone
  }
  await preflight(c);
  await ensureAssets(c, opts);
  ensureDirs(c);
  const t0 = c.now();
  await pm(c, ["rm", "-f", "-t", "5", CONTAINER]); // a leftover of a crash
  const dir = phoneDir(c);
  const devices = ["/dev/kvm", "/dev/vhost-net", "/dev/vhost-vsock", "/dev/net/tun"].filter((d) => c.host.hasDevice(d));
  const run = await pm(c, [
    "run", "-d", "--name", CONTAINER, "--memory", cfg.containerMemory, "--cpus", String(cfg.cpus), "--cap-add", "NET_ADMIN", "--entrypoint", "",
    ...devices.flatMap((d) => ["--device", d]),
    "-p", `127.0.0.1:${cfg.devicePort}:6520`, "-v", `${dir}:/cvd:Z`, "-w", "/cvd", PINS.image, "sleep", "infinity",
  ]);
  if (run.code !== 0) throw new EmuError(`could not start the container:\n${run.err.trim()}`);
  const inside = (sh: string, timeoutMs = 60_000) => pm(c, ["exec", CONTAINER, "sh", "-c", sh], { timeoutMs });
  try {
    // The image's own entrypoint starts a web stack we don't want; the launcher needs only these two.
    await inside("service busybox-syslogd start; service cuttlefish-host-resources start");
    await inside("rm -rf /cvd/cuttlefish /cvd/cuttlefish_runtime* /cvd/cuttlefish_assembly /cvd/launch.log");
    const launch = await inside(
      `HOME=/cvd ./bin/launch_cvd --daemon --memory_mb=${cfg.memoryMB} --cpus=${cfg.cpus} --start_webrtc=false --gpu_mode=guest_swiftshader --report_anonymous_usage_stats=n > /cvd/launch.log 2>&1; echo rc=$?; tail -n 12 /cvd/launch.log`,
      300_000,
    );
    if (!/rc=0/.test(launch.out)) throw new EmuError(`the phone did not start:\n${launch.out.trim().split("\n").slice(-10).join("\n")}`);
    const state: PhoneState = {
      serial: `127.0.0.1:${cfg.devicePort}`,
      adbPort: cfg.adbPort,
      container: CONTAINER,
      startedAt: c.now(),
      lastUsed: c.now(),
      idleMinutes: cfg.idleMinutes,
    };
    const phone = phoneOf(c, state);
    if (!(await phone.waitBooted())) throw new EmuError("the phone started but Android did not finish booting in 3 minutes.");
    // Still, quick and awake: no animations to wait for, no lock screen, screen stays on.
    for (const k of ["window_animation_scale", "transition_animation_scale", "animator_duration_scale"]) await phone.shell(`settings put global ${k} 0`);
    await phone.shell("settings put global stay_on_while_plugged_in 7; input keyevent 224; wm dismiss-keyguard; input keyevent 82");
    writeState(c, state);
    const reaper = c.spawnReaper();
    if (reaper) writeState(c, { ...state, reaperPid: reaper });
    return { state: readState(c)!, already: false, bootSeconds: Math.round((c.now() - t0) / 1000) };
  } catch (e) {
    await pm(c, ["rm", "-f", "-t", "5", CONTAINER]);
    throw e;
  }
}

/** Stops everything this tool started. Safe to run twice, or when nothing is up. */
export async function down(c: Ctx): Promise<string[]> {
  const did: string[] = [];
  const s = readState(c);
  if (s?.bridge?.pid && alive(s.bridge.pid)) {
    try {
      process.kill(s.bridge.pid, "SIGTERM");
      did.push("stopped the throwaway bridge");
    } catch {}
  }
  const ps = await pm(c, ["ps", "-a", "--filter", `name=^${CONTAINER}$`, "--format", "{{.Names}}"]);
  if (ps.out.trim() === CONTAINER) {
    await pm(c, ["exec", CONTAINER, "sh", "-c", "HOME=/cvd cvd stop >/dev/null 2>&1"], { timeoutMs: 45_000 });
    await pm(c, ["rm", "-f", "-t", "10", CONTAINER]);
    did.push("stopped the phone");
  }
  if (s) {
    await phoneOf(c, s).killServer();
    if (s.reaperPid && alive(s.reaperPid) && s.reaperPid !== process.pid) {
      try {
        process.kill(s.reaperPid, "SIGTERM");
      } catch {}
    }
  }
  clearState(c);
  rmSync(paths(c).bridge, { recursive: true, force: true });
  return did;
}

/** The watcher: shuts the phone down once nothing has used it for a while. Returns when the phone is gone. */
export async function reap(c: Ctx, everyMs = 30_000): Promise<void> {
  for (;;) {
    const s = readState(c);
    if (!s) return;
    if (c.now() - s.lastUsed > s.idleMinutes * 60_000) {
      c.log(`the phone sat unused for ${s.idleMinutes} minutes: shutting it down`);
      await down(c);
      return;
    }
    await c.sleep(everyMs);
  }
}

export interface Status {
  up: boolean;
  serial?: string;
  uptimeMin?: number;
  idleMin?: number;
  idleLimitMin?: number;
  app?: string;
  bridge?: { address: string; paired: boolean; alive: boolean };
  memory?: string;
  disk?: string;
}

export async function status(c: Ctx): Promise<Status> {
  const s = readState(c);
  if (!s) return { up: false };
  const running = (await pm(c, ["ps", "--filter", `name=^${CONTAINER}$`, "--format", "{{.Names}}"])).out.trim() === CONTAINER;
  if (!running) return { up: false };
  const st = await pm(c, ["stats", "--no-stream", CONTAINER, "--format", "{{.MemUsage}}"]);
  return {
    up: true,
    serial: s.serial,
    uptimeMin: Math.round((c.now() - s.startedAt) / 60_000),
    idleMin: Math.round((c.now() - s.lastUsed) / 60_000),
    idleLimitMin: s.idleMinutes,
    app: s.app,
    bridge: s.bridge ? { address: s.bridge.address, paired: !!s.bridge.paired, alive: alive(s.bridge.pid) } : undefined,
    memory: st.out.trim() || undefined,
  };
}
