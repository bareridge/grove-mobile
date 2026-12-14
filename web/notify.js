// Notifications in Settings, for the installed web app: subscribe this device with Web
// Push, its switches, and a test. The bridge decides what is sent; this only asks it
// (notify.* messages, described in the README). Loaded before app.js, which calls
// GMNotify.settings() to fill its Settings section.
(() => {
  "use strict";

  const KINDS = [
    ["waiting", "An agent is waiting on you", "Its pane went blocked"],
    ["finished", "An agent finished", "Working, then done"],
    ["pr", "My PRs", "Approved, changes requested, checks failing, merged"],
    ["review", "Review requests", "A PR asks for your review"],
  ];

  const supported = () => "serviceWorker" in navigator && "PushManager" in window && "Notification" in window;

  function device() {
    const ua = navigator.userAgent;
    const os = /Android/.test(ua) ? "Android" : /iPhone|iPad/.test(ua) ? "iPhone" : /Mac/.test(ua) ? "Mac" : /Windows/.test(ua) ? "Windows" : "Linux";
    const app = /Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome" : "Safari";
    return `${os} · ${app}`;
  }

  const keyBytes = (b64) => Uint8Array.from(atob(b64.replace(/-/g, "+").replace(/_/g, "/").padEnd(Math.ceil(b64.length / 4) * 4, "=")), (c) => c.charCodeAt(0));

  /**
   * Fills `box` with this device's notification settings. `h` is app.js's helpers:
   * el, request (a bridge request answered by ok or error), toast, switchRow.
   */
  async function settings(box, h) {
    const { el, request, toast, switchRow } = h;
    box.textContent = "";
    box.append(el("h3", "", "Notifications"));
    if (!supported()) {
      const shell = document.documentElement.classList.contains("native");
      box.append(el("p", "hint", shell ? "The Android app can't get notifications. Install the web app from Chrome for them." : /iPhone|iPad/.test(navigator.userAgent) ? "Add the app to your Home Screen first (Share → Add to Home Screen), then open it from there." : "This browser can't get notifications. Install the app from Chrome, Edge, Firefox or Safari."));
      return;
    }
    const reg = await navigator.serviceWorker.ready;
    const existing = await reg.pushManager.getSubscription();
    const info = await request({ t: "notify.get", delivery: "webpush", target: existing ? existing.toJSON() : null });
    if (info.t !== "ok") {
      box.append(el("p", "hint", info.message || "The bridge didn't answer."));
      return;
    }
    const sub = info.subscription;
    const redraw = () => settings(box, h);

    switchRow(box, "Notifications on this device", sub ? `Subscribed as ${sub.label || "this device"}` : "Things that need you, with the app closed", !!sub, async (on) => {
      if (on) {
        if ((await Notification.requestPermission()) !== "granted") {
          toast("Notifications are blocked for this app in the phone's settings.");
          return redraw();
        }
        try {
          // A subscription made for other keys (the bridge's were remade) can't be reused.
          if (existing) await existing.unsubscribe();
          const fresh = await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: keyBytes(info.deliveries.webpush.publicKey) });
          const r = await request({ t: "notify.subscribe", delivery: "webpush", target: fresh.toJSON(), label: device() });
          if (r.t !== "ok") toast(r.message);
        } catch (e) {
          toast(`Couldn't subscribe: ${e.message || e}`);
        }
      } else {
        await request({ t: "notify.unsubscribe", sub: sub.id });
        if (existing) await existing.unsubscribe().catch(() => {});
      }
      redraw();
    });
    if (!sub) return;

    const prefs = sub.prefs;
    const save = async () => {
      const r = await request({ t: "notify.prefs", sub: sub.id, prefs });
      if (r.t !== "ok") toast(r.message);
    };
    for (const [k, title, hint] of KINDS)
      switchRow(box, title, hint, prefs.kinds[k], (v) => {
        prefs.kinds[k] = v;
        save();
      });
    switchRow(box, "Quiet", "Send nothing for now", prefs.quiet, (v) => {
      prefs.quiet = v;
      save();
    });
    const test = el("button", "btn", "Send a test notification");
    test.style.width = "100%";
    test.onclick = async () => {
      const r = await request({ t: "notify.test", sub: sub.id });
      toast(r.t === "ok" ? "Sent. It should show in a moment." : r.message);
    };
    box.append(test);
  }

  window.GMNotify = { settings };
})();
