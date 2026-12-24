// Made-up `uiautomator dump` output, in the real shape, and a fake machine (adb, podman, gh, grove,
// openssl) for the emulator tool's tests (scripts/android/). No phone is involved.
import { existsSync, mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import type { Ctx, Exec, ExecOpts, ExecResult } from "../scripts/android/lib/ctx";

const node = (a: Record<string, string>, kids = "") => {
  const def = { text: "", "resource-id": "", class: "android.view.View", package: "com.example.app", "content-desc": "", checkable: "false", checked: "false", clickable: "false", enabled: "true", focusable: "false", focused: "false", scrollable: "false", "long-clickable": "false", password: "false", selected: "false", bounds: "[0,0][0,0]", hint: "" };
  const all = { ...def, ...a };
  const attrs = Object.entries(all).map(([k, v]) => `${k}="${String(v).replace(/&/g, "&amp;").replace(/"/g, "&quot;").replace(/</g, "&lt;")}"`).join(" ");
  return kids ? `<node index="0" ${attrs}>${kids}</node>` : `<node index="0" ${attrs} />`;
};

/** A phone screen: status bar, a title, a tappable row made of two texts, two switches, an empty field, an icon with no text, and one node off screen. */
export const SETTINGS_DUMP = `<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation="0">${node(
  { package: "com.android.systemui", bounds: "[0,0][720,1348]" },
  node({ package: "com.android.systemui", text: "10:14", bounds: "[8,0][80,40]" }) +
    node(
      { bounds: "[0,40][720,1348]" },
      node({ text: "Notifications", bounds: "[40,60][400,120]" }) +
        node({ class: "android.widget.Button", text: "Back", clickable: "true", bounds: "[600,60][700,120]" }) +
        node(
          { clickable: "true", bounds: "[0,160][720,300]" },
          node({ text: "Vault", bounds: "[40,170][300,210]" }) + node({ text: "See, change & add secrets", bounds: "[40,215][600,260]" }),
        ) +
        node({ clickable: "true", checkable: "true", checked: "true", text: "An agent finished", bounds: "[0,320][720,400]" }) +
        node({ clickable: "true", checkable: "true", checked: "false", text: "Quiet: nothing for now", bounds: "[0,410][720,490]" }) +
        node({ class: "android.widget.EditText", clickable: "true", focusable: "true", hint: "", bounds: "[40,520][680,600]" }) +
        node({ class: "android.widget.EditText", clickable: "true", focusable: "true", text: "https://localhost:8443", hint: "Address", bounds: "[40,610][680,690]" }) +
        node({ clickable: "true", bounds: "[600,1200][700,1300]" }) +
        node({ text: "Below the fold", bounds: "[0,1400][720,1400]" }),
    ),
)}</hierarchy>
UI hierchary dumped to: /dev/stdout`;

export interface Call {
  cmd: string;
  args: string[];
  env?: Record<string, string>;
}

/** What the fake machine does, set by a test, and what it saw. */
export interface Fake {
  ctx: Ctx;
  calls: Call[];
  /** The screen adb dumps; a function so a test can change it per tap. */
  dump: () => string;
  /** One screenshot's bytes per call; the last repeats. */
  frames: () => Uint8Array;
  running: boolean;
  hasImage: boolean;
  hasGrove: boolean;
  approve: boolean;
  packages: string[];
  ghReleases: { tagName: string; isPrerelease: boolean }[];
  /** Files `gh` "downloads", by name, written into the -D folder. */
  ghFiles: Record<string, string>;
  clock: { t: number };
  /** The podman networks that exist, by name: internal or not. */
  networks: Map<string, boolean>;
  /** The network the phone's container was started on. */
  ranOn: string | null;
  /** What each probe prints where, by place (container, phone) then probe name; the default is every one blocked. A test sets one to leak. */
  probes: { container: Record<string, string>; phone: Record<string, string> };
  /** The container has a default route (a way out). */
  defaultRoute: boolean;
  /** What a pid's command line reads as; unlisted pids read as another emu.ts, null as unreadable. */
  cmdlines: Map<number, string | null>;
  /** Calls of one program, joined, for matching. */
  said: (cmd: string) => string[];
}

const ok = (out = ""): ExecResult => ({ code: 0, out, err: "" });
const fail = (err: string, code = 1): ExecResult => ({ code, out: "", err });

export function fakeMachine(over: { arch?: string; env?: Record<string, string>; hasDevice?: (p: string) => boolean; mem?: number; platform?: string; missing?: string[] } = {}): Fake {
  const root = mkdtempSync(join(tmpdir(), "gm-emu-test-"));
  const clock = { t: 1_800_000_000_000 };
  const calls: Call[] = [];
  const f = { running: false, hasImage: false, hasGrove: true, approve: true } as Fake;
  f.packages = [];
  f.ghReleases = [];
  f.ghFiles = {};
  f.clock = clock;
  f.networks = new Map();
  f.ranOn = null;
  f.defaultRoute = false;
  f.cmdlines = new Map();
  f.probes = { container: { tailnet: "UNREACHABLE", lan: "UNREACHABLE", public: "UNREACHABLE" }, phone: { tailnet: "TIMEOUT", lan: "TIMEOUT", public: "TIMEOUT" } };
  const probeOut = (who: "container" | "phone") => Object.entries(f.probes[who]).map(([n, r]) => `PROBE ${n} ${r}\n`).join("");
  f.dump = () => SETTINGS_DUMP;
  f.frames = () => new Uint8Array([1, 2, 3]);
  const exec: Exec = async (cmd, args, opts?: ExecOpts) => {
    calls.push({ cmd, args, env: opts?.env });
    const name = cmd.split("/").pop()!;
    if (over.missing?.includes(name)) return fail(`${name}: not found`, 127);
    switch (name) {
      case "podman": {
        const a = args[0] === "--root" ? args.slice(2) : args;
        if (a[0] === "--version") return ok("podman version 6.2.1");
        if (a[0] === "image" && a[1] === "exists") return f.hasImage ? ok() : fail("", 1);
        if (a[0] === "network") {
          if (a[1] === "exists") return f.networks.has(a[2]) ? ok() : fail("", 1);
          if (a[1] === "inspect") return ok(`${f.networks.get(a[2])}\n`);
          if (a[1] === "create") return f.networks.set(a[a.length - 1], a.includes("--internal")), ok();
          if (a[1] === "rm") return f.networks.delete(a[a.length - 1]), ok();
        }
        if (a[0] === "pull") return (f.hasImage = true), ok("pulled");
        if (a[0] === "ps") return ok(f.running ? "grove-emu\n" : "");
        if (a[0] === "stats") return ok("1.2GB / 4.295GB\n");
        if (a[0] === "rm") return (f.running = false), ok();
        if (a[0] === "run" || a[0] === "exec") {
          // Podman, unlike docker, refuses a bind mount whose source folder does not exist.
          const v = a.indexOf("-v");
          const src = v >= 0 ? a[v + 1].replace(/:\/cvd.*$/, "") : null;
          if (a[0] === "run" && src && !existsSync(src)) return fail(`Error: statfs ${src}: no such file or directory`, 125);
        }
        if (a[0] === "run" && a.includes("cvd")) {
          const dir = a[a.indexOf("-v") + 1].replace(/:\/cvd.*$/, ""); // not split(":"): a Windows path has one
          mkdirSync(dir, { recursive: true });
          writeFileSync(join(dir, "boot.img"), "x");
          return ok();
        }
        if (a[0] === "run") {
          f.ranOn = a[a.indexOf("--network") + 1] ?? "default";
          return (f.running = true), ok("deadbeef\n");
        }
        if (a[0] === "exec" && a.includes("ip -4 route")) return ok(f.defaultRoute ? "default via 10.89.0.1 dev eth0\n10.89.0.0/24 dev eth0\n" : "10.89.0.0/24 dev eth0\n");
        if (a[0] === "exec" && a.join(" ").includes("PROBE")) return ok(probeOut("container"));
        if (a[0] === "exec") return ok(a.join(" ").includes("launch_cvd") ? "rc=0\nVIRTUAL_DEVICE_BOOT_COMPLETED\n" : "");
        return ok();
      }
      case "adb": {
        const rest = args[0] === "-s" ? args.slice(2) : args;
        if (rest[0] === "version") return ok("Android Debug Bridge");
        if (rest[0] === "connect") return ok(`connected to ${rest[1]}`);
        if (rest[0] === "disconnect" || rest[0] === "kill-server") return ok();
        if (rest[0] === "devices") return ok("List of devices attached\n127.0.0.1:16520\tdevice\n");
        if (rest[0] === "root") return ok("restarting adbd as root");
        if (rest[0] === "push" || rest[0] === "reverse") return ok();
        if (rest[0] === "install") return ok("Success");
        if (rest[0] === "exec-out" && rest[1] === "uiautomator") return ok(f.dump());
        if (rest[0] === "exec-out" && rest[1] === "screencap") return { code: 0, out: "", err: "", bytes: f.frames() };
        if (rest[0] === "logcat") return ok("01-01 00:00:00.000 I/App: hello\n");
        if (rest[0] === "shell") {
          const sh = rest.slice(1).join(" ");
          if (sh.includes("PROBE")) return ok(probeOut("phone"));
          if (sh.includes("sys.boot_completed")) return ok("1\n");
          if (sh.startsWith("pm list packages")) return ok(f.packages.map((p) => `package:${p}`).join("\n"));
          if (sh.startsWith("wm size")) return ok("Physical size: 720x1348\n");
          if (sh.startsWith("pidof")) return ok("1234\n");
          if (sh.includes("mCurrentFocus")) return ok("  mCurrentFocus=Window{1a u0 com.example.app/com.example.app.Main}\n");
          if (sh.includes("grep -c")) return ok("1\n");
          return ok();
        }
        return ok();
      }
      case "ip":
        return ok("default via 192.168.0.1 dev wlan0 proto dhcp\n");
      case "gh": {
        if (args[0] === "release" && args[1] === "list") return ok(JSON.stringify(f.ghReleases));
        if (args[0] === "release" && args[1] === "download") {
          const dir = args[args.indexOf("-D") + 1];
          mkdirSync(dir, { recursive: true });
          for (const [n, body] of Object.entries(f.ghFiles)) writeFileSync(join(dir, n), body);
          return ok();
        }
        return ok("{}");
      }
      case "grove":
        if (args[0] === "--version") return f.hasGrove ? ok("grove 1") : fail("not found", 127);
        if (args[0] === "approve") return f.approve ? ok("Approved") : fail("denied");
        return ok();
      case "openssl": {
        for (const flag of ["-out", "-keyout"]) {
          const i = args.indexOf(flag);
          if (i >= 0) {
            mkdirSync(dirname(args[i + 1]), { recursive: true });
            writeFileSync(args[i + 1], "pem");
          }
        }
        return args.includes("-subject_hash_old") ? ok("6651c7ff\n") : ok();
      }
    }
    return fail(`unexpected program ${cmd}`, 127);
  };
  f.calls = calls;
  f.said = (cmd) => calls.filter((c) => c.cmd.split("/").pop() === cmd).map((c) => c.args.join(" "));
  f.ctx = {
    exec,
    env: over.env ?? {},
    root,
    now: () => clock.t,
    sleep: async (ms) => void (clock.t += ms),
    log: () => {},
    host: { platform: over.platform ?? "linux", arch: over.arch ?? "arm64", memAvailableMB: () => over.mem ?? 12_000, hasDevice: over.hasDevice ?? (() => true) },
    cmdline: (pid) => (f.cmdlines.has(pid) ? f.cmdlines.get(pid)! : "bun scripts/android/emu.ts"),
    spawnBridge: async () => ({ pid: process.pid, port: 1111, tlsPort: 2222 }),
    spawnReaper: () => undefined,
  };
  return f;
}
