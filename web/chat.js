// Chat view for agent panes: renders the bridge's chat items (from the
// agent's own transcript) and the approval card read off a blocked pane.
// Loaded before app.js, which drives it through window.GMChat.
(() => {
  "use strict";
  const $ = (id) => document.getElementById(id);

  // ---- copy -----------------------------------------------------------------
  // A Copy button copies exactly its text: a code block's <code> as written (no styling), an
  // output's text, a message's markdown as the agent or you wrote it. One handler serves them all,
  // so the buttons inside markdown, which is built as HTML, work too.
  const COPY_ICON = '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="9" y="9" width="11" height="11" rx="2"/><path d="M5 15a1 1 0 0 1-1-1V6a2 2 0 0 1 2-2h8a1 1 0 0 1 1 1"/></svg>';
  const COPY_HTML = (label, word) => `<button type="button" class="copy" aria-label="${label}" data-word="${word ? "Copy" : ""}">${COPY_ICON}<span>${word ? "Copy" : ""}</span></button>`;
  const COPIED_MS = 1500;

  function writeClipboard(text) {
    if (navigator.clipboard && window.isSecureContext) return navigator.clipboard.writeText(text);
    // Plain http (a loopback test bridge): the old way, through a hidden text box.
    const t = document.createElement("textarea");
    t.value = text;
    t.setAttribute("readonly", "");
    t.style.position = "fixed";
    t.style.opacity = "0";
    document.body.append(t);
    t.select();
    const ok = document.execCommand("copy");
    t.remove();
    return ok ? Promise.resolve() : Promise.reject(new Error("copy failed"));
  }

  /** A Copy button for text known when it is drawn (an output, a message). */
  function copyButton(label, text, word) {
    const w = document.createElement("div");
    w.innerHTML = COPY_HTML(label, word);
    const b = w.firstChild;
    b.copyText = text;
    return b;
  }

  document.addEventListener("click", (e) => {
    const b = e.target.closest && e.target.closest("button.copy");
    if (!b) return;
    e.preventDefault();
    const text = b.copyText != null ? b.copyText : b.closest(".code-wrap").querySelector("code").textContent;
    const span = b.querySelector("span");
    writeClipboard(text).then(() => {
      clearTimeout(b.copiedTimer);
      b.classList.add("done");
      span.textContent = "Copied";
      b.copiedTimer = setTimeout(() => {
        b.classList.remove("done");
        span.textContent = b.dataset.word;
      }, COPIED_MS);
    }, () => {});
  });

  // ---- tiny markdown --------------------------------------------------------
  // Escapes everything first, then adds code, bold, italics, headings, lists
  // and links. Links open in a new tab and only for http(s).
  const esc = (s) => s.replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]);

  function inline(s) {
    const codes = [];
    s = s.replace(/`([^`\n]+)`/g, (_, c) => `\u0000${codes.push(c) - 1}\u0000`);
    s = esc(s)
      .replace(/\*\*([^*\n]+)\*\*/g, "<strong>$1</strong>")
      .replace(/(^|[\s(])\*([^*\n]+)\*(?=[\s).,!?:;]|$)/g, "$1<em>$2</em>")
      .replace(/\[([^\]\n]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank" rel="noopener noreferrer">$1</a>');
    return s.replace(/\u0000(\d+)\u0000/g, (_, i) => `<code>${esc(codes[Number(i)])}</code>`);
  }

  function md(text) {
    const out = [];
    const lines = String(text).replace(/\r/g, "").split("\n");
    let i = 0;
    let para = [];
    const flush = () => {
      if (para.length) out.push(`<p>${para.map(inline).join("<br>")}</p>`);
      para = [];
    };
    while (i < lines.length) {
      const line = lines[i];
      const fence = line.match(/^\s*```(\S*)/);
      if (fence) {
        flush();
        const body = [];
        i++;
        while (i < lines.length && !/^\s*```/.test(lines[i])) body.push(lines[i++]);
        i++;
        out.push(`<div class="code-wrap">${COPY_HTML("Copy code", true)}<pre class="code"><code>${esc(body.join("\n"))}</code></pre></div>`);
        continue;
      }
      const h = line.match(/^(#{1,4})\s+(.*)$/);
      if (h) {
        flush();
        out.push(`<h${Math.min(6, h[1].length + 2)}>${inline(h[2])}</h${Math.min(6, h[1].length + 2)}>`);
        i++;
        continue;
      }
      if (/^\s*([-*+]|\d+[.)])\s+/.test(line)) {
        flush();
        const ordered = /^\s*\d/.test(line);
        const items = [];
        while (i < lines.length && /^\s*([-*+]|\d+[.)])\s+/.test(lines[i])) {
          items.push(`<li>${inline(lines[i].replace(/^\s*([-*+]|\d+[.)])\s+/, ""))}</li>`);
          i++;
        }
        out.push(ordered ? `<ol>${items.join("")}</ol>` : `<ul>${items.join("")}</ul>`);
        continue;
      }
      if (/^\s*>\s?/.test(line)) {
        flush();
        const q = [];
        while (i < lines.length && /^\s*>\s?/.test(lines[i])) q.push(lines[i++].replace(/^\s*>\s?/, ""));
        out.push(`<blockquote>${q.map(inline).join("<br>")}</blockquote>`);
        continue;
      }
      if (!line.trim()) flush();
      else para.push(line);
      i++;
    }
    flush();
    return out.join("");
  }

  // ---- rendering ------------------------------------------------------------
  const TOOL_ICONS = { Bash: "›_", Read: "◱", Edit: "✎", MultiEdit: "✎", Write: "✎", Grep: "⌕", Glob: "⌕", WebFetch: "⇣", WebSearch: "⌕", Task: "⧉", Agent: "⧉", TodoWrite: "☑" };

  let items = new Map();
  let order = [];
  let paneStatus = "unknown";

  function el(tag, cls, html) {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    if (html != null) e.innerHTML = html;
    return e;
  }

  // A command's output drawn as its own element (see parseContextOutput in the bridge).
  function renderCard(c) {
    if (c.type === "context") {
      const w = el("div", "card-ctx");
      const head = el("div", "card-head");
      head.append(el("b", "", "Context"), el("span", "", esc(c.model || "")));
      const hot = c.pct >= 90 ? " hot" : c.pct >= 70 ? " warn" : "";
      const bar = el("div", "meter" + hot);
      const fill = el("i");
      fill.style.width = Math.min(100, c.pct) + "%";
      bar.append(fill);
      w.append(head, bar, el("div", "card-sub", esc(`${c.used} of ${c.total} tokens (${c.pct}%)`)));
      for (const k of c.categories || []) {
        const free = /free space|buffer/i.test(k.name);
        const row = el("div", "cat" + (free ? " free" : ""));
        const mini = el("div", "mini-bar");
        const mf = el("i");
        mf.style.width = Math.min(100, k.pct) + "%";
        mini.append(mf);
        row.append(el("span", "cat-name", esc(k.name)), mini, el("span", "cat-n", esc(`${k.tokens} · ${k.pct}%`)));
        w.append(row);
      }
      return w;
    }
    if (c.type === "usage") {
      const w = el("div", "card-ctx");
      const head = el("div", "card-head");
      head.append(el("b", "", "Plan usage"), el("span", "", esc(c.plan || "")));
      w.append(head);
      for (const l of c.limits || []) {
        const hot = l.pct >= 90 ? " hot" : l.pct >= 70 ? " warn" : "";
        const row = el("div", "kv");
        row.append(el("span", "", esc(l.label.replace(/\s*\(all models\)/i, ""))), el("b", "", `${Math.round(l.pct)}%`));
        const bar = el("div", "meter" + hot);
        const fill = el("i");
        fill.style.width = Math.min(100, l.pct) + "%";
        bar.append(fill);
        w.append(row, bar);
        if (l.resets) w.append(el("div", "card-sub", esc("resets " + l.resets)));
      }
      const ss = c.session;
      if (ss) {
        const bits = [];
        if (ss.costUsd != null) bits.push("$" + ss.costUsd.toFixed(2));
        if (ss.durationMs) bits.push(Math.round(ss.durationMs / 60000) + " min");
        if (ss.linesAdded || ss.linesRemoved) bits.push(`+${ss.linesAdded || 0} −${ss.linesRemoved || 0} lines`);
        if (bits.length) w.append(el("div", "card-sub", esc("This session: " + bits.join(" · "))));
        for (const m of (ss.models || []).filter((m) => m.costUsd >= 0.005)) {
          const r = el("div", "kv");
          r.append(el("span", "", esc(m.name.replace(/^claude-/, ""))), el("b", "", "$" + m.costUsd.toFixed(2)));
          w.append(r);
        }
      }
      if ((c.breakdown || []).length) {
        w.append(el("div", "card-sub", esc(c.breakdown.map((k) => `${k.name} ${Math.round(k.pct)}%`).join(" · "))));
      }
      return w;
    }
    const d = el("details", "card-out");
    d.append(el("summary", "", "Command output"), copyButton("Copy output", c.text || "", true), el("pre", "", esc(c.text || "")));
    d.open = (c.text || "").split("\n").length <= 6;
    return d;
  }

  function renderItem(it) {
    switch (it.kind) {
      case "user": {
        const w = el("div", "msg user");
        w.append(el("div", "bubble", md(it.text || "")), copyButton("Copy message", it.text || ""));
        return w;
      }
      case "assistant": {
        const w = el("div", "msg assistant md", md(it.text || ""));
        w.append(copyButton("Copy message", it.text || ""));
        return w;
      }
      case "thinking": {
        const d = el("details", "thinking");
        d.append(el("summary", "", "Thinking"), el("div", "md", md(it.text || "")));
        return d;
      }
      case "system":
        return el("div", "msg system", esc(it.text || ""));
      case "card":
        return renderCard(it.card || {});
      case "tool": {
        const d = el("details", "tool");
        const state = it.result ? (it.result.ok ? "ok" : "err") : paneStatus === "working" || paneStatus === "blocked" ? "run" : "idle";
        d.dataset.state = state;
        const s = el("summary");
        s.append(
          el("span", "tool-icon", esc(TOOL_ICONS[it.tool] || "◆")),
          el("span", "tool-name", esc(it.tool || "tool")),
          el("span", "tool-sum", esc(it.summary || "")),
          el("span", `tool-state ${state}`),
        );
        d.append(s);
        const out = (cls, text) => {
          const o = el("div", "tool-out");
          o.append(copyButton("Copy output", text, true), el("pre", cls, esc(text)));
          return o;
        };
        if (it.detail) d.append(out("tool-detail", it.detail));
        if (it.result && it.result.text) d.append(out(`tool-result ${it.result.ok ? "" : "err"}`, it.result.text));
        if (!it.detail && !(it.result && it.result.text)) d.classList.add("empty");
        return d;
      }
      default:
        return el("div", "msg system", esc(it.text || it.summary || ""));
    }
  }

  function nearBottom() {
    const c = $("chat");
    return c.scrollHeight - c.scrollTop - c.clientHeight < 120;
  }
  function toBottom() {
    const c = $("chat");
    c.scrollTop = c.scrollHeight;
  }

  function syncQueued() {
    $("queued").hidden = !$("queued").children.length;
  }
  function upsert(list, it) {
    if (it.queued) {
      const q = $("queued");
      const bubble = renderItem(it);
      bubble.dataset.id = it.id;
      if (!items.has(it.id)) q.append(el("div", "queued-label", "Queued"));
      const old = items.get(it.id);
      if (old && old.node.isConnected) old.node.replaceWith(bubble);
      else q.append(bubble);
      items.set(it.id, { it, node: bubble, queued: true });
      syncQueued();
      return;
    }
    const node = renderItem(it);
    node.dataset.id = it.id;
    const old = items.get(it.id);
    if (old && old.node.isConnected) {
      // Keep an opened row open when its result arrives.
      if (old.node.open) node.open = true;
      old.node.replaceWith(node);
    } else {
      order.push(it.id);
      list.append(node);
    }
    items.set(it.id, { it, node });
  }

  const api = {
    reset() {
      items = new Map();
      order = [];
      $("chat-list").textContent = "";
      $("queued").textContent = "";
      syncQueued();
      api.note("");
      api.prompt(null);
    },
    apply(m) {
      const stick = m.reset || nearBottom();
      const list = $("chat-list");
      if (m.reset) {
        items = new Map();
        order = [];
        list.textContent = "";
        $("queued").textContent = "";
        syncQueued();
      }
      for (const id of m.removed || []) {
        const gone = items.get(id);
        if (!gone) continue;
        if (gone.queued && gone.node.previousElementSibling && gone.node.previousElementSibling.classList.contains("queued-label")) gone.node.previousElementSibling.remove();
        gone.node.remove();
        items.delete(id);
      }
      syncQueued();
      for (const it of m.items) upsert(list, it);
      if (m.reset && !m.items.length) api.note("No messages yet.");
      else if (m.guessed) api.note("Showing this folder's newest conversation. Install herdr's integration for an exact match.");
      else api.note("");
      if (stick) requestAnimationFrame(toBottom);
    },
    note(text) {
      const n = $("chat-note");
      n.textContent = text;
      n.hidden = !text;
    },
    status(s) {
      if (s === paneStatus) return;
      paneStatus = s;
      $("working").hidden = s !== "working";
      // Redraw open tool calls so their spinners stop or start.
      for (const { it } of [...items.values()]) if (it.kind === "tool" && !it.result) upsert($("chat-list"), it);
    },
    /** prompt: {context, options:[{index,label}], selected} or null. onChoose(index,label) / onKeys(keys). */
    prompt(p, onChoose, onKeys) {
      const box = $("prompt");
      if (!p) {
        box.hidden = true;
        return;
      }
      $("prompt-context").textContent = p.context || "";
      $("prompt-context").hidden = !p.context;
      const opts = $("prompt-options");
      opts.textContent = "";
      if (p.options && p.options.length) {
        for (const o of p.options) {
          const b = el("button", `opt${o.index === p.selected ? " sel" : ""}`);
          b.type = "button";
          b.textContent = o.label;
          b.onclick = () => {
            opts.querySelectorAll("button").forEach((x) => (x.disabled = true));
            onChoose(o.index, o.label);
          };
          opts.append(b);
        }
      } else {
        // A dialog we couldn't read as a list: give the keys it needs.
        for (const [label, key] of [["↑", "up"], ["↓", "down"], ["Enter", "enter"]]) {
          const b = el("button", "opt small");
          b.type = "button";
          b.textContent = label;
          b.onclick = () => onKeys([key]);
          opts.append(b);
        }
      }
      const cancel = el("button", "opt cancel");
      cancel.type = "button";
      cancel.textContent = "Esc";
      cancel.onclick = () => onKeys(["esc"]);
      opts.append(cancel);
      const stick = nearBottom();
      box.hidden = false;
      if (stick) requestAnimationFrame(toBottom);
    },
  };

  window.GMChat = api;
  window.GMMarkdown = md;
})();
