// Checks grove-mobile's web client and live compatibility against the pinned
// grove-bridge package's Bridge Protocol v1 schema and fixtures.
// Protocol changes are made in bareridge/grove (its bridge); this repo bumps the pin.
import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import Ajv from "ajv/dist/2020";
import { startBridge } from "grove-bridge/bridge/server";
import { mobile } from "grove-bridge/bridge/mobile";
import { startFakeHerdr, type FakeHerdr } from "./fake-herdr";

const root = join(import.meta.dir, "..");
const v1 = join(root, "node_modules", "grove-bridge", "protocol", "v1");
const lf = (text: string) => text.replace(/\r\n?/g, "\n");
const read = (rel: string) => lf(readFileSync(join(root, rel), "utf8"));
const all = (re: RegExp, text: string) => [...text.matchAll(re)].map((m) => m[1]);
const uniq = (xs: string[]) => [...new Set(xs)].sort();

const schema = JSON.parse(readFileSync(join(v1, "bridge-protocol.schema.json"), "utf8"));
const ajv = new Ajv({ allErrors: true, strict: false });
ajv.addSchema(schema);
const validator = (def: string) => {
  const v = ajv.getSchema(`${schema.$id}#/$defs/${def}`);
  if (!v) throw new Error(`no $defs/${def} in the pinned grove-bridge schema`);
  return v;
};
const toBridge = validator("ToBridge");
const fromBridge = validator("FromBridge");
const bridgeInfo = validator("BridgeInfo");
const why = (v: ReturnType<typeof validator>) => ajv.errorsText(v.errors?.slice(0, 5));

const defsOf = (dir: "to" | "from") =>
  Object.keys(schema.$defs)
    .filter((k) => k.startsWith(`${dir}.`))
    .map((k) => k.slice(dir.length + 1))
    .sort();

const fixtures = (kind: string) =>
  readdirSync(join(v1, "fixtures", kind))
    .filter((f) => f.endsWith(".json"))
    .map((f) => ({ name: f.slice(0, -5), msg: JSON.parse(readFileSync(join(v1, "fixtures", kind, f), "utf8")) }));

// The Android tests carry copies of grove's shared test vectors (protocol/v1/vectors), so the phone is checked
// byte for byte against what the bridge's own code makes. A copy that differs, or a vector with no copy, is a failure.
describe("shared test vectors", () => {
  const copies = join(root, "android", "app", "src", "test", "resources", "vectors");
  const names = (dir: string) => readdirSync(dir).filter((f) => f.endsWith(".json")).sort();

  test("the Android copies are the pinned bridge's vectors, byte for byte", () => {
    expect(names(copies)).toEqual(names(join(v1, "vectors")));
    for (const f of names(join(v1, "vectors"))) {
      expect({ f, same: lf(readFileSync(join(copies, f), "utf8")) === lf(readFileSync(join(v1, "vectors", f), "utf8")) }).toEqual({ f, same: true });
    }
  });
});

describe("pinned grove-bridge protocol/v1 contract", () => {
  test("every valid fixture validates and every invalid fixture is refused", () => {
    for (const [dir, v] of [["to", toBridge], ["from", fromBridge]] as const) {
      const valid = fixtures(`valid/${dir}`);
      expect(valid.map((f) => f.name).sort()).toEqual(defsOf(dir));
      for (const f of valid) {
        expect({ f: f.name, ok: v(f.msg), why: why(v) }).toEqual({ f: f.name, ok: true, why: "No errors" });
      }
      const invalid = fixtures(`invalid/${dir}`);
      expect(invalid.length).toBeGreaterThan(3);
      for (const f of invalid) {
        expect({ f: f.name, ok: v(f.msg) }).toEqual({ f: f.name, ok: false });
      }
    }
    for (const f of fixtures("valid/info")) {
      expect({ ok: bridgeInfo(f.msg), why: why(bridgeInfo) }).toEqual({ ok: true, why: "No errors" });
    }
  });
});

describe("web client against pinned Bridge Protocol v1", () => {
  const appJs = read("web/app.js");
  const bridgesJs = read("web/bridges.js");
  const notifyJs = read("web/notify.js");
  const toDefs = defsOf("to");
  const fromDefs = defsOf("from");

  test("every message type the web client sends is defined in ToBridge", () => {
    const sent = uniq([
      ...all(/\bsend\([^)]*\{\s*t:\s*"([^"]+)"/g, appJs),
      ...all(/\brequest\(\{\s*t:\s*"([^"]+)"/g, notifyJs),
    ]);
    expect(sent.length).toBeGreaterThan(10);
    expect(sent.filter((t) => !toDefs.includes(t))).toEqual([]);
  });

  test("every message type the web client handles is defined in FromBridge", () => {
    const handled = uniq([
      ...all(/^\s*case "([^"]+)":/gm, appJs),
      ...all(/^\s*case "([^"]+)":/gm, bridgesJs),
    ]);
    expect(handled.length).toBeGreaterThan(10);
    expect(handled.filter((t) => !fromDefs.includes(t))).toEqual([]);
  });

  test("web/bridges.js accepts every valid FromBridge fixture without throwing", async () => {
    await import(new URL("../web/bridges.js", import.meta.url).href);
    const B = (globalThis as any).GMBridges;
    let ws: any;
    class FakeWS {
      onmessage: ((e: { data: string }) => void) | null = null;
      onclose: (() => void) | null = null;
      constructor(public url: string) {
        ws = this;
      }
      send() {}
      close() {}
    }
    const received: any[] = [];
    const mgr = B.create({
      here: "https://desk.example.ts.net",
      WebSocket: FakeWS,
      storage: { get: () => null, set: () => {} },
      onMessage: (m: any) => received.push(m),
      setTimeout: () => 0,
      clearTimeout: () => {},
    });
    const fromFixtures = fixtures("valid/from");
    // Send `bridge` first so the connection transitions to online, then every other fixture.
    const hello = fromFixtures.find((f) => f.name === "bridge")!;
    ws.onmessage({ data: JSON.stringify(hello.msg) });
    for (const f of fromFixtures) {
      if (f.name === "bridge") continue;
      ws.onmessage({ data: JSON.stringify(f.msg) });
    }
    expect(received.length).toBeGreaterThan(5);
  });
});

describe("pinned grove-bridge with mobile extension", () => {
  let fake: FakeHerdr;
  let bridge: ReturnType<typeof startBridge>;

  beforeAll(async () => {
    fake = await startFakeHerdr();
    bridge = startBridge({
      host: "127.0.0.1",
      port: 0,
      socketPath: fake.socketPath,
      herdrBin: fake.herdrBin,
      webRoot: join(root, "web"),
      allowUsers: [],
      allowLocal: true,
      runGrove: async () => JSON.stringify({ worktrees: [], prs: [], reviews: [] }),
      runGh: async () => "[]",
      extensions: [mobile({ deliveries: {} })],
    });
    await bridge.ready;
  });

  afterAll(() => {
    bridge.stop();
    fake.close();
  });

  test("serves /info with mobile extension, /app-release, web app, and schema-valid WS messages", async () => {
    const base = `http://127.0.0.1:${bridge.server.port}`;

    // /info matches BridgeInfo schema and advertises mobile extension.
    const info = await (await fetch(`${base}/info`)).json();
    expect({ ok: bridgeInfo(info), why: why(bridgeInfo) }).toEqual({ ok: true, why: "No errors" });
    expect(info.extensions).toEqual(["mobile"]);

    // Web app is served from grove-mobile's web/.
    const index = await fetch(`${base}/`);
    expect(index.status).toBe(200);
    expect(await index.text()).toContain("bridges.js");

    // Mobile extension mounts /app-release (empty release list -> JSON 404 from handler, not plain text).
    const rel = await fetch(`${base}/app-release?channel=stable`);
    expect(rel.status).toBe(404);
    expect(rel.headers.get("content-type")).toContain("application/json");
    const relBody = (await rel.json()) as { error?: string };
    expect(relBody.error).toContain("No stable Android release found");

    // WS session exchanges schema-valid messages including mobile extension's notify.get and notices.watch.
    const ws = new WebSocket(`ws://127.0.0.1:${bridge.server.port}/ws`);
    const got: any[] = [];
    ws.onmessage = (e) => got.push(JSON.parse(String(e.data)));
    await new Promise((r) => (ws.onopen = r));
    const sent = [
      { t: "bridge.get" },
      { t: "grove.watch" },
      { t: "notify.get", id: 1 },
      { t: "notices.watch" },
      { t: "update.check" },
    ];
    for (const m of sent) {
      expect({ t: m.t, ok: toBridge(m), why: why(toBridge) }).toEqual({ t: m.t, ok: true, why: "No errors" });
      ws.send(JSON.stringify(m));
    }
    const want = ["bridge", "session", "grove", "ok", "update"];
    for (let i = 0; i < 300 && !want.every((t) => got.some((m) => m.t === t)); i++) await Bun.sleep(10);
    ws.close();
    expect(want.filter((t) => !got.some((m) => m.t === t))).toEqual([]);
    for (const m of got) {
      expect({ t: m.t, ok: fromBridge(m), why: why(fromBridge) }).toEqual({ t: m.t, ok: true, why: "No errors" });
    }
  });
});
