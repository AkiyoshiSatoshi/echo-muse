#!/usr/bin/env bash
# set-sdk-token.ps1 の macOS / Linux 版。ADB 経由で Muse の SDK トークンを登録する。
# 使い方: scripts/set-sdk-token.sh mgst_xxxx... [--open-pairing]
set -euo pipefail
tok="$(printf '%s' "${1:-}" | tr -d '[:space:]')"
[[ "$tok" =~ ^mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$ ]] || { echo "SDKトークンの形式が不正です（gadgets.muse.ai で発行した48文字の mgst_...）" >&2; exit 1; }
command -v adb >/dev/null || { echo "adb が見つかりません" >&2; exit 1; }
recv="-n jp.nuits.echomuse/.service.AdminCommandReceiver"
out=$(adb shell "am broadcast -a jp.nuits.echomuse.ACTION_SET_TOKEN $recv --es token '$tok'")
echo "$out"
[[ "$out" == *"result=0"* ]] || { echo "SDKトークンの設定に失敗しました" >&2; exit 1; }
if [[ "${2:-}" == "--open-pairing" ]]; then
  echo "BLEペアリング受付（10分間）を開始しています..."
  adb shell "am broadcast -a jp.nuits.echomuse.ACTION_START_PAIRING $recv"
fi
