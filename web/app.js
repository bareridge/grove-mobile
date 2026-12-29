// grove-mobile phone app: agent inbox, a chat view for Claude and AGY panes,
// and a live, read-only terminal view with a key bar. The compose box types
// into the pane through the bridge in both views.
(() => {
  "use strict";
  if (/; wv\)/.test(navigator.userAgent)) document.documentElement.classList.add("native");
  const $ = (id) => document.getElementById(id);
  const GROUPS = [
    ["blocked", "Needs you"],
    ["done", "Done"],
    ["working", "Working"],
    ["idle", "Idle"],
    ["unknown", "Other terminals"],
  ];

  let bridges = null; // every bridge this phone talks to (web/bridges.js)
  let view = { connected: false, panes: [] };
  let allView = view; // as the bridges sent it: `view` is it without the helpers' panes
  let current = null; // pane id being viewed
  let mode = "term"; // "chat" or "term"
  const Chat = window.GMChat;
  const Epic = window.GMEpic;
  const Diff = window.GMDiff;
  let diffView = null; // the open Changes sheet's {answer(m)}
  let term = null;
  let fontSize = Number(localStorageGet("gm.font")) || 0; // 0 = fit to width
  let lastSize = { cols: 80, rows: 24 };
  const READABLE_FONT = 7.5;
  let reqId = 1;
  let commands = []; // slash commands for the open pane
  let meta = null; // model and token counts for the open chat
  let agyInfo = null; // agy's mode, model and effort, read from its screen
  let live = null; // Claude Code's status line data: plan limits, cost
  let attachments = []; // files for the next message

  function localStorageGet(k) {
    try { return localStorage.getItem(k); } catch { return null; }
  }
  function localStorageSet(k, v) {
    try { localStorage.setItem(k, v); } catch { /* private mode */ }
  }

  // ---- connection: one WebSocket per bridge, through web/bridges.js. Ids it hands us are
  // unique across bridges, and send() goes to the bridge of the message's pane or grove.
  function connect() {
    bridges = window.GMBridges.create({
      here: location.origin,
      WebSocket: window.WebSocket,
      storage: { get: localStorageGet, set: localStorageSet },
      // An answer to a request() goes to it; everything else to onMessage.
      onMessage: (m) => {
        const answer = (m.t === "ok" || m.t === "error") && answers.get(m.id);
        if (answer) answer(m);
        else onMessage(m);
      },
      onOpen: (id) => {
        syncGrove();
        const b = current && bridges.bridgeOf(current);
        if (b && b.id === id) setMode(mode);
      },
      onChange: () => {
        if (!bridges) return;
        const up = bridges.here().status === "online";
        if (!up) setConn("Reconnecting…", true);
        else if (view.connected) setConn("");
        if (settingsPaint) settingsPaint();
        // A machine coming or going changes the picker's group and the machine chips.
        renderGrovePick();
      },
    });
  }
  function send(obj) {
    if (bridges) bridges.send(obj);
  }
  function setConn(text, bad) {
    const el = $("conn");
    el.textContent = text;
    el.classList.toggle("bad", !!bad);
  }

  function onMessage(m) {
    // An extension's answer (the bridge's `mobile` extension), kept out of the core switch below.
    if (m.t === "diff") {
      if (diffView) diffView.answer(m);
      return;
    }
    switch (m.t) {
      case "session":
        noteVersion(m.version);
        allView = m.view;
        applyView();
        if (openWanted && paneById(openWanted)) {
          const id = openWanted;
          openWanted = null;
          setTimeout(() => openPane(id));
        }
        if (!view.connected) setConn("herdr isn't running", true);
        else if (bridges && bridges.here().status === "online") setConn("");
        renderList();
        renderPaneHeader();
        if (current && paneById(current)) Chat.status(paneById(current).status);
        flushQueues();
        renderQueue();
        break;
      case "chat":
        if (m.pane === current && mode === "chat") {
          Chat.apply(m);
          if (m.meta) {
            meta = m.meta;
            renderStrip();
          }
        }
        break;
      case "status":
        if (m.pane === current) live = m.status;
        break;
      case "tickets":
        ticketsDoc = { tickets: m.tickets || [], errors: m.errors || [], repos: m.repos };
        if (pickPaint && !$("sheet").hidden) pickPaint();
        if (tab === "tickets") renderList();
        break;
      case "repos":
        reposDoc = { repos: m.repos || [], error: m.error || "" };
        if (tab === "repos") renderList();
        break;
      case "version":
        noteVersion(m.version);
        break;
      case "update":
        {
          const on = m.channel ? ` (${m.channel})` : "";
          toast(m.updated ? `Updated to ${m.to}${on}.` : m.reason === "up to date" ? `Already up to date${on}.` : `Not updated: ${m.reason}.`, 5000);
        }
        break;
      case "grove.result": {
        buzz(m.ok ? [8, 40, 12] : [30, 50, 30]);
        if (["policy-set", "add-repo"].includes(m.action)) send({ t: "repos.list", force: true });
        if (/^(new-|issue)/.test(m.action || "")) send({ t: "tickets.list", force: true });
        const hand = handoffAsks.get(m.id);
        if (hand) {
          handoffAsks.delete(m.id);
          toast(m.ok ? "It can move." : "grove refused.", 2000);
          continueAnswer(hand, m);
          break;
        }
        const ask = epicAsks.get(m.id);
        if (ask) {
          epicAsks.delete(m.id);
          send(withGrove(ask.grove, { t: "epic.get", epic: ask.epic, force: true }));
          epicResult(ask, m);
          break;
        }
        toast(m.ok ? (m.out || "Done.").split("\n").slice(-2).join(" ") : m.out || "grove refused that.");
        break;
      }
      case "plugin.result":
        pluginResult(m);
        break;
      case "epic":
        if (m.epic === epicKey && (m.grove || "") === epicGrove) {
          epicDoc = m;
          if (tab === "epic") renderList();
        }
        break;
      case "grove":
        if (Array.isArray(m.groves)) {
          groves = m.groves;
          if (oneGrove() && !groveOf(groveSel)) groveSel = "all";
        }
        if (m.board) {
          groveBoard = m.board;
          groveError = "";
        } else if (m.error) groveError = m.error;
        applyView();
        if (helpersPaint && !$("sheet").hidden) helpersPaint();
        if (current) {
          renderPaneHeader();
          if (paneById(current)) Chat.status(paneById(current).status);
          flushQueues();
          renderQueue();
        }
        if (openWanted && paneById(openWanted)) {
          const id = openWanted;
          openWanted = null;
          setTimeout(() => openPane(id));
        }
        if (tab === "grove" || tab === "epic") renderList();
        else renderGrovePick();
        if (settingsPaint) settingsPaint();
        break;
      case "agy":
        if (m.pane === current) {
          agyInfo = m.status;
          renderStrip();
        }
        break;
      case "commands":
        if (m.pane === current) {
          commands = m.commands || [];
          updateSlash();
        }
        break;
      case "chat.unavailable":
        if (m.pane === current && mode === "chat") Chat.note(m.reason);
        break;
      case "prompt":
        if (m.pane === current && mode === "chat") Chat.prompt(m.prompt, choose, sendKeys);
        break;
      case "frame":
        if (m.pane === current) writeFrame(m);
        break;
      case "closed":
        if (m.pane === current) showClosed(m.reason);
        break;
      case "error":
        if (m.message) toast(m.message);
        break;
    }
  }

  // ---- inbox and spaces -------------------------------------------------------
  // Layouts: which pages sit in the bottom bar. Pages left out are reached from the header and Settings.
  const LAYOUTS = { one: ["grove"], two: ["grove", "tickets"], three: ["grove", "tickets", "repos"] };
  const TITLES = { grove: "Grove", tickets: "Tickets", repos: "Repos" };
  let layout = new URLSearchParams(location.search).get("layout") || localStorageGet("gm.layout") || "two";
  if (!LAYOUTS[layout]) layout = "two";
  if (new URLSearchParams(location.search).get("layout")) localStorageSet("gm.layout", layout);
  let tab = localStorageGet("gm.tab");
  if (!LAYOUTS[layout].includes(tab)) tab = "grove";
  let ticketsDoc = null; // {tickets, repos, errors} from the bridge
  let reposDoc = null; // {repos, error}
  let ticketSource = "all";
  let groveFilter = localStorageGet("gm.gf") || "all";
  let loadedVersion = null; // the build this page was served from
  let bridgeVersion = "";
  let pendingReload = false;
  let groveBoard = null; // the bridge's `grove board --json`, trimmed
  let epicKey = ""; // the epic the epic page shows
  let epicDoc = null; // {epic, plan} or {epic, error}: the bridge's `grove epic <EPIC> --json`, trimmed
  const epicAsks = new Map(); // grove.do id -> the epic action asked, to answer its result
  const handoffAsks = new Map(); // grove.do id of a handoff -> the row being continued elsewhere
  let groveError = "";
  // ---- groves: the bridge can serve more than one (Windows and WSL on one PC). With one,
  // nothing here shows: no picker, no badges, no "in <grove>". With more, every row,
  // sheet and confirm says which grove it is in, and every action names its grove.
  let groves = []; // [{id, name, color, herdr, error, read}] from the bridge
  let groveSel = localStorageGet("gm.grove") || "all"; // the grove the pages show, "all", or "group:<id>" (#61)
  let machineSel = ""; // one machine (a bridge id) of a view that spans several, or "" for each of them
  let epicGrove = ""; // the grove of the epic the epic page shows
  const GROVE_COLORS = ["#5fb3f9", "#f0a35a", "#7fd18a", "#c88cf2", "#f0707f", "#4fd1c5"];
  const multi = () => groves.length > 1;
  const groveOf = (id) => groves.find((g) => g.id === id);
  const groveName = (id) => (groveOf(id) || {}).name || id || "";
  const groveColor = (id) => {
    const i = groves.findIndex((g) => g.id === id);
    return i < 0 ? "" : groves[i].color || GROVE_COLORS[i % GROVE_COLORS.length];
  };
  /** " in WSL" with more than one grove; "" with one. */
  const where = (id) => (multi() && id ? ` in ${groveName(id)}` : "");
  // ---- linked groups (#61): a name for two or more bridges, the phone's own (web/bridges.js).
  // Picking one shows its bridges' groves together, as "All groves" shows every bridge's; the
  // machine chips narrow a view that spans several bridges to one of them. Neither changes
  // what is connected or where an action goes: that is still the row's own bridge and grove.
  const GROUP = "group:";
  /** The linked group picked in the header, or null. */
  const selGroup = () => (groveSel.startsWith(GROUP) && bridges ? bridges.groups().find((g) => g.usable && g.id === groveSel.slice(GROUP.length)) || null : null);
  /** One grove is picked: not "All groves", not a group. */
  const oneGrove = () => multi() && groveSel !== "all" && !groveSel.startsWith(GROUP);
  /** The bridge a row, pane, ticket or grove is on. */
  const bridgeOfX = (x) => (x && x.bridge) || (x && x.grove && window.GMBridges.split(x.grove) ? window.GMBridges.split(x.grove).bridge : "");
  /** The bridges a view can show: the group's, or every bridge's. */
  const viewBridges = () => {
    const g = selGroup();
    return g ? g.members : bridges ? bridges.list().map((b) => b.id) : [];
  };
  /** The view spans more than one machine, so it offers a chip for each. */
  const spansMachines = () => !oneGrove() && viewBridges().length > 1;
  /** On a machine the view shows: in the group picked, and the machine chip picked. */
  const inScope = (x) => {
    const g = selGroup();
    const b = bridgeOfX(x);
    if (g && !g.members.includes(b)) return false;
    return !machineSel || !spansMachines() || b === machineSel;
  };
  /** The grove a row is shown in: everything when "All groves" is picked, the group's when a group is. */
  const inSel = (x) => !multi() || (oneGrove() ? x.grove === groveSel : inScope(x));
  /** A badge with the grove's name, for rows in a view that mixes groves. */
  function groveBadge(id) {
    if (!multi() || oneGrove() || !id) return null;
    const b = el("span", "chip small grove", groveName(id));
    b.style.setProperty("--gc", groveColor(id));
    return b;
  }
  const withGrove = (id, fields) => (id ? { grove: id, ...fields } : fields);
  // ---- what each grove can do: its `grove` object's features, which the bridge passes on per
  // grove. An older grove that doesn't say has everything, as before. A feature a grove lacks
  // isn't drawn for its rows, and where someone would look for it the app says why.
  const ALL = { available: true, why: "" };
  const featuresOf = (id) => (groveOf(id) || {}).features || { trackers: null, epics: ALL, herdr: ALL, tasks: ALL, serve: ALL };
  const hasEpics = (id) => featuresOf(id).epics.available;
  /** The grove can hand work to another machine and take it (#48). Absent means off: no older grove can. */
  const hasHandoff = (id) => !!(featuresOf(id).handoff && featuresOf(id).handoff.available);
  /** "epics aren't available in WSL (no Jira login)", for a hint or a toast. */
  const epicsOff = (id) => `epics aren't available${where(id) || " here"}${featuresOf(id).epics.why ? ` (${featuresOf(id).epics.why})` : ""}`;
  /** The grove has this tracker (jira, github), or doesn't say which it has. */
  const hasTracker = (id, kind) => !featuresOf(id).trackers || featuresOf(id).trackers.includes(kind);
  /** The groves a page shows: the one picked, or all. */
  const viewGroves = () => (oneGrove() ? [groveSel] : groves.filter((g) => !multi() || inScope(g)).map((g) => g.id));
  /** The trackers of the groves in view, or null when one of them doesn't say. */
  function trackersIn(ids) {
    const out = new Set();
    for (const id of ids) {
      const t = featuresOf(id).trackers;
      if (!t) return null;
      for (const x of t) out.add(x);
    }
    return out;
  }
  /** A grove that can't be read: unsupported (a contract this app doesn't read) or unavailable. */
  const downWord = (g) => (g.unsupported ? "unsupported" : "unavailable");
  let hideTerms = localStorageGet("gm.hideterms") === "1";
  let query = "";
  const seen = new Set(JSON.parse(localStorageGet("gm.seen") || "[]")); // finished panes already opened
  const saveSeen = () => localStorageSet("gm.seen", JSON.stringify([...seen]));
  const AVATARS = ["#5d7be0", "#2fa58f", "#e0834f", "#a06be0", "#d0587a", "#4fa3c7", "#b8963a", "#6aa84f"];
  const hue = (str) => {
    let h = 0;
    for (const c of str) h = (h * 31 + c.charCodeAt(0)) >>> 0;
    return AVATARS[h % AVATARS.length];
  };

  let lastBlocked = 0;
  function renderList() {
    // A pane that stopped being "done" is unread again the next time it finishes.
    for (const id of [...seen]) {
      const p = paneById(id);
      if (!p || p.status !== "done") seen.delete(id);
    }
    const blockedPanes = view.panes.filter((p) => p.agent && p.status === "blocked");
    // A blocked agent is counted by its pane; one whose pane the bridge can't see (a grove's
    // own herdr it can't reach, or doesn't read) is counted by its row.
    // A task with helpers can be blocked by one of them, whose pane isn't counted: then its row is.
    const rowWaits = (r) => (r.helpers ? (r.needsYou || r.agentTop === "blocked") && !grovePanes(r, view.panes).some((p) => p.status === "blocked") : (r.needsYou && r.agentTop !== "blocked") || (r.agentTop === "blocked" && !grovePanes(r, view.panes).length));
    const waiting = groveBoard ? groveBoard.rows.filter(rowWaits).length : 0;
    const blocked = blockedPanes.length + waiting;
    const badge = $("badge");
    badge.textContent = String(blocked);
    badge.hidden = !blocked;
    if (blocked > lastBlocked) buzz([15, 60, 15]);
    lastBlocked = blocked;

    const bar = LAYOUTS[layout];
    $("home-title").textContent = tab === "epic" ? epicKey : TITLES[tab];
    $("search").placeholder = tab === "tickets" ? "Search tickets…" : "Search worktrees and terminals…";
    document.querySelector(".search").hidden = tab === "repos" || tab === "epic";
    $("page-back").hidden = tab === "grove" || bar.includes(tab);
    $("tix").hidden = !(tab === "grove" && !bar.includes("tickets"));
    $("add").setAttribute("aria-label", tab === "repos" ? "Add repo" : tab === "tickets" ? "New ticket" : tab === "epic" ? "Add a step" : "Start work");
    $("tabbar").hidden = bar.length < 2;
    document.querySelectorAll("#tabbar [data-tab]").forEach((b) => {
      b.hidden = !bar.includes(b.dataset.tab);
      b.setAttribute("aria-selected", String(b.dataset.tab === tab));
    });
    renderFilters();
    renderGrovePick();

    const list = $("list");
    list.textContent = "";
    const q = query.trim().toLowerCase();
    const panes = view.panes.filter((p) => (q || !hideTerms || p.agent) && (!q || [p.name, p.agent, p.workspace, p.tab, p.title, p.cwd].filter(Boolean).join(" ").toLowerCase().includes(q)));
    if (tab === "tickets") return renderTickets(list, q);
    if (tab === "repos") return renderRepos(list);
    if (tab === "epic") return renderEpic(list);
    if (groveBoard || groveError) return renderGrove(list, panes, q);
    if (!panes.length) {
      const d = document.createElement("div");
      d.className = "empty";
      d.textContent = q ? "No terminal matches." : view.connected ? "No panes open in herdr." : "Waiting for herdr…";
      list.append(d);
      return;
    }
    for (const [status, label] of GROUPS) {
      const group = panes.filter((p) => (status === "unknown" ? !p.agent : p.agent && p.status === status));
      if (!group.length) continue;
      const g = document.createElement("div");
      g.className = "group";
      g.textContent = label;
      const card = document.createElement("div");
      card.className = "card";
      for (const p of group) card.append(row(p));
      list.append(g, card);
    }
  }
  // ---- the Grove tab: worktrees with their agent, ticket and PR (from `grove board --json`) ----
  const GROVE_GROUPS = [
    ["needs", "Needs you"],
    ["active", "Active"],
    ["in review", "In review"],
    ["parked", "Parked"],
    ["stale", "Stale"],
    ["done", "Done"],
    ["reviewed", "Reviewed"],
    ["removing", "Removing"],
  ];
  function noteVersion(v) {
    if (!v) return;
    bridgeVersion = v;
    if (loadedVersion === null) loadedVersion = v;
    else if (v !== loadedVersion) pendingReload = true;
    maybeReload();
  }
  // A new build is loaded when nothing is open, so a typed message is never lost.
  function maybeReload() {
    if (!pendingReload) return;
    if (current || !$("sheet").hidden) return void toast("A new version is ready. It loads when you are back at the list.", 6000);
    location.reload();
  }
  function setTab(t) {
    tab = t;
    localStorageSet("gm.tab", t);
    syncGrove();
    renderList();
    $("list").scrollTop = 0;
  }
  // The header says which grove a page shows: the picked one or "All groves" (the epic
  // page, its epic's grove). Hidden with one grove.
  function renderGrovePick() {
    // A group deleted (or left with one bridge) in Settings goes back to every grove.
    if (bridges && groveSel.startsWith(GROUP) && !selGroup()) pickGrove("all");
    renderMachines();
    const b = $("grove-pick");
    b.hidden = !multi();
    if (b.hidden) return;
    const group = tab === "epic" ? null : selGroup();
    const id = tab === "epic" ? epicGrove : oneGrove() ? groveSel : "";
    // A group says how many of its machines are online when not all of them are.
    const groupText = group && (group.down.length ? `${group.name} (${group.online}/${group.members.length} online)` : group.name);
    b.lastChild.textContent = id ? groveName(id) + (groveOf(id) && groveOf(id).error ? ` (${downWord(groveOf(id))})` : "") : group ? groupText : "All groves";
    b.style.setProperty("--gc", id ? groveColor(id) : "");
    b.disabled = tab === "epic";
    b.setAttribute("aria-label", id ? `In ${groveName(id)}. Change grove` : group ? `In the group ${groupText}. Change grove` : "All groves. Change grove");
  }
  function pickGrove(id) {
    groveSel = id;
    machineSel = "";
    localStorageSet("gm.grove", id);
  }
  // The machine chips: with a view over several bridges, one chip per machine (with its state)
  // narrows it to that machine's groves; "All machines" shows each of them again.
  function renderMachines() {
    const bar = $("machines");
    if (!bar) return;
    const show = multi() && spansMachines() && ["grove", "tickets", "repos"].includes(tab);
    const ids = show ? viewBridges() : [];
    if (machineSel && !ids.includes(machineSel)) machineSel = "";
    bar.hidden = !show;
    bar.textContent = "";
    if (!show) return;
    const byId = new Map(bridges.list().map((b) => [b.id, b]));
    for (const [k, label, b] of [["", "All machines", null], ...ids.map((id) => [id, (byId.get(id) || {}).name || id, byId.get(id)])]) {
      const c = el("button", "", label);
      if (b && b.status !== "online") {
        c.classList.add("down");
        c.append(el("small", "", ` · ${b.status === "old" ? "too old" : b.status === "connecting" ? "connecting" : "offline"}`));
      }
      c.setAttribute("aria-pressed", String(k === machineSel));
      c.onclick = () => ((machineSel = k), renderList());
      bar.append(c);
    }
  }
  function grovePickSheet() {
    openSheet((card) => {
      card.append(el("h2", "", "Which grove"));
      card.append(el("p", "hint", "Show one grove's worktrees, tickets and repos, a linked group's together, or all of them."));
      const menu = el("div", "menu");
      const pick = (id) => {
        pickGrove(id);
        closeSheet();
        renderList();
      };
      // Linked groups (#61), each opening its machines' groves together, with who is down.
      const linked = bridges ? bridges.groups().filter((g) => g.usable) : [];
      if (linked.length) {
        const all = el("button", "menu-item" + (groveSel === "all" ? " current" : ""));
        all.append(el("i", "grove-dot"), el("span", "", "All groves"));
        all.onclick = () => pick("all");
        menu.append(all, el("div", "group", "Linked groups"));
        const names = new Map(bridges.list().map((b) => [b.id, b.name]));
        for (const g of linked) {
          const b = el("button", "menu-item" + (groveSel === GROUP + g.id ? " current" : ""));
          b.append(el("i", "grove-dot group-dot"), el("span", "", g.name));
          b.append(el("small", "", g.members.map((m) => names.get(m) || m).join(" + ") + (g.down.length ? ` · ${g.down.map((d) => `${d.name} ${d.statusText.toLowerCase()}`).join(", ")}` : "")));
          b.onclick = () => pick(GROUP + g.id);
          menu.append(b);
        }
      }
      // With more than one bridge, each bridge's groves under its name and state.
      const heads = new Map(bridges && bridges.count > 1 ? bridges.list().map((b) => [b.id, `${b.name} · ${b.statusText}`]) : []);
      let lastBridge = "";
      for (const g of [...(linked.length ? [] : [{ id: "all", name: "All groves" }]), ...groves]) {
        if (g.bridge && heads.has(g.bridge) && g.bridge !== lastBridge) menu.append(el("div", "group", heads.get((lastBridge = g.bridge))));
        const b = el("button", "menu-item" + (g.id === groveSel ? " current" : ""));
        const dot = el("i", "grove-dot");
        if (g.id !== "all") dot.style.setProperty("--gc", groveColor(g.id));
        b.append(dot, el("span", "", g.name));
        if (g.error) b.append(el("small", "", `${g.unsupported ? "Unsupported" : "Unavailable"}: ${g.error}`));
        b.onclick = () => pick(g.id);
        menu.append(b);
      }
      card.append(menu);
    });
  }
  function syncGrove() {
    send({ t: tab === "repos" ? "grove.unwatch" : "grove.watch" });
    if (tab === "tickets") send({ t: "tickets.list" });
    if (tab === "repos") send({ t: "repos.list" });
    if (tab === "epic") send(withGrove(epicGrove, { t: "epic.get", epic: epicKey }));
  }
  function prChip(pr) {
    if (!pr) return null;
    const c = pr.checks || {};
    let text = `#${pr.number}`;
    let cls = "";
    if (pr.state === "MERGED") text += " merged";
    else if (pr.state === "CLOSED") text += " closed";
    else if (pr.draft) text += " draft";
    else if (pr.decision === "CHANGES_REQUESTED") (text += " changes"), (cls = "bad");
    else if (c.failed) (text += ` ✗${c.failed}`), (cls = "bad");
    else if (pr.decision === "APPROVED") (text += " approved"), (cls = "ok");
    else if (c.pending) (text += " ⋯"), (cls = "warn");
    else if (c.passed) (text += " ✓"), (cls = "ok");
    return { text, cls };
  }
  /** The checks of a PR as words: "2 passed, 1 failing, 1 pending", or "" when grove sent none (never guessed). */
  function prChecksText(pr) {
    const c = (pr && pr.checks) || {};
    const bits = [c.failed && `${c.failed} failing`, c.pending && `${c.pending} pending`, c.passed && `${c.passed} passed`].filter(Boolean);
    return bits.join(", ");
  }
  /** The review state of a PR as words; "" for a decision this app doesn't know (grove's JSON may grow). */
  function prReviewText(pr) {
    if (!pr || pr.state === "MERGED" || pr.state === "CLOSED") return "";
    return { APPROVED: "Approved", CHANGES_REQUESTED: "Changes requested", REVIEW_REQUIRED: "Review required" }[pr.decision] || "";
  }
  function groveGroup(r) {
    if (r.removing) return "removing";
    if (r.needsYou || r.agentTop === "blocked" || r.agentTop === "done") return "needs";
    return GROVE_GROUPS.some(([k]) => k === r.state) ? r.state : "active";
  }
  function grovePanes(r, panes) {
    return r.workspace ? panes.filter((p) => p.workspace_id === r.workspace) : [];
  }
  // ---- a task's helpers (`grove helper`): no row, pane or count of their own, only "3 helpers"
  // on their task and the list behind it. An older grove or bridge sends none.
  const helpersOf = (r) => r.helpers || [];
  const STAGES = { queued: "Waiting to start", working: "Working", waiting_leader: "Waiting for the task's agent", waiting_user: "Waiting for you", done: "Done", stopped: "Stopped" };
  /** A stage in plain words; one this app doesn't know is shown as it is. */
  const stageWords = (s) => STAGES[s] || s || "";
  const helperOpens = (h) => !!h.pane && h.stage !== "queued" && h.stage !== "stopped";
  /** {row, helper} for a helper's pane id, or null. */
  function helperAt(id) {
    for (const r of (groveBoard && groveBoard.rows) || []) {
      const h = helpersOf(r).find((x) => x.pane && x.pane === id);
      if (h) return { row: r, helper: h };
    }
    return null;
  }
  /** `view` is what the bridges sent less the helpers' panes: the session lists one while it waits at a prompt. */
  function applyView() {
    const ids = new Set(((groveBoard && groveBoard.rows) || []).flatMap((r) => helpersOf(r).map((h) => h.pane).filter(Boolean)));
    view = ids.size ? { ...allView, panes: allView.panes.filter((p) => !ids.has(p.pane_id)) } : allView;
  }
  /** A helper's pane as its chat or screen wants it: the session's while it lists it, else from the row. */
  function helperPane({ row: r, helper: h }) {
    const listed = allView.panes.find((p) => p.pane_id === h.pane);
    const status = listed ? listed.status : h.stage === "waiting_user" ? "blocked" : h.stage === "working" ? "working" : "idle";
    return { ...(listed || {}), pane_id: h.pane, name: h.name, workspace: r.folder, tab: "", grove: r.grove, agent: h.agent, agent_id: h.agent, status, chat: h.chat };
  }
  function helpersChip(r) {
    const n = helpersOf(r).length;
    const waits = helpersOf(r).some((h) => h.stage === "waiting_user");
    const chip = el("span", "chip small helpers" + (waits ? " warn" : ""), n === 1 ? "1 helper" : `${n} helpers`);
    chip.setAttribute("role", "button");
    chip.tabIndex = 0;
    return chip;
  }
  let helpersPaint = null; // redraws the helpers' list while it is open
  function helpersSheet(rowId) {
    const paint = () => {
      const r = groveBoard && groveBoard.rows.find((x) => x.id === rowId);
      if (!r || !helpersOf(r).length) return closeSheet();
      const card = $("sheet-card");
      card.textContent = "";
      card.append(el("h2", "", "Helpers"), el("p", "hint", r.folder));
      const menu = el("div", "menu helper-list");
      for (const h of helpersOf(r)) {
        const b = el("button", "menu-item");
        b.disabled = !helperOpens(h);
        b.append(el("span", "helper-name", h.name));
        if (h.task) b.append(el("small", "helper-task", h.task));
        const words = [stageWords(h.stage), h.merged ? "merged" : ""].filter(Boolean).join(" · ");
        if (words) b.append(el("small", "helper-stage" + (h.stage === "waiting_user" ? " waits" : ""), words));
        b.onclick = () => (closeSheet(), openPane(h.pane));
        menu.append(b);
      }
      const close = el("button", "btn", "Close");
      close.style.marginTop = "12px";
      close.style.width = "100%";
      close.onclick = closeSheet;
      card.append(menu, close);
    };
    openSheet(() => {});
    helpersPaint = paint;
    paint();
  }
  let openHelper = null; // {row, helper} while the open pane is a helper's, kept once it has ended
  /** The task's own agent's pane, for the way back from its helper. */
  function taskPane(at) {
    const r = ((groveBoard && groveBoard.rows) || []).find((x) => x.id === at.row.id) || at.row;
    const mine = grovePanes(r, view.panes);
    return mine.length ? urgent(mine).pane_id : "";
  }
  /** Under the pane's header: whose helper this is and the way back, or the task's own helpers. */
  function renderHelperBar() {
    const bar = $("helper-bar");
    const p = current && paneById(current);
    const now = current && helperAt(current);
    if (now) openHelper = now;
    const at = openHelper;
    bar.textContent = "";
    const row = !at && p && groveBoard && groveBoard.rows.find((r) => helpersOf(r).length && grovePanes(r, view.panes).some((x) => x.pane_id === current));
    bar.hidden = !at && !row;
    document.querySelector(".prompt-head").textContent = at ? `${at.helper.name} is waiting for you` : "Needs your answer";
    if (at) {
      const back = el("button", "link-btn", "‹ Back to the task");
      back.type = "button";
      back.onclick = () => {
        const id = taskPane(at);
        if (id) openPane(id);
        else leavePane();
      };
      bar.append(back, el("span", "", `${now ? "Helper of" : "Ended · helper of"} ${at.row.folder}`));
    } else if (row) {
      const chip = helpersChip(row);
      chip.onclick = () => helpersSheet(row.id);
      bar.append(chip);
    }
  }
  let toList = false; // the header's button leaves a helper for the list, not for its task
  function leavePane() {
    toList = true;
    history.back();
  }
  function groveRow(r, panes, nested) {
    const b = el("button", "row" + (nested ? " nested" : ""));
    const av = el("span", "avatar", (r.repo || "?").charAt(0).toUpperCase());
    av.style.setProperty("--av", hue(r.repo));
    const main = el("div", "row-main");
    const top = el("div", "row-top");
    top.append(el("span", "row-name", r.folder));
    if (r.epicBranch && r.epic && hasEpics(r.grove)) {
      // The integration branch: its chip opens the epic's plan (a span, as a button can't hold a button).
      // Only in a grove that has epics: elsewhere there is no plan to open.
      const chip = el("span", "chip small epic", r.epic);
      chip.setAttribute("role", "button");
      chip.setAttribute("aria-label", `Epic ${r.epic}: its plan`);
      chip.onclick = (e) => (e.stopPropagation(), openEpic(r.epic, r.grove));
      top.append(chip);
    }
    const badge = groveBadge(r.grove);
    if (badge) top.append(badge);
    const sub = el("div", "row-sub");
    const bits = [r.repo];
    if (r.ticket) bits.push(r.ticket + (r.ticketStatus ? " · " + r.ticketStatus : ""));
    if (r.agentTop && r.agentTop !== "-") bits.push(r.agent);
    sub.textContent = bits.join(" · ");
    main.append(top, sub);
    if (r.summary) {
      const t = el("div", "row-title2", r.summary);
      main.append(t);
    }
    // On a line of its own, so it never cuts the folder's name short.
    if (helpersOf(r).length) {
      const chip = helpersChip(r);
      chip.onclick = (e) => (e.stopPropagation(), helpersSheet(r.id));
      main.append(chip);
    }
    const end = el("span", "row-end");
    for (const pb of pluginBadges(r)) end.append(pb);
    const chip = prChip(r.pr);
    if (chip) {
      const pc = el("span", "chip small " + chip.cls, chip.text);
      if (safeUrl(r.pr.url)) {
        // Opens the PR on GitHub (a span, as a button can't hold a button), not the agent.
        pc.classList.add("link");
        pc.setAttribute("role", "link");
        pc.setAttribute("aria-label", `Open PR #${r.pr.number} on GitHub`);
        pc.onclick = (e) => (e.stopPropagation(), window.open(r.pr.url, "_blank", "noopener"));
      }
      end.append(pc);
    }
    if (r.agentTop === "blocked" || r.needsYou) end.append(el("span", "chip", "Needs you"));
    else if (r.agentTop === "working") {
      const sp = el("span", "spinner");
      sp.setAttribute("aria-label", "Working");
      end.append(sp);
    }
    b.append(av, main, end);
    b.onclick = () => {
      const mine = grovePanes(r, panes);
      if (mine.length) openPane(urgent(mine).pane_id);
      else groveSheet(r, panes);
    };
    b.oncontextmenu = (e) => {
      e.preventDefault();
      groveSheet(r, panes);
    };
    return b;
  }
  // ---- grove plugins (#57): what a grove's plugins say, drawn; their actions, sent as plugin.do.
  // The bridge reads each plugin and checks every action against what it declared; the app only
  // draws what comes (a grove without plugins sends nothing of them, and nothing here shows).
  const safeUrl = (u) => typeof u === "string" && /^https?:\/\//i.test(u);
  /** A grove's plugins that can run, as the bridge sent them. */
  const pluginsOf = (id) => ((groveOf(id) || {}).plugins || []).filter((p) => p.available);
  const TONE = { info: "", attention: "warn", warn: "bad" };
  function pluginBadges(r) {
    return (r.plugins || []).flatMap((pl) =>
      (pl.badges || []).map((b) => {
        const c = el("span", "chip small plugin " + (TONE[b.tone] || ""), b.text);
        c.title = pl.name;
        return c;
      }),
    );
  }
  const pluginAsks = new Map(); // plugin.do id -> {label}
  function renderPluginPanels(list) {
    for (const g of groves) {
      if (!inSel({ grove: g.id }) || g.error) continue;
      for (const pv of g.plugins || []) {
        const title = ((pv.panel && pv.panel.title) || pv.name) + where(g.id);
        // Not installed, or a contract we don't read: said once, where its panel would be.
        if (!pv.available) {
          list.append(el("div", "note", `${pv.name}${where(g.id)} isn't available: ${pv.why}`));
          continue;
        }
        if (pv.error) list.append(el("div", "note", pv.error));
        const globals = pv.actions.filter((a) => a.scope === "global");
        const items = (pv.panel && pv.panel.items) || [];
        if (!items.length && !globals.length) continue;
        const head = el("div", "group", title);
        if (globals.length) {
          const b = el("button", "link-btn", globals.length === 1 ? globals[0].label : "Actions");
          b.onclick = () => (globals.length === 1 ? pluginAct(g.id, pv, globals[0]) : pluginMenu(g.id, pv, pv.name, globals));
          head.append(b);
        }
        list.append(head);
        const card = el("div", "card plugin-panel");
        for (const it of items) {
          const b = el("button", "row");
          const main = el("div", "row-main");
          main.append(el("div", "row-top", it.title));
          if (it.subtitle) main.append(el("div", "row-sub", it.subtitle));
          b.append(main);
          b.onclick = () => pluginItemSheet(g.id, pv, it);
          card.append(b);
        }
        if (items.length) list.append(card);
      }
    }
  }
  function pluginItemSheet(grove, pv, it) {
    const acts = it.actions.map((id) => pv.actions.find((a) => a.id === id)).filter(Boolean);
    if (safeUrl(it.url) && !acts.length) return void window.open(it.url, "_blank", "noopener");
    openSheet((card) => {
      card.append(el("h2", "", it.title));
      card.append(el("p", "hint", [pv.name + where(grove), it.subtitle].filter(Boolean).join(" · ")));
      if (safeUrl(it.url)) {
        const top = el("div", "sheet-actions");
        const a = el("a", "btn primary", "Open");
        a.href = it.url;
        a.target = "_blank";
        a.rel = "noopener";
        top.append(a);
        card.append(top);
      }
      const menu = el("div", "menu");
      for (const a of acts) {
        const b = el("button", "menu-item", a.label + (a.args.length || a.confirm ? "…" : ""));
        b.onclick = () => pluginAct(grove, pv, a);
        menu.append(b);
      }
      if (menu.children.length) card.append(menu);
      const close = el("button", "btn", "Close");
      close.style.marginTop = "12px";
      close.style.width = "100%";
      close.onclick = closeSheet;
      card.append(close);
    });
  }
  function pluginMenu(grove, pv, title, acts) {
    openSheet((card) => {
      card.append(el("h2", "", title + where(grove)));
      const menu = el("div", "menu");
      for (const a of acts) {
        const b = el("button", "menu-item", a.label + (a.args.length || a.confirm ? "…" : ""));
        b.onclick = () => pluginAct(grove, pv, a);
        menu.append(b);
      }
      card.append(menu);
    });
  }
  /** Asks for an action's args (if it has any) and its confirmation (if it asks one), then sends it. */
  async function pluginAct(grove, pv, a, row, rowName) {
    let args = {};
    if (a.args.length) {
      args = await new Promise((res) =>
        openSheet(
          (card) => {
            card.append(el("h2", "", a.label));
            card.append(el("p", "hint", [pv.name + where(grove), rowName].filter(Boolean).join(" · ")));
            const get = [];
            for (const x of a.args) {
              if (x.type === "enum") {
                card.append(el("label", "", x.label + (x.required ? "" : " (optional)")));
                let v = x.required ? x.options[0] : "";
                segment(card, [...(x.required ? [] : [["", "None"]]), ...x.options.map((o) => [o, o])], v, (k) => (v = k));
                get.push(() => [x, v]);
              } else {
                const f = fieldIn(card, x.label + (x.required ? "" : " (optional)"), "");
                get.push(() => [x, f.value.trim()]);
              }
            }
            const actions = el("div", "sheet-actions");
            const no = el("button", "btn", "Cancel");
            const go = el("button", "btn primary", a.confirm ? "Next" : a.label);
            no.onclick = () => (res(null), closeSheet());
            go.onclick = () => {
              const out = {};
              for (const g of get) {
                const [x, v] = g();
                if (!v && x.required) return toast(`${x.label} is needed.`);
                if (v) out[x.name] = v;
              }
              res(out);
              closeSheet();
            };
            actions.append(no, go);
            card.append(actions);
          },
          () => res(null),
        ),
      );
      if (!args) return;
    }
    if (a.confirm && !(await askConfirm(a.label + (rowName ? ` · ${rowName}` : ""), a.confirm, a.label))) return;
    closeSheet();
    const id = String(Date.now());
    pluginAsks.set(id, { label: a.label, name: pv.name });
    send(withGrove(grove, { t: "plugin.do", id, plugin: pv.id, action: a.id, ...(row ? { row } : {}), ...(Object.keys(args).length ? { args } : {}) }));
    toast("Working…", 30000);
  }
  /** The plugin's answer, as it gave it; a link it returned is offered to open. */
  function pluginResult(m) {
    const ask = pluginAsks.get(m.id) || { label: m.action, name: m.plugin };
    pluginAsks.delete(m.id);
    buzz(m.ok ? [8, 40, 12] : [30, 50, 30]);
    const text = m.message || (m.ok ? "Done." : `${ask.name} didn't do it.`);
    if (!safeUrl(m.url)) return toast(text);
    $("closed").hidden = true; // the "Working…" toast: the sheet answers instead
    openSheet((card) => {
      card.append(el("h2", "", ask.label));
      card.append(el("p", m.ok ? "hint" : "hint bad", text));
      const row = el("div", "sheet-actions");
      const a = el("a", "btn primary", "Open");
      a.href = m.url;
      a.target = "_blank";
      a.rel = "noopener";
      a.onclick = () => closeSheet();
      const c = el("button", "btn", "Close");
      c.onclick = closeSheet;
      row.append(a, c);
      card.append(row);
    });
  }
  // ---- haptics and in-app dialogs ----------------------------------------------
  let haptics = localStorageGet("gm.haptics") !== "0";
  const buzz = (pattern) => {
    if (haptics && navigator.vibrate) {
      try {
        navigator.vibrate(pattern);
      } catch {}
    }
  };
  function askConfirm(title, text, yes = "OK", danger = false) {
    return new Promise((res) => {
      openSheet(
        (card) => {
          card.append(el("h2", "", title));
          if (text) card.append(el("p", "hint", text));
          const row = el("div", "sheet-actions");
          const no = el("button", "btn", "Cancel");
          const go = el("button", "btn " + (danger ? "danger" : "primary"), yes);
          no.onclick = () => (res(false), closeSheet());
          go.onclick = () => (res(true), closeSheet());
          row.append(no, go);
          card.append(row);
        },
        () => res(false),
      );
    });
  }
  function askText(title, value, yes = "OK", hint = "") {
    return new Promise((res) => {
      openSheet(
        (card) => {
          card.append(el("h2", "", title));
          if (hint) card.append(el("p", "hint", hint));
          const area = el("textarea");
          area.className = "area";
          area.rows = 5;
          area.value = value || "";
          card.append(area);
          const row = el("div", "sheet-actions");
          const no = el("button", "btn", "Cancel");
          const go = el("button", "btn primary", yes);
          no.onclick = () => (res(null), closeSheet());
          go.onclick = () => (res(area.value.trim() || null), closeSheet());
          row.append(no, go);
          card.append(row);
        },
        () => res(null),
      );
    });
  }
  function askModel(current) {
    return new Promise((res) => {
      openSheet(
        (card) => {
          card.append(el("h2", "", "Switch model"));
          card.append(el("p", "hint", current ? `Now: ${current}. Types /model into the agent when it is idle.` : "Types /model into the agent when it is idle."));
          const pick = (v) => (res(v), closeSheet());
          const menu = el("div", "menu");
          for (const [label, v] of [["Opus", "opus"], ["Sonnet", "sonnet"], ["Haiku", "haiku"]]) {
            const b = el("button", "menu-item", label);
            b.onclick = () => pick(v);
            menu.append(b);
          }
          card.append(menu);
          const other = fieldIn(card, "Or a model id", "");
          const go = el("button", "btn", "Use this id");
          go.style.marginTop = "12px";
          go.onclick = () => (other.value.trim() ? pick(other.value.trim()) : toast("Type a model id."));
          card.append(go);
        },
        () => res(null),
      );
    });
  }
  function fieldIn(card, label, value) {
    card.append(el("label", "", label));
    const f = el("input");
    f.type = "text";
    f.value = value || "";
    f.autocapitalize = "off";
    f.autocomplete = "off";
    f.spellcheck = false;
    card.append(f);
    return f;
  }
  function segment(card, options, value, onPick) {
    const seg = el("div", "seg");
    for (const [k, label] of options) {
      const b = el("button", k === value ? "on" : "", label);
      b.onclick = () => {
        seg.querySelectorAll("button").forEach((x) => x.classList.remove("on"));
        b.classList.add("on");
        onPick(k);
      };
      seg.append(b);
    }
    card.append(seg);
    return seg;
  }
  function switchRow(card, title, sub, on, onToggle) {
    const row = el("div", "setting");
    const l = el("div");
    l.append(el("span", "", title));
    if (sub) l.append(el("small", "", sub));
    const sw = el("button", "switch");
    sw.setAttribute("role", "switch");
    sw.setAttribute("aria-checked", String(on));
    sw.onclick = () => {
      on = !on;
      sw.setAttribute("aria-checked", String(on));
      onToggle(on);
    };
    row.append(l, sw);
    card.append(row);
  }

  // ---- a worktree's sheet ----------------------------------------------------------
  function groveSheet(r, panes) {
    openSheet((card) => {
      card.append(el("h2", "", r.folder));
      card.append(el("p", "hint", [multi() ? `In ${groveName(r.grove)}` : "", r.repo, r.branch !== r.folder ? r.branch : ""].filter(Boolean).join(" · ")));
      const g = (fields) => withGrove(r.grove, { repo: r.repo, folder: r.folder, ...fields });
      if (r.summary) card.append(el("p", "", r.summary));
      const kv = (k, v) => {
        if (!v) return;
        const row = el("div", "kv");
        row.append(el("span", "", k), el("b", "", v));
        card.append(row);
      };
      kv("State", r.state || "…");
      kv("Agent", r.agentTop && r.agentTop !== "-" ? r.agent : "no workspace open");
      kv("Ticket", r.ticket ? r.ticket + (r.ticketStatus ? " · " + r.ticketStatus : "") : "");
      const chip = prChip(r.pr);
      kv("PR", chip ? chip.text : "");
      if (r.pr && r.pr.state === "OPEN") {
        kv("Checks", prChecksText(r.pr));
        kv("Review", prReviewText(r.pr));
      }
      kv("Git", [r.ahead ? `${r.ahead} ahead` : "", r.behind ? `${r.behind} behind` : "", r.dirty ? `${r.dirty} uncommitted` : ""].filter(Boolean).join(", ") || "clean");
      kv("Model", r.model);
      kv("Base", r.base && r.base !== "main" ? r.base : "");
      kv("Path", r.path);
      const mine = grovePanes(r, panes);
      const own = groveOf(r.grove);
      if (r.epic && !hasEpics(r.grove)) card.append(el("p", "hint", `${r.epic}'s plan can't be shown: ${epicsOff(r.grove)}.`));
      if (!mine.length && own && own.herdrError && r.workspace)
        card.append(el("p", "hint", `Its agent runs in ${own.name}'s own herdr, which the bridge can't reach: ${own.herdrError}`));
      else if (!mine.length && own && !own.herdr && r.agentTop && r.agentTop !== "-")
        card.append(el("p", "hint", `Its agent runs in ${own.name}'s own herdr, which this bridge doesn't show: open it there.`));
      const top = el("div", "sheet-actions");
      if (mine.length) {
        const b = el("button", "btn primary", "Open agent");
        b.onclick = () => (closeSheet(), openPane(urgent(mine).pane_id));
        top.append(b);
      }
      const link = (text, url) => {
        const a = el("a", "btn", text);
        a.href = url;
        a.target = "_blank";
        a.rel = "noopener";
        top.append(a);
      };
      if (r.pr && r.pr.url) link("PR", r.pr.url);
      if (r.ticketUrl) link("Ticket", r.ticketUrl);
      // Each plugin's links for this worktree, as it labelled them.
      for (const pl of r.plugins || []) for (const l of pl.links || []) if (safeUrl(l.url)) link(l.label, l.url);
      if (top.children.length) card.append(top);

      const menu = el("div", "menu");
      const item = (label, fn, cls = "") => {
        const b = el("button", "menu-item " + cls, label);
        b.onclick = fn;
        menu.append(b);
      };
      const working = mine.length && r.kind !== "review" && r.kind !== "main";
      if (working)
        item("Finish: rebase, push and open the PR", async () => {
          if (!(await askConfirm(`Finish ${r.folder}${where(r.grove)}?`, "Types /finish-ticket into its agent: it rebases, pushes and opens the PR.", "Finish"))) return;
          send({ t: "send", id: reqId++, pane: urgent(mine).pane_id, text: "/finish-ticket", submit: true, clear: true });
          buzz([8, 40, 12]);
          toast("Told the agent to finish.");
        });
      if (working)
        item("Switch model…", async () => {
          const v = await askModel(r.model);
          if (v) groveDo("model", g({ model: v }));
        });
      const n = r.nudge;
      if (n && n.reviewers.length && !/approved|changes/i.test(n.review))
        item("Nudge the reviewers…", async () => {
          const who = n.reviewers.map((x) => "@" + x).join(" ");
          const draft = `${who} a gentle nudge: this PR has been waiting on review${n.waitingDays ? ` for ${n.waitingDays} working day${n.waitingDays === 1 ? "" : "s"}` : " a little while"}. Could you take a look when you get a chance? Thanks!`;
          const text = await askText("Nudge on #" + n.number, draft, "Post comment", "Posts this as a comment on the PR, which notifies the reviewers.");
          if (text) groveDo("nudge", withGrove(r.grove, { repo: r.repo, number: n.number, message: text }));
        });
      if (r.epic && hasEpics(r.grove)) item(`Epic ${r.epic}: its plan`, () => (closeSheet(), openEpic(r.epic, r.grove)));
      // The row actions each available plugin of its grove declared; the plugin decides the rest.
      for (const pv of pluginsOf(r.grove)) for (const a of pv.actions.filter((x) => x.scope === "row")) item(`${a.label}${pluginsOf(r.grove).length > 1 ? ` (${pv.name})` : ""}…`, () => pluginAct(r.grove, pv, a, `${r.repo}/${r.folder}`, r.folder));
      // Only where the row's grove has handoff; grove checks the rest once asked.
      if (hasHandoff(r.grove) && r.kind !== "review" && r.kind !== "main") item("Continue on another machine…", () => continueSheet(r));
      if (mine.length && r.state === "in review") item("Park: close its workspace", () => (closeSheet(), groveDo("close", g())));
      if (!mine.length && r.kind !== "review") item(`Open its workspace${where(r.grove)}`, () => (closeSheet(), groveDo("open", g())));
      if (r.running) item("Stop what's running", () => (closeSheet(), groveDo("stop", g())));
      if (r.kind !== "main")
        item(
          "Remove the worktree…",
          async () => {
            if (await askConfirm(`Remove ${r.folder}${where(r.grove)}?`, "grove refuses unless it is merged and clean, and never forces.", "Remove", true)) groveDo("remove", g());
          },
          "danger",
        );
      if (menu.children.length) card.append(menu);
      const close = el("button", "btn", "Close");
      close.style.marginTop = "12px";
      close.style.width = "100%";
      close.onclick = closeSheet;
      card.append(close);
    });
  }
  // ---- Continue on another machine (#48): `handoff` in the row's grove (committed and pushed?
  // grove changes nothing), then `continue` with grove's printed command in a grove picked from
  // any bridge. The app passes grove's command on as it came and shows grove's refusal as printed.
  function continueSheet(r) {
    openSheet((card) => {
      card.append(el("h2", "", `Continue ${r.folder} on another machine`));
      card.append(el("p", "hint", `Its branch goes through origin. Nothing${where(r.grove)} is committed, pushed or stopped.`));
      const note = fieldIn(card, "What is left (optional): the next agent is told", "");
      const row = el("div", "sheet-actions");
      const go = el("button", "btn primary", "Check it can move");
      go.onclick = () => {
        const id = groveDo("handoff", withGrove(r.grove, { repo: r.repo, folder: r.folder, note: note.value.trim() }));
        handoffAsks.set(id, r);
        openSheet((c) => {
          c.append(el("h2", "", `Continue ${r.folder} on another machine`));
          c.append(el("p", "hint", `grove is checking that ${r.folder} is committed and pushed…`));
        });
      };
      const c = el("button", "btn", "Cancel");
      c.onclick = closeSheet;
      row.append(go, c);
      card.append(row);
    });
  }
  function continueAnswer(r, m) {
    if ($("sheet").hidden) return; // closed meanwhile: the toast said what grove said
    const doc = m.ok && m.handoff && Array.isArray(m.handoff.command) ? m.handoff : null;
    const targets = groves.filter((x) => x.id !== r.grove && hasHandoff(x.id));
    let target = targets.length ? targets[0].id : "";
    const render = () =>
      openSheet((card) => {
        card.append(el("h2", "", `Continue ${r.folder} on another machine`));
        const out = el("p", doc ? "hint" : "hint bad", m.out || (doc ? "" : "grove refused."));
        out.style.whiteSpace = "pre-wrap";
        card.append(out);
        const row = el("div", "sheet-actions");
        if (!doc) {
          const again = el("button", "btn primary", "Check again");
          again.onclick = () => continueSheet(r);
          row.append(again);
        } else if (!targets.length) {
          card.append(el("p", "hint", "No other grove can take it: the other machine's grove needs grove handoff (update grove there), and its bridge must be in this app's list."));
        } else {
          card.append(el("label", "", "Continue in"));
          segment(card, targets.map((x) => [x.id, x.name]), target, (id) => ((target = id), render()));
          const go = el("button", "btn primary", `Continue in ${groveName(target)}`);
          go.onclick = () => (closeSheet(), groveDo("continue", withGrove(target, { command: doc.command })));
          row.append(go);
        }
        const c = el("button", "btn", doc ? "Cancel" : "Close");
        c.onclick = closeSheet;
        row.append(c);
        card.append(row);
      });
    render();
  }
  // Ask the bridge to run one grove action; it answers with grove.result.
  function groveDo(action, fields) {
    const id = String(Date.now());
    send({ t: "grove.do", id, action, ...fields });
    toast("Working…", 90000);
    return id;
  }

  // ---- Start work: a quick change, a ticket, a ticket picked from the tracker, a PR to review ----
  let lastRepo = "";
  let pickPaint = null;
  /** Start work's groves: those in view first (the group's, or the machine's), then the rest. */
  const groveInView = (g) => !multi() || (oneGrove() ? g.id === groveSel : inScope(g));
  const startGroves = () => [...groves.filter(groveInView), ...groves.filter((g) => !groveInView(g))];
  function startGrove() {
    if (oneGrove()) return groveSel;
    if (groveSel === "all" && !machineSel) return "";
    const usable = groves.filter((g) => groveInView(g) && !g.error);
    return usable.length === 1 ? usable[0].id : "";
  }
  function groveStart(mode0, repo0, grove0) {
    send({ t: "tickets.list" });
    let mode = mode0 || "quick";
    // With more than one grove, the grove comes first: the one picked in the header, or none
    // until you choose (the same repo can be in both, so it is never guessed). A view that holds
    // one usable grove (a group, or a machine chip, with only one) starts with it.
    let grove = grove0 || (multi() ? startGrove() : groves[0] ? groves[0].id : "");
    const render = () =>
      openSheet(
        (card) => {
          pickPaint = null;
          card.append(el("h2", "", "Start work" + (multi() && grove ? where(grove) : "")));
          if (multi()) {
            card.append(el("label", "", "Grove"));
            segment(card, startGroves().map((g) => [g.id, g.name]), grove, (id) => ((grove = id), render()));
          }
          // Tickets only with a tracker to take them from: the chosen grove's (any, before one is chosen).
          const gh = !grove || hasTracker(grove, "github");
          const jira = !grove || hasTracker(grove, "jira");
          const modes = [["quick", "Quick"], ...(gh || jira ? [["ticket", "Ticket"], ["issue", "From tracker"]] : []), ["review", "Review PR"]];
          if (!modes.some(([k]) => k === mode)) mode = "quick";
          const seg = el("div", "seg");
          for (const [k, label] of modes) {
            const b = el("button", k === mode ? "on" : "", label);
            b.onclick = () => ((mode = k), render());
            seg.append(b);
          }
          card.append(seg);
          const ticketHint = gh && jira ? "A GitHub issue (GH-12 or #12) or a Jira key (PROJ-123)." : gh ? "A GitHub issue: GH-12 or #12." : "A Jira key, like PROJ-123.";
          const issueHint = gh && jira ? "Pick an open GitHub issue or Jira ticket, or file a new issue." : gh ? "Pick an open GitHub issue, or file a new one." : "Pick an open Jira ticket.";
          card.append(el("p", "hint", { quick: "A change with no ticket. Still a PR.", ticket: ticketHint, issue: issueHint, review: "Check out someone else's PR, read-only." }[mode]));
          if (!gh && !jira) card.append(el("p", "hint", `No tickets${where(grove) || " here"}: none of its repos tracks work in GitHub Issues or Jira.`));
          const ofGrove = (x) => !grove || !x.grove || x.grove === grove;
          const repos = ticketsDoc && ticketsDoc.repos ? [...new Set(ticketsDoc.repos.filter(ofGrove).map((r) => r.name))] : [...new Set((groveBoard ? groveBoard.rows : []).filter(ofGrove).map((r) => r.repo))];
          const repo = fieldIn(card, "Repo", repo0 || (repos.includes(lastRepo) ? lastRepo : "") || repos[0] || "");
          repo.setAttribute("list", "grove-repos");
          const dl = el("datalist");
          dl.id = "grove-repos";
          for (const r of repos) dl.append(Object.assign(el("option"), { value: r }));
          card.append(dl);
          const go = (label, fn) => {
            const row = el("div", "sheet-actions");
            const b = el("button", "btn primary", label + (grove ? where(grove) : ""));
            b.onclick = () => {
              if (multi() && !grove) return toast("Pick a grove first.");
              lastRepo = repo.value.trim();
              if (!lastRepo) return toast("Pick a repo.");
              fn(lastRepo);
            };
            const c = el("button", "btn", "Cancel");
            c.onclick = closeSheet;
            row.append(b, c);
            card.append(row);
          };
          const run = (action, fields) => (closeSheet(), groveDo(action, withGrove(grove, fields)));
          if (mode === "quick") {
            const name = fieldIn(card, "Name (letters, digits, hyphens)", "");
            go("Start", (r) => (name.value.trim() ? run("new-quick", { repo: r, name: name.value.trim() }) : toast("Give it a name.")));
          } else if (mode === "ticket") {
            const key = fieldIn(card, "Ticket", "");
            const name = fieldIn(card, "Short name (optional)", "");
            go("Start", (r) => (key.value.trim() ? run("new-ticket", { repo: r, key: key.value.trim(), name: name.value.trim() }) : toast("Give a ticket.")));
          } else if (mode === "review") {
            const n = fieldIn(card, "PR number", "");
            n.inputMode = "numeric";
            go("Check out", (r) => (/^\d+$/.test(n.value.trim()) ? run("new-review", { repo: r, number: n.value.trim() }) : toast("A PR number is digits.")));
          } else {
            trackerMode(card, repo, go, run, grove, gh);
          }
        },
        () => (pickPaint = null),
      );
    render();
  }
  function trackerMode(card, repo, go, run, grove, gh) {
    // A ticket is started in a grove: the same ticket started in the other grove is still open here.
    const at = (g, r, key) => `${g || ""} ${r} ${key}`;
    const started = new Set((groveBoard ? groveBoard.rows : []).map((r) => at(r.grove, r.repo, r.ticket)));
    const list = el("div", "pick");
    let chosen = null;
    const paint = () => {
      list.textContent = "";
      const items = ((ticketsDoc && ticketsDoc.tickets) || []).filter((t) => t.repo === repo.value.trim() && (!grove || t.grove === grove) && !started.has(at(t.grove, t.repo, t.key)));
      if (!ticketsDoc) list.append(el("div", "hint", "Reading the tracker…"));
      else if (!items.length) list.append(el("div", "hint", "No open ticket without a worktree in this repo."));
      for (const t of items) {
        const b = el("button", "pick-row" + (chosen === t.start ? " on" : ""));
        b.append(el("span", "", t.title), el("small", "", `${t.key}${t.source === "jira" && t.status ? " · " + t.status : ""}${t.labels.length ? " · " + t.labels.join(", ") : ""}`));
        b.onclick = () => ((chosen = t.start), paint());
        list.append(b);
      }
    };
    repo.oninput = paint;
    pickPaint = paint;
    paint();
    card.append(list);
    const name = fieldIn(card, "Short name (optional)", "");
    go("Start as ticket", (r) => (chosen ? run("new-ticket", { repo: r, key: chosen, name: name.value.trim() }) : toast("Pick a ticket first.")));
    if (!gh) return; // filing a new issue is GitHub's: a grove with no GitHub-tracked repo has none to file
    card.append(el("label", "", "Not there? File a new GitHub issue"));
    const title = fieldIn(card, "Title", "");
    const body = el("textarea");
    body.rows = 3;
    body.className = "area";
    body.placeholder = "Details (optional)";
    card.append(body);
    const row = el("div", "sheet-actions");
    const f = el("button", "btn", "File and start" + (grove ? where(grove) : ""));
    f.onclick = () => {
      if (multi() && !grove) return toast("Pick a grove first.");
      if (!repo.value.trim() || !title.value.trim()) return toast("Give a repo and a title.");
      run("issue-new", { repo: repo.value.trim(), title: title.value.trim(), body: body.value, start: true, name: name.value.trim() });
    };
    row.append(f);
    card.append(row);
  }

  // ---- the Tickets page: open tickets of every tracked repo, GitHub and Jira ----
  function renderTickets(list, q) {
    if (!ticketsDoc) return list.append(el("div", "empty", "Reading the trackers…"));
    for (const e of ticketsDoc.errors) list.append(el("div", "note", e));
    // A grove in view whose repos track nothing says so, rather than showing an empty page.
    for (const id of viewGroves()) {
      const t = featuresOf(id).trackers;
      if (t && !t.includes("github") && !t.includes("jira")) list.append(el("div", "note", `No tickets${where(id) || " here"}: none of its repos tracks work in GitHub Issues or Jira.`));
    }
    // The same repo in two groves is two groups: a ticket is started in one grove or the other.
    const at = (g, repo, key) => `${g || ""} ${repo} ${key}`;
    const onBoard = new Map((groveBoard ? groveBoard.rows : []).filter((r) => r.ticket).map((r) => [at(r.grove, r.repo, r.ticket), r]));
    const rows = ticketsDoc.tickets.filter(
      (t) => inSel(t) && (ticketSource === "all" || t.source === ticketSource) && (!q || `${t.repo} ${t.key} ${t.title} ${t.status} ${t.labels.join(" ")}`.toLowerCase().includes(q)),
    );
    const byRepo = new Map();
    for (const t of rows) byRepo.set(at(t.grove, t.repo, ""), [...(byRepo.get(at(t.grove, t.repo, "")) || []), t]);
    for (const items of byRepo.values()) {
      const head = el("div", "group", items[0].repo + " ");
      const badge = groveBadge(items[0].grove);
      if (badge) head.append(badge);
      list.append(head);
      const card = el("div", "card");
      for (const t of items) {
        const b = el("button", "row");
        const main = el("div", "row-main");
        main.append(el("div", "row-top", t.title), el("div", "row-sub", `${t.key}${t.labels.length ? " · " + t.labels.join(", ") : ""}`));
        b.append(main);
        const end = el("span", "row-end");
        const started = onBoard.get(at(t.grove, t.repo, t.key));
        if (started) end.append(el("span", "chip small ok", "Started"));
        else if (t.source === "jira" && t.status) end.append(el("span", "chip small", t.status));
        if (end.children.length) b.append(end);
        b.onclick = () => (started ? groveSheet(started, view.panes) : ticketSheet(t));
        card.append(b);
      }
      list.append(card);
    }
    if (!byRepo.size) list.append(el("div", "empty", q ? "No ticket matches." : "No open tickets without a worktree. Tap + to start something."));
    const again = el("button", "link-btn center", "Refresh");
    again.onclick = () => send({ t: "tickets.list", force: true });
    list.append(again);
  }
  function ticketSheet(t) {
    openSheet((card) => {
      card.append(el("h2", "", t.title));
      card.append(el("p", "hint", `${multi() ? `In ${groveName(t.grove)} · ` : ""}${t.repo} · ${t.key}${t.status && t.source === "jira" ? " · " + t.status : ""}`));
      const name = fieldIn(card, "Short name for the worktree (optional)", "");
      const row = el("div", "sheet-actions");
      const go = el("button", "btn primary", "Start as ticket" + where(t.grove));
      go.onclick = () => (closeSheet(), groveDo("new-ticket", withGrove(t.grove, { repo: t.repo, key: t.start, name: name.value.trim() })));
      const quick = el("button", "btn", "Quick change");
      quick.onclick = () => {
        if (!name.value.trim()) return toast("A quick change needs a name.");
        closeSheet();
        groveDo("new-quick", withGrove(t.grove, { repo: t.repo, name: name.value.trim() }));
      };
      const a = el("a", "btn", "Open");
      a.href = t.url;
      a.target = "_blank";
      a.rel = "noopener";
      row.append(go, quick, a);
      card.append(row);
    });
  }

  // ---- the Repos page: what grove tracks and each repo's policy ----
  function renderRepos(list) {
    if (!reposDoc) return list.append(el("div", "empty", "Reading repos…"));
    if (reposDoc.error) list.append(el("div", "note", reposDoc.error));
    // One card per grove when they are shown together; each grove has its own repos and policy.
    const sections = multi() && !oneGrove() ? groves.filter(inScope).map((g) => [g.name, reposDoc.repos.filter((r) => r.grove === g.id)]) : [["Repos", reposDoc.repos.filter(inSel)]];
    for (const [label, repos] of sections) {
      if (!repos.length && sections.length > 1) continue;
      list.append(el("div", "group", label), reposCard(repos));
    }
    const again = el("button", "link-btn center", "Refresh");
    again.onclick = () => send({ t: "repos.list", force: true });
    list.append(again);
  }
  function reposCard(repos) {
    const card = el("div", "card");
    for (const r of repos) {
      const b = el("button", "row");
      const av = el("span", "avatar", r.name.charAt(0).toUpperCase());
      av.style.setProperty("--av", hue(r.name));
      const main = el("div", "row-main");
      main.append(el("div", "row-top", r.name), el("div", "row-sub", `${r.scope} · ${r.tracker === "none" ? "no tracker" : r.tracker} · ${r.defaultChange}`));
      b.append(av, main);
      if (r.directPush) {
        const end = el("span", "row-end");
        end.append(el("span", "chip small", "direct push"));
        b.append(end);
      }
      b.onclick = () => repoSheet(r);
      card.append(b);
    }
    return card;
  }
  function repoSheet(r) {
    const set = (key, value) => groveDo("policy-set", withGrove(r.grove, { repo: r.name, key, value }));
    openSheet((card) => {
      card.append(el("h2", "", r.name + where(r.grove)));
      card.append(el("p", "hint", `Policy from ${r.from}. Changes are saved by grove policy${where(r.grove)}.`));
      card.append(el("label", "", "Scope"));
      segment(card, [["work", "Work"], ["personal", "Personal"]], r.scope, (v) => set("scope", v));
      card.append(el("label", "", "A change starts as"));
      segment(card, [["quick", "Quick change"], ["ticket", "Ticket"]], r.defaultChange, (v) => set("defaultChange", v));
      switchRow(card, "Direct push", "A quick change may skip the PR", r.directPush, (v) => set("directPush", v));
      switchRow(card, "Auto review", "Check out PRs that ask for your review", r.autoReview, (v) => set("autoReview", v));
      const tracker = fieldIn(card, "Tracker (github:owner/name, jira:KEY or none)", r.tracker);
      const row = el("div", "sheet-actions");
      const save = el("button", "btn", "Save tracker");
      save.onclick = () => (tracker.value.trim() ? set("tracker", tracker.value.trim()) : toast("Type a tracker or none."));
      const work = el("button", "btn primary", "Start work here");
      work.onclick = () => groveStart(r.defaultChange === "ticket" ? "issue" : "quick", r.name, r.grove);
      row.append(work, save);
      card.append(row);
    });
  }
  function addRepoSheet() {
    let grove = multi() ? startGrove() : groves[0] ? groves[0].id : "";
    openSheet((card) => {
      card.append(el("h2", "", "Add a repo"));
      card.append(el("p", "hint", "Clones it under your dev folder and lists it in repos.local.json."));
      if (multi()) {
        card.append(el("label", "", "Grove"));
        segment(card, groves.map((g) => [g.id, g.name]), grove, (id) => (grove = id));
      }
      const name = fieldIn(card, "Name", "");
      const url = fieldIn(card, "Clone URL (optional: https://github.com/you/name.git)", "");
      const tracker = fieldIn(card, "Tracker (github:owner/name, jira:KEY, or leave empty)", "");
      let scope = "personal";
      let change = "quick";
      let direct = false;
      card.append(el("label", "", "Scope"));
      segment(card, [["work", "Work"], ["personal", "Personal"]], scope, (v) => (scope = v));
      card.append(el("label", "", "A change starts as"));
      segment(card, [["quick", "Quick change"], ["ticket", "Ticket"]], change, (v) => (change = v));
      switchRow(card, "Direct push", "A quick change may skip the PR", false, (v) => (direct = v));
      const row = el("div", "sheet-actions");
      const go = el("button", "btn primary", "Add repo");
      go.onclick = () => {
        if (multi() && !grove) return toast("Pick a grove first.");
        if (!name.value.trim()) return toast("Give the repo a name.");
        closeSheet();
        groveDo("add-repo", withGrove(grove, { repo: name.value.trim(), url: url.value.trim(), tracker: tracker.value.trim(), scope, defaultChange: change, directPush: direct }));
      };
      const c = el("button", "btn", "Cancel");
      c.onclick = closeSheet;
      row.append(go, c);
      card.append(row);
    });
  }

  // ---- the epic page: an epic's plan from `grove epic <EPIC> --json`, and its steps moved through grove ----
  // An epic lives in one grove (the one whose board showed it): its plan is read there and
  // its steps are moved there.
  function openEpic(key, grove) {
    if (!hasEpics(grove)) return void toast(`${key}'s plan can't be shown: ${epicsOff(grove)}.`);
    if (key !== epicKey || (grove || "") !== epicGrove) epicDoc = null;
    epicKey = key;
    epicGrove = grove || "";
    setTab("epic");
  }
  // The board's row for a worktree grove epic lists: its live agent state and panes.
  function epicTree(r) {
    const w = r.worktrees[0];
    const row = w && groveBoard ? groveBoard.rows.find((b) => (b.grove || "") === epicGrove && b.repo === w.repo && b.folder === w.folder) : null;
    return { w, row, panes: row ? grovePanes(row, view.panes) : [] };
  }
  function renderEpic(list) {
    const d = epicDoc;
    const again = el("button", "link-btn center", "Refresh");
    again.onclick = () => send(withGrove(epicGrove, { t: "epic.get", epic: epicKey, force: true }));
    if (!hasEpics(epicGrove)) return list.append(el("div", "note", `${epicKey}'s plan can't be shown: ${epicsOff(epicGrove)}.`));
    if (!d) return list.append(el("div", "empty", `Reading ${epicKey}${where(epicGrove)}…`));
    if (d.error) return list.append(el("div", "note", d.error), again);
    const p = d.plan;
    const next = Epic.nextStep(p);

    const head = el("div", "card epic-head");
    const title = el("div", "epic-title");
    title.append(el("b", "", p.summary || p.epic));
    if (p.status) title.append(el("span", "chip small", p.status));
    head.append(title);
    const kv = (k, v) => {
      if (!v) return;
      const row = el("div", "kv");
      row.append(el("span", "", k));
      row.append(typeof v === "string" ? el("b", "", v) : v);
      head.append(row);
    };
    if (multi()) kv("Grove", groveName(epicGrove));
    kv("Branch", p.branch || "none recorded yet");
    if (p.ahead != null) kv("Against main", `${p.ahead} ahead, ${p.behind} behind`);
    if (p.pr) {
      const a = el("a", "", [`#${p.pr.number} ${p.pr.state}`, p.pr.checks && `checks ${p.pr.checks}`].filter(Boolean).join(", "));
      a.href = p.pr.url;
      a.target = "_blank";
      a.rel = "noopener";
      const b = el("b");
      b.append(a);
      kv("Integration PR", b);
    }
    kv("Steps", `${p.done} of ${p.steps} done`);
    const meter = el("div", "meter");
    const fill = el("i");
    fill.style.width = `${p.steps ? Math.round((100 * p.done) / p.steps) : 0}%`;
    meter.append(fill);
    head.append(meter);
    const acts = el("div", "sheet-actions");
    if (next) {
      const go = el("button", "btn primary", `Start ${next.key}`);
      go.onclick = () => epicStart(p, next);
      acts.append(go);
    }
    const add = el("button", "btn", "Add a step");
    add.onclick = addStepSheet;
    acts.append(add);
    head.append(acts);
    list.append(head);

    const notes = [p.jiraWhy && `Jira not read: ${p.jiraWhy}`, p.prWhy && `GitHub not read: ${p.prWhy}`, p.herdrWhy && `herdr not read: ${p.herdrWhy}`, ...p.warnings];
    for (const n of notes.filter(Boolean)) list.append(el("div", "note", n));

    const steps = p.rows.filter((r) => !r.stray);
    const strays = p.rows.filter((r) => r.stray);
    for (const [label, rows] of [["Plan", steps], ["Also cut from the branch", strays]]) {
      if (!rows.length) continue;
      list.append(el("div", "group", label));
      const card = el("div", "card");
      rows.forEach((r, i) => card.append(epicRow(p, r, i, r === next)));
      list.append(card);
    }
    if (!p.rows.length) list.append(el("div", "empty", "No steps yet. Add one."));
    list.append(again);
  }
  function epicRow(p, r, i, isNext) {
    const { w, row, panes } = epicTree(r);
    const b = el("button", "row");
    const done = Epic.finished(r.status);
    const av = el("span", "avatar step" + (done ? " done" : isNext ? " next" : ""), r.stray ? "·" : done ? "✓" : String(i + 1));
    const main = el("div", "row-main");
    const top = el("div", "row-top");
    top.append(el("span", "row-name", r.key || (w && w.folder) || "?"));
    if (r.isBranchTicket) top.append(el("span", "chip small", "branch"));
    if (isNext) top.append(el("span", "chip small ok", "Next"));
    const agent = row ? (row.agentTop && row.agentTop !== "-" ? row.agent : "") : w && w.agent && w.agent !== "-" ? w.agent : "";
    main.append(top, el("div", "row-sub", [r.status, w ? agent || "no agent open" : ""].filter(Boolean).join(" · ")));
    if (r.summary) main.append(el("div", "row-title2", r.summary));
    if (r.waitsOn.length) {
      const waits = el("div", "row-waits", "waits on ");
      r.waitsOn.forEach((x, n) => {
        if (n) waits.append(", ");
        waits.append(el("span", Epic.finished(x.status) ? "" : "open", `${x.key} (${x.status})`));
      });
      main.append(waits);
    }
    const end = el("span", "row-end");
    const chip = Epic.prChip(r.pr);
    if (chip) end.append(el("span", "chip small " + chip.cls, chip.text));
    if (row && (row.agentTop === "blocked" || row.needsYou)) end.append(el("span", "chip", "Needs you"));
    else if (row && row.agentTop === "working") end.append(el("span", "spinner"));
    b.append(av, main, end);
    // A started step opens its agent, as its board row does; held, or with no agent, its sheet.
    b.onclick = () => (panes.length ? openPane(urgent(panes).pane_id) : stepSheet(p, r));
    b.oncontextmenu = (e) => (e.preventDefault(), stepSheet(p, r));
    return b;
  }
  function stepSheet(p, r) {
    const { w, row, panes } = epicTree(r);
    const open = new Set(p.open);
    const step = r.key && !r.isBranchTicket && !r.stray;
    openSheet((card) => {
      card.append(el("h2", "", r.key || (w && w.folder) || "Worktree"));
      card.append(el("p", "hint", [r.status, r.isBranchTicket ? "the integration branch's own ticket" : r.stray ? "cut from the branch, no step of the epic" : ""].filter(Boolean).join(" · ")));
      if (r.summary) card.append(el("p", "", r.summary));
      const kv = (k, v) => {
        if (!v) return;
        const x = el("div", "kv");
        x.append(el("span", "", k), el("b", "", v));
        card.append(x);
      };
      kv("Waits on", r.waitsOn.map((x) => `${x.key} (${x.status})`).join(", "));
      kv("Worktree", w ? w.folder + (w.elsewhere ? ` (in ${w.repo})` : "") : "not started");
      const pr = r.pr;
      kv("PR", pr ? [`#${pr.number} ${pr.state}`, pr.mergeable === "conflicting" && "conflicts", pr.checks && `checks ${pr.checks}`, pr.elsewhere && `goes to ${pr.base}`].filter(Boolean).join(", ") : "");
      const top = el("div", "sheet-actions");
      if (panes.length) {
        const b = el("button", "btn primary", "Open agent");
        b.onclick = () => (closeSheet(), openPane(urgent(panes).pane_id));
        top.append(b);
      }
      if (pr && pr.url) {
        const a = el("a", "btn", "PR");
        a.href = pr.url;
        a.target = "_blank";
        a.rel = "noopener";
        top.append(a);
      }
      if (top.children.length) card.append(top);
      const menu = el("div", "menu");
      const item = (label, fn, cls = "") => {
        const b = el("button", "menu-item " + cls, label);
        b.onclick = fn;
        menu.append(b);
      };
      // Offered where they make sense; grove checks each one again and refuses what it won't do.
      if (step && open.has(r.key) && !r.worktrees.length) item("Start this step…", () => epicStart(p, r));
      if (step && pr && pr.ghState === "OPEN") item("Merge its PR into the branch…", () => epicMerge(p, r));
      if (step && open.has(r.key)) item("Mark done: worked on the branch itself…", () => epicDone(p, r));
      if (row && !panes.length) item(`Open its workspace${where(row.grove)}`, () => (closeSheet(), groveDo("open", withGrove(row.grove, { repo: row.repo, folder: row.folder }))));
      if (menu.children.length) card.append(menu);
      const close = el("button", "btn", "Close");
      close.style.marginTop = "12px";
      close.style.width = "100%";
      close.onclick = closeSheet;
      card.append(close);
    });
  }
  async function epicStart(p, r) {
    const waits = Epic.openWaits(r);
    const text = `Cuts its worktree from ${p.branch || "the integration branch"}, moves ${r.key} to In Progress, and opens a workspace whose agent gets the step's brief.`;
    const heads = waits.length ? ` It waits on ${waits.map((x) => `${x.key} (${x.status})`).join(", ")}, not Done yet: grove will say so first.` : "";
    if (await askConfirm(`Start ${r.key}${where(epicGrove)}?`, text + heads, "Start")) epicDo("epic-start", { key: r.key });
  }
  async function epicMerge(p, r) {
    const text = `Merges #${r.pr.number} into ${p.branch} on GitHub (a merge commit, the step's branch kept), pulls the branch in its worktree, moves ${r.key} to Done and updates the integration PR's plan. grove refuses a draft, conflicts, failing checks or changes requested.`;
    if (await askConfirm(`Merge ${r.key} into the branch${where(epicGrove)}?`, text, "Merge")) epicDo("epic-merge", { key: r.key });
  }
  async function epicDone(p, r) {
    const text = `For a step done on the integration branch itself, with no PR of its own: grove moves ${r.key} to Done in Jira, nothing else.`;
    if (await askConfirm(`Mark ${r.key} done${where(epicGrove)}?`, text, "Mark done")) epicDo("epic-done", { key: r.key });
  }
  function addStepSheet() {
    openSheet((card) => {
      card.append(el("h2", "", `Add a step to ${epicKey}${where(epicGrove)}`));
      card.append(el("p", "hint", "grove creates it in Jira as a child of the epic: Backlog, assigned to you, labelled like the epic, with the template description. Write its detail in the epic's own tab."));
      const summary = fieldIn(card, "Summary", "");
      summary.autocapitalize = "sentences";
      const row = el("div", "sheet-actions");
      const go = el("button", "btn primary", "Add step");
      go.onclick = () => {
        if (!summary.value.trim()) return toast("Give the step a summary.");
        closeSheet();
        epicDo("epic-add", { summary: summary.value.trim() });
      };
      const c = el("button", "btn", "Cancel");
      c.onclick = closeSheet;
      row.append(go, c);
      card.append(row);
    });
  }
  // Runs an epic action through the bridge; its grove.result comes back to epicResult.
  const EPIC_VERB = { "epic-start": "Start", "epic-merge": "Merge", "epic-done": "Mark done", "epic-add": "Add" };
  function epicDo(action, fields) {
    const ask = withGrove(epicGrove, { action, epic: epicKey, ...fields });
    epicAsks.set(groveDo(action, ask), ask);
    openSheet((card) => {
      card.append(el("h2", "", `${EPIC_VERB[action]} ${ask.key || "a step"}`));
      const wait = el("p", "hint wait");
      wait.append(el("span", "spin"), `grove epic ${ask.epic} is on it…`);
      card.append(wait);
      const close = el("button", "btn", "Close");
      close.style.width = "100%";
      close.onclick = closeSheet;
      card.append(close);
    });
  }
  // grove's answer, in full; a refusal grove would lift with --anyway offers just that.
  function epicResult(ask, m) {
    const anyway = !m.ok && !ask.anyway && ask.action !== "epic-add" && /--anyway/.test(m.out || "");
    openSheet((card) => {
      card.append(el("h2", "", m.ok ? `${EPIC_VERB[ask.action]} ${ask.key || "a step"}: done` : anyway ? "grove asks first" : "grove refused"));
      card.append(Object.assign(el("pre", "out"), { textContent: m.out || (m.ok ? "Done." : "No output.") }));
      const row = el("div", "sheet-actions");
      if (anyway) {
        const go = el("button", "btn primary", `${EPIC_VERB[ask.action]} anyway`);
        const { action, ...fields } = ask;
        go.onclick = () => epicDo(action, { ...fields, anyway: true });
        row.append(go);
      }
      const c = el("button", "btn", anyway ? "Cancel" : "OK");
      c.onclick = closeSheet;
      row.append(c);
      card.append(row);
    });
  }

  // ---- filter chips under the search box ----
  function renderFilters() {
    const bar = $("filters");
    let chips = [];
    if (tab === "grove") chips = [["all", "All"], ["needs", "Needs you"], ["review", "In review"], ["done", "Done"]];
    if (tab === "tickets" && ticketsDoc) {
      // A chip per tracker the groves in view have: no Jira chip where no grove has Jira. A grove
      // that doesn't say which it has is judged by its tickets, as before.
      const kinds = trackersIn(viewGroves()) || new Set(ticketsDoc.tickets.map((t) => t.source));
      const offered = [["github", "GitHub"], ["jira", "Jira"]].filter(([k]) => kinds.has(k));
      if (!offered.some(([k]) => k === ticketSource)) ticketSource = "all";
      if (offered.length > 1) chips = [["all", "All"], ...offered];
    }
    bar.hidden = !chips.length;
    bar.textContent = "";
    const cur = tab === "grove" ? groveFilter : ticketSource;
    for (const [k, label] of chips) {
      const b = el("button", "", label);
      b.setAttribute("aria-pressed", String(k === cur));
      b.onclick = () => {
        if (tab === "grove") (groveFilter = k), localStorageSet("gm.gf", k);
        else ticketSource = k;
        renderList();
      };
      bar.append(b);
    }
  }
  function linkRow(title, sub, url, chipText) {
    const a = el("a", "row");
    a.href = url;
    a.target = "_blank";
    a.rel = "noopener";
    const main = el("div", "row-main");
    main.append(el("div", "row-top", title), el("div", "row-sub", sub));
    a.append(main);
    if (chipText) {
      const end = el("span", "row-end");
      end.append(el("span", "chip small", chipText));
      a.append(end);
    }
    return a;
  }
  function renderGrove(list, panes, q) {
    const add = (label, rows, extra) => {
      if (!rows.length) return;
      const head = el("div", "group", label);
      if (extra) head.append(extra);
      list.append(head);
      const card = el("div", "card");
      for (const x of rows) card.append(x);
      list.append(card);
    };
    if (groveError) list.append(el("div", "note", groveError + " Showing herdr's panes instead."));
    if (!groveBoard) {
      // No board to draw: the plain pane list, as the Inbox was.
      for (const [status, label] of GROUPS) {
        const group = panes.filter((p) => (status === "unknown" ? !p.agent : p.agent && p.status === status));
        if (group.length) add(label, group.map(row));
      }
      return;
    }
    // A grove that can't be read says why; the others are drawn as usual.
    for (const g of groves) if (g.error && inSel({ grove: g.id })) list.append(el("div", "note", `${g.name} ${g.unsupported ? "isn't supported" : "is unavailable"}: ${g.error}`));
    for (const n of groveBoard.notes || []) list.append(el("div", "note", n));
    const match = (r) => !q || [r.repo, r.folder, r.ticket, r.summary, r.agent, r.branch, r.pr && r.pr.title].filter(Boolean).join(" ").toLowerCase().includes(q);
    const inFilter = (r) => groveFilter === "all" || (groveFilter === "needs" && groveGroup(r) === "needs") || (groveFilter === "review" && r.state === "in review") || (groveFilter === "done" && (r.state === "done" || r.state === "reviewed"));
    const rows = groveBoard.rows.filter(inSel).filter(match).filter(inFilter);
    const all = groveFilter === "all";
    const pruneBtn = () => {
      const b = el("button", "link-btn", "Clean up");
      const one = oneGrove() ? groveSel : "";
      // A group or a machine chip prunes only its machines: each bridge in view prunes its groves.
      const narrowed = !one && multi() && (selGroup() || (machineSel && spansMachines()));
      const machines = narrowed ? viewBridges().filter((id) => !machineSel || id === machineSel) : [];
      const names = new Map((bridges ? bridges.list() : []).map((x) => [x.id, x.name]));
      b.onclick = async () => {
        const scope = !multi() ? "" : one ? where(one) : narrowed ? ` on ${machines.map((id) => names.get(id) || id).join(" and ")}` : " in every grove";
        if (!(await askConfirm(`Remove every finished worktree${scope}?`, "Removes each done and reviewed worktree, one at a time, as grove remove does. grove refuses any that aren't merged and clean.", "Remove them", true))) return;
        if (narrowed) for (const id of machines) groveDo("prune", { bridge: id });
        else groveDo("prune", withGrove(one, {}));
      };
      return b;
    };
    const claimed = new Set();
    for (const r of groveBoard.rows) for (const p of grovePanes(r, panes)) claimed.add(p.pane_id);
    // An epic's steps sit under its integration branch's row, whatever group they would be in.
    const { top, under } = Epic.nest(rows);
    const withSteps = (r) => [groveRow(r, panes), ...(under.get(r.id) || []).map((s) => groveRow(s, panes, true))];
    for (const [key, label] of GROVE_GROUPS) {
      add(label, top.filter((r) => groveGroup(r) === key).flatMap(withSteps), key === "done" || (key === "reviewed" && !rows.some((r) => r.state === "done")) ? pruneBtn() : null);
      if (key === "needs" && (all || groveFilter === "needs")) {
        add("To review", (groveBoard.reviews || []).filter(inScope).map((p) => linkRow(`${p.repo} #${p.number}`, `${p.title}${p.author ? " · " + p.author : ""}`, p.url, p.draft ? "draft" : "Review")));
      }
    }
    const known = new Set(groveBoard.rows.map((r) => r.pr && r.pr.url).filter(Boolean));
    if (all) add(
      "Your other PRs",
      (groveBoard.mine || []).filter((p) => !known.has(p.url) && inScope(p)).map((p) => linkRow(`${p.repo} #${p.number}`, p.title, p.url, p.failing ? "checks failing" : p.review === "none yet" ? "" : p.review)),
    );
    if (all && !q) renderPluginPanels(list);
    // A pane of no grove (the bridge's own herdr's) shows with any grove, but only on a machine in view.
    const loose = panes.filter((p) => !claimed.has(p.pane_id) && (!p.grove ? oneGrove() || inScope(p) : inSel(p)));
    if (all) add("Other agents", loose.filter((p) => p.agent).map(row));
    if (all && (q || !hideTerms)) add("Other terminals", loose.filter((p) => !p.agent).map(row));
    if (!list.children.length) list.append(el("div", "empty", q || !all ? "Nothing matches." : "No worktrees open. Tap + to start work."));
  }
  const URGENCY = { blocked: 0, done: 1, working: 2, idle: 3, unknown: 4 };
  const urgent = (panes) => [...panes].sort((x, y) => (URGENCY[x.status] ?? 4) - (URGENCY[y.status] ?? 4))[0];
  function row(p) {
    const b = document.createElement("button");
    b.className = "row";
    const av = document.createElement("span");
    av.className = "avatar" + (p.agent ? "" : " term");
    if (p.agent) {
      av.style.setProperty("--av", hue(p.workspace || p.name));
      av.textContent = (p.workspace || p.name || "?").trim().charAt(0).toUpperCase();
    } else {
      av.textContent = ">_";
    }
    const main = document.createElement("div");
    main.className = "row-main";
    const top = document.createElement("div");
    top.className = "row-top";
    const name = document.createElement("span");
    name.className = "row-name";
    name.textContent = p.agent ? p.workspace || p.name : p.title || p.workspace || p.name;
    top.append(name);
    const gb = groveBadge(p.grove);
    if (gb) top.append(gb);
    if (p.agent && p.title && p.title !== p.workspace) {
      const t = document.createElement("span");
      t.className = "row-title";
      t.textContent = p.title;
      top.append(t);
    }
    const sub = document.createElement("div");
    sub.className = "row-sub";
    sub.textContent = p.agent ? [p.agent, p.tab && p.tab !== "1" ? p.tab : ""].filter(Boolean).join(" · ") : p.workspace;
    main.append(top, sub);
    const end = document.createElement("span");
    end.className = "row-end";
    if (p.agent && p.status === "blocked") {
      const c = document.createElement("span");
      c.className = "chip";
      c.textContent = "Needs you";
      end.append(c);
    } else if (p.agent && p.status === "working") {
      const sp = document.createElement("span");
      sp.className = "spinner";
      sp.setAttribute("aria-label", "Working");
      end.append(sp);
    } else if (p.agent && p.status === "done" && !seen.has(p.pane_id)) {
      const d = document.createElement("span");
      d.className = "unread";
      d.setAttribute("aria-label", "Unread");
      end.append(d);
    }
    b.append(av, main, end);
    b.onclick = () => openPane(p.pane_id);
    return b;
  }

  // ---- sheets: new space, space menu, settings --------------------------------
  let sheetCancel = null;
  function openSheet(build, onCancel) {
    helpersPaint = null;
    sheetCancel = onCancel || null;
    const card = $("sheet-card");
    card.textContent = "";
    build(card);
    $("sheet").hidden = false;
  }
  function closeSheet() {
    $("sheet").hidden = true;
    const c = sheetCancel;
    sheetCancel = null;
    if (c) c();
    maybeReload();
  }
  function el(tag, cls, text) {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text != null) e.textContent = text;
    return e;
  }
  // Runs a bridge request and resolves with its answer (ok or error). Requests waiting
  // for their answers are kept by id, so several can be in flight at once.
  const answers = new Map();
  function request(msg) {
    return new Promise((resolve) => {
      const id = reqId++;
      const timer = setTimeout(() => done({ t: "error", message: "No answer from the bridge." }), 12000);
      function done(m) {
        clearTimeout(timer);
        answers.delete(id);
        if (m.t === "error" && /^unknown message/.test(m.message || "")) m.message = "The bridge on your computer is older than this app. Restart it to use this.";
        resolve(m);
      }
      answers.set(id, done);
      // Notifications are this bridge's for now (every bridge's is a later step).
      send({ ...msg, id, bridge: bridges.here().id });
    });
  }
  let settingsPaint = null; // redraws Settings' bridge list while it is open
  function settings() {
    openSheet((card) => {
      card.append(el("h2", "", "Settings"));
      const size = el("div", "setting");
      const lbl = el("div");
      lbl.append(el("span", "", "Terminal text size"), el("small", "", fontSize ? `${fontSize}px` : "Fit to screen"));
      const step = el("div", "stepper");
      const minus = el("button", "", "A−");
      const plus = el("button", "", "A+");
      const fit0 = el("button", "", "Fit");
      const refresh = () => (lbl.lastChild.textContent = fontSize ? `${fontSize}px` : "Fit to screen");
      minus.onclick = () => {
        zoom(-1);
        refresh();
      };
      plus.onclick = () => {
        zoom(1);
        refresh();
      };
      fit0.onclick = () => {
        fontSize = 0;
        localStorageSet("gm.font", "0");
        fit();
        refresh();
      };
      step.append(minus, plus, fit0);
      size.append(lbl, step);

      const win = el("div", "setting");
      const wl = el("div");
      wl.append(el("span", "", "Context window"), el("small", "", "What the usage ring counts against"));
      const sel = el("div", "stepper");
      const pick = () => sel.querySelectorAll("button").forEach((b) => b.setAttribute("aria-pressed", String(Number(b.dataset.w) === ctxWindow)));
      for (const w of WINDOWS) {
        const b = el("button", "", kfmt(w));
        b.dataset.w = String(w);
        b.onclick = () => {
          ctxWindow = w;
          localStorageSet("gm.ctxwindow", String(w));
          pick();
          renderStrip();
        };
        sel.append(b);
      }
      pick();
      win.append(wl, sel);

      const terms = el("div", "setting");
      const tl = el("div");
      tl.append(el("span", "", "Show plain terminals on the Grove page"), el("small", "", "Shells with no agent in them"));
      const sw = el("button", "switch");
      sw.setAttribute("role", "switch");
      sw.setAttribute("aria-checked", String(!hideTerms));
      sw.onclick = () => {
        hideTerms = !hideTerms;
        localStorageSet("gm.hideterms", hideTerms ? "1" : "0");
        sw.setAttribute("aria-checked", String(!hideTerms));
        renderList();
      };
      terms.append(tl, sw);

      const lay = el("div", "setting col");
      lay.append(el("span", "", "Layout"));
      const modes = { one: "One page", two: "Grove + Tickets", three: "Grove, Tickets, Repos" };
      segment(lay, Object.entries(modes), layout, (k) => {
        layout = k;
        localStorageSet("gm.layout", k);
        if (!LAYOUTS[k].includes(tab) && !["tickets", "repos"].includes(tab)) tab = "grove";
        renderList();
      });
      lay.append(el("small", "", "Pages left out of the bottom bar open from the header or from here."));
      const pages = el("div", "menu");
      for (const [k, label] of [["tickets", "Open Tickets"], ["repos", "Open Repos"]]) {
        const b = el("button", "menu-item", label);
        b.onclick = () => (closeSheet(), setTab(k));
        pages.append(b);
      }
      const feel = el("div");
      switchRow(feel, "Haptics", "A short buzz on taps and results", haptics, (v) => {
        haptics = v;
        localStorageSet("gm.haptics", v ? "1" : "0");
        buzz(10);
      });

      const about = el("div");
      const kv = (k, v) => {
        const r = el("div", "kv");
        r.append(el("span", "", k), el("b", "", v));
        return r;
      };
      about.append(
        kv("Version", bridgeVersion || "unknown"),
        kv("Terminals", String(view.panes.length)),
      );
      const notif = el("div", "notify");
      window.GMNotify.settings(notif, { el, request, toast, switchRow });
      const bl = el("div", "bridges");
      settingsPaint = () => paintBridges(bl);
      settingsPaint();
      const addBox = addBridgeForm();
      const upd = el("button", "btn", "Check for updates");
      upd.style.marginTop = "12px";
      upd.style.width = "100%";
      upd.onclick = () => (send({ t: "update.check" }), toast("Checking…", 15000));
      const apk = el("a", "btn", "Download latest Android APK");
      apk.href = "/app-release/apk";
      apk.setAttribute("download", "");
      apk.style.marginTop = "10px";
      apk.style.width = "100%";
      apk.style.display = "block";
      apk.style.textAlign = "center";
      apk.style.boxSizing = "border-box";
      apk.style.textDecoration = "none";
      const reload = el("button", "btn", "Reload app");
      reload.style.marginTop = "12px";
      reload.style.width = "100%";
      reload.onclick = () => location.reload();
      const done = el("button", "btn primary", "Done");
      done.style.marginTop = "10px";
      done.style.width = "100%";
      done.onclick = closeSheet;
      card.append(size, win, terms, lay, pages, feel, notif, about, bl, addBox, upd, apk, reload, done);
    }, () => (settingsPaint = null));
  }
  // Settings' bridges: each one's state and groves (from its `bridge` message), one added
  // by its address, one removed. A plain list: the reference for what a client shows; it is
  // drawn again as bridges come and go, the form below it is not.
  function paintBridges(box) {
    box.textContent = "";
    box.append(el("h2", "", "Bridges"));
    for (const b of bridges.list()) {
      const head = el("div", "kv");
      head.append(el("span", "", b.name + (b.here ? " (this bridge)" : "")), el("b", "", b.statusText));
      box.append(head);
      const lines = [b.url, b.version && `bridge ${b.version}${b.channel ? ` (${b.channel})` : ""}`, b.herdr && `herdr ${b.herdr.connected ? b.herdr.version || "running" : "not running"}`, b.error].filter(Boolean);
      for (const g of b.groves) lines.push(`${g.name}: ${g.error ? `${downWord(g)}: ${g.error}` : g.read ? "read" : "not read yet"} · grove ${g.version || "version not given"} · ${g.contracts ? "contracts " + Object.entries(g.contracts).map(([k, v]) => `${k} ${v}`).join(", ") : "contracts not listed"}`);
      const info = el("p", "hint", lines.join("\n"));
      info.style.whiteSpace = "pre-line";
      box.append(info);
      if (!b.here) {
        const rm = el("button", "link-btn", `Remove ${b.name}`);
        rm.onclick = () => bridges.remove(b.id);
        box.append(rm);
      }
    }
    paintGroups(box);
  }
  // Settings' linked groups (#61): each with its machines and who is down, edited in a sheet of its own.
  function paintGroups(box) {
    const list = bridges.list();
    const groups = bridges.groups();
    if (list.length < 2 && !groups.length) return;
    box.append(el("h2", "", "Linked groups"));
    box.append(el("p", "hint", "A name for two or more bridges, opened from the header like one grove: their worktrees, agents and tickets together. Kept on this phone."));
    const names = new Map(list.map((b) => [b.id, b.name]));
    for (const g of groups) {
      const head = el("div", "kv");
      head.append(el("span", "", g.name), el("b", "", !g.usable ? "Needs two bridges" : g.down.length ? `${g.online} of ${g.members.length} online` : "All online"));
      box.append(head);
      const lines = [g.members.map((m) => names.get(m) || m).join(" + "), ...g.down.map((d) => `${d.name}: ${d.statusText}`)];
      const info = el("p", "hint", lines.join("\n"));
      info.style.whiteSpace = "pre-line";
      const edit = el("button", "link-btn", `Edit ${g.name}`);
      edit.onclick = () => groupSheet(g);
      box.append(info, edit);
    }
    if (list.length >= 2) {
      const add = el("button", "btn", "New linked group");
      add.style.width = "100%";
      add.onclick = () => groupSheet(null);
      box.append(add);
    }
  }
  function groupSheet(g) {
    let members = new Set(g ? g.members : bridges.list().map((b) => b.id));
    openSheet((card) => {
      card.append(el("h2", "", g ? `Edit ${g.name}` : "New linked group"));
      const name = fieldIn(card, "Name", g ? g.name : "");
      name.placeholder = "Home lab";
      card.append(el("label", "", "Bridges in it (two or more)"));
      for (const b of bridges.list()) switchRow(card, b.name + (b.here ? " (this bridge)" : ""), b.statusText, members.has(b.id), (on) => (on ? members.add(b.id) : members.delete(b.id)));
      // A refusal shows here, in the sheet: the toast lives in the pane view, hidden behind Settings.
      const why = el("p", "hint bad");
      why.hidden = true;
      card.append(why);
      const row = el("div", "sheet-actions");
      const save = el("button", "btn primary", "Save");
      save.onclick = () => {
        const r = bridges.saveGroup({ id: g ? g.id : "", name: name.value, members: [...members] });
        if (!r.ok) {
          why.textContent = r.error;
          why.hidden = false;
          return;
        }
        settings();
      };
      const back = el("button", "btn", "Cancel");
      back.onclick = () => settings();
      row.append(back, save);
      card.append(row);
      if (g) {
        const del = el("button", "link-btn", `Delete ${g.name}`);
        del.onclick = async () => {
          if (!(await askConfirm(`Delete the group ${g.name}?`, "Only the group goes: its bridges stay in the list, connected as before.", "Delete", true))) return settings();
          bridges.removeGroup(g.id);
          renderList();
          settings();
        };
        card.append(del);
      }
    });
  }
  function addBridgeForm() {
    const box = el("div");
    const addr = fieldIn(box, "Add a bridge: its address", "");
    addr.placeholder = "https://machine.tailnet.ts.net";
    const go = el("button", "btn", "Add bridge");
    go.onclick = () => {
      const r = bridges.add(addr.value);
      toast(r.ok ? "Added. Connecting…" : r.error);
    };
    box.append(go);
    box.append(el("p", "hint", `That bridge must trust this app's address: its GM_TRUSTED_ORIGINS needs ${location.origin}.`));
    return box;
  }

  // ---- pane view ------------------------------------------------------------
  function paneById(id) {
    const at = helperAt(id);
    return at ? helperPane(at) : view.panes.find((p) => p.pane_id === id);
  }
  function renderPaneHeader() {
    if (!current) return;
    const p = paneById(current);
    renderHelperBar();
    if (!p && openHelper) {
      $("closed").textContent = "This helper has ended.";
      $("closed").hidden = false;
      return;
    }
    if (!p) return showClosed("This pane was closed.");
    // A helper that was only out of sight (its bridge dropped and returned) hasn't ended after all.
    if (openHelper && $("closed").textContent === "This helper has ended.") $("closed").hidden = true;
    $("pane-name").textContent = p.name;
    $("pane-sub").textContent = [multi() && p.grove ? groveName(p.grove) : "", p.workspace, p.tab].filter(Boolean).join(" › ");
    const pill = $("pane-status");
    pill.textContent = p.agent ? p.status : "";
    pill.className = `pill ${p.status}`;
    pill.hidden = !p.agent;
    // Only where the bridge lists the extension that serves it; an older bridge never sees the button.
    $("diff-btn").hidden = !p.agent || !!openHelper || !Diff.supported(bridges && bridges.infoOf(current));
  }

  // Each pane's unsent words are its own: kept when it is left, however it is left, and put back when it is opened.
  const typed = new Map(); // pane id -> what was in its box
  function openPane(id) {
    const from = current;
    if (from !== id) {
      if (from) typed.set(from, $("text").value);
      $("text").value = typed.get(id) || "";
    }
    openHelper = helperAt(id);
    current = id;
    const opened = paneById(id);
    if (opened && opened.status === "done") {
      seen.add(id);
      saveSeen();
    }
    $("inbox").hidden = true;
    $("pane").hidden = false;
    autosize(); // only now: a hidden box has no height to measure
    $("closed").hidden = true;
    // One pane at a time in the history, so Back from a pane is the list however it was reached.
    history[from ? "replaceState" : "pushState"]({ pane: id }, "", `#${encodeURIComponent(id)}`);
    renderPaneHeader();
    commands = [];
    meta = null;
    live = null;
    agyInfo = null;
    clearAttachments();
    renderQueue();
    send({ t: "commands", pane: id });
    const p = paneById(id);
    const saved = localStorageGet("gm.mode");
    setMode(p && p.chat ? (saved === "term" ? "term" : "chat") : "term");
  }

  // Chat reads the agent's transcript; Terminal streams the pane itself.
  function setMode(m) {
    const p = paneById(current);
    if (m === "chat" && !(p && p.chat)) m = "term";
    mode = m;
    $("modes").hidden = !(p && p.chat);
    document.querySelectorAll("#modes [data-mode]").forEach((b) => b.setAttribute("aria-selected", String(b.dataset.mode === m)));
    $("chat").hidden = m !== "chat";
    $("term-wrap").hidden = m !== "term";
    $("keys").hidden = m !== "term";
    if (m !== "term") $("pad").hidden = true;
    if (m !== "chat") $("prompt").hidden = true;
    renderStrip();
    updateSlash();
    $("text").placeholder = m === "chat" ? `Message ${p ? p.name : ""}`.trim() : "Type into the terminal";
    if (m === "chat") {
      send({ t: "unwatch" });
      Chat.reset();
      Chat.status(p ? p.status : "unknown");
      Chat.note("Loading…");
      send({ t: "chat", pane: current });
    } else {
      send({ t: "unchat" });
      ensureTerm();
      term.reset();
      watch(current);
      requestAnimationFrame(fit);
    }
  }
  function choose(index, label) {
    if (!current) return;
    send({ t: "choose", id: reqId++, pane: current, index, label });
  }
  function closePane() {
    send({ t: "unwatch" });
    send({ t: "unchat" });
    if (current) typed.set(current, $("text").value);
    $("text").value = "";
    current = null;
    openHelper = null;
    $("pad").hidden = true;
    $("pad-toggle").setAttribute("aria-expanded", "false");
    renderList();
    $("pane").hidden = true;
    $("inbox").hidden = false;
    maybeReload();
  }
  // Ask herdr for a frame that fits the phone at a readable size, not the desktop
  // pane's full width (a 180-column pane would shrink to unreadable type).
  function watch(id) {
    const p = paneById(id);
    const width = ($("term-wrap").clientWidth || window.innerWidth) - 8;
    const target = fontSize || READABLE_FONT;
    const fitCols = Math.max(40, Math.floor(width / (target * 0.6)));
    send({ t: "watch", pane: id, cols: p && p.cols ? Math.min(p.cols, fitCols) : fitCols, rows: p && p.rows });
  }
  function showClosed(reason) {
    const el = $("closed");
    el.textContent = `Stream ended: ${reason}`;
    el.hidden = false;
  }

  function ensureTerm() {
    if (term) return;
    term = new window.Terminal({
      disableStdin: true,
      cursorBlink: false,
      scrollback: 0,
      fontFamily: 'ui-monospace, "SF Mono", Menlo, monospace',
      fontSize: 12,
      theme: { background: "#000000" },
      allowProposedApi: false,
    });
    term.open($("term"));
  }

  function writeFrame(f) {
    if (f.width !== lastSize.cols || f.height !== lastSize.rows) {
      lastSize = { cols: f.width, rows: f.height };
      term.resize(f.width, f.height);
      fit();
    }
    const bytes = Uint8Array.from(atob(f.bytes), (c) => c.charCodeAt(0));
    if (f.full) term.reset();
    term.write(bytes);
  }

  // Scale the font so the pane's real width fits the phone, unless zoomed.
  function fit() {
    if (!term) return;
    let size = fontSize;
    if (!size) {
      const width = $("term-wrap").clientWidth - 8;
      size = Math.max(6, Math.min(16, Math.floor((width / lastSize.cols / 0.6) * 10) / 10));
    }
    term.options.fontSize = size;
  }
  function zoom(delta) {
    const now = term ? term.options.fontSize : 12;
    fontSize = Math.max(6, Math.min(22, Math.round((now + delta) * 2) / 2));
    localStorageSet("gm.font", String(fontSize));
    fit();
  }

  // ---- input ----------------------------------------------------------------
  function sendKeys(keys) {
    if (!current) return;
    send({ t: "keys", id: reqId++, pane: current, keys });
  }
  function submit(e) {
    e.preventDefault();
    const box = $("text");
    if (!current) return;
    if (attachments.some((a) => a.state === "up")) return toast("Still uploading…");
    const refs = attachments.filter((a) => a.state === "ok").map((a) => "@" + a.path);
    if (!box.value.trim() && !refs.length) return;
    const text = [...refs, box.value.trim()].filter(Boolean).join(" ");
    const p = paneById(current);
    const clear = /^\//.test(text) && !!p && /^(claude|agy)$/i.test(p.agent_id || "");
    // An agent mid-turn: hold the prompt here and send it once the agent settles,
    // rather than typing into (and interrupting) the running turn.
    if (p && p.agent && p.status === "working") {
      (queues.get(current) || queues.set(current, []).get(current)).push({ id: queueSeq++, text, clear });
      renderQueue();
      toast("Queued: it sends when the agent is done", 2500);
    } else send({ t: "send", id: reqId++, pane: current, text, submit: true, clear });
    box.value = "";
    clearAttachments();
    autosize();
    updateSlash();
  }

  // ---- queued prompts: written while an agent works, sent when it settles ----
  // Held in the app only (a reload drops them, so an old prompt never fires later).
  const queues = new Map(); // pane id -> [{id, text, clear}]
  const sentAt = new Map(); // pane id -> when a queued prompt was last sent
  let queueSeq = 1;
  function flushQueues() {
    for (const [pane, list] of queues) {
      const p = paneById(pane);
      if (!p) {
        queues.delete(pane);
        continue;
      }
      if (!list.length) continue;
      if (p.status === "working") {
        sentAt.delete(pane); // the agent took the last one; the next waits for it to finish
        continue;
      }
      if (p.status !== "idle" && p.status !== "done") continue;
      // One at a time. The status still reads idle until the agent starts on what was
      // just sent, so wait for it to show working, or a few seconds in case it never does.
      if (sentAt.has(pane) && Date.now() - sentAt.get(pane) < 5000) continue;
      const next = list.shift();
      sentAt.set(pane, Date.now());
      send({ t: "send", id: reqId++, pane, text: next.text, submit: true, clear: next.clear });
      if (list.length) setTimeout(flushQueues, 5100);
    }
  }
  function renderQueue() {
    const box = $("queue");
    const list = (current && queues.get(current)) || [];
    box.textContent = "";
    box.hidden = !list.length;
    if (!list.length) return;
    box.append(el("div", "queue-head", `Queued (${list.length}): sends when the agent is done`));
    for (const q of list) {
      const row = el("div", "queue-item");
      row.append(el("span", "queue-text", q.text));
      const edit = el("button", "", "Edit");
      edit.type = "button";
      edit.onclick = () => {
        const t = $("text");
        t.value = t.value ? q.text + "\n" + t.value : q.text;
        list.splice(list.indexOf(q), 1);
        renderQueue();
        autosize();
        updateSlash();
        t.focus();
      };
      const cancel = el("button", "", "Cancel");
      cancel.type = "button";
      cancel.onclick = () => {
        list.splice(list.indexOf(q), 1);
        renderQueue();
      };
      row.append(edit, cancel);
      box.append(row);
    }
  }

  // ---- attachments: photos and files go to the computer, the agent gets the path ----
  function renderAttachments() {
    const box = $("attachments");
    box.textContent = "";
    box.hidden = !attachments.length;
    for (const a of attachments) {
      const c = document.createElement("div");
      c.className = "att" + (a.state === "err" ? " err" : "");
      if (a.state === "up") c.append(Object.assign(document.createElement("span"), { className: "spinner" }));
      const n = document.createElement("span");
      n.className = "n";
      n.textContent = a.state === "err" ? `${a.name}: ${a.error}` : a.name;
      const x = document.createElement("button");
      x.type = "button";
      x.setAttribute("aria-label", `Remove ${a.name}`);
      x.textContent = "✕";
      x.onclick = () => {
        attachments = attachments.filter((o) => o !== a);
        renderAttachments();
      };
      c.append(n, x);
      box.append(c);
    }
  }
  function clearAttachments() {
    attachments = [];
    renderAttachments();
  }
  async function uploadFiles(files) {
    for (const f of files) {
      const a = { name: f.name || "file", state: "up" };
      attachments.push(a);
      renderAttachments();
      try {
        // To the bridge of the pane it is for, which saves it where that pane's agent can read it.
        const r = await fetch(bridges.urlOf(current) + "/upload", { method: "POST", headers: { "x-filename": encodeURIComponent(a.name) }, body: f });
        const j = await r.json().catch(() => ({}));
        if (!r.ok) throw new Error(j.error || `Upload failed (${r.status})`);
        a.state = "ok";
        a.path = j.path;
      } catch (e) {
        a.state = "err";
        a.error = e.message || "failed";
      }
      renderAttachments();
    }
  }

  // ---- slash commands ----
  function updateSlash() {
    const box = $("slash");
    const v = $("text").value;
    const m = /^\/([^\s]*)$/.exec(v);
    const list = m && commands.length ? commands.filter((c) => c.name.startsWith(m[1].toLowerCase())) : [];
    const more = m && commands.length ? commands.filter((c) => !c.name.startsWith(m[1].toLowerCase()) && (c.name + " " + c.description).toLowerCase().includes(m[1].toLowerCase())) : [];
    const shown = [...list, ...more].slice(0, 30);
    box.hidden = !shown.length;
    box.textContent = "";
    for (const c of shown) {
      const b = document.createElement("button");
      b.type = "button";
      const n = document.createElement("b");
      n.textContent = "/" + c.name;
      if (c.kind !== "builtin") {
        const t = document.createElement("span");
        t.className = "tag";
        t.textContent = c.kind;
        n.append(t);
      }
      const d = document.createElement("small");
      d.textContent = c.description;
      b.append(n, d);
      b.onclick = () => {
        const box2 = $("text");
        box2.value = "/" + c.name + " ";
        box2.focus();
        updateSlash();
        autosize();
      };
      box.append(b);
    }
  }

  // ---- model and usage ----
  const MODELS = [
    ["Default", "default", "The model your account picks"],
    ["Opus", "opus", "Most capable"],
    ["Sonnet", "sonnet", "Fast and balanced"],
    ["Haiku", "haiku", "Fastest"],
  ];
  function modelName(id) {
    const m = /claude-(opus|sonnet|haiku|fable)-(\d+)(?:-(\d+))?/.exec(id || "");
    if (!m) return id || "Model";
    return m[1][0].toUpperCase() + m[1].slice(1) + " " + m[2] + (m[3] ? "." + m[3] : "");
  }
  // The context window is whatever you run Claude with (many people cap it
  // below the model's 1M), so it is a setting. Anything over it stretches to fit.
  const WINDOWS = [200000, 300000, 500000, 1000000];
  let ctxWindow = Number(localStorageGet("gm.ctxwindow")) || 1000000;
  function windowFor(model, used) {
    return Math.max(ctxWindow, used || 0);
  }
  const kfmt = (n) => (n >= 1e6 ? (n / 1e6).toFixed(1) + "M" : n >= 1e3 ? Math.round(n / 1e3) + "k" : String(n));
  function pctOf(m) {
    return m && m.context ? Math.min(100, Math.round((m.context / windowFor(m.model, m.context)) * 100)) : 0;
  }
  function renderStrip() {
    const p = paneById(current);
    const agy = !!p && /^agy$/i.test(p.agent_id || "");
    const show = mode === "chat" && p && (agy || /^claude$/i.test(p.agent_id || ""));
    $("strip").hidden = !show;
    if (!show) return;
    $("usage-btn").hidden = agy; // agy exposes no token counts

    if (agy) {
      $("model-name").textContent = agyInfo ? `${agyInfo.model.replace(/^Gemini\s*\d*\s*/i, "")} · ${agyInfo.effort}` : "Model";
      return;
    }
    $("model-name").textContent = meta && meta.model ? modelName(meta.model) : "Model";
    const pct = pctOf(meta);
    $("ring").style.strokeDasharray = `${(pct / 100) * 69.1} 100`;
    $("ring-pct").textContent = pct + "%";
    const ub = $("usage-btn");
    ub.classList.toggle("warn", pct >= 70 && pct < 90);
    ub.classList.toggle("hot", pct >= 90);
  }
  function runCommand(text, toTerminal) {
    // clear: drop any half-written draft in the agent's input so the command runs on its own.
    send({ t: "send", id: reqId++, pane: current, text, submit: true, clear: true });
    if (toTerminal) setMode("term");
    else toast(`Sent ${text}`);
  }
  // agy's models (`agy models`); the id is gemini-4-<family>-<effort>.
  const AGY_FAMILIES = [
    ["Neon", "neon", ["low", "medium", "high", "xhigh"]],
    ["Carbon", "carbon", ["low", "medium", "high"]],
    ["Argon", "argon", ["low", "medium", "high"]],
    ["Hydrogen", "hydrogen", ["low", "medium", "high", "xhigh"]],
  ];
  function agyModelSheet(busy) {
    let effort = (agyInfo && agyInfo.effort) || "medium";
    openSheet((card) => {
      card.append(el("h2", "", "Model"));
      card.append(el("p", "hint" + (busy ? " warn" : ""), busy ? "The agent is working. Wait until it's idle to switch." : "Pick a reasoning effort, then a model."));
      const eff = el("div", "stepper");
      const list = el("div");
      const draw = () => {
        eff.replaceChildren();
        for (const e of ["low", "medium", "high", "xhigh"]) {
          const b = el("button", "", e);
          b.setAttribute("aria-pressed", String(e === effort));
          b.onclick = () => {
            effort = e;
            draw();
          };
          eff.append(b);
        }
        list.replaceChildren();
        for (const [label, key, efforts] of AGY_FAMILIES) {
          const ok = efforts.includes(effort);
          const cur = agyInfo && agyInfo.model.toLowerCase().includes(key) && agyInfo.effort === effort;
          const b = el("button", "menu-item" + (cur ? " current" : ""));
          b.append(el("span", "", "Gemini 4 " + label), el("small", "", ok ? effort : "no " + effort));
          b.disabled = !!busy || !ok;
          b.onclick = () => {
            closeSheet();
            runCommand(`/model gemini-4-${key}-${effort}`, false);
          };
          list.append(b);
        }
      };
      draw();
      card.append(eff, list);
    });
  }
  function modelSheet() {
    const p = paneById(current);
    const busy = p && p.status === "working";
    if (p && /^agy$/i.test(p.agent_id || "")) return agyModelSheet(busy);
    openSheet((card) => {
      card.append(el("h2", "", "Model"));
      card.append(el("p", "hint" + (busy ? " warn" : ""), busy ? "The agent is working. Wait until it's idle to switch." : "Switches the model for this conversation."));
      for (const [label, alias, desc] of MODELS) {
        const b = el("button", "menu-item" + (meta && meta.model && alias !== "default" && meta.model.includes(alias) ? " current" : ""));
        b.append(el("span", "", label), el("small", "", desc));
        b.disabled = !!busy;
        b.onclick = () => {
          closeSheet();
          runCommand("/model " + alias, false);
        };
        card.append(b);
      }
    });
  }
  function untilReset(secs) {
    const mins = Math.round((secs * 1000 - Date.now()) / 60000);
    if (mins <= 0) return "resets now";
    if (mins < 90) return `resets in ${mins}m`;
    if (mins < 36 * 60) return `resets in ${Math.floor(mins / 60)}h ${mins % 60}m`;
    return "resets " + new Date(secs * 1000).toLocaleString([], { weekday: "short", hour: "numeric", minute: "2-digit" });
  }
  function limitRow(card, label, lim) {
    if (!lim) return;
    const pct = Math.round(lim.pct);
    const r = el("div", "kv");
    r.append(el("span", "", label), el("b", "", `${pct}%${lim.resetsAt ? " · " + untilReset(lim.resetsAt) : ""}`));
    const bar = el("div", "meter" + (pct >= 90 ? " hot" : pct >= 70 ? " warn" : ""));
    bar.append(el("i"));
    bar.firstChild.style.width = pct + "%";
    card.append(r, bar);
  }
  function usageSheet() {
    openSheet((card) => {
      card.append(el("h2", "", "Usage"));
      const pct = pctOf(meta);
      const win = meta ? windowFor(meta.model, meta.context) : 200000;
      card.append(el("p", "hint", meta ? `Context: ${kfmt(meta.context)} of ${kfmt(win)} tokens (${pct}%)` : "No usage yet in this conversation."));
      const bar = el("div", "meter" + (pct >= 90 ? " hot" : pct >= 70 ? " warn" : ""));
      bar.append(Object.assign(el("i"), {}));
      bar.firstChild.style.width = pct + "%";
      card.append(bar);
      if (meta) {
        const kv = (k, v) => {
          const r = el("div", "kv");
          r.append(el("span", "", k), el("b", "", v));
          return r;
        };
        const t = meta.totals;
        card.append(
          kv("Model", modelName(meta.model)),
          kv("Responses", String(t.responses)),
          kv("Input", kfmt(t.input)),
          kv("Output", kfmt(t.output)),
          kv("Cache read", kfmt(t.cacheRead)),
          kv("Cache written", kfmt(t.cacheCreate)),
        );
      }
      const lim = live && live.limits;
      if (lim && (lim.fiveHour || lim.sevenDay)) {
        card.append(el("h2", "", "Plan limits"));
        limitRow(card, "5-hour", lim.fiveHour);
        limitRow(card, "Weekly", lim.sevenDay);
        if (live.costUsd != null) card.append(el("p", "hint", `Session cost so far (estimate): $${live.costUsd.toFixed(2)}`));
      } else {
        card.append(el("p", "hint", "Plan limits show here once the status line hook is installed: bun scripts/install-statusline.ts"));
      }
      const row = el("div", "sheet-actions");
      const plan = el("button", "btn primary", "Open /usage");
      plan.onclick = () => {
        closeSheet();
        runCommand("/usage", true);
      };
      const compact = el("button", "btn", "Compact");
      compact.onclick = () => {
        closeSheet();
        runCommand("/compact", false);
      };
      row.append(plan, compact);
      card.append(row);
      card.append(el("p", "hint", "“Open /usage” runs the command in the terminal view. Press Esc there to close it."));
    });
  }
  function autosize() {
    const box = $("text");
    box.style.height = "auto";
    box.style.height = Math.min(box.scrollHeight, 140) + "px";
  }

  let toastTimer = null;
  function toast(msg, ms = 4000) {
    const el = $("closed");
    el.textContent = msg;
    el.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => (el.hidden = true), ms);
  }

  // A notification's tap opens the app at /?pane=<id>: that pane, once herdr's view has it.
  let openWanted = null;
  function wantOpen(url) {
    const raw = url.searchParams.get("pane");
    if (!raw) return;
    // The notification came from this bridge, which names the pane by its own id.
    const pane = window.GMBridges.qualify(new URL(location.origin).host, raw);
    const here = new URL(location.href);
    here.searchParams.delete("pane");
    history.replaceState(history.state, "", here.pathname + here.search + here.hash);
    if (paneById(pane)) openPane(pane);
    else openWanted = pane;
  }

  // ---- wiring ---------------------------------------------------------------
  document.querySelectorAll("[data-key]").forEach((b) => {
    b.addEventListener("click", (e) => {
      e.preventDefault();
      sendKeys([b.dataset.key]);
    });
  });
  document.querySelectorAll("#modes [data-mode]").forEach((b) => {
    b.onclick = () => {
      localStorageSet("gm.mode", b.dataset.mode);
      setMode(b.dataset.mode);
    };
  });
  $("add").onclick = () => (tab === "repos" ? addRepoSheet() : tab === "epic" ? addStepSheet() : groveStart(tab === "tickets" ? "issue" : undefined));
  $("tix").onclick = () => setTab("tickets");
  $("page-back").onclick = () => setTab("grove");
  $("model-chip").onclick = modelSheet;
  $("diff-btn").onclick = () => {
    const pane = current;
    openSheet(
      (card) => {
        diffView = Diff.open(card, pane, {
          el,
          send,
          sendText: (text) => send({ t: "send", id: reqId++, pane, text, submit: true, clear: true }),
          toast,
        });
      },
      () => {
        diffView = null;
      },
    );
  };
  $("usage-btn").onclick = usageSheet;
  $("attach").onclick = () => $("file").click();
  $("file").addEventListener("change", (e) => {
    const files = [...e.target.files];
    e.target.value = "";
    if (files.length) uploadFiles(files);
  });
  $("gear").onclick = settings;
  $("grove-pick").onclick = grovePickSheet;
  $("sheet-back").onclick = closeSheet;
  $("stop").onclick = () => sendKeys(["esc"]);
  $("search").addEventListener("input", (e) => {
    query = e.target.value;
    renderList();
  });
  document.querySelectorAll("#tabbar [data-tab]").forEach((b) => {
    b.onclick = () => setTab(b.dataset.tab);
  });
  // A short buzz under every tap on a control (Android; iOS has no web haptics).
  document.addEventListener("click", (e) => e.target.closest && e.target.closest("button, a.btn, a.row, .menu-item") && buzz(6), true);
  $("pad-toggle").onclick = () => {
    const open = $("pad").hidden;
    $("pad").hidden = !open;
    $("pad-toggle").setAttribute("aria-expanded", String(open));
  };
  $("zoom-in").onclick = () => zoom(1);
  $("zoom-out").onclick = () => zoom(-1);
  $("back").onclick = leavePane;
  $("compose").addEventListener("submit", submit);
  $("text").addEventListener("input", () => {
    autosize();
    updateSlash();
  });
  $("text").addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey && !e.isComposing && matchMedia("(pointer: fine)").matches) submit(e);
  });
  window.addEventListener("popstate", () => {
    const at = openHelper;
    const leaving = toList;
    toList = false;
    if (!current) return;
    // Back from a helper is its task's agent, unless the header's button asked for the list.
    const task = !leaving && at ? taskPane(at) : "";
    if (!task) return closePane();
    history.pushState({ pane: task }, "", `#${encodeURIComponent(task)}`);
    openPane(task);
  });
  window.addEventListener("resize", fit);

  if ("serviceWorker" in navigator) {
    navigator.serviceWorker.register("/sw.js").catch(() => {});
    // A tapped notification, with the app already open: go where it points.
    navigator.serviceWorker.addEventListener("message", (e) => {
      if (e.data && e.data.t === "open") wantOpen(new URL(e.data.open, location.href));
    });
  }
  wantOpen(new URL(location.href));
  connect();
  renderList();
})();
