// Strict validation of a bridge's wake-up request. The relay is zero-knowledge on purpose:
// it accepts an opaque FCM token and six short, constrained fields (count, priority, the subscription's opaque id, `/` or
// `/?pane=<id>`, and short lowercase slug `tag`/`kind`), and nothing else, so no titles,
// agent words, URLs, or Tailscale addresses can pass through it.

export interface WakeUp {
  token: string;
  data: Record<string, string>;
}

export type Checked = { ok: true; value: WakeUp } | { ok: false; error: string };

const FIELDS = ["count", "tag", "open", "kind", "priority", "sub"] as const;
const PRIORITIES = new Set(["low", "default", "high", "urgent"]);
// A herdr pane id is w<workspace>:p<pane>, letters or digits (w1W:p1), after "<grove id>/" when the
// pane is in a grove's own herdr; the bridge percent-encodes the whole of it.
const OPEN = /^\/(?:\?pane=(?:[A-Za-z0-9][A-Za-z0-9_-]{0,30}(?:\/|%2F))?w[A-Za-z0-9]{1,8}(?::|%3A)p[A-Za-z0-9]{1,8})?$/;

/** A token the phone's app got from Firebase: opaque, no spaces (the same test the bridge makes). */
export const validToken = (t: unknown): t is string => typeof t === "string" && t.length >= 20 && t.length <= 4096 && /^[\x21-\x7e]+$/.test(t);

const plain = (v: unknown): v is Record<string, unknown> => typeof v === "object" && v !== null && !Array.isArray(v);

export function checkWakeUp(body: unknown): Checked {
  if (!plain(body)) return { ok: false, error: "the body must be a JSON object" };
  for (const k of Object.keys(body)) if (k !== "token" && k !== "data") return { ok: false, error: `unknown field ${JSON.stringify(k.slice(0, 40))}` };
  if (!validToken(body.token)) return { ok: false, error: "token is not an FCM registration token" };
  if (!plain(body.data)) return { ok: false, error: "data must be an object" };
  const d = body.data;
  for (const k of Object.keys(d)) if (!(FIELDS as readonly string[]).includes(k)) return { ok: false, error: `unknown data field ${JSON.stringify(k.slice(0, 40))}` };

  const out: Record<string, string> = {};
  // count: a whole number, as a number or as FCM's string form of one
  const count = d.count;
  if (typeof count === "number" ? !Number.isInteger(count) : typeof count !== "string" || !/^\d{1,4}$/.test(count)) return { ok: false, error: "count must be a whole number from 0 to 9999" };
  const n = Number(count);
  if (n < 0 || n > 9999) return { ok: false, error: "count must be a whole number from 0 to 9999" };
  out.count = String(n);

  const word = (name: string, v: unknown, required: boolean): string | null => {
    if (v === undefined) return required ? `${name} is required` : null;
    if (typeof v !== "string" || !/^[a-z][a-z0-9_-]{0,31}$/.test(v)) return `${name} must be a short lowercase word`;
    out[name] = v;
    return null;
  };
  const bad = word("tag", d.tag, true) ?? word("kind", d.kind, false);
  if (bad) return { ok: false, error: bad };

  if (d.priority !== undefined) {
    if (typeof d.priority !== "string" || !PRIORITIES.has(d.priority)) return { ok: false, error: "priority must be low, default, high or urgent" };
    out.priority = d.priority;
  }
  if (d.sub !== undefined) {
    // the subscription's opaque id, so the app wakes only the bridge that holds it
    if (typeof d.sub !== "string" || !/^[A-Za-z0-9_-]{8,64}$/.test(d.sub)) return { ok: false, error: "sub must be a subscription id" };
    out.sub = d.sub;
  }
  if (d.open !== undefined) {
    // the app route a tap opens (/ or /?pane=<id>): pane ids, never paths or words
    if (typeof d.open !== "string" || d.open.length > 120 || !OPEN.test(d.open)) return { ok: false, error: "open must be / or /?pane=<id>" };
    out.open = d.open;
  }
  return { ok: true, value: { token: body.token, data: out } };
}
