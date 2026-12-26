// Looking at the phone and driving it. Text first: `screen` lists what is visible with ids,
// an action waits for the screen to settle (never a fixed sleep) and then shows the new screen.
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import type { Phone } from "./adb";
import { checkTyped } from "./bridge";
import { type Ctx, EmuError, paths } from "./ctx";
import { readState, touch } from "./state";
import { type Element, type ScreenInfo, center, formatScreen, parseDump, pickByText, readScreen, refind } from "./screen";

export interface Settled {
  info: ScreenInfo;
  settled: boolean;
  ms: number;
}

export async function read(phone: Phone, opts: { all?: boolean } = {}): Promise<ScreenInfo> {
  return readScreen(parseDump(await phone.dump()), opts);
}

/**
 * Waits until the screen has stopped changing, then reads it once. "Stopped" is two screenshots
 * in a row that are the same (a screenshot is 0.25 s, a read of the elements 2 s, so the cheap one
 * does the waiting), and the read is checked against one more screenshot: if the screen moved while
 * it was being read, it goes round again. Gives up after `timeoutMs` and says so. No fixed sleeps.
 */
export async function settle(phone: Phone, opts: { timeoutMs?: number; all?: boolean; first?: boolean } = {}): Promise<Settled> {
  const c = phone.c;
  const t0 = c.now();
  const limit = t0 + (opts.timeoutMs ?? 12_000);
  const frame = async () => Bun.hash(await phone.screenshot());
  if (!opts.first) await c.sleep(150); // let the tap start whatever it starts
  let prev = await frame();
  while (c.now() < limit) {
    await c.sleep(150);
    let cur = await frame();
    while (cur !== prev && c.now() < limit) {
      prev = cur;
      await c.sleep(150);
      cur = await frame();
    }
    if (cur !== prev) break;
    const info = await read(phone, opts);
    if ((await frame()) === cur) return { info, settled: true, ms: c.now() - t0 };
    prev = await frame();
  }
  return { info: await read(phone, opts), settled: false, ms: c.now() - t0 };
}

async function head(phone: Phone, info: ScreenInfo, s: Settled | null): Promise<string> {
  const focus = await phone.focus().catch(() => "");
  const sys = info.system ? ` (+${info.system} system)` : "";
  const state = s ? (s.settled ? ` · settled in ${(s.ms / 1000).toFixed(1)}s` : ` · still changing after ${(s.ms / 1000).toFixed(0)}s`) : "";
  return `screen ${info.width}x${info.height}${focus ? ` · ${focus}` : ""} · ${info.elements.length} elements${sys}${state}`;
}

/** Remembers what ids meant, so `tap 3` is the 3 that was printed. */
function remember(c: Ctx, info: ScreenInfo) {
  touch(c, { screen: { at: c.now(), elements: info.elements } });
}

export async function show(phone: Phone, s: Settled | null, info?: ScreenInfo): Promise<string> {
  const i = info ?? s!.info;
  remember(phone.c, i);
  return formatScreen(i, await head(phone, i, s));
}

export async function saveShot(phone: Phone, name?: string): Promise<string> {
  const c = phone.c;
  const dir = paths(c).shots;
  mkdirSync(dir, { recursive: true });
  const file = name ? (name.includes("/") ? name : join(dir, name)) : join(dir, `shot-${c.now()}.png`);
  writeFileSync(file, await phone.screenshot());
  return file;
}

/** Which element is meant: an id from the last `screen`, a piece of its text, or (with `at`) a position. */
export async function resolveTarget(phone: Phone, spec: string): Promise<{ element?: Element; x: number; y: number; what: string }> {
  const c = phone.c;
  const at = /^(\d+),(\d+)$/.exec(spec);
  if (at) return { x: +at[1], y: +at[2], what: `position ${spec}` };
  const stored = readState(c)?.screen?.elements ?? [];
  if (/^\d+$/.test(spec)) {
    const before = stored.find((e) => e.id === Number(spec));
    if (!before) throw new EmuError(stored.length ? `there is no element ${spec} (the last screen listed 1-${stored.length}). Run \`screen\`.` : "no screen has been read yet: run `screen` first, then tap by id.");
    // The screen may have moved on since it was read: find the same element again rather than tapping a stale spot.
    const now = (await read(phone)).elements;
    const found = refind(before, now);
    if (!found) throw new EmuError(`element ${spec} (${before.role} '${before.label}') is no longer on the screen. Run \`screen\` again.`);
    const p = center(found.bounds);
    return { element: found, ...p, what: `${found.role} ${found.label ? `'${found.label}'` : "(no text)"}` };
  }
  const now = (await read(phone)).elements;
  const pick = pickByText(now, spec);
  if (!pick.ok) throw new EmuError(pick.message);
  const p = center(pick.element.bounds);
  return { element: pick.element, ...p, what: `${pick.element.role} '${pick.element.label}'` };
}

export const KEYS: Record<string, number> = {
  home: 3, back: 4, enter: 66, return: 66, tab: 61, space: 62, delete: 67, backspace: 67, del: 67, esc: 111, escape: 111, menu: 82, recents: 187,
  up: 19, down: 20, left: 21, right: 22, search: 84, volume_up: 24, volume_down: 25, power: 26, forward_delete: 112, move_home: 122, move_end: 123,
};

export function keyCode(name: string): number {
  const n = name.toLowerCase();
  if (KEYS[n]) return KEYS[n];
  if (/^\d+$/.test(n)) return Number(n);
  if (/^keycode_[a-z0-9_]+$/.test(n)) return -1; // passed by name below
  throw new EmuError(`unknown key "${name}". Names: ${Object.keys(KEYS).join(", ")}, or KEYCODE_X, or a number.`);
}

/** `input text` takes one shell word; spaces are %s, and anything it would mangle is refused rather than typed wrong. */
export function inputTextArg(text: string): string {
  if (/[^\x20-\x7e]/.test(text)) throw new EmuError("`type` sends plain ASCII only (the phone's `input text` can't type other characters).");
  if (text.includes("%")) throw new EmuError("`type` can't send a % (the phone's `input text` reads %s as a space).");
  return "'" + text.replace(/ /g, "%s").replace(/'/g, "'\\''") + "'";
}

export async function pressKey(phone: Phone, name: string) {
  const code = keyCode(name);
  await phone.shell(`input keyevent ${code === -1 ? name.toUpperCase() : code}`);
}

export async function typeText(phone: Phone, text: string, opts: { enter?: boolean; clear?: boolean } = {}) {
  checkTyped(phone.c, text); // the pairing guard: only the throwaway bridge's address may be typed
  if (opts.clear) await phone.shell("input keycombination KEYCODE_CTRL_LEFT KEYCODE_A; input keyevent 67");
  if (text) await phone.shell(`input text ${inputTextArg(text)}`);
  if (opts.enter) await phone.shell("input keyevent 66");
}

export async function tap(phone: Phone, spec: string, opts: { long?: boolean } = {}): Promise<string> {
  const t = await resolveTarget(phone, spec);
  await phone.shell(opts.long ? `input swipe ${t.x} ${t.y} ${t.x} ${t.y} 800` : `input tap ${t.x} ${t.y}`);
  return `${opts.long ? "long-pressed" : "tapped"} ${t.what}`;
}

export async function swipe(phone: Phone, dir: string, opts: { ms?: number } = {}): Promise<string> {
  const m = /^(\d+),(\d+)$/;
  const ms = opts.ms ?? 300;
  const parts = dir.split(/\s+/);
  if (parts.length === 2 && m.test(parts[0]) && m.test(parts[1])) {
    const a = m.exec(parts[0])!;
    const b = m.exec(parts[1])!;
    await phone.shell(`input swipe ${a[1]} ${a[2]} ${b[1]} ${b[2]} ${ms}`);
    return `swiped ${parts[0]} -> ${parts[1]}`;
  }
  const size = /(\d+)x(\d+)/.exec(await phone.shell("wm size"));
  if (!size) throw new EmuError("could not read the screen size.");
  const w = +size[1];
  const h = +size[2];
  const f = { up: [0.5, 0.7, 0.5, 0.3], down: [0.5, 0.3, 0.5, 0.7], left: [0.8, 0.5, 0.2, 0.5], right: [0.2, 0.5, 0.8, 0.5] }[dir];
  if (!f) throw new EmuError(`swipe up, down, left or right (the finger moves that way, so "up" scrolls the content down), or two points "x1,y1 x2,y2".`);
  await phone.shell(`input swipe ${Math.round(f[0] * w)} ${Math.round(f[1] * h)} ${Math.round(f[2] * w)} ${Math.round(f[3] * h)} ${ms}`);
  return `swiped ${dir}`;
}

/** Waits for text to appear (or with `gone`, to leave), or just for the screen to settle. */
export async function waitFor(phone: Phone, text: string | undefined, opts: { gone?: boolean; timeoutMs?: number } = {}): Promise<Settled & { found: boolean }> {
  const c = phone.c;
  if (!text) return { ...(await settle(phone, { timeoutMs: opts.timeoutMs })), found: true };
  const t0 = c.now();
  const limit = t0 + (opts.timeoutMs ?? 15_000);
  for (;;) {
    const info = await read(phone);
    const has = pickByText(info.elements, text).ok || info.elements.some((e) => e.label.toLowerCase().includes(text.toLowerCase()));
    if (has !== !!opts.gone) {
      const s = await settle(phone, { first: true });
      return { ...s, found: true };
    }
    if (c.now() > limit) return { info, settled: false, ms: c.now() - t0, found: false };
    await c.sleep(500);
  }
}

export async function logs(phone: Phone, app: string | undefined, opts: { lines?: number; all?: boolean; level?: string }): Promise<string> {
  const n = opts.lines ?? 200;
  let pid = "";
  if (app && !opts.all) pid = (await phone.shell(`pidof ${app}`)).trim().split(/\s+/)[0] ?? "";
  const level = (opts.level ?? (pid ? "V" : "W")).toUpperCase();
  const r = await phone.adb(["logcat", "-d", "-v", "threadtime", "-t", String(n), ...(pid ? ["--pid", pid] : []), `*:${level}`]);
  const head = pid ? `# ${app} (pid ${pid}), last ${n} lines at ${level} and up` : `# whole phone${app && !opts.all ? ` (${app} is not running)` : ""}, last ${n} lines at ${level} and up`;
  return `${head}\n${r.out.trim()}`;
}

/** The app's package on the phone: the only one with "grovemobile" in it, else the most recently updated. */
export async function findApp(phone: Phone): Promise<string | undefined> {
  const list = (await phone.shell("pm list packages")).split("\n").map((l) => l.replace("package:", "").trim()).filter((p) => /grovemobile/.test(p));
  if (list.length <= 1) return list[0];
  let best: { p: string; t: string } | undefined;
  for (const p of list) {
    const t = /lastUpdateTime=(.+)/.exec(await phone.shell(`dumpsys package ${p} | grep -m1 lastUpdateTime`))?.[1] ?? "";
    if (!best || t > best.t) best = { p, t };
  }
  return best?.p;
}
