# Bridge Protocol v1

The Bridge Protocol v1 specification, JSON Schema, and fixtures live with the bridge in [`bareridge/grove`](https://github.com/bareridge/grove), shared between `grove-mobile` and the Grove TUI interconnect.

`grove-mobile` is currently pinned to **`grove-bridge` `v1.2.4-edge.10`** in [`package.json`](../package.json).

- **Specification**: [`docs/bridge-protocol.md` at `v1.2.4-edge.10`](https://github.com/bareridge/grove/blob/v1.2.4-edge.10/docs/bridge-protocol.md) (also installed locally at `node_modules/grove-bridge/docs/bridge-protocol.md` after `bun install`)
- **JSON Schema & fixtures**: [`protocol/v1/` at `v1.2.4-edge.10`](https://github.com/bareridge/grove/tree/v1.2.4-edge.10/protocol/v1) (`node_modules/grove-bridge/protocol/v1/`)

## Making protocol changes

1. Make the bridge, protocol doc, schema, and fixture changes in `bareridge/grove` and release grove (a merge into its `edge` publishes `vX.Y.Z-edge.N`).
2. Bump the `grove-bridge` tag in `package.json`, update the version noted here and in `README.md`, and run `bun install`, `bun test`, `bun run typecheck`, and `bun run e2e`.

`test/protocol.test.ts` checks `grove-mobile`'s web client and live compatibility against the pinned `grove-bridge` schema and fixtures.
