# Echo Muse が追随する Gadget SDK の範囲

日次の確認は `mise run upstream:check` で行う。変更があるときは
[追随手順](../.agents/skills/muse-upstream-sync/SKILL.md) に従う。
`upstream/muse-gadget-sdk.json` の `baselineCommit` は、このリポジトリで検証済みのコミットを表す。
パスは `scopeRules` の先頭から判定し、最初に一致した規則の `kotlinTargets` に反映する。
synoa の基準更新は独立して行う。両製品で結果が異なる場合は同じコミットの Python 実装と公式ベクターを使って差を特定する。

## 対象

- 通信と認証は Noise XX、Protobuf、BLE、Pairing v5、VM 選択、API、Link を対象にする。
- 音声、映像、アバター、RTC、ウェイクワードを追跡する。RTC は Python による SRTP と SRTCP の復号、STUN のバイト比較、JOIN の Thrift Compact フィールド検査を行う。音声は公式イベントごとの発話判定とサンプルレートを比較する。
- チャット本文の抽出、汎用的な端末の遠隔操作、Wi-Fi 設定、他機種のファームウェアは対象外。`device.health`、`display.card`、`device.guide` と以下のコマンドを公開する。

## メディア再生

LineageOS の「通知へのアクセス」で Echo Muse を許可すると、Android が最優先とするアクティブな MediaSession を操作できる。通知の内容は使用しない。

- `media.play`、`media.pause`、`media.next`、`media.previous` は再生、一時停止、次の曲、前の曲をプレーヤーに要求する。`sent` は操作の送信を示す。
- `media.now_playing` は再生状態と、プレーヤーが提供する曲名・アーティスト名を返す。

いずれも引数は不要。アクティブなセッションがない場合はアプリを起動せずエラーを返す。

## 音量と画面の明るさ

どちらも `percent` に 0〜100 の整数を指定する。

- `audio.set_volume` はメディア音量を最も近い段階に丸め、変更後の音量を返す。0 は消音になる。
- `display.set_brightness` は端末全体の明るさを手動設定に切り替える。0 は最低輝度を表す。夜間減光が有効な間は通話時を除いて減光表示が優先される。

明るさを変更するには、LineageOS の「設定」→「アプリと通知」→「特別なアプリアクセス」→「システム設定の変更」で Echo Muse を許可する。

## 通信時の制約

- Android が検証した経路の証明書と公開鍵を SHA-256 で照合し、侵害済みのルートを拒否する。公式 PEM の廃止済みルートだけでは追加拒否しない。
- API および WebSocket（`/v1/noise`）のトークン付きリクエストは同一オリジン内のリダイレクトのみ最大5回追跡し、更新用 POST は 307 と 308 のみに限定し、転送時に Proxy-Authorization を除く。更新は直列化し、保存済みトークンを再確認する。更新記録の保存に失敗した場合はリクエストを送信しない。リクエストヘッダーの送信開始前に失敗した場合はすぐ再試行できる。送信開始後の応答未達、応答の解析失敗、更新後の保存失敗、503 を除く 5xx では同じトークンをプロセス内で300秒間再送しない。未送信や503では今回作成した更新記録だけを消す。更新 API が401を返した場合は、更新開始時と同じペアリングだけを解除し、再ペアリングを促す。
- VM 起動は同じペアリングの全経路で30秒以上空ける。再ペアリング時は最低間隔と VM ごとの待機時間をリセットする。401、403、404 は VM ごとに600秒抑止する。429 と 503 は Retry-After を30〜3600秒に制限し、指定がなければ60秒から倍増する。待機時間に最大25%のジッターを加える。上流 Python と異なり Retry-After のない 503 も指数バックオフの対象とする。

## 検証環境

初回は JDK、Android SDK、mise、uv を用意し、mise.toml を確認して `mise trust` を実行する。
`mise run verify-interop` が .cache/muse-gadget-sdk に対象コミットを取得する。
既存クローンを使う場合は `MUSE_SDK_DIR` で指定し、対象の完全なコミット ID と HEAD を揃える。
`scripts/build_wakeword.py` も同じ場所とコミットを検査する。
テスト用 JVM プロセスは標準入出力で1行ずつ JSON を交換し、APK には含めない。
