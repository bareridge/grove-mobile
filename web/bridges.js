// The app's connections: one WebSocket per bridge (a machine, serving the groves on it),
// each reconnecting on its own. The bridge the app was loaded from is always in the list
// ("this bridge"); others are added by address in Settings and kept in this phone's storage.
//
// This is a thin reference client of the bridge's protocol (README, "The bridge's
// protocol"), and the seam the rest of the app talks through:
// - Ids are made unique across bridges here: every id a bridge sends (a pane, workspace,
//   tab, grove or worktree row) gets the bridge's id in front, `<bridge>\x1f<id>`. A bridge's
//   own ids are already unique across its groves, so these are unique everywhere.
// - What bridges send is merged into one message of the same shape (`session`, `grove`,
//   `tickets`, `repos`), so the app draws every bridge as it drew one.
// - What the app sends goes to the bridge its pane, grove or space belongs to, with the
//   id the bridge knows; a message for none of them goes to every bridge.
// - A bridge that is offline keeps its groves in the list, each saying so; its rows and
//   panes go until it is back. A bridge too old to say who it is (no `bridge` message
//   first) is shown as too old and not used.
// - Linked groups (#61) are the phone's own too: a name and two or more bridges of the list,
//   kept beside it. A group is a way of looking, not a connection: every bridge stays
//   connected, and the app shows a group's bridges together. Nothing about them reaches a bridge.
// No DOM here, so the tests load it too. Loaded before app.js, which uses window.GMBridges.
(() => {
  "use strict";

  const SEP = "\x1f";
  /** The protocol this app needs (the bridge's PROTOCOL). */
  const NEEDS = 1;
  const STORE = "gm.bridges";
  const GROUPS = "gm.groups";
  /** A group needs this many bridges to be one. */
  const MIN_MEMBERS = 2;

  const qualify = (bridge, id) => (typeof id === "string" && id ? bridge + SEP + id : id);
  /** {bridge, id} of an id made by qualify, or null for one that isn't. */
  function split(qid) {
    const s = typeof qid === "string" ? qid : "";
    const i = s.indexOf(SEP);
    return i < 0 ? null : { bridge: s.slice(0, i), id: s.slice(i + 1) };
  }

  /** An origin from what a person types: "box.example.ts.net" or "https://box.example.ts.net/". */
  function normalizeAddress(raw) {
    const s = String(raw || "").trim();
    if (!s) return null;
    try {
      const u = new URL(/^[a-z][a-z0-9+.-]*:\/\//i.test(s) ? s : `https://${s}`);
      if (u.protocol !== "https:" && u.protocol !== "http:") return null;
      if (u.username || u.password || (u.pathname !== "/" && u.pathname !== "") || u.search || u.hash) return null;
      return u.origin.toLowerCase();
    } catch {
      return null;
    }
  }

  function ago(ms, now) {
    const s = Math.max(0, Math.round((now - ms) / 1000));
    if (s < 60) return "just now";
    if (s < 3600) return `${Math.round(s / 60)} min ago`;
    if (s < 48 * 3600) return `${Math.round(s / 3600)} h ago`;
    return `${Math.round(s / 86400)} days ago`;
  }

  /**
   * o: { here: the origin the app was loaded from, WebSocket, storage: {get, set},
   *      onMessage(m) (merged and qualified), onOpen(bridgeId), onChange(), now?, setTimeout?, clearTimeout? }
   */
  function create(o) {
    const now = o.now || (() => Date.now());
    const later = o.setTimeout || ((fn, ms) => setTimeout(fn, ms));
    const cancel = o.clearTimeout || ((t) => clearTimeout(t));
    const hereUrl = normalizeAddress(o.here) || o.here;
    const bridges = [];

    const load = () => {
      try {
        const list = JSON.parse((o.storage && o.storage.get(STORE)) || "[]");
        return Array.isArray(list) ? list : [];
      } catch {
        return [];
      }
    };
    const save = () => {
      const list = bridges.filter((b) => !b.here).map((b) => ({ url: b.url, name: b.name, lastSeen: b.lastSeen }));
      try {
        o.storage && o.storage.set(STORE, JSON.stringify(list));
      } catch {
        /* no storage: the list lasts as long as the page */
      }
    };

    // ---- linked groups: [{id, name, members: [bridge id]}], members in the list's order ----
    let groups = [];
    const loadGroups = () => {
      try {
        const list = JSON.parse((o.storage && o.storage.get(GROUPS)) || "[]");
        return Array.isArray(list) ? list : [];
      } catch {
        return [];
      }
    };
    const saveGroups = () => {
      try {
        o.storage && o.storage.set(GROUPS, JSON.stringify(groups));
      } catch {
        /* no storage: the groups last as long as the page */
      }
    };
    let groupSeq = 0;
    const newGroupId = () => `g${now().toString(36)}${(groupSeq++).toString(36)}`;
    /** Members of a group as the list has them: known bridges only, in the list's order, each once. */
    const inOrder = (ids) => bridges.filter((b) => ids.includes(b.id)).map((b) => b.id);

    function make(url, here, saved) {
      return {
        id: new URL(url).host,
        url,
        here,
        name: (saved && saved.name) || "",
        lastSeen: (saved && Number(saved.lastSeen)) || 0,
        status: "connecting",
        error: "",
        info: null,
        view: null,
        grove: null,
        tickets: null,
        repos: null,
        ws: null,
        first: true,
        retry: 500,
        timer: null,
        removed: false,
      };
    }
    const byId = (id) => bridges.find((b) => b.id === id);
    const label = (b) => b.name || b.id;
    const online = () => bridges.filter((b) => b.status === "online");
    const several = () => bridges.length > 1;

    // ---- connections ----
    function connect(b) {
      if (b.removed) return;
      b.timer = null;
      b.first = true;
      let ws;
      try {
        ws = new o.WebSocket(b.url.replace(/^http/, "ws") + "/ws");
      } catch (e) {
        b.status = "offline";
        b.error = `Not a bridge address: ${e && e.message ? e.message : e}`;
        return changed();
      }
      b.ws = ws;
      ws.onmessage = (e) => {
        if (b.ws !== ws) return;
        let m;
        try {
          m = JSON.parse(e.data);
        } catch {
          return;
        }
        receive(b, m);
      };
      ws.onclose = () => {
        if (b.ws !== ws) return;
        b.ws = null;
        if (b.removed) return;
        if (b.status !== "old") {
          if (b.status === "online") b.lastSeen = now();
          b.status = "offline";
          b.error = b.lastSeen ? "" : `Can't reach it. If it is on, it may not trust this app's address yet: its GM_TRUSTED_ORIGINS needs ${hereUrl}.`;
          b.timer = later(() => connect(b), b.retry);
          b.retry = Math.min(b.retry * 2, 8000);
        } else b.timer = later(() => connect(b), 60000);
        save();
        changed();
        emitAll();
      };
    }

    function receive(b, m) {
      if (b.first) {
        b.first = false;
        // Protocol 1 and later bridges say who they are first. Anything else is an older bridge.
        if (m.t !== "bridge" || !m.bridge || !(Number(m.bridge.protocol) >= NEEDS)) {
          b.status = "old";
          b.error = "Its bridge is older than this app's: update it to use it here.";
          b.info = m.t === "bridge" ? m.bridge : null;
          if (b.ws) b.ws.close();
          return;
        }
      }
      const opened = b.status !== "online" && m.t === "bridge";
      if (opened) {
        b.status = "online";
        b.error = "";
        b.retry = 500;
      }
      b.lastSeen = now();
      switch (m.t) {
        case "bridge":
          b.info = m.bridge;
          if (m.bridge.name && m.bridge.name !== b.name) {
            b.name = String(m.bridge.name);
            save();
          }
          changed();
          emitAll();
          // The app asks a bridge that has just come (back) for what it shows.
          if (opened && o.onOpen) o.onOpen(b.id);
          return;
        case "session":
          b.view = m.view || null;
          return o.onMessage({ t: "session", view: mergedView(), version: b.here ? m.version : undefined });
        case "version":
        case "update":
          // Only the bridge that served this page decides when it reloads or updates.
          if (b.here) o.onMessage(m);
          return;
        case "grove":
          b.grove = {
            groves: Array.isArray(m.groves) ? m.groves : b.grove ? b.grove.groves : [],
            board: m.board || null,
            error: m.board ? "" : m.error || "",
          };
          return o.onMessage(mergedGrove());
        case "tickets":
          b.tickets = m;
          return o.onMessage(mergedTickets());
        case "repos":
          b.repos = m;
          return o.onMessage(mergedRepos());
        default: {
          const out = { ...m, bridge: b.id };
          for (const k of ["pane", "grove", "space"]) if (k in out) out[k] = qualify(b.id, out[k]);
          return o.onMessage(out);
        }
      }
    }

    // ---- what the app sees: every bridge as one ----
    function mergedView() {
      const live = online().filter((b) => b.view);
      const here = byId(new URL(hereUrl).host);
      // A pane's `grove` and `herdr` (a grove id, or "" for the bridge's own herdr) are the
      // bridge's ids too; "" stays "", which a client reads with the pane's `bridge`.
      const view = {
        connected: live.some((b) => b.view.connected),
        error: live.map((b) => b.view.error).filter(Boolean).join(" "),
        version: here && here.view ? here.view.version : undefined,
        panes: live.flatMap((b) =>
          (b.view.panes || []).map((p) => ({
            ...p,
            pane_id: qualify(b.id, p.pane_id),
            workspace_id: qualify(b.id, p.workspace_id),
            tab_id: qualify(b.id, p.tab_id),
            grove: qualify(b.id, p.grove),
            herdr: qualify(b.id, p.herdr),
            bridge: b.id,
          })),
        ),
      };
      const herdrs = live.flatMap((b) => (b.view.herdrs || []).map((h) => ({ ...h, id: qualify(b.id, h.id), grove: qualify(b.id, h.grove), bridge: b.id })));
      return herdrs.length ? { ...view, herdrs } : view;
    }

    /** Every bridge's groves, qualified, with its bridge; an unusable bridge's say why. */
    function mergedGroves() {
      const list = bridges.flatMap((b) => {
        const gs = (b.grove && b.grove.groves) || (b.info && b.info.groves) || [];
        const down = b.status === "online" ? "" : b.status === "old" ? `${label(b)} is too old for this app.` : `${label(b)} is offline${b.lastSeen ? `, last seen ${ago(b.lastSeen, now())}` : ""}.`;
        return gs.map((g) => ({ ...g, id: qualify(b.id, g.id), bridge: b.id, bridgeName: label(b), error: down || g.error || "", read: !down && !!g.read }));
      });
      // The same name on two bridges (each one's "local" grove) says which bridge.
      const count = new Map();
      for (const g of list) count.set(g.name, (count.get(g.name) || 0) + 1);
      return list.map((g) => (count.get(g.name) > 1 && several() ? { ...g, name: `${g.name} (${g.bridgeName})` } : g));
    }

    function mergedGrove() {
      const groves = mergedGroves();
      const live = online().filter((b) => b.grove && b.grove.board);
      // A bridge that can't be used and has no groves to say it on says it here.
      const notes = bridges.filter((b) => b.status !== "online" && b.status !== "connecting" && !((b.grove && b.grove.groves.length) || (b.info && b.info.groves && b.info.groves.length))).map((b) => `${label(b)}: ${statusText(b)}${b.error ? ". " + b.error : ""}`);
      if (!live.length) {
        const errs = online().filter((b) => b.grove && b.grove.error).map((b) => (several() ? `${label(b)}: ${b.grove.error}` : b.grove.error));
        return { t: "grove", groves, board: null, error: [...errs, ...notes].join(" ") || (online().length ? "" : "No bridge is reachable.") };
      }
      const seen = new Set();
      const once = (x) => !x.url || (!seen.has(x.url) && !!seen.add(x.url));
      const tag = (b, x) => ({ ...x, grove: qualify(b.id, x.grove), bridge: b.id });
      const boards = live.map((b) => ({ b, d: b.grove.board }));
      const reviews = boards.flatMap(({ b, d }) => (d.reviews || []).map((x) => tag(b, x))).filter(once);
      seen.clear();
      const mine = boards.flatMap(({ b, d }) => (d.mine || []).map((x) => tag(b, x))).filter(once);
      return {
        t: "grove",
        groves,
        board: {
          groveName: groves.length === 1 ? boards[0].d.groveName : "",
          at: Math.max(...boards.map(({ d }) => d.at || 0)),
          remote: boards.some(({ d }) => d.remote),
          herdr: boards.every(({ d }) => d.herdr),
          rows: boards.flatMap(({ b, d }) => (d.rows || []).map((r) => ({ ...tag(b, r), id: qualify(b.id, r.id), workspace: r.workspace ? qualify(b.id, r.workspace) : r.workspace, ...(r.helpers ? { helpers: r.helpers.map((h) => ({ ...h, pane: h.pane ? qualify(b.id, h.pane) : "" })) } : {}) }))),
          reviews,
          mine,
          notes: [...boards.flatMap(({ b, d }) => (d.notes || []).map((n) => (several() ? `${label(b)}: ${n}` : n))), ...notes],
        },
      };
    }

    function mergedTickets() {
      const live = online().filter((b) => b.tickets);
      return {
        t: "tickets",
        repos: live.flatMap((b) => (b.tickets.repos || []).map((r) => ({ ...r, grove: qualify(b.id, r.grove) }))),
        tickets: live.flatMap((b) => (b.tickets.tickets || []).map((x) => ({ ...x, grove: qualify(b.id, x.grove) }))).sort((a, b) => (a.updatedAt < b.updatedAt ? 1 : -1)),
        errors: live.flatMap((b) => (b.tickets.errors || []).map((e) => (several() ? `${label(b)}: ${e}` : e))),
      };
    }

    function mergedRepos() {
      const live = online().filter((b) => b.repos);
      return {
        t: "repos",
        repos: live.flatMap((b) => (b.repos.repos || []).map((r) => ({ ...r, grove: qualify(b.id, r.grove) }))),
        error: live.map((b) => (b.repos.error ? (several() ? `${label(b)}: ${b.repos.error}` : b.repos.error) : "")).filter(Boolean).join(" "),
      };
    }

    /** After a bridge comes or goes: everything it contributed is drawn again. */
    function emitAll() {
      o.onMessage({ t: "session", view: mergedView() });
      if (bridges.some((b) => b.grove || b.info)) o.onMessage(mergedGrove());
      if (bridges.some((b) => b.tickets)) o.onMessage(mergedTickets());
      if (bridges.some((b) => b.repos)) o.onMessage(mergedRepos());
    }
    const changed = () => o.onChange && o.onChange();

    // ---- what the app sends ----
    /**
     * Sends to the bridge the message's pane, grove or space (an id from this layer) is on,
     * with that bridge's own id; `bridge` names one directly. A message for none of them
     * goes to every bridge online. Returns false, and says why, when its bridge is offline.
     */
    function send(msg) {
      const m = { ...msg };
      let to = null;
      if (m.bridge) {
        to = byId(m.bridge);
        delete m.bridge;
      } else if (m.t === "update.check") to = byId(new URL(hereUrl).host);
      else {
        for (const k of ["pane", "grove", "space"]) {
          const s = split(m[k]);
          if (!s) continue;
          to = byId(s.bridge) || { missing: s.bridge };
          m[k] = s.id;
          break;
        }
      }
      if (!to) {
        for (const b of online()) b.ws.send(JSON.stringify(m));
        return true;
      }
      if (to.missing || to.status !== "online" || !to.ws) {
        o.onMessage({ t: "error", id: m.id, message: to.missing ? "That bridge isn't in your list any more." : `${label(to)} is ${to.status === "old" ? "too old for this app" : "offline"}.` });
        return false;
      }
      to.ws.send(JSON.stringify(m));
      return true;
    }

    // ---- the list ----
    function statusText(b) {
      if (b.status === "online") return "Online";
      if (b.status === "connecting") return "Connecting…";
      if (b.status === "old") return "Too old";
      return b.lastSeen ? `Offline, last seen ${ago(b.lastSeen, now())}` : "Offline";
    }

    function add(raw) {
      const url = normalizeAddress(raw);
      if (!url) return { ok: false, error: "That isn't a bridge's address. Give it like https://machine.tailnet.ts.net" };
      const id = new URL(url).host;
      if (byId(id)) return { ok: false, error: "That bridge is already in the list." };
      const b = make(url, false);
      bridges.push(b);
      save();
      connect(b);
      changed();
      return { ok: true, id };
    }

    function remove(id) {
      const b = byId(id);
      if (!b || b.here) return false;
      b.removed = true;
      if (b.timer) cancel(b.timer);
      if (b.ws) b.ws.close();
      bridges.splice(bridges.indexOf(b), 1);
      save();
      // A group keeps its other bridges; one left with fewer than two says so until it is edited.
      if (groups.some((g) => g.members.includes(id))) {
        groups = groups.map((g) => ({ ...g, members: g.members.filter((m) => m !== id) }));
        saveGroups();
      }
      changed();
      emitAll();
      return true;
    }

    /** Each bridge's health, for Settings (and any view of them). */
    function list() {
      return bridges.map((b) => ({
        id: b.id,
        url: b.url,
        name: label(b),
        here: b.here,
        status: b.status,
        statusText: statusText(b),
        error: b.error,
        lastSeen: b.lastSeen,
        version: (b.info && b.info.version) || "",
        channel: (b.info && b.info.channel) || "",
        machine: (b.info && b.info.machine) || "",
        herdr: (b.info && b.info.herdr) || null,
        groves: mergedGroves().filter((g) => g.bridge === b.id),
      }));
    }

    /**
     * The linked groups, each with its members' health: {id, name, members, usable, online,
     * down: [{id, name, statusText}]}. `usable` is false for one left with fewer than two bridges.
     */
    function groupList() {
      return groups.map((g) => {
        const members = inOrder(g.members);
        const down = members.map(byId).filter((b) => b.status !== "online").map((b) => ({ id: b.id, name: label(b), statusText: statusText(b) }));
        return { id: g.id, name: g.name, members, usable: members.length >= MIN_MEMBERS, online: members.length - down.length, down };
      });
    }

    /** Makes a group (no id) or changes one: {ok, id} or {ok: false, error}. */
    function saveGroup(g) {
      const name = String((g && g.name) || "").trim().slice(0, 40);
      if (!name) return { ok: false, error: "Give the group a name." };
      const members = inOrder([...new Set(Array.isArray(g.members) ? g.members : [])]);
      if (members.length < MIN_MEMBERS) return { ok: false, error: "A group needs at least two bridges." };
      const id = g.id || "";
      if (id && !groups.some((x) => x.id === id)) return { ok: false, error: "That group isn't in the list any more." };
      if (groups.some((x) => x.id !== id && x.name.toLowerCase() === name.toLowerCase())) return { ok: false, error: `There is already a group called ${name}.` };
      const next = { id: id || newGroupId(), name, members };
      groups = id ? groups.map((x) => (x.id === id ? next : x)) : [...groups, next];
      saveGroups();
      changed();
      return { ok: true, id: next.id };
    }

    function removeGroup(id) {
      const before = groups.length;
      groups = groups.filter((g) => g.id !== id);
      if (groups.length === before) return false;
      saveGroups();
      changed();
      return true;
    }

    /** The bridge an id (a pane, grove, workspace) is on, or undefined. */
    function bridgeOf(qid) {
      const s = split(qid);
      return s ? byId(s.bridge) : undefined;
    }

    // This bridge first, then the ones this phone added.
    bridges.push(make(hereUrl, true));
    for (const saved of load()) {
      const url = normalizeAddress(saved && saved.url);
      if (url && !byId(new URL(url).host)) bridges.push(make(url, false, saved));
    }
    // Saved groups, read once the list is known: a member no longer in it is left out.
    groups = loadGroups()
      .filter((g) => g && typeof g.id === "string" && g.id && typeof g.name === "string" && g.name.trim() && Array.isArray(g.members))
      .map((g) => ({ id: g.id, name: g.name.trim().slice(0, 40), members: inOrder(g.members.filter((m) => typeof m === "string")) }));
    for (const b of bridges) connect(b);

    return {
      send,
      add,
      remove,
      list,
      groups: groupList,
      saveGroup,
      removeGroup,
      bridgeOf,
      /** What the bridge an id is on said about itself (its `bridge` message), or null. */
      infoOf: (qid) => (bridgeOf(qid) && bridgeOf(qid).info) || null,
      /** The origin to reach the bridge an id is on (for its /upload), this bridge's when unknown. */
      urlOf: (qid) => (bridgeOf(qid) || bridges[0]).url,
      here: () => bridges[0],
      get count() {
        return bridges.length;
      },
    };
  }

  globalThis.GMBridges = { create, qualify, split, normalizeAddress, ago, SEP, NEEDS, MIN_MEMBERS };
})();
