# The push relay (Cloudflare Worker)

`relay/` is a small, stateless Cloudflare Worker. It holds one Firebase service-account key and turns a bridge's wake-up request into an FCM push, so a person using the **official APK** needs no Firebase project of their own. The APK carries Bare Ridge's `google-services.json`; the bridge only needs to know the relay's URL (`GM_FCM_RELAY_URL`, the bridge side of [bareridge/grove#173](https://github.com/bareridge/grove/issues/173)). Self-hosters are unaffected: `GM_FCM_KEY_FILE` (direct FCM, with your own project) and a relay URL of your own both keep working.

```
bridge ──POST /push {token, data}──▶ relay (Worker, key in a secret) ──FCM v1──▶ phone wakes ──▶ asks its bridge over the tailnet
```

## What it sees, and what it refuses

It sees an opaque FCM token and six short fields, the same ones `dataOf` in the bridge's `fcm.ts` sends Google: `count`, `tag`, `open`, `kind`, `priority` and `sub` (the subscription's opaque id, so the app wakes only the bridge that holds it). It forwards them as an empty, high-priority, **data-only** message (no `notification`, so no title or body exists to leak). Nothing else passes:

- unknown fields anywhere are a `400`; `tag` and `kind` are short lowercase slugs (`[a-z][a-z0-9_-]{0,31}`), `priority` is `low|default|high|urgent`, `count` a whole number 0–9999, `sub` is 8 to 64 letters, digits, `-` or `_`, `open` is `/` or `/?pane=<id>` (matching herdr's pane-id shape, optionally prefixed with a grove id) of at most 120 characters, the body at most 4 KiB;
- no titles, agent words, URLs or Tailscale addresses can be expressed in that shape (a test checks it).

It stores no tokens. Rate-limit state is keyed by a SHA-256 of the token.

## The request and its answers

`POST /push`, JSON: `{"token": "<fcm token>", "data": {"count": "2", "tag": "agent", "open": "/?pane=w8%3Ap1", "kind": "waiting", "priority": "high"}}` (`count` may be a number or a string; `tag` is required, the rest optional).

| Status | Meaning | The bridge should |
| --- | --- | --- |
| `200` | sent to FCM | carry on |
| `400` | the request breaks the shape above | log it, keep the subscription |
| `410` | FCM says the token is `UNREGISTERED` or `INVALID_ARGUMENT` (app removed, token rotated) | drop the subscription (`gone`) |
| `429` + `Retry-After` | this token is over its limit | back off, keep the subscription |
| `502` | Firebase or the key failed | log it, keep the subscription |
| `404` / `405` | another path or method | — |

A relay deployed before it knew a field answers `400` to a push that carries it, so a relay is deployed before any bridge sends a new one (`sub` came with [grove-mobile#122](https://github.com/bareridge/grove-mobile/issues/122)).

## Rate limits

Per token, a fixed window: **30 pushes per 60 s** unless changed (`DEFAULT_LIMIT`, `WINDOW_SECONDS` in `wrangler.toml`). Counters live in the `RATE_LIMITS` KV namespace under `count:<sha256(token)>:<window>` and expire on their own. KV is eventually consistent and the count isn't atomic, so the limit is approximate under a burst: it stops a runaway bridge, it is not a meter.

**Overrides per token** are one KV key, `limit:<sha256(token)>`, whose value is:

- `unlimited`: no limit for that token;
- a whole number: pushes per window for that token (higher or lower than the default; `0` blocks it).

Anything else is ignored (the default applies). Manage them with the script, which hashes the token for you and calls `wrangler`:

```sh
cd relay
bun scripts/token-limit.ts set <token> unlimited     # or a number, e.g. 300
bun scripts/token-limit.ts get <token>
bun scripts/token-limit.ts remove <token>
bun scripts/token-limit.ts list                      # the hashes that have an override
bun scripts/token-limit.ts set --hash <64 hex> 120   # by hash, when you only have the hash
```

The script prints the hash it used, which is how you refer to a token afterwards: the relay never logs one. Or by hand: `wrangler kv key put "limit:<hash>" unlimited --binding RATE_LIMITS --remote`. A change takes effect within about a minute (KV's cache).

## Deploy

One time, with a Cloudflare account and the Firebase project the official APK is built for:

1. `cd relay && bun install` (wrangler).
2. `bunx wrangler kv namespace create RATE_LIMITS`, then put the id it prints in `wrangler.toml` (`[[kv_namespaces]]`). An id isn't a secret.
3. Firebase console > Project settings > Service accounts > Generate new private key. Then, without ever printing it or committing it:
   `bunx wrangler secret put FIREBASE_SERVICE_ACCOUNT < key.json`, and delete the downloaded file. It must be from the same project as the `google-services.json` in the APK, or pushes fail (`502`).
4. `bunx wrangler deploy`. The `routes` entry in `wrangler.toml` serves the official relay at `https://fcm-relay.jjrpf.com` (the zone must be on the same Cloudflare account); for a relay of your own, change or remove it. Its URL is what bridges are given as `GM_FCM_RELAY_URL`.
5. Check: `curl -i -X POST <url>/push -d '{}'` answers `400`; a real test comes from the app's **Send a test** once a bridge uses the relay.

Rotating the key is `wrangler secret put` again; the Worker notices the new value on its next request.

Not here on purpose: no user data, no logs of tokens, no accounts. The relay's worst case is spam to a phone whose token you already have, which the per-token limit bounds; a bridge-side shared secret can be added later if abuse appears.

## Develop

`bun test` (from the repo root) runs `relay/test/` with fakes for Google and KV; `bun run typecheck` checks `relay/` too. `bunx wrangler dev` runs it locally.
