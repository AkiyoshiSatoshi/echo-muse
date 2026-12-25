#!/usr/bin/env bash
# set-sdk-token.ps1 の macOS / Linux 版。ADB 経由で Muse の SDK トークンを登録する。
# 使い方: scripts/set-sdk-token.sh [mgst_xxxx...] [--open-pairing]
#   トークンを省略すると、画面に表示せずに入力を受け付ける（履歴やログに残さないため推奨）
set -euo pipefail
if [[ "${1:-}" == mgst_* ]]; then
  tok_in="$1"; shift
else
  read -rsp "SDKトークン（mgst_...）を貼り付けて Enter: " tok_in; echo
fi
tok="$(printf '%s' "$tok_in" | tr -d '[:space:]')"
[[ "$tok" =~ ^mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$ ]] || { echo "SDKトークンの形式が不正です（gadgets.muse.ai で発行した48文字の mgst_...）" >&2; exit 1; }
# macOS ではネイティブ USB 方式で Echo を検出できないことがあるため libusb を使う（adb サーバー起動時に有効）
[[ "$(uname)" == Darwin ]] && export ADB_LIBUSB="${ADB_LIBUSB:-1}"
command -v adb >/dev/null || { echo "adb が見つかりません" >&2; exit 1; }
recv="-n jp.nuits.echomuse/.service.AdminCommandReceiver"
out=$(adb shell "am broadcast -a jp.nuits.echomuse.ACTION_SET_TOKEN $recv --es token '$tok'")
echo "$out"
[[ "$out" == *"result=0"* ]] || { echo "SDKトークンの設定に失敗しました" >&2; exit 1; }
if [[ "${1:-}" == "--open-pairing" ]]; then
  echo "BLEペアリング受付（10分間）を開始しています..."
  adb shell "am broadcast -a jp.nuits.echomuse.ACTION_START_PAIRING $recv"
fi
