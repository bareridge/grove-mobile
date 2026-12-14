// The edge channel's naming and clean-up (scripts/edge-release.ts), run by edge-release.yml.
import { describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { EDGE_TAG, edgeVersion, KEEP, toPrune, type ReleaseRow } from "../scripts/edge-release";

describe("edge version", () => {
  test("the patch after the newest stable tag, numbered by the run", () => {
    expect(edgeVersion(["v0.2.0", "v0.4.0", "v0.3.0", "v0.2.2"], 12)).toBe("0.4.1-edge.12");
  });

  test("compares numbers, not text, and skips tags that aren't stable releases", () => {
    expect(edgeVersion(["v0.9.0", "v0.10.0", "v0.10.1-edge.3", "v1.0.0-rc.1", "other", ""], 4)).toBe("0.10.1-edge.4");
  });

  test("no stable tag yet starts at 0.0.1", () => {
    expect(edgeVersion([], 1)).toBe("0.0.1-edge.1");
  });

  test("its tag is an edge tag, and the stable release workflow ignores it", () => {
    expect(EDGE_TAG.test(`v${edgeVersion(["v0.4.0"], 7)}`)).toBe(true);
    const stable = readFileSync(join(import.meta.dir, "..", ".github", "workflows", "android-release.yml"), "utf8");
    expect(stable).toContain('tags: ["v*", "!v*-*"]');
  });

  test("refuses a run number that isn't one", () => {
    expect(() => edgeVersion(["v0.4.0"], NaN)).toThrow();
    expect(() => edgeVersion(["v0.4.0"], 0)).toThrow();
  });
});

describe("pruning", () => {
  const edge = (run: number, day: number): ReleaseRow => ({ tagName: `v0.4.1-edge.${run}`, isPrerelease: true, createdAt: `2026-12-${String(day).padStart(2, "0")}T10:00:00Z` });

  test("keeps the newest edge pre-releases, by date, and deletes the rest", () => {
    const rows = [edge(1, 1), edge(5, 5), edge(3, 3), edge(2, 2), edge(4, 4), edge(6, 6), edge(7, 7)];
    expect(toPrune(rows, 5)).toEqual(["v0.4.1-edge.2", "v0.4.1-edge.1"]);
    expect(toPrune(rows.slice(0, 5), 5)).toEqual([]);
    expect(KEEP).toBe(5);
  });

  test("never touches a stable release or another pre-release", () => {
    const rows: ReleaseRow[] = [
      { tagName: "v0.4.0", isPrerelease: false, createdAt: "2026-11-29T04:12:40Z" },
      { tagName: "v0.5.0-rc.1", isPrerelease: true, createdAt: "2026-11-01T00:00:00Z" },
      { tagName: "v0.3.1-edge.1", isPrerelease: false, createdAt: "2026-10-01T00:00:00Z" }, // promoted by hand: not a pre-release any more
      edge(9, 9),
      edge(8, 8),
    ];
    expect(toPrune(rows, 1)).toEqual(["v0.4.1-edge.8"]);
  });
});
