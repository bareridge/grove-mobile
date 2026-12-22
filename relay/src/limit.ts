// Per-token rate limiting in Workers KV, keyed by a SHA-256 of the token (the relay never
// stores a token itself). A fixed window counter, plus overrides per token hash:
//   limit:<hash>  = "unlimited" | a whole number (pushes per window; 0 blocks the token)
//   count:<hash>:<window> = pushes seen in that window (expires by itself)
// KV is eventually consistent and a read-then-write isn't atomic, so the limit is approximate
// under bursts: it stops a runaway bridge, it is not a billing meter.

export interface KV {
  get(key: string): Promise<string | null>;
  put(key: string, value: string, opts?: { expirationTtl?: number }): Promise<void>;
}

export interface LimitConfig {
  limit: number; // default pushes per window
  windowSec: number;
}

export const DEFAULT_LIMIT: LimitConfig = { limit: 30, windowSec: 60 };

export async function tokenHash(token: string): Promise<string> {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(token));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

/** An override's value: "unlimited" (any case), or a whole number >= 0; anything else is ignored. */
export function parseOverride(v: string | null): number | "unlimited" | null {
  if (v === null) return null;
  const s = v.trim().toLowerCase();
  if (s === "unlimited") return "unlimited";
  return /^\d{1,9}$/.test(s) ? Number(s) : null;
}

export type Verdict = { allowed: true } | { allowed: false; retryAfter: number };

export async function checkLimit(kv: KV, hash: string, cfg: LimitConfig, nowMs: number): Promise<Verdict> {
  try {
    const override = parseOverride(await kv.get(`limit:${hash}`));
    if (override === "unlimited") return { allowed: true };
    const limit = override ?? cfg.limit;
    const window = Math.floor(nowMs / 1000 / cfg.windowSec);
    const key = `count:${hash}:${window}`;
    const seen = Number((await kv.get(key)) ?? 0) || 0;
    if (seen >= limit) return { allowed: false, retryAfter: Math.max(1, (window + 1) * cfg.windowSec - Math.floor(nowMs / 1000)) };
    // KV's smallest expirationTtl is 60 s
    await kv.put(key, String(seen + 1), { expirationTtl: Math.max(60, cfg.windowSec * 2) });
    return { allowed: true };
  } catch {
    // KV allows ~1 write/s per key and can fail transiently; fail open rather than losing a push.
    return { allowed: true };
  }
}
