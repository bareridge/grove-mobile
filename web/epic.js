// Epics on the phone: how the Grove page nests an epic's steps under its integration
// branch, and what the epic page reads off `grove epic --json`. No DOM here, so the
// tests load it too. Loaded before app.js, which uses it through window.GMEpic.
(() => {
  "use strict";

  /**
   * Board rows with each one cut from an integration branch that is in the list
   * (its base is that branch) taken out and kept under the branch's row, in order.
   * A step whose branch row is filtered out stays where it was. The same repo and branch
   * in another grove is another branch: a step nests only under its own grove's.
   */
  function nest(rows) {
    const at = (r, branch) => (r.grove || "") + "\0" + r.repo + "\0" + branch;
    const branches = new Map(rows.filter((r) => r.epicBranch).map((r) => [at(r, r.branch), r]));
    const under = new Map();
    const top = [];
    for (const r of rows) {
      const parent = !r.epicBranch && r.base && branches.get(at(r, r.base));
      if (parent) under.set(parent.id, [...(under.get(parent.id) || []), r]);
      else top.push(r);
    }
    return { top, under };
  }

  /** A step that waits on nothing more: Done, or Declined (grove counts both as finished). */
  const finished = (status) => /^(done|declined)$/i.test(status || "");

  /** The steps a row waits on that aren't finished yet. */
  const openWaits = (row) => (row.waitsOn || []).filter((w) => !finished(w.status));

  /** The step to start next: still open, no worktree yet, nothing it waits on left. */
  function nextStep(plan) {
    const open = new Set(plan.open || []);
    return (plan.rows || []).find((r) => r.key && open.has(r.key) && !r.isBranchTicket && !r.stray && !r.worktrees.length && !openWaits(r).length) || null;
  }

  /** A PR from grove epic as a short chip: what stops a merge first, else how close it is. */
  function prChip(pr) {
    if (!pr) return null;
    const text = (s) => `#${pr.number} ${s}`.trim();
    if (pr.ghState === "MERGED") return { text: text("merged"), cls: "ok" };
    if (pr.ghState === "CLOSED") return { text: text("closed"), cls: "" };
    if (pr.draft) return { text: text("draft"), cls: "" };
    if (pr.mergeable === "conflicting") return { text: text("conflicts"), cls: "bad" };
    if (pr.checks === "failing") return { text: text("✗ checks"), cls: "bad" };
    if (pr.review === "changes requested") return { text: text("changes"), cls: "bad" };
    if (pr.checks === "pending") return { text: text("⋯"), cls: "warn" };
    if (pr.review === "approved") return { text: text("approved"), cls: "ok" };
    return { text: text(pr.review || "open"), cls: "" };
  }

  const api = { nest, finished, openWaits, nextStep, prChip };
  globalThis.GMEpic = api;
})();
