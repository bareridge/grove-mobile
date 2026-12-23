# Trying the app on a virtual phone

`scripts/android/emu.ts` starts a virtual Android phone and lets an agent (or a person) look at its screen, tap, type, and check the result, with the real app installed on it. It is for **testing the native app as it runs**: the Compose screens that CI only compiles, a change on a PR, a bug someone has to see.

```
bun scripts/android/emu.ts up --bridge        # the phone, and a throwaway bridge to pair it with
bun scripts/android/emu.ts install --edge     # or --pr 81, --release v0.6.4, or a path to an .apk
bun scripts/android/emu.ts screen             # what is visible, with ids
bun scripts/android/emu.ts tap "Settings"     # or tap 3, or tap 300,900
bun scripts/android/emu.ts down
```

Run it with no arguments for the list of commands. Progress goes to stderr, results to stdout.

## Reading and driving the screen

`screen` prints the visible elements as short text, in reading order:

```
screen 720x1348 · com.jjrpf.grovemobile.edge/…AppActivity · 14 elements · settled in 2.9s
1 text 'Notifications'
2 button 'Back'
3 switch 'An agent finished' [on]
4 field (no label) (empty)
5 button (no text; at 650,1250)
```

- **Tap by id or by text.** `tap 3` taps the 3 of the last `screen`; the tool finds that element again first, so a screen that moved doesn't get a stale tap (and says so if it is gone). `tap "Add a bridge"` takes the exact text, then a start of it, then a part; several matches are listed so you choose by id. `tap X,Y` is the last resort, `--long` a long press.
- **After an action it waits and shows the new screen.** "Settled" means two screenshots in a row are the same (a screenshot takes 0.25 s, reading the elements 2 s, so the cheap one does the waiting), then one read. There is no fixed sleep. If the screen never stops changing it gives up after 12 s and says so. `--quiet` skips printing the screen; `wait` alone just waits, and `wait "text"` / `wait "text" --gone` waits for text to appear or leave.
- **It says what it can't see.** Compose doesn't always expose names. An element with no text is listed as `(no text; at X,Y)`; a field whose label is drawn but not exposed (the app's **Add a bridge** dialog is one) is `field (no label)`. `screen --shot` also saves a PNG, and the path is printed.
- `type "text"` (plain ASCII; `--into <id|text>` taps the field first, `--enter`, `--clear`), `swipe up|down|left|right`, `key home|back|enter|…`, `back`, `logs` (the app's lines, or `--all`, `--level E`), `reset` (clear the app's data; `--wipe` starts the phone clean).

## Install

`install --edge` takes the newest edge release, `--release <tag>` a given one, `--pr <n>` the debug APK published by the PR's latest CI run (the `android-debug-apk` artifact of the **Tests** workflow, kept two weeks; it says to wait while CI is still running). The `.sha256` published beside each APK is checked before anything is installed, and an APK without one is refused. A file given by path has no checksum to check, and the tool says so. A build signed differently from the one on the phone needs `--replace` (it clears the app's data).

The app can't be built on an ARM Linux machine (Android's `aapt2` is x86-only), so every APK here comes from CI.

## The throwaway bridge, and why the phone only pairs with it

`up --bridge` starts `scripts/android/bridge.ts`: the real bridge from the pinned `grove-bridge`, serving the made-up grove and herdr the e2e tests use (`test/e2e/demo.ts`, `test/fake-herdr.ts`). It has **its own temporary home folder, no login, no vault or secrets, no agents**, listens on 127.0.0.1 only, and never reads `~/.config`, `~/.grove` or anything else of yours. The app speaks https only, so:

- the tool makes a throwaway certificate authority (two days, in the tool's own folder) and a certificate for `localhost` signed by it;
- the phone is a userdebug build, so adb can be root: the CA is added to a private copy of the phone's certificate store, mounted in each zygote (it is gone at reboot). **The app is not modified**, and nothing on your machine trusts the CA;
- `adb reverse` makes the phone's `localhost:8443` reach the bridge over the adb connection, which needs no network at all (see the next section: the phone has none).

The phone must never pair with a real bridge: an agent could then approve its own requests. Two things keep it from that, and they are not equal:

- **The phone has no network** (next section). That is what makes it impossible: there is nothing for it to reach.
- **The address guard** is protection against mistakes. `type` refuses text that looks like an address (a URL, a dotted host with or without a trailing dot, a host:port, an IPv6 address) unless it is the throwaway bridge's own, before anything is tapped, and `pair` types only that one. It can be walked around on purpose (text typed in two pieces, say), so it is not what the safety rests on.

`install` and `up --bridge` pair for you.

## The phone has no network

This is the rule the rest depends on. A plain rootless container on a developer's machine **can** reach that person's real machines: over the tailnet, on the LAN and on the internet, and the traffic leaves as this computer, so Tailscale and ssh treat it as the person. (This was tested: from a container, real bridges answered over the tailnet and ssh answered on the LAN.) A virtual phone that could do that could pair with a real bridge or reach anything else its owner can.

- The container runs on its own podman network, `grove-emu-net`, made with `--internal`: it has no gateway and no route out, but the published adb port (`127.0.0.1:16520`) and `adb reverse` still work, since they travel over the adb connection. `up` makes the network if it is missing and replaces one of that name that isn't internal.
- **The downloads** (the container image, `cvd fetch` for the phone image) are separate steps run before the phone exists, on podman's default network. The phone never has it.
- **`up` proves it every time**, after the phone boots and before anything else (the bridge, the app): from the container, and from inside the phone, a TCP connection to a tailnet address (Tailscale's own resolver, `100.100.100.100:53`), the machine's LAN gateway (port 22) and a public address (`1.1.1.1:443`) must fail as "unreachable" or a timeout. A connection that succeeds, a refusal (something answered), a result that isn't clear, or no answer at all fails the check, and then `up` removes the phone and says which probe got out. It also fails if the container has a default route. `status` says whether the check was made.
- Nothing in the phone needs a network: the app is installed over adb and reaches the throwaway bridge over `adb reverse`. There is no switch to give the phone internet, on purpose.

## What it will and won't touch

- **Only its own phone, with no network of its own.** Every adb command goes through one wrapper, on its own adb server (port 5599, `GM_EMU_ADB_PORT`; never the default 5037, which may hold real phones) and with `-s 127.0.0.1:<port>` of its own phone. It refuses any other serial.
- **One phone at a time.** `up` when it is already up just says so. Commands take a lock, so two agents' commands don't interleave: a command waits for a running one (up to a minute, then says so; `up` can take many minutes for a download), and a lock is only taken over when its owner is gone. A second agent that wants the phone while one is using it should wait or ask, not `down` it. The phone is shared by everything using the same `GM_EMU_HOME`.
- **Bounded.** The container is capped at 4 GB and 4 cores (the guest has 3 GB: the emulator adds overhead on top of its RAM), and `up` refuses to start when less than 5 GB is free.
- **It shuts itself down** after 20 minutes without a command (`GM_EMU_IDLE_MINUTES`), by a small watcher started with `up` (it takes the same lock as a command and looks again before it stops anything). `down` stops everything it started: the bridge, the phone, its adb server.
- **No Google account, no Play Store, no push.** Firebase push needs Google services. Everything else about the app works, offline chats and notices included.
- **Only what's pinned.** The container image is pinned by digest (Google's Cuttlefish host tools, `cvd` 1.60.2) and the phone image by its ci.android.com build (17174557, Android 17 `aosp_cf_arm64_only_phone-userdebug`), not `latest`. A pinned build may one day leave ci.android.com; `GM_EMU_PHONE_BUILD` picks another.

## First use: a download

The first `up` needs about **4.7 GB** (the container image 1.9 GB, the phone image 2.8 GB), kept in `~/.cache/grove-android-emu` (`GM_EMU_HOME`; delete the folder to undo it, with `podman unshare rm -rf` for the container store). It says so before downloading. Where `grove` is on the machine it asks with `grove approve` (an Approve on your phone); otherwise run `up --yes`.

Needs: an **ARM64** Linux machine (an x86-64 one is refused before anything is downloaded: the tool only knows the ARM64 phone image) with `/dev/kvm` usable by the user, rootless `podman`, `adb`, `openssl`, `gh` (for `install`), and `bun`. No sudo, and nothing on the host is changed. Without KVM or podman it says so and exits with code 2.

## What we found getting here (GH-80)

Tried on an ARM64 Linux laptop with 16 KB host pages, KVM, no binder in the kernel (so no Waydroid or redroid):

- **Google's Cuttlefish works.** Its guest kernel uses 4 KB pages, which KVM runs fine on a 16 KB host. Boot takes about 28 s; a screenshot 0.25 s; reading the elements 2 s; memory about 3.7 GB in a 4 GB container.
- The container image's own entrypoint starts a web stack we don't want. Run it with `--entrypoint ''` and start only `busybox-syslogd` and `cuttlefish-host-resources`, or `launch_cvd` fails on a missing lock file. `--gpu_mode=guest_swiftshader` works; `none` doesn't. Rootless needs `--cap-add NET_ADMIN` and `/dev/kvm`, `/dev/vhost-net`, `/dev/vhost-vsock`, `/dev/net/tun`.
- The Android Emulator built from AOSP source was not needed, so it wasn't tried.
- Tried on ARM64 only. An x86-64 host would need the matching phone image (`aosp_cf_x86_64_phone`) pinned and tried; it is refused until then.

## Not done

Pairing the phone with a real bridge on purpose, or any internet in the phone (a real test of push or of a machine's own grove; the isolation is the point, so there is no switch), push through Firebase, and a debug build of the app from a PR's source on this machine.
