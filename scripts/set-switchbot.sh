#!/usr/bin/env bash
# ADB 経由で Echo Show 5 の Echo Muse に SwitchBot のトークンとシークレットを登録する。
# 使い方: scripts/set-switchbot.sh          （入力を求められる。画面には表示されない）
#         scripts/set-switchbot.sh --clear  （登録を削除する）
set -euo pipefail
# macOS ではネイティブ USB 方式で Echo を検出できないことがあるため libusb を使う（adb サーバー起動時に有効）
[[ "$(uname)" == Darwin ]] && export ADB_LIBUSB="${ADB_LIBUSB:-1}"
command -v adb >/dev/null || { echo "adb が見つかりません (brew install --cask android-platform-tools)" >&2; exit 1; }
recv="-n jp.nuits.echomuse/.service.AdminCommandReceiver"

if [[ "${1:-}" == "--clear" ]]; then
  adb shell "am broadcast -a jp.nuits.echomuse.ACTION_CLEAR_SWITCHBOT $recv"
  exit 0
fi

token="${SWITCHBOT_TOKEN:-}"
secret="${SWITCHBOT_SECRET:-}"
[[ -n "$token" ]] || { read -r -s -p "SwitchBot token: " token; echo; }
[[ -n "$secret" ]] || { read -r -s -p "SwitchBot secret: " secret; echo; }
[[ "$token" =~ ^[A-Za-z0-9]{16,256}$ && "$secret" =~ ^[A-Za-z0-9]{16,256}$ ]] || { echo "トークンまたはシークレットの形式が不正です" >&2; exit 1; }

out=$(adb shell "am broadcast -a jp.nuits.echomuse.ACTION_SET_SWITCHBOT $recv --es token '$token' --es secret '$secret'")
echo "$out" | grep -v -e "$token" -e "$secret" || true
[[ "$out" == *"result=0"* ]] || { echo "登録に失敗しました" >&2; exit 1; }
