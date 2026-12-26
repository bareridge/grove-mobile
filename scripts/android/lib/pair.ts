// Pairs the app with the throwaway bridge by driving its own "Add a bridge" dialog: the same
// taps a person would make, with the one address this tool allows (see checkTyped in bridge.ts).
import type { Phone } from "./adb";
import { type Ctx, EmuError } from "./ctx";
import { readState, touch } from "./state";
import { center } from "./screen";
import { findApp, read, settle, tap, typeText, waitFor } from "./ui";

export async function pairApp(phone: Phone, c: Ctx): Promise<string> {
  const s = readState(c);
  if (!s?.bridge) throw new EmuError("there is no throwaway bridge: start it with `up --bridge`.");
  const pkg = s.app ?? (await findApp(phone));
  if (!pkg) throw new EmuError("the app is not installed yet: `install --edge` first.");
  const address = s.bridge.address;
  const shortAddr = address.replace("https://", "");
  // A fresh process, so it sees the certificate store the phone was given.
  await phone.shell(`am force-stop ${pkg}; monkey -p ${pkg} -c android.intent.category.LAUNCHER 1`);
  let sc = await settle(phone);
  const listed = (els: typeof sc.info.elements) => els.find((e) => e.label.includes(shortAddr));
  if (listed(sc.info.elements)) {
    touch(c, { bridge: { ...s.bridge, paired: true } });
    return `already paired with ${address}`;
  }
  await tap(phone, "Add a bridge");
  sc = await settle(phone);
  const field = sc.info.elements.find((e) => e.role === "field");
  if (!field) throw new EmuError("the Add a bridge dialog has no address field on this build: pair it by hand with `tap`/`type`.");
  const at = center(field.bounds);
  await tap(phone, `${at.x},${at.y}`);
  await typeText(phone, address);
  await tap(phone, "Add");
  const w = await waitFor(phone, shortAddr, { timeoutMs: 20_000 });
  if (!w.found) throw new EmuError(`the app did not list ${address} after Add. Run \`screen\` and \`logs\`.`);
  // The row says how the connection is going; give it a moment to say "Reachable".
  const end = c.now() + 20_000;
  let row = listed(w.info.elements)?.label ?? "";
  while (!/Reachable|Online/i.test(row) && c.now() < end) {
    await c.sleep(1000);
    row = listed((await read(phone)).elements)?.label ?? row;
  }
  const ok = /Reachable|Online/i.test(row) && !/Unreachable|Offline/i.test(row);
  touch(c, { bridge: { ...s.bridge, paired: ok } });
  if (!ok) throw new EmuError(`added ${address}, but the app says: ${row || "(no status)"}. \`logs\` may say why.`);
  return `paired with the throwaway bridge: ${row}`;
}
