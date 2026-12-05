#!/usr/bin/env bash
# Issues a compact HMAC-signed bearer token for the demo profile.
# Usage: scripts/token.sh pos <storeId> <terminalId>
#        scripts/token.sh ops <merchantId>
set -euo pipefail

if [ "$#" -lt 2 ]; then
    echo "usage: $0 pos <storeId> <terminalId> | $0 ops <merchantId>" >&2
    exit 2
fi

kind="$1"
shift
secret="${DEMO_TOKEN_SECRET:-demo-token-secret}"
expires_at="$(( $(date +%s) + 3600 ))"

payload="$(
    python3 - "$kind" "$expires_at" "$@" <<'PY'
import json, sys
kind = sys.argv[1]
exp = int(sys.argv[2])
args = sys.argv[3:]
if kind == "pos":
    store, terminal = args[0], args[1]
    data = {
        "type": "pos",
        "merchantId": None,
        "storeId": store,
        "terminalId": terminal,
        "scopes": ["order:create", "order:read", "order:cancel", "refund:create"],
        "exp": exp,
    }
elif kind == "ops":
    data = {
        "type": "ops",
        "merchantId": args[0],
        "storeId": None,
        "terminalId": None,
        "scopes": ["mismatch:resolve", "webhook:replay", "inventory:read",
                   "refund:resolve", "refund:force"],
        "exp": exp,
    }
else:
    raise SystemExit("kind must be pos or ops")
print(json.dumps(data, separators=(",", ":")))
PY
)"

encoded="$(printf '%s' "$payload" | base64 -w0 | tr '+/' '-_' | tr -d '=')"
signature="$(
    printf '%s' "$encoded" \
        | openssl dgst -sha256 -hmac "$secret" -binary \
        | base64 -w0 | tr '+/' '-_' | tr -d '='
)"
printf '%s.%s\n' "$encoded" "$signature"
