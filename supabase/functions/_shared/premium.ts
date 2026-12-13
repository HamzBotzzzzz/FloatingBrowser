import type { SupabaseClient } from "npm:@supabase/supabase-js@2";

export type LicenseInfo = {
  plan: string;
  status: string;
  activated_at: string | null;
  expires_at: string | null;
  device_limit: number;
};

export type PremiumState = {
  premium: boolean;
  reason: "ok" | "no_license" | "revoked" | "expired" | "device_mismatch";
  license: LicenseInfo | null;
  server_time: string;
};

/** Pemeriksaan lisensi server-side (waktu = waktu database). Melempar bila RPC gagal (fail-closed). */
export async function getPremiumState(
  client: SupabaseClient,
  userId: string,
  installationHash: string | null,
): Promise<PremiumState> {
  const { data, error } = await client.rpc("license_check", {
    p_user_id: userId,
    p_installation_hash: installationHash,
  });
  if (error || !data || typeof data.premium !== "boolean") throw new Error("license_check_failed");
  return data as PremiumState;
}
