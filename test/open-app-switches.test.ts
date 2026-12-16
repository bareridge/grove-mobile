// An open app's `notices.watch` carries its subscription, and the bridge then applies that device's
// switches to what it sends live (not only to what it replays): a muted worktree and quiet hours stay
// silent, so the app can post agent messages as notifications without deriving any switch itself.
// The android side's message is `noticesWatch(sub)` (Notices.kt); this checks the pinned bridge's answer.
import { afterAll, beforeAll, expect, test } from "bun:test";
import { join } from "node:path";
import { startBridge } from "grove-bridge/bridge/server";
import { mobile } from "grove-bridge/bridge/mobile";
import { startFakeHerdr, type FakeHerdr } from "./fake-herdr";

let fake: FakeHerdr;
let bridge: ReturnType<typeof startBridge>;

const fcm = {
  target: (t: any) => (t && typeof t.token === "string" ? { token: t.token } : null),
  key: (t: any) => t.token,
  send: async () => ({ ok: true }),
  info: async () => ({ project: "demo" }),
};

beforeAll(async () => {
  fake = await startFakeHerdr();
  bridge = startBridge({
    host: "127.0.0.1",
    port: 0,
    socketPath: fake.socketPath,
    herdrBin: fake.herdrBin,
    webRoot: join(import.meta.dir, "..", "web"),
    allowUsers: [],
    allowLocal: true,
    runGrove: async () => JSON.stringify({ worktrees: [], prs: [], reviews: [] }),
    runGh: async () => "[]",
    extensions: [mobile({ deliveries: { fcm }, notifyBatchMs: 10 })],
  });
  await bridge.ready;
});

afterAll(() => {
  bridge.stop();
  fake.close();
});

type Client = { send: (m: object) => Promise<any>; titles: () => string[]; close: () => void };

async function connect(): Promise<Client> {
  const ws = new WebSocket(`ws://127.0.0.1:${bridge.server.port}/ws`);
  const answers = new Map<number, any>();
  const titles: string[] = [];
  ws.onmessage = (e) => {
    const m = JSON.parse(String(e.data));
    if (m.t === "ok" || m.t === "error") answers.set(m.id, m);
    if (m.t === "notices") for (const n of m.notices) if (n.kind === "agent") titles.push(n.title);
  };
  await new Promise((r) => (ws.onopen = r));
  let id = 100;
  return {
    send: async (m) => {
      const mine = ++id;
      ws.send(JSON.stringify({ ...m, id: mine }));
      for (let i = 0; i < 300 && !answers.has(mine); i++) await Bun.sleep(10);
      return answers.get(mine);
    },
    titles: () => titles,
    close: () => ws.close(),
  };
}

let n = 0;
const message = (worktree: string, title: string) => ({
  t: "notify.forward",
  notice: { id: `msg:live-${++n}`, kind: "agent", title, body: "x", priority: "high", machine: "desk", worktree, agent: "claude", at: Date.now() },
});

const settle = () => Bun.sleep(150);

test("the open app's live watch follows the device's subscription: muted worktree and quiet hours stay silent", async () => {
  const c = await connect();
  const sub = (await c.send({ t: "notify.subscribe", delivery: "fcm", target: { token: "t-open-app" }, label: "phone", prefs: { worktrees: { "app/muted": false } } })).subscription.id;

  // The same message as the Android app sends it: `noticesWatch(sub)`.
  const filtered = await connect();
  filtered.send({ t: "notices.watch", sub }); // no answer to wait for
  // A watch with no subscription, as an unsubscribed device's: everything comes, nothing is filtered.
  const plain = await connect();
  plain.send({ t: "notices.watch" });
  await settle();

  expect((await c.send(message("app/ok", "one"))).t).toBe("ok");
  expect((await c.send(message("app/muted", "two"))).t).toBe("ok");
  await settle();
  expect(filtered.titles()).toEqual(["one"]);
  expect(plain.titles()).toEqual(["one", "two"]);

  // Quiet hours across the whole day on the device's clock: nothing live comes either.
  await c.send({ t: "notify.prefs", sub, prefs: { worktrees: {}, quietHours: { from: 0, to: 1439, tz: "UTC" } } });
  expect((await c.send(message("app/ok", "three"))).t).toBe("ok");
  await settle();
  expect(filtered.titles()).toEqual(["one"]);
  expect(plain.titles()).toEqual(["one", "two", "three"]);

  // Quiet off and the kind itself switched off: still nothing, and switched back on it comes.
  await c.send({ t: "notify.prefs", sub, prefs: { quietHours: null, kinds: { agent: false } } });
  await c.send(message("app/ok", "four"));
  await settle();
  expect(filtered.titles()).toEqual(["one"]);
  await c.send({ t: "notify.prefs", sub, prefs: { kinds: { agent: true } } });
  await c.send(message("app/ok", "five"));
  await settle();
  expect(filtered.titles()).toEqual(["one", "five"]);

  c.close(); filtered.close(); plain.close();
});
