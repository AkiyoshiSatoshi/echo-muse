---
name: muse-upstream-sync
description: Echo Muse の公式 Gadget SDK 差分を分類し、Kotlin 実装と検証済みコミットを更新する。
---

# 日次の上流確認

1. `docs/muse-protocol-scope.md` を読み、`mise run upstream:check` を実行する。
   UP_TO_DATE なら変更せず終了する。対象 SHA は `uv run --project tools/interop python tools/interop/check_upstream.py --no-fetch --json` の targetCommit を使う。
2. ACTION_REQUIRED の場合は `mise run upstream:diff` で差分を読み、unknown を分類する。
   in_scope の変更を Kotlin またはネイティブ側へ反映し、review_test の変更に合わせてテストを更新する。
   公式ベクターの変更は対象コミットから同名のファイルを app/src/test/resources/vectors にコピーする。
   EXCLUDED_ONLY の場合も次の検証は省略しない。
3. 下記の `$sha` に対象の完全なコミット ID を設定し、分類監査と `verify_interop.py --commit $sha` による対象コミットへの切り替え・相互運用検証を実行する。
   ウェイクワード（`esp32/components/muse_wakeword/**/*`、`linux/wakeword/**/*`、`wakeword*.py`）に変更がある場合は、`verify_interop.py` で対象コミットへ切り替えた後に `python scripts/build_wakeword.py --commit $sha` で `.so` を再生成し、続けて単体テストと更新後のネイティブライブラリを含む APK ビルドを確認する。失敗や必要な実機確認が残る場合は基準を進めず、対象と理由を報告する。

~~~powershell
uv run --project tools/interop python tools/interop/check_upstream.py --no-fetch --audit-tree --target $sha
uv run --project tools/interop python tools/interop/verify_interop.py --commit $sha
# ウェイクワード関連に変更がある場合のみ実行:
python scripts/build_wakeword.py --commit $sha
.\gradlew.bat testDebugUnitTest assembleDebug
~~~
4. 全検証成功後に `mise run upstream:set-baseline -- $sha` を実行し、`mise run verify-interop` と `mise run upstream:check` で再確認する。

上流のシェルスクリプトは実行しない。executor.py、fileops.py、system.run を取り込まない。
公開コマンドは device.health、display.card、device.guide に限定する。
実機の認証情報、pairing.json、SDK トークンを参照・変更・コピーしない。検証には合成データを使う。
