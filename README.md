# Grove Mobile

A phone app for your **herdr TUI** sessions. You get an agent inbox, a chat view for
Claude Code, Antigravity (agy) and OpenCode panes with tap-to-answer approvals, a live view of
any pane, a key bar for the keys a phone keyboard lacks, and a compose box. No SSH,
and no `herdr session attach` squeezed onto a phone screen.

Where it's going and how we work on it: [docs/how-we-work.md](docs/how-we-work.md).
The bridge's WebSocket and HTTP protocol, the contract any app is built against:
[docs/bridge-protocol.md](docs/bridge-protocol.md).

It is three small pieces:

- **grove-bridge** (the Grove Bridge, in [`bareridge/grove`'s bridge](https://github.com/bareridge/grove/tree/v1.2.4/bridge), pinned at `v1.2.4` in `package.json`): a Bun server on your machine. It talks to herdr's socket API and streams panes with `herdr terminal session observe`.
- **android/**: the app, a native Android app (Kotlin, Jetpack Compose). Its download is `grove-mobile-<version>.apk` on Releases.
- **web/**: the legacy web app (PWA). It is off unless a bridge is told to serve it (`bun run start:web`, or `GM_WEB_ROOT`), and is kept only as a fallback: the Android app's **Add a bridge** dialog can open a bridge as the web app (**Open as web app (legacy)**). It will be removed.

`main` is the repo's default branch.

Your desktop layout never changes while you use it. The phone *observes* a pane,
which is read-only and doesn't resize it, and it types through herdr's
`pane.send_text` / `pane.send_keys` API.

## Run it

You need herdr 0.7 or newer (for `terminal session observe`), [Bun](https://bun.sh),
and Tailscale on both the machine and the phone.

```sh
git clone https://github.com/bareridge/grove-mobile && cd grove-mobile
bun install
GM_ALLOW_USERS=you@example.com bun start   # your Tailscale login
tailscale serve --bg 7341
```

Install the [Android app](#android-app) and add the bridge: scan the QR code it
prints, or type the `https://<machine>.<tailnet>.ts.net` address `tailscale serve`
prints. `bun start` serves the API only. `bun run start:web` also serves the legacy
web app at that address, for a browser or the app's **Open as web app (legacy)**.

The bridge listens on `127.0.0.1:7341` only. `tailscale serve` is the one way in,
and the bridge trusts the `Tailscale-User-Login` header it adds. Requests without
that header are refused. Because that header comes from the device, not the page, a
browser page is also checked by its `Origin`: only the bridge's own page and the
origins in `GM_TRUSTED_ORIGINS` get in ([More than one bridge](#more-than-one-bridge)).

### Settings

| Variable | Default | What it does |
| --- | --- | --- |
| `GM_ALLOW_USERS` | anyone on your tailnet | Comma-separated Tailscale logins allowed in |
| `GM_PORT` | `7341` | Port on 127.0.0.1 |
| `HERDR_SESSION` / `HERDR_SOCKET_PATH` | herdr's default | Which herdr server to use, resolved like herdr does |
| `HERDR_BIN` | `herdr` | Path to the herdr binary |
| `GM_ALLOW_LOCAL` | off | `1` skips the Tailscale check, for testing on the desktop at http://127.0.0.1:7341 |
| `GM_PUBLIC_URL` | asked of Tailscale | The https address the pairing QR code holds, for a machine where `tailscale` can't be asked. See [Pairing a phone](#pairing-a-phone) |
| `GM_GROVE` | `grove` | The grove command, when there is one grove |
| `GM_GROVES` | unset: one grove, `GM_GROVE` | The groves this bridge serves, as JSON: see [More than one grove](#more-than-one-grove) |
| `GM_WEB_ROOT` | unset: the API only | The legacy web app's folder (this repo's `web/`) to serve at `/`. `bun run start:web` sets it; `bun start` doesn't |
| `GM_SERVE_WEB` | on | With `GM_WEB_ROOT` set, `0` still makes it the API only (`/ws`, `/upload`, `/healthz`; anything else is a 404), for a bridge only the native app uses |
| `GM_FCM_KEY_FILE` | unset: the hosted push relay | Path to a Firebase service-account key (JSON) on this machine, to send to Firebase yourself instead of through the hosted relay. With it unset, notices still wake the official Android app through the relay. See [Notifications](#notifications) |
| `GM_FCM_RELAY_URL` | unset: the hosted relay | The push relay the bridge posts to, for a relay of your own ([docs/push-relay.md](docs/push-relay.md)) |
| `GM_UNIFIEDPUSH` | off on a stable bridge | `on` makes the bridge offer the UnifiedPush delivery (below); an edge bridge offers it already |
| `GM_NOTIFY_DIR` | `~/.cache/grove-mobile/notify` | Where [notifications](#notifications) keep the bridge's push keys, the subscribed devices and what was last seen |
| `GM_NOTIFY_FULL_MINUTES` | `5` | While a device is subscribed and no phone has the app open, a full grove read (PRs, review requests) this often |
| `GM_NOTIFY_LOCAL_SECONDS` | `60` | The same, a quick read for a grove whose herdr the bridge doesn't show (`herdr: false`), the only way to see its agents; `0` never |
| `GM_PUSH_CONTACT` | the project's URL | The contact Web Push services are given with each message (a `mailto:` or `https:` URL) |
| `GM_TRUSTED_ORIGINS` | none | Comma-separated origins, besides its own, whose pages may use this bridge: the other bridges whose app talks to it. See [More than one bridge](#more-than-one-bridge) |
| `GM_NAME` | the machine's name | What the app calls this bridge |
| `GM_UPDATE_CHANNEL` | the checkout's branch: `edge` on the edge branch, else `stable` | Which branch the bridge [updates itself](#automatic-updates) from: `stable` follows `main`, `edge` follows `edge` (see [The edge channel](#the-edge-channel)) |

### Windows

The bridge runs on Windows too (checked with herdr 0.9.5 and Bun 1.4.5 on
Windows 11).

- herdr's default socket is `%APPDATA%\herdr\herdr.sock`, and inside herdr panes
  `HERDR_SOCKET_PATH` already points there. herdr actually listens on the named
  pipe `\\.\pipe\<that path>`; the file only holds its pid. The bridge connects
  to the pipe itself, so give `HERDR_SOCKET_PATH` the plain path, as herdr's own
  CLI expects.
- In PowerShell, set variables before the command:
  `$env:GM_ALLOW_LOCAL='1'; bun start`. `bun run dev` works as it is.
- `jq` isn't installed by default (`winget install jqlang.jq`), and the `| head`
  pipes below need Git Bash or WSL.

### Run it at logon on Windows

`scripts/windows/install-bridge-task.ps1` sets up a scheduled task that starts the
bridge when you log on, with no console window:

```powershell
powershell -ExecutionPolicy Bypass -File scripts\windows\install-bridge-task.ps1 -AllowUsers you@example.com -Start
```

**The run copy.** The bridge doesn't run from the checkout you work in. The script
clones this repo's origin, on main (on edge for the [edge channel](#the-edge-channel)), into `%LOCALAPPDATA%\grove-mobile\run`
(`-RunPath` picks another folder) and the task runs the bridge from there. Your own
pulls, branches and worktrees then never change what your phone is served; the run
copy moves only when an update moves it (below). An install from before run copies,
running from a dev checkout, moves to one when you run the script again.

It writes `%USERPROFILE%\.grove\grove-mobile-bridge.cmd`, which sets
`GM_ALLOW_USERS`, sets `HERDR_SOCKET_PATH` to `%APPDATA%\herdr\herdr.sock`, and runs
the `bun.exe` that was on PATH at install. That file is also the bridge's
supervisor: when the bridge exits (after an update that changed bridge code, or a
crash) it starts it again 3 seconds later, so the bridge runs with
`GM_SUPERVISED=1` and only has to exit. Then the script registers the task
"grove-mobile bridge", which runs that file through `conhost.exe --headless`.
Your login only goes in that file, never in the repo.

Running the script again updates both in place, keeps every setting you don't pass
again (so `-AllowUsers` is only needed the first time), and restarts the bridge if it
was running. `-Port`, `-RunPath`, `-BunPath` and `-TaskName` override the defaults;
`-Groves '<json>'` writes `GM_GROVES` ([More than one grove](#more-than-one-grove)) and
`-Groves none` removes it; `-TrustedOrigins '<origins>'` writes `GM_TRUSTED_ORIGINS` and
`-Name '<name>'` writes `GM_NAME` (`none` removes either); `Get-Help .\scripts\windows\install-bridge-task.ps1 -Detailed`
lists them all.

**Choosing when it takes new code.** Each install picks for itself:

- `-AutoUpdate on` (the default): the bridge follows origin/main by itself, as in
  [Automatic updates](#automatic-updates). Merge, and the machine is on it within
  half an hour.
- `-AutoUpdate off`: the run copy stays where it is until you move it, from the
  phone (Settings → Check bridges for updates) or here:
  - `... install-bridge-task.ps1 -Update` moves it to origin/main's newest commit,
    prints the commits that came in, and restarts the bridge. `-Ref <commit or tag>`
    moves it to that one instead.
  - `... install-bridge-task.ps1 -Rollback` moves it back to where it was before its
    last move (by `-Update`, `-Rollback` or the bridge's own update) and restarts.
    Run it again to go forward again.
- `-RequireChecks on` (green only; off by default): the bridge's own updates, timed or
  from the phone, move only to the newest origin/main commit whose GitHub checks all
  passed. `-Update` is you deciding, so it isn't held back.
- `-Channel edge` (`stable`, following main, is the default): the run copy follows the
  `edge` branch instead ([The edge channel](#the-edge-channel)), and everything above
  reads origin/edge for origin/main. The script writes `GM_UPDATE_CHANNEL` into the
  launcher, moves the run copy onto origin/edge's newest commit and restarts the
  bridge if it was running. `-Channel stable` moves it back to origin/main's newest.
  `-Rollback` goes back within a channel, never across one.

```powershell
.\scripts\windows\install-bridge-task.ps1 -AutoUpdate off   # this machine moves when I say
.\scripts\windows\install-bridge-task.ps1 -Update           # now
.\scripts\windows\install-bridge-task.ps1 -Rollback         # that was a mistake
.\scripts\windows\install-bridge-task.ps1 -Channel edge     # try edge on this machine
```

With auto-update on, a `-Rollback` or an older `-Ref` only lasts until the next check;
the script says so.

- **Log**: `%USERPROFILE%\.grove\grove-mobile-bridge.log`. It gets a line each time
  the bridge starts or exits, followed by the bridge's output.
- **Restart**: `... install-bridge-task.ps1 -Restart` stops the launcher and whatever
  listens on the port, and starts the task again.
- **Uninstall**: `... install-bridge-task.ps1 -Uninstall` stops the bridge, then
  removes the task and the `.cmd` file. The log and the run copy are kept.

`tailscale serve --bg 7341` only has to be run once: Tailscale keeps it across
reboots.

### Run it at logon on Linux (systemd)

A systemd user service can run the bridge from either checkout:

- **This repo** (`bun start`): the pinned grove-bridge in `node_modules`.
- **A grove-bridge base clone** (`<dev>/grove-bridge/main`, as grove-pack sets
  machines up): the bridge alone.

Either way the bridge is the API only, all the Android app needs. To serve the
legacy web app too, add `Environment=GM_WEB_ROOT=%h/dev/grove-mobile/main/web`.

```ini
# ~/.config/systemd/user/grove-mobile-bridge.service
[Unit]
Description=Grove Mobile bridge
After=network-online.target

[Service]
WorkingDirectory=%h/dev/grove-bridge/main
ExecStart=%h/.bun/bin/bun bridge/main.ts
Environment=PATH=%h/.bun/bin:%h/.local/bin:/usr/local/bin:/usr/bin:/bin
Environment=GM_ALLOW_USERS=you@example.com
# The other bridges whose app uses this one (linked groups): their https origins.
Environment=GM_TRUSTED_ORIGINS=https://other-machine.example.ts.net
Environment=GM_SUPERVISED=1
Restart=always
RestartSec=3

[Install]
WantedBy=default.target
```

`systemctl --user daemon-reload && systemctl --user enable --now grove-mobile-bridge`
starts it; `loginctl enable-linger` keeps it running while you're logged out. The
service's `PATH` has to hold everything grove runs: `grove`, `herdr`, and `gh`
(without it, a grove says epics and PRs aren't available). Put a version manager's
shims directory (mise, asdf) on it if that is where they live.

### First check on a real herdr

Before trusting the phone view, compare one pane's frame size with what herdr shows:

```sh
herdr terminal session observe <pane_id> --cols 100 --rows 30 | head -c 300
```

The first `terminal.frame` line's `width` and `height` should match the pane.
`herdr api snapshot` lists pane ids.

To see how long a keystroke takes to reach the terminal view, point this at a
scratch pane sitting at a shell prompt. It types a space and a backspace 8 times
and prints the time to herdr's API reply and to the next frame:

```sh
bun scripts/latency.ts <pane_id>
bun scripts/latency.ts --wsl <pane_id>   # a pane of WSL's own herdr, through the relay
```

herdr only sends a frame when the screen changes, so long gaps between frames on
an idle pane are expected and aren't lag.

## The Grove, Tickets and Repos pages

The phone mirrors `grove tui`. **Grove** lists every worktree with its agent, ticket and PR, grouped by what needs you; tap one to open its agent, or its **⋯** button (or a long-press) for its sheet: Finish, Switch agent, Permission mode, Nudge reviewers, Park, Stop serving, Open and Remove, named as `grove tui` names them (grove's own checks apply, never `--force`), and **Rename** and **Pin** for its agent. Every agent has that one sheet, from the same **⋯** on its row and in the header of its chat and terminal; an agent in no worktree gets it with what applies to it (open, rename, pin). A plain terminal has none. **+** starts work: a quick change, a ticket, a ticket picked from the tracker (or a new GitHub issue filed and started), or a PR to review. **Tickets** lists open GitHub issues and Jira tickets of every repo grove tracks. **Repos** shows each repo's policy, edits it, and adds a repo. Every action runs `grove` on the bridge's machine.

**Epics.** An epic's integration branch has a chip with the epic's key, and the worktrees cut from it sit indented under it. The chip opens the epic page, read from `grove epic <EPIC> --json`: the branch against main, the integration PR, each step with its status, agent, PR and what it waits on, and the next step to start. From there a step is started, its PR merged into the branch, or marked done, and a step is added by its summary, each through `grove epic` after a confirmation. When grove refuses something it would do with `--anyway`, its refusal shows first, then the offer to go ahead anyway.

**Settings** has Repos, Notifications, Vault, the look and the buzz (each a single row that lists its choices), Secrets, Groves shown (only when a bridge has two or more groves) and Updates. **Notifications** is one page: this bridge's controls and the defaults for a new device; the Grove page ends with a one-line Notifications row that opens it. **Prune** (the Grove page's old Clean up) removes every finished worktree.

**The native app's bottom bar** is **Grove · Tickets · Usage · New**, for everyone, with the needs-you badge on Grove; **New** starts work (a quick change, a ticket or a review) over the page you are on. The header of the Grove and Tickets pages keeps only the cog (**Settings**) and the bridge's name and connection. **Repos** is in Settings, as the first entry (**Settings → Repos**). Back from Usage, Settings or Tickets goes to Grove. There is no layout setting any more: an older build's saved choice is read and ignored. The web app keeps its own `?layout=one|two|three` for a visit.

Jira needs `JIRA_SITE`, `JIRA_EMAIL` and `JIRA_API_TOKEN` in the bridge's environment. GitHub uses `gh`.

### Helpers

A task whose agent has helpers ([`grove helper`](https://github.com/bareridge/grove)) says **3 helpers** on its card and under the header of its agent's chat or screen. Helpers get no card, list entry or count of their own. The chip opens the list: each helper's name, its part of the work and where it stands (*Waiting to start*, *Working*, *Waiting for the task's agent*, *Waiting for you*, *Done*, *Stopped*; a stage this app doesn't know is shown as it is). A tap opens its chat, or its live screen where it has none; a queued or stopped one opens nothing. **‹ Back to the task** (or Back) returns to the task's agent. While a helper waits for you its task is under **Needs you**, the chip turns amber, and its prompt, answered in its chat, says whose it is. A helper's chat is not saved on the phone. All of this needs a grove and bridge that send helpers; with older ones, or a task without helpers, nothing changes.

### More than one grove

One bridge can serve several groves on its machine. The common case is a Windows PC with WSL: Windows and WSL each have their own grove, with their own repos and worktrees, and the same repo can be in both. `GM_GROVES` lists them as JSON:

```powershell
$env:GM_GROVES = '[{"id":"windows","name":"Windows"},{"id":"wsl","name":"WSL","wsl":true}]'
```

On Windows, `install-bridge-task.ps1 -Groves '<that JSON>'` writes it into the launcher and keeps it when you run the script again.

Each grove has:

| Field | What it is |
| --- | --- |
| `id` | Required. Letters, digits, `-` and `_`. Every row and action is keyed by it |
| `name` | What the app calls it. A grove that names itself in its board JSON (its `grove` object) is called that instead; with neither, the id |
| `command` | How to run it, the program first: `["grove"]` (the default), or `["C:\\tools\\grove.exe"]` |
| `wsl` | Instead of `command`: `true` (or a distro's name) runs WSL's grove from Windows, as `wsl.exe --cd ~ -e bash -lc 'exec grove "$@"' grove ...`. It starts in the WSL home folder, because a Windows folder WSL can't enter fails. A login shell puts `~/.local/bin`, where grove installs, on PATH |
| `herdr` | Which herdr its workspaces are in. `true`: the bridge's own (the default without `wsl`). `"wsl"`: a herdr server inside its WSL distro (the default with `wsl`), which the bridge reaches through a relay, below. `false`: none the bridge shows; its rows show their agent's state from grove but open no pane |
| `color` | `#rrggbb` for its badge; by default the app picks one |

What changes in the app with more than one grove:
- **The header says which grove** a page shows. Tap it to pick one, or "All groves".
- **Rows carry a grove badge** wherever groves are mixed: worktrees on the Grove page, repos' tickets on the Tickets page. Repos are grouped by grove.
- **Every action goes to its row's grove.** Every sheet and confirm says where it runs ("Remove quick-X in WSL?"). The bridge checks the worktree, epic or repo against that grove only, so a folder that only one grove has is refused for the other.
- **Starting work asks which grove first.** The Start sheet and Add a repo pick a grove before anything else.
- **A grove that can't be read** shows as unavailable, with grove's reason, and the others keep working.
- **A WSL grove's agents open from the phone**, from its own herdr: the terminal view, the key bar, compose and the chat view, as for the bridge's own panes. Its panes carry its badge, and the pane view's header starts with its name.
- **A grove whose own herdr can't be reached** keeps its rows, with the reason in their sheet; its panes are gone until it comes back, and everything else keeps working.

With one grove (`GM_GROVES` unset) the app looks exactly as before: no picker, no badges.

#### WSL's own herdr, from a bridge on Windows

WSL's grove reads a herdr server inside WSL, not the Windows one: two servers, each numbering its workspaces and panes itself (both can have a `w8:p1`). The bridge on Windows can't open WSL's socket (WSL 2 has no Unix socket interop), and starting `wsl.exe` costs a quarter to a full second, too slow for each keystroke. So the bridge starts `bridge/wsl-relay.py` once, through one long-lived `wsl.exe --cd ~ -e bash -lc 'exec python3 ...'` (in the grove's distro, `-d <distro>` when `wsl` names one), and talks to it over its stdin and stdout. The relay opens herdr's socket (`~/.config/herdr/herdr.sock`, as herdr resolves it) and runs `herdr terminal session observe` for the live view, each on a channel of its own; nothing else. It needs `python3` in WSL (Ubuntu has it) and herdr on the login shell's PATH (`~/.local/bin`). When the bridge exits, the relay's stdin closes and it ends, with every observer it started. If it can't start (no WSL, no python3), the reason shows on that grove's rows and the bridge tries again every few seconds.

Measured on one PC (Windows 11, herdr 0.9.5 on both sides): through the relay a keystroke's API reply takes 1 to 2 ms and its frame 2 to 3 ms (`bun scripts/latency.ts --wsl <pane>`), against 0.25 to 1.2 s per keystroke for running `wsl.exe ... herdr pane send-keys` each time and about 0.5 to 1 s for `herdr --machine WSL ...`; the relay starts in about 150 ms. The chat view reads a WSL agent's transcript from WSL's home through `\\wsl.localhost\<distro>\home\<you>`, read-only.

#### What the bridge sends about panes and herdrs

A pane of a grove's own herdr is keyed by its grove (`wsl/w1:p1`, its workspace `wsl/w1`), so it never mixes with the bridge's own herdr's `w1:p1`. Panes carry their `herdr` and `grove`, `session` lists every herdr's state, and each grove says why its own herdr can't be reached (`herdrError`). The exact fields are in [docs/bridge-protocol.md](docs/bridge-protocol.md#sessions-and-panes), the contract every client is built against.

### Features light up per grove

A grove says who it is and what it can do in the `grove` object at the top of its `grove board --json` (the same object `grove info --json` prints). The bridge reads it from every board and the app shows a feature only for the rows of a grove that has it:

- **Epics**: the epic chip, the epic page and its actions only where the grove's `epics` is available. Elsewhere a row that belongs to an epic says why its plan can't be shown ("epics aren't available in WSL (no JIRA_EMAIL / JIRA_API_TOKEN)"), and the bridge refuses `epic.get` and the `epic-*` actions there with the same reason.
- **Tickets**: the Tickets filter chips offer only the trackers of the groves shown (no Jira chip for a grove without Jira). Start work offers Ticket and From tracker only in a grove with a tracker, and filing a new GitHub issue only in one with GitHub. A grove whose repos track nothing says so on the Tickets page.
- **Stop** follows the row: it shows where grove's board says something is running there. A grove's `tasks` and `serve` features are passed on but gate nothing yet: a checkout can run its own way even where no repo has a `serve` task.
- **A grove whose board the bridge can't read** (its `contracts` don't include `board` 1) shows as unsupported, with the reason, instead of half-working: no rows, tickets, repos or actions from it. One whose `epic` contract isn't 1 has epics off, with that reason.
- **Continue on another machine**: offered in a worktree's sheet only where its grove's `handoff` is available, and only groves with it are offered to continue in (below). It came later than the others, so an older grove (no `features`, or none listing `handoff`) doesn't have it.
- **An older grove** with no `grove` object (or one with no `features`) has everything else, exactly as before.

#### The `grove` message: each grove and its features

Each grove's entry in the `grove` message carries its `features` (`trackers`, and `epics`, `herdr`, `tasks`, `serve`, `handoff`, each `{available, why}`) and `unsupported`. A feature the grove's `features` object leaves out is not available (grove's own rule: "absent or false rather than guessed"); a grove with no `grove` object has everything. The exact fields, and the refusals a grove without a feature gets, are in [docs/bridge-protocol.md](docs/bridge-protocol.md#the-grove-board).

### Plugins

A grove's pack can declare plugins (grove plugin contract 1): programs that add something of their own to the Grove page. grove lists them in `features.plugins` of its `grove` object and never runs one; the bridge does, per grove, and the app draws what they say. Nothing in grove-mobile knows any particular plugin, so a new one needs no change here.

- **On a worktree:** a plugin's badges show on the row (amber for `attention`, red for `warn`), its links as buttons in the row's sheet, and its `row` actions in the sheet's menu.
- **Its panel:** a section of its own on the Grove page (under **All**, without a search), its items each opening a sheet with their link and actions, and its `global` actions in the section's header.
- **Its actions** ask for their arguments in a sheet and ask first when the plugin gives a `confirm`; the plugin's answer (or refusal) shows as it said it, with its link to open if it returned one.
- **A plugin that isn't installed** (or speaks another contract) says why where its panel would be. **A grove without plugins** looks exactly as before.

The bridge runs `<command> grove-plugin status --json` with the board while the Grove page is open (at most every 15 s), and `<command> grove-plugin action <id> --json [--row <repo>/<folder>] [--arg name=value]...` when you tap an action: no shell, a timeout, and only actions the plugin's latest status declared, their row on the board and their args checked. A WSL grove's plugins run inside WSL, as its grove does. The messages are in [docs/bridge-protocol.md](docs/bridge-protocol.md#plugins). The native Android app doesn't draw plugins yet.

### More than one bridge

A bridge is a machine: it serves the groves on that machine. With groves on several machines (a work PC, a home machine), the app talks to every bridge directly, one connection each; no bridge relays another, so a machine that's off takes only its own groves with it.

**Adding a bridge.** Open the app from any bridge, then Settings → Bridges → **Add a bridge** with the other bridge's address (`https://<machine>.<tailnet>.ts.net`, or just the machine's name there). The list is this phone's own (kept in the browser's storage); the bridge the app was loaded from is always in it, as "this bridge". **Remove** takes one out.

**The other bridge must trust this app's address.** A bridge accepts a browser page only from its own origin and from the origins in its `GM_TRUSTED_ORIGINS`, so a bridge you add needs the address you open the app from. With the app opened from `https://desk.<tailnet>.ts.net` and a second machine `lab`:

```powershell
# on lab (Windows)
.\scripts\windows\install-bridge-task.ps1 -TrustedOrigins 'https://desk.<tailnet>.ts.net'
```
```sh
# on lab (elsewhere)
GM_TRUSTED_ORIGINS=https://desk.<tailnet>.ts.net bun start
```

To open the app from either machine and see both, each trusts the other. A bridge that never answers says what to check in Settings: it may be off, or not trust this app's address yet. The Origin check doesn't replace the login check: `GM_ALLOW_USERS` on each bridge still decides who gets in.

What changes in the app with more than one bridge:
- **Every bridge's groves together.** Rows, tickets and repos of all of them, each grove badged by name; two groves with the same name say which bridge (`local (Lab)`). The grove picker groups groves under their bridge, with its state, and keeps "All groves". The Grove tab's badge counts what needs you on every bridge.
- **Every action goes to its row's bridge and grove**, and nowhere else.
- **Health.** Settings → Bridges lists each bridge (online, offline with when it was last seen, or too old), its build and herdr, and each grove's state, grove version and the contracts it speaks.
- **A bridge that goes down** leaves the others working: its rows and panes go, its groves stay in the list saying it is offline, and it reconnects on its own. **A bridge too old** to say who it is (no `bridge` message) is shown as too old, not half used.

With one bridge the app looks as before.

### Linked groups

A **linked group** (#61) is a name for two or more of the phone's bridges (*Home lab*, *Work + personal*), opened like one machine: their worktrees, agents, panes and notices on one page, each row marked with its machine's square (in the native app; badged with its grove and machine in the web app). A group is only a way of looking. Every bridge keeps its own connection, an offline member doesn't hold up the others, and every action still goes to its row's own bridge and grove. Groups are the phone's own, like the bridge list (browser storage in the web app, the app's settings in the native one). Nothing about them is sent to a bridge, so there is nothing to set up on a machine.

- **Make one.** Web app: Settings → Linked groups → **New linked group**, a name and the bridges in it; each group's **Edit** changes them or deletes the group. Native app: **New linked group** in the bridge list; each group's **⋮** edits or deletes it. Deleting a group leaves its bridges as they were. Removing a bridge takes it out of its groups; a group left with one bridge says so until it is edited.
- **Open one.** Web app: the header's grove picker lists the groups under **Linked groups**, between All groves and the single groves. The header then says the group's name, with how many of its machines are online when not all are (`Home lab (1/2 online)`). Native app: tap the group's card in the bridge list.
- **One machine at a time.** A view that spans more than one bridge (a group, or All groves with several bridges) has a chip for each machine under the filters, with its state (`Lab · offline`). A chip narrows the page to that machine; **All machines** shows them all again.
- **Machines that are down** stay in the group: their chip and a note at the top say so, their rows and panes go until they're back, and the rest stays fully usable.
- **Start work** from a group lists the group's groves first. With a machine chip picked, or a group that has only one grove, it starts in that grove; otherwise you choose, because the same repo can be on two machines. **Clean up** removes finished worktrees only on the machines in view.
- **The native app's group page** is the Grove page, with a bar of Grove · Usage · New and the cog for Settings. Tickets and Repos stay on each bridge's own page for now.

### Machine squares, agent names and pins (native app)

- **A machine's square.** Each bridge has a square: a Material icon, an emoji or one or two letters on a colour. On a linked group's page it is the avatar of every row and agent of that machine (in place of the repo's or agent's letter), and it marks the machine's chip and its card in the bridge list. By default it is the name's first letter on the colour of the bridge's place in the list. **⋮ → Edit** on a bridge offers ten icons; its search finds the rest of [Material Icons](https://fonts.google.com/icons) (the font ships in the app, Apache 2.0) and emoji by name, or takes letters or an emoji as typed. **Use the default square** goes back.
- **Agents are named for what they're doing.** An agent outside a worktree (**Other agents**) is called by its conversation's title, which Claude Code and OpenCode set and herdr passes on (`title`); a stock or shell-style title (`Claude Code`, `me@host:~/dir`) is skipped for its herdr workspace, then its folder. The line under it says the agent, its state and where it runs. The open pane's header uses the same name.
- **Rename and pin.** Open an agent's sheet (**⋯** or a long-press). **Rename** asks for a name (blank goes back to its own); in a worktree the name leads the line under the worktree's, and search finds it. **Pin to the top** puts it in **Pinned** at the top of the Grove page: an agent in a worktree as that worktree's row, listed once, with its PR chip and dot (an epic branch takes its steps along), and any other agent as its own row. Filter chips don't hide what is pinned; search does narrow it. In an agent's own chat or terminal, **⋯** acts on that agent.

Where the bridge has the [`pins` extension](https://github.com/bareridge/grove/blob/edge/docs/bridge-protocol.md#pins-names-and-the-order-by-use) (and the machine's grove has `grove pins`), **grove keeps the names and pins**, so the phone and `grove tui` show the same; the agents of one worktree share its pin and name. What the phone already had is sent to each bridge once, and what grove already has wins. The page is then ordered by use: **Pinned**, **Needs you**, everything else by how much you open it (Active and In review as one list; the PR chip says what is in review), then **Parked**, **Stale**, **Done**, **Reviewed** and **Removing**; a linked group's page does the same across its machines. Rows don't move while you look: the order is taken when the page is opened or pulled down to refresh, and only a new agent, one that starts to need you, or your own pin moves at once.

Without the extension, names and pins are the phone's own, kept per bridge, and follow the agent by its session id (`session.value`) or its pane, so a resumed session or a new session in the same pane keeps them.

### Continuing work on another machine

A change started on one machine can go on on another (#48): a desk PC and a small always-on box, say. Its branch travels through origin; no process or folder moves. In a worktree's sheet, **Continue on another machine…**:

1. Write what is left, if you like: the next agent is told. **Check it can move** runs `grove handoff <repo> <folder> --json` in the worktree's own grove. It commits, pushes and stops nothing. If the worktree has uncommitted changes, or commits origin doesn't have, grove refuses and the sheet shows grove's words as printed: commit and push, then check again.
2. Pick the grove to go on in, from any bridge in the list, and **Continue in …**. That grove runs the command grove printed (`grove new-ticket|new-quick <repo> ... --from-branch [--base ...] [--note ...]`): it checks out the pushed branch as a worktree and starts its agent with the hand-over (the branch's commits and your note) as its brief. In the native app, continuing on another bridge opens that bridge's page, where the result shows.

It needs grove with `grove handoff` on both machines (grove's `features.handoff`, `contracts.handoff` 1); the action appears only where the worktree's grove has it, and only groves with it are offered. The other grove must have the repo (`grove add-repo` there first). The first machine's worktree is left as it is: leave it idle, park its agent, and remove it once the PR merges. The bridge never runs the printed command as is: it passes on only `new-ticket` / `new-quick` with `--from-branch`, `--base`, `--note` and `--agent`, each checked ([docs/bridge-protocol.md](docs/bridge-protocol.md#continuing-on-another-machine)).

**For any client.** What a bridge sends and accepts for this (the Origin rule, the `bridge` message that comes first on every connection and `GET /info`, which ids are unique across bridges, uploads from another origin) is in [docs/bridge-protocol.md](docs/bridge-protocol.md#connecting). `web/bridges.js` is the reference client: one connection per bridge, every bridge's messages merged and each ask sent to its own bridge.

### Automatic updates

The bridge checks `origin/main` every `GM_UPDATE_MINUTES` (default 30), or `origin/edge` on the [edge channel](#the-edge-channel) (a checkout on the `edge` branch, or `GM_UPDATE_CHANNEL=edge`; everything below holds for either, with `edge` for `main`). With a clean checkout it fast-forwards, runs `bun install --frozen-lockfile` if the lockfile moved, and restarts itself if bridge code changed (it exits instead when `GM_SUPERVISED=1`, for a service that restarts it). It notes the commit it moved from in the checkout's git config (`grove-mobile.previous`), which is what the Windows script's `-Rollback` goes back to. The web app is served by the bridge, so open apps reload to the new build once nothing is open; Settings has Check for updates. The Android shell loads the bridge's pages, so only a change to the shell itself needs a new APK.

Each machine chooses how closely it follows main:

- **Follow main** (the default): merge, and every bridge is on it within `GM_UPDATE_MINUTES`.
- **Only when asked**: `GM_AUTO_UPDATE=0`. The bridge never moves by itself; Settings → Check bridges for updates still moves it, and on Windows so does `install-bridge-task.ps1 -Update`. Right for a machine you depend on during the day.
- **Green only**: `GM_UPDATE_REQUIRE_CHECKS=1`, on top of either. An update, timed or from Settings, moves only to the newest `origin/main` commit whose GitHub checks all passed (the test workflow runs on every push to main), skipping newer commits still being checked or that failed. It reads them with `gh`, so the machine needs `gh auth login`; if the checks can't be read (no `gh`, not logged in, offline) it doesn't update, and says why in Settings and in the log.

On Windows, `install-bridge-task.ps1 -AutoUpdate on|off -RequireChecks on|off -Channel stable|edge` (and `-WebApp on|off`, off by default: the legacy web app) writes these into the launcher, and the bridge runs from its own run copy rather than a checkout you work in; see [Run it at logon on Windows](#run-it-at-logon-on-windows).

## Notifications

The phone tells you about the moments that need you, with the app closed:

- **An agent is waiting on you** (its pane went blocked) or **has finished** (working, then done or idle).
- **A PR of yours changed**: approved, changes requested, checks failing, merged.
- **A PR asks for your review**.
- **An agent or script tells you something** (`grove notify "Tests pass" "42 of 42" --priority high`), see [Agent messages](#agent-messages).

Tapping one opens that agent's pane, or the PR. Several at once arrive as one ("3 updates") that opens the app. With more than one grove, each says which grove ("WSL · Waiting on you: ...").

**Turn it on** in Settings → Notifications on this device, then **Send a test notification**. Each device has its own switches: one per kind, which groves it hears from, quiet hours (on the device's own clock), and Quiet (nothing for now). The bridge applies them, so a muted grove or a notice in quiet hours is never sent to that device; the native app sets groves and quiet hours today, the web app kinds and Quiet.

### Agent messages

What an agent or script sends with `grove notify` arrives as its own kind of notice, `agent`, through the bridge's push (no other account or service). In the native Android app:

- **Its own channels, by priority.** Android fixes how loudly a channel shows, so there is one per priority, in an "Agent messages" group in the phone's notification settings: `low` is silent (in the shade, no sound), `default` is a normal notification, `high` pops up, `urgent` pops up and vibrates. A sender that gives no priority, or one this app doesn't know, gets `default`. You can change any channel in the phone's settings. They are made the first time the app posts a notification and never replace "Waiting on you" or "Grove updates".
- **A tap opens the sender's chat**, else the message's link (https only), else the app on that bridge. A newer message with the same tag from the same worktree replaces the older one.
- **An Agent messages list** on the bridge's Grove page: the last 50 of what the bridge keeps (7 days, up to 200), newest first, with the worktree, agent and how long ago (the machine too, with more than one). Tap one to open its chat or link. It appears only once the bridge has some; a bridge from before agent messages shows nothing and nothing else changes.
- **Mute per worktree.** **Mute** on a message, or the worktree's switch under Notifications ("Agent messages from"), silences that worktree's messages on this device; the bridge applies it (`prefs.worktrees`), so nothing is sent to the phone. Only a worktree that has sent a message, or one already muted, is offered. "Agent messages" is also a switch of its own among the kinds, and quiet hours, Quiet and the grove switches apply to these like to every notice.

With the app open, a message is posted as a notification too (once notifications are on for that bridge, so your switches apply), not only shown on the Grove page.

### Battery (native app)

- **A push wakes one bridge.** It names its subscription (`sub`), so the app asks only the bridge that sent it, and hangs up as soon as it has the answer. The ongoing notification and widget keep the other machines' last known panes.
- **Group routine updates** (Settings → Notifications, on by default): the first routine notice goes at once, further ones within 5 minutes are sent together. Approvals, questions, secrets and `high` or `urgent` agent messages are never held.
- **The open app isn't pushed to.** What it is being sent live isn't pushed as well.
- **Leaving the app** keeps its connections for 5 seconds (so the file picker doesn't read everything again), then closes them and every idle one. A running upload or download is left to finish first.
- **A machine that is off** is tried less and less often (up to every 2 minutes), not at all while the phone has no network, and at once when the network comes back or you pull to refresh.

The first three need a bridge that supports them; with an older one the app behaves as before, and the grouping switch isn't shown.

The web app's service worker already shows the bridge's push for them; the list, channels and mute are native-only so far.

**What's in flight (native app).** Two optional views of how many agents need you, are working or are done, per machine:

- **An ongoing notification**, off until you turn on Settings → Notifications → *Ongoing notification while agents work*. It is up while any agent is working or waiting on you, says the counts and which agent changed last (tap opens that agent), and goes away when nothing is. It is quiet (no sound or pop-up) and says when it was last read.
- **The Agents home-screen widget**, there only if you add it: one line per machine (needs you, working, done), and a tap opens the app on the agent that changed last.

Both are drawn from the panes the app already receives: live while the app is open, and with the app closed they move on each push (so on a phone with push set up, when an agent waits or finishes), reading each machine once. Without push, or with a machine off, they show what was last read and the time. Groves you hid in Settings are left out. Nothing new is needed from the bridge or grove.

**What each way of running the app gets:**

| Running the app as | Notifications |
| --- | --- |
| The web app installed from Chrome or Edge (Android, desktop) | Yes, with the app closed (Web Push) |
| The web app on iPhone, added to the Home Screen (iOS 16.4 or newer) | Yes, with the app closed (Web Push). Not in Safari's tabs |
| The Android shell in `android/` (a WebView) | No: a WebView doesn't get Web Push. Install the web app from Chrome alongside it |
| The native Android app in `android/` | Yes, with the app closed, through Firebase Cloud Messaging, by the hosted relay or your own key (`GM_FCM_KEY_FILE`), or through UnifiedPush (below) |

**How it works.** The bridge decides what to tell; devices only show it.
- **Only while someone listens.** With no device subscribed (or every one on Quiet) the bridge reads nothing extra. With one, it keeps reading while no phone has the app open: herdr's events for the agents of every herdr it shows, its own and a WSL grove's (free: it watches them anyway), a full `grove board --json` every `GM_NOTIFY_FULL_MINUTES` for PRs and review requests, and, only for a grove whose herdr it doesn't show (`herdr: false`), a quick `--local` read every `GM_NOTIFY_LOCAL_SECONDS` for its agents. While a phone has the app open, its reads serve both.
- **What changed** is one read of grove's JSON compared with the last read of the same field: an agent's state, `my_prs[].review` and `failing`, a worktree's `pr.state`, `review_requests[].url`. No workflow rule is worked out here.
- **The first read announces nothing**; it's only remembered. **One notice per change**: what was seen is kept in `GM_NOTIFY_DIR/memory.json`, so a bridge restart neither repeats old news nor loses what changed while it was down. A grove that can't be read, a herdr that can't be reached, or a read that didn't get the review requests or my PRs, changes nothing, so nothing is told twice when it comes back. The same PR change seen by two groves (one GitHub account) is told once. Remembered state older than a day, or from before notifications were last switched off everywhere, isn't trusted: the next read is a first read again.
- **Web Push** needs no account with Google, Apple or Mozilla. The bridge makes its own key pair (VAPID) the first time a device asks, in `GM_NOTIFY_DIR/vapid.json`, readable only by you, and encrypts each message for the one device it's for (RFC 8291), so the push service can't read it. Devices are kept in `GM_NOTIFY_DIR/subscriptions.json`. Delete the folder and devices just subscribe again. A device the push service says is gone is dropped.

**Official APK: the push relay.** The official APK has Bare Ridge's `google-services.json` compiled in, and bridges reach Firebase through a small stateless Cloudflare Worker (`relay/`) that holds the one service-account key, so you set up no Firebase project and the bridge needs no key file: with no `GM_FCM_KEY_FILE` set, a bridge from grove v1.2.3 on uses the hosted relay by itself. `GM_FCM_RELAY_URL` is only for a relay of your own. The relay sees only the opaque token and the same wordless count/kind/route as below, and rate-limits per token. How it is deployed, and how to give a token a higher or unlimited limit: [docs/push-relay.md](docs/push-relay.md). Everything below is the self-hosted way (your own Firebase project and `GM_FCM_KEY_FILE`, or your own relay), which keeps working.

**Android push (Firebase Cloud Messaging).** A second delivery beside Web Push, for the native app. It takes two things from one Firebase project, both yours and neither ever in the repo: **`google-services.json`**, compiled into the app (without it the APK has no push at all, and the bridge's page says so), and a **service-account key**, kept on each bridge's machine (without it the bridge can't send). Set it up once:

1. **Make the Firebase project.** At [console.firebase.google.com](https://console.firebase.google.com), Add project (Google Analytics isn't needed). Its Cloud Messaging uses the *Firebase Cloud Messaging API (V1)*, on by default in a new project; if Project settings > Cloud Messaging says it is disabled, enable it there.
2. **Add both Android apps** to that project (Project settings > General > Add app > Android): one with the package name `com.jjrpf.grovemobile` (stable releases) and one with `com.jjrpf.grovemobile.edge` (edge pre-releases, "Grove Edge"). Nickname as you like; the SHA-1 isn't needed.
3. **Download `google-services.json`** (Project settings > General, either app's Download button). Downloaded after both apps exist, the one file lists both. Check: it has two `"package_name"` entries, these two. A file missing the one a build is for stops that build with a message saying so, rather than making an APK without push.
4. **For CI builds** (Android release and Edge release), put it in a repository secret, base64 on one line:
   ```sh
   base64 -w0 google-services.json            # Linux; on macOS: base64 -i google-services.json
   ```
   Repository Settings > Secrets and variables > Actions > New repository secret, named `GOOGLE_SERVICES_JSON_BASE64`, with that output as the value. Or with `gh`: `base64 -w0 google-services.json | gh secret set GOOGLE_SERVICES_JSON_BASE64`. The workflows write it to `android/app/google-services.json` before the build; without the secret they still build, with a warning, and that APK has no push. **For your own builds**, copy the file to `android/app/google-services.json` (`.gitignore` keeps it out of git).
5. **Make the bridge's key.** Project settings > Service accounts > Firebase Admin SDK > Generate new private key. That JSON is what the bridge needs (`bridge/fcm.ts` reads `project_id`, `client_email` and `private_key` from it, and `token_uri` if present); the default `firebase-adminsdk` account it belongs to may already send through Cloud Messaging. It is a password: keep it on the bridge's machine readable only by you (`chmod 600`), never commit it, paste it anywhere or put it in a secret of this repo. One key can serve every bridge, or make one per machine.
6. **Start the bridge with it:** `GM_FCM_KEY_FILE=/path/to/key.json` (on Windows, in the launcher the install script writes). The bridge needs outbound HTTPS to `oauth2.googleapis.com` and `fcm.googleapis.com`. If the file is unreadable or isn't a key, the bridge says so in its log (`Push: Firebase is off: ...`) and runs without Android push. With it, `notify.get` lists an `fcm` delivery.
7. **On the phone**, install an APK built with the file, open the bridge's page and turn on **With the app closed** (Android 13 or newer asks to allow notifications first), then **Send a test**. If the page says *This build of the app has no push compiled in*, the APK was built without `google-services.json`: set step 4 up and take the next build. The bridge's key and the app's file must come from the same Firebase project, or the test fails with Firebase's error.

What the app does with a push: Firebase wakes it with no service of ours running; it connects to every bridge it was turned on for at once, asks for what it hasn't seen and its switches let through (`notices.watch` with `since` and `sub`), shows one notification per thing (a newer one replaces an older one about the same agent or PR), grouped, and hangs up, all within Firebase's ten seconds. If no bridge can be reached it says only that something happened (not while the app is on screen, and not when a bridge answered that there was nothing new: it was already seen in the app). A tap on a PR opens it in the browser; a tap on an agent opens its pane. Firebase rotating the token re-subscribes every bridge by itself.

**Android push without Google (UnifiedPush).** The second way to wake the app, for phones without Google services or people who'd rather not use Firebase. It needs no `google-services.json` and no key in the app; the APK works as built. Two things are needed:

1. **A distributor app on the phone**, such as [ntfy](https://ntfy.sh) or Sunup (see [unifiedpush.org](https://unifiedpush.org/users/distributors/)). It holds the one connection to its push server and hands wake-ups to apps. Install it and finish its own setup first. With none installed, the bridge's page says so, and turning on or switching to it is refused until there is one.
2. **A bridge that offers it.** `notify.get` lists a `unifiedpush` delivery on a grove bridge new enough to have one (bareridge/grove#174; it needs no secrets on the bridge, only outbound HTTPS to the distributor's push server). A stable bridge leaves it off unless it is started with `GM_UNIFIEDPUSH=on`; an edge bridge offers it already. Where the bridge doesn't offer it, the app doesn't draw the Firebase / UnifiedPush choice at all (unless UnifiedPush was already chosen for that bridge, so it can be switched back), and a build without Firebase says the bridge doesn't offer it.

**On the phone**, open the bridge's page, under **Notifications** choose **UnifiedPush** next to *Delivered by* (a build with no Firebase compiled in has only this, with nothing to choose), pick the distributor if several are installed (one is used as it is), turn on **With the app closed** and **Send a test**. The choice is per bridge, so one bridge can use Firebase and another UnifiedPush. Switching withdraws the subscription made the old way and makes it again the new way with the same switches; if the new way can't work (no distributor, none chosen, a bridge that doesn't offer it, no endpoint) it says why and the old way stays.

A UnifiedPush message is only a wake-up, as with Firebase: the app connects to that bridge over the tailnet, asks what it missed and shows it. The distributor can't read more than a count, a kind and the pane to open. If the distributor gives a new endpoint (it was reinstalled, or another was chosen) the app tells that bridge, which replaces the old one; if the distributor is removed the subscription ends. The app keeps no foreground service of its own: the distributor's connection is the one that stays up. Set Grove and **Tailscale** to not optimised for battery as for Firebase, so a woken app can reach the bridge.

An agent waiting on you comes on the **Waiting on you** channel, which pops up; finished agents, PRs and review requests come on **Grove updates**, quietly. Each can be changed in the phone's settings.

**When notifications come late or not at all**, the bridge's page in the app says what the phone is doing about it, with a button to the setting that fixes it: notifications not allowed (Android 13+), switched off for the app or for Waiting on you, battery use Restricted, or battery optimisation on (Doze can then hold a wake-up back while the screen is off). Set both Grove and **Tailscale** to not optimised: a woken app reaches the bridge over the tailnet, so Tailscale has to be awake too. Under the switches, **Last push** says when the last one came, what it showed and roughly how long after the change, which is the way to check delivery on a real phone.

Unlike Web Push, a push through Firebase isn't end-to-end encrypted, so it carries no words: only how many updates, what kind of thing, and the pane a tap opens. The app wakes and asks the bridge for the rest over the tailnet. The bridge keeps the last 50 notices of the last hour for that. Without the key file the bridge works as before, and the native app gets notices while it is connected (`notices.watch`).

The messages a client uses for all this (subscribing, switches, the test, and the `notices` event a client can listen to) are in [the bridge protocol](docs/bridge-protocol.md#notifications).

### Approving a secret (native app, Android 13+)

An agent that needs an API key or password asks the bridge's `secrets` extension ([the bridge's README](https://github.com/bareridge/grove/blob/v1.2.1/bridge/README.md#secrets) has its setup), and the secret is released only when you approve on the phone, with your fingerprint (or screen lock). The app never sees the secret: it signs "approve this request" with a key that needs you every time it signs. **Desktop passkeys:** Settings → Secrets also lists the passkeys registered on a bridge from a desktop browser (to type a secret there instead of on the phone; `grove secret pair-browser` registers one), and removes one after you confirm with your fingerprint (or screen lock). A bridge too old to list them shows nothing new.

1. **Pair once per bridge.** On the bridge's machine run `bun run secrets:pair` (in grove-bridge; the pinned release in `package.json` includes the secrets extension), then in the app open Settings → Secrets, enter the code and tap **Pair this phone**. The phone makes an Ed25519 key in the Android Keystore (it can't leave the phone, and needs strong biometrics or the screen lock for every signature) and registers its public half with the bridge. The Keystore holds Ed25519 keys from Android 13; an older phone says so. A phone that was never paired can't approve, and a new fingerprint added to the phone locks the key for good (pair again).
2. **A request arrives** as a "Waiting on you" notification and as a card at the top of that bridge's Grove page, and on the sheet of its worktree: machine, worktree, agent, the command that asked, the 1Password reference and the agent's reason, with the time left. Pick the scope, **This request** or **This reference for 30 min in this worktree**, then **Approve** (BiometricPrompt) or **Deny** (no fingerprint). An expired request says so and can't be answered.
3. **Settings → Secrets** lists the last requests this phone saw and how they ended (approved, denied, expired, answered elsewhere), kept on the phone only, and **Revoke this phone's key** deletes the key.

#### Typing a secret on the phone

An agent can also ask for a value **you type or paste** (`grove secret run --env NAME -- <command>`), for example from your password manager's app on the same phone. Its card says **Secret needed**, with the variable, the agent's reason and the request's **fingerprint**: send only if it matches the one the agent printed in its terminal. Type or paste into the field (hidden, no suggestions, the keyboard told not to learn from it, the screen kept out of screenshots and recents while it shows; **Show** reveals it) and tap **Send**: the phone asks for your fingerprint (or screen lock), seals the value to that one process's key (X25519, HKDF-SHA256, AES-256-GCM: `grove-input-v1`, in grove-bridge's protocol), signs the request with the same Keystore key as an approval, clears the field and sends **ciphertext only**. The bridge relays it without being able to read it; nothing stores the value, and "Recent requests" shows the variable's name and "sent", never the value. **Deny** needs no fingerprint. It needs a bridge with typed input (grove-bridge `v1.2.0-edge.2` or newer, the pinned release; `secrets.pending` kind `input`); an older bridge only sends 1Password requests. What it does not protect against: a process of the same user on the bridge's machine, which could read the command's environment. The value does pass through the phone's memory as text while you type (a JVM string can't be wiped); it is dropped on Send, Deny or leaving the card, and never saved in the app's state.

**Choose file.** Next to the field (and on the vault's **Add a secret**), **Choose file** opens the system document picker, for a secret that is a file (a `.pem` key, a `.p12`, a service-account JSON). The file is read into memory only, off the main thread, and never more than the limit: a file the picker says is too big is refused before a byte is read. Nothing is copied, cached, logged or put on the clipboard, and the screen shows its name and size, never its contents (**Remove** goes back to typing). What a bridge takes is what it says: with `fileMax` (and for the vault `vaultFileMax`) the file's raw bytes up to that size (grove's bridge says 5 MiB); with only `files: true`, up to 64 KiB; with neither, a UTF-8 text file of at most 4096 bytes is sent exactly as if you had pasted it, and anything else is refused with a message that the bridge needs updating. A big file is sealed in pieces off the main thread, with a progress bar and a **Cancel** that works until the ciphertext is on its way; the phone's copy of the bytes is wiped once it is sent. **Remove**, leaving the card or the request lapsing cancels a send in progress and wipes the bytes (even if the card is gone; the wipe waits for the send to let go of them), and just before sending the bytes are checked against the hash taken when the file was read (a file that changed is not sent). A big file gets time to upload that fits its size, with a bar that only moves while it is sealing (the connection can't say how much of an upload has gone, so uploading shows an indeterminate bar, never a made-up percentage). A send ends one of five ways, the same for a request, the vault and `together`, for files and typed values: **not sent** (it failed or was cancelled before the message was handed over; try again), **may have arrived** (it was handed over and no answer came, by a timeout or a dropped connection: the card says so, offers no second send, and history keeps "may have arrived" even when the request later leaves the list), **sent** (the bridge said ok), or **expired** / **answered elsewhere** (from the bridge or the clock). The request is marked as in flight just before the message is handed over, and a "may have arrived" survives a reconnect (the card offers no second send even if the bridge lists the request again). When a vault operation gets no answer, the message fits the operation: only a store speaks of a value that may have been remembered; a delete says it may have been deleted, and so on. A file the vault can't hold (it takes none, or this one is too big for it) is sent without the **Remember in Grove vault** choice, and the card says so. This phone never takes more than 8 MiB, whatever a bridge says, and a file that is remembered and sent in one message (`together`) at most 5.8 MB, so two sealed files fit the bridge's 16 MiB message. A stored file comes back with the same fingerprint as a reveal of text, held in memory only until you **Save to phone** (through the system's save dialog, so nothing is written until you choose a place and nothing goes on the clipboard) or **Dismiss** (or leave the page); a small text file can also be shown and copied as a value is, while binary data is never previewed. Opening and saving run off the main thread with a **Cancel** that removes any half-written file. When the agent asked for a file (`want: "file"`), the card leads with **Choose a file** and typing comes second; it is a hint, so typed text still goes through.

#### The Grove vault (remember a secret)

A secret you type can be **remembered** in a sealed [OpenBao](https://openbao.org) vault on the bridge's machine, and read back for an agent later, each time only by your approval. It needs a bridge with the vault turned on (`GM_VAULT=on`, grove-bridge `v1.2.0-edge.3` or newer, the pinned release) and this phone paired. A bridge without it shows none of this.

- **Set up** (Settings → **Vault** → **Set up the vault**): the bridge makes the vault's one key and hands it back sealed to a one-time key of this phone. The phone keeps it **wrapped under a Keystore key that needs a fingerprint or face for every use** (strong biometrics only, no screen-lock fallback, no "recently unlocked" window; it is locked for good if the enrolled biometrics change), and shows it **once** to save as the backup: **Copy** (marked sensitive, cleared when you close the dialog) or **Send to 1Password** (the system share sheet). The bridge never keeps the key, and the screen can't be captured while it shows.
- **Remember a secret:** on the **Secret needed** card, **Remember in Grove vault** (off unless you tick it, for that one secret). On Send the phone asks for your fingerprint to open its key, seals the key and the value to the request's one-time key (`grove-vault-v1`: X25519, HKDF-SHA256, AES-256-GCM), signs the request with the same device key as an approval, and the bridge unseals, stores under `grove/<name>` and seals again. If remembering fails, **nothing is sent** to the agent and the card says how to send without it.
- **An agent reads a stored secret:** a card **Stored secret requested** with **Approve** (a fingerprint to open the key, one to sign) and **Deny** (none). Approving unseals the vault for that one read; the value goes to the asking process only.
- **The Vault page** (Settings → **Vault**; with several bridges, pick the machine at the top) is where remembered secrets are seen and kept. Every time it opens it asks for one fingerprint and lists the names (leaving the page forgets them); nothing is unsealed but names. **Tap a name** to read its value (one fingerprint, a `reveal`): it shows masked, with **Show** and **Copy** (the clipboard is marked sensitive and cleared after 60 seconds; if you have switched apps and Android hides the clipboard from this one, it keeps trying every few seconds and clears as soon as it can see the copy is still its own). **Save** with a changed value replaces it, **Delete** forgets it after a confirm, and **Add a secret** takes a name (an environment variable's) and a value; each is one fingerprint. The page can't be captured or shown in recents, and a value is never cached: leaving the page forgets it. A bridge that doesn't say `reveal` in `vault.status` (older than grove-bridge's `reveal`) still lists, adds, replaces and deletes, with a note that viewing needs a newer bridge.
- **If the key is lost** (a new phone, or new fingerprints locked it), the Vault page offers **Restore the key**: paste the backup from 1Password; the vault is asked to list its names with it, so a wrong key keeps nothing. **Remove the key from this phone** deletes only this phone's copy.
- It needs Android 13+ like approving does (an older phone says so). What no test covers: a real Keystore wrap and a real fingerprint. The value passes through the phone's memory as text while you type (as for typed input); the vault key is wiped from byte arrays after each use, though a JVM string made from the backup text can't be.

#### Approving a step (`grove approve`)

An agent can ask for a yes before a risky, hard-to-undo step (booting a test kernel, flashing firmware, changing boot policy) with `grove approve`. Its card says **Approval requested**: what it asks to do as the title, the detail and the agent's reason as the body, and the machine, worktree, agent and time left. **Approve** takes one fingerprint and signs the request; **Deny** needs none. Nothing is released and nothing is remembered per worktree: a yes is for that one step. **Before signing, the phone recomputes the request's `ref` from the text on the card** (`approve:` and the SHA-256 of the `what`, a newline and the `detail`) and refuses to sign if it differs, so the card can't show one thing and approve another; Approve is disabled and the card says why, and Deny still works. A bridge that doesn't send this kind changes nothing. It needs a grove that sends `kind: "approve"` (`v1.2.2-edge.45`, the first edge release with bareridge/grove#73, the pinned one).

#### Registering a browser's passkey (`kind: "pair"`)

A desktop browser can ask to register a passkey without the terminal code: its page offers "Approve on my phone", and a paired phone gets a card, **Register a browser passkey**. It shows the browser and the passkey name, both labelled "as it says" because they are the page's own claims, and the **match code** (`XXXX-XXXX`) in large type inside a bordered box, with "Approve only if your desktop shows this same code". The code is what ties this card to the page you are looking at, so compare it before you approve; if it differs, or you didn't ask for a registration, **Deny**. **Approve** takes one fingerprint and signs the request, **once** only (no worktree or always choice). As for an approval, **the phone recomputes the request's `ref`** from the text on the card before signing, and the card says "Register a browser passkey" **only when the request's whole `what` and `detail` are exactly the registration format** (`register a browser passkey`, then `Browser:`, `Passkey name:` and `Match code: XXXX-XXXX` on three lines, nothing else). The request's `kind` isn't part of what is signed, so a request sent as `pair` with any other text, an extra line or a different operation is shown as the ordinary **Approval requested** card with all of its text, never as a passkey registration. A bridge that doesn't send this kind changes nothing. It needs a grove with bareridge/grove#94 (not yet in a tagged release when this was written, so the pin in `package.json` is unchanged).

#### Keeping the vault's key in a browser (`kind: "vault"`, `op: "enroll"`)

With the vault on, a desktop browser can ask to keep a copy of the vault's key behind one of its passkeys. A paired phone that holds the vault key gets a card, **Keep the vault in a browser**. The page's own text (browser and passkey name) is shown small and labelled as not checked. Apart from it, in large type, is the **match code** (`XXXX-XXXX-XXXX`), which **this phone works out itself from the browser's one-time key** (`recipient`); the bridge sends no code, and nothing in its text is ever used as one. Approve only if your desktop page shows the same code. Approving (a fingerprint) seals the vault's key to that browser key, so only that browser can open it; Deny sends nothing. A request whose key isn't 32 bytes of base64 shows no card.

**Where a request shows.** On the bridge's Grove page, at the top. In the **chat** of the agent that asked, it opens as a sheet over the conversation, once per request, with the same card (Approve, Deny, the typed-value field). Closing the sheet leaves the request waiting and puts a **Secret request** button above the message box that reopens it; when the request is answered, expires or is withdrawn, the sheet closes. A chat is matched by its worktree; an agent outside any worktree gets only the requests that name no worktree and its agent's name. On a **linked group's page** each machine's waiting requests show at the top, marked with that machine's square when there are several, for the machines the chip is showing.

The messages are in [the bridge protocol](docs/bridge-protocol.md) (`secrets.*`, from grove-bridge's Secrets section).

### Prompt links and share links (native app)

**Prompt links.** A link made by a bridge's `share` extension (`bun run share:prompt` on its machine, or `share.prompt.create`) opens the app with a ready-made prompt: `grove-mobile://prompt?...`, or the `https://<bridge>/share/prompt?...` page the bridge serves (Android offers the app for it; turn on "Open supported links" for the app to open it directly). The app doesn't trust the link's text: it asks the bridge it names (one this phone already has) to read it back, and the bridge answers only for a link its own key signed, unchanged and not expired. The draft then shows over whatever is open, with **Open its chat with this draft** when the worktree's agent has a chat (the draft goes in the box, added under anything you had written, and **nothing is sent until you send it**), and **Copy** always. When there is no agent to open, a prompt for a whole repo, or a worktree that isn't on the board, it says so.

**Watch links.** A worktree's sheet has **Share links…** on a bridge that runs the `share` extension. It makes a read-only watch link (15 minutes to 24 hours, optionally for one Tailscale login) and shows its address once, to copy or send: the bridge keeps no copy of the token. It lists the worktree's links with how long each has left and how many are watching, and **Revoke** ends them at once. What a viewer writes waits there with **Approve** (the bridge types it into the agent and presses Enter) and **Deny**. Watch links need a bridge started with `GM_SHARE_WATCH=on`; the sheet says so when they are off.

### Usage across machines (native app)

The **Usage** tab in the bottom bar shows what the agents on every bridge in the list used: the estimated cost, tokens, cache hit rate and responses, today and over **Today**, **7 days** or **30 days**, then **By machine**, **By day**, one card per provider (**Claude**, **OpenCode**, **Antigravity**, …: its total, its models, and for Claude the plan limits, the 5-hour, weekly and spend windows as bars with when each resets), **By repo** and **By worktree**. Tap a worktree there, or **Usage: tokens and cost** on a worktree's sheet, for that worktree alone, on each machine that ran it.

Each bridge answers for its own machine (`usage.summary`, in grove-bridge's [bridge protocol](https://github.com/bareridge/grove/blob/v1.2.1/docs/bridge-protocol.md#usage)) and the app adds the answers up: counts and costs are summed, rows with the same name (a day, agent, model, repo or `<repo>/<folder>`) are one row, and the cache hit rate is worked out from the sums. Plan limits belong to an account, so two machines signed in to the same one (the same windows) show one set of bars naming both. A machine that is offline, too old to report usage (it needs a grove-bridge with `usage.summary`, from the Canopy branch on) or whose read failed is listed under By machine with why, and isn't counted. Costs are estimates at the API's list prices, never a bill: a subscription isn't billed per token. Only agents that record token counts are counted (Claude Code, OpenCode, Antigravity; an older bridge doesn't count Antigravity), each machine lists its 50 busiest worktrees, and plan limits appear once Claude Code's status line has run on that machine (`bun scripts/install-statusline.ts` there, once).

**More than one plan.** Where an agent was used on more than one of grove's `config.json` [accounts](https://github.com/bareridge/grove/blob/edge/README.md#ai-subscription-accounts), its card shows each plan by name under the agent's total (the agent's own sign-in is **Default**), with that plan's cost, tokens and limits; a plan of the same name on several machines is added up. What a machine used without splitting it is listed as **Not split by plan**, and limits no plan accounts for stay under their machine's name. With one plan no account is named; if the bridge sends that plan's limits they are drawn whatever the agent (grove's bridge currently sends plans only for an agent used on several accounts, so a lone Antigravity plan shows no bars). This needs a bridge that sends plans (`byAccount`, [bareridge/grove#239](https://github.com/bareridge/grove/pull/239), on grove's edge branch); an older one looks as before.

### Switch agent and permission mode (native app)

A worktree's sheet has **Switch agent…** (Claude, OpenCode or Codex, and a model if you give one) and **Permission mode…** (ask, edits, auto or full), each after a confirmation, and the worktree's row shows its mode (for example `auto mode`). Both run grove's own `grove switch-agent` and `grove mode`, so grove's refusals (the agent is working, the pack doesn't offer that agent, a restart a platform can't do) come back as it printed them. Nothing is forced.

They appear only on a grove that sends a worktree's `modes` on the board, so a grove without them looks exactly as before. The bridge messages (`switch-agent`, `mode`, and the rows' `modes`) are in grove-bridge `v1.2.0-edge.3` or newer, the pinned release; an older bridge doesn't send `modes`, so these stay hidden.

### Agent switches: the timeline, and handing over (native app)

Where a grove has `grove timeline`, a worktree's sheet shows what moved it between agents and accounts (a line per event, such as `failover: claude -> agy`, with grove's own reason when it gave one, and who has it now), and **Hand over to another agent…** carries its session to another agent, optionally on an account and model, with a handoff note (`grove switch`). The Grove page's **Agent switches** row opens every timeline of every grove, including the Desk's, and hands the Desk, or every session at a usage limit, to another agent (`grove switch --from --to`). When both agents are out of usage the thread says so: switch by hand when one has quota. grove never blocks a switch, and what it refuses or warns about comes back as it printed it, in the banner you can dismiss. Failover itself is off unless the grove owner sets `failover` in `config.json`; the app only shows what happened. The row and the menu item appear only where the bridge answers `switch.get` without an error (`v1.2.4-edge.10` or newer), so an older bridge or grove looks exactly as before. On a [linked group's page](#linked-groups) there is one **Agent switches** row for the machines in view: its sheet has a named section for each machine that answers (only the chosen one with a machine chip picked), and a hand-over goes to the machine whose section you tapped.

### Review a turn's changes (web app)

A pane with an agent has a **Changes** button in its header. It opens what the agent changed in that worktree: **This turn** (against the state when the agent's current turn began, or its last finished turn when idle) or **Branch** (against the merge-base with the worktree's base branch). Each file shows its added and removed lines; tap a file to open its diff, and tap a line to write a **comment** on it. **Send N comments to the agent** types them into the agent as one message (each with its file, line and the code it points at); nothing is sent until you tap it, and comments you haven't sent are dropped when you switch between This turn and Branch or close the sheet. A binary file, or a lock or generated file, shows only its counts; a diff that is too large to send says it was cut.

The bridge works out the diff (`diff.get` and `diff`, from its `diff` extension: grove-bridge's [Turn diffs](https://github.com/bareridge/grove/blob/edge/docs/bridge-protocol.md#turn-diffs), [bareridge/grove#17](https://github.com/bareridge/grove/issues/17)); the app only draws it. The button shows only where the bridge lists `diff` in `bridge.extensions` (not merely `mobile`, which every bridge with notifications lists), so a bridge without it looks exactly as before. The bridge turns it off with `GM_DIFF=off`. This is the web app (and so the Android shell around it); the native Compose screens don't have it yet.

## Android app

### Trying the app on a virtual phone

`bun scripts/android/emu.ts` runs the app on a virtual Android phone (Cuttlefish in rootless podman, on a Linux machine with KVM) that an agent can look at and tap, paired only with a throwaway bridge of made-up data. See [docs/android-emulator.md](docs/android-emulator.md).

### Servers and previews (native app)

**Serve** on a worktree's sheet (its **Preview** page) lists the ports that worktree's processes listen on (`preview.list`: the process's name and script, like `node vite`, never its arguments). Tap one, then **Open here** to see the page in the app's own browser (hot reload works) or **In browser** for the system's. With exactly one server listening, the page opens it straight away. The page is the dev server's own, shown through the bridge's preview listener behind your Tailscale login; one preview at a time per browser, opening another replaces it.

Nothing changes for a machine that hasn't turned it on: the bridge needs `GM_PREVIEW=1` and `tailscale serve --bg --https=8443 http://127.0.0.1:7342` (grove-bridge's [Previews](https://github.com/bareridge/grove/blob/v1.2.1/docs/bridge-protocol.md#previews)); otherwise the page says previews aren't on for that machine. The bridge sends the address when it knows it; if not, the app uses the bridge's host on the preview's https port.

### Send feedback (native app)

**Send feedback** (in Settings, and on an agent's **⋯** sheet) reports a problem or an idea about the app or grove as a **public** GitHub issue, filed with the `gh` login of the machine whose bridge sends it.

- **Pictures that don't show your work.** **Take pictures** turns on screenshot mode: the app goes on as usual, but all text is a placeholder of the same size, so layout problems still show. Only the app's own fixed words (such as *Settings*) stay readable, and terminals, web pages, pictures and avatar letters are covered whole; a screen reader hears the same. A floating button (drag it by its handle) takes up to six pictures, and **Done** ends the mode. Meanwhile the app only looks: anything that sends, starts, removes, saves or changes something is off and says so. A screen that takes a secret can't be pictured. Closing the app ends the mode. Only the app's own windows are in a picture, never the status bar, notifications or keyboard. On Android 8 and 9 a sheet or dialog is left out of the picture.
- **Mark up.** Each picture can be drawn on and have parts covered (solid black), with undo. It is flattened on the phone, so what was covered can't be brought back.
- **The report.** Your text, **The app** or **grove**, problem or idea, and the pictures; **Preview** shows the whole issue as it will be posted, with **Edit** and **Send**. The app adds its version, the bridge's, the Android version and the phone model, and the grove adds its own version and system; no machine, repo, folder or agent names. Your own words are sent as you wrote them (grove masks what looks like a secret).
- **Nothing is lost.** The draft stays on the phone until it is filed. Sending again after a lost connection files it once.

It needs a bridge with the [`feedback` extension](https://github.com/bareridge/grove/blob/edge/docs/bridge-protocol.md#feedback); with an older one the page says grove needs an update, and keeps your report.

### Pairing a phone

The bridge shows its own `https://<machine>.<tailnet>.ts.net` address as a QR code when it starts, and again whenever you run `bun run pair` on its machine. In the native app tap **+**, then **Scan QR**, and point the camera at it: the bridge is added, one scan per machine. The code holds only the address (the one `tailscale serve` gives the machine), never a secret, because who gets in is Tailscale's business: the phone must be on the tailnet, and `GM_ALLOW_USERS` still decides which logins are let in. If `tailscale serve` isn't set up yet, `bun run pair` says to run `tailscale serve --bg 7341`. `GM_PUBLIC_URL` gives the address by hand when `tailscale` can't be asked.

The camera permission is asked when you tap Scan, and nowhere else; refuse it and typing the address still works. In the list, each bridge's **⋮** menu renames it, moves it up or down, or removes it (the bridge keeps running, the phone only forgets it), and its card says in words whether it is reachable or why not: no Tailscale sign-in (401), this login not allowed (403), or not a bridge.

The APK is one app, **Grove**, the native app. The old web shell has no icon any more: **Add a bridge → Open as web app (legacy)** opens a bridge's legacy web app in it, a fallback for a bridge that serves one (`bun run start:web`). Nobody should need it, and it will go. The app is drawn to the web app's design (large titles, filter chips, rounded cards, a floating tab bar and bottom sheets): a list of bridges (add one by scanning its QR code or typing its `https` address, rename, reorder and remove them; each shows whether it is reachable and how many things need you), its [linked groups](#linked-groups) (each opening its bridges' Grove pages as one page), and each bridge's Grove page (what needs you, review requests, worktrees, and every herdr pane by workspace). Tap an agent that has a chat and it opens as a conversation: the transcript with tool calls you can open (any of it selectable with a long-press, every code block and tool output with a **Copy** button, every message with a copy icon), a working indicator, a dialog's choices as buttons, and a box to write in, with photos and files attached from the clip button (**Take a photo**, or choose photos and files), pasted into the box, or sent by the keyboard, each shown as a thumbnail before it goes (`POST /upload`, then `@<path>`; the camera is asked for the first time you take a photo); a file over 25 MB goes in chunks when the bridge offers big uploads, up to its limit (1 GiB by default), see [Big uploads](#big-uploads), and sent with an answer you write to a dialog too; write while the agent is `working` and the prompt is **queued** above the box instead of typed into the running turn, with **Edit** (back into the box) and **Cancel**, and each is sent as soon as the agent is idle or done, one at a time (queued prompts live in the app only: closing or reloading it drops them); **Terminal** switches to its live screen, **Chat** back. Chats work offline: the app saves each conversation you open, so with the bridge out of reach (a train, a lift, flaky Wi-Fi) the Grove page lists **Saved chats** and each opens with its full history, marked as the phone's copy and refreshed when the bridge is back. What you write meanwhile waits under the transcript as **Not sent yet** and is typed into the agent once, in order, when the bridge returns (a prompt the bridge refuses stays there with Retry and Discard). The phone keeps the newest 400 items of a chat, up to 30 chats and about 8 MB, for 14 days. Tap any other pane for its live screen: the terminal as the desktop draws it (fitted to the phone), a key bar that fits without scrolling (Esc, Tab, Ctrl and Alt that stick to the next key, Ctrl+C, Ctrl+D, |, ~, /, Shift+Tab, Enter, arrows, and ⋯ for Home, End, Page Up/Down, Delete, Backspace, Ctrl+Z, Ctrl+L), and two ways to type, remembered per pane: **Direct**, every key straight to the terminal as typed, or **Text**, a normal box with the keyboard's autocorrect and swipe typing, sent on Send with Enter after it or not (the ⏎ toggle), and, when an agent is blocked on a dialog, its choices as buttons, so you can answer it from the phone. A worktree's PR shows as a chip (`#12 ✓`, `#12 approved`, `#12 ✗1`) that opens the PR on GitHub when tapped, and its sheet spells out the checks (passed, failing, pending) and the review state (approved, changes requested, review required) exactly as grove reports them. Tap a worktree to finish it (types `/finish-ticket` into its agent), park, open, stop or remove it, nudge its reviewers, or continue it on another machine ([Continuing work on another machine](#continuing-work-on-another-machine)); the **+** begins a quick change, a ticket, one picked from the tracker or a PR review, in any grove of any bridge in the list (grove first, labelled with its machine once there are two; the app then opens that bridge's page for the result); **Tickets** lists the open tickets of every repo to start one from; **Repos** shows each repo's policy and changes it, and adds a repo. Tap a worktree that is an epic's integration branch for **Epic …: its plan**: its steps, the next one to start and the integration PR, with start, merge, mark done and add a step run through grove, and a refusal grove would lift with `--anyway` offered once. It is drawn only for a grove whose `features` say `epics`. Slow actions stay on screen until grove answers, and grove's refusals are shown as it printed them. It talks to the bridge only through [`docs/bridge-protocol.md`](docs/bridge-protocol.md), over HTTPS only, and needs no permission that asks you anything but the camera (only while you scan a code or take a photo) and notifications; a big upload also holds the normal, silent permissions for a foreground service and a wake lock (see [Big uploads](#big-uploads)). It keeps a connection only while it is on screen. **Settings** (the cog at the top right) holds the phone's own choices: the look (follow the phone, dark or light), which pages sit in the bottom bar (Grove only, Grove and Tickets, or all three), how firmly it buzzes (off, light, medium, strong), which of a bridge's groves the Grove page shows, which notices a new device asks for to begin with, each bridge's build with **Check for updates** (the bridge updates itself; this is `update.check`), and the app's own version. On a tablet or a phone on its side the page keeps a readable width, centred; controls are at least 48dp and status dots carry text for a screen reader. The app itself updates by installing a newer APK from Releases (an edge build, from the edge pre-releases: see [The edge channel](#the-edge-channel)). Bridges serve the API only unless told to serve the web app (`GM_WEB_ROOT`).

The APK is on the repo's [Releases](https://github.com/bareridge/grove-mobile/releases)
page. The repo is private, so sign in to GitHub on the phone to download it.

1. Install the Tailscale app on the phone and connect it to your tailnet.
2. Download `grove-mobile-<version>.apk` from the newest release and open it. Android
   asks you to allow installs from your browser the first time.
3. Open Grove, tap **+**, and scan the bridge's QR code or type the
   `https://<machine>.<tailnet>.ts.net` address that `tailscale serve` printed.

**Open as web app (legacy)**, in the same dialog, opens the typed address in a thin
shell around the bridge's web app instead. It works only on a bridge that serves it
(`bun run start:web`, or `GM_WEB_ROOT`); otherwise it shows the bridge's 404. Links to
other sites open in your browser. If the bridge can't be reached, it goes back to an
address screen and says why.

### Releasing a new APK

In the repo's Actions tab, open **Android release**, choose **Run workflow**, pick the
branch and enter a version like `0.2.1`. It builds the APK, computes a `.sha256` checksum,
tags that commit `v0.2.1` and attaches both files to a new release. Pushing a `v*` tag does
the same. Leave the version empty to only build, and the APK is kept as a workflow artifact.

Published releases (both **Android release** and **Edge release**) require all four release
signing secrets below and fail the build rather than silently falling back to a throwaway
debug key, so every stable and edge APK shares the exact same signature and installs in place
without signature mismatches. Build-only / dry-run runs still allow a debug key when secrets
aren't set. To set up the signing key once, make a keystore and add four repository secrets:

```sh
keytool -genkeypair -v -keystore grove-release.jks -alias grove \
  -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 grove-release.jks   # the value for ANDROID_KEYSTORE_BASE64
```

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | the base64 of the `.jks` file |
| `ANDROID_KEYSTORE_PASSWORD` | the keystore password |
| `ANDROID_KEY_ALIAS` | `grove`, or the alias you chose |
| `ANDROID_KEY_PASSWORD` | the key password |
| `GOOGLE_SERVICES_JSON_BASE64` | optional: `base64 -w0` of your `google-services.json`, so the APK has push ([Android push](#notifications)). Without it the APK builds with push off |

Keep the `.jks` file somewhere safe and out of the repo. Losing it means users
uninstall once to move to a new key.

To build and release from your own machine (Android SDK, Gradle 8.11, Java 17). The
keystore stays outside the repo; its path and passwords come from the environment:

```sh
export GM_KEYSTORE=~/keys/grove-release.jks      # path to the .jks, never inside the repo
export GM_KEYSTORE_PASSWORD=... GM_KEY_ALIAS=grove GM_KEY_PASSWORD=...
export GM_VERSION_NAME=0.2.1 GM_VERSION_CODE=21   # the code must grow with every release
gradle -p android --no-daemon assembleRelease
cp android/app/build/outputs/apk/release/app-release.apk grove-mobile-0.2.1.apk
gh release create v0.2.1 grove-mobile-0.2.1.apk --target main --title "Grove Mobile v0.2.1" --generate-notes
```

Without `GM_KEYSTORE` the release build is signed with the debug key, so it builds
anywhere but a phone must uninstall the app before installing a build signed with a
different key. Check which key an APK has with `apksigner verify --print-certs <apk>`.

### In-app Android updates

The native Android app checks for updates periodically (every 6 hours) and on demand in
**Settings → Updates**, matching its own release channel (stable checks non-prerelease `v*`
tags; edge checks `*-edge.*` pre-releases). When a newer build is available, an unobtrusive
banner appears in-app and **Settings → Updates** offers **Update**, which downloads the APK,
verifies its size and `.sha256` checksum (when published), and opens Android's package
installer via `FileProvider` (guiding you to allow installs from the app the first time).

- **Private repo support:** The app tries GitHub Releases directly first (using an optional
  read-only fine-grained GitHub token in **Settings → Updates**, `Contents: Read-only`), and
  automatically falls back to a connected bridge's `GET /app-release` and
  `GET /app-release/apk` endpoints, which use the bridge machine's existing `gh` login over
  Tailscale.
- **Direct APK download:** Both the web app's Settings menu and the Android app's menu /
  Settings → Updates include a **Download latest APK** link for direct download.

### The edge channel

A change is tried on a real phone before it reaches a stable release. The flow is:

**integration branch → `edge` (testing) → `main` (release)**

- **Get edge.** Every push to the `edge` branch builds the APK (`.github/workflows/edge-release.yml`) and publishes it on the Releases page as a **pre-release**, named like `Grove Mobile 0.4.1-edge.12 (edge)` with the tag `v0.4.1-edge.12`: the patch after the newest stable release, numbered from 1 for each such version (the counter restarts when a stable release moves the base; Android's version code stays on the workflow run number, so updates still install in place). `Latest` stays the stable release. Install the APK from the newest edge pre-release; the next one installs over it. Only the newest five edge pre-releases are kept, older ones (and their tags) are deleted.
- **Beside stable, not instead of it.** An edge build is its own app: id `com.jjrpf.grovemobile.edge`, called **Grove Edge**, with its own bridges, settings and saved chats. So you can keep the stable app for work and try edge next to it, and drop edge by uninstalling it. Settings → Updates says `This app: 0.4.1-edge.12 (edge)`. It is signed with the same release key as stable, so each edge APK updates the last one.
- **Bridges.** A bridge on the `edge` branch (or with `GM_UPDATE_CHANNEL=edge`) updates itself from `origin/edge` instead of `origin/main`, so the web app it serves is edge too. Settings shows each bridge's channel (`bridge a1b2c3d (edge)`, `Up to date (a1b2c3d, edge channel)`). On Windows, `install-bridge-task.ps1 -Channel edge` puts the bridge's run copy on edge, and `-Channel stable` back on main ([Run it at logon on Windows](#run-it-at-logon-on-windows)).
- **Get a change onto edge.** Merge its PR (an integration branch, or a single change) into `edge` instead of `main`. The tests run on PRs into `edge` and on every push to it, as for `main`.
- **Promote.** When edge has been tried on a phone and is good, open a PR from `edge` into `main` and merge it, then release as above (**Android release**, a version like `0.4.1`). A fix that went straight to `main` is merged back into `edge` so edge never falls behind.
- **Build an edge APK yourself:** the same as a release with `GM_CHANNEL=edge` set (`GM_CHANNEL=edge gradle -p android assembleRelease`). With your own `google-services.json` for push, it must list the app `com.jjrpf.grovemobile.edge` too ([Android push](#notifications), step 2), or the build stops and says so.
- **Try the release logic without publishing:** `bun scripts/edge-release.ts version` prints the version an edge run would get, and `bun scripts/edge-release.ts prune --dry-run` lists the edge pre-releases it would delete (with `gh` logged in). In the Actions tab, **Edge release → Run workflow** with "dry run" builds the APK and prints what it would publish.

## Status

| Part | State |
| --- | --- |
| Bridge, inbox, terminal view, key bar, compose | Checked on herdr 0.9.5 over the WebSocket; the page itself not yet seen in a phone-size browser |
| Claude chat view | Checked against a real 50k-line transcript |
| agy chat view | Checked against two real transcripts |
| OpenCode chat view | Checked against sessions OpenCode 2.4 wrote (no model turn yet); not yet seen on a phone |
| Approval cards | Claude's checked on a real permission dialog; agy's not yet tried; OpenCode's show as the screen's last lines (no buttons yet) |
| Terminal view speed | Under check: run `scripts/latency.ts` (below) |
| Android app | Built in GitHub Actions and used on a Pixel 9 Pro (edge builds, #67): bridges over Tailscale, a linked group of two machines, machine squares, agent names and pins, and the in-app update from one edge build to the next |

## Check it on your machine

Work through these in order. Use scratch panes for anything that types or answers
a dialog, not a pane doing real work.

1. **Tests**: `bun test` passes.
2. **herdr**: `herdr --version` is 0.7 or newer. `herdr integration status` shows
   `claude` and `antigravity-cli`. If not, run `herdr integration install claude`
   and `herdr integration install antigravity-cli`, then restart those agents.
3. **Sessions**: `herdr api snapshot | jq '.result.snapshot.panes[] | {pane_id, agent, agent_status, agent_session}'`
   shows an `agent_session` for each Claude and agy pane.
4. **Frame size**: run the observe command under "First check" and confirm the size.
5. **Desktop run**: `bun run dev` (or `GM_ALLOW_LOCAL=1 bun run start:web`), then open http://127.0.0.1:7341 in
   a browser in its phone-size view.
   - The inbox lists your panes, with the same status herdr shows.
   - The terminal view matches the pane, and the key bar and compose type into it.
6. **Claude chat**: open a Claude pane. Messages, thinking and tool rows match the
   session. Make a scratch Claude session ask for permission (for example, a
   command it has no rule for) and check that the card's buttons match the dialog.
   Answer No first.
7. **agy chat**: the same as step 6 for an agy pane. If rows look wrong, compare
   them with the record shapes in its `transcript.jsonl` (`jq -c 'keys' transcript.jsonl | sort | uniq -c`).
8. **Phone**: `GM_ALLOW_USERS=<your Tailscale login> bun start`, then
   `tailscale serve --bg 7341`. Install the APK from Releases, add the bridge, and
   check the same there: the keyboard doesn't cover the compose box and Back
   returns to the list.

When a parser needs fixing, add the real record shape to `test/chat.test.ts` with
the text replaced by made-up content, so private work never lands in the repo.

## Using it

- **Inbox**: panes grouped as Needs you, Done, Working, Idle, then plain terminals.
  It updates live from herdr's events.
- **Chat** (Claude, agy and OpenCode panes): the conversation as messages, with tool calls as
  rows you can open for the command, diff and result. When the agent stops to ask,
  its question shows as a card with one button per choice, plus Esc. Stop sends Esc
  while it's working.
- **Terminal**: the live pane, scaled to your screen. Use A− / A+ to zoom.
- **Key bar**: Esc, Tab, Shift+Tab, arrows, Ctrl+C and Enter, for menus and approvals.
- **Compose**: type a message and press Send. It goes in as text followed by Enter.

### How the chat view finds a conversation

herdr's agent integrations report each pane's session to herdr, and the bridge reads
that session's transcript from disk, read-only:

- **Claude Code**: `~/.claude/projects/<folder>/<session-id>.jsonl` (or under
  `CLAUDE_CONFIG_DIR`). herdr's Claude integration (`herdr integration install claude`)
  gives the exact session. Without it, the bridge falls back to the newest
  transcript for the pane's folder and says so.
- **agy**: `~/.gemini/antigravity-cli/brain/<conversation-id>/.system_generated/logs/transcript.jsonl`
  (or under `ANTIGRAVITY_CLI_ROOT`). Google documents where this file lives but not
  what's in it, so the reader is built from the records people have published and
  shows any step it doesn't recognize as a plain row. It needs herdr's integration,
  which you install with `herdr integration install antigravity-cli`. agy reports its
  conversation only when a prompt is sent, so until then (a pane just started or
  resumed) the bridge shows the folder's newest conversation from agy's prompt
  history (`history.jsonl` beside `brain/`) and says so.
- **OpenCode** (2.x): no transcript file; every session is in one SQLite database,
  `$XDG_DATA_HOME/opencode/opencode.db` (else `~/.local/share/opencode/opencode.db`;
  `opencode debug paths db` prints it). The bridge opens it read-only and polls the
  pane's session (its `session_message` rows, each the API's `Session.Message.Info`
  without id and type, updated in place while it streams; `session_inbox` for messages
  sent but not yet delivered). It needs herdr's integration (`herdr integration install opencode`),
  which reports the `ses_…` id. OpenCode 1.x's JSON storage isn't read. A WSL pane's
  database would be opened from Windows over `\\wsl.localhost`, which SQLite may refuse;
  that case is untested. OpenCode's permission dialog puts its choices on one
  row, picked by colour, which the dialog reader doesn't read yet: it shows as a card
  with the screen's last lines, and you answer it in the terminal view.

Approval cards come from reading the blocked pane's screen, so they work without any
hooks. Your pick is sent as arrow keys and Enter, and the bridge reads the screen
again first so it never answers a dialog that has changed.

## Develop

```sh
bun install           # installs the pinned grove-bridge (v1.2.4) and test tools
bun test              # web client, protocol contract and tooling tests
bun run dev           # local mode with reload
```

The bridge daemon lives in [`bareridge/grove`'s bridge](https://github.com/bareridge/grove/tree/v1.2.4/bridge) (pinned at `v1.2.4` in `package.json`), and the web app loads xterm.js 5.5.0 from jsDelivr.

```
web/
  index.html, app.js, chat.js, diff.js, epic.js, notify.js, style.css, sw.js, manifest.webmanifest
  bridges.js       one WebSocket per bridge: ids made unique, messages merged and routed
android/           Android: the native app (Kotlin, Jetpack Compose, app/) and the legacy web shell (Java, MainActivity)
.github/workflows/
  android-release.yml   builds the APK and publishes it as a release
  test.yml              runs the tests on every PR and push to main
relay/             Cloudflare Worker push relay (docs/push-relay.md)
scripts/
  latency.ts       keystroke-to-frame timing on a real pane
  statusline.ts    Claude Code status line helper (plan limits, context window)
  windows/         Windows logon scheduled task installer
test/
  fake-herdr.ts    stand-in herdr socket and CLI
  fake-herdr-cli.ts  the stand-in observe CLI, compiled with bun build --compile
  fake-relay.ts    stand-in WSL relay for multi-herdr e2e tests
  relay/test/      the push relay's tests (fake Google and KV)
  bridges.test.ts  the app's connection layer against fake bridges
  cdp.test.ts      headless Chromium launcher checks
  edge-release.test.ts  edge release naming and retention checks
  protocol.test.ts checks web/ and live mobile extension against pinned grove-bridge protocol/v1
  e2e/run.ts       browser tests: the real app in headless Chromium over CDP
```

## Tests

GitHub Actions runs these on every pull request and every push to main
(`.github/workflows/test.yml`), and a PR shows the result as a check:

| Runner  | Runs |
|---------|------|
| Linux   | `bun test`, `bun run typecheck`, `bun run e2e` |
| Linux   | Android: `gradle -p android testDebugUnitTest assembleDebug`, and the edge build |
| Windows | `bun test` |

The same, on your machine:

```sh
bun install
bun test              # unit and bridge tests
bun run typecheck     # tsc --noEmit
bun run e2e           # browser tests; set CHROME=/path/to/chrome if it isn't found
```

The browser tests start Chrome with `--password-store=basic`: on a Linux desktop
whose keyring never answers (a locked one, or a session over SSH), Chrome otherwise
waits on it before its first request and every page load hangs. A DevTools call
Chrome doesn't answer fails its check after 30 seconds, and a run that is stopped
(Ctrl+C, a timeout) takes its Chrome with it.

The Android tests need an x86-64 machine (the Android build tools' `aapt2` is
x86-64 only on Linux); on an arm64 one, CI's Android job runs them.

`bun run e2e [dir]` saves screenshots to `dir` (default `test/e2e/shots`), including
one for each failed check. On GitHub, a failed run keeps them as the
`e2e-screenshots` artifact on the run's page.

## Next

What's planned lives in the [open issues](https://github.com/bareridge/grove-mobile/issues).

## Big uploads

A file over 25 MB goes to the bridge in chunks, when the bridge offers it (`bridge.bigUploads` in [the protocol](https://github.com/bareridge/grove/blob/main/docs/bridge-protocol.md#post-uploadbig); `GM_BIG_UPLOAD_MAX`, 1 GiB by default). Attach it as any other file: the chat shows it as a card with how much has gone, how fast, and **Pause**, **Resume** and **Cancel**. Smaller files, and a bridge without the feature, work as before (`POST /upload`, 25 MB, the same message when a file is too large).

- **It goes on without the screen.** While bytes are going out the app runs a foreground service with one notification that shows how far it is; it stops by itself when nothing is being sent. Switching from Wi-Fi to mobile data, a dropped connection or a bridge that restarted only make it wait and carry on from where the bridge has got to (the bridge keeps what arrived).
- **Mobile data asks first.** On a metered connection the upload stops before it starts, or part way through the chunk being sent after a switch, and asks, saying how much is left: **Send on mobile data**. When the phone's default network is unmetered again (Wi-Fi back, and holding for a couple of seconds) it goes on by itself; an upload you paused or cancelled stays that way. With the app in the background Android may hold this until you open it again.
- **A message doesn't wait for a stopped upload.** Only an upload that is being read or sent holds a message back ("Still uploading…"); a paused one, one waiting for you (mobile data, a file to pick again) or for the bridge stays in the list for the next message. A finished one keeps its path, even if the app is killed, until the message that uses it is sent.
- **After the app was killed** the chat shows the upload as stopped, with **Resume**. The file is read again and compared with what was hashed when it was picked: a changed file starts over and says so. If Android no longer lets the app read it, **Pick the file again** takes the same file (a different one is refused, never sent, and the card keeps asking for the right one).
- **Cancel** is shown as cancelled only when the bridge has said so; until then the card says it is waiting for the bridge, and asks again when it is back.
- The file is read in pieces, never whole, and hashed (SHA-256, checked by the bridge at the end). Nothing about a file's content is logged; finished and cancelled uploads are forgotten.
- Permissions this adds, all of the kind Android grants without asking: `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC` (the service, type `dataSync`), `ACCESS_NETWORK_STATE` (whether the connection is mobile data), and `WAKE_LOCK` (held only while sending, six hours at most, so the phone doesn't sleep in the middle of a chunk). Notifications, when allowed, show the progress; without them the upload still runs.

## Inbox (Taildrop)

Files shared to a computer through Tailscale's Taildrop can be received into the bridge's inbox (`GM_INBOX=1` or `"bridge": {"inbox": true}` in grove's `config.json`, off by default) and given to an agent from the native app.

- **Off by default.** A bridge without `"inbox"` in `bridge.extensions` shows nothing new. When turned on, the Grove page (and a linked group's page) shows an **Inbox** row with the file count or status.
- **Plain-word states.** The Inbox screen shows the bridge's state: off (with how to turn it on), waiting, receiving, disk nearly full, Tailscale not running, or another bridge holding the inbox.
- **First-time guide.** A short "How to send a file here" card explains Share → Tailscale → this computer until dismissed.
- **Give it to an agent.** Pick a file to see its size, when it arrived, and which device sent it (when reported), with no preview of its content and nothing logged about it. **Give to an agent** lists running agents first, then other worktrees; choosing one copies the file into that worktree's `.grove/attachments/` (`inbox.assign`) and opens its chat with `@<path> ` ready in the compose box without sending anything by itself.
- **Possibly incomplete files and removal.** A file marked incomplete warns plainly and asks for confirmation before it can be given to an agent. **Remove** asks for confirmation before deleting the inbox copy.
- **Notifications.** Tapping a notice for a received file opens that file directly in Inbox; a summary notice for several opens the Inbox list.
