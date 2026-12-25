# CLAUDE.md — grove-mobile

A phone app for herdr sessions and grove: `web/` (the app), `android/` (a shell around it), consuming the Grove Bridge daemon (in [`bareridge/grove`'s bridge](https://github.com/bareridge/grove/tree/v1.2.4-edge.10/bridge)) (pinned in `package.json`). The README says how to run it; `docs/how-we-work.md` says why it's shaped this way and how we work on it. Read both before a change.

## Principles
- **grove decides, the app draws.** Workflow rules live in grove and reach the bridge as `grove ... --json`; actions run `grove` commands, whose checks and refusals are shown as they are. Never re-derive a grove rule in the bridge or the app. A feature that needs workflow data grove doesn't give yet needs a grove change first.
- **The JSON is a contract.** Read the fields you know, ignore the rest, never assume a field a grove might not send. Features light up only where a grove supports them.
- **Generic.** No company names, ticket keys, people or real data in code, tests, fixtures, commits or PRs. Personal values (logins, paths, machine addresses) are settings or install parameters, never defaults; defaults stay generic.

## Working here
- Small PRs into `main`. Tests: `bun test`, `bun run typecheck`, `bun run e2e` (CI runs them on every PR; keep them green). A fix comes with a test.
- To see the native app run (a screen only CI compiles, a PR's change, a bug), use the virtual phone: `bun scripts/android/emu.ts` (`up --bridge`, `install --pr <n>`, `screen`, `tap`, `down`). Read `docs/android-emulator.md` first. The phone has no network (proved on every `up`) and pairs only with its own throwaway bridge, keeps to its own adb port, and shuts down when idle; one phone at a time, so if another agent holds it, wait. Run `down` when you finish.
- Test data is made up, in the real shape (`test/*-fixture.ts`).
- Docs change in the same PR as the code they describe: the README for how to run and use it, `docs/how-we-work.md` for decisions and direction.
- Protocol and bridge changes are made in `bareridge/grove` (its `bridge/`, `protocol/` and `docs/bridge-protocol.md`), released with grove itself (`vX.Y.Z`, or `vX.Y.Z-edge.N` on the edge channel); this repo bumps the pinned tag in `package.json` (`test/protocol.test.ts` checks the web client against the pinned `grove-bridge` schema and fixtures).
- PR descriptions explain the why for a reader learning from them.
