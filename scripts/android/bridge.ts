// The throwaway bridge for the virtual phone (docs/android-emulator.md). It is the real bridge,
// from the pinned grove-bridge, but with nothing real behind it: a fake herdr, made-up grove
// answers (test/e2e/demo.ts), no login, vault, secrets or agents, and a home folder of its own.
// It never reads ~/.config, ~/.grove or anything else of the person's.
//
//   bun scripts/android/bridge.ts <dir> <cert.pem> <key.pem>
//
// <dir> is the bridge's whole world (its HOME, its notice store). It listens on 127.0.0.1 only,
// plain HTTP, with a TLS front on another loopback port: the app speaks https only, and the
// virtual phone trusts the certificate of that front alone (its own throwaway CA).
// The first line printed is JSON: {"port": <plain>, "tlsPort": <tls>}.
import { createServer as tlsServer } from "node:tls";
import { connect } from "node:net";
import { mkdirSync, readFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { startBridge } from "grove-bridge/bridge/server";
import { mobile } from "grove-bridge/bridge/mobile";
import { startFakeHerdr } from "../../test/fake-herdr";
import { DEMO_HELPER_SCREEN, DEMO_HELPER_TABS, DEMO_PANES, DEMO_WORKSPACES, demoGh, demoGrove, demoHelperPanes, demoHttp, demoJira, withHelpers, writeDemoChats } from "../../test/e2e/demo";

const [dirArg, certFile, keyFile] = process.argv.slice(2);
if (!dirArg || !certFile || !keyFile) {
  console.error("usage: bun scripts/android/bridge.ts <dir> <cert.pem> <key.pem>");
  process.exit(2);
}
const dir = resolve(dirArg);
const home = join(dir, "home");
mkdirSync(home, { recursive: true });

const fake = await startFakeHerdr({ panes: [...DEMO_PANES, ...demoHelperPanes()], workspaces: DEMO_WORKSPACES, tabs: DEMO_HELPER_TABS });
fake.setScreen("w1:p3", DEMO_HELPER_SCREEN);
writeDemoChats(home);
const calls: { args: string[]; env?: Record<string, string> }[] = [];
const bridge = startBridge({
  host: "127.0.0.1",
  port: 0,
  socketPath: fake.socketPath,
  herdrBin: fake.herdrBin,
  allowUsers: [],
  // Loopback only, and the data is made up: there is no login to check.
  allowLocal: true,
  // Every path the bridge could read a real thing from is this folder, never the person's HOME.
  env: { HOME: home, PATH: process.env.PATH, GM_STATUS_DIR: join(dir, "status"), GM_SECRETS_DIR: join(dir, "secrets") },
  uploadDir: join(dir, "uploads"),
  name: "Throwaway test bridge",
  version: "test",
  channel: "edge",
  runGrove: withHelpers(demoGrove(calls)),
  runGh: demoGh,
  jira: demoJira,
  http: demoHttp,
  extensions: [mobile({ notifyDir: join(dir, "notify"), notifySocket: undefined, unifiedPush: false })],
});
await bridge.ready;

// A TLS front: terminates TLS and pipes the bytes to the bridge, WebSocket upgrades included.
const cert = readFileSync(certFile);
const key = readFileSync(keyFile);
const front = tlsServer({ cert, key }, (sock) => {
  const up = connect(bridge.server.port as number, "127.0.0.1");
  sock.pipe(up);
  up.pipe(sock);
  const end = () => (sock.destroy(), up.destroy());
  sock.on("error", end);
  up.on("error", end);
  sock.on("close", end);
  up.on("close", end);
});
await new Promise<void>((ok) => front.listen(0, "127.0.0.1", ok));
const tlsPort = (front.address() as { port: number }).port;
console.log(JSON.stringify({ port: bridge.server.port, tlsPort }));

const stop = () => {
  front.close();
  fake.close();
  bridge.server.stop(true);
  process.exit(0);
};
process.on("SIGTERM", stop);
process.on("SIGINT", stop);
