#!/usr/bin/env bash
# ADB 経由で Echo Show 5 の Echo Muse に Google カレンダーの iCal 形式 URL を登録する（最大 5 件）。
# 使い方: scripts/set-calendar.sh          （入力を求められる。画面には表示されない。1 回に 1 件追加する）
#         scripts/set-calendar.sh --clear  （登録をすべて削除する）
# URL は Google カレンダー（PC の Web 版）の 設定 → 対象のカレンダー → カレンダーの統合 →
# 「iCal 形式の限定公開 URL」。知っている人は誰でも予定を読めるため、パスワードと同じように扱う。
set -euo pipefail
# macOS ではネイティブ USB 方式で Echo を検出できないことがあるため libusb を使う（adb サーバー起動時に有効）
[[ "$(uname)" == Darwin ]] && export ADB_LIBUSB="${ADB_LIBUSB:-1}"
command -v adb >/dev/null || { echo "adb が見つかりません (brew install --cask android-platform-tools)" >&2; exit 1; }
recv="-n jp.nuits.echomuse/.service.AdminCommandReceiver"

if [[ "${1:-}" == "--clear" ]]; then
  adb shell "am broadcast -a jp.nuits.echomuse.ACTION_CLEAR_CALENDAR $recv"
  exit 0
fi

read -r -s -p "iCal 形式の限定公開 URL を貼り付けて Enter: " url; echo
url="$(printf '%s' "$url" | tr -d '[:space:]')"
re='^https://calendar\.google\.com/calendar/ical/[A-Za-z0-9._%@+-]+/(public|private-[A-Za-z0-9]+)/basic\.ics$'
[[ "$url" =~ $re ]] || { echo "URL の形式が不正です（https://calendar.google.com/calendar/ical/…/basic.ics）" >&2; exit 1; }

out=$(adb shell "am broadcast -a jp.nuits.echomuse.ACTION_ADD_CALENDAR $recv --es url '$url'")
[[ "$out" == *"result=0"* ]] || { echo "登録に失敗しました: ${out##*data=}" >&2; exit 1; }
echo "登録しました（${out##*data=}）。数十秒で待機画面に予定が表示されます。"
