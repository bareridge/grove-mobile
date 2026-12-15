// The "Changes" view: what an agent changed in a worktree, per turn or against its branch, with
// line comments sent back to the agent as one message. The bridge decides what changed
// (`diff.get` / `diff`, an extension message); this file only parses and draws it.
(() => {
  "use strict";

  /**
   * True only where the bridge lists the `diff` extension, the one that serves `diff.get`. Not `mobile`:
   * every bridge with notifications lists that, with or without diffs. A bridge from before extensions
   * sends no list, and has no diffs either.
   */
  function supported(info) {
    return !!info && Array.isArray(info.extensions) && info.extensions.includes("diff");
  }

  /**
   * A unified diff (from the first `@@`) as rows: {k:"hunk", text} and {k:"ctx"|"add"|"del", text, old, new}.
   * `old`/`new` are the line numbers on each side (null where the line isn't on that side).
   * Anything it doesn't understand is kept as a context row rather than dropped.
   */
  function parse(diff) {
    const rows = [];
    let o = 0;
    let n = 0;
    const lines = String(diff || "").split("\n");
    if (lines[lines.length - 1] === "") lines.pop(); // the newline that ends the diff
    for (const line of lines) {
      const h = /^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@/.exec(line);
      if (h) {
        o = Number(h[1]);
        n = Number(h[2]);
        rows.push({ k: "hunk", text: line, old: null, new: null });
      } else if (line.startsWith("+")) rows.push({ k: "add", text: line.slice(1), old: null, new: n++ });
      else if (line.startsWith("-")) rows.push({ k: "del", text: line.slice(1), old: o++, new: null });
      else if (line.startsWith("\\")) rows.push({ k: "note", text: line, old: null, new: null });
      else rows.push({ k: "ctx", text: line.startsWith(" ") ? line.slice(1) : line, old: o++, new: n++ });
    }
    return rows;
  }

  /** Where a comment on a row points: the new file's line, or the old one for a removed line. */
  function target(row) {
    return row.k === "del" ? { line: row.old, side: "old" } : { line: row.new, side: "new" };
  }

  /** The one chat message that carries a set of comments back to the agent. */
  function message(answer, comments) {
    const out = [`Review comments on your changes (${answer.ref || answer.base}):`];
    for (const c of comments) {
      out.push("", `${c.path}:${c.line}${c.side === "old" ? " (removed line)" : ""}`, `> ${c.code}`, c.text);
    }
    return out.join("\n");
  }

  const statsText = (f) => (f.binary ? "binary" : `+${f.added ?? 0} −${f.deleted ?? 0}`);
  const STATUS = { added: "new", deleted: "deleted", renamed: "renamed", modified: "" };

  /**
   * Draws the view into `card` for one pane. `deps`: {el, send(msg), sendText(text), toast(text)}.
   * Returns {answer(m)}: feed it the bridge's `diff` messages.
   */
  function open(card, pane, deps) {
    const { el } = deps;
    let base = "turn";
    let doc = null; // the last `diff` answer
    let loading = true;
    let asked = 0; // the id of the latest request: an answer to an earlier one is stale
    const open = new Set(); // paths expanded
    const comments = []; // {path, line, side, code, text}
    let editing = null; // key of the row being commented

    const body = el("div", "diff-body");
    function ask() {
      loading = true;
      paint();
      deps.send({ t: "diff.get", id: ++asked, pane, base });
    }

    function seg(label, value) {
      const b = el("button", "diff-seg" + (base === value ? " on" : ""), label);
      b.type = "button";
      b.dataset.base = value;
      b.onclick = () => {
        if (base === value) return;
        base = value;
        doc = null;
        comments.length = 0;
        ask();
      };
      return b;
    }

    function fileBlock(f) {
      const wrap = el("section", "diff-file");
      const head = el("button", "diff-file-head");
      head.type = "button";
      head.setAttribute("aria-expanded", String(open.has(f.path)));
      const name = el("span", "diff-name", f.oldPath && f.oldPath !== f.path ? `${f.oldPath} → ${f.path}` : f.path);
      head.append(name);
      const tag = STATUS[f.status];
      if (tag) head.append(el("span", "diff-tag " + f.status, tag));
      head.append(el("span", "diff-stats", statsText(f)));
      head.onclick = () => {
        if (open.has(f.path)) open.delete(f.path);
        else open.add(f.path);
        paint();
      };
      wrap.append(head);
      if (!open.has(f.path)) return wrap;
      if (f.binary) wrap.append(el("div", "diff-note", "Binary file: not shown."));
      else if (f.collapsed) wrap.append(el("div", "diff-note", "A lock or generated file: counts only."));
      else if (f.cut === "total" || !f.diff) wrap.append(el("div", "diff-note", "Left out: the answer was too large."));
      else {
        const pre = el("div", "diff-lines");
        for (const row of parse(f.diff)) pre.append(rowEl(f, row));
        wrap.append(pre);
        if (f.cut === "file") wrap.append(el("div", "diff-note", "Cut here: the file's diff is longer than the bridge sends."));
      }
      return wrap;
    }

    function rowEl(f, row) {
      if (row.k === "hunk") return el("div", "diff-row hunk", row.text);
      const r = el("div", "diff-row " + row.k);
      if (row.k === "note") {
        r.textContent = row.text;
        return r;
      }
      const t = target(row);
      const key = `${f.path}\u0000${t.side}\u0000${t.line}`;
      const line = el("button", "diff-line");
      line.type = "button";
      line.append(el("span", "diff-no", String(t.line)), el("span", "diff-sign", row.k === "add" ? "+" : row.k === "del" ? "−" : " "), el("span", "diff-code", row.text));
      line.onclick = () => {
        editing = editing === key ? null : key;
        paint();
      };
      const wrap = r;
      wrap.append(line);
      const mine = comments.filter((c) => c.path === f.path && c.side === t.side && c.line === t.line);
      for (const c of mine) {
        const note = el("div", "diff-comment");
        note.append(el("span", "", c.text));
        const x = el("button", "diff-x", "Remove");
        x.type = "button";
        x.onclick = () => {
          comments.splice(comments.indexOf(c), 1);
          paint();
        };
        note.append(x);
        wrap.append(note);
      }
      if (editing === key) {
        const form = el("form", "diff-form");
        const ta = el("textarea", "diff-input");
        ta.rows = 2;
        ta.placeholder = "Comment for the agent";
        const add = el("button", "diff-add", "Add");
        add.type = "submit";
        form.append(ta, add);
        form.onsubmit = (e) => {
          e.preventDefault();
          const text = ta.value.trim();
          if (!text) return;
          comments.push({ path: f.path, line: t.line, side: t.side, code: row.text, text });
          editing = null;
          paint();
        };
        wrap.append(form);
        setTimeout(() => ta.focus());
      }
      return wrap;
    }

    function paint() {
      paintSend();
      for (const b of bar.querySelectorAll(".diff-seg")) b.classList.toggle("on", b.dataset.base === base);
      body.textContent = "";
      if (loading && !doc) {
        body.append(el("div", "diff-note", "Reading the changes…"));
        return;
      }
      if (!doc) return;
      if (doc.error) {
        body.append(el("div", "diff-note", doc.error));
        return;
      }
      const files = doc.files || [];
      const s = doc.stats || {};
      body.append(el("div", "diff-sum", `${files.length === 0 ? "No changes" : `${s.files ?? files.length} file${(s.files ?? files.length) === 1 ? "" : "s"}, +${s.added ?? 0} −${s.deleted ?? 0}`} · ${doc.ref || ""}`));
      if (doc.note) body.append(el("div", "diff-note", doc.note));
      if (doc.truncated) body.append(el("div", "diff-note", "Some of the diff was cut: the bridge sends a limited amount."));
      for (const f of files) body.append(fileBlock(f));
    }

    const send = el("button", "diff-send", "");
    send.type = "button";
    function paintSend() {
      send.hidden = comments.length === 0;
      send.textContent = `Send ${comments.length} comment${comments.length === 1 ? "" : "s"} to the agent`;
    }
    send.onclick = () => {
      if (!doc || !comments.length) return;
      deps.sendText(message(doc, comments));
      deps.toast(`Sent ${comments.length} comment${comments.length === 1 ? "" : "s"}`);
      comments.length = 0;
      paint();
      paintSend();
    };

    const refresh = el("button", "diff-refresh", "Refresh");
    refresh.type = "button";
    refresh.onclick = ask;
    const bar = el("div", "diff-bar");
    bar.append(seg("This turn", "turn"), seg("Branch", "branch"), refresh);
    card.append(el("h2", "", "Changes"), bar, body, send);
    ask();

    return {
      answer(m) {
        if (m.pane !== pane || (m.id !== undefined && m.id !== asked)) return;
        loading = false;
        doc = m;
        // A bridge with no turn baseline answers the branch diff: show the choice it made.
        if (m.base && m.base !== base) base = m.base;
        paint();
      },
    };
  }

  globalThis.GMDiff = { supported, parse, target, message, open };
})();
