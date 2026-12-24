// The throwaway bridge, from the emulator's side: make it, let the phone trust it, point the
// phone at it, and refuse to point it anywhere else. (The bridge itself is ../bridge.ts.)
import { chmodSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import type { Phone } from "./adb";
import { type Ctx, EmuError, paths } from "./ctx";
import { isOurs, readState, stopOurs, touch, writeState, type BridgeState } from "./state";

/** The port the phone reaches the bridge on (its own localhost, through `adb reverse`). */
export const PHONE_PORT = 8443;
export const bridgeAddress = `https://localhost:${PHONE_PORT}`;

/** A throwaway CA, and a certificate for localhost signed by it. They live two days and never leave this folder. */
export async function makeCerts(c: Ctx, dir: string): Promise<{ ca: string; cert: string; key: string; hash: string }> {
  mkdirSync(dir, { recursive: true });
  const f = (n: string) => join(dir, n);
  const sh = async (args: string[]) => {
    const r = await c.exec("openssl", args);
    if (r.code !== 0) throw new EmuError(`openssl failed (${args[0]}): ${r.err.trim().split("\n").pop()}`, r.code === 127 ? 2 : 1);
    return r.out;
  };
  await sh(["req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes", "-keyout", f("ca.key"), "-out", f("ca.crt"), "-days", "2", "-subj", "/CN=grove-emu-throwaway-ca"]);
  await sh(["req", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes", "-keyout", f("srv.key"), "-out", f("srv.csr"), "-subj", "/CN=localhost"]);
  writeFileSync(f("ext.cnf"), "subjectAltName=DNS:localhost,IP:127.0.0.1\nextendedKeyUsage=serverAuth\n");
  await sh(["x509", "-req", "-in", f("srv.csr"), "-CA", f("ca.crt"), "-CAkey", f("ca.key"), "-CAcreateserial", "-out", f("srv.crt"), "-days", "2", "-extfile", f("ext.cnf")]);
  const hash = (await sh(["x509", "-subject_hash_old", "-noout", "-in", f("ca.crt")])).trim();
  for (const k of ["ca.key", "srv.key"]) chmodSync(f(k), 0o600);
  return { ca: f("ca.crt"), cert: f("srv.crt"), key: f("srv.key"), hash };
}

/**
 * Makes the phone trust the throwaway CA, without touching the app (it is https-only and trusts
 * the system's authorities). The phone is a userdebug build, so adb can be root: the CA is added
 * to a private copy of the system store, mounted over it in each zygote's mount namespace (new
 * app processes inherit it). Nothing persists past a reboot, and nothing on the host changes.
 */
export async function trustCa(phone: Phone, caFile: string, hash: string): Promise<void> {
  const root = await phone.adb(["root"], { timeoutMs: 30_000 });
  if (root.code !== 0 && !/already running as root/.test(root.out + root.err)) throw new EmuError(`adb root was refused (${(root.err || root.out).trim()}): this needs a userdebug phone image.`);
  await phone.c.sleep(2500); // adbd restarts
  if (!(await phone.waitBooted(60_000))) throw new EmuError("the phone did not come back after `adb root`.");
  const push = await phone.adb(["push", caFile, `/data/local/tmp/${hash}.0`]);
  if (push.code !== 0) throw new EmuError(`could not copy the certificate to the phone: ${push.err.trim()}`);
  const store = "/apex/com.android.conscrypt/cacerts";
  const script = [
    "rm -rf /data/local/tmp/cacerts && mkdir -p /data/local/tmp/cacerts",
    `cp ${store}/* /data/local/tmp/cacerts/`,
    `cp /data/local/tmp/${hash}.0 /data/local/tmp/cacerts/`,
    "chmod 644 /data/local/tmp/cacerts/*",
    "chcon -R u:object_r:system_file:s0 /data/local/tmp/cacerts",
    `for z in zygote zygote64; do for p in $(pidof $z); do nsenter --mount=/proc/$p/ns/mnt -- /system/bin/mount --bind /data/local/tmp/cacerts ${store}; done; done`,
    `nsenter --mount=/proc/$(pidof zygote64 || pidof zygote | cut -d' ' -f1)/ns/mnt -- ls ${store} | grep -c ${hash}`,
  ].join("; ");
  const out = (await phone.shell(script)).trim().split("\n").pop();
  if (out !== "1") throw new EmuError("the phone's certificate store did not take the throwaway CA, so the app would not trust the throwaway bridge.");
}

/** The phone's own localhost:<PHONE_PORT> -> the bridge's TLS port, over the adb connection (no network involved). */
export async function reverse(phone: Phone, tlsPort: number): Promise<void> {
  const r = await phone.adb(["reverse", `tcp:${PHONE_PORT}`, `tcp:${tlsPort}`]);
  if (r.code !== 0) throw new EmuError(`adb reverse failed: ${r.err.trim()}`);
}

/** Starts the throwaway bridge and gets the phone to trust it and reach it. Pairing the app is `pairApp`. */
export async function startBridge(c: Ctx, phone: Phone): Promise<BridgeState> {
  const s = readState(c);
  if (s?.bridge && isOurs(c, s.bridge.pid, "bridge.ts")) return s.bridge;
  const dir = paths(c).bridge;
  rmSync(dir, { recursive: true, force: true });
  const certs = await makeCerts(c, join(dir, "tls"));
  const started = await c.spawnBridge(dir, certs.cert, certs.key);
  // Written the moment it exists, before anything else can fail, so `down` can always find it.
  const bridge: BridgeState = { pid: started.pid, dir, address: bridgeAddress, phonePort: PHONE_PORT, tlsPort: started.tlsPort };
  touch(c, { bridge });
  try {
    await trustCa(phone, certs.ca, certs.hash);
    await reverse(phone, started.tlsPort);
  } catch (e) {
    stopBridge(c);
    throw e;
  }
  return bridge;
}

export function stopBridge(c: Ctx) {
  const s = readState(c);
  if (!s?.bridge) return false;
  stopOurs(c, s.bridge.pid, "bridge.ts");
  const { bridge: _gone, ...rest } = s;
  writeState(c, { ...rest, lastUsed: c.now() });
  return true;
}

/** Does this text look like an address of a machine? (A host with a dot or a port, or a URL.) */
export const looksLikeAddress = (t: string) =>
  /^\s*[a-z][a-z0-9+.-]*:\/\//i.test(t) || // a URL
  /^\s*[a-z0-9-]+(\.[a-z0-9-]+)+\.?(:\d+)?(\/\S*)?\s*$/i.test(t) || // a dotted host, a trailing dot too
  /^\s*[a-z0-9-]+:\d{2,5}\s*$/i.test(t) || // host:port
  /^\s*\[?[0-9a-f]*:[0-9a-f:]*:[0-9a-f]*\]?(:\d+)?\s*$/i.test(t); // an IPv6 address, bracketed or not

/**
 * The guard on `type`: protection against mistakes, not a security boundary. Typing anything that
 * looks like an address is refused unless it is the throwaway bridge's own, so an agent doesn't
 * pair the virtual phone with a real bridge by accident. Text can be split over two `type` calls or
 * written in a way these patterns don't see, so the guard can't stop someone set on it; what keeps
 * the phone away from real machines is that it has no network at all (`up` proves that every
 * time, see runtime.ts `checkIsolation`).
 */
export function checkTyped(c: Ctx, text: string): void {
  if (!looksLikeAddress(text)) return;
  const b = readState(c)?.bridge;
  const norm = (t: string) => t.trim().toLowerCase().replace(/^https:\/\//, "").replace(/\/+$/, "");
  if (b && norm(text) === norm(b.address)) return;
  throw new EmuError(
    b
      ? `refusing to type "${text}": the only bridge this phone may pair with is the throwaway one, ${b.address}.`
      : `refusing to type "${text}": it looks like a bridge address, and the virtual phone may pair only with the throwaway bridge (\`up --bridge\`).`,
  );
}

export async function bridgeLog(c: Ctx): Promise<string> {
  try {
    return readFileSync(join(paths(c).bridge, "bridge.log"), "utf8");
  } catch {
    return "";
  }
}
