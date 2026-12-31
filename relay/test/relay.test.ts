import { beforeEach, describe, expect, test } from "bun:test";
import { generateKeyPairSync } from "node:crypto";
import { handle, resetSender, type Env } from "../src/index";
import { checkWakeUp } from "../src/validate";
import { checkLimit, parseOverride, tokenHash, type KV } from "../src/limit";
import { plan } from "../scripts/token-limit";

const TOKEN = "fcm-token-" + "a".repeat(40);
const { privateKey } = generateKeyPairSync("rsa", { modulusLength: 2048, privateKeyEncoding: { type: "pkcs8", format: "pem" }, publicKeyEncoding: { type: "spki", format: "pem" } });
const KEY = JSON.stringify({ project_id: "demo-project", client_email: "relay@demo-project.iam.example", private_key: privateKey });

class MemoryKV implements KV {
  m = new Map<string, string>();
  async get(k: string) { return this.m.get(k) ?? null; }
  async put(k: string, v: string) { this.m.set(k, v); }
}

let kv: MemoryKV;
let calls: { url: string; init?: RequestInit }[];
let fcmAnswer: () => Response;

const env = (extra: Partial<Env> = {}): Env => ({ FIREBASE_SERVICE_ACCOUNT: KEY, RATE_LIMITS: kv, ...extra });
const post = (body: unknown, env_: Env = env(), now?: () => number) =>
  handle(new Request("https://relay.example/push", { method: "POST", body: typeof body === "string" ? body : JSON.stringify(body) }), env_, now);
const good = { token: TOKEN, data: { count: "2", tag: "agent", open: "/?pane=w8%3Ap1", kind: "waiting", priority: "high" } };

beforeEach(() => {
  kv = new MemoryKV();
  calls = [];
  fcmAnswer = () => new Response("{}", { status: 200 });
  resetSender(async (url, init) => {
    calls.push({ url, init });
    if (url.includes("oauth2")) return Response.json({ access_token: "ya29.test", expires_in: 3600 });
    return fcmAnswer();
  });
});

describe("POST /push", () => {
  test("forwards an empty data-only high-priority push and answers 200", async () => {
    const res = await post(good);
    expect(res.status).toBe(200);
    const push = calls.find((c) => c.url.includes("fcm.googleapis.com"))!;
    expect(push.url).toBe("https://fcm.googleapis.com/v1/projects/demo-project/messages:send");
    expect((push.init!.headers as any).authorization).toBe("Bearer ya29.test");
    const sent = JSON.parse(String(push.init!.body));
    expect(sent.message.token).toBe(TOKEN);
    expect(sent.message.data).toEqual({ count: "2", tag: "agent", open: "/?pane=w8%3Ap1", kind: "waiting", priority: "high" });
    expect(sent.message.android.priority).toBe("HIGH");
    expect(sent.message.notification).toBeUndefined();
  });

  test("signs an RS256 JWT for Google and reuses the access token", async () => {
    await post(good);
    await post(good);
    const oauth = calls.filter((c) => c.url.includes("oauth2"));
    expect(oauth.length).toBe(1);
    const form = new URLSearchParams(String(oauth[0].init!.body));
    const [head, body] = form.get("assertion")!.split(".").slice(0, 2).map((p) => JSON.parse(atob(p.replace(/-/g, "+").replace(/_/g, "/"))));
    expect(head.alg).toBe("RS256");
    expect(body.iss).toBe("relay@demo-project.iam.example");
    expect(body.scope).toBe("https://www.googleapis.com/auth/firebase.messaging");
  });

  test("410 when FCM says the token is unregistered", async () => {
    fcmAnswer = () => Response.json({ error: { status: "NOT_FOUND", details: [{ errorCode: "UNREGISTERED" }] } }, { status: 404 });
    expect((await post(good)).status).toBe(410);
    fcmAnswer = () => Response.json({ error: { status: "INVALID_ARGUMENT" } }, { status: 400 });
    expect((await post(good)).status).toBe(410);
  });

  test("502 for other Firebase failures and for a key Google refuses, without leaking text", async () => {
    fcmAnswer = () => Response.json({ error: { message: "secret detail" } }, { status: 500 });
    const res = await post(good);
    expect(res.status).toBe(502);
    expect(await res.text()).not.toContain("secret detail");
    resetSender(async () => Response.json({ error: "invalid_grant" }, { status: 400 }));
    expect((await post(good)).status).toBe(502);
  });

  test("502 when the secret is missing or not a key", async () => {
    expect((await post(good, env({ FIREBASE_SERVICE_ACCOUNT: "nope" }))).status).toBe(502);
  });

  test("400 for a bad body, 405 for a GET, 404 for another path", async () => {
    expect((await post("{not json")).status).toBe(400);
    expect((await post({ ...good, extra: 1 })).status).toBe(400);
    expect((await post("x".repeat(5000))).status).toBe(400);
    expect((await handle(new Request("https://relay.example/push"), env())).status).toBe(405);
    expect((await handle(new Request("https://relay.example/other", { method: "POST" }), env())).status).toBe(404);
    expect(calls.length).toBe(0); // nothing reached Google
  });
});

describe("validation: no arbitrary text gets through", () => {
  test("passes the subscription id through, and nothing else under that name", () => {
    const data = { count: 1, tag: "agent", sub: "3f2b8c1a-9d4e-4a6b-8f10-2c7d5e9a1b34" };
    const got = checkWakeUp({ token: TOKEN, data });
    expect(got.ok && got.value.data.sub).toBe(data.sub);
    for (const sub of ["", "short", "https://host.example.ts.net", "two words here", "a".repeat(65), 12345678])
      expect(checkWakeUp({ token: TOKEN, data: { ...data, sub } }).ok).toBe(false);
  });

  const data = (d: object) => checkWakeUp({ token: TOKEN, data: { count: 1, tag: "agent", ...d } });
  test("accepts the bridge's shapes", () => {
    expect(checkWakeUp(good).ok).toBe(true);
    expect(checkWakeUp({ token: TOKEN, data: { count: 3, tag: "grove-mobile", open: "/" } }).ok).toBe(true);
    expect(data({ open: "/?pane=w1:p1" }).ok).toBe(true);
    expect(data({ open: "/?pane=wsl/w1:p1" }).ok).toBe(true);
    expect(data({ open: "/?pane=wsl%2Fw8%3Ap1" }).ok).toBe(true);
    // the way the bridge writes it, with herdr's letters in the ids
    for (const pane of ["w1W:p1", "w24:pA", "wsl/w1X:p12"]) expect(data({ open: `/?pane=${encodeURIComponent(pane)}` }).ok).toBe(true);
  });
  test("rejects extra fields and free text", () => {
    expect(data({ title: "Waiting on you: acme/secret-repo" }).ok).toBe(false);
    expect(data({ tag: "Waiting on you" }).ok).toBe(false);
    expect(data({ kind: "x".repeat(40) }).ok).toBe(false);
    expect(data({ open: "http://100.64.0.1:7341/" }).ok).toBe(false);
    expect(data({ open: "/acme/secret-repo" }).ok).toBe(false);
    expect(data({ open: "/?pane=100.64.0.1:7341" }).ok).toBe(false);
    expect(data({ open: "/?pane=Waiting%20on%20you" }).ok).toBe(false);
    expect(data({ open: "/?pane=" + "a".repeat(200) }).ok).toBe(false);
    expect(data({ open: "/ some words" }).ok).toBe(false);
    expect(data({ priority: "loud" }).ok).toBe(false);
    expect(data({ count: -1 }).ok).toBe(false);
    expect(data({ count: 1.5 }).ok).toBe(false);
    expect(data({ count: "many" }).ok).toBe(false);
    expect(data({ count: 100000 }).ok).toBe(false);
    expect(checkWakeUp({ token: "short", data: { count: 1, tag: "a" } }).ok).toBe(false);
    expect(checkWakeUp({ token: "has space " + "a".repeat(30), data: { count: 1, tag: "a" } }).ok).toBe(false);
    expect(checkWakeUp({ token: TOKEN }).ok).toBe(false);
    expect(checkWakeUp([]).ok).toBe(false);
  });
});

describe("rate limits", () => {
  test("429 with Retry-After once the default is spent, per token, then again next window", async () => {
    const e = env({ DEFAULT_LIMIT: "2", WINDOW_SECONDS: "60" });
    const t0 = 1_000_000_000_000;
    expect((await post(good, e, () => t0)).status).toBe(200);
    expect((await post(good, e, () => t0 + 1000)).status).toBe(200);
    const res = await post(good, e, () => t0 + 2000);
    expect(res.status).toBe(429);
    expect(Number(res.headers.get("retry-after"))).toBeGreaterThan(0);
    expect(Number(res.headers.get("retry-after"))).toBeLessThanOrEqual(60);
    // another token is unaffected
    expect((await post({ ...good, token: TOKEN.replace("fcm", "fxx") }, e, () => t0 + 2000)).status).toBe(200);
    // the next window starts fresh
    expect((await post(good, e, () => t0 + 61_000)).status).toBe(200);
  });

  test("a limited request never reaches Google", async () => {
    const e = env({ DEFAULT_LIMIT: "1" });
    await post(good, e, () => 5_000_000);
    const before = calls.length;
    expect((await post(good, e, () => 5_000_001)).status).toBe(429);
    expect(calls.length).toBe(before);
  });

  test("an override raises, lowers or removes a token's limit", async () => {
    const hash = await tokenHash(TOKEN);
    const e = env({ DEFAULT_LIMIT: "1" });
    const t = 7_000_000_000;
    kv.m.set(`limit:${hash}`, "3");
    for (let i = 0; i < 3; i++) expect((await post(good, e, () => t + i)).status).toBe(200);
    expect((await post(good, e, () => t + 9)).status).toBe(429);
    kv.m.set(`limit:${hash}`, "Unlimited");
    for (let i = 0; i < 20; i++) expect((await post(good, e, () => t + 100 + i)).status).toBe(200);
    kv.m.set(`limit:${hash}`, "0");
    expect((await post(good, e, () => t + 200_000)).status).toBe(429);
  });

  test("a garbled override falls back to the default", async () => {
    expect(parseOverride("lots")).toBeNull();
    expect(parseOverride(" UNLIMITED ")).toBe("unlimited");
    expect(parseOverride("12")).toBe(12);
    const hash = await tokenHash(TOKEN);
    kv.m.set(`limit:${hash}`, "lots");
    const cfg = { limit: 1, windowSec: 60 };
    expect((await checkLimit(kv, hash, cfg, 1_000_000)).allowed).toBe(true);
    expect((await checkLimit(kv, hash, cfg, 1_000_001)).allowed).toBe(false);
  });

  test("the token is only ever kept as a hash", async () => {
    await post(good);
    for (const k of kv.m.keys()) expect(k).not.toContain(TOKEN);
  });

  test("a KV write failure does not lose the push", async () => {
    const failingKv: KV = {
      get: (k) => kv.get(k),
      put: async () => { throw new Error("KV 429: too many writes to the same key"); },
    };
    const res = await post(good, env({ RATE_LIMITS: failingKv }));
    expect(res.status).toBe(200);
    expect(calls.some((c) => c.url.includes("fcm.googleapis.com"))).toBe(true);
  });
});

describe("token-limit script", () => {
  const h = "a".repeat(64);
  test("builds the wrangler commands", () => {
    expect(plan("set", h, "unlimited")).toEqual(["kv", "key", "put", `limit:${h}`, "unlimited", "--binding", "RATE_LIMITS", "--remote"]);
    expect(plan("set", h, "120")[4]).toBe("120");
    expect(plan("get", h)[2]).toBe("get");
    expect(plan("remove", h)[2]).toBe("delete");
    expect(plan("list", null)).toContain("limit:");
  });
  test("refuses a bad limit or a missing token", () => {
    expect(() => plan("set", h, "lots")).toThrow();
    expect(() => plan("set", null, "5")).toThrow();
    expect(() => plan("nope", h)).toThrow();
  });
});
