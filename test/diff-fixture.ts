// Made-up `diff` answers in the shape the bridge's `diff` extension gives for `diff.get` (bareridge/grove#17), and a fake
// extension that serves them, so the Changes view is built and tested before a released bridge has it.
import type { ExtensionFactory } from "grove-bridge/bridge/extension";

const HUNK = "@@ -1,4 +1,6 @@\n import { a } from \"./a\";\n-const x = 1;\n+const x = 2;\n+const y = 3;\n export { x };\n\\ No newline at end of file";

export const DIFF_TURN = {
  t: "diff",
  base: "turn",
  ref: "turn start",
  files: [
    { path: "src/a.ts", status: "modified", added: 2, deleted: 1, binary: false, collapsed: false, cut: null, diff: HUNK },
    { path: "logo.png", status: "added", added: null, deleted: null, binary: true, collapsed: false, cut: null, diff: "" },
    { path: "bun.lock", status: "modified", added: 120, deleted: 80, binary: false, collapsed: true, cut: null, diff: "" },
    { path: "src/new.ts", oldPath: "src/old.ts", status: "renamed", added: 1, deleted: 0, binary: false, collapsed: false, cut: null, diff: "@@ -0,0 +1 @@\n+export const n = 1;" },
  ],
  stats: { files: 4, added: 123, deleted: 81 },
  truncated: false,
};

export const DIFF_BRANCH = {
  ...DIFF_TURN,
  base: "branch",
  ref: "origin/main",
  files: [DIFF_TURN.files[0]],
  stats: { files: 1, added: 2, deleted: 1 },
};

/** What the bridge answers a pane that isn't in a worktree. */
export const DIFF_ERROR = { t: "diff", base: "turn", error: "That pane isn't in a worktree." };

/** A fake extension answering `diff.get`; `asked` records what the phone sent. */
export const fakeDiffExtension = (asked: any[] = []): ExtensionFactory => () => ({
  name: "diff",
  messages: {
    "diff.get": (conn, m) => {
      asked.push(m);
      conn.send({ ...(m.base === "branch" ? DIFF_BRANCH : DIFF_TURN), id: m.id, pane: m.pane });
    },
  },
});
