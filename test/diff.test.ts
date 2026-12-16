// The Changes view: parsing the bridge's unified diffs, the comment message, when the view shows,
// and its answers against the pinned bridge schema (checked once the pin has `diff`).
import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import Ajv from "ajv/dist/2020";
import { DIFF_BRANCH, DIFF_ERROR, DIFF_TURN } from "./diff-fixture";

await import(new URL("../web/diff.js", import.meta.url).href);
const D = (globalThis as any).GMDiff;

describe("GMDiff.parse", () => {
  test("numbers each side's lines from the hunk header", () => {
    const rows = D.parse(DIFF_TURN.files[0].diff);
    expect(rows.map((r: any) => [r.k, r.old, r.new])).toEqual([
      ["hunk", null, null],
      ["ctx", 1, 1],
      ["del", 2, null],
      ["add", null, 2],
      ["add", null, 3],
      ["ctx", 3, 4],
      ["note", null, null],
    ]);
    expect(rows[2].text).toBe("const x = 1;");
  });

  test("handles several hunks and empty or missing input", () => {
    const rows = D.parse("@@ -1 +1 @@\n-a\n+b\n@@ -10,2 +10,2 @@\n c\n-d\n+e\n");
    expect(rows.filter((r: any) => r.k === "hunk").length).toBe(2);
    expect(rows.find((r: any) => r.k === "add" && r.text === "e").new).toBe(11);
    expect(D.parse("")).toEqual([]);
    expect(D.parse(undefined)).toEqual([]);
  });

  test("a blank context line keeps its place", () => {
    const rows = D.parse("@@ -1,3 +1,3 @@\n a\n \n-b\n+c");
    expect(rows.map((r: any) => r.k)).toEqual(["hunk", "ctx", "ctx", "del", "add"]);
    expect(rows[2].new).toBe(2);
  });
});

describe("GMDiff.target and message", () => {
  test("a removed line is commented on its old number, the rest on the new", () => {
    const rows = D.parse(DIFF_TURN.files[0].diff);
    expect(D.target(rows[2])).toEqual({ line: 2, side: "old" });
    expect(D.target(rows[3])).toEqual({ line: 2, side: "new" });
  });

  test("one message carries every comment, with its file, line and code", () => {
    const text = D.message(DIFF_TURN, [
      { path: "src/a.ts", line: 2, side: "new", code: "const x = 2;", text: "Why 2?" },
      { path: "src/a.ts", line: 2, side: "old", code: "const x = 1;", text: "Keep this." },
    ]);
    expect(text).toBe(
      "Review comments on your changes (turn start):\n\nsrc/a.ts:2\n> const x = 2;\nWhy 2?\n\nsrc/a.ts:2 (removed line)\n> const x = 1;\nKeep this.",
    );
  });
});

describe("GMDiff.supported", () => {
  test("only where the bridge lists the extension", () => {
    expect(D.supported({ extensions: ["mobile", "diff"] })).toBe(true);
    expect(D.supported({ extensions: ["mobile"] })).toBe(false); // every bridge with notifications lists this
    expect(D.supported({ extensions: ["preview"] })).toBe(false);
    expect(D.supported({})).toBe(false); // an older bridge: it has no `diff.get`
    expect(D.supported(null)).toBe(false);
  });
});

describe("the fake answers against the pinned bridge schema", () => {
  const schema = JSON.parse(readFileSync(join(import.meta.dir, "..", "node_modules", "grove-bridge", "protocol", "v1", "bridge-protocol.schema.json"), "utf8"));
  const ajv = new Ajv({ allErrors: true, strict: false });
  ajv.addSchema(schema);
  const has = !!schema.$defs["from.diff"] && !!schema.$defs["to.diff.get"];

  test.skipIf(!has)("diff.get and diff validate (runs once the pinned bridge has them)", () => {
    const to = ajv.getSchema(`${schema.$id}#/$defs/to.diff.get`)!;
    const from = ajv.getSchema(`${schema.$id}#/$defs/from.diff`)!;
    expect(to({ t: "diff.get", id: 1, pane: "p_3", base: "turn" })).toBe(true);
    for (const a of [DIFF_TURN, DIFF_BRANCH, DIFF_ERROR]) expect({ ok: from({ ...a, id: 1, pane: "p_3" }), why: ajv.errorsText(from.errors) }).toEqual({ ok: true, why: "No errors" });
  });
});
