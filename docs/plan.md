# Echo-Muse 要件定義・実装方針

参考: [Echo Show 5 第2世代を Muse 専用スマートディスプレイにする（nuits_jp, 2026-12-19）](https://zenn.dev/nuits_jp/articles/2026-12-19-echo-show-5-muse)
参考実装: [nuitsjp/echo-muse](https://github.com/nuitsjp/echo-muse)（MIT, Kotlin）／ [facebookincubator/muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk)（Apache-2.0）

> 前提: この構成は **Alexa スキルではありません**。Echo Show 5 の OS を LineageOS に入れ替え、Android アプリとして Meta の AI エージェント「Muse」の **Gadget（コミュニティデバイス）** を端末内で動かします。Alexa / Fire OS は使えなくなります。

---

## 1. 目的

Echo Show 5 を、Alexa の代わりに Muse が常駐する専用スマートディスプレイにする。中継サーバーは使わず、端末単体で Muse に直接つなぐ。

## 2. 前提条件・制約

| 項目 | 内容 |
|---|---|
| 対象端末 | **Echo Show 5 第2世代（C76N8S / cronos, MT8163, RAM 1GB）のみ**。第1世代は amonet 経由（記事では未検証）。第3世代（Vega OS）は非対応 |
| OS | LineageOS 18.1（Android 11, armeabi-v7a）。**Bluetooth/BLE パッチ（0017-device-tree-bluetooth-enablement）適用済みビルドが必須**。標準ビルドでは BT が再起動を繰り返し、BLE ペアリングできない |
| ブートローダー | 純正 Fire OS が OTA で新しくなるとアンロック不可・ダウングレード不可。**アンロック前の端末は Wi-Fi に接続しない** |
| 画面 | 960×480 横長、タッチ |
| メモリ | 1GB → Jetpack Compose は使わず、標準 View と Canvas で描く。動画はハードウェアデコーダー（MediaCodec）に直接渡す |
| Muse 側 | Muse アカウント、スマホの Muse アプリ（Developer mode → Allow community devices）、SDK トークン（`mgst_...`、[gadgets.muse.ai](https://gadgets.muse.ai/settings/sdk-tokens)）、[Gadget SDK Terms](https://gadgets.muse.ai/sdk-terms) への同意 |
| 法令 | LineageOS 化と技適の関係は、著者も「断定できない」としている（[関連記事](https://zenn.dev/nuits_jp/articles/2026-12-18-echo-show-5-lineageos-giteki)）。自己責任で判断する |
| 保証 | 文鎮化・保証失効のリスクあり |

## 3. 機能要件

### MVP（必須）
- **F1 BLE ペアリング**: `MuseGadgetXXXXXX` として BLE で広告し、Community Pairing v5（P-256 ECDH + HKDF-SHA256 + AES-GCM）で Muse アプリとペアリングする。トークンは `pairing.json` に保存する
- **F2 SDK トークン登録**: ADB スクリプトと画面入力の両方で受け付け、ペアリング受付を 10 分間開く
- **F3 常駐リンク**: VM を解決して起こし（`/fetch_vms`, `POST /vm/wake`）、`wss://hatch.metaaivm.com` に Noise_XX_25519_AESGCM_SHA256 の多重ストリームを張る。切れたら自動で再接続する。`access_token` は 3 時間ごとに更新する
- **F4 音声対話**: タップして話す → 24kHz モノラル PCM16LE を双方向に流す。割り込み発話（バージイン）に対応する。一定時間無音が続いたらカウントダウンして通話を終える
- **F5 待機画面**: 時計とアバター静止画を表示する。状態（待機・聞き取り・発話）を表示する
- **F6 常駐**: ForegroundService で動かし、起動時に自動で立ち上げる

### 拡張（後続フェーズ）
- **F7 ローカルウェイクワード「Hey Muse」**: ExecuTorch + `hey_muse.pte`（JNI、24k→16k リサンプル）。発話頭が欠けないようプリロールバッファを持つ。検知時にチャイムを鳴らす
- **F8 リアルタイム字幕**
- **F9 アバター動画**: `/api/gadget/identity` から状態別 MP4 を Range 取得（256KiB 単位）してキャッシュし、再生する
- **F10 デバイスコマンド**: `device.health`（稼働時間・メモリ・Wi-Fi・ウェイクワード状態）、`display.card`（待機画面へのメモ表示・消去）
- **F11 動画通話**: Thrift Compact JOIN / DTLS / ICE-lite / SRTP + Opus / H.264（MediaCodec `OMX.MTK.VIDEO.DECODER.AVC` → TextureView）
- **F12 通話プリウォーム**（初回の応答を速くする）

## 4. 非機能要件
- 24 時間連続稼働でメモリリークや再接続失敗がない
- ウェイク（タップ）から応答開始まで体感 1〜2 秒以内（プリウォーム後）
- 秘密情報（SDK トークン、refresh_token）はアプリ専用領域だけに置き、ログに出さない
- `refresh_token` は更新のたびに世代が変わる → **バックアップからの復元や複数環境での併用はしない**（失効して再ペアリングが必要になる）。1 台 1 ペアリングで運用する

## 5. アーキテクチャ

```
[スマホ Muse アプリ] --BLE (初回ペアリングのみ)--> ┐
                                                    ▼
┌──────────── Echo Show 5 (LineageOS 18.1) ────────────┐
│ EchoMuseService (ForegroundService)                  │
│  ├ PairingManager   : BLE GATT ペリフェラル / 暗号路  │
│  ├ TokenStore       : pairing.json                   │
│  ├ LinkSession      : HTTPS(OkHttp) + WSS + Noise XX │
│  ├ AudioPipeline    : AudioRecord/AudioTrack 24kHz   │
│  ├ WakeWord (JNI)   : libmuse_wakeword.so   [F7]     │
│  ├ CommandRouter    : device.health/display.card [F10]│
│  └ VideoCall (JNI)  : libmuse_opus.so, MediaCodec [F11]│
│ IdleActivity (View/Canvas, 960x480)                  │
└──────────────────────────────────────────────────────┘
          │ Wi-Fi
          ▼
 api.muse.ai / hatch.metaaivm.com / gadgets.muse.ai
```

技術スタック: Kotlin、Coroutines、OkHttp、BouncyCastle（P-256 / X25519 / AES-GCM）、Android NDK（armeabi-v7a）、minSdk 30。

## 6. 実装方針（推奨）

### 方針: nuitsjp/echo-muse をフォークして土台にする（推奨）
- MIT ライセンスで、記事どおりの機能が実機で動いている。ビルド済みの `.so` も同梱されている
- Muse のプロトコル（Noise XX、Pairing v5、Thrift など）を一から再実装すると、MVP だけで数週間かかり、仕様の正解は SDK のソースを読むしかない
- 自前で作る価値があるのは UI・独自コマンド・運用まわりなので、そこに工数を集中させる

代替案:
- **B. 自前で再実装**: 学習目的なら。プロトコルの正は `muse-gadget-sdk` の `protocols/`、`esp32/`、`linux/`、`xplat/` を参照する
- **C. SDK の `xplat` C ライブラリを JNI で使う**: 公式実装に追従しやすい一方、Android の BLE / 音声との結線が重い

### フェーズ計画

| Phase | 内容 | 完了条件 |
|---|---|---|
| **0-a. アンロック可否の確認**（Wi-Fi 接続済みのため追加） | 端末の Wi-Fi 設定を削除してこれ以上の更新を止める → Fire OS のビルド番号（設定 > デバイスオプション > 端末情報）を確認 → [XDA スレッド](https://xdaforums.com/t/unlock-root-twrp-unbrick-amazon-echo-show-5-2nd-gen-2021-cronos.4772596/)の対応バージョンと照合する | 対応と判明したら 0 へ進む。非対応なら方針を見直す |
| **0. 端末準備** | 第2世代であることを確認し、Wi-Fi に接続しないままブートローダーをアンロック → BT パッチ済み LineageOS 18.1 を導入。`adb shell cmd wifi force-country-code enabled JP`。`gpio-privacy-button.kl`（`key 116 WAKEUP`）を `/system/usr/keylayout/` に配置 | adb で接続でき、Wi-Fi に接続でき、BT が安定している（`dumpsys bluetooth_manager`） |
| **1. 参考実装をそのまま動かす** | echo-muse をフォークし、同梱の `.so` で APK をビルドしてインストール → SDK トークンを登録 → ペアリング | 実機で「タップして話す」で会話できる。**ここでハードと OS の問題を切り分けておく** |
| **2. 開発環境の整備（macOS）** | `set-sdk-token.ps1` を bash 版にする。Gradle のビルド・テスト・CI。ログ収集スクリプト | `./gradlew testDebugUnitTest assembleDebug` が mac で通る |
| **3. MVP のカスタマイズ** | 待機画面 UI、再接続・トークン更新の堅牢化、無音タイムアウトの調整 | 24 時間の連続稼働テストに合格 |
| **4. 拡張** | F7 ウェイクワード → F9 アバター動画 → F10 独自コマンド（例: 天気・予定カードを表示）→ F11 動画通話 | 各機能の受け入れテスト |
| **5. 運用** | APK 更新手順、`pairing.json` の取り扱い、障害時の再ペアリング手順を文書化 | 手順書 |

### テスト方針
- 単体テスト: 暗号（Noise / HKDF / AES-GCM）は SDK のテストベクタで検証する。Thrift と Pairing はメッセージのラウンドトリップで確認する
- 結合テスト: 実機で、ペアリング → 会話 → Wi-Fi 切断・復帰 → 3 時間後のトークン更新 → 24 時間稼働
- `adb logcat` にタグ別でログを出す（秘密情報はマスクする）

## 7. リスク

| リスク | 対策 |
|---|---|
| Muse の API やプロトコルの変更（2026-12 時点の SDK に依存） | SDK リポジトリを watch する。プロトコル層を分離しておく |
| 端末の OTA による塞がれ・文鎮化 | 未アンロック端末は Wi-Fi に接続しない。手順を記録する |
| BLE の不安定さ | BT パッチ済みビルドを使う。ペアリングは初回だけなので、失敗時は ADB で再試行する |
| refresh_token の失効 | 1 台 1 ペアリング。再ペアリング手順を整備する |
| 技適・利用規約 | 自己責任で判断する。SDK Terms を確認する |

## 8. 未決事項（要確認）
1. ~~端末の世代~~ → **Echo Show 5 第2世代（2MP カメラ付き）= C76N8S と確認済み。対象機種**。残る確認: 開封後に Wi-Fi に接続したか（Fire OS が更新されているとアンロックできない可能性がある）。本体裏のモデル番号が C76N8S であることも念のため確認する
   → 2026-12-22 回答: **Wi-Fi に接続済み**。フェーズ 0-a でアンロックできるか確認する
2. → **echo-muse をフォークする方針で決定**（2026-12-22）
3. MVP の機能範囲 → 利用シーンを整理してから精査する
4. 独自機能 → 同上

---

## 9. 利用シーンと機能の実現性（2026-12-23 精査）

利用シーン: **リビングに置き、家族で使う**

凡例: ◎ echo-muse の既存機能で対応できる ／ ○ 自前の追加開発で実現できる ／ △ 条件付き・実機での検証が必要

| 用途 | 判定 | 実現方法 | 懸念・要検証 |
|---|---|---|---|
| 相談・調べ物 | ◎ | Muse との音声会話（タップ / Hey Muse） | 日本語での応答品質 |
| 時計 | ◎ | 待機画面 | 夜間減光の調整 |
| 予定・リマインド | ○〜△ | 予定は Muse の Google カレンダー連携。待機画面に予定カードを出すのは `display.card` か独自描画 | Muse 側から決まった時刻に端末へ通知を送れるか要検証。確実にするなら端末側でリマインドを持つ |
| タイマー | ○ | 独自コマンド `timer.set/cancel/list` を端末に実装（アラーム音・画面表示つき）。Muse が呼び出す | 通話していない待機中でも鳴らせる（端末ローカルで動くため） |
| 家電操作 | ○ | 独自コマンドから SwitchBot / Nature Remo / Home Assistant などの API を呼ぶ。SDK のコミュニティスキル（Hue、Shelly、Tuya など）も参考になる | 手持ちの家電やハブによって方式が決まる |
| 音楽（Apple Music） | △ | 端末に Apple Music アプリを入れ、echo-muse の既存コマンド `media.play/pause/next` で操作する。Muse 側の Apple Music 連携は発表済み | Google サービスなしの LineageOS（32bit・RAM 1GB）で Apple Music アプリが動くか要検証。駄目なら AirPlay 受信アプリを使う案 |
| ポッドキャスト（Spotify） | △ | Spotify アプリ + `media.*`、またはスマホから Spotify Connect で端末に流す | 同上（32bit 対応・メモリ） |
| LINE で連絡 | ○ | LINE 公式アカウント（Messaging API）を家族用に作り、独自コマンド `line.send` で家族グループに送る。受信も扱うなら Webhook 用のサーバー（例: Cloudflare Workers）が必要 | 個人の LINE アカウントを自動操作するのは規約違反なので不可。LINE Notify は 2025 年 3 月に終了済み。無料枠は月 200 通 |
| 見守り | △ | (a) カメラの動体・人検知 → LINE 通知 ／ (b) 一定時間操作も会話もない → LINE 通知 ／ (c) Muse 経由で状況を確認 | LineageOS でカメラが動くか（別途パッチが必要）。家族のプライバシーへの配慮。(b) が最も手軽 |

### 横断的な注意点
- **Muse は「個人」のエージェント**: 家族全員が、ペアリングした人の Muse（そのアカウントの記憶・カレンダー・連携サービス）に話しかけることになる。話者の識別はない。家族用のアカウントを別に作るか、どの連携を有効にするかを決める必要がある
- **RAM 1GB**: echo-muse と音楽アプリを同時に常駐させたときのメモリ不足に注意する
- **独自コマンドの追加**は echo-muse の `link.invoke` ハンドラーを拡張する形で行う（既存の `media.*`、`audio.set_volume`、`display.card`、`sound.play` と同じ仕組み）

## 10. 決定事項（2026-12-23）

- **Muse アカウント**: 家族で共有するアカウントを使う（個人のデータが混ざる問題はこれで解消）
- **見守り**: いったんスコープ外
- **家電**: 部屋ごとに照明・エアコン・テレビを操作したい。機器はまだ決めていない

### 家電操作の方式案

| 案 | 構成 | 長所 | 短所 |
|---|---|---|---|
| **A. SwitchBot（推奨）** | 部屋ごとに赤外線ハブ（リビングは温湿度センサー付きの Hub 2、他の部屋は Hub Mini）。[SwitchBot API v1.1](https://github.com/OpenWonderLabs/SwitchBotAPI) を呼ぶ | 国内で入手しやすく、照明・エアコン・テレビの赤外線リモコンを学習できる。プラグ・カーテン・電球など対応機器が多く、拡張しやすい | クラウド API に依存する（1 日 10,000 回まで）。赤外線なので実際の状態（オン・オフ）は分からない |
| B. Nature Remo | 部屋ごとに Remo（または Remo nano）。Nature API を呼ぶ | エアコン操作の API が扱いやすい | API の制限が厳しい（5 分あたり 30 回）。赤外線以外の機器は少ない |
| C. Home Assistant | 常時動くサーバー（Raspberry Pi など）+ 各種ハブ | 機器・メーカーを問わず統合できる。ローカルで完結できる | サーバーの構築・運用が必要。家族向けには過剰 |

- 部屋ごとにハブが必要（赤外線はハブから家電へ直接届く範囲でしか使えないため）
- 端末側は **プロバイダー抽象**（`HomeProvider` インターフェース）で実装し、後から B・C に乗り換えたり併用したりできるようにする

### 端末に追加するコマンド（案）

| コマンド | 引数 | 内容 |
|---|---|---|
| `home.list` | なし | 部屋・機器・使える操作の一覧を返す（Muse が名前と機器を対応づけるため） |
| `home.control` | `room`, `device`, `action`, `params` | 例: リビング / エアコン / 冷房 / 26℃、寝室 / 照明 / 消灯、リビング / テレビ / 音量を上げる |
| `home.scene` | `name` | 「おやすみ」「お出かけ」など、複数の操作をまとめて実行する（SwitchBot のシーンを呼ぶ） |

- 部屋名・機器名の対応表（別名を含む。例:「電気」=「照明」）は端末の設定ファイルに持たせ、`device.guide` で Muse に説明する
- API トークンとシークレットはアプリ専用領域に保存し、ログには出さない

### 優先順位（暫定）
1. 会話・時計・タイマー
2. 家電操作
3. LINE
4. 音楽（Apple Music / Spotify。実機での検証が前提）

## 11. 決定事項（2026-12-23 追記）

- **家電は SwitchBot で確定**。対象は**リビング**（メイン照明は赤外線リモコン対応、エアコン、テレビ）。他の部屋は将来の拡張とする
- 優先順位は 10 章の暫定案で確定: 会話・時計・タイマー → 家電 → LINE → 音楽

### SwitchBot 導入手順（Echo の到着前に進められる）
1. リビングに **Hub 2**（温湿度センサー付き。後継機でもよい）を設置し、SwitchBot アプリに登録する
2. 照明・エアコン・テレビのリモコンを登録する。**登録できるならメーカーのプリセットを選ぶ**（理由は下の注意点）
3. 「おやすみ」「ただいま」などのシーンを作る（任意）
4. API トークンとシークレットを取得する（アプリのプロフィール → 設定 → アプリバージョンを 10 回タップ → 開発者向けオプション）
5. Mac から `GET /v1.1/devices` を呼び、機器 ID の一覧を取得できることを確認する

### SwitchBot API の注意点
- 赤外線機器の操作は `POST /v1.1/devices/{id}/commands`
  - エアコン: `setAll`（`温度,モード,風量,電源`）
  - テレビ: `turnOn/turnOff`、`volumeAdd/volumeSub`、`SetChannel`
  - 照明: `turnOn/turnOff`、`brightnessUp/brightnessDown`
- **リモコンを学習（DIY）で登録すると、操作は登録したカスタムボタンだけになる**。エアコンの温度・モード指定のような細かい操作を使うため、メーカーのプリセットで登録する
- 認証は token + secret + nonce + t（ミリ秒）による HMAC-SHA256 署名。1 日 10,000 回まで

### Echo 到着前に進める開発
- echo-muse をフォークし、mac で開発環境を整える（JDK、Android SDK、bash 版のトークン登録スクリプト）
- `HomeProvider` インターフェースと SwitchBot の実装、`home.list` / `home.control` / `home.scene` のコマンドハンドラー、単体テスト（署名生成・コマンドの組み立て。HTTP はモックする）
- タイマーコマンド `timer.set/cancel/list` と待機画面への表示

## 12. 実装状況（2026-12-23）

- フォーク: `AkiyoshiSatoshi/echo-muse`（upstream: `nuitsjp/echo-muse`）。作業ブランチは `feature/switchbot-home`
- mac の開発環境: Homebrew で `android-platform-tools` と `android-commandlinetools` を導入し、SDK は `/opt/homebrew/share/android-commandlinetools`。JDK 24 でビルドとテストが通ることを確認済み
- **家電操作（SwitchBot）を実装**
  - `app/.../home/SwitchBotClient.kt`: API v1.1 クライアント（HMAC-SHA256 署名、機器・シーンの取得、コマンド送信）
  - `app/.../home/HomeControl.kt`: `home.list` / `home.control` / `home.scene` の処理。機器名の正規化と曖昧さの検出、エアコン設定の記憶（`files/home/ac_state.json`）、機器一覧の 10 分キャッシュ
  - `app/.../home/HomeSettings.kt`: トークンとシークレットを `files/home/switchbot.json` に保存
  - 機器名は SwitchBot アプリで付けた名前をそのまま使うため、端末側に対応表は持たない（例: 「リビングのエアコン」「リビングの照明」「リビングのテレビ」と命名する）
- スクリプト
  - `scripts/switchbot-devices.sh`: mac から資格情報を確認し、機器とシーンの一覧を表示する（Echo がなくても使える）
  - `scripts/set-switchbot.sh`: ADB 経由で端末に資格情報を登録する（`--clear` で削除）
  - `scripts/set-sdk-token.sh`: `set-sdk-token.ps1` の mac 版
- 対応ハブ: Hub Mini / Hub 2 / Hub 3 / Hub Plus（API は同じ。Hub Mini には温湿度センサーがない）
- 次: タイマー（`timer.set/cancel/list` + 待機画面への表示 + アラーム音）

## 13. 検討中: 毎朝のニュース読み上げ（2026-12-23）

- 要望: 毎朝 6:00 に、今日のニュースをいくつか選んで読み上げる
- 実現方法（案）: **端末側で時刻を管理し、Muse に依頼して、返答を音声で再生する**
  1. 端末の AlarmManager で 6:00 に起動する（Muse 側の定期実行機能には頼らない）
  2. SDK の `chat()` で Muse に「今日の主要ニュースを 3 件、各 2〜3 文で」と送る。Muse が Web で調べて要約する
  3. SDK の `streamTts()` で返答の音声（Muse の声）を受け取り、AudioTrack で再生する。字幕を待機画面に表示する
- SDK（muse-gadget-android v0.1.0）に `sendChat` / `chat` / `streamTts` があることを確認済み。echo-muse ではまだ使っていないため、実機での検証が必要
- タイマーと共通のスケジューラー（AlarmManager + 永続化）の上に「定時ルーチン」として実装する。将来、天気・予定・ゴミ出しなどを加えられる
- 未決: 曜日、件数とジャンル、音量、停止方法、天気・予定を一緒に読むか

### Muse 経由での定時ルーチン管理（2026-12-23 検討）
- **可能**。端末に `routine.add` / `routine.list` / `routine.update` / `routine.remove` コマンドを公開し、Muse が会話から呼び出す（家電操作の `home.*` と同じ仕組み）
  - 例:「平日の朝 7 時に天気と今日の予定を教えて」→ Muse が内容を確認してから `routine.add` を呼ぶ
- ルーチンのデータ（端末の `files/routines.json` に保存）

  | 項目 | 例 |
  |---|---|
  | `name` | 朝のニュース |
  | `time` | `06:00` |
  | `days` | `mon,tue,wed,thu,fri` または `daily` |
  | `type` | `ask_muse`（Muse に依頼して読み上げ）／ `home_scene` / `home_control`（家電）／ `chime`（音だけ） |
  | `prompt` / `scene` など | 「今日の主要ニュースを 3 件、各 2〜3 文で」 |
  | `volume` | 30（省略時は現在の音量） |
  | `enabled` | true |

- 安全策
  - 登録の前に Muse が内容を読み上げて確認する（`device.guide` で指示）
  - 上限は 20 件、同じ時刻に重複させない
  - 端末の画面でもルーチンの一覧・オンオフ・削除ができる
  - 停電などで時刻を過ぎた場合、15 分以上遅れたら実行しない
  - 家電操作のルーチンは、作成・実行時に画面へ表示する

## 14. 実装状況: タイマーと定時ルーチン（2026-12-23）

- `schedule/ScheduleBook.kt`: タイマー（最大 10 件、最長 24 時間）とルーチン（最大 20 件）の管理、検証、保存（`files/schedule.json`）、実行時刻の判定（1 日 1 回、15 分以上遅れたら実行しない、作成時に今日の時刻を過ぎていれば翌日から）
- `schedule/RoutineExecutor.kt`: ルーチンの実行（`ask_muse` / `home_scene` / `home_control` / `chime`）。音量の一時変更と復元、失敗時は画面に警告を出してチャイムを鳴らす
- Muse 向けコマンド: `timer.set` / `timer.list` / `timer.cancel`、`routine.add` / `routine.list` / `routine.update` / `routine.remove`。`device.guide` で「登録・変更・削除の前に内容を読み上げて確認する」よう指示している
- 待機画面: タイマーの残り時間を時計の下に表示する。鳴動中・読み上げ中は全画面に「タップで停止」を表示する（「Hey Muse」でも止まる）
- アラーム: 新しいアラーム音を追加。最長約 1 分鳴らす
- `ask_muse` は SDK の `chat(voice = true)` → `streamTts`（MP3）→ `AndroidSoundPlayer` で再生する。**実機・実際の Muse では未検証**
- 動作の優先順位: 会話中に時刻が来たルーチンは会話の終了を最大 5 分待つ。タイマーが鳴ると読み上げ中のルーチンは中断する
- テスト: 49 件（家電操作 19、スケジュール 12、ルーチン実行 5、既存のコマンド・権限・VM 復旧 13）がすべて成功

## 15. 実装状況: Google カレンダーの予定表示（2026-12-25）

- 方式: Google カレンダーの **iCal 形式の限定公開 URL** を端末が直接読む（読み取り専用）。Google へのログインは不要で、予定は Muse に送らない
- 待機画面: 右半分を予定のパネルにし、今日から順に入るだけ表示する（入らない分は「ほか n 件」）。タップすると 1 週間分の一覧を開き、1 分操作がなければ閉じる。キャラクターは時計の下に小さく表示する
- 焼き付き防止: 30 秒ごとに数ピクセルずらし、5〜10 分ごとに時計側と予定側を左右で入れ替える（重ならないようフェードして切り替える）
- 更新: 15 分ごと（失敗時は Wi-Fi の接続を待って 5 秒後に 3 回、以後は 2 分ごとに再試行し、取得済みの予定は残す）。一覧を開いたときと、Muse との会話が終わった 5 秒後・45 秒後にも更新する
- `calendar/IcsParser.kt`: iCal の解析。繰り返し（日・週・月・年、間隔、回数、終了日、第 n 曜日）、個別の変更・取り消し、終日・複数日、タイムゾーンに対応
- `calendar/CalendarFeed.kt`: URL の保存（`files/calendar/feeds.json`、最大 5 件）と取得。URL はパスワードと同じ扱いで、ログに出さない
- 登録: `scripts/set-calendar.sh`（`--clear` で全削除）
- Muse の休止中は全画面の案内をやめ、時計・予定・タイマーを表示したまま、キャラクターの位置に「Muse は休止中です」と復帰方法を出す
- 予定の追加・変更・削除は、`device.guide` で「内容を読み上げ、話者の承認を得てから実行する」よう指示している。定時ルーチンからの変更は禁止。ただし Muse は `device.guide` を必要なときしか読まず、実機では確認なしに実行された。**承認は Muse アプリの権限設定（Google カレンダー連携を毎回確認にする）で必須にする**（作成・変更・削除の前に承認依頼が出ることを確認済み）
- 予定の追加・参照は、Muse 側の Google カレンダー連携で行う（実機で追加を確認済み。端末側の実装は不要）
