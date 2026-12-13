// Uji unit verifikasi SSV. Jalankan:  node --experimental-strip-types --test supabase/tests/ssv.test.mjs
// Menandatangani dengan kunci ECDSA P-256 lokal (format DER + base64 web-safe, SAMA dengan AdMob).
// Ini menguji LOGIKA verifikasi kita; BUKAN uji terhadap kunci/callback asli Google.
import test from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync, sign } from "node:crypto";
import {
  _resetKeyCacheForTests, derToP1363, importPublicKey, normalizeAdUnit,
  parseSignedParams, resolveKey, splitSignedQuery, verifySignature,
} from "../functions/_shared/ssv.ts";

const { publicKey, privateKey } = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
const pem = publicKey.export({ type: "spki", format: "pem" }).toString();
const other = generateKeyPairSync("ec", { namedCurve: "prime256v1" });

const b64url = (b) => Buffer.from(b).toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
function signedQuery(content, priv = privateKey, keyId = "4444") {
  const sig = sign("sha256", Buffer.from(content), priv); // DER
  return `${content}&signature=${b64url(sig)}&key_id=${keyId}`;
}
const CONTENT = "ad_network=5450213213286189855&ad_unit=1234567890&custom_data=" + "a".repeat(64) +
  "&reward_amount=1&reward_item=free_access_30m&timestamp=1765600000000&transaction_id=ABC123&user_id=u-1";

test("signature valid diterima", async () => {
  const p = splitSignedQuery("?" + signedQuery(CONTENT));
  assert.ok(p);
  assert.equal(p.signedContent, CONTENT);
  assert.equal(await verifySignature(p, await importPublicKey(pem)), true);
});

test("parameter diubah setelah ditandatangani ditolak", async () => {
  const q = signedQuery(CONTENT).replace("reward_amount=1", "reward_amount=9");
  const p = splitSignedQuery(q);
  assert.equal(await verifySignature(p, await importPublicKey(pem)), false);
});

test("custom_data diganti ditolak", async () => {
  const q = signedQuery(CONTENT).replace("a".repeat(64), "b".repeat(64));
  assert.equal(await verifySignature(splitSignedQuery(q), await importPublicKey(pem)), false);
});

test("kunci berbeda ditolak", async () => {
  const p = splitSignedQuery(signedQuery(CONTENT, other.privateKey));
  assert.equal(await verifySignature(p, await importPublicKey(pem)), false);
});

test("signature rusak / bukan DER ditolak tanpa melempar", async () => {
  const key = await importPublicKey(pem);
  const bad = splitSignedQuery(`${CONTENT}&signature=${"A".repeat(40)}&key_id=4444`);
  assert.equal(await verifySignature(bad, key), false);
});

test("signature/key_id harus dua parameter terakhir", () => {
  const good = signedQuery(CONTENT);
  assert.equal(splitSignedQuery(good + "&extra=1"), null);
  assert.equal(splitSignedQuery(CONTENT), null);
  assert.equal(splitSignedQuery(""), null);
  assert.equal(splitSignedQuery("&signature=" + "A".repeat(30) + "&key_id=1"), null); // konten kosong
  assert.equal(splitSignedQuery(good.replace("&key_id=4444", "&key_id=abc")), null);
});

test("parseSignedParams: decode, tolak duplikat", () => {
  const m = parseSignedParams("a=1&b=x%20y&c=");
  assert.equal(m.get("b"), "x y");
  assert.equal(m.get("c"), "");
  assert.equal(parseSignedParams("a=1&a=2"), null);
  assert.equal(parseSignedParams("a=%E0%A4%A"), null);
});

test("derToP1363: panjang bervariasi (r/s pendek, nol pembuka)", () => {
  for (let i = 0; i < 200; i++) {
    const der = sign("sha256", Buffer.from("x" + i), privateKey);
    const raw = derToP1363(new Uint8Array(der));
    assert.equal(raw.length, 64);
  }
  assert.equal(derToP1363(new Uint8Array([1, 2, 3])), null);
});

test("normalizeAdUnit", () => {
  assert.equal(normalizeAdUnit("ca-app-pub-1234~5678/9999"), "9999");
  assert.equal(normalizeAdUnit(" 9999 "), "9999");
});

test("resolveKey: cache, refetch terbatas, kunci uji", async () => {
  _resetKeyCacheForTests();
  let calls = 0;
  const fakeFetch = async () => {
    calls++;
    return new Response(JSON.stringify({ keys: [{ keyId: 4444, pem, base64: "" }] }), { status: 200 });
  };
  const t0 = 1_000_000;
  assert.ok(await resolveKey("4444", null, fakeFetch, t0));
  assert.ok(await resolveKey("4444", null, fakeFetch, t0 + 1000));
  assert.equal(calls, 1); // cache dipakai
  assert.equal(await resolveKey("9999", null, fakeFetch, t0 + 2000), null); // key_id tak dikenal, cooldown
  assert.equal(calls, 1);
  assert.equal(await resolveKey("9999", null, fakeFetch, t0 + 70_000), null);
  assert.equal(calls, 2); // setelah cooldown boleh refetch
  assert.ok(await resolveKey("77", { keyId: "77", pem }, fakeFetch, t0)); // kunci uji tak memanggil jaringan
  assert.equal(calls, 2);
  const failing = async () => new Response("x", { status: 500 });
  _resetKeyCacheForTests();
  await assert.rejects(() => resolveKey("4444", null, failing, t0));
});
