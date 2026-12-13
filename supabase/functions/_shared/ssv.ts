// Verifikasi tanda tangan AdMob Server-Side Verification (Stage 11C).
// Hanya memakai Web Crypto standar (jalan di Deno/Edge Function maupun Node untuk pengujian).
//
// Spesifikasi (dokumentasi resmi Google "Validate server-side verification (SSV) callbacks"):
//  - Callback = GET dengan query string; `signature` dan `key_id` SELALU dua parameter terakhir.
//  - Konten yang ditandatangani = query string mentah (belum di-decode, urutan asli) dari awal
//    SAMPAI sebelum "&signature=".
//  - signature = ECDSA P-256 + SHA-256, format DER (ASN.1), di-encode base64 web-safe tanpa padding.
//  - Kunci publik: https://www.gstatic.com/admob/reward/verifier-keys.json ({"keys":[{keyId, pem, base64}]}).
//
// Tidak ada fungsi di sini yang mencatat signature, token, atau secret.

export const ADMOB_KEYS_URL = "https://www.gstatic.com/admob/reward/verifier-keys.json";

export type ParsedCallback = {
  signedContent: string;
  signature: string; // base64 web-safe, apa adanya
  keyId: string;
};

const TAIL_RE = /^(.*)&signature=([A-Za-z0-9_-]{20,200})&key_id=([0-9]{1,20})$/s;

/** Pisahkan query string mentah menjadi konten bertanda tangan + signature + key_id. null bila bentuknya salah. */
export function splitSignedQuery(rawQuery: string): ParsedCallback | null {
  const q = rawQuery.startsWith("?") ? rawQuery.slice(1) : rawQuery;
  if (q.length === 0 || q.length > 4096) return null;
  const m = TAIL_RE.exec(q);
  if (!m || m[1].length === 0) return null;
  return { signedContent: m[1], signature: m[2], keyId: m[3] };
}

/** Parameter dari konten yang TELAH diverifikasi. Parameter ganda ditolak (kembali null). */
export function parseSignedParams(signedContent: string): Map<string, string> | null {
  const out = new Map<string, string>();
  for (const part of signedContent.split("&")) {
    if (part.length === 0) continue;
    const eq = part.indexOf("=");
    const rawK = eq < 0 ? part : part.slice(0, eq);
    const rawV = eq < 0 ? "" : part.slice(eq + 1);
    let k: string, v: string;
    try {
      k = decodeURIComponent(rawK.replace(/\+/g, " "));
      v = decodeURIComponent(rawV.replace(/\+/g, " "));
    } catch {
      return null;
    }
    if (out.has(k)) return null;
    out.set(k, v);
  }
  return out;
}

function b64urlToBytes(s: string): Uint8Array {
  const b64 = s.replace(/-/g, "+").replace(/_/g, "/");
  const padded = b64 + "=".repeat((4 - (b64.length % 4)) % 4);
  const bin = atob(padded);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

/** ECDSA DER (SEQUENCE{INTEGER r, INTEGER s}) -> IEEE P1363 (r||s, 32+32 byte) yang diminta Web Crypto. */
export function derToP1363(der: Uint8Array, size = 32): Uint8Array | null {
  let i = 0;
  if (der[i++] !== 0x30) return null;
  let len = der[i++];
  if (len === undefined) return null;
  if (len & 0x80) {
    const n = len & 0x7f;
    if (n < 1 || n > 2) return null;
    len = 0;
    for (let k = 0; k < n; k++) len = (len << 8) | der[i++];
  }
  if (i + len !== der.length) return null;

  const readInt = (): Uint8Array | null => {
    if (der[i++] !== 0x02) return null;
    const l = der[i++];
    if (l === undefined || l === 0 || l > 33 || i + l > der.length) return null;
    let v = der.slice(i, i + l);
    i += l;
    while (v.length > 1 && v[0] === 0) v = v.slice(1); // buang nol pembuka
    return v.length <= size ? v : null;
  };

  const r = readInt();
  const s = r ? readInt() : null;
  if (!r || !s || i !== der.length) return null;

  const out = new Uint8Array(size * 2);
  out.set(r, size - r.length);
  out.set(s, size * 2 - s.length);
  return out;
}

function pemToSpki(pem: string): Uint8Array {
  const body = pem.replace(/-----BEGIN [A-Z ]+-----/g, "").replace(/-----END [A-Z ]+-----/g, "").replace(/\s+/g, "");
  const bin = atob(body);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

export async function importPublicKey(pem: string): Promise<CryptoKey> {
  return await crypto.subtle.importKey(
    "spki",
    pemToSpki(pem) as BufferSource,
    { name: "ECDSA", namedCurve: "P-256" },
    false,
    ["verify"],
  );
}

/** Verifikasi kriptografis. false untuk SEMUA bentuk kegagalan (format, kunci, tanda tangan). */
export async function verifySignature(parsed: ParsedCallback, key: CryptoKey): Promise<boolean> {
  try {
    const sig = derToP1363(b64urlToBytes(parsed.signature));
    if (!sig) return false;
    return await crypto.subtle.verify(
      { name: "ECDSA", hash: "SHA-256" },
      key,
      sig as BufferSource,
      new TextEncoder().encode(parsed.signedContent) as BufferSource,
    );
  } catch {
    return false;
  }
}

// ---------------------------------------------------------------------
// Cache kunci publik AdMob
// ---------------------------------------------------------------------
type KeyCache = { keys: Map<string, CryptoKey>; fetchedAt: number };
let cache: KeyCache | null = null;
let lastRefetchAttempt = 0;

const CACHE_TTL_MS = 24 * 60 * 60 * 1000;
const REFETCH_COOLDOWN_MS = 60 * 1000; // key_id acak dari penyerang tidak memicu fetch beruntun

async function fetchAdmobKeys(fetchImpl: typeof fetch): Promise<Map<string, CryptoKey>> {
  const res = await fetchImpl(ADMOB_KEYS_URL, { headers: { Accept: "application/json" } });
  if (!res.ok) throw new Error("admob_keys_fetch_failed");
  const data = await res.json();
  if (!data || !Array.isArray(data.keys)) throw new Error("admob_keys_malformed");
  const map = new Map<string, CryptoKey>();
  for (const k of data.keys) {
    if (k && (typeof k.keyId === "number" || typeof k.keyId === "string") && typeof k.pem === "string") {
      try {
        map.set(String(k.keyId), await importPublicKey(k.pem));
      } catch { /* lewati kunci rusak */ }
    }
  }
  if (map.size === 0) throw new Error("admob_keys_empty");
  return map;
}

export type TestKey = { keyId: string; pem: string };

/**
 * Cari kunci untuk key_id.
 *  - Kunci uji (HANYA bila dikonfigurasi lewat secret SSV_TEST_*; khusus development) dicek lebih dulu.
 *  - Selain itu kunci publik resmi AdMob (di-cache, di-refresh bila key_id belum dikenal).
 * Melempar "admob_keys_*" bila kunci AdMob tidak dapat diambil (-> 503, AdMob akan mencoba lagi).
 * Mengembalikan null bila key_id memang tidak dikenal.
 */
export async function resolveKey(
  keyId: string,
  testKey: TestKey | null,
  fetchImpl: typeof fetch = fetch,
  now: number = Date.now(),
): Promise<CryptoKey | null> {
  if (testKey && testKey.keyId === keyId) return await importPublicKey(testKey.pem);

  const fresh = cache && now - cache.fetchedAt < CACHE_TTL_MS;
  if (fresh && cache!.keys.has(keyId)) return cache!.keys.get(keyId)!;

  const canRefetch = !cache || !fresh || now - lastRefetchAttempt >= REFETCH_COOLDOWN_MS;
  if (canRefetch) {
    lastRefetchAttempt = now;
    const keys = await fetchAdmobKeys(fetchImpl);
    cache = { keys, fetchedAt: now };
  }
  return cache?.keys.get(keyId) ?? null;
}

/** Hanya untuk pengujian. */
export function _resetKeyCacheForTests(): void {
  cache = null;
  lastRefetchAttempt = 0;
}

/** "ca-app-pub-123~456/789" atau "789" -> "789". Dipakai membandingkan ad_unit callback dengan konfigurasi. */
export function normalizeAdUnit(v: string): string {
  const t = v.trim();
  const slash = t.lastIndexOf("/");
  return slash >= 0 ? t.slice(slash + 1) : t;
}
