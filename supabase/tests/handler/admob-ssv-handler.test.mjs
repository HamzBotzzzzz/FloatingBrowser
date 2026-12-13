import test from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync, sign } from "node:crypto";
process.env.SUPABASE_URL = "http://x"; process.env.SUPABASE_SERVICE_ROLE_KEY = "k";
process.env.ADMOB_ALLOWED_AD_UNITS = "ca-app-pub-111~222/1234567890";
const kp = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
process.env.SSV_TEST_KEY_ID = "99999999";
process.env.SSV_TEST_PUBLIC_KEY_PEM = kp.publicKey.export({ type: "spki", format: "pem" }).toString();
globalThis.Deno = { env: { get: (k) => process.env[k] }, serve: (h) => { globalThis.H = h; } };
const stub = await import("./stub-supabase.mjs");
await import("./functions/admob-ssv/index.ts");
const b64u = (b) => b.toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const CD = "ab".repeat(32);
function url(over = {}, keyId = "99999999", priv = kp.privateKey) {
  const p = { ad_network: "1", ad_unit: "1234567890", custom_data: CD, reward_amount: "1", reward_item: "free_access_30m",
    timestamp: String(Date.now()), transaction_id: "T" + Math.random().toString(36).slice(2), ...over };
  const content = Object.entries(p).map(([k, v]) => `${k}=${encodeURIComponent(v)}`).join("&");
  return `https://f.example/admob-ssv?${content}&signature=${b64u(sign("sha256", Buffer.from(content), priv))}&key_id=${keyId}`;
}
const call = async (u, method = "GET") => { const r = await globalThis.H(new Request(u, { method })); return [r.status, await r.json()]; };
const grants = () => stub.calls.filter(([n]) => n === "reward_grant").length;

test("callback valid -> reward_grant dipanggil, 200 ok", async () => {
  stub.set({ ok: true, code: "granted" });
  const before = grants();
  const [s, b] = await call(url());
  assert.equal(s, 200); assert.equal(b.ok, true); assert.equal(grants(), before + 1);
});
test("signature salah / key lain -> 403, TIDAK memanggil reward_grant", async () => {
  const before = grants();
  const other = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  assert.equal((await call(url({}, "99999999", other.privateKey)))[0], 403);
  const realFetch = globalThis.fetch;
  globalThis.fetch = async () => new Response(JSON.stringify({ keys: [{ keyId: 777, pem: process.env.SSV_TEST_PUBLIC_KEY_PEM }] }), { status: 200 });
  assert.equal((await call(url({}, "12345")))[0], 403); // key_id tak dikenal di daftar Google
  globalThis.fetch = realFetch;
  assert.equal(grants(), before);
});
test("parameter dimodifikasi setelah ditandatangani -> 403", async () => {
  const before = grants();
  const [s] = await call(url().replace("reward_amount=1", "reward_amount=5"));
  assert.equal(s, 403); assert.equal(grants(), before);
});
test("ad_unit publisher lain (signature sah) -> ditolak, tanpa grant", async () => {
  const before = grants();
  const [s, b] = await call(url({ ad_unit: "999" }));
  assert.equal(s, 200); assert.equal(b.ok, false); assert.equal(b.code, "ad_unit_not_allowed"); assert.equal(grants(), before);
});
test("reward_item / reward_amount salah -> ditolak", async () => {
  const before = grants();
  assert.equal((await call(url({ reward_item: "coins" })))[1].code, "reward_mismatch");
  assert.equal((await call(url({ reward_amount: "10" })))[1].code, "reward_mismatch");
  assert.equal(grants(), before);
});
test("custom_data / transaction_id format salah -> ditolak", async () => {
  const before = grants();
  assert.equal((await call(url({ custom_data: "xyz" })))[1].code, "invalid_custom_data");
  assert.equal((await call(url({ transaction_id: "a b" })))[1].code, "invalid_transaction_id");
  assert.equal(grants(), before);
});
test("duplikat dari SQL -> 200 ok:true code duplicate", async () => {
  stub.set({ ok: true, code: "duplicate" });
  const [s, b] = await call(url());
  assert.equal(s, 200); assert.equal(b.code, "duplicate");
});
test("penolakan bisnis dari SQL -> 200 ok:false", async () => {
  stub.set({ ok: false, code: "attempt_expired" });
  const [s, b] = await call(url());
  assert.equal(s, 200); assert.equal(b.ok, false); assert.equal(b.code, "attempt_expired");
});
test("metode POST ditolak; query kosong -> 403", async () => {
  assert.equal((await call(url(), "POST"))[0], 405);
  assert.equal((await call("https://f.example/admob-ssv"))[0], 403);
});
test("tanpa ADMOB_ALLOWED_AD_UNITS -> 503 (gagal-tutup)", async () => {
  const keep = process.env.ADMOB_ALLOWED_AD_UNITS; delete process.env.ADMOB_ALLOWED_AD_UNITS;
  const before = grants();
  assert.equal((await call(url()))[0], 503); assert.equal(grants(), before);
  process.env.ADMOB_ALLOWED_AD_UNITS = keep;
});
