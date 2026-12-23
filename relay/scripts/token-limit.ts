// Set, show or remove a per-token rate-limit override in the relay's KV namespace, through wrangler.
//   bun relay/scripts/token-limit.ts set <token|--hash H> unlimited|<per-window count>
//   bun relay/scripts/token-limit.ts get <token|--hash H>
//   bun relay/scripts/token-limit.ts remove <token|--hash H>
//   bun relay/scripts/token-limit.ts list
// Only a SHA-256 of the token is stored. Pass the token itself, or its hash with --hash (the relay
// never logs a token, so a hash is how you refer to one afterwards).
import { execFileSync } from "node:child_process";
import { parseOverride, tokenHash } from "../src/limit";

const BINDING = "RATE_LIMITS";

/** The wrangler arguments for one command, so the tests can check them without running wrangler. */
export function plan(cmd: string, hash: string | null, value?: string): string[] {
  const kv = ["kv", "key"];
  const tail = ["--binding", BINDING, "--remote"];
  if (cmd === "list") return [...kv, "list", "--prefix", "limit:", ...tail];
  if (!hash) throw new Error("a token or --hash is required");
  const key = `limit:${hash}`;
  if (cmd === "get") return [...kv, "get", key, ...tail];
  if (cmd === "remove") return [...kv, "delete", key, ...tail];
  if (cmd === "set") {
    if (parseOverride(value ?? null) === null) throw new Error('the limit is "unlimited" or a whole number of pushes per window (0 blocks the token)');
    return [...kv, "put", key, String(value).trim().toLowerCase(), ...tail];
  }
  throw new Error(`unknown command ${cmd}`);
}

async function main(argv: string[]) {
  const [cmd, who, ...rest] = argv;
  let hash: string | null = null;
  let value: string | undefined;
  if (cmd === "list") hash = null;
  else if (who === "--hash") [hash, value] = [rest[0] ?? null, rest[1]];
  else if (who) [hash, value] = [await tokenHash(who), rest[0]];
  if (hash !== null && !/^[0-9a-f]{64}$/.test(hash)) throw new Error("--hash takes the 64 hex digits of a token's SHA-256");
  const args = plan(cmd ?? "", hash, value);
  if (cmd !== "list") console.error(`token ${hash}`);
  execFileSync("bunx", ["wrangler", ...args], { stdio: "inherit", cwd: new URL("..", import.meta.url).pathname });
}

if (import.meta.main) main(process.argv.slice(2)).catch((e) => (console.error(String(e.message ?? e)), process.exit(1)));
