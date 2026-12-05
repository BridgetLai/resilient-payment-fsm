#!/usr/bin/env bash
# End-to-end demo against a running application with the demo profile.
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
INTERNAL_TOKEN="${INTERNAL_TOKEN:-demo-internal-token}"
MANAGER_TOKEN="${MANAGER_TOKEN:-demo-manager-token}"
export DEMO_WEBHOOK_SECRET="${DEMO_WEBHOOK_SECRET:-dev-secret}"

STORE="ST$(date +%s)${RANDOM}"
TERMINAL="T01"
SKU="SKU-1"
POS_TOKEN="$(scripts/token.sh pos "$STORE" "$TERMINAL")"
RUN="$(date +%s)${RANDOM}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

fail() {
    echo "FAIL: $*" >&2
    if [ -s "$TMP/body" ]; then
        echo "response: $(cat "$TMP/body")" >&2
    fi
    exit 1
}

assert_status() {
    local expected="$1" actual="$2" label="$3"
    [ "$actual" = "$expected" ] || fail "$label: expected HTTP $expected, got $actual"
    echo "ok: $label"
}

json_get() {
    python3 - "$1" "$2" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as handle:
    value = json.load(handle)
for part in sys.argv[2].split("."):
    value = value[int(part)] if part.isdigit() else value[part]
print(value)
PY
}

http() {
    local method="$1" path="$2" data="${3:-}"
    shift 3 || true
    local args=(-sS -o "$TMP/body" -w '%{http_code}' -X "$method" "$BASE_URL$path")
    if [ -n "$data" ]; then
        args+=(-H 'Content-Type: application/json' --data "$data")
    fi
    args+=("$@")
    curl "${args[@]}"
}

webhook() {
    local path="$1" file="$2" signature="${3:-}"
    local timestamp nonce
    timestamp="$(date +%s)"
    nonce="nonce-$(date +%s%N)-${RANDOM}"
    if [ -z "$signature" ]; then
        signature="$(scripts/sign.sh "$timestamp" "$nonce" "$file")"
    fi
    curl -sS -o "$TMP/body" -w '%{http_code}' -X POST "$BASE_URL$path" \
        -H 'Content-Type: application/json' \
        -H "X-Signature: $signature" \
        -H 'X-Signature-Algorithm: HMAC_SHA256' \
        -H "X-Timestamp: $timestamp" \
        -H "X-Nonce: $nonce" \
        -H 'X-Key-Id: key-1' \
        --data-binary "@$file"
}

create_order() {
    local order_no="$1" basket="$2"
    local body
    body="$(
        printf '{"orderNo":"%s","storeId":"%s","terminalId":"%s","basketId":"%s","currency":"CNY","items":[{"sku":"%s","qty":2}]}' \
            "$order_no" "$STORE" "$TERMINAL" "$basket" "$SKU"
    )"
    local status
    status="$(http POST /api/v1/pos/orders "$body" -H "Authorization: Bearer $POS_TOKEN")"
    assert_status 201 "$status" "create order $order_no"
    export ORDER_AMOUNT
    ORDER_AMOUNT="$(json_get "$TMP/body" amount.amountMinor)"
    export CHANNEL_TX
    CHANNEL_TX="$(json_get "$TMP/body" payment.channelTxId)"
}

# --- Scenario 0: seed the local store pool ---------------------------------
status="$(http POST "/api/v1/internal/demo/inventory/${STORE}/${SKU}?allocated=1000" "" \
    -H "X-Internal-Token: $INTERNAL_TOKEN")"
assert_status 200 "$status" "seed store inventory"

# --- Scenario 1: happy path -------------------------------------------------
ORDER1="E2E-${RUN}-1"
create_order "$ORDER1" "basket-${RUN}-1"
status="$(http GET "/api/v1/orders/$ORDER1" "" -H "Authorization: Bearer $POS_TOKEN")"
assert_status 200 "$status" "read paying order"
[ "$(json_get "$TMP/body" status)" = "PAYING" ] || fail "order $ORDER1 is not PAYING"

cat >"$TMP/pay.json" <<EOF
{"eventId":"evt-${RUN}-1","eventType":"PAY_SUCCESS","merchantId":"M001","orderNo":"$ORDER1","channelTxId":"$CHANNEL_TX","paidAmount":{"currency":"CNY","amountMinor":$ORDER_AMOUNT},"paidAt":"2026-12-05T10:05:00Z","failureCode":null}
EOF
status="$(webhook /api/v1/webhooks/pay "$TMP/pay.json")"
assert_status 200 "$status" "payment webhook"
status="$(http GET "/api/v1/orders/$ORDER1" "" -H "Authorization: Bearer $POS_TOKEN")"
assert_status 200 "$status" "read paid order"
[ "$(json_get "$TMP/body" status)" = "PAID" ] || fail "order $ORDER1 is not PAID"

# --- Scenario 3: partial item refund ----------------------------------------
ITEM_ID="$(json_get "$TMP/body" items.0.itemId)"
status="$(http POST "/api/v1/pos/orders/$ORDER1/items/$ITEM_ID/refunds" \
    '{"qty":1,"reason":"DAMAGED","force":false}' \
    -H "Authorization: Bearer $POS_TOKEN")"
assert_status 202 "$status" "item refund accepted"
REFUND_ID="$(json_get "$TMP/body" refundId)"
REFUND_AMOUNT="$(json_get "$TMP/body" amount.amountMinor)"

cat >"$TMP/refund.json" <<EOF
{"eventId":"evt-${RUN}-2","eventType":"REFUND_CALLBACK_SUCCESS","merchantId":"M001","orderNo":"$ORDER1","refundId":"$REFUND_ID","settledAmount":{"currency":"CNY","amountMinor":$REFUND_AMOUNT},"failureCode":null,"settledAt":"2026-12-05T10:25:00Z"}
EOF
status="$(webhook /api/v1/webhooks/refund "$TMP/refund.json")"
assert_status 200 "$status" "refund webhook"
status="$(http GET "/api/v1/orders/$ORDER1" "" -H "Authorization: Bearer $POS_TOKEN")"
assert_status 200 "$status" "read partially refunded order"
[ "$(json_get "$TMP/body" status)" = "PARTIAL_REFUNDED" ] || fail "order $ORDER1 is not PARTIAL_REFUNDED"

# --- Scenario 2: lost callback and late payment -----------------------------
ORDER2="E2E-${RUN}-2"
create_order "$ORDER2" "basket-${RUN}-2"
status="$(http POST "/api/v1/internal/demo/orders/$ORDER2/expire" "" \
    -H "X-Internal-Token: $INTERNAL_TOKEN")"
assert_status 200 "$status" "demo expire"
[ "$(json_get "$TMP/body" resultingStatus)" = "EXPIRED" ] || fail "order $ORDER2 did not expire"

status="$(http POST "/api/v1/internal/demo/orders/$ORDER2/pay" "" \
    -H "X-Internal-Token: $INTERNAL_TOKEN")"
assert_status 200 "$status" "demo script paid"
status="$(http POST "/api/v1/internal/orders/$ORDER2/status-check" "" \
    -H "X-Internal-Token: $INTERNAL_TOKEN")"
assert_status 200 "$status" "late-payment status check"
[ "$(json_get "$TMP/body" resultingStatus)" = "ABNORMAL_REFUNDING" ] \
    || fail "late payment did not start an abnormal refund"

# --- Scenario 4: gateway outage and manager force close ---------------------
ORDER3="E2E-${RUN}-3"
create_order "$ORDER3" "basket-${RUN}-3"
status="$(http POST "/api/v1/pos/orders/$ORDER3/force-close" '{"reason":"GATEWAY_OUTAGE"}' \
    -H "Authorization: Bearer $POS_TOKEN" -H "X-Manager-Override: $MANAGER_TOKEN")"
assert_status 200 "$status" "manager force close"
[ "$(json_get "$TMP/body" status)" = "FORCE_CLOSED" ] || fail "order $ORDER3 is not FORCE_CLOSED"

status="$(http POST /api/v1/internal/demo/gateway/DOWN "" -H "X-Internal-Token: $INTERNAL_TOKEN")"
assert_status 200 "$status" "demo gateway down"
status="$(http POST /api/v1/internal/demo/gateway/UP "" -H "X-Internal-Token: $INTERNAL_TOKEN")"
assert_status 200 "$status" "demo gateway up"

# --- Scenario 5: illegal calls ----------------------------------------------
status="$(http GET "/api/v1/orders/$ORDER1" "")"
assert_status 401 "$status" "missing bearer token"

OTHER_TOKEN="$(scripts/token.sh pos STOTHER T99)"
status="$(http GET "/api/v1/orders/$ORDER1" "" -H "Authorization: Bearer $OTHER_TOKEN")"
assert_status 404 "$status" "cross-store order read"

status="$(http POST "/api/v1/pos/orders/$ORDER1/force-close" '{"reason":"NO_MANAGER"}' \
    -H "Authorization: Bearer $POS_TOKEN")"
assert_status 403 "$status" "force close without manager"

cat >"$TMP/bad.json" <<EOF
{"eventId":"evt-${RUN}-bad","eventType":"PAY_SUCCESS","merchantId":"M001","orderNo":"$ORDER1","channelTxId":"$CHANNEL_TX","paidAmount":{"currency":"CNY","amountMinor":$ORDER_AMOUNT},"paidAt":"2026-12-05T10:05:00Z","failureCode":null}
EOF
status="$(webhook /api/v1/webhooks/pay "$TMP/bad.json" bad-signature)"
assert_status 401 "$status" "invalid webhook signature"

echo "E2E PASS (store $STORE)"
