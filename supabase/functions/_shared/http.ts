// Helper HTTP bersama (Stage 11B). Tidak pernah mencatat token, key, atau secret.

const BASE_HEADERS: Record<string, string> = {
  "Content-Type": "application/json; charset=utf-8",
  "Cache-Control": "no-store",
  "X-Content-Type-Options": "nosniff",
};

export function json(body: unknown, status = 200, extra: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), { status, headers: { ...BASE_HEADERS, ...extra } });
}

/** Respons gagal yang konsisten: { ok:false, code, message }. */
export function fail(status: number, code: string, message: string, extra: Record<string, unknown> = {}): Response {
  const headers: Record<string, string> = {};
  if (typeof extra.retry_after === "number") headers["Retry-After"] = String(extra.retry_after);
  return json({ ok: false, code, message, ...extra }, status, headers);
}

export function methodNotAllowed(): Response {
  return fail(405, "method_not_allowed", "Gunakan metode POST.", {});
}

/** Baca body JSON (objek) dengan batas ukuran. null = tidak valid. */
export async function readJsonObject(req: Request, maxBytes = 4096): Promise<Record<string, unknown> | null> {
  const declared = Number(req.headers.get("content-length") ?? "0");
  if (Number.isFinite(declared) && declared > maxBytes) return null;
  let text: string;
  try {
    text = await req.text();
  } catch {
    return null;
  }
  if (new TextEncoder().encode(text).length > maxBytes) return null;
  if (text.trim() === "") return {};
  try {
    const parsed = JSON.parse(text);
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) return null;
    return parsed as Record<string, unknown>;
  } catch {
    return null;
  }
}

/** IP klien (di belakang proxy Supabase). Hanya dipakai untuk rate limit, disimpan sebagai hash. */
export function clientIp(req: Request): string {
  const cf = req.headers.get("cf-connecting-ip");
  if (cf) return cf.trim().slice(0, 64);
  const xff = req.headers.get("x-forwarded-for");
  if (xff) return xff.split(",")[0].trim().slice(0, 64);
  return "unknown";
}
