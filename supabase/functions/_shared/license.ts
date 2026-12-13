// Kripto & format lisensi (Stage 11B).

export const PLANS = ["30_days", "90_days", "365_days", "lifetime"] as const;
export type Plan = (typeof PLANS)[number];

export function isPlan(v: unknown): v is Plan {
  return typeof v === "string" && (PLANS as readonly string[]).includes(v);
}

// Crockford Base32: tanpa I, L, O, U. 32 simbol => 256 % 32 == 0, jadi tanpa modulo-bias.
const ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
const KEY_PREFIX = "FBP";
const KEY_BODY_LEN = 20; // 20 x 5 bit = 100 bit entropi
const NORMALIZED_RE = /^FBP[0-9A-HJKMNP-TV-Z]{20}$/;

/** Key acak kuat dari CSPRNG. Contoh: FBP-7K2M-9QXD-4TRB-H8WN-C5ZP */
export function generateKey(): string {
  const bytes = new Uint8Array(KEY_BODY_LEN);
  crypto.getRandomValues(bytes);
  let body = "";
  for (const b of bytes) body += ALPHABET[b & 31];
  const groups = body.match(/.{4}/g)!;
  return `${KEY_PREFIX}-${groups.join("-")}`;
}

/** Normalisasi input pengguna: huruf besar, buang spasi/tanda hubung, I/L->1, O->0. null bila format salah. */
export function normalizeKey(input: unknown): string | null {
  if (typeof input !== "string" || input.length === 0 || input.length > 64) return null;
  let s = input.toUpperCase().replace(/[\s-]/g, "");
  if (!s.startsWith(KEY_PREFIX)) return null;
  s = KEY_PREFIX + s.slice(KEY_PREFIX.length).replace(/[IL]/g, "1").replace(/O/g, "0");
  return NORMALIZED_RE.test(s) ? s : null;
}

export async function sha256Hex(text: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
}

export async function sha256Bytes(text: string): Promise<Uint8Array> {
  return new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)));
}

/** Installation ID acak dari APK: 32-64 karakter hex/url-safe. Disimpan hanya sebagai hash. */
const INSTALLATION_RE = /^[A-Za-z0-9_-]{32,64}$/;
export function validInstallationId(v: unknown): v is string {
  return typeof v === "string" && INSTALLATION_RE.test(v);
}
export async function hashInstallationId(id: string): Promise<string> {
  // Domain-separation agar hash ini tidak bertabrakan dengan hash lain.
  return await sha256Hex(`fb-installation:v1:${id}`);
}

/** Perbandingan waktu-konstan dua array byte (panjang sama karena keduanya SHA-256). */
export function timingSafeEqual(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
  return diff === 0;
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
export function isUuid(v: unknown): v is string {
  return typeof v === "string" && UUID_RE.test(v);
}
