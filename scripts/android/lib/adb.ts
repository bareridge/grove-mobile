// Every adb call goes through here, so none can reach a device this tool didn't start:
// its own adb server (never the default port, which may hold the person's phones), and
// `-s <serial>` of its own phone on every command that talks to a device.
import { type Ctx, EmuError, type ExecResult, settings } from "./ctx";

const OWN_SERIAL = /^127\.0\.0\.1:\d{4,5}$/;

export class Phone {
  readonly env: Record<string, string>;
  constructor(
    readonly c: Ctx,
    readonly serial: string,
    readonly adbPort: number,
  ) {
    if (!OWN_SERIAL.test(serial)) throw new EmuError(`refusing to use "${serial}": this tool only talks to its own virtual phone (127.0.0.1:<port>).`);
    if (adbPort === 5037) throw new EmuError("refusing to use adb's default server (port 5037): it may hold real phones. Set GM_EMU_ADB_PORT to a private port.");
    this.env = { ANDROID_ADB_SERVER_PORT: String(adbPort) };
  }

  /** The adb server-level calls (connect, kill-server): no device named, so only these exact ones. */
  private async server(args: string[]): Promise<ExecResult> {
    const verb = args[0];
    if (!["connect", "disconnect", "kill-server", "start-server", "devices"].includes(verb)) throw new EmuError(`adb ${verb} is not a server command`);
    if (verb === "connect" || verb === "disconnect") {
      if (args[1] !== this.serial) throw new EmuError(`refusing to ${verb} ${args[1]}: only ${this.serial}.`);
    }
    return this.c.exec(settings(this.c).adb, args, { env: this.env, timeoutMs: 20_000 });
  }

  async connect(): Promise<boolean> {
    const r = await this.server(["connect", this.serial]);
    return r.code === 0 && /connected/.test(r.out);
  }

  /** Is our phone in `adb devices`, ready? Anything else listed on our server is ignored, and said. */
  async state(): Promise<"device" | "offline" | "absent"> {
    const r = await this.server(["devices"]);
    for (const line of r.out.split("\n").slice(1)) {
      const [id, st] = line.trim().split(/\s+/);
      if (id === this.serial) return st === "device" ? "device" : "offline";
    }
    return "absent";
  }

  async killServer() {
    await this.server(["kill-server"]).catch(() => {});
  }

  /** `adb -s <serial> ...args`. */
  adb(args: string[], opts: { timeoutMs?: number; input?: string } = {}): Promise<ExecResult> {
    return this.c.exec(settings(this.c).adb, ["-s", this.serial, ...args], { env: this.env, timeoutMs: opts.timeoutMs ?? 60_000, input: opts.input });
  }

  async shell(cmd: string, timeoutMs?: number): Promise<string> {
    const r = await this.adb(["shell", cmd], { timeoutMs });
    return r.out;
  }

  /** The phone's `getprop`. */
  async prop(name: string): Promise<string> {
    return (await this.shell(`getprop ${name}`)).trim();
  }

  /** Wait for Android to say it has booted. */
  async waitBooted(limitMs = 180_000): Promise<boolean> {
    const end = this.c.now() + limitMs;
    while (this.c.now() < end) {
      await this.connect().catch(() => {});
      if ((await this.state()) === "device" && (await this.prop("sys.boot_completed")) === "1") return true;
      await this.c.sleep(3000);
    }
    return false;
  }

  /** The UI as uiautomator sees it; retried, since it refuses while the screen is mid-animation. */
  async dump(): Promise<string> {
    let last = "";
    for (let i = 0; i < 4; i++) {
      const r = await this.adb(["exec-out", "uiautomator", "dump", "/dev/stdout"], { timeoutMs: 30_000 });
      const xml = r.out.replace(/UI hierchary dumped to:.*$/s, "");
      if (xml.includes("<hierarchy")) return xml;
      last = (r.err || r.out).trim();
      await this.c.sleep(400);
    }
    throw new EmuError(`could not read the screen: ${last || "uiautomator gave no answer"}`);
  }

  async screenshot(): Promise<Uint8Array> {
    const r = await this.c.exec(settings(this.c).adb, ["-s", this.serial, "exec-out", "screencap", "-p"], { env: this.env, timeoutMs: 30_000, binary: true });
    if (r.code !== 0 || !r.bytes?.length) throw new EmuError(`could not take a screenshot: ${r.err.trim() || "no data"}`);
    return r.bytes;
  }

  /** The window with focus, as "package/Activity" ("" if it can't be told). */
  async focus(): Promise<string> {
    const out = await this.shell("dumpsys window | grep -m1 mCurrentFocus");
    const m = /\{\S+ \S+ ([^\s}]+)\}/.exec(out);
    return m ? m[1] : "";
  }
}
