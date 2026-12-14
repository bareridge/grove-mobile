// A tiny Chrome DevTools client and a phone-sized headless Chromium to drive the app.
import { mkdtempSync, readFileSync, rmSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

export interface Browser {
  page: Page;
  close(): void;
}

export class Page {
  private id = 0;
  private pending = new Map<number, (m: any) => void>();
  /** How long a DevTools call may go unanswered (a wedged renderer) before it fails. */
  constructor(private ws: WebSocket, private sendTimeoutMs = 30_000) {
    ws.onmessage = (e) => {
      const m = JSON.parse(String(e.data));
      if (m.id) this.pending.get(m.id)?.(m);
    };
    ws.addEventListener("close", () => {
      for (const settle of [...this.pending.values()]) settle({ error: { message: "DevTools connection closed" } });
    });
  }
  send(method: string, params: any = {}): Promise<any> {
    return new Promise((resolve, reject) => {
      const id = ++this.id;
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`${method}: no answer from Chrome in ${this.sendTimeoutMs}ms`));
      }, this.sendTimeoutMs);
      this.pending.set(id, (m) => {
        clearTimeout(timer);
        this.pending.delete(id);
        m.error ? reject(new Error(`${method}: ${m.error.message}`)) : resolve(m.result);
      });
      this.ws.send(JSON.stringify({ id, method, params }));
    });
  }
  async eval<T = any>(expression: string): Promise<T> {
    const r = await this.send("Runtime.evaluate", { expression, returnByValue: true, awaitPromise: true });
    if (r.exceptionDetails) throw new Error(`eval failed: ${r.exceptionDetails.exception?.description ?? r.exceptionDetails.text} in ${expression.slice(0, 80)}`);
    return r.result.value;
  }
  async goto(url: string) {
    await this.send("Page.navigate", { url });
    await this.waitFor("document.readyState === 'complete'");
  }
  async waitFor(expr: string, ms = 8000) {
    const end = Date.now() + ms;
    let last: any;
    while (Date.now() < end) {
      try {
        last = await this.eval(expr);
        if (last) return last;
      } catch {}
      await Bun.sleep(80);
    }
    throw new Error(`timed out waiting for: ${expr}`);
  }
  text(sel: string) {
    return this.eval<string>(`(document.querySelector(${JSON.stringify(sel)})||{}).innerText||''`);
  }
  /** Clicks the first visible element whose text contains `text` inside `scope`. */
  async clickText(text: string, scope = "body", tag = "button, a, .row, .menu-item, .pick-row") {
    await this.waitFor(`[...document.querySelector(${JSON.stringify(scope)}).querySelectorAll(${JSON.stringify(tag)})].some(e => e.offsetParent && e.innerText.includes(${JSON.stringify(text)}))`);
    await this.eval(`[...document.querySelector(${JSON.stringify(scope)}).querySelectorAll(${JSON.stringify(tag)})].find(e => e.offsetParent && e.innerText.includes(${JSON.stringify(text)})).click()`);
  }
  async click(sel: string) {
    await this.waitFor(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); return e && !e.hidden; })()`);
    await this.eval(`document.querySelector(${JSON.stringify(sel)}).click()`);
  }
  async type(sel: string, value: string) {
    await this.waitFor(`document.querySelector(${JSON.stringify(sel)})`);
    await this.eval(`(() => { const e = document.querySelector(${JSON.stringify(sel)}); e.focus(); e.value = ${JSON.stringify(value)}; e.dispatchEvent(new Event('input', { bubbles: true })); })()`);
  }
  async shot(path: string) {
    await Bun.sleep(250);
    const r = await this.send("Page.captureScreenshot", { format: "png" });
    await Bun.write(path, Buffer.from(r.data, "base64"));
  }
}

function chromePath(): string {
  for (const p of [process.env.CHROME, "/usr/bin/chromium", "/usr/bin/chromium-browser", "/usr/bin/google-chrome", "/usr/bin/google-chrome-stable"]) if (p && existsSync(p)) return p;
  throw new Error("No Chromium found: set CHROME to its path.");
}

export interface LaunchOpts {
  width?: number;
  height?: number;
  /** Command prefix to spawn Chrome (defaults to [chromePath()]). Useful for tests. */
  chromeCmd?: string[];
  /** Max time to wait for DevToolsActivePort per attempt (ms). Default 25_000. */
  startupTimeoutMs?: number;
  /** Max time to wait for the DevTools page target per attempt (ms). Default 10_000. */
  targetTimeoutMs?: number;
  /** Polling interval while waiting for Chrome startup (ms). Default 100. */
  pollMs?: number;
  /** Total launch attempts before failing. Default 3. */
  attempts?: number;
  /** Base directory for Chrome temp user-data-dir (defaults to os.tmpdir()). */
  tmpBase?: string;
  /** Max time a DevTools call may go unanswered (ms). Default 30_000. */
  sendTimeoutMs?: number;
}

function chromeArgs(dir: string): string[] {
  return [
    "--headless=new",
    "--no-sandbox",
    "--disable-gpu",
    "--disable-dev-shm-usage",
    "--disable-background-networking",
    "--no-default-browser-check",
    "--remote-debugging-port=0",
    `--user-data-dir=${dir}`,
    "--no-first-run",
    "--disable-extensions",
    "--disable-sync",
    // Chrome on Linux asks the desktop keyring (Secret Service, over D-Bus) for its cookie
    // key before its first request. Where the keyring never answers (locked, or no one to
    // unlock it, as over SSH), every page load hangs with nothing sent. Keep the key local.
    "--password-store=basic",
    // The same for the macOS keychain, which would ask with a dialog.
    "--use-mock-keychain",
    "about:blank",
  ];
}

function readActivePort(portFile: string): string {
  try {
    const firstLine = readFileSync(portFile, "utf8").split(/\r?\n/)[0]?.trim() ?? "";
    return /^\d+$/.test(firstLine) && Number(firstLine) > 0 ? firstLine : "";
  } catch {
    return "";
  }
}

function drainStderr(stream: ReadableStream<Uint8Array>, maxChars = 8192) {
  const chunks: string[] = [];
  let len = 0;
  const dec = new TextDecoder();
  const done = (async () => {
    const reader = stream.getReader();
    try {
      while (true) {
        const { done: eof, value } = await reader.read();
        if (eof) break;
        const s = dec.decode(value, { stream: true });
        chunks.push(s);
        len += s.length;
        while (len > maxChars && chunks.length > 1) len -= chunks.shift()!.length;
      }
      const tail = dec.decode();
      if (tail) chunks.push(tail);
    } catch {} finally {
      reader.releaseLock();
    }
  })();
  return {
    done,
    text: () => chunks.join("").trim(),
  };
}

function formatLaunchError(reason: string, exitCode: number | null, signalCode: string | null, stderr: string): string {
  const meta: string[] = [];
  if (exitCode !== null) meta.push(`exit code ${exitCode}`);
  if (signalCode) meta.push(`signal ${signalCode}`);
  const header = meta.length ? `${reason} (${meta.join(", ")})` : reason;
  return stderr ? `${header}\nChrome stderr:\n${stderr}` : `${header}\nChrome stderr: <empty>`;
}

// Every Chrome still running, so it ends with this process: a run killed by a timeout or
// Ctrl+C must not leave a headless Chrome behind (each holds 100 MB or more).
const live = new Set<ReturnType<typeof Bun.spawn>>();
let hooked = false;
function killLive() {
  for (const proc of live) {
    try {
      proc.kill("SIGKILL");
    } catch {}
  }
  live.clear();
}
function hookExit() {
  if (hooked) return;
  hooked = true;
  process.on("exit", killLive);
  for (const [sig, code] of [["SIGINT", 130], ["SIGTERM", 143], ["SIGHUP", 129]] as const) {
    process.on(sig, () => {
      killLive();
      process.exit(code);
    });
  }
}

async function cleanupAttempt(proc: ReturnType<typeof Bun.spawn>, dir: string, ws?: WebSocket) {
  try {
    ws?.close();
  } catch {}
  if (proc.exitCode === null) {
    try {
      proc.kill();
    } catch {}
    await Promise.race([proc.exited, Bun.sleep(1000)]);
    if (proc.exitCode === null) {
      try {
        proc.kill("SIGKILL");
      } catch {}
      await Promise.race([proc.exited, Bun.sleep(500)]);
    }
  }
  try {
    rmSync(dir, { recursive: true, force: true, maxRetries: 3, retryDelay: 50 });
  } catch {}
}

async function launchOnce(opts: LaunchOpts, cmd: string[]): Promise<Browser> {
  const startupTimeoutMs = opts.startupTimeoutMs ?? 25_000;
  const targetTimeoutMs = opts.targetTimeoutMs ?? 10_000;
  const pollMs = opts.pollMs ?? 100;
  const dir = mkdtempSync(join(opts.tmpBase ?? tmpdir(), "gm-chrome-"));
  hookExit();
  const proc = Bun.spawn([...cmd, ...chromeArgs(dir)], { stdout: "ignore", stderr: "pipe" });
  live.add(proc);
  proc.exited.then(() => live.delete(proc));
  const stderr = drainStderr(proc.stderr);
  let ws: WebSocket | undefined;
  try {
    const portFile = join(dir, "DevToolsActivePort");
    const portDeadline = Date.now() + startupTimeoutMs;
    let port = "";
    while (true) {
      port = readActivePort(portFile);
      if (port) break;
      if (proc.exitCode !== null) {
        await Promise.race([stderr.done, Bun.sleep(500)]);
        throw new Error(formatLaunchError("Chrome exited before writing DevToolsActivePort", proc.exitCode, proc.signalCode, stderr.text()));
      }
      const remaining = portDeadline - Date.now();
      if (remaining <= 0) {
        throw new Error(formatLaunchError(`Timed out after ${startupTimeoutMs}ms waiting for DevToolsActivePort`, proc.exitCode, proc.signalCode, stderr.text()));
      }
      await Promise.race([proc.exited, Bun.sleep(Math.min(pollMs, remaining))]);
    }

    const targetDeadline = Date.now() + targetTimeoutMs;
    let target: any;
    let lastFetchErr = "";
    while (!target) {
      if (proc.exitCode !== null) {
        await Promise.race([stderr.done, Bun.sleep(500)]);
        throw new Error(formatLaunchError("Chrome exited before DevTools target was ready", proc.exitCode, proc.signalCode, stderr.text()));
      }
      try {
        const res = await fetch(`http://127.0.0.1:${port}/json`);
        if (res.ok) {
          const list = (await res.json()) as any[];
          target = list.find((t: any) => t.type === "page" && t.webSocketDebuggerUrl);
          lastFetchErr = "";
        } else {
          lastFetchErr = `HTTP ${res.status}`;
        }
      } catch (e: any) {
        lastFetchErr = String(e?.message ?? e);
      }
      if (target) break;
      const remaining = targetDeadline - Date.now();
      if (remaining <= 0) {
        const detail = lastFetchErr ? ` (${lastFetchErr})` : "";
        throw new Error(formatLaunchError(`Timed out after ${targetTimeoutMs}ms waiting for DevTools page target${detail}`, proc.exitCode, proc.signalCode, stderr.text()));
      }
      await Promise.race([proc.exited, Bun.sleep(Math.min(pollMs, remaining))]);
    }

    ws = new WebSocket(target.webSocketDebuggerUrl);
    await new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error(formatLaunchError("Timed out connecting to Chrome DevTools WebSocket", proc.exitCode, proc.signalCode, stderr.text()))), targetTimeoutMs);
      ws!.onopen = () => {
        clearTimeout(timer);
        ws!.onerror = null;
        ws!.onclose = null;
        resolve();
      };
      ws!.onerror = () => {
        clearTimeout(timer);
        reject(new Error(formatLaunchError("WebSocket connection to Chrome DevTools failed", proc.exitCode, proc.signalCode, stderr.text())));
      };
      ws!.onclose = (ev) => {
        clearTimeout(timer);
        reject(new Error(formatLaunchError(`WebSocket closed before opening (code ${ev.code})`, proc.exitCode, proc.signalCode, stderr.text())));
      };
    });

    const page = new Page(ws, opts.sendTimeoutMs);
    await page.send("Page.enable");
    await page.send("Emulation.setDeviceMetricsOverride", { width: opts.width ?? 412, height: opts.height ?? 860, deviceScaleFactor: 2, mobile: true });
    await page.send("Emulation.setTouchEmulationEnabled", { enabled: true });
    await page.send("Page.addScriptToEvaluateOnNewDocument", { source: "window.__vib = []; Object.defineProperty(navigator, 'vibrate', { value: (p) => (window.__vib.push(p), true), configurable: true });" });
    return {
      page,
      close() {
        try {
          ws?.close();
        } catch {}
        try {
          proc.kill();
        } catch {}
        const t = setTimeout(() => {
          try {
            rmSync(dir, { recursive: true, force: true, maxRetries: 3, retryDelay: 50 });
          } catch {}
        }, 500);
        t.unref?.();
      },
    };
  } catch (err) {
    await cleanupAttempt(proc, dir, ws);
    throw err;
  }
}

/** Launches headless Chromium sized like a phone, with navigator.vibrate recorded in window.__vib. */
export async function launch(opts: LaunchOpts = {}): Promise<Browser> {
  const cmd = opts.chromeCmd ?? [chromePath()];
  const attempts = Math.max(1, opts.attempts ?? 3);
  let lastErr: unknown;
  for (let attempt = 1; attempt <= attempts; attempt++) {
    try {
      return await launchOnce(opts, cmd);
    } catch (err) {
      lastErr = err;
      if (attempt < attempts) {
        const summary = String((err as any)?.message ?? err).split("\n")[0];
        console.warn(`Chrome launch attempt ${attempt}/${attempts} failed: ${summary}; retrying...`);
      }
    }
  }
  if (attempts > 1) {
    throw new Error(`Failed to launch headless Chrome after ${attempts} attempts: ${(lastErr as any)?.message ?? lastErr}`);
  }
  throw lastErr;
}
