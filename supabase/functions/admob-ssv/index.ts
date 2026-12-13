// admob-ssv — callback Server-Side Verification dari AdMob (Stage 11C).
//
// - GET tanpa JWT Supabase (verify_jwt = false di config.toml): yang membuktikan keaslian adalah
//   TANDA TANGAN ECDSA AdMob, bukan header Authorization.
// - Tidak ada parameter yang dipercaya sebelum signature diverifikasi atas query string mentah.
// - Setelah signature valid: ad_unit harus ada di ADMOB_ALLOWED_AD_UNITS (mencegah callback bertanda tangan
//   dari ad unit PUBLISHER LAIN dipakai ulang di sini), reward_item/amount harus sesuai konfigurasi,
//   lalu fungsi SQL reward_grant memberi sesi secara atomik & idempoten (transaction_id).
// - Tidak ada signature/token/secret yang dicatat. Log hanya berisi kode hasil.
import { json } from "../_shared/http.ts";
import { ipBucketId, rateHit, serviceClient } from "../_shared/auth.ts";
import {
  normalizeAdUnit,
  parseSignedParams,
  resolveKey,
  splitSignedQuery,
  verifySignature,
} from "../_shared/ssv.ts";

const RATE_WINDOW_SEC = 300;
const RATE_LIMIT_PER_IP = 600; // pagar longgar; callback Google datang dari banyak IP

const TX_RE = /^[A-Za-z0-9_.:-]{1,128}$/;
const CUSTOM_RE = /^[0-9a-f]{64}$/;
const TS_RE = /^[0-9]{10,16}$/;

function envList(name: string): string[] {
  return (Deno.env.get(name) ?? "").split(",").map((s) => s.trim()).filter((s) => s.length > 0);
}

/** Penolakan bisnis atas callback yang tanda tangannya SAH: 200 + ok:false (tidak ada akses yang diberikan). */
function rejected(code: string): Response {
  console.warn("admob-ssv: rejected", code);
  return json({ ok: false, code }, 200);
}

Deno.serve(async (req: Request): Promise<Response> => {
  if (req.method !== "GET") return json({ ok: false, code: "method_not_allowed" }, 405, { Allow: "GET" });
  try {
    const client = serviceClient();

    // Pagar penyalahgunaan (best effort; keaslian dijamin signature, bukan rate limit).
    try {
      const rl = await rateHit(client, `ssv_ip:${await ipBucketId(req)}`, RATE_WINDOW_SEC, RATE_LIMIT_PER_IP);
      if (!rl.allowed) return json({ ok: false, code: "rate_limited" }, 429, { "Retry-After": String(rl.retry_after) });
    } catch { /* abaikan */ }

    // 1) Konfigurasi wajib (gagal-tutup).
    const allowedUnits = envList("ADMOB_ALLOWED_AD_UNITS").map(normalizeAdUnit);
    const expectedItem = Deno.env.get("REWARD_EXPECTED_ITEM") ?? "free_access_30m";
    const expectedAmount = Number(Deno.env.get("REWARD_EXPECTED_AMOUNT") ?? "1");
    if (allowedUnits.length === 0 || !Number.isInteger(expectedAmount) || expectedAmount < 1) {
      console.error("admob-ssv: not configured");
      return json({ ok: false, code: "not_configured" }, 503);
    }
    const tkId = Deno.env.get("SSV_TEST_KEY_ID");
    const tkPem = Deno.env.get("SSV_TEST_PUBLIC_KEY_PEM");
    const testKey = tkId && tkPem ? { keyId: tkId, pem: tkPem } : null; // DEV ONLY

    // 2) Signature atas query string MENTAH.
    const parsed = splitSignedQuery(new URL(req.url).search);
    if (!parsed) return json({ ok: false, code: "invalid_signature" }, 403);

    let key: CryptoKey | null;
    try {
      key = await resolveKey(parsed.keyId, testKey);
    } catch (e) {
      console.error("admob-ssv: key fetch failed", e instanceof Error ? e.message : "unknown");
      return json({ ok: false, code: "keys_unavailable" }, 503);
    }
    if (!key || !(await verifySignature(parsed, key))) {
      return json({ ok: false, code: "invalid_signature" }, 403);
    }

    // 3) Mulai di sini isi query terpercaya (ditandatangani Google).
    const p = parseSignedParams(parsed.signedContent);
    if (!p) return rejected("invalid_params");

    const transactionId = p.get("transaction_id") ?? "";
    const customData = p.get("custom_data") ?? "";
    const adUnit = p.get("ad_unit") ?? "";
    const rewardItem = p.get("reward_item") ?? "";
    const rewardAmount = Number(p.get("reward_amount") ?? "");
    const tsRaw = p.get("timestamp") ?? "";
    const ssvUser = p.get("user_id") ?? "";

    if (!TX_RE.test(transactionId)) return rejected("invalid_transaction_id");
    if (!CUSTOM_RE.test(customData)) return rejected("invalid_custom_data");
    if (!TS_RE.test(tsRaw)) return rejected("invalid_timestamp");
    if (!allowedUnits.includes(normalizeAdUnit(adUnit))) return rejected("ad_unit_not_allowed");
    if (rewardItem !== expectedItem || !Number.isInteger(rewardAmount) || rewardAmount !== expectedAmount) {
      return rejected("reward_mismatch");
    }
    const tsMs = Number(tsRaw) * (tsRaw.length <= 11 ? 1000 : 1); // AdMob: ms; detik ditoleransi
    if (!Number.isFinite(tsMs)) return rejected("invalid_timestamp");

    // 4) Pemberian sesi atomik + idempoten.
    const { data, error } = await client.rpc("reward_grant", {
      p_transaction_id: transactionId,
      p_custom_data: customData,
      p_ssv_user_id: ssvUser.length > 0 ? ssvUser.slice(0, 64) : null,
      p_reward_amount: rewardAmount,
      p_reward_item: rewardItem,
      p_ad_unit: adUnit,
      p_ssv_timestamp: new Date(tsMs).toISOString(),
    });
    if (error || !data || typeof data.ok !== "boolean") {
      console.error("admob-ssv: rpc failed", error?.code ?? "unknown");
      return json({ ok: false, code: "server_error" }, 500); // transien -> AdMob boleh mengulang
    }
    if (!data.ok) return rejected(String(data.code ?? "rejected"));

    console.info("admob-ssv: accepted", data.code);
    return json({ ok: true, code: data.code }, 200);
  } catch (e) {
    console.error("admob-ssv: error", e instanceof Error ? e.message : "unknown");
    return json({ ok: false, code: "server_error" }, 500);
  }
});
