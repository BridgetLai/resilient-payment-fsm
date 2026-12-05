#!/usr/bin/env bash
# Prints the HMAC-SHA256 signature of timestamp + "\n" + nonce + "\n" + body.
# Usage: scripts/sign.sh <timestamp> <nonce> <body-file>
set -euo pipefail

if [ "$#" -ne 3 ]; then
    echo "usage: $0 <timestamp> <nonce> <body-file>" >&2
    exit 2
fi

secret="${DEMO_WEBHOOK_SECRET:-dev-secret}"

{
    printf '%s\n%s\n' "$1" "$2"
    cat "$3"
} | openssl dgst -sha256 -hmac "$secret" | sed 's/^.*= //'
