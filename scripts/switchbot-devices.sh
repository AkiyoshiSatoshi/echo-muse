#!/usr/bin/env bash
# SwitchBot API の資格情報を確認し、登録済みの機器とシーンを一覧表示する（Echo なしで Mac から実行可能）。
# 使い方: scripts/switchbot-devices.sh   （トークンとシークレットは入力を求められる。画面には表示されない）
#   環境変数 SWITCHBOT_TOKEN / SWITCHBOT_SECRET があればそれを使う。
set -euo pipefail

token="${SWITCHBOT_TOKEN:-}"
secret="${SWITCHBOT_SECRET:-}"
[[ -n "$token" ]] || { read -r -s -p "SwitchBot token: " token; echo; }
[[ -n "$secret" ]] || { read -r -s -p "SwitchBot secret: " secret; echo; }

call() {
  local path="$1" t nonce sign
  t=$(($(date +%s) * 1000))
  nonce=$(uuidgen)
  sign=$(printf '%s' "${token}${t}${nonce}" | openssl dgst -sha256 -hmac "$secret" -binary | base64)
  curl -sS --fail-with-body "https://api.switch-bot.com/v1.1${path}" \
    -H "Authorization: ${token}" -H "sign: ${sign}" -H "t: ${t}" -H "nonce: ${nonce}" \
    -H "Content-Type: application/json; charset=utf8"
}

echo "== 機器 (devices)"
call /devices | python3 -c '
import json, sys
d = json.load(sys.stdin)
if d.get("statusCode") != 100: sys.exit("エラー: %s" % d)
b = d["body"]
for x in b.get("deviceList", []): print("  [本体]   %-24s %s" % (x["deviceName"], x["deviceType"]))
for x in b.get("infraredRemoteList", []): print("  [赤外線] %-24s %s" % (x["deviceName"], x["remoteType"]))
'
echo "== シーン (scenes)"
call /scenes | python3 -c '
import json, sys
d = json.load(sys.stdin)
if d.get("statusCode") != 100: sys.exit("エラー: %s" % d)
for x in d["body"]: print("  " + x["sceneName"])
'
