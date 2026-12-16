// Minimal service worker so the app installs to the home screen.
// Network first; the shell falls back to cache when the bridge is unreachable.
const CACHE = "grove-mobile-v5";
const SHELL = ["/", "/index.html", "/chat.js", "/diff.js", "/epic.js", "/notify.js", "/bridges.js", "/app.js", "/style.css", "/icon.svg", "/manifest.webmanifest"];

self.addEventListener("install", (e) => {
  e.waitUntil(caches.open(CACHE).then((c) => c.addAll(SHELL)).then(() => self.skipWaiting()));
});
self.addEventListener("activate", (e) => {
  e.waitUntil(
    caches.keys().then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k)))).then(() => self.clients.claim()),
  );
});
self.addEventListener("fetch", (e) => {
  const url = new URL(e.request.url);
  if (e.request.method !== "GET" || url.origin !== location.origin || url.pathname === "/ws") return;
  e.respondWith(
    fetch(e.request)
      .then((res) => {
        const copy = res.clone();
        if (res.ok) caches.open(CACHE).then((c) => c.put(e.request, copy));
        return res;
      })
      .catch(() => caches.match(e.request)),
  );
});

// Notifications from the bridge (Web Push), shown even with the app closed. The payload
// is the bridge's: { title, body, tag, open, count }. A newer one with the same tag
// replaces an older one.
self.addEventListener("push", (e) => {
  let p = {};
  try {
    p = e.data ? e.data.json() : {};
  } catch {}
  e.waitUntil(self.registration.showNotification(p.title || "Grove", { body: p.body || "", tag: p.tag || "grove-mobile", renotify: true, icon: "/icon.svg", badge: "/icon.svg", data: { open: p.open || "/" } }));
});

// A tap opens what the notification is about: a PR in the browser, or the app at a pane
// (the open app is brought forward and told; otherwise it's opened there).
self.addEventListener("notificationclick", (e) => {
  e.notification.close();
  const open = (e.notification.data && e.notification.data.open) || "/";
  e.waitUntil(
    (async () => {
      if (!open.startsWith("/")) return self.clients.openWindow(open);
      const wins = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
      const win = wins.find((w) => new URL(w.url).origin === location.origin);
      if (!win) return self.clients.openWindow(open);
      await win.focus();
      win.postMessage({ t: "open", open });
    })(),
  );
});
