// Drives the real app in headless Chromium against a real bridge, with a fake herdr, grove,
// gh and Jira. Run with `bun run e2e [screenshot-dir]`. Needs Chromium (or CHROME=/path).
import { mkdirSync, mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { startBridge } from "grove-bridge/bridge/server";
import { mobile, type MobileExtension } from "grove-bridge/bridge/mobile";
import { startFakeHerdr } from "../fake-herdr";
import { DEMO_DOC_B, DEMO_HELPERS, DEMO_HELPER_SCREEN, DEMO_HELPER_TABS, demoHelperPanes, withHelpers, writeDemoChats, DEMO_PANES, DEMO_PANES_B, DEMO_ROWS, DEMO_WORKSPACES, DEMO_WORKSPACES_B, demoGh, demoGrove, demoGroves, demoHttp, demoJira, demoRooms } from "./demo";
import { parseGroves } from "grove-bridge/bridge/groves";
import { launch } from "./cdp";
import type { Delivery, Payload } from "grove-bridge/bridge/mobile/notify";
import { fakeDiffExtension } from "../diff-fixture";

const shots = process.argv[2] ?? join(import.meta.dir, "shots");
mkdirSync(shots, { recursive: true });
const calls: { args: string[]; env?: Record<string, string> }[] = [];
const diffAsked: any[] = [];
const fake = await startFakeHerdr({ panes: DEMO_PANES, workspaces: DEMO_WORKSPACES });
// A fake push sender: it takes any https subscription and records what it would have sent.
const pushed: { endpoint: string; payload: Payload }[] = [];
const fakePush: Delivery = {
  target: (t: any) => (typeof t?.endpoint === "string" && t.endpoint.startsWith("https://") ? t : null),
  key: (t) => t.endpoint,
  info: async () => ({ publicKey: "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4" }),
  send: async (t, payload) => (pushed.push({ endpoint: t.endpoint, payload }), { ok: true }),
};
const bridge = startBridge({
  host: "127.0.0.1",
  port: 0,
  socketPath: fake.socketPath,
  herdrBin: fake.herdrBin,
  webRoot: join(import.meta.dir, "..", "..", "web"),
  allowUsers: [],
  allowLocal: true,
  runGrove: demoGrove(calls),
  runGh: demoGh,
  jira: demoJira,
  http: demoHttp,
  extensions: [mobile({ deliveries: { webpush: fakePush }, notifyBatchMs: 100 }), fakeDiffExtension(diffAsked)],
});
await bridge.ready;
const url = (layout?: string) => `http://127.0.0.1:${bridge.server.port}/${layout ? `?layout=${layout}` : ""}`;
const browser = await launch();
const p = browser.page;
await p.send("Page.addScriptToEvaluateOnNewDocument", { source: "window.confirm = () => { throw new Error('native confirm used'); }; window.prompt = () => { throw new Error('native prompt used'); };" });

let failed = 0;
async function check(name: string, fn: () => Promise<void>) {
  try {
    await fn();
    console.log(`ok   ${name}`);
  } catch (e: any) {
    failed++;
    console.log(`FAIL ${name}\n     ${String(e?.message ?? e).split("\n")[0]}`);
    await p.shot(join(shots, `FAIL-${name.replace(/\W+/g, "-")}.png`)).catch(() => {});
  }
}
const expect = (cond: unknown, msg: string) => {
  if (!cond) throw new Error(msg);
};
const lastCall = () => calls[calls.length - 1];
const fill = (label: string, value: string) =>
  p.eval(`(() => { const l = [...document.querySelectorAll('#sheet-card label')].find((x) => x.textContent.startsWith(${JSON.stringify(label)})); const e = l.nextElementSibling; e.focus(); e.value = ${JSON.stringify(value)}; e.dispatchEvent(new Event('input', { bubbles: true })); })()`);
const body = () => p.eval<string>("document.body.innerText");
const tabs = () => p.eval<string[]>("[...document.querySelectorAll('#tabbar [data-tab]')].filter((b) => !b.hidden).map((b) => b.dataset.tab)");
const home = async (layout: string) => {
  await p.goto(url(layout));
  await p.waitFor("document.querySelectorAll('#list .row').length > 3");
};
const sheetOpen = () => p.waitFor("!document.getElementById('sheet').hidden");
const sheetClosed = () => p.waitFor("document.getElementById('sheet').hidden");
const nCalls = () => calls.length;

await home("two");

await check("the Grove page groups worktrees by what needs you", async () => {
  const t = await body();
  for (const s of ["Needs you", "GH-139-RetryJobs", "Active", "GH-142-RateLimiter", "In review", "quick-DarkFooter", "Parked", "Done", "To review", "Lazy-load the avatar images", "Your other PRs", "Other terminals"]) expect(t.includes(s), `missing "${s}"`);
  expect((await p.text("#badge")) === "1", "the badge counts the one blocked agent");
});
await check("Spaces is gone and the bar has Grove and Tickets", async () => {
  expect(JSON.stringify(await tabs()) === '["grove","tickets"]', `bar is ${JSON.stringify(await tabs())}`);
  expect(!(await body()).includes("Spaces"), "Spaces still shows");
});
await check("settings is a cog, not a sun", async () => {
  const d = await p.eval<string>("document.querySelector('#gear svg').innerHTML");
  expect(d.includes("M19.4 15"), "the cog path is missing");
  expect(!d.includes("M12 2.8v2.4"), "the sun's rays are still there");
});
await p.shot(join(shots, "02-two-grove.png"));

await check("a grove without plugins shows nothing of them", async () => {
  expect((await p.eval<number>("document.querySelectorAll('.chip.plugin, .plugin-panel').length")) === 0, "plugin UI shows for a grove with no plugins");
});
await check("with one grove there is no grove picker, no grove badge and no \"in <grove>\"", async () => {
  expect(await p.eval<boolean>("document.getElementById('grove-pick').hidden"), "the grove picker shows");
  expect((await p.eval<number>("document.querySelectorAll('.chip.grove').length")) === 0, "a grove badge shows");
  await p.clickText("quick-TypoFix", "#list", ".row");
  await sheetOpen();
  await p.clickText("Remove the worktree", "#sheet-card", ".menu-item");
  await p.waitFor("document.querySelector('#sheet-card h2').innerText.startsWith('Remove quick-TypoFix')");
  const title = await p.text("#sheet-card h2");
  expect(title === "Remove quick-TypoFix?", `the confirm says "${title}"`);
  await p.clickText("Cancel", "#sheet-card", "button");
  await sheetClosed();
});

await check("a tap buzzes", async () => {
  await p.eval("window.__vib.length = 0");
  await p.click("#gear");
  await sheetOpen();
  expect((await p.eval<number>("window.__vib.length")) > 0, "navigator.vibrate was not called");
});
await check("settings shows layout, haptics, version and updates, without a sun or Spaces", async () => {
  const t = await p.text("#sheet-card");
  for (const s of ["Layout", "One page", "Haptics", "Version", "Check for updates", "Open Repos"]) expect(t.includes(s), `missing "${s}"`);
});
await p.shot(join(shots, "09-settings.png"));
await p.click("#sheet-back");
await sheetClosed();

await check("opening a worktree with an agent shows its pane", async () => {
  await p.clickText("GH-142-RateLimiter", "#list", ".row");
  await p.waitFor("!document.getElementById('pane').hidden");
  await p.eval("history.back()");
  await p.waitFor("document.getElementById('pane').hidden");
});

await check("Start work: a quick change calls grove new-quick through herdr", async () => {
  const before = nCalls();
  await p.click("#add");
  await sheetOpen();
  await p.shot(join(shots, "05-start-sheet.png"));
  await fill("Repo", "acme-web");
  await fill("Name", "DarkHeader");
  await p.clickText("Start", "#sheet-card", "button.primary");
  await p.waitFor(`true`);
  await Bun.sleep(300);
  expect(nCalls() === before + 1, "grove was not called once");
  expect(JSON.stringify(lastCall().args) === '["new-quick","acme-web","DarkHeader"]', JSON.stringify(lastCall().args));
  expect(lastCall().env?.HERDR_ENV === "1", "HERDR_ENV was not set");
  await p.waitFor("document.getElementById('closed').innerText.includes('Started')");
});
await check("Start work from the tracker lists GitHub and Jira tickets and starts one", async () => {
  await p.click("#add");
  await sheetOpen();
  await p.clickText("From tracker", "#sheet-card", ".seg button");
  await fill("Repo", "acme-api");
  await p.waitFor("document.querySelectorAll('#sheet-card .pick-row').length === 2");
  const t = await p.text("#sheet-card");
  expect(t.includes("Export to CSV drops unicode") && !t.includes("Rate limit the export endpoint"), "the started issue should be hidden and the others listed");
  await p.shot(join(shots, "06-start-from-tracker.png"));
  const before = nCalls();
  await p.clickText("Export to CSV", "#sheet-card", ".pick-row");
  await p.clickText("Start as ticket", "#sheet-card", "button.primary");
  await Bun.sleep(300);
  expect(nCalls() === before + 1 && JSON.stringify(lastCall().args) === '["new-ticket","acme-api","#145"]', JSON.stringify(lastCall().args));
});
await check("a new issue can be filed and started in one go", async () => {
  await p.click("#add");
  await sheetOpen();
  await p.clickText("From tracker", "#sheet-card", ".seg button");
  await fill("Repo", "acme-api");
  await fill("Title", "Add a health check");
  const before = nCalls();
  await p.clickText("File and start", "#sheet-card", "button");
  await Bun.sleep(400);
  expect(nCalls() === before + 1 && JSON.stringify(lastCall().args) === '["new-ticket","acme-api","#150"]', JSON.stringify(lastCall().args));
});
await check("Review PR checks out a PR", async () => {
  await p.click("#add");
  await sheetOpen();
  await p.clickText("Review PR", "#sheet-card", ".seg button");
  await fill("PR number", "93");
  await fill("Repo", "acme-web");
  const before = nCalls();
  await p.clickText("Check out", "#sheet-card", "button.primary");
  await Bun.sleep(300);
  expect(nCalls() === before + 1 && JSON.stringify(lastCall().args) === '["new-review","acme-web","93"]', JSON.stringify(lastCall().args));
});

await check("a worktree's sheet has actions, and Remove asks inside the app, never a native dialog", async () => {
  await p.clickText("GH-130-Pagination", "#list", ".row");
  await sheetOpen();
  await p.shot(join(shots, "04-row-sheet.png"));
  // This grove says nothing of handoff (an older grove): absent means off.
  expect(!(await p.text("#sheet-card")).includes("Continue on another machine"), "a grove without handoff offers to continue elsewhere");
  const before = nCalls();
  await p.clickText("Remove the worktree", "#sheet-card", ".menu-item");
  await p.waitFor("document.querySelector('#sheet-card h2').innerText.startsWith('Remove GH-130')");
  await p.clickText("Remove", "#sheet-card", "button.danger");
  await Bun.sleep(300);
  expect(nCalls() === before + 1 && JSON.stringify(lastCall().args) === '["remove","acme-api","GH-130-Pagination"]', JSON.stringify(lastCall().args));
});
await check("a PR with reviewers can be nudged, with an editable draft", async () => {
  await p.clickText("quick-DarkFooter", "#list", ".row");
  await sheetOpen();
  await p.clickText("Nudge the reviewers", "#sheet-card", ".menu-item");
  await p.waitFor("document.querySelector('#sheet-card textarea').value.includes('@sam')");
  const before = nCalls();
  await p.clickText("Post comment", "#sheet-card", "button.primary");
  await Bun.sleep(300);
  expect(nCalls() === before + 1 && lastCall().args.slice(0, 3).join(" ") === "nudge acme-web 88", JSON.stringify(lastCall().args));
});
await check("Clean up removes every done and reviewed worktree after one confirmation", async () => {
  await p.clickText("Clean up", "#list", "button.link-btn");
  await p.waitFor("!document.getElementById('sheet').hidden && document.querySelector('#sheet-card h2').innerText.startsWith('Remove every')");
  const before = nCalls();
  await p.clickText("Remove them", "#sheet-card", "button.danger");
  await Bun.sleep(500);
  const removes = calls.slice(before).filter((c) => c.args[0] === "remove").map((c) => c.args[2]);
  expect(JSON.stringify(removes) === '["GH-130-Pagination","review-PR91"]', JSON.stringify(removes));
});
await check("the filter chips narrow the Grove page", async () => {
  await p.clickText("Needs you", "#filters", "button");
  const t = await p.text("#list");
  expect(t.includes("GH-139-RetryJobs") && !t.includes("quick-TypoFix") && !t.includes("Other terminals"), "Needs you should show only what needs you");
  await p.clickText("All", "#filters", "button");
});

await check("a PR's chip opens it on GitHub, and the sheet spells out its checks and review", async () => {
  await p.eval("window.__opened = []; window.open = (u) => (window.__opened.push(u), null)");
  await p.clickText("#88", "#list", ".chip.link");
  const opened = await p.eval<string[]>("window.__opened");
  expect(JSON.stringify(opened) === '["https://github.com/demo/pr/88"]', `the chip opened ${JSON.stringify(opened)}`);
  expect(await p.eval<boolean>("document.getElementById('sheet').hidden"), "tapping the chip should not also open the row's sheet");
  await p.clickText("quick-DarkFooter", "#list", ".row-name");
  await p.waitFor("!document.getElementById('sheet').hidden && document.querySelector('#sheet-card h2').innerText === 'quick-DarkFooter'");
  const t = await p.text("#sheet-card");
  expect(t.includes("Checks") && t.includes("1 passed") && t.includes("Review") && t.includes("Approved"), `the sheet says ${t}`);
  await p.eval("document.getElementById('sheet-back').click()");
  await sheetClosed();
});

const epicCall = (flag: string, key: string) => ["epic", "LED-40", "--repo", "ledger", flag, key];
const same = (a: string[], b: string[]) => JSON.stringify(a) === JSON.stringify(b);
const resultSheet = (title: string) => p.waitFor(`!document.getElementById('sheet').hidden && document.querySelector('#sheet-card h2').innerText.startsWith(${JSON.stringify(title)})`, 4000);

await check("an epic's step sits under its integration branch, and the branch's chip opens the plan", async () => {
  const order = await p.eval<string[]>("[...document.querySelectorAll('#list .row')].map((r) => (r.classList.contains('nested') ? '> ' : '') + r.querySelector('.row-name')?.innerText)");
  const i = order.indexOf("LED-41-MultiCurrency");
  expect(i >= 0 && order[i + 1] === "> LED-43-FxRates", `rows are ${JSON.stringify(order)}`);
  await p.shot(join(shots, "11-epic-on-board.png"));
  await p.clickText("LED-40", "#list", ".chip.epic");
  await p.waitFor("document.getElementById('home-title').innerText === 'LED-40' && document.querySelector('#list').innerText.includes('LED-45')");
  const t = await p.text("#list");
  for (const s of ["Multi-currency ledger", "LED-41-MultiCurrency", "6 ahead, 2 behind", "#15 draft, review required", "1 of 4 done", "Start LED-45", "branch", "Next", "waits on LED-43 (In Review)", "#16 ⋯"]) expect(t.includes(s), `missing "${s}"`);
  expect(!(await p.eval<boolean>("document.getElementById('page-back').hidden")), "a back button should show");
  await p.shot(join(shots, "12-epic-page.png"));
});
await check("the next step starts through grove epic --start, and grove's answer shows", async () => {
  await p.clickText("Start LED-45", "#list", "button.primary");
  await resultSheet("Start LED-45?");
  const before = nCalls();
  await p.clickText("Start", "#sheet-card", "button.primary");
  await resultSheet("Start LED-45: done");
  expect(nCalls() === before + 1 && same(lastCall().args, epicCall("--start", "LED-45")), JSON.stringify(lastCall().args));
  expect(lastCall().env?.HERDR_ENV === "1", "HERDR_ENV was not set");
  expect((await p.text("#sheet-card")).includes("its agent has the step's brief"), "grove's output is not shown");
  await p.clickText("OK", "#sheet-card", "button");
});
await check("a step that waits: grove refuses, says which, and only then is it started anyway", async () => {
  await p.clickText("LED-44", "#list", ".row");
  await resultSheet("LED-44");
  await p.clickText("Start this step", "#sheet-card", ".menu-item");
  await resultSheet("Start LED-44?");
  expect((await p.text("#sheet-card")).includes("LED-43 (In Review)"), "the confirm should say what it waits on");
  await p.clickText("Start", "#sheet-card", "button.primary");
  await resultSheet("grove asks first");
  expect((await p.text("#sheet-card")).includes("waits on LED-43"), "grove's refusal is not shown");
  await p.shot(join(shots, "13-epic-refusal.png"));
  const before = nCalls();
  await p.clickText("Start anyway", "#sheet-card", "button.primary");
  await resultSheet("Start LED-44: done");
  expect(nCalls() === before + 1 && same(lastCall().args, [...epicCall("--start", "LED-44"), "--anyway"]), JSON.stringify(lastCall().args));
  await p.clickText("OK", "#sheet-card", "button");
});
await check("merging a step's PR: grove's refusal, then merged anyway", async () => {
  await p.clickText("LED-43", "#list", ".row");
  await resultSheet("LED-43");
  await p.clickText("Merge its PR", "#sheet-card", ".menu-item");
  await resultSheet("Merge LED-43");
  await p.clickText("Merge", "#sheet-card", "button.primary");
  await resultSheet("grove asks first");
  await p.clickText("Merge anyway", "#sheet-card", "button.primary");
  await resultSheet("Merge LED-43: done");
  expect(same(lastCall().args, [...epicCall("--merge", "LED-43"), "--anyway"]), JSON.stringify(lastCall().args));
  await p.clickText("OK", "#sheet-card", "button");
});
await check("a step is marked done, and a new one added by its summary", async () => {
  await p.clickText("LED-45", "#list", ".row");
  await resultSheet("LED-45");
  await p.clickText("Mark done", "#sheet-card", ".menu-item");
  await p.clickText("Mark done", "#sheet-card", "button.primary");
  await resultSheet("Mark done LED-45: done");
  expect(same(lastCall().args, epicCall("--done", "LED-45")), JSON.stringify(lastCall().args));
  await p.clickText("OK", "#sheet-card", "button");
  await p.click("#add");
  await resultSheet("Add a step to LED-40");
  await fill("Summary", "Archive old rates");
  await p.clickText("Add step", "#sheet-card", "button.primary");
  await resultSheet("Add a step: done");
  expect(same(lastCall().args, ["epic", "LED-40", "--repo", "ledger", "--add=Archive old rates"]), JSON.stringify(lastCall().args));
  await p.clickText("OK", "#sheet-card", "button");
  await p.click("#page-back");
  await p.waitFor("document.getElementById('home-title').innerText === 'Grove'");
});

await check("Tickets lists GitHub and Jira together, marks the started ones, and filters by source", async () => {
  await p.clickText("Tickets", "#tabbar", "button");
  await p.waitFor("document.querySelector('#list').innerText.includes('LED-36')");
  const t = await p.text("#list");
  for (const s of ["Export to CSV drops unicode", "Footer links 404", "LED-36", "Month-end close checklist", "Started"]) expect(t.includes(s), `missing "${s}"`);
  await p.shot(join(shots, "03-two-tickets.png"));
  await p.clickText("Jira", "#filters", "button");
  const j = await p.text("#list");
  expect(j.includes("LED-34") && !j.includes("Export to CSV"), "the Jira filter should hide GitHub issues");
  await p.clickText("All", "#filters", "button");
});
await check("a Jira ticket starts as a ticket by its key", async () => {
  await p.clickText("Month-end close checklist", "#list", ".row");
  await sheetOpen();
  const before = nCalls();
  await p.clickText("Start as ticket", "#sheet-card", "button.primary");
  await Bun.sleep(300);
  expect(nCalls() === before + 1 && JSON.stringify(lastCall().args) === '["new-ticket","ledger","LED-34"]', JSON.stringify(lastCall().args));
});

await check("Repos opens from Settings, edits policy and adds a repo", async () => {
  await p.clickText("Grove", "#tabbar", "button");
  await p.click("#gear");
  await sheetOpen();
  await p.clickText("Open Repos", "#sheet-card", ".menu-item");
  await p.waitFor("document.getElementById('home-title').innerText === 'Repos' && document.querySelectorAll('#list .row').length === 4");
  expect(!(await p.eval<boolean>("document.getElementById('page-back').hidden")), "a back button should show for a page outside the bar");
  await p.shot(join(shots, "07-repos.png"));
  await p.clickText("dotfiles", "#list", ".row");
  await sheetOpen();
  await p.shot(join(shots, "08-repo-sheet.png"));
  const before = nCalls();
  await p.clickText("Work", "#sheet-card", ".seg button");
  await Bun.sleep(300);
  expect(nCalls() === before + 1 && JSON.stringify(lastCall().args) === '["policy","dotfiles","--set","scope=work"]', JSON.stringify(lastCall().args));
  await p.click("#sheet-back");
  await sheetClosed();
  await p.click("#add");
  await sheetOpen();
  await fill("Name", "newthing");
  await fill("Tracker", "github:me/newthing");
  const b2 = nCalls();
  await p.clickText("Add repo", "#sheet-card", "button.primary");
  await Bun.sleep(300);
  expect(nCalls() === b2 + 1 && lastCall().args.slice(0, 2).join(" ") === "add-repo newthing" && lastCall().args.includes("github:me/newthing"), JSON.stringify(lastCall().args));
  await p.click("#page-back");
  await p.waitFor("document.getElementById('home-title').innerText === 'Grove'");
});

await check("layout one: a single page, with Tickets from the header and no bottom bar", async () => {
  await home("one");
  expect((await tabs()).length === 1 && (await p.eval<boolean>("document.getElementById('tabbar').hidden")), "the bar should be hidden");
  await p.shot(join(shots, "01-one-grove.png"));
  await p.click("#tix");
  await p.waitFor("document.getElementById('home-title').innerText === 'Tickets'");
  await p.shot(join(shots, "01b-one-tickets.png"));
  await p.click("#page-back");
});
await check("layout three: Grove, Tickets and Repos in the bar", async () => {
  await home("three");
  expect(JSON.stringify(await tabs()) === '["grove","tickets","repos"]', JSON.stringify(await tabs()));
  await p.clickText("Repos", "#tabbar", "button");
  await p.waitFor("document.querySelectorAll('#list .row').length === 4");
  await p.shot(join(shots, "10-three-repos.png"));
});

// ---- notifications: the browser's push service is stubbed (headless has none), the bridge's sender is fake ----
const flip = (title: string) => p.eval(`[...document.querySelectorAll('#sheet-card .setting')].find((r) => r.innerText.startsWith(${JSON.stringify(title)})).querySelector('.switch').click()`);
const switchOn = (title: string) => p.eval<boolean>(`[...document.querySelectorAll('#sheet-card .setting')].find((r) => r.innerText.startsWith(${JSON.stringify(title)}))?.querySelector('.switch').getAttribute('aria-checked') === 'true'`);
const subs = () => (bridge.extensions.find((x) => x.name === "mobile") as MobileExtension).notifier.subs.list;
await check("Settings → Notifications on subscribes this device with the bridge, and shows its switches", async () => {
  // The browser's side of a push subscription, kept across page loads like a real one.
  await p.send("Page.addScriptToEvaluateOnNewDocument", {
    source: `(() => {
      if (typeof PushManager === 'undefined') return;
      const sub = (endpoint) => endpoint && { endpoint, toJSON() { return { endpoint, keys: { p256dh: 'made-up', auth: 'made-up' } }; }, unsubscribe: async () => (localStorage.removeItem('e2e.push'), true) };
      PushManager.prototype.getSubscription = async () => sub(localStorage.getItem('e2e.push'));
      PushManager.prototype.subscribe = async (o) => { window.__pushKey = o.applicationServerKey.length; localStorage.setItem('e2e.push', 'https://push.example.test/e2e/' + Date.now()); return sub(localStorage.getItem('e2e.push')); };
      Notification.requestPermission = async () => 'granted';
    })()`,
  });
  await home("two");
  await p.click("#gear");
  await sheetOpen();
  await p.waitFor("document.getElementById('sheet-card').innerText.includes('Notifications on this device')");
  expect(!(await switchOn("Notifications on this device")), "it starts off");
  await flip("Notifications on this device");
  await p.waitFor("document.getElementById('sheet-card').innerText.includes('Send a test notification')");
  expect(subs().length === 1 && subs()[0].delivery === "webpush", JSON.stringify(subs()));
  expect((await p.eval<number>("window.__pushKey")) === 65, "the bridge's public key wasn't used");
  const t = await p.text("#sheet-card");
  for (const s of ["An agent is waiting on you", "An agent finished", "My PRs", "Review requests", "Quiet"]) expect(t.includes(s), `missing "${s}"`);
  await p.shot(join(shots, "16-notifications.png"));
});
await check("a kind switched off, and quiet, are kept on the bridge for this device", async () => {
  await flip("An agent finished");
  await p.waitFor("true");
  for (let i = 0; i < 40 && subs()[0]?.prefs.kinds.finished !== false; i++) await Bun.sleep(50);
  expect(subs()[0].prefs.kinds.finished === false && subs()[0].prefs.kinds.waiting === true, JSON.stringify(subs()[0].prefs));
  await flip("Quiet");
  for (let i = 0; i < 40 && !subs()[0]?.prefs.quiet; i++) await Bun.sleep(50);
  expect(subs()[0].prefs.quiet, "quiet wasn't saved");
  await flip("Quiet");
  for (let i = 0; i < 40 && subs()[0]?.prefs.quiet; i++) await Bun.sleep(50);
  expect(!subs()[0].prefs.quiet, "quiet didn't turn off");
});
await check("Send a test notification goes through the bridge's sender to this device", async () => {
  const before = pushed.length;
  await p.eval("document.getElementById('closed').textContent = ''");
  await p.clickText("Send a test notification", "#sheet-card", "button");
  await p.waitFor("document.getElementById('closed').textContent !== ''");
  const said = await p.eval<string>("document.getElementById('closed').textContent");
  expect(said.startsWith("Sent"), `the app said "${said}"`);
  expect(pushed.length === before + 1 && pushed.at(-1)!.payload.title === "Test notification" && pushed.at(-1)!.endpoint === subs()[0].target.endpoint, JSON.stringify(pushed));
});
await check("an agent going blocked in herdr reaches the device once, and opens its pane", async () => {
  const before = pushed.length;
  fake.setStatus("w1:p1", "blocked");
  fake.push({ event: "pane.agent_status_changed", data: { pane_id: "w1:p1", agent_status: "blocked" } });
  for (let i = 0; i < 60 && pushed.length === before; i++) await Bun.sleep(50);
  const got = pushed.slice(before);
  expect(got.length === 1 && got[0].payload.title.startsWith("Waiting on you: GH-142-RateLimiter") && got[0].payload.open === "/?pane=w1%3Ap1", JSON.stringify(got));
  fake.setStatus("w1:p1", "working");
  fake.push({ event: "pane.agent_status_changed", data: { pane_id: "w1:p1", agent_status: "working" } });
  await p.click("#sheet-back");
  await sheetClosed();
  await p.goto(`http://127.0.0.1:${bridge.server.port}${got[0].payload.open}&layout=two`);
  await p.waitFor("!document.getElementById('pane').hidden");
  expect(!(await p.eval<string>("location.search")).includes("pane="), "the pane= stays in the address");
  await p.eval("history.back()");
  await p.waitFor("document.getElementById('pane').hidden");
});
await check("a prompt written while the agent works is queued, then sent once it settles", async () => {
  fake.setStatus("w1:p1", "working");
  fake.push({ event: "pane.agent_status_changed", data: { pane_id: "w1:p1", agent_status: "working" } });
  await p.goto(`http://127.0.0.1:${bridge.server.port}/?pane=w1%3Ap1&layout=two`);
  await p.waitFor("!document.getElementById('pane').hidden");
  await p.waitFor("document.getElementById('pane-status').textContent === 'working'");
  const typed = () => fake.calls.filter((c) => c.method === "pane.send_text" && JSON.stringify(c.params).includes("then run the tests")).length;
  await p.eval("(() => { const t = document.getElementById('text'); t.value = 'then run the tests'; document.getElementById('compose').requestSubmit(); })()");
  await p.waitFor("!document.getElementById('queue').hidden && document.getElementById('queue').innerText.includes('then run the tests')");
  await Bun.sleep(300);
  expect(typed() === 0, "typed into the agent mid-turn");
  expect((await p.eval<string>("document.getElementById('text').value")) === "", "the box keeps the text");
  fake.setStatus("w1:p1", "idle");
  fake.push({ event: "pane.agent_status_changed", data: { pane_id: "w1:p1", agent_status: "idle" } });
  for (let i = 0; i < 60 && typed() === 0; i++) await Bun.sleep(50);
  expect(typed() === 1, "the queued prompt wasn't sent when the agent went idle");
  await p.waitFor("document.getElementById('queue').hidden");
  // Cancel and Edit take a prompt back out.
  fake.setStatus("w1:p1", "working");
  fake.push({ event: "pane.agent_status_changed", data: { pane_id: "w1:p1", agent_status: "working" } });
  await p.waitFor("document.getElementById('pane-status').textContent === 'working'");
  await p.eval("(() => { const t = document.getElementById('text'); t.value = 'draft two'; document.getElementById('compose').requestSubmit(); })()");
  await p.waitFor("!document.getElementById('queue').hidden");
  await p.clickText("Edit", "#queue", "button");
  await p.waitFor("document.getElementById('queue').hidden");
  expect((await p.eval<string>("document.getElementById('text').value")) === "draft two", "Edit didn't bring the text back");
});
await check("Notifications off unsubscribes this device", async () => {
  await p.click("#gear");
  await sheetOpen();
  await p.waitFor("document.getElementById('sheet-card').innerText.includes('Send a test notification')");
  await flip("Notifications on this device");
  await p.waitFor("!document.getElementById('sheet-card').innerText.includes('Send a test notification')");
  expect(subs().length === 0, JSON.stringify(subs()));
  await p.click("#sheet-back");
  await sheetClosed();
});

await check("a new build reloads the page when nothing is open", async () => {
  await home("two");
  await p.eval("window.__marker = 1");
  bridge.setVersion("abc1234");
  await p.waitFor("window.__marker === undefined");
});

// ---- two groves behind one bridge: the demo grove ("Desk") and a second one that names itself "Box" ----
// Box is a WSL grove with its own herdr, here a second fake herdr behind the stand-in relay. Its
// workspace "w1" is also a Desk pane's workspace id, as with two real herdrs.
const grovesCalls: Record<string, { args: string[]; env?: Record<string, string> }[]> = { desk: [], box: [] };
const roomsCalls: string[][] = [];
const fakeBox = await startFakeHerdr({ panes: DEMO_PANES_B, workspaces: DEMO_WORKSPACES_B });
const bridge2 = startBridge({
  host: "127.0.0.1",
  port: 0,
  socketPath: fake.socketPath,
  herdrBin: fake.herdrBin,
  webRoot: join(import.meta.dir, "..", "..", "web"),
  allowUsers: [],
  allowLocal: true,
  groves: parseGroves([{ id: "desk", name: "Desk" }, { id: "box", name: "Second", wsl: true }]),
  runGroveFor: demoGroves(grovesCalls),
  runPluginFor: (spec) => (spec.id === "desk" ? demoRooms(roomsCalls) : async () => Promise.reject(new Error("Box has no plugins"))),
  relayFor: () => [process.execPath, join(import.meta.dir, "..", "fake-relay.ts"), fakeBox.socketPath, fakeBox.herdrBin, "/nonexistent"],
  runGh: demoGh,
  jira: demoJira,
  http: demoHttp,
});
await bridge2.ready;
const rowText = (folder: string) => p.eval<string>(`[...document.querySelectorAll('#list .row')].find((r) => r.querySelector('.row-name')?.innerText === ${JSON.stringify(folder)})?.innerText || ''`);
await p.goto(`http://127.0.0.1:${bridge2.server.port}/?layout=two`);
await p.waitFor("document.body.innerText.includes('quick-LinuxBuild') && document.body.innerText.includes('LED-41-MultiCurrency')");

await check("two groves: the header says All groves, and every worktree carries its grove's badge", async () => {
  expect((await p.text("#grove-pick")) === "All groves", `the header says "${await p.text("#grove-pick")}"`);
  // Every worktree of both groves (the demo's, and the second grove's three), and Box's own herdr's
  // loose terminal; the bridge's own herdr's loose panes are Desk's (the one grove sharing it).
  const badges = await p.eval<number>("document.querySelectorAll('#list .row .chip.grove').length");
  const loose = await p.eval<number>("[...document.querySelectorAll('#list .row')].filter((r) => r.querySelector('.avatar.term') && r.querySelector('.chip.grove')).length");
  expect(badges === DEMO_ROWS.length + 3 + loose && loose >= 1, `${badges} badges for ${DEMO_ROWS.length + 3} worktrees and ${loose} terminals`);
  // The second grove names itself in its board ("Box"), over its configured name.
  expect((await rowText("quick-LinuxBuild")).includes("Box"), "the second grove's row has no Box badge");
  expect((await rowText("GH-142-RateLimiter")).includes("Desk"), "the first grove's row has no Desk badge");
  await p.shot(join(shots, "14-two-groves.png"));
});
await check("a Box row whose workspace id is also a Desk pane's opens Box's own pane, and says so", async () => {
  await p.clickText("quick-LinuxBuild", "#list", ".row");
  await p.waitFor("!document.getElementById('pane').hidden");
  const sub = await p.text("#pane-sub");
  expect(sub.startsWith("Box") && sub.includes("quick-LinuxBuild"), `the pane header says "${sub}"`);
  await p.shot(join(shots, "16-two-groves-pane.png"));
  await p.click("#back");
  await p.waitFor("document.getElementById('pane').hidden");
});
await check("a Box row's sheet says its grove, and Remove runs in Box only", async () => {
  await p.eval(`[...document.querySelectorAll('#list .row')].find((r) => r.querySelector('.row-name')?.innerText === 'quick-LinuxBuild').dispatchEvent(new MouseEvent('contextmenu', { bubbles: true }))`);
  await sheetOpen();
  expect((await p.text("#sheet-card")).includes("In Box"), "the sheet doesn't say which grove");
  await p.clickText("Remove the worktree", "#sheet-card", ".menu-item");
  await p.waitFor("document.querySelector('#sheet-card h2').innerText === 'Remove quick-LinuxBuild in Box?'");
  await p.clickText("Remove", "#sheet-card", "button.danger");
  await Bun.sleep(300);
  expect(same(grovesCalls.box.at(-1)?.args ?? [], ["remove", "acme-web", "quick-LinuxBuild"]), JSON.stringify(grovesCalls.box));
  expect(grovesCalls.desk.length === 0, `the Desk grove was called: ${JSON.stringify(grovesCalls.desk)}`);
});
await check("picking a grove shows only its worktrees, and the header says which", async () => {
  await p.click("#grove-pick");
  await sheetOpen();
  await p.clickText("Box", "#sheet-card", ".menu-item");
  await sheetClosed();
  await p.waitFor("document.getElementById('grove-pick').innerText === 'Box'");
  const t = await p.text("#list");
  expect(t.includes("quick-LinuxBuild") && !t.includes("GH-142-RateLimiter"), "the Desk grove's worktrees still show");
  expect((await p.eval<number>("document.querySelectorAll('#list .chip.grove').length")) === 0, "badges show in a one-grove view");
  await p.click("#grove-pick");
  await sheetOpen();
  await p.clickText("All groves", "#sheet-card", ".menu-item");
  await sheetClosed();
});
// ---- a grove plugin (#57): Desk declares Rooms (installed) and Pager (not); Box declares none ----
await check("a plugin's badge shows on its worktree, its panel on the Grove page, and one not installed says why", async () => {
  await p.waitFor("document.querySelectorAll('#list .chip.plugin').length === 1");
  expect((await rowText("GH-142-RateLimiter")).includes("2 unread"), "the Desk row has no Rooms badge");
  expect(!(await rowText("quick-LinuxBuild")).includes("unread"), "a Box row has a plugin badge");
  const t = await p.text("#list");
  expect(t.includes("Rooms in Desk") && t.includes("acme-api team") && t.includes("3 agents"), "the Rooms panel is missing");
  expect(t.includes("Pager in Desk isn't available: grove-pager isn't on PATH"), "the uninstalled plugin doesn't say why");
  await p.shot(join(shots, "17-plugin-panel.png"));
});
await check("a row's sheet has the plugin's link and row action; the action asks its arg and shows the plugin's answer", async () => {
  await p.eval(`[...document.querySelectorAll('#list .row')].find((r) => r.querySelector('.row-name')?.innerText === 'GH-142-RateLimiter').dispatchEvent(new MouseEvent('contextmenu', { bubbles: true }))`);
  await sheetOpen();
  expect((await p.eval<string>("[...document.querySelectorAll('#sheet-card a.btn')].find((a) => a.innerText === 'Open room')?.href || ''")) === "https://rooms.example.test/acme-api/GH-142", "no Open room link");
  await p.clickText("Post to its room", "#sheet-card", ".menu-item");
  await p.waitFor("document.querySelector('#sheet-card h2').innerText === 'Post to its room'");
  await p.clickText("Post to its room", "#sheet-card", "button.primary");
  await p.waitFor("document.getElementById('closed').innerText.includes('Message is needed')");
  expect(roomsCalls.length === 0, "it ran without its required arg");
  await fill("Message", "Tests are green; --rebase next");
  await p.clickText("Post to its room", "#sheet-card", "button.primary");
  await p.waitFor("document.querySelector('#sheet-card h2')?.innerText === 'Post to its room' && document.querySelector('#sheet-card').innerText.includes('Posted.')");
  expect(same(roomsCalls.at(-1) ?? [], ["grove-rooms", "grove-plugin", "action", "post", "--json", "--row", "acme-api/GH-142-RateLimiter", "--arg", "message=Tests are green; --rebase next"]), JSON.stringify(roomsCalls));
  expect((await p.eval<string>("document.querySelector('#sheet-card a.btn').href")) === "https://rooms.example.test/acme-api/GH-142#last", "the returned link isn't offered");
  await p.clickText("Close", "#sheet-card", "button");
  await sheetClosed();
});
await check("a panel item's action asks first, and the plugin's refusal shows as it said it", async () => {
  await p.clickText("acme-api team", "#list", ".row");
  await sheetOpen();
  await p.clickText("Leave the room", "#sheet-card", ".menu-item");
  await p.waitFor("document.querySelector('#sheet-card').innerText.includes('Leave acme-api team?')");
  const before = roomsCalls.length;
  await p.clickText("Leave the room", "#sheet-card", "button.primary");
  await p.waitFor("document.getElementById('closed').innerText.includes(\"You aren't in acme-api team.\")");
  expect(same(roomsCalls.at(-1) ?? [], ["grove-rooms", "grove-plugin", "action", "leave", "--json"]) && roomsCalls.length === before + 1, JSON.stringify(roomsCalls));
});
await check("Start work asks which grove first, then runs there", async () => {
  await p.click("#add");
  await sheetOpen();
  await fill("Repo", "acme-web");
  await fill("Name", "Both");
  const before = grovesCalls.box.length + grovesCalls.desk.length;
  await p.clickText("Start", "#sheet-card", "button.primary");
  await p.waitFor("document.getElementById('closed').innerText.includes('Pick a grove first')");
  expect(grovesCalls.box.length + grovesCalls.desk.length === before, "it ran without a grove");
  await p.clickText("Box", "#sheet-card", ".seg button");
  await p.waitFor("document.querySelector('#sheet-card h2').innerText === 'Start work in Box'");
  await fill("Repo", "acme-web");
  await fill("Name", "Both");
  await p.clickText("Start in Box", "#sheet-card", "button.primary");
  await Bun.sleep(300);
  expect(same(grovesCalls.box.at(-1)?.args ?? [], ["new-quick", "acme-web", "Both"]), JSON.stringify(grovesCalls.box));
  expect(grovesCalls.desk.length === 0, "the Desk grove was called");
});
await check("continue on another machine: grove's refusal as printed, then handed over and started in Box", async () => {
  const sheetOf = async (folder: string) => {
    await p.eval(`[...document.querySelectorAll('#list .row')].find((r) => r.querySelector('.row-name')?.innerText === ${JSON.stringify(folder)}).dispatchEvent(new MouseEvent('contextmenu', { bubbles: true }))`);
    await sheetOpen();
  };
  // Unpushed work: grove refuses, and its words show.
  await sheetOf("GH-142-RateLimiter");
  await p.clickText("Continue on another machine", "#sheet-card", ".menu-item");
  await p.clickText("Check it can move", "#sheet-card", "button.primary");
  await p.waitFor("document.getElementById('sheet-card').innerText.includes('not on origin, which the other machine would not get')");
  expect(same(grovesCalls.desk.at(-1)?.args ?? [], ["handoff", "acme-api", "GH-142-RateLimiter", "--json"]), JSON.stringify(grovesCalls.desk));
  expect(!(await p.text("#sheet-card")).includes("Continue in"), "a refused handoff offers a grove to continue in");
  await p.click("#sheet-back");
  await sheetClosed();
  // Pushed and clean: pick Box, and Box runs grove's command with the note.
  await sheetOf("quick-DarkFooter");
  await p.clickText("Continue on another machine", "#sheet-card", ".menu-item");
  await fill("What is left", "Check the contrast");
  await p.clickText("Check it can move", "#sheet-card", "button.primary");
  await p.waitFor("document.getElementById('sheet-card').innerText.includes('Continue in Box')");
  expect(same(grovesCalls.desk.at(-1)?.args ?? [], ["handoff", "acme-web", "quick-DarkFooter", "--json", "--note=Check the contrast"]), JSON.stringify(grovesCalls.desk));
  await p.shot(join(shots, "17-continue-on-another-machine.png"));
  await p.clickText("Continue in Box", "#sheet-card", "button.primary");
  await Bun.sleep(300);
  expect(same(grovesCalls.box.at(-1)?.args ?? [], ["new-quick", "acme-web", "DarkFooter", "--from-branch", "--note=Check the contrast"]), JSON.stringify(grovesCalls.box));
});
await check("epics light up per grove: Desk's integration branch has its chip, Box's has none and says why", async () => {
  const epicChip = (folder: string) => p.eval<string>(`[...document.querySelectorAll('#list .row')].find((r) => r.querySelector('.row-name')?.innerText === ${JSON.stringify(folder)})?.querySelector('.chip.epic')?.innerText || ''`);
  expect((await epicChip("LED-41-MultiCurrency")) === "LED-40", "Desk's integration branch has no epic chip");
  expect((await epicChip("WEB-7-Redesign")) === "", "Box, which has no epics, shows an epic chip");
  await p.clickText("WEB-7-Redesign", "#list", ".row");
  await sheetOpen();
  const t = await p.text("#sheet-card");
  expect(t.includes("WEB-6's plan can't be shown: epics aren't available in Box (no JIRA_EMAIL / JIRA_API_TOKEN)"), "the sheet doesn't say why there is no plan");
  expect(!t.includes("Epic WEB-6: its plan"), "the sheet offers a plan Box can't read");
  await p.shot(join(shots, "16-no-epics-in-box.png"));
  await p.click("#sheet-back");
  await sheetClosed();
  await p.clickText("LED-41-MultiCurrency", "#list", ".row");
  await sheetOpen();
  expect((await p.text("#sheet-card")).includes("Epic LED-40: its plan"), "Desk's sheet lost its epic");
  await p.click("#sheet-back");
  await sheetClosed();
});
await check("Tickets show which grove each repo's tickets are in", async () => {
  await p.clickText("Tickets", "#tabbar", "button");
  await p.waitFor("document.querySelectorAll('#list .group .chip.grove').length >= 2");
  const heads = await p.eval<string[]>("[...document.querySelectorAll('#list .group')].map((g) => g.innerText)");
  expect(heads.some((h) => h.includes("acme-web") && h.includes("Box")) && heads.some((h) => h.includes("acme-web") && h.includes("Desk")), JSON.stringify(heads));
  await p.shot(join(shots, "15-two-groves-tickets.png"));
});
await check("Tickets offer only the trackers of the groves shown: no Jira chip for Box alone", async () => {
  const chips = () => p.eval<string[]>("[...document.querySelectorAll('#filters button')].filter(() => !document.getElementById('filters').hidden).map((b) => b.innerText)");
  expect(JSON.stringify(await chips()) === '["All","GitHub","Jira"]', `with both groves the chips are ${JSON.stringify(await chips())}`);
  await p.click("#grove-pick");
  await sheetOpen();
  await p.clickText("Box", "#sheet-card", ".menu-item");
  await sheetClosed();
  await p.waitFor("document.getElementById('grove-pick').innerText === 'Box'");
  expect(JSON.stringify(await chips()) === "[]", `Box alone still has chips: ${JSON.stringify(await chips())}`);
  expect(!(await p.text("#list")).includes("LED-"), "Box's tickets include Jira's");
  await p.click("#grove-pick");
  await sheetOpen();
  await p.clickText("All groves", "#sheet-card", ".menu-item");
  await sheetClosed();
});

// ---- two bridges: the first serves the app (the demo grove); a second machine, "Lab", serves
// its own grove ("Box"). Lab trusts the first's origin, as GM_TRUSTED_ORIGINS would say.
const labCalls: Record<string, { args: string[]; env?: Record<string, string> }[]> = {};
const lab = startBridge({
  host: "127.0.0.1",
  port: 0,
  socketPath: fake.socketPath,
  herdrBin: fake.herdrBin,
  webRoot: join(import.meta.dir, "..", "..", "web"),
  allowUsers: [],
  allowLocal: true,
  name: "Lab",
  trustedOrigins: [`http://127.0.0.1:${bridge.server.port}`],
  runGrove: demoGroves(labCalls)({ id: "box" }),
  runGh: demoGh,
  jira: demoJira,
  http: demoHttp,
});
await lab.ready;
const labUrl = `http://127.0.0.1:${lab.server.port}`;
const pickerText = async () => {
  await p.click("#grove-pick");
  await sheetOpen();
  const t = await p.text("#sheet-card");
  await p.click("#sheet-back");
  await sheetClosed();
  return t;
};

await check("two bridges: a bridge added by its address in Settings shows its grove beside this one's", async () => {
  await home("two");
  await p.click("#gear");
  await sheetOpen();
  await fill("Add a bridge", labUrl);
  await p.clickText("Add bridge", "#sheet-card", "button");
  await p.waitFor("document.querySelector('#sheet-card').innerText.includes('Lab')");
  // Lab's grove names itself "Box" once its board has been read.
  await p.waitFor("/Lab\\s*Online/.test(document.querySelector('#sheet-card').innerText) && document.querySelector('#sheet-card').innerText.includes('Box: read')");
  const t = await p.text("#sheet-card");
  // Each grove's health: read, its grove version and the contracts it speaks.
  expect(t.includes("(this bridge)") && t.includes("Box: read · grove 1.0.0+demo · contracts board 1, epic 1, info 1"), `Settings says: ${t.slice(t.indexOf("Bridges"), t.indexOf("Bridges") + 500)}`);
  // A bridge's build is grove-bridge's (or the checkout it runs from), so it is labelled "bridge", not "grove-mobile".
  expect(/\bbridge [0-9a-f]{7,}/.test(t) && !/grove-mobile [0-9a-f]{7,}/.test(t), `Settings labels the bridge's build: ${t.slice(t.indexOf("Bridges"), t.indexOf("Bridges") + 300)}`);
  await p.shot(join(shots, "16-two-bridges-settings.png"));
  await p.click("#sheet-back");
  await sheetClosed();
  await p.waitFor("document.body.innerText.includes('quick-LinuxBuild') && document.body.innerText.includes('LED-41-MultiCurrency')");
  expect((await rowText("quick-LinuxBuild")).includes("Box"), "Lab's row has no Box badge");
  const labRows = DEMO_DOC_B(false).rows.length;
  expect((await p.eval<number>("document.querySelectorAll('#list .row .chip.grove').length")) === DEMO_ROWS.length + labRows, "every worktree should carry its grove's badge");
  // Both bridges read the same fake herdr: its blocked agent counts once per bridge.
  expect((await p.text("#badge")) === "2", `the badge says ${await p.text("#badge")}`);
  await p.shot(join(shots, "17-two-bridges.png"));
});
await check("two bridges: the picker groups groves by bridge, and keeps All groves", async () => {
  const t = await pickerText();
  expect(t.includes("All groves") && /Lab · Online/.test(t) && t.includes("Box"), `the picker says: ${t}`);
});
await check("two bridges: an action on Lab's row runs on Lab, in its grove", async () => {
  const before = calls.length;
  await p.clickText("quick-OldScript", "#list", ".row");
  await sheetOpen();
  await p.clickText("Remove the worktree", "#sheet-card", ".menu-item");
  await p.waitFor("document.querySelector('#sheet-card h2').innerText === 'Remove quick-OldScript in Box?'");
  await p.clickText("Remove", "#sheet-card", "button.danger");
  await Bun.sleep(300);
  expect(same(labCalls.box?.at(-1)?.args ?? [], ["remove", "acme-web", "quick-OldScript"]), JSON.stringify(labCalls));
  expect(calls.length === before, "the first bridge's grove was called");
});
await check("linked groups: a group of both bridges is made in Settings and picked from the header", async () => {
  await p.click("#gear");
  await sheetOpen();
  await p.clickText("New linked group", "#sheet-card", "button");
  await p.waitFor("document.querySelector('#sheet-card h2').innerText === 'New linked group'");
  // No name: refused with why, the sheet stays.
  await p.clickText("Save", "#sheet-card .sheet-actions", "button");
  await p.waitFor("document.querySelector('#sheet-card .hint.bad').innerText === 'Give the group a name.' && document.querySelector('#sheet-card h2').innerText === 'New linked group'");
  await fill("Name", "Home lab");
  await p.clickText("Save", "#sheet-card .sheet-actions", "button");
  await p.waitFor("document.querySelector('#sheet-card').innerText.includes('Linked groups') && document.querySelector('#sheet-card').innerText.includes('Edit Home lab')");
  const t = await p.text("#sheet-card");
  expect(/Home lab\s*All online/.test(t) && t.includes("+ Lab"), `Settings says: ${t.slice(t.indexOf("Linked groups"), t.indexOf("Linked groups") + 200)}`);
  await p.click("#sheet-back");
  await sheetClosed();
  const picker = await pickerText();
  expect(picker.includes("Linked groups") && picker.includes("Home lab"), `the picker says: ${picker}`);
  await p.click("#grove-pick");
  await sheetOpen();
  await p.clickText("Home lab", "#sheet-card", ".menu-item");
  await sheetClosed();
  expect((await p.text("#grove-pick")).includes("Home lab"), `the header says ${await p.text("#grove-pick")}`);
  const list = await p.text("#list");
  expect(list.includes("quick-LinuxBuild") && list.includes("GH-142-RateLimiter"), "the group should show both machines' worktrees");
  expect((await p.eval<number>("document.querySelectorAll('#list .row .chip.grove').length")) > 0, "a group's rows carry their grove's badge");
  await p.shot(join(shots, "18a-linked-group.png"));
});
await check("linked groups: a machine chip narrows the group to one machine, and Start work begins in its grove", async () => {
  const chips = await p.eval<string[]>("[...document.querySelectorAll('#machines button')].map((b) => b.innerText)");
  expect(!(await p.eval<boolean>("document.getElementById('machines').hidden")) && chips[0] === "All machines" && chips.includes("Lab"), `the machine chips are ${JSON.stringify(chips)}`);
  await p.clickText("Lab", "#machines", "button");
  await p.waitFor("!document.querySelector('#list').innerText.includes('GH-142-RateLimiter')");
  expect((await p.text("#list")).includes("quick-LinuxBuild"), "Lab's worktrees went too");
  // Lab has one grove, so Start work begins there rather than asking.
  await p.click("#add");
  await sheetOpen();
  await p.waitFor("document.querySelector('#sheet-card h2').innerText === 'Start work in Box'");
  await p.click("#sheet-back");
  await sheetClosed();
  await p.clickText("All machines", "#machines", "button");
  await p.waitFor("document.querySelector('#list').innerText.includes('GH-142-RateLimiter')");
});
await check("two bridges: one going down leaves the other working, and says so", async () => {
  lab.stop();
  await p.waitFor("!document.body.innerText.includes('quick-LinuxBuild')");
  const t = await p.text("#list");
  expect(t.includes("GH-142-RateLimiter"), "this bridge's worktrees went too");
  expect(t.includes("Lab is offline"), `no word that Lab is offline: ${t.slice(0, 300)}`);
  expect(/Lab · Offline/.test(await pickerText()), "the picker doesn't say Lab is offline");
  // The group says one of its two machines is down, and Lab's chip says it is offline.
  await p.waitFor("document.querySelector('#grove-pick').innerText.includes('Home lab (1/2 online)')");
  expect((await p.text("#machines")).includes("Lab · offline"), `the machine chips say ${await p.text("#machines")}`);
  await p.shot(join(shots, "18-one-bridge-down.png"));
});

await check("chat: code blocks, outputs and messages copy exactly their text", async () => {
  // The page's clipboard records what it is given; the browser's own is not what's tested here.
  await p.eval(`Object.defineProperty(navigator.clipboard, "writeText", { configurable: true, value: async (t) => { window.copied = t; } })`);
  const code = 'if [ "$a" != \'<b>\' ]; then\n\techo "tab\\there" && exit 1  # & done\nfi';
  const text = "Two blocks:\n\n```js\nconst one = 1;\n```\n\nand\n\n```sh\n" + code + "\n```";
  await p.eval(`GMChat.apply(${JSON.stringify({ reset: true, items: [
    { id: "u1", kind: "user", text: "make it **so**" },
    { id: "a1", kind: "assistant", text },
    { id: "t1", kind: "tool", tool: "Bash", summary: "ls", detail: "ls -la", result: { ok: true, text: "a.txt\n<b>.txt" } },
  ] })})`);
  const copy = async (sel: string, i = 0) => {
    await p.eval(`window.copied = null; document.querySelectorAll(${JSON.stringify(sel)})[${i}].click()`);
    await p.waitFor("window.copied !== null", 2000);
    return p.eval<string>("window.copied");
  };
  expect((await p.eval<number>("document.querySelectorAll('#chat-list .code-wrap .copy').length")) === 2, "every code block has a Copy button");
  const got = await copy("#chat-list .code-wrap .copy", 1);
  expect(got === code, `copied ${JSON.stringify(got)}`);
  await p.waitFor("document.querySelectorAll('#chat-list .code-wrap .copy')[1].innerText === 'Copied'", 1000);
  await p.waitFor("document.querySelectorAll('#chat-list .code-wrap .copy')[1].innerText === 'Copy'", 3000);
  expect((await copy("#chat-list .code-wrap .copy", 0)) === "const one = 1;", "the first block");
  expect((await copy("[data-id=a1] > .copy")) === text, "the assistant message as written");
  expect((await copy("[data-id=u1] > .copy")) === "make it **so**", "the user message as written");
  expect((await copy("[data-id=t1] .tool-out .copy", 1)) === "a.txt\n<b>.txt", "the tool's output");
  await p.eval("GMChat.reset()");
});

await check("Changes: a turn's diff, a comment on a line, and the comments go to the agent as one message", async () => {
  await home("two");
  await p.clickText("GH-142-RateLimiter", "#list", ".row");
  await p.waitFor("!document.getElementById('pane').hidden && !document.getElementById('diff-btn').hidden");
  await p.eval("document.getElementById('diff-btn').click()");
  await sheetOpen();
  await p.waitFor("document.querySelectorAll('#sheet-card .diff-file').length === 4");
  expect(diffAsked.at(-1)?.base === "turn" && typeof diffAsked.at(-1)?.id === "number" && String(diffAsked.at(-1)?.pane).includes("w1:p1"), `asked ${JSON.stringify(diffAsked.at(-1))}`);
  const t = await p.eval<string>("document.getElementById('sheet-card').innerText");
  for (const s of ["src/a.ts", "logo.png", "binary", "src/old.ts → src/new.ts", "4 files, +123 −81", "turn start"]) expect(t.includes(s), `missing "${s}"`);
  await p.eval("document.querySelector('#sheet-card .diff-file-head').click()");
  await p.waitFor("document.querySelectorAll('#sheet-card .diff-row.add').length === 2");
  expect((await p.eval<number>("document.querySelectorAll('#sheet-card .diff-row.del').length")) === 1, "one removed line");
  await p.eval("document.querySelector('#sheet-card .diff-row.add .diff-line').click()");
  await p.waitFor("!!document.querySelector('#sheet-card .diff-input')");
  await p.eval("(() => { const f = document.querySelector('#sheet-card .diff-form'); f.querySelector('textarea').value = 'Why 2?'; f.requestSubmit(); })()");
  await p.waitFor("!!document.querySelector('#sheet-card .diff-comment') && !document.querySelector('#sheet-card .diff-send').hidden");
  const before = fake.calls.length;
  await p.eval("document.querySelector('#sheet-card .diff-send').click()");
  await p.waitFor("document.querySelector('#sheet-card .diff-send').hidden");
  const typed = () => fake.calls.slice(before).filter((c) => c.method === "pane.send_text").map((c) => c.params.text ?? "").join("");
  for (let i = 0; i < 40 && !typed().includes("Why 2?"); i++) await new Promise((r) => setTimeout(r, 50));
  const sent = typed();
  expect(sent.includes("Review comments on your changes (turn start):") && sent.includes("src/a.ts:2") && sent.includes("Why 2?"), `sent ${JSON.stringify(sent)}`);
  await p.eval("document.querySelectorAll('#sheet-card .diff-seg')[1].click()");
  await p.waitFor("document.querySelectorAll('#sheet-card .diff-file').length === 1");
  expect(diffAsked.at(-1).base === "branch" && (await p.eval<string>("document.getElementById('sheet-card').innerText")).includes("origin/main"), "the branch diff, against origin/main");
  await p.eval("document.getElementById('sheet-back').click()");
  await sheetClosed();
  await p.eval("history.back()");
  await p.waitFor("document.getElementById('pane').hidden");
});

// ---- a task's helpers (GH-119), on a bridge of their own ----
let helpers: any[] = DEMO_HELPERS;
const helperPanes = [...DEMO_PANES, ...demoHelperPanes()];
const fakeH = await startFakeHerdr({ panes: helperPanes, workspaces: DEMO_WORKSPACES, tabs: DEMO_HELPER_TABS });
fakeH.setScreen("w1:p3", DEMO_HELPER_SCREEN);
const homeH = mkdtempSync(join(tmpdir(), "gm-helpers-"));
writeDemoChats(homeH);
const bridgeH = startBridge({
  host: "127.0.0.1",
  port: 0,
  socketPath: fakeH.socketPath,
  herdrBin: fakeH.herdrBin,
  webRoot: join(import.meta.dir, "..", "..", "web"),
  allowUsers: [],
  allowLocal: true,
  env: { HOME: homeH, PATH: process.env.PATH },
  runGrove: withHelpers(demoGrove(calls), () => helpers),
  runGh: demoGh,
  jira: demoJira,
  http: demoHttp,
  extensions: [mobile({})],
});
await bridgeH.ready;
const helperRowText = () => p.eval<string>("[...document.querySelectorAll('#list .row')].find((x) => x.innerText.includes('GH-142-RateLimiter')).innerText");
const stageSet = (stage: string) => (helpers = DEMO_HELPERS.map((h) => (h.name === "tests" ? { ...h, stage } : h)));
const snap = (name: string) => p.shot(join(shots, `${name}.png`));

await check("a task with helpers says how many, needs you for one that waits, and gives them no rows", async () => {
  await p.goto(`http://127.0.0.1:${bridgeH.server.port}/?layout=two`);
  await p.waitFor("!!document.querySelector('#list .chip.helpers')");
  expect((await helperRowText()).includes("3 helpers"), await helperRowText());
  expect((await p.eval<number>("document.querySelectorAll('#list .chip.helpers').length")) === 1, "a task without helpers shows a count");
  const t = await body();
  expect(!t.includes("Other agents") && !t.includes("Tests for the limiter"), "a helper has a row of its own");
  expect((await p.text("#badge")) === "2", `the badge says ${await p.text("#badge")}: the blocked agent and the task whose helper waits`);
  await snap("h1-card");
});
await check("the list names each helper, its part and its state, and a queued one opens nothing", async () => {
  await p.click("#list .chip.helpers");
  await sheetOpen();
  const t = await p.text("#sheet-card");
  for (const s of ["tests", "Write the tests for the rate limiter", "Waiting for you", "docs", "Waiting to start", "bench", "Working · merged"]) expect(t.includes(s), `missing "${s}" in ${t}`);
  expect(await p.eval<boolean>("[...document.querySelectorAll('#sheet-card .menu-item')].find((x) => x.innerText.startsWith('docs')).disabled"), "a queued helper can be opened");
  await snap("h2-list");
  for (const [stage, words] of [["waiting_leader", "Waiting for the task's agent"], ["done", "Done"], ["stopped", "Stopped"], ["hibernating", "hibernating"]]) {
    stageSet(stage);
    await p.waitFor(`document.querySelector('#sheet-card .helper-stage').innerText === ${JSON.stringify(words)}`, 9000);
    expect((await p.eval<boolean>("document.querySelector('#sheet-card .menu-item').disabled")) === (stage === "stopped"), `${stage}: opens or not`);
  }
  stageSet("waiting_user");
  await p.waitFor("document.querySelector('#sheet-card .helper-stage').innerText === 'Waiting for you'", 9000);
});
await check("a helper's prompt is answered under its name, and Back goes to the task's agent", async () => {
  await p.clickText("tests", "#sheet-card", ".menu-item");
  await p.waitFor("!document.getElementById('prompt').hidden", 9000);
  expect((await p.text("#pane-name")) === "tests", await p.text("#pane-name"));
  expect((await p.text(".prompt-head")).toLowerCase() === "tests is waiting for you", await p.text(".prompt-head"));
  expect((await p.text("#helper-bar")).includes("Helper of GH-142-RateLimiter"), await p.text("#helper-bar"));
  await snap("h3-prompt");
  const before = fakeH.calls.length;
  await p.clickText("Yes", "#prompt-options", ".opt");
  const typed = () => fakeH.calls.slice(before).filter((c) => c.method.startsWith("pane.send") && c.params.pane_id === "w1:p3");
  for (let i = 0; i < 60 && !typed().length; i++) await Bun.sleep(50);
  expect(typed().length, "the choice didn't reach the helper's pane");
  await p.eval("history.back()");
  await p.waitFor("document.getElementById('helper-bar').innerText.includes('3 helpers')", 9000);
  expect((await p.text("#pane-name")) !== "tests", "Back didn't go to the task");
  await p.eval("history.back()");
  await p.waitFor("document.getElementById('pane').hidden");
});
await check("a helper that ends while its chat is open says so, and leads back to the task", async () => {
  await p.click("#list .chip.helpers");
  await sheetOpen();
  await p.clickText("bench", "#sheet-card", ".menu-item");
  await p.waitFor("document.getElementById('helper-bar').innerText.includes('Helper of')");
  await snap("h4-chat");
  helpers = DEMO_HELPERS.filter((h) => h.name !== "bench");
  helperPanes.splice(helperPanes.findIndex((x) => x.pane_id === "w1:p4"), 1);
  fakeH.push({ event: "pane.closed", data: { pane_id: "w1:p4" } });
  await p.waitFor("document.getElementById('helper-bar').innerText.includes('Ended')", 12000);
  expect((await p.text("#closed")).includes("This helper has ended."), await p.text("#closed"));
  // Only out of sight, as when its bridge drops and returns: the banner goes with its return.
  helpers = DEMO_HELPERS;
  await p.waitFor("document.getElementById('closed').hidden", 9000);
  helpers = DEMO_HELPERS.filter((h) => h.name !== "bench");
  await p.waitFor("!document.getElementById('closed').hidden", 9000);
  await p.clickText("Back to the task", "#helper-bar", "button");
  await p.waitFor("document.getElementById('helper-bar').innerText.includes('2 helpers')", 9000);
  await p.click("#back");
  await p.waitFor("document.getElementById('pane').hidden");
});
await check("unsent words stay with their own pane, however it was left", async () => {
  const box = () => p.eval<string>("document.getElementById('text').value");
  const write = (s: string) => p.eval(`(document.getElementById('text').value = ${JSON.stringify(s)})`);
  const openTask = async () => {
    await p.eval("[...document.querySelectorAll('#list .row')].find((x) => x.innerText.includes('GH-142-RateLimiter')).click()");
    await p.waitFor("!document.getElementById('pane').hidden && !!document.querySelector('#helper-bar .chip.helpers')", 9000);
  };
  const openTests = async () => {
    await p.click("#list .chip.helpers");
    await sheetOpen();
    await p.clickText("tests", "#sheet-card", ".menu-item");
    await p.waitFor("document.getElementById('pane-name').innerText === 'tests'", 9000);
  };
  const toList = async () => {
    await p.click("#back");
    await p.waitFor("document.getElementById('pane').hidden");
  };
  await openTask();
  await write("for the task's agent");
  await toList();
  await openTests();
  expect((await box()) === "", `the helper's box starts with "${await box()}"`);
  await write("for the helper");
  await toList();
  await openTask();
  expect((await box()) === "for the task's agent", `the task's box has "${await box()}"`);
  // Opened from the list with words in it, the box is as tall as they are: it is sized once the pane shows.
  const size = await p.eval<number[]>("[document.getElementById('text').clientHeight, document.getElementById('text').scrollHeight]");
  expect(size[0]! >= size[1]!, `the box is ${size[0]}px high for ${size[1]}px of words`);
  await toList();
  await openTests();
  expect((await box()) === "for the helper", `the helper's box has "${await box()}"`);
  await toList();
});
bridgeH.stop();
fakeH.close();
rmSync(homeH, { recursive: true, force: true });

console.log(failed ? `\n${failed} check(s) failed` : "\nall checks passed");
browser.close();
bridge2.stop();
bridge.stop();
fake.close();
fakeBox.close();
process.exit(failed ? 1 : 0);
