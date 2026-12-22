// The Grove push relay: a stateless Cloudflare Worker that holds one Firebase service-account key
// and turns a bridge's wake-up request into an FCM push, so a person with the official APK needs
// no Firebase project of their own. It sees an opaque token and a count, a kind and a path, never
// words. POST /push {token, data} ->
//   200 sent · 400 bad request · 410 the token is dead (the bridge drops it) ·
//   429 rate limited (Retry-After) · 502 Firebase or the key failed · 405/404 anything else.
import { FcmSender, parseServiceAccount, type Fetch } from "./fcm";
import { checkLimit, DEFAULT_LIMIT, tokenHash, type KV, type LimitConfig } from "./limit";
import { checkWakeUp } from "./validate";

export interface Env {
  /** Secret: the service-account key's JSON (`wrangler secret put FIREBASE_SERVICE_ACCOUNT`). */
  FIREBASE_SERVICE_ACCOUNT: string;
  /** KV namespace for rate-limit counters and per-token overrides. */
  RATE_LIMITS: KV;
  /** Optional vars: the default pushes per window and the window's length in seconds. */
  DEFAULT_LIMIT?: string;
  WINDOW_SECONDS?: string;
}

const MAX_BODY = 4096;

const reply = (status: number, body: Record<string, unknown>, headers: Record<string, string> = {}) =>
  new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json", "cache-control": "no-store", ...headers } });

const positive = (v: string | undefined, dflt: number) => (v && /^\d{1,9}$/.test(v) && Number(v) > 0 ? Number(v) : dflt);

export function configOf(env: Env): LimitConfig {
  return { limit: positive(env.DEFAULT_LIMIT, DEFAULT_LIMIT.limit), windowSec: positive(env.WINDOW_SECONDS, DEFAULT_LIMIT.windowSec) };
}

// One sender per isolate, so its cached access token is reused between requests. A different
// key (a rotated secret) makes a new one.
let sender: { raw: string; s: FcmSender } | null = null;
let senderHttp: Fetch | undefined;
export const resetSender = (http?: Fetch) => {
  sender = null;
  senderHttp = http;
};

export async function handle(req: Request, env: Env, now: () => number = Date.now): Promise<Response> {
  const url = new URL(req.url);
  if (url.pathname !== "/push") return reply(404, { error: "not found" });
  if (req.method !== "POST") return reply(405, { error: "POST only" }, { allow: "POST" });

  const text = await req.text();
  if (text.length > MAX_BODY) return reply(400, { error: "body too large" });
  let body: unknown;
  try {
    body = JSON.parse(text);
  } catch {
    return reply(400, { error: "body is not JSON" });
  }
  const checked = checkWakeUp(body);
  if (!checked.ok) return reply(400, { error: checked.error });
  const { token, data } = checked.value;

  const verdict = await checkLimit(env.RATE_LIMITS, await tokenHash(token), configOf(env), now());
  if (!verdict.allowed) return reply(429, { error: "rate limited", retryAfter: verdict.retryAfter }, { "retry-after": String(verdict.retryAfter) });

  try {
    if (!sender || sender.raw !== env.FIREBASE_SERVICE_ACCOUNT) sender = { raw: env.FIREBASE_SERVICE_ACCOUNT, s: new FcmSender(parseServiceAccount(env.FIREBASE_SERVICE_ACCOUNT), senderHttp, now) };
    const r = await sender.s.send(token, data);
    if (r.kind === "ok") return reply(200, { ok: true });
    if (r.kind === "gone") return reply(410, { error: "the token is not registered" });
    return reply(502, { error: `Firebase answered ${r.status}` });
  } catch (e: any) {
    // never echo the key or Google's text beyond a short reason
    return reply(502, { error: String(e?.message ?? "push failed").slice(0, 200) });
  }
}

export default { fetch: (req: Request, env: Env) => handle(req, env) };
