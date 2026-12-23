// The virtual phone itself: Google's Cuttlefish in a rootless podman container, on KVM.
// What was needed on the host: nothing but podman, adb and /dev/kvm (no sudo, no packages, no
// kernel modules). See docs/android-emulator.md for what was found out getting here.
import { existsSync, mkdirSync, rmSync } from "node:fs";
import { join } from "node:path";
import { Phone } from "./adb";
import { type Ctx, EmuError, PINS, ensureDirs, paths, settings } from "./ctx";
import { alive, clearState, isOurs, readState, stopOurs, touch, withLock, writeState, type PhoneState } from "./state";

const CONTAINER = "grove-emu";
/** The phone's own network: `--internal`, so it has no route out of this machine at all (see `checkIsolation`). */
export const NETWORK = "grove-emu-net";

export const pm = (c: Ctx, args: string[], opts: { timeoutMs?: number } = {}) => c.exec(settings(c).podman, ["--root", paths(c).containers, ...args], { timeoutMs: opts.timeoutMs ?? 120_000 });

export const phoneDir = (c: Ctx) => join(paths(c).images, settings(c).phoneBuild);

/** The things that make this host unable to run the phone, said plainly, before anything is downloaded or started. */
export async function preflight(c: Ctx): Promise<void> {
  if (c.host.platform !== "linux") throw new EmuError(`the virtual phone needs Linux with KVM; this is ${c.host.platform}.`, 2);
  if (c.host.arch !== "arm64") throw new EmuError(`this tool fetches the ARM64 phone image (aosp_cf_arm64_only_phone) and this machine is ${c.host.arch}; an x86-64 phone image is not supported yet. Nothing was downloaded.`, 2);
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
    mkdirSync(dir, { recursive: true }); // podman, unlike docker, refuses a mount whose source folder is missing
    const r = await c.exec(settings(c).podman, [
      "--root", paths(c).containers, "run", "--rm", "--entrypoint", "", "-v", `${dir}:/cvd:Z`, "-w", "/cvd", PINS.image,
      "cvd", "fetch", `--default_build=${settings(c).phoneBuild}/aosp_cf_arm64_only_phone-userdebug`, "--target_directory=/cvd",
    ], { timeoutMs: 1_800_000 });
    if (r.code !== 0) throw new EmuError(`fetching the phone image failed (build ${settings(c).phoneBuild} may no longer be on ci.android.com; GM_EMU_PHONE_BUILD picks another):\n${(r.err || r.out).trim().split("\n").slice(-4).join("\n")}`);
  }
}

export const phoneOf = (c: Ctx, s: Pick<PhoneState, "serial" | "adbPort">) => new Phone(c, s.serial, s.adbPort);

/** The phone's network: made `--internal` (no route out of this machine), and checked to still be. */
export async function ensureNetwork(c: Ctx): Promise<void> {
  const has = (await pm(c, ["network", "exists", NETWORK])).code === 0;
  if (has) {
    const internal = (await pm(c, ["network", "inspect", NETWORK, "--format", "{{.Internal}}"])).out.trim();
    if (internal === "true") return;
    await pm(c, ["network", "rm", "-f", NETWORK]); // someone made it without --internal: it would give the phone a way out
  }
  const r = await pm(c, ["network", "create", "--internal", NETWORK]);
  if (r.code !== 0) throw new EmuError(`could not make the phone's isolated network:\n${r.err.trim()}`);
}

/** The names of the probes, and what each stands for. `checkIsolation` wants an answer for every one. */
export const PROBES = ["tailnet", "lan", "public"] as const;
const OPEN = /^(CONNECTED|REFUSED)$/; // something answered: a way out exists (a refusal is an answer too)
const SHUT = /^(UNREACHABLE|TIMEOUT)$/;

/** A shell script that tries one TCP connection to each target and prints `PROBE <name> <RESULT>`. Works in bash (the container) and needs `timeout`. */
const containerProbe = (t: Record<string, string>) =>
  Object.entries(t)
    .map(([name, hp]) => {
      const [h, p] = hp.split(":");
      return `e=$(timeout 4 bash -c 'exec 3<>/dev/tcp/${h}/${p}' 2>&1); r=$?; if [ $r = 0 ]; then x=CONNECTED; elif [ $r = 124 ]; then x=TIMEOUT; elif echo "$e" | grep -qi refused; then x=REFUSED; elif echo "$e" | grep -qi unreachable; then x=UNREACHABLE; else x=OTHER; fi; echo "PROBE ${name} $x"; [ $x = OTHER ] && echo "NOTE ${name} rc=$r $e"`;
    })
    .join("; ");

/** The same from inside the phone, with Android's own `nc` (toybox). */
const guestProbe = (t: Record<string, string>) =>
  Object.entries(t)
    .map(([name, hp]) => {
      const [h, p] = hp.split(":");
      return `e=$(timeout 5 nc -w 3 ${h} ${p} </dev/null 2>&1); r=$?; if [ $r = 0 ]; then x=CONNECTED; elif [ $r = 124 ] || [ $r = 143 ]; then x=TIMEOUT; elif echo "$e" | grep -qi refused; then x=REFUSED; elif echo "$e" | grep -qi unreachable; then x=UNREACHABLE; elif echo "$e" | grep -qiE "timeout|timed out"; then x=TIMEOUT; else x=OTHER; fi; echo "PROBE ${name} $x"; [ $x = OTHER ] && echo "NOTE ${name} rc=$r $e"`;
    })
    .join("; ");

/** Addresses to try: Tailscale's own resolver (reachable only through a tailnet), this machine's gateway (its LAN), and a public one. */
export async function probeTargets(c: Ctx): Promise<Record<(typeof PROBES)[number], string>> {
  const r = await c.exec("ip", ["-4", "route", "show", "default"]);
  const gw = /default via (\d+\.\d+\.\d+\.\d+)/.exec(r.out)?.[1] ?? "192.168.1.1";
  return { tailnet: "100.100.100.100:53", lan: `${gw}:22`, public: "1.1.1.1:443" };
}

/**
 * The phone must have no network but the throwaway bridge's adb. A plain container here reaches the
 * person's real machines (over the tailnet, on the LAN, the internet), as this computer and so with
 * the person's identity; so the phone's container sits on an `--internal` network, and this proves
 * it, from the container and from the guest, on every `up`: a connection to a tailnet address, a
 * LAN address and a public one must fail with "unreachable" or a timeout. Anything that answers
 * (even with a refusal), an unclear result, or a missing answer fails the check, and the caller
 * shuts the phone down.
 */
export async function checkIsolation(c: Ctx, phone: Phone): Promise<void> {
  const targets = await probeTargets(c);
  const route = await pm(c, ["exec", CONTAINER, "sh", "-c", "ip -4 route"]);
  const results: { where: string; name: string; result: string }[] = [];
  const raw: Record<string, string> = {};
  const read = (where: string, out: string) => {
    raw[where] = out;
    for (const name of PROBES) results.push({ where, name, result: new RegExp(`^PROBE ${name} (\\w+)$`, "m").exec(out)?.[1] ?? "NO-ANSWER" });
  };
  read("container", (await pm(c, ["exec", CONTAINER, "bash", "-c", containerProbe(targets)], { timeoutMs: 60_000 })).out);
  read("phone", await phone.shell(guestProbe(targets), 60_000));
  const bad = results.filter((r) => !SHUT.test(r.result));
  const defaultRoute = /^default /m.test(route.out);
  if (bad.length || defaultRoute) {
    const why = [
      ...(defaultRoute ? ["the container has a default route"] : []),
      ...bad.map((r) => `from the ${r.where}, ${r.name} (${targets[r.name as keyof typeof targets]}): ${OPEN.test(r.result) ? `answered (${r.result})` : `not proven blocked (${r.result})`}`),
    ];
    const seen = bad.some((r) => r.result === "OTHER" || r.result === "NO-ANSWER") ? `\n  what the probes printed: ${JSON.stringify(raw).slice(0, 600)}` : "";
    throw new EmuError(`the phone could reach beyond itself, and a phone that can would act as this computer on your tailnet and network, so it was shut down:\n  ${why.join("\n  ")}${seen}`);
  }
}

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
    await down(c); // a record of a phone that is gone: stop what it left (the bridge), then forget it
  }
  await preflight(c);
  await ensureAssets(c, opts);
  ensureDirs(c);
  const t0 = c.now();
  await pm(c, ["rm", "-f", "-t", "5", CONTAINER]); // a leftover of a crash
  const dir = phoneDir(c);
  mkdirSync(dir, { recursive: true });
  await ensureNetwork(c);
  const devices = ["/dev/kvm", "/dev/vhost-net", "/dev/vhost-vsock", "/dev/net/tun"].filter((d) => c.host.hasDevice(d));
  const run = await pm(c, [
    "run", "-d", "--name", CONTAINER, "--network", NETWORK, "--memory", cfg.containerMemory, "--cpus", String(cfg.cpus), "--cap-add", "NET_ADMIN", "--entrypoint", "",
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
    await checkIsolation(c, phone); // throws, and the catch below removes the container, if the phone can reach anything
    state.isolatedAt = c.now();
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
  if (stopOurs(c, s?.bridge?.pid, "bridge.ts")) did.push("stopped the throwaway bridge");
  const ps = await pm(c, ["ps", "-a", "--filter", `name=^${CONTAINER}$`, "--format", "{{.Names}}"]);
  if (ps.out.trim() === CONTAINER) {
    await pm(c, ["exec", CONTAINER, "sh", "-c", "HOME=/cvd cvd stop >/dev/null 2>&1"], { timeoutMs: 45_000 });
    await pm(c, ["rm", "-f", "-t", "10", CONTAINER]);
    did.push("stopped the phone");
  }
  if (s) {
    await phoneOf(c, s).killServer();
    stopOurs(c, s.reaperPid, "emu.ts");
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
      // Under the lock like any command, and looked at again inside it: a command may have used the phone meanwhile.
      try {
        const gone = await withLock(c, "idle shutdown", async () => {
          const t = readState(c);
          if (!t) return true;
          if (c.now() - t.lastUsed <= t.idleMinutes * 60_000) return false;
          c.log(`the phone sat unused for ${t.idleMinutes} minutes: shutting it down`);
          await down(c);
          return true;
        });
        if (gone) return;
      } catch {} // the lock was busy for a minute: someone is using the phone; look again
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
  isolated?: boolean;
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
    isolated: !!s.isolatedAt,
  };
}
