import { afterAll, describe, expect, test } from "bun:test";
import { mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { launch } from "./e2e/cdp";

const root = mkdtempSync(join(tmpdir(), "gm-cdp-test-"));
const fakeChrome = join(root, "fake-chrome.ts");

writeFileSync(
  fakeChrome,
  `
import { readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";

const [mode, stateFile] = process.argv.slice(2);
const flags = process.argv.slice(4);
const dirArg = flags.find((a) => a.startsWith("--user-data-dir="));
const userDataDir = dirArg ? dirArg.slice("--user-data-dir=".length) : "";

if (stateFile) {
  let state: { attempts: number; flags?: string[]; pid?: number } = { attempts: 0 };
  try {
    state = JSON.parse(readFileSync(stateFile, "utf8"));
  } catch {}
  state.attempts += 1;
  state.flags = flags;
  state.pid = process.pid;
  writeFileSync(stateFile, JSON.stringify(state));

  if (mode === "flaky" && state.attempts === 1) {
    console.error("transient startup failure on attempt 1");
    process.exit(42);
  }
}

if (mode === "crash") {
  console.error("Failed to move to new namespace");
  process.exit(17);
}

if (mode === "hang") {
  console.error("waiting forever without writing port file");
  setInterval(() => {}, 10_000);
} else {
  const portFile = join(userDataDir, "DevToolsActivePort");
  if (mode === "delayed-port") {
    // Simulate Chrome creating the file before flushing its contents.
    writeFileSync(portFile, "");
  }
  const server = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch(req, srv) {
      const url = new URL(req.url);
      if (url.pathname === "/json") {
        return Response.json([{ type: "page", webSocketDebuggerUrl: \`ws://127.0.0.1:\${srv.port}/devtools/page/1\` }]);
      }
      if (url.pathname === "/devtools/page/1" && srv.upgrade(req)) return;
      return new Response("not found", { status: 404 });
    },
    websocket: {
      message(ws, raw) {
        const m = JSON.parse(String(raw));
        // "mute" answers the launch's own setup calls, then nothing: a wedged renderer.
        if (mode === "mute" && m.method === "Runtime.evaluate") return;
        ws.send(JSON.stringify({ id: m.id, result: {} }));
      },
    },
  });
  const writePort = () => writeFileSync(portFile, \`\${server.port}\\n/devtools/browser/fake\\n\`);
  if (mode === "delayed-port") {
    setTimeout(writePort, 80);
  } else {
    writePort();
  }
}
`,
);

afterAll(() => {
  rmSync(root, { recursive: true, force: true });
});

function makeTmpBase(name: string): string {
  return mkdtempSync(join(root, `${name}-`));
}

describe("cdp.launch", () => {
  test("fails fast on early Chrome exit, surfaces exit code and stderr, and cleans up temp dir", async () => {
    const tmpBase = makeTmpBase("crash");
    const started = Date.now();
    let err: Error | undefined;
    try {
      await launch({
        chromeCmd: [process.execPath, fakeChrome, "crash", ""],
        startupTimeoutMs: 10_000,
        pollMs: 20,
        attempts: 1,
        tmpBase,
      });
    } catch (e: any) {
      err = e;
    }
    const elapsed = Date.now() - started;
    expect(err).toBeDefined();
    expect(err!.message).toContain("exit code 17");
    expect(err!.message).toContain("Failed to move to new namespace");
    expect(elapsed).toBeLessThan(5_000);
    expect(readdirSync(tmpBase)).toEqual([]);
  });

  test("times out if DevToolsActivePort never appears, surfaces stderr, and cleans up temp dir", async () => {
    const tmpBase = makeTmpBase("hang");
    let err: Error | undefined;
    try {
      await launch({
        chromeCmd: [process.execPath, fakeChrome, "hang", ""],
        startupTimeoutMs: 200,
        pollMs: 20,
        attempts: 1,
        tmpBase,
      });
    } catch (e: any) {
      err = e;
    }
    expect(err).toBeDefined();
    expect(err!.message).toContain("Timed out");
    expect(err!.message).toContain("waiting forever without writing port file");
    expect(readdirSync(tmpBase)).toEqual([]);
  });

  test("waits for non-empty DevToolsActivePort and passes hardened Chrome flags", async () => {
    const tmpBase = makeTmpBase("delayed");
    const stateFile = join(root, "delayed-state.json");
    const browser = await launch({
      chromeCmd: [process.execPath, fakeChrome, "delayed-port", stateFile],
      startupTimeoutMs: 5_000,
      pollMs: 20,
      attempts: 1,
      tmpBase,
    });
    try {
      const state = JSON.parse(readFileSync(stateFile, "utf8")) as { attempts: number; flags: string[] };
      expect(state.attempts).toBe(1);
      expect(state.flags).toContain("--disable-dev-shm-usage");
      expect(state.flags).toContain("--disable-background-networking");
      expect(state.flags).toContain("--no-default-browser-check");
      expect(state.flags).toContain("--headless=new");
      expect(state.flags).toContain("--remote-debugging-port=0");
      // Without it, a desktop keyring that never answers hangs every page load.
      expect(state.flags).toContain("--password-store=basic");
    } finally {
      browser.close();
    }
  });

  test("retries transient launch failures and cleans up failed attempt dirs", async () => {
    const tmpBase = makeTmpBase("flaky");
    const stateFile = join(root, "flaky-state.json");
    const browser = await launch({
      chromeCmd: [process.execPath, fakeChrome, "flaky", stateFile],
      startupTimeoutMs: 5_000,
      pollMs: 20,
      attempts: 3,
      tmpBase,
    });
    try {
      const state = JSON.parse(readFileSync(stateFile, "utf8")) as { attempts: number };
      expect(state.attempts).toBe(2);
      // Attempt 1's dir should have been removed; only attempt 2's dir remains while open.
      expect(readdirSync(tmpBase).length).toBe(1);
    } finally {
      browser.close();
    }
  });

  test("a DevTools call Chrome never answers fails instead of hanging", async () => {
    const tmpBase = makeTmpBase("mute");
    const browser = await launch({
      chromeCmd: [process.execPath, fakeChrome, "mute", ""],
      startupTimeoutMs: 5_000,
      pollMs: 20,
      attempts: 1,
      sendTimeoutMs: 200,
      tmpBase,
    });
    try {
      const started = Date.now();
      let err: Error | undefined;
      try {
        await browser.page.eval("1 + 1");
      } catch (e: any) {
        err = e;
      }
      expect(err?.message).toContain("Runtime.evaluate: no answer from Chrome in 200ms");
      expect(Date.now() - started).toBeLessThan(2_000);
    } finally {
      browser.close();
    }
  });

  test("Chrome ends with the run when the run is killed", async () => {
    const tmpBase = makeTmpBase("killed");
    const stateFile = join(root, "killed-state.json");
    const runner = join(root, "runner.ts");
    writeFileSync(
      runner,
      `import { launch } from ${JSON.stringify(join(import.meta.dir, "e2e", "cdp.ts"))};
await launch({ chromeCmd: [process.execPath, ${JSON.stringify(fakeChrome)}, "ok", ${JSON.stringify(stateFile)}], pollMs: 20, attempts: 1, tmpBase: ${JSON.stringify(tmpBase)} });
console.log("launched");
setInterval(() => {}, 10_000);
`,
    );
    const run = Bun.spawn([process.execPath, runner], { stdout: "pipe", stderr: "inherit" });
    const reader = run.stdout.getReader();
    const { value } = await reader.read();
    expect(new TextDecoder().decode(value)).toContain("launched");
    const { pid } = JSON.parse(readFileSync(stateFile, "utf8")) as { pid: number };
    const alive = () => {
      try {
        process.kill(pid, 0);
        return true;
      } catch {
        return false;
      }
    };
    expect(alive()).toBe(true);
    run.kill("SIGTERM");
    expect(await run.exited).toBe(143);
    const end = Date.now() + 3_000;
    while (alive() && Date.now() < end) await Bun.sleep(50);
    expect(alive()).toBe(false);
  });
});
