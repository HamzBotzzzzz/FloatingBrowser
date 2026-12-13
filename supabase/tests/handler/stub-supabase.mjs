export const calls = [];
export let grantResult = { ok: true, code: "granted" };
export const set = (r) => { grantResult = r; };
export function createClient() {
  return { rpc: async (name, args) => { calls.push([name, args]);
    if (name === "rate_limit_hit") return { data: { allowed: true, hits: 1, retry_after: 1 }, error: null };
    if (name === "reward_grant") return { data: grantResult, error: null };
    return { data: null, error: { code: "x" } }; } };
}
export const SupabaseClient = class {};
