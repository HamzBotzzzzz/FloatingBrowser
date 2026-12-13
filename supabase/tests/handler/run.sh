#!/usr/bin/env bash
# Menguji handler admob-ssv di Node (tanpa Deno/Supabase asli): menyalin functions/ ke folder sementara,
# mengganti import supabase dengan stub, lalu menjalankan tes. Jalankan dari folder FloatingBrowser/supabase:
#   bash tests/handler/run.sh
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; SRC="$HERE/../../functions"
TMP="$(mktemp -d)"; cp -r "$SRC" "$TMP/functions"
sed -i 's#npm:@supabase/supabase-js@2#../../stub-supabase.mjs#' "$TMP/functions/_shared/auth.ts" "$TMP/functions/_shared/premium.ts"
cp "$HERE/stub-supabase.mjs" "$HERE/admob-ssv-handler.test.mjs" "$TMP/"
( cd "$TMP" && node --experimental-strip-types --test admob-ssv-handler.test.mjs )
