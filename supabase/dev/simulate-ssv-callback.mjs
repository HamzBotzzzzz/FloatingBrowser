#!/usr/bin/env node
// Simulasi callback SSV AdMob untuk DEVELOPMENT (Stage 11C).
//
// Test ad unit Google tidak mengirim callback ke server Anda, jadi alur SSV diuji dengan callback yang
// ditandatangani kunci uji lokal. Edge Function admob-ssv HANYA menerima kunci uji bila secret
// SSV_TEST_KEY_ID + SSV_TEST_PUBLIC_KEY_PEM di-set — pasang di project DEV saja, JANGAN di produksi.
//
// Pemakaian:
//   node dev/simulate-ssv-callback.mjs keygen
//       -> membuat dev/.ssv-test-key.pem (privat, di-.gitignore) dan mencetak nilai secret yang harus di-set.
//   node dev/simulate-ssv-callback.mjs send --custom-data <64hex> [--base-url https://<ref>.supabase.co/functions/v1/admob-ssv]
//        [--transaction-id X] [--ad-unit 1234567890] [--amount 1] [--item free_access_30m]
//        [--user-id <guest uuid>] [--timestamp <ms>] [--tamper] [--print-only]
//       --tamper     : ubah reward_amount SETELAH ditandatangani (harus ditolak 403)
//       --print-only : hanya cetak URL, tidak memanggil
import { createPrivateKey, createPublicKey, generateKeyPairSync, randomBytes, sign } from "node:crypto";
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const KEY_FILE = join(dirname(fileURLToPath(import.meta.url)), ".ssv-test-key.pem");
const TEST_KEY_ID = "99999999";
const [cmd, ...rest] = process.argv.slice(2);
const opt = (name, def) => { const i = rest.indexOf(`--${name}`); return i >= 0 ? rest[i + 1] : def; };
const flag = (name) => rest.includes(`--${name}`);

if (cmd === "keygen") {
  if (existsSync(KEY_FILE)) { console.error(`Sudah ada: ${KEY_FILE} (hapus bila ingin membuat ulang)`); }
  else {
    const { privateKey } = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
    writeFileSync(KEY_FILE, privateKey.export({ type: "pkcs8", format: "pem" }), { mode: 0o600 });
  }
  const pub = createPublicKey(createPrivateKey(readFileSync(KEY_FILE))).export({ type: "spki", format: "pem" }).toString();
  console.log(`Set di project DEV:\n  supabase secrets set SSV_TEST_KEY_ID=${TEST_KEY_ID}\n  supabase secrets set SSV_TEST_PUBLIC_KEY_PEM="${pub.trim()}"`);
  process.exit(0);
}

if (cmd === "send") {
  const customData = opt("custom-data");
  if (!/^[0-9a-f]{64}$/.test(customData ?? "")) { console.error("--custom-data (64 hex) wajib"); process.exit(2); }
  const priv = createPrivateKey(readFileSync(KEY_FILE));
  const base = opt("base-url", "http://127.0.0.1:54321/functions/v1/admob-ssv");
  const enc = encodeURIComponent;
  const params = [
    ["ad_network", "5450213213286189855"],
    ["ad_unit", opt("ad-unit", "1234567890")],
    ["custom_data", customData],
    ["reward_amount", opt("amount", "1")],
    ["reward_item", opt("item", "free_access_30m")],
    ["timestamp", opt("timestamp", String(Date.now()))],
    ["transaction_id", opt("transaction-id", randomBytes(16).toString("hex"))],
  ];
  if (opt("user-id")) params.push(["user_id", opt("user-id")]);
  const content = params.map(([k, v]) => `${k}=${enc(v)}`).join("&");
  const sig = sign("sha256", Buffer.from(content), priv).toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  let url = `${base}?${content}&signature=${sig}&key_id=${TEST_KEY_ID}`;
  if (flag("tamper")) url = url.replace(/reward_amount=\d+/, "reward_amount=99");
  if (flag("print-only")) { console.log(url); process.exit(0); }
  const res = await fetch(url);
  console.log(res.status, await res.text());
  process.exit(0);
}

console.error("Perintah: keygen | send  (lihat komentar di atas file)");
process.exit(2);
