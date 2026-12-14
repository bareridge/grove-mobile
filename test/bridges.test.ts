// The app's connection layer (web/bridges.js) against fake bridges: no network, no DOM.
import { describe, expect, test } from "bun:test";

await import(new URL("../web/bridges.js", import.meta.url).href);
const B = (globalThis as any).GMBridges;

/** A WebSocket the test drives: what the app sends is kept, what a bridge says is pushed. */
class FakeWS {
  static all: FakeWS[] = [];
  sent: any[] = [];
  closed = false;
  onmessage: ((e: { data: string }) => void) | null = null;
  onclose: (() => void) | null = null;
  constructor(public url: string) {
    FakeWS.all.push(this);
  }
  send(s: string) {
    this.sent.push(JSON.parse(s));
  }
  close() {
    if (this.closed) return;
    this.closed = true;
    this.onclose?.();
  }
  push(m: any) {
    this.onmessage?.({ data: JSON.stringify(m) });
  }
}

const HERE = "https://desk.example.ts.net";
const BOX = "https://box.example.ts.net";

/** A made-up board from one grove ("local"), the same ids on every bridge. */
const board = (folder: string) => ({
  groveName: "",
  at: 1,
  remote: true,
  herdr: true,
  rows: [{ id: "local\0/dev/demo/" + folder, grove: "local", repo: "demo", folder, workspace: "w1" }],
  reviews: [{ repo: "demo", number: 3, url: "https://example.test/pr/3", grove: "local" }],
  mine: [],
  notes: [],
});
const hello = (name: string, groves = [{ id: "local", name: "local", read: true, error: "" }]) => ({ t: "bridge", bridge: { protocol: 1, name, machine: name, version: "abc", herdr: { connected: true, version: "0.9", error: "" }, groves } });
const session = { t: "session", view: { connected: true, panes: [{ pane_id: "w1:p1", workspace_id: "w1", tab_id: "w1:t1", name: "claude", status: "blocked" }] }, version: "abc" };

function setup(saved: any[] = [{ url: BOX, name: "Box" }], storage?: any) {
  FakeWS.all = [];
  const got: any[] = [];
  const timers: { fn: () => void; ms: number }[] = [];
  const opened: string[] = [];
  const store = new Map<string, string>([["gm.bridges", JSON.stringify(saved)]]);
  let clock = 1_000_000;
  const mgr = B.create({
    here: HERE,
    WebSocket: FakeWS,
    storage: storage ?? { get: (k: string) => store.get(k) ?? null, set: (k: string, v: string) => store.set(k, v) },
    onMessage: (m: any) => got.push(m),
    onOpen: (id: string) => opened.push(id),
    now: () => clock,
    setTimeout: (fn: () => void, ms: number) => (timers.push({ fn, ms }), timers.length),
    clearTimeout: () => {},
  });
  const ws = (origin: string) => FakeWS.all.filter((w) => w.url === origin.replace(/^http/, "ws") + "/ws").at(-1)!;
  const last = (t: string) => got.filter((m) => m.t === t).at(-1);
  const bothUp = () => {
    ws(HERE).push(hello("Desk"));
    ws(BOX).push(hello("Box"));
    ws(HERE).push(session);
    ws(BOX).push(session);
    ws(HERE).push({ t: "grove", groves: [{ id: "local", name: "local", read: true, error: "" }], board: board("quick-A") });
    ws(BOX).push({ t: "grove", groves: [{ id: "local", name: "local", read: true, error: "" }], board: board("quick-B") });
  };
  return { mgr, got, timers, opened, store, ws, last, bothUp, tick: (ms: number) => (clock += ms) };
}

describe("the bridge list", () => {
  test("this bridge is always there, and the saved ones are connected too", () => {
    const s = setup();
    expect(FakeWS.all.map((w) => w.url)).toEqual(["wss://desk.example.ts.net/ws", "wss://box.example.ts.net/ws"]);
    expect(s.mgr.list().map((b: any) => [b.id, b.here, b.status])).toEqual([
      ["desk.example.ts.net", true, "connecting"],
      ["box.example.ts.net", false, "connecting"],
    ]);
  });

  test("ids are unique across bridges, though each bridge uses the same ones", () => {
    const s = setup();
    s.bothUp();
    const panes = s.last("session").view.panes;
    expect(panes.map((p: any) => p.pane_id)).toEqual([B.qualify("desk.example.ts.net", "w1:p1"), B.qualify("box.example.ts.net", "w1:p1")]);
    const g = s.last("grove");
    expect(new Set(g.board.rows.map((r: any) => r.id)).size).toBe(2);
    expect(g.groves.map((x: any) => x.id)).toEqual([B.qualify("desk.example.ts.net", "local"), B.qualify("box.example.ts.net", "local")]);
    // Two groves named the same say which bridge each is on.
    expect(g.groves.map((x: any) => x.name)).toEqual(["local (Desk)", "local (Box)"]);
    // A row's workspace still finds its own bridge's panes, and only those.
    const row = g.board.rows.find((r: any) => r.folder === "quick-B");
    expect(panes.filter((p: any) => p.workspace_id === row.workspace).map((p: any) => p.bridge)).toEqual(["box.example.ts.net"]);
    // The same review request from both bridges is listed once.
    expect(g.board.reviews.length).toBe(1);
    expect(s.opened).toEqual(["desk.example.ts.net", "box.example.ts.net"]);
  });

  test("a grove's own herdr's panes (keyed <grove>/<id> by their bridge) keep their grove, per bridge", () => {
    const s = setup();
    s.ws(HERE).push(hello("Desk"));
    s.ws(BOX).push(hello("Box"));
    const wslView = {
      connected: true,
      panes: [{ pane_id: "wsl/w1:p1", workspace_id: "wsl/w1", tab_id: "wsl/w1:t1", grove: "wsl", herdr: "wsl", status: "idle" }],
      herdrs: [{ id: "", grove: "", connected: true }, { id: "wsl", grove: "wsl", connected: true }],
    };
    s.ws(BOX).push({ t: "session", view: wslView });
    const v = s.last("session").view;
    expect(v.panes[0]).toMatchObject({ pane_id: B.qualify("box.example.ts.net", "wsl/w1:p1"), grove: B.qualify("box.example.ts.net", "wsl"), herdr: B.qualify("box.example.ts.net", "wsl"), bridge: "box.example.ts.net" });
    expect(v.herdrs.map((h: any) => [h.id, h.bridge])).toEqual([["", "box.example.ts.net"], [B.qualify("box.example.ts.net", "wsl"), "box.example.ts.net"]]);
    // And an ask for it goes to Box with Box's own key.
    s.mgr.send({ t: "watch", pane: v.panes[0].pane_id });
    expect(s.ws(BOX).sent.at(-1)).toEqual({ t: "watch", pane: "wsl/w1:p1" });
  });

  test("an action goes to the bridge and grove its row came from, with that bridge's own ids", () => {
    const s = setup();
    s.bothUp();
    const row = s.last("grove").board.rows.find((r: any) => r.folder === "quick-B");
    s.mgr.send({ t: "grove.do", id: "1", action: "remove", grove: row.grove, repo: "demo", folder: "quick-B" });
    expect(s.ws(BOX).sent.at(-1)).toEqual({ t: "grove.do", id: "1", action: "remove", grove: "local", repo: "demo", folder: "quick-B" });
    expect(s.ws(HERE).sent.some((m) => m.t === "grove.do")).toBe(false);
    const pane = s.last("session").view.panes[0].pane_id;
    s.mgr.send({ t: "send", id: 2, pane, text: "hi" });
    expect(s.ws(HERE).sent.at(-1)).toEqual({ t: "send", id: 2, pane: "w1:p1", text: "hi" });
    // A message for no pane or grove goes to every bridge.
    s.mgr.send({ t: "grove.watch" });
    expect([s.ws(HERE).sent.at(-1), s.ws(BOX).sent.at(-1)]).toEqual([{ t: "grove.watch" }, { t: "grove.watch" }]);
    // Updates are this bridge's business only.
    s.mgr.send({ t: "update.check" });
    expect(s.ws(BOX).sent.at(-1)).toEqual({ t: "grove.watch" });
    // Answers come back with the ids the app knows.
    s.ws(BOX).push({ t: "grove.result", id: "1", action: "remove", grove: "local", ok: true, out: "removed" });
    expect(s.last("grove.result")).toMatchObject({ grove: row.grove, bridge: "box.example.ts.net" });
    s.ws(BOX).push({ t: "frame", pane: "w1:p1", bytes: "" });
    expect(s.last("frame").pane).toBe(B.qualify("box.example.ts.net", "w1:p1"));
  });

  test("one bridge going down leaves the other working, says when it was last seen, and reconnects", () => {
    const s = setup();
    s.bothUp();
    s.tick(5 * 60_000);
    s.ws(BOX).close();
    const box = s.mgr.list()[1];
    expect(box.status).toBe("offline");
    expect(box.statusText).toBe("Offline, last seen just now");
    const g = s.last("grove");
    expect(g.board.rows.map((r: any) => r.folder)).toEqual(["quick-A"]);
    expect(g.groves[1].error).toBe("Box is offline, last seen just now.");
    expect(s.last("session").view.panes.length).toBe(1);
    // Asking the offline bridge to act says so, instead of nothing.
    expect(s.mgr.send({ t: "grove.do", id: "9", grove: g.groves[1].id })).toBe(false);
    expect(s.last("error").message).toBe("Box is offline.");
    // Its last seen survives a reload.
    expect(JSON.parse(s.store.get("gm.bridges")!)[0]).toMatchObject({ url: BOX, name: "Box", lastSeen: 1_000_000 + 5 * 60_000 });
    // It tries again on its own, and is back once it says who it is.
    s.tick(10 * 60_000);
    expect(s.mgr.list()[1].statusText).toBe("Offline, last seen 10 min ago");
    const before = FakeWS.all.length;
    s.timers.at(-1)!.fn();
    expect(FakeWS.all.length).toBe(before + 1);
    s.ws(BOX).push(hello("Box"));
    expect(s.mgr.list()[1].status).toBe("online");
    expect(s.opened.at(-1)).toBe("box.example.ts.net");
  });

  test("a bridge that never answered says what to check", () => {
    const s = setup();
    s.ws(BOX).close();
    expect(s.mgr.list()[1].error).toContain(`GM_TRUSTED_ORIGINS needs ${HERE}`);
    expect(s.timers.at(-1)!.ms).toBe(500);
    s.timers.at(-1)!.fn();
    s.ws(BOX).close();
    expect(s.timers.at(-1)!.ms).toBe(1000);
  });

  test("a bridge too old to say who it is is shown as too old, not half used", () => {
    const s = setup();
    s.ws(HERE).push(hello("Desk"));
    s.ws(BOX).push(session); // an older bridge starts with its session
    const box = s.mgr.list()[1];
    expect([box.status, box.statusText]).toEqual(["old", "Too old"]);
    expect(box.error).toContain("older than this app");
    expect(s.ws(BOX).closed).toBe(true);
    expect(s.timers.at(-1)!.ms).toBe(60000);
    expect(s.last("session").view.panes.length).toBe(0);
    expect(s.last("grove").board).toBeNull();
    // One that says it speaks an older protocol is too old as well.
    s.timers.at(-1)!.fn();
    s.ws(BOX).push({ t: "bridge", bridge: { protocol: 0, name: "Box" } });
    expect(s.mgr.list()[1].status).toBe("old");
  });

  test("only this bridge's version and updates reach the app", () => {
    const s = setup();
    s.bothUp();
    s.ws(BOX).push({ t: "version", version: "zzz" });
    expect(s.got.some((m) => m.t === "version")).toBe(false);
    s.ws(HERE).push({ t: "version", version: "new" });
    expect(s.last("version").version).toBe("new");
    expect(s.got.filter((m) => m.t === "session" && m.version).every((m) => m.version === "abc")).toBe(true);
  });

  test("tickets and repos from every bridge, in one list each", () => {
    const s = setup();
    s.bothUp();
    s.ws(HERE).push({ t: "tickets", repos: [{ grove: "local", name: "demo" }], tickets: [{ grove: "local", repo: "demo", key: "#1", updatedAt: "2026-01-02" }], errors: [] });
    s.ws(BOX).push({ t: "tickets", repos: [{ grove: "local", name: "demo" }], tickets: [{ grove: "local", repo: "demo", key: "#1", updatedAt: "2026-01-03" }], errors: ["gh failed"] });
    const t = s.last("tickets");
    expect(t.tickets.map((x: any) => x.grove)).toEqual([B.qualify("box.example.ts.net", "local"), B.qualify("desk.example.ts.net", "local")]);
    expect(t.errors).toEqual(["Box: gh failed"]);
    s.ws(BOX).push({ t: "repos", repos: [{ grove: "local", name: "demo" }], error: "" });
    expect(s.last("repos").repos[0].grove).toBe(B.qualify("box.example.ts.net", "local"));
  });

  test("adding and removing bridges, kept in storage", () => {
    const s = setup([]);
    expect(s.mgr.add("not a url at all/!")).toMatchObject({ ok: false });
    expect(s.mgr.add("desk.example.ts.net")).toMatchObject({ ok: false, error: "That bridge is already in the list." });
    expect(s.mgr.add("box.example.ts.net/")).toEqual({ ok: true, id: "box.example.ts.net" });
    expect(s.ws(BOX)).toBeDefined();
    s.ws(BOX).push(hello("Box"));
    expect(JSON.parse(s.store.get("gm.bridges")!)).toEqual([{ url: BOX, name: "Box", lastSeen: 1_000_000 }]);
    expect(s.mgr.remove("desk.example.ts.net")).toBe(false); // this bridge stays
    expect(s.mgr.remove("box.example.ts.net")).toBe(true);
    expect(s.ws(BOX).closed).toBe(true);
    expect(s.timers.length).toBe(0); // and isn't reconnected
    expect(JSON.parse(s.store.get("gm.bridges")!)).toEqual([]);
  });

  test("works without storage", () => {
    const s = setup([], { get: () => { throw new Error("blocked"); }, set: () => { throw new Error("blocked"); } });
    expect(s.mgr.add(BOX).ok).toBe(true);
    expect(s.mgr.count).toBe(2);
  });

  test("addresses", () => {
    expect(B.normalizeAddress("Box.Example.ts.net")).toBe("https://box.example.ts.net");
    expect(B.normalizeAddress("http://127.0.0.1:7341/")).toBe("http://127.0.0.1:7341");
    for (const bad of ["", "ftp://x", "https://x/path", "https://u:p@x"]) expect(B.normalizeAddress(bad)).toBeNull();
    expect(B.split(B.qualify("a:1", "w1:p1"))).toEqual({ bridge: "a:1", id: "w1:p1" });
    expect(B.split("w1:p1")).toBeNull();
  });
});

describe("linked groups (#61)", () => {
  const LAB = "https://lab.example.ts.net";
  const three = [{ url: BOX, name: "Box" }, { url: LAB, name: "Lab" }];

  test("a group is a name and two or more bridges, kept in storage in the list's order", () => {
    const s = setup(three);
    const r = s.mgr.saveGroup({ name: "  Home lab ", members: ["lab.example.ts.net", "box.example.ts.net"] });
    expect(r.ok).toBe(true);
    const g = s.mgr.groups();
    expect(g.map((x: any) => [x.name, x.members])).toEqual([["Home lab", ["box.example.ts.net", "lab.example.ts.net"]]]);
    expect(JSON.parse(s.store.get("gm.groups")!)).toEqual([{ id: r.id, name: "Home lab", members: ["box.example.ts.net", "lab.example.ts.net"] }]);
    // A new page reads them back.
    const again = setup(three, { get: (k: string) => s.store.get(k) ?? null, set: () => {} });
    expect(again.mgr.groups().map((x: any) => x.id)).toEqual([r.id]);
  });

  test("what isn't a group is refused, with why", () => {
    const s = setup(three);
    expect(s.mgr.saveGroup({ name: "", members: ["desk.example.ts.net", "box.example.ts.net"] }).error).toBe("Give the group a name.");
    expect(s.mgr.saveGroup({ name: "One", members: ["box.example.ts.net", "box.example.ts.net"] }).error).toBe("A group needs at least two bridges.");
    expect(s.mgr.saveGroup({ name: "Ghost", members: ["box.example.ts.net", "nowhere.example.ts.net"] }).error).toBe("A group needs at least two bridges.");
    expect(s.mgr.saveGroup({ name: "All", members: ["desk.example.ts.net", "box.example.ts.net"] }).ok).toBe(true);
    expect(s.mgr.saveGroup({ name: "all", members: ["desk.example.ts.net", "lab.example.ts.net"] }).error).toBe("There is already a group called all.");
    expect(s.mgr.saveGroup({ id: "gone", name: "X", members: ["desk.example.ts.net", "lab.example.ts.net"] }).error).toBe("That group isn't in the list any more.");
  });

  test("a group is renamed, its members changed, and deleted", () => {
    const s = setup(three);
    const { id } = s.mgr.saveGroup({ name: "Work", members: ["desk.example.ts.net", "box.example.ts.net"] });
    expect(s.mgr.saveGroup({ id, name: "Work + personal", members: ["desk.example.ts.net", "box.example.ts.net", "lab.example.ts.net"] }).ok).toBe(true);
    expect(s.mgr.groups()).toMatchObject([{ id, name: "Work + personal", members: ["desk.example.ts.net", "box.example.ts.net", "lab.example.ts.net"] }]);
    expect(s.mgr.removeGroup(id)).toBe(true);
    expect(s.mgr.removeGroup(id)).toBe(false);
    expect(s.mgr.groups()).toEqual([]);
    expect(JSON.parse(s.store.get("gm.groups")!)).toEqual([]);
  });

  test("each member's health: an offline one is named, the others keep counting", () => {
    const s = setup(three);
    const { id } = s.mgr.saveGroup({ name: "Lab and box", members: ["box.example.ts.net", "lab.example.ts.net"] });
    s.ws(BOX).push(hello("Box"));
    s.ws(LAB).push(hello("Lab"));
    expect(s.mgr.groups()[0]).toMatchObject({ id, usable: true, online: 2, down: [] });
    s.ws(LAB).close();
    expect(s.mgr.groups()[0]).toMatchObject({ online: 1, down: [{ id: "lab.example.ts.net", name: "Lab", statusText: "Offline, last seen just now" }] });
  });

  test("removing a bridge takes it out of its groups; one left with a single bridge isn't usable until edited", () => {
    const s = setup(three);
    s.mgr.saveGroup({ name: "Pair", members: ["box.example.ts.net", "lab.example.ts.net"] });
    s.mgr.saveGroup({ name: "Trio", members: ["desk.example.ts.net", "box.example.ts.net", "lab.example.ts.net"] });
    s.mgr.remove("lab.example.ts.net");
    expect(s.mgr.groups().map((g: any) => [g.name, g.members, g.usable])).toEqual([
      ["Pair", ["box.example.ts.net"], false],
      ["Trio", ["desk.example.ts.net", "box.example.ts.net"], true],
    ]);
  });

  test("odd saved groups are left out, and no storage still works", () => {
    const store = new Map<string, string>([
      ["gm.bridges", JSON.stringify(three)],
      ["gm.groups", JSON.stringify([null, { id: "a" }, { id: "b", name: "Ok", members: ["box.example.ts.net", 7, "lab.example.ts.net"] }])],
    ]);
    const s = setup(three, { get: (k: string) => store.get(k) ?? null, set: (k: string, v: string) => store.set(k, v) });
    expect(s.mgr.groups().map((g: any) => [g.id, g.members])).toEqual([["b", ["box.example.ts.net", "lab.example.ts.net"]]]);
    const bad = setup(three, { get: (k: string) => (k === "gm.groups" ? "{not json" : JSON.stringify(three)), set: () => { throw new Error("full"); } });
    expect(bad.mgr.groups()).toEqual([]);
    expect(bad.mgr.saveGroup({ name: "Mem", members: ["desk.example.ts.net", "box.example.ts.net"] }).ok).toBe(true);
  });
});
