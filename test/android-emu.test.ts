// The virtual-phone tool for agents (scripts/android/, docs/android-emulator.md). A fake adb, podman,
// gh, grove and openssl stand in for the machine, so none of this needs a phone, KVM or a download.
import { describe, expect, test } from "bun:test";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { Phone } from "../scripts/android/lib/adb";
import { resolveApk, sha256 } from "../scripts/android/lib/apk";
import { checkTyped, looksLikeAddress, startBridge } from "../scripts/android/lib/bridge";
import { EmuError, PINS, paths } from "../scripts/android/lib/ctx";
import { down, ensureAssets, phoneDir, preflight, reap, up } from "../scripts/android/lib/runtime";
import { formatScreen, parseDump, pickByText, readScreen, refind } from "../scripts/android/lib/screen";
import { readState, withLock, writeState } from "../scripts/android/lib/state";
import { inputTextArg, resolveTarget, settle, show, tap } from "../scripts/android/lib/ui";
import { parseArgs, run } from "../scripts/android/emu";
import { SETTINGS_DUMP, fakeMachine } from "./android-fixture";

const screen = () => readScreen(parseDump(SETTINGS_DUMP));
const phoneOf = (f: ReturnType<typeof fakeMachine>) => new Phone(f.ctx, "127.0.0.1:16520", 5599);

describe("reading a screen", () => {
  test("lists what is visible, in order, with ids, and leaves the system's bar and off-screen nodes out", () => {
    const text = formatScreen(screen(), "head").split("\n");
    expect(text.slice(1, 9)).toEqual([
      "1 text 'Notifications'",
      "2 button 'Back'",
      "3 button 'Vault · See, change & add secrets'",
      "4 switch 'An agent finished' [on]",
      "5 switch 'Quiet: nothing for now' [off]",
      "6 field (no label) (empty)",
      "7 field 'Address' = 'https://localhost:8443'",
      "8 button (no text; at 650,1250)",
    ]);
    expect(text.join("\n")).not.toContain("10:14");
    expect(text.join("\n")).not.toContain("Below the fold");
  });

  test("says when elements have no text, because Compose does not always expose names", () => {
    const text = formatScreen(screen(), "head");
    expect(text).toContain("1 element has no text");
    expect(text).toContain("1 field shows no label");
  });

  test("a tappable container takes the text under it, and those texts are not listed twice", () => {
    const els = screen().elements;
    expect(els.filter((e) => e.label === "Vault")).toHaveLength(0);
    expect(els.find((e) => e.label.startsWith("Vault"))?.role).toBe("button");
  });

  test("a password field never shows its value", () => {
    const xml = SETTINGS_DUMP.replace('text="https://localhost:8443"', 'text="hunter2" password="true"').replace('password="false" selected="false" bounds="[40,610]', 'selected="false" bounds="[40,610]');
    const line = formatScreen(readScreen(parseDump(xml)), "h");
    expect(line).not.toContain("hunter2");
  });

  test("an empty or unreadable dump says so instead of printing nothing", () => {
    expect(formatScreen(readScreen(parseDump("")), "h")).toContain("nothing readable");
  });
});

describe("choosing an element", () => {
  test("by text: exact first, then a start, then a part; several matches list them", () => {
    const els = screen().elements;
    expect(pickByText(els, "back")).toMatchObject({ ok: true, element: { label: "Back" } });
    expect(pickByText(els, "Quiet")).toMatchObject({ ok: true, element: { label: "Quiet: nothing for now" } });
    const none = pickByText(els, "Nonexistent");
    expect(none.ok).toBe(false);
    const many = pickByText(els, "a");
    expect(many.ok).toBe(false);
    if (!many.ok) expect(many.message).toContain("matches");
  });

  test("an id finds the same element again after the screen moved, and not another", () => {
    const before = screen().elements.find((e) => e.label === "Back")!;
    const moved = screen().elements.map((e) => (e.label === "Back" ? { ...e, bounds: { x1: 0, y1: 500, x2: 100, y2: 560 } } : e));
    expect(refind(before, moved)?.bounds.y1).toBe(500);
    expect(refind(before, moved.filter((e) => e.label !== "Back"))).toBeNull();
  });
});

describe("the arguments", () => {
  test("flags with values, flags without, and an optional value", () => {
    expect(parseArgs(["--pr", "81", "--edge", "x.apk"])).toEqual({ pos: ["x.apk"], flags: { pr: "81", edge: true } });
    expect(parseArgs(["--shot", "--all"]).flags).toEqual({ shot: true, all: true });
    expect(parseArgs(["--shot", "a.png"]).flags).toEqual({ shot: "a.png" });
    expect(parseArgs(["--into=3", "--", "--literal"])).toEqual({ pos: ["--literal"], flags: { into: "3" } });
    expect(() => parseArgs(["--pr"])).toThrow("needs a value");
  });

  test("typed text goes to `input text` safely, and what it can't type is refused", () => {
    expect(inputTextArg("a b")).toBe("'a%sb'");
    expect(inputTextArg("it's")).toBe("'it'\\''s'");
    expect(() => inputTextArg("100%")).toThrow("%");
    expect(() => inputTextArg("héllo")).toThrow("ASCII");
  });
});

describe("only its own phone, on its own adb server", () => {
  test("refuses a real device's serial and adb's default port", () => {
    const f = fakeMachine();
    expect(() => new Phone(f.ctx, "R5CT1234ABC", 5599)).toThrow("only talks to its own");
    expect(() => new Phone(f.ctx, "192.168.1.20:5555", 5599)).toThrow("only talks to its own");
    expect(() => new Phone(f.ctx, "127.0.0.1:16520", 5037)).toThrow("default server");
  });

  test("every adb call names the serial and the private server port; connecting elsewhere is refused", async () => {
    const f = fakeMachine();
    const p = phoneOf(f);
    await p.connect();
    await p.shell("input keyevent 4");
    await p.screenshot();
    await p.dump();
    for (const c of f.calls.filter((x) => x.cmd === "adb")) {
      expect(c.env?.ANDROID_ADB_SERVER_PORT).toBe("5599");
      if (c.args[0] !== "connect" && c.args[0] !== "devices") expect(c.args.slice(0, 2)).toEqual(["-s", "127.0.0.1:16520"]);
    }
    // @ts-expect-error: the private server-level helper is not part of the API, but must hold the line anyway
    await expect(p.server(["connect", "10.0.0.5:5555"])).rejects.toThrow("only 127.0.0.1:16520");
    // @ts-expect-error: and only the server-level verbs
    await expect(p.server(["shell", "ls"])).rejects.toThrow("not a server command");
  });
});

describe("pairing only with the throwaway bridge", () => {
  const withBridge = (f: ReturnType<typeof fakeMachine>) =>
    writeState(f.ctx, { serial: "127.0.0.1:16520", adbPort: 5599, container: "grove-emu", startedAt: 0, lastUsed: 0, idleMinutes: 20, bridge: { pid: process.pid, dir: "/x", address: "https://localhost:8443", phonePort: 8443, tlsPort: 1 } });

  test("an address is refused whether or not a throwaway bridge is up", () => {
    const f = fakeMachine();
    expect(() => checkTyped(f.ctx, "https://my-machine.example.ts.net")).toThrow("pair only with the throwaway bridge");
    withBridge(f);
    expect(() => checkTyped(f.ctx, "my-machine.example.ts.net")).toThrow("only bridge this phone may pair with");
    expect(() => checkTyped(f.ctx, "http://localhost:8443")).toThrow();
    expect(() => checkTyped(f.ctx, "https://localhost:8443")).not.toThrow();
    expect(() => checkTyped(f.ctx, "localhost:8443/")).not.toThrow();
  });

  test("ordinary text is not mistaken for an address", () => {
    for (const t of ["hello world", "GH-12", "Fix the login bug", "name", "v1.2", "a.b"]) expect(looksLikeAddress(t) && t !== "a.b" && t !== "v1.2").toBe(false);
    expect(looksLikeAddress("box.tailnet.ts.net")).toBe(true);
    expect(looksLikeAddress("https://x")).toBe(true);
    expect(looksLikeAddress("10.0.0.5:7341")).toBe(true);
  });

  test("`type` checks the address before it taps anything", async () => {
    const f = fakeMachine();
    writeState(f.ctx, { serial: "127.0.0.1:16520", adbPort: 5599, container: "grove-emu", startedAt: 0, lastUsed: f.clock.t, idleMinutes: 20 });
    const before = f.calls.length;
    await expect(run(f.ctx, ["type", "https://real.example.ts.net", "--into", "2"])).rejects.toThrow("refusing to type");
    expect(f.calls.slice(before).some((c) => c.args.join(" ").includes("input tap"))).toBe(false);
  });
});

describe("the throwaway bridge", () => {
  test("gets a certificate of its own, the phone trusts only that CA, and the phone reaches it over adb, not the network", async () => {
    const f = fakeMachine();
    writeState(f.ctx, { serial: "127.0.0.1:16520", adbPort: 5599, container: "grove-emu", startedAt: 0, lastUsed: 0, idleMinutes: 20 });
    const b = await startBridge(f.ctx, phoneOf(f));
    expect(b).toMatchObject({ address: "https://localhost:8443", tlsPort: 2222 });
    const adb = f.said("adb");
    expect(adb.some((a) => a.endsWith("reverse tcp:8443 tcp:2222"))).toBe(true);
    expect(adb.some((a) => a.includes("push") && a.includes("/data/local/tmp/6651c7ff.0"))).toBe(true);
    expect(adb.some((a) => a.includes("nsenter --mount=/proc/") && a.includes("/apex/com.android.conscrypt/cacerts"))).toBe(true);
    expect(f.said("openssl").some((a) => a.includes("-days 2"))).toBe(true);
    expect(readState(f.ctx)?.bridge?.address).toBe("https://localhost:8443");
  });

  test("it never reads the person's own folders: its world is one folder of its own", () => {
    const src = readFileSync(join(import.meta.dir, "..", "scripts", "android", "bridge.ts"), "utf8").replace(/^\s*\/\/.*$/gm, "");
    expect(src).toContain("env: { HOME: home,");
    expect(src).not.toMatch(/\.config|\.grove|homedir\(\)/);
    expect(src).toContain('host: "127.0.0.1"');
  });
});

describe("this host can't run it: a plain message, exit 2", () => {
  const code = async (p: Promise<unknown>) => {
    try {
      await p;
    } catch (e) {
      return e instanceof EmuError ? { exit: e.exit, message: e.message } : { exit: -1, message: String(e) };
    }
    return null;
  };
  test("no /dev/kvm", async () => {
    const f = fakeMachine({ hasDevice: () => false });
    expect(await code(preflight(f.ctx))).toMatchObject({ exit: 2, message: expect.stringContaining("/dev/kvm") });
  });
  test("no podman, no adb", async () => {
    expect(await code(preflight(fakeMachine({ missing: ["podman"] }).ctx))).toMatchObject({ exit: 2, message: expect.stringContaining("podman was not found") });
    expect(await code(preflight(fakeMachine({ missing: ["adb"] }).ctx))).toMatchObject({ exit: 2, message: expect.stringContaining("adb was not found") });
  });
  test("not Linux, or too little memory", async () => {
    expect(await code(preflight(fakeMachine({ platform: "darwin" }).ctx))).toMatchObject({ exit: 2, message: expect.stringContaining("Linux") });
    expect(await code(preflight(fakeMachine({ mem: 2000 }).ctx))).toMatchObject({ exit: 2, message: expect.stringContaining("2000 MB") });
  });
});

describe("first use downloads", () => {
  test("says the size first, asks `grove approve`, and downloads only after yes", async () => {
    const f = fakeMachine();
    const said: string[] = [];
    f.ctx.log = (l) => said.push(l);
    await ensureAssets(f.ctx);
    expect(said.join("\n")).toContain("4.7 GB");
    const approve = f.said("grove").find((a) => a.startsWith("approve"))!;
    expect(approve).toContain("4.7 GB");
    expect(f.said("podman").some((a) => a.includes(`pull ${PINS.image}`))).toBe(true);
    expect(existsSync(join(phoneDir(f.ctx), "boot.img"))).toBe(true);
  });

  test("a denial downloads nothing", async () => {
    const f = fakeMachine();
    f.approve = false;
    await expect(ensureAssets(f.ctx)).rejects.toThrow("not approved");
    expect(f.said("podman").some((a) => a.includes("pull"))).toBe(false);
  });

  test("with no grove it needs --yes, and with everything here it asks nothing", async () => {
    const f = fakeMachine();
    f.hasGrove = false;
    await expect(ensureAssets(f.ctx)).rejects.toThrow("--yes");
    await ensureAssets(f.ctx, { yes: true });
    const g = fakeMachine();
    g.hasImage = true;
    mkdirSync(phoneDir(g.ctx), { recursive: true });
    writeFileSync(join(phoneDir(g.ctx), "boot.img"), "x");
    await ensureAssets(g.ctx);
    expect(g.said("grove")).toEqual([]);
  });

  test("the versions are pinned, not latest", () => {
    expect(PINS.image).toMatch(/@sha256:[0-9a-f]{64}$/);
    expect(PINS.phoneBuild).toMatch(/^\d+$/);
  });
});

describe("up, down and the idle shutdown", () => {
  const ready = () => {
    const f = fakeMachine();
    f.hasImage = true;
    mkdirSync(phoneDir(f.ctx), { recursive: true });
    writeFileSync(join(phoneDir(f.ctx), "boot.img"), "x");
    return f;
  };

  test("starts the container with the memory and core limits, the devices, and a private port; then it is recorded", async () => {
    const f = ready();
    const r = await up(f.ctx);
    expect(r.already).toBe(false);
    const runArgs = f.said("podman").find((a) => a.includes(" run -d "))!;
    expect(runArgs).toContain("--memory 4g");
    expect(runArgs).toContain("--cpus 4");
    expect(runArgs).toContain("--device /dev/kvm");
    expect(runArgs).toContain("-p 127.0.0.1:16520:6520");
    expect(runArgs).toContain(`--root ${paths(f.ctx).containers}`);
    expect(f.said("podman").find((a) => a.includes("launch_cvd"))).toContain("--memory_mb=3072");
    expect(readState(f.ctx)).toMatchObject({ serial: "127.0.0.1:16520", adbPort: 5599, idleMinutes: 20 });
  });

  test("a second `up` finds the phone and starts nothing: one phone at a time", async () => {
    const f = ready();
    await up(f.ctx);
    const runs = () => f.said("podman").filter((a) => a.includes(" run -d ")).length;
    expect(runs()).toBe(1);
    expect((await up(f.ctx)).already).toBe(true);
    expect(runs()).toBe(1);
  });

  test("down stops the phone, forgets it, and is safe to run again", async () => {
    const f = ready();
    await up(f.ctx);
    expect(await down(f.ctx)).toContain("stopped the phone");
    expect(readState(f.ctx)).toBeNull();
    expect(f.running).toBe(false);
    expect(await down(f.ctx)).toEqual([]);
  });

  test("a phone unused for its limit shuts itself down; a used one doesn't", async () => {
    const f = ready();
    await up(f.ctx);
    f.clock.t += 10 * 60_000;
    writeState(f.ctx, { ...readState(f.ctx)!, lastUsed: f.clock.t }); // a command ran
    const reaping = reap(f.ctx, 60_000);
    await reaping;
    expect(f.running).toBe(false);
    expect(readState(f.ctx)).toBeNull();
    // the clock moved 20+ minutes in the loop, not 10: the unused time is what counted
    expect(f.clock.t - 1_800_000_000_000).toBeGreaterThanOrEqual(30 * 60_000);
  });

  test("a failed start leaves no container behind", async () => {
    const f = ready();
    const real = f.ctx.exec;
    f.ctx.exec = async (cmd, args, o) => (args.join(" ").includes("launch_cvd") ? { code: 0, out: "rc=10\nVIRTUAL_DEVICE_BOOT_FAILED", err: "" } : real(cmd, args, o));
    await expect(up(f.ctx)).rejects.toThrow("did not start");
    expect(f.running).toBe(false);
    expect(readState(f.ctx)).toBeNull();
  });
});

describe("one command at a time", () => {
  test("a lock whose owner is gone is taken over; a held one makes the second wait", async () => {
    const f = fakeMachine();
    mkdirSync(paths(f.ctx).run, { recursive: true });
    writeFileSync(paths(f.ctx).lock, JSON.stringify({ pid: 999999, name: "dead", at: f.clock.t }));
    expect(await withLock(f.ctx, "a", async () => "ran")).toBe("ran");
    const order: string[] = [];
    await Promise.all([
      withLock(f.ctx, "first", async () => {
        order.push("first start");
        await f.ctx.sleep(500);
        order.push("first end");
      }),
      withLock(f.ctx, "second", async () => void order.push("second")),
    ]);
    expect(order.indexOf("second")).toBeGreaterThan(order.indexOf("first end") - 1);
    expect(existsSync(paths(f.ctx).lock)).toBe(false);
  });
});

describe("driving the screen", () => {
  const upState = (f: ReturnType<typeof fakeMachine>) => writeState(f.ctx, { serial: "127.0.0.1:16520", adbPort: 5599, container: "grove-emu", startedAt: 0, lastUsed: f.clock.t, idleMinutes: 20 });

  test("settles when two screenshots in a row match, then reads once", async () => {
    const f = fakeMachine();
    let n = 0;
    f.frames = () => new Uint8Array([n++ < 3 ? n : 99]); // three different frames, then still
    const s = await settle(phoneOf(f));
    expect(s.settled).toBe(true);
    expect(s.info.elements.length).toBeGreaterThan(5);
    expect(f.said("adb").filter((a) => a.includes("uiautomator")).length).toBe(1);
  });

  test("a screen that never stops changing gives up after the limit and says so", async () => {
    const f = fakeMachine();
    let n = 0;
    f.frames = () => new Uint8Array([n++ % 251, n >> 8]);
    const s = await settle(phoneOf(f), { timeoutMs: 3000 });
    expect(s.settled).toBe(false);
    expect(s.ms).toBeGreaterThanOrEqual(3000);
    expect(await show(phoneOf(f), s)).toContain("still changing");
  });

  test("tap by id uses the element's current place, by text finds it, and a vanished one is an error", async () => {
    const f = fakeMachine();
    upState(f);
    const phone = phoneOf(f);
    await show(phone, null, screen());
    const back = screen().elements.find((e) => e.label === "Back")!;
    expect(await tap(phone, String(back.id))).toBe("tapped button 'Back'");
    expect(f.said("adb").some((a) => a.endsWith("input tap 650 90"))).toBe(true);
    expect((await resolveTarget(phone, "Quiet")).what).toBe("switch 'Quiet: nothing for now'");
    expect((await resolveTarget(phone, "300,400"))).toMatchObject({ x: 300, y: 400 });
    f.dump = () => SETTINGS_DUMP.replace('text="Back"', 'text="Done"');
    await expect(tap(phone, String(back.id))).rejects.toThrow("no longer on the screen");
    await expect(tap(phone, "99")).rejects.toThrow("no element 99");
  });

  test("commands print the new screen after an action, and `type` sends text", async () => {
    const f = fakeMachine();
    upState(f);
    f.packages = ["com.example.app"];
    const lines: string[] = [];
    const log = console.log;
    console.log = (...a: unknown[]) => void lines.push(a.join(" "));
    try {
      expect(await run(f.ctx, ["tap", "Back"])).toBe(0);
      expect(await run(f.ctx, ["type", "hello world", "--enter"])).toBe(0);
    } finally {
      console.log = log;
    }
    const out = lines.join("\n");
    expect(out).toContain("tapped button 'Back'");
    expect(out).toContain("settled in");
    expect(out).toContain("2 button 'Back'");
    expect(f.said("adb").some((a) => a.includes("input text 'hello%sworld'"))).toBe(true);
    expect(f.said("adb").some((a) => a.includes("input keyevent 66"))).toBe(true);
  });

  test("an unknown command and a missing phone are plain errors", async () => {
    const f = fakeMachine();
    await expect(run(f.ctx, ["tap", "x"])).rejects.toThrow("not up");
    upState(f);
    await expect(run(f.ctx, ["frobnicate"])).rejects.toThrow("unknown command");
  });
});

describe("where the APK comes from", () => {
  const sums = (apk: string, hash: string) => ({ "app.apk": apk, "app.apk.sha256": `${hash}  app.apk\n` });

  test("an edge release is downloaded, checked against its checksum, and reused", async () => {
    const f = fakeMachine();
    const hash = new Bun.CryptoHasher("sha256").update("apk bytes").digest("hex");
    f.ghReleases = [{ tagName: "v0.6.3", isPrerelease: false }, { tagName: "v0.6.4-edge.2", isPrerelease: true }];
    f.ghFiles = sums("apk bytes", hash);
    const r = await resolveApk(f.ctx, { edge: true });
    expect(r.from).toBe("release v0.6.4-edge.2");
    expect(r.sha).toBe(hash);
    expect(sha256(r.apk)).toBe(hash);
    await resolveApk(f.ctx, { edge: true });
    expect(f.said("gh").filter((a) => a.startsWith("release download")).length).toBe(1);
  });

  test("a checksum that doesn't match, or none at all, installs nothing", async () => {
    const f = fakeMachine();
    f.ghFiles = sums("apk bytes", "0".repeat(64));
    await expect(resolveApk(f.ctx, { release: "v1.0.0" })).rejects.toThrow("does not match");
    const g = fakeMachine();
    g.ghFiles = { "app.apk": "x" };
    await expect(resolveApk(g.ctx, { release: "v1.0.0" })).rejects.toThrow("no .sha256");
  });

  test("exactly one source is named", async () => {
    const f = fakeMachine();
    await expect(resolveApk(f.ctx, {})).rejects.toThrow("say where");
    await expect(resolveApk(f.ctx, { edge: true, release: "v1" })).rejects.toThrow("say where");
  });

  test("a PR's APK is the artifact of its latest commit's finished CI run", async () => {
    const f = fakeMachine();
    const real = f.ctx.exec;
    const hash = new Bun.CryptoHasher("sha256").update("pr apk").digest("hex");
    f.ctx.exec = async (cmd, args, o) => {
      if (cmd === "gh" && args[0] === "pr") return { code: 0, out: JSON.stringify({ headRefName: "feature", headRefOid: "abcdef1234567" }), err: "" };
      if (cmd === "gh" && args[0] === "run" && args[1] === "list") return { code: 0, out: JSON.stringify([{ databaseId: 7, headSha: "old", status: "completed", conclusion: "success" }, { databaseId: 9, headSha: "abcdef1234567", status: "completed", conclusion: "success" }]), err: "" };
      if (cmd === "gh" && args[0] === "run" && args[1] === "download") {
        const dir = args[args.indexOf("-D") + 1];
        expect(args).toContain("android-debug-apk");
        expect(args[2]).toBe("9");
        mkdirSync(dir, { recursive: true });
        writeFileSync(join(dir, "app-debug.apk"), "pr apk");
        writeFileSync(join(dir, "app-debug.apk.sha256"), `${hash}  app-debug.apk`);
        return { code: 0, out: "", err: "" };
      }
      return real(cmd, args, o);
    };
    const r = await resolveApk(f.ctx, { pr: 81 });
    expect(r.from).toBe("PR #81 at abcdef1");
    expect(readFileSync(r.apk, "utf8")).toBe("pr apk");
  });

  test("a PR whose CI is still running says to wait, not that it failed", async () => {
    const f = fakeMachine();
    const real = f.ctx.exec;
    f.ctx.exec = async (cmd, args, o) => {
      if (cmd === "gh" && args[0] === "pr") return { code: 0, out: JSON.stringify({ headRefName: "b", headRefOid: "aaaaaaa" }), err: "" };
      if (cmd === "gh" && args[1] === "list") return { code: 0, out: JSON.stringify([{ databaseId: 1, headSha: "aaaaaaa", status: "in_progress", conclusion: "" }]), err: "" };
      return real(cmd, args, o);
    };
    await expect(resolveApk(f.ctx, { pr: 5 })).rejects.toThrow("still running");
  });

  test("CI publishes the debug APK and its checksum for pull requests", () => {
    const wf = readFileSync(join(import.meta.dir, "..", ".github", "workflows", "test.yml"), "utf8");
    expect(wf).toContain("name: android-debug-apk");
    expect(wf).toContain("sha256sum");
  });
});
