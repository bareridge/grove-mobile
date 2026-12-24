// `uiautomator dump` XML -> the short text an agent reads, and back to something to tap.
// Pure functions, no adb: tested with made-up dumps (test/android-emu.test.ts).

export interface Bounds {
  x1: number;
  y1: number;
  x2: number;
  y2: number;
}

export interface UiNode {
  attrs: Record<string, string>;
  children: UiNode[];
}

export interface Element {
  /** 1-based, in reading order; what `tap 3` means. */
  id: number;
  /** button, field, switch, check, radio, image or text. */
  role: string;
  /** What the person would read; "" when the element has no text of its own. */
  label: string;
  /** A field's current value. */
  value?: string;
  bounds: Bounds;
  resourceId: string;
  pkg: string;
  clickable: boolean;
  flags: string[];
}

const ENTITIES: Record<string, string> = { "&amp;": "&", "&lt;": "<", "&gt;": ">", "&quot;": '"', "&apos;": "'" };
const decode = (s: string) =>
  s
    .replace(/&(amp|lt|gt|quot|apos);/g, (m) => ENTITIES[m])
    .replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(Number(n)))
    .replace(/&#x([0-9a-f]+);/gi, (_, n) => String.fromCodePoint(parseInt(n, 16)));

/** Reads the dump's <node> tree. Tolerates the "UI hierchary dumped to:" line uiautomator prints after it. */
export function parseDump(xml: string): UiNode[] {
  const roots: UiNode[] = [];
  const stack: UiNode[] = [];
  const tag = /<node\b([^>]*?)(\/?)>|<\/node>/g;
  let m: RegExpExecArray | null;
  while ((m = tag.exec(xml))) {
    if (m[0].startsWith("</")) {
      stack.pop();
      continue;
    }
    const attrs: Record<string, string> = {};
    for (const a of m[1].matchAll(/([\w:-]+)="([^"]*)"/g)) attrs[a[1]] = decode(a[2]);
    const node: UiNode = { attrs, children: [] };
    (stack.length ? stack[stack.length - 1].children : roots).push(node);
    if (!m[2]) stack.push(node);
  }
  return roots;
}

export function parseBounds(s: string | undefined): Bounds | null {
  const m = /^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$/.exec(s ?? "");
  return m ? { x1: +m[1], y1: +m[2], x2: +m[3], y2: +m[4] } : null;
}

export const center = (b: Bounds) => ({ x: Math.round((b.x1 + b.x2) / 2), y: Math.round((b.y1 + b.y2) / 2) });

function roleOf(a: Record<string, string>): string {
  const cls = (a.class ?? "").split(".").pop() ?? "";
  if (/EditText|AutoCompleteTextView/.test(cls) || a.editable === "true") return "field";
  if (/Switch|ToggleButton/.test(cls) || (a.checkable === "true" && !/CheckBox|RadioButton/.test(cls))) return "switch";
  if (/CheckBox/.test(cls)) return "check";
  if (/RadioButton/.test(cls)) return "radio";
  if (/Button/.test(cls)) return "button";
  if (/ImageView/.test(cls)) return a.clickable === "true" ? "button" : "image";
  if (a.clickable === "true") return "button";
  return "text";
}

const labelOf = (a: Record<string, string>) => (a.text || a["content-desc"] || "").replace(/\s+/g, " ").trim();

/** Every text found under a node, in order: what a clickable container with no text of its own says. */
function textsUnder(n: UiNode, out: string[] = []): string[] {
  for (const c of n.children) {
    const t = labelOf(c.attrs);
    if (t) out.push(t);
    textsUnder(c, out);
  }
  return out;
}

export interface ScreenInfo {
  width: number;
  height: number;
  elements: Element[];
  /** Elements of the status bar and the like (the system's own chrome), left out of `elements`. */
  system: number;
}

/**
 * The elements worth reading or tapping, in reading order. An element is a node with text or a
 * description, or one that can be tapped, typed into or switched. A tappable container with no
 * text takes the text under it; with none, it is listed anyway, saying it has no text, because
 * Compose does not always expose everything. `all` also lists the plain unlabeled containers.
 */
export function readScreen(roots: UiNode[], opts: { all?: boolean } = {}): ScreenInfo {
  let width = 0;
  let height = 0;
  const found: Omit<Element, "id">[] = [];
  let system = 0;
  const visit = (n: UiNode, consumed: boolean) => {
    const a = n.attrs;
    const b = parseBounds(a.bounds);
    if (b) {
      width = Math.max(width, b.x2);
      height = Math.max(height, b.y2);
    }
    const visible = b && b.x2 > b.x1 && b.y2 > b.y1 && a["visible-to-user"] !== "false";
    let childrenConsumed = consumed;
    if (visible && !consumed) {
      const own = labelOf(a);
      const interactive = a.clickable === "true" || a.checkable === "true" || a.editable === "true" || /EditText/.test(a.class ?? "") || a["long-clickable"] === "true";
      if (own || interactive || (opts.all && a.scrollable !== "true" && n.children.length === 0)) {
        const role = roleOf(a);
        let label = own;
        if (!label && interactive) label = [...new Set(textsUnder(n))].join(" · ");
        const el: Omit<Element, "id"> = {
          role,
          label: role === "field" ? a.hint || a["content-desc"] || "" : label,
          bounds: b!,
          resourceId: a["resource-id"] ?? "",
          pkg: a.package ?? "",
          clickable: a.clickable === "true",
          flags: [],
        };
        if (role === "field") el.value = a.text && a.text !== a.hint ? a.text : "";
        if (a.checked === "true") el.flags.push("on");
        else if (a.checkable === "true") el.flags.push("off");
        if (a.enabled === "false") el.flags.push("disabled");
        if (a.focused === "true") el.flags.push("focused");
        if (a.selected === "true") el.flags.push("selected");
        if (a.password === "true") el.flags.push("password");
        // A tappable container that said what is under it hides those texts from the list.
        if (interactive && !own && label) childrenConsumed = true;
        found.push(el);
      }
    }
    for (const c of n.children) visit(c, childrenConsumed);
  };
  for (const r of roots) visit(r, false);
  // Reading order: top to bottom, then left to right, with a little slack so one row stays one row.
  const rows = (e: Omit<Element, "id">) => Math.round(e.bounds.y1 / 12);
  found.sort((p, q) => rows(p) - rows(q) || p.bounds.x1 - q.bounds.x1);
  // The system's own chrome (status bar, navigation pill) is noise unless that is all there is.
  const app = found.filter((e) => e.pkg !== "com.android.systemui");
  const shown = app.length ? app : found;
  system = found.length - shown.length;
  return { width, height, elements: shown.map((e, i) => ({ ...e, id: i + 1 })), system };
}

const q = (s: string) => `'${(s.length > 110 ? s.slice(0, 109) + "…" : s).replace(/'/g, "’")}'`;

/** `3 button 'Add bridge'`: what one element looks like in the listing. */
export function formatElement(e: Element): string {
  const c = center(e.bounds);
  const flags = e.flags.length ? ` [${e.flags.join(", ")}]` : "";
  if (e.role === "field") {
    const v = e.flags.includes("password") ? (e.value ? " = ••••" : "") : e.value ? ` = ${q(e.value)}` : " (empty)";
    return `${e.id} field ${e.label ? q(e.label) : "(no label)"}${v}${flags}`;
  }
  if (!e.label) {
    const rid = e.resourceId ? `; id ${e.resourceId.split("/").pop()}` : "";
    return `${e.id} ${e.role} (no text${rid}; at ${c.x},${c.y})${flags}`;
  }
  return `${e.id} ${e.role} ${q(e.label)}${flags}`;
}

export function formatScreen(info: ScreenInfo, head: string): string {
  const lines = [head, ...info.elements.map(formatElement)];
  if (!info.elements.length) lines.push("(nothing readable: the screen may be blank or still drawing; try `wait`, or `screen --shot`)");
  const noText = info.elements.filter((e) => !e.label && e.role !== "field").length;
  const noLabel = info.elements.filter((e) => !e.label && e.role === "field").length;
  if (noText) lines.push(`(${noText} element${noText === 1 ? " has" : "s have"} no text: Compose does not always expose names. Tap by id, or by position with \`tap X,Y\`; \`screen --shot\` shows it.)`);
  if (noLabel) lines.push(`(${noLabel} field${noLabel === 1 ? " shows" : "s show"} no label: Compose draws a field's label without exposing it. They are in reading order; \`screen --shot\` shows which is which.)`);
  return lines.join("\n");
}

/** What makes an element "the same one" after the screen redraws. */
export const keyOf = (e: Pick<Element, "role" | "label" | "resourceId">) => `${e.role}|${e.label}|${e.resourceId}`;

/** A fingerprint of the app's screen: two equal ones in a row mean it has settled. The clock and signal bars are the system's, so they don't count. */
export function signature(info: ScreenInfo): string {
  return info.elements.map((e) => `${keyOf(e)}|${e.value ?? ""}|${e.flags.join(",")}|${e.bounds.x1},${e.bounds.y1},${e.bounds.x2},${e.bounds.y2}`).join("\n");
}

export type Choice = { ok: true; element: Element } | { ok: false; message: string };

/** `tap "Add bridge"`: exact label first, then starts with, then contains; one match or a list to choose from. */
export function pickByText(els: Element[], text: string): Choice {
  const want = text.trim().toLowerCase();
  const lab = (e: Element) => e.label.toLowerCase();
  for (const test of [(e: Element) => lab(e) === want, (e: Element) => lab(e).startsWith(want), (e: Element) => lab(e).includes(want)]) {
    const hits = els.filter((e) => e.label && test(e));
    if (hits.length === 1) return { ok: true, element: hits[0] };
    if (hits.length > 1) return { ok: false, message: `"${text}" matches ${hits.length} elements, tap one by id:\n${hits.map(formatElement).join("\n")}` };
  }
  return { ok: false, message: `nothing on the screen says "${text}". Run \`screen\` to see what is there.` };
}

/** `tap 3` after the screen redrew: the same element again, the nearest one if there are several, or null. */
export function refind(before: Element, now: Element[]): Element | null {
  const same = now.filter((e) => keyOf(e) === keyOf(before));
  if (!same.length) return null;
  const c = center(before.bounds);
  const dist = (e: Element) => {
    const d = center(e.bounds);
    return Math.hypot(d.x - c.x, d.y - c.y);
  };
  return same.sort((a, b) => dist(a) - dist(b))[0];
}
