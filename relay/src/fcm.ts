// FCM HTTP v1 from a Cloudflare Worker: the service-account key signs a short-lived RS256 JWT
// (Web Crypto, no library), Google trades it for an access token, and each push is one POST.
// The access token is cached while this isolate lives, so most requests make one subrequest.

export interface ServiceAccount {
  project_id: string;
  client_email: string;
  private_key: string;
  token_uri?: string;
}

export type Fetch = (input: string, init?: RequestInit) => Promise<Response>;

const SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
const TOKEN_URI = "https://oauth2.googleapis.com/token";

const b64url = (b: ArrayBuffer | string) => {
  const bytes = typeof b === "string" ? new TextEncoder().encode(b) : new Uint8Array(b);
  let s = "";
  for (const x of bytes) s += String.fromCharCode(x);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
};

export function parseServiceAccount(secret: string | undefined): ServiceAccount {
  let k: any;
  try {
    k = JSON.parse(secret ?? "");
  } catch {
    throw new Error("FIREBASE_SERVICE_ACCOUNT is not set to the key's JSON");
  }
  for (const f of ["project_id", "client_email", "private_key"]) if (typeof k?.[f] !== "string" || !k[f]) throw new Error(`FIREBASE_SERVICE_ACCOUNT is not a service-account key (no ${f})`);
  return k;
}

async function importKey(pem: string): Promise<CryptoKey> {
  const der = atob(pem.replace(/-----[A-Z ]+-----/g, "").replace(/\s+/g, ""));
  const bytes = Uint8Array.from(der, (c) => c.charCodeAt(0));
  return crypto.subtle.importKey("pkcs8", bytes, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
}

/** The signed request for an access token (an RS256 JWT, valid for an hour). */
export async function signAssertion(key: ServiceAccount, nowSec: number): Promise<string> {
  const head = b64url(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const body = b64url(JSON.stringify({ iss: key.client_email, scope: SCOPE, aud: key.token_uri || TOKEN_URI, iat: nowSec, exp: nowSec + 3600 }));
  const sig = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", await importKey(key.private_key), new TextEncoder().encode(`${head}.${body}`));
  return `${head}.${body}.${b64url(sig)}`;
}

export type Sent = { kind: "ok" } | { kind: "gone" } | { kind: "error"; status: number; message: string };

export class FcmSender {
  private access: { token: string; until: number } | null = null;

  constructor(
    private key: ServiceAccount,
    private http: Fetch = (u, i) => fetch(u, i),
    private now: () => number = Date.now,
  ) {}

  private async accessToken(): Promise<string> {
    if (this.access && this.now() < this.access.until - 60000) return this.access.token;
    const res = await this.http(this.key.token_uri || TOKEN_URI, {
      method: "POST",
      headers: { "content-type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({ grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer", assertion: await signAssertion(this.key, Math.floor(this.now() / 1000)) }),
    });
    const doc: any = await res.json().catch(() => ({}));
    if (!res.ok || typeof doc.access_token !== "string") throw new Error(`Google refused the key: ${doc.error_description || doc.error || res.status}`);
    this.access = { token: doc.access_token, until: this.now() + (Number(doc.expires_in) || 3600) * 1000 };
    return doc.access_token;
  }

  /** An empty-bodied, high-priority, data-only push: it wakes the app, which then asks its bridge. */
  async send(token: string, data: Record<string, string>): Promise<Sent> {
    const res = await this.http(`https://fcm.googleapis.com/v1/projects/${encodeURIComponent(this.key.project_id)}/messages:send`, {
      method: "POST",
      headers: { authorization: `Bearer ${await this.accessToken()}`, "content-type": "application/json" },
      body: JSON.stringify({ message: { token, data, android: { priority: "HIGH", ttl: "3600s" } } }),
    });
    if (res.ok) return { kind: "ok" };
    if (res.status === 401) this.access = null; // an expired token: the next push asks again
    const err: any = (await res.json().catch(() => ({}))).error ?? {};
    const code = JSON.stringify(err.details ?? "") + String(err.status ?? "");
    // The token itself is dead: the app was removed or its token rotated.
    if (res.status === 404 || /UNREGISTERED|INVALID_ARGUMENT/.test(code)) return { kind: "gone" };
    return { kind: "error", status: res.status, message: String(err.message ?? "") };
  }
}
