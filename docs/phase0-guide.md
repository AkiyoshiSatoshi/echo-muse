# フェーズ 0: Echo Show 5 第2世代を LineageOS 化する手順（macOS）

> **最重要**: 作業が終わるまで **Fire OS を起動しない**（起動すると保存済みの Wi-Fi に自動でつながり、更新が進む）。
> 電源を入れるときは、毎回ボタンを押しながら fastboot / TWRP で起動する。
> fastbrick の実行中は **電源と USB を絶対に抜かない**。

## 準備するもの
- Echo Show 5 第2世代本体と純正の電源アダプター
- **データ通信に対応した** USB ケーブル（Echo 側は micro USB。充電専用ケーブルは不可）
- Mac（`adb` / `fastboot` は導入済み）
- ダウンロード
  - **amonet-cronos v2.0.2**（`amonet-cronos-v2.0.2.zip`）: [XDA スレッド](https://xdaforums.com/t/unlock-root-twrp-unbrick-amazon-echo-show-5-2nd-gen-2021-cronos.4772596/)の最初の投稿から手動でダウンロードする（ログインが必要な場合あり）。`downloads/amonet/` に置いて展開する
  - **LineageOS 18.1 cronos v0.6**: `downloads/lineage/lineage-18.1-20261101-UNOFFICIAL-cronos.zip`（ダウンロード済み。SHA-256 `45f5464ca6ec8b518a66d916de87d8865b73f03c77a487d21155cadcdfe9fa22`）

---

## ステップ 1: アンロックできるか確認する（読み取りのみ・安全）

1. Echo の電源ケーブルを抜く
2. **音量ダウン + 音量アップ + プライバシー（マイクオフ）ボタン** を同時に押したまま電源ケーブルを差す
3. fastboot 画面が出るまで押し続ける
4. USB で Mac とつなぎ、次を実行して**出力をすべて Claude に貼る**

```sh
fastboot devices
fastboot getvar product
fastboot getvar lk_build_desc
fastboot getvar unlocked
fastboot getvar all 2>&1 | head -60
```

5. 出力を確認するまでは `fastboot reboot` しない（再起動すると Fire OS が立ち上がるため）。電源ケーブルを抜いて待つ

→ Claude が XDA スレッドの情報と照合し、**fastbrick を実行してよいか判断する**。対応していない bootloader で実行するとブートループや文鎮化の恐れがある。

## ステップ 2: アンロック（fastbrick）※ステップ 1 で OK が出てから

```sh
cd downloads/amonet/amonet-cronos-v2.0.2   # 展開したフォルダ
# fastboot モードで接続した状態で
./fastbrick.sh
```

- 確認を求められたら指示に従う。数分かかる。**終わるまで何も触らない**
- 完了すると自動で TWRP（リカバリー）が起動する
- 以後の TWRP の起動方法: 電源を抜く → **音量アップ** を押しながら電源を差す

## ステップ 3: 純正 Fire OS のバックアップ（推奨）

R0rt1z2 は「元に戻したくなったときのために純正のバックアップを取ること」を強く推奨している。手順はスレッドの指示に従う（TWRP からバックアップを取り、Mac にコピーする）。保存先は `backups/`（git 管理外）。

## ステップ 4: LineageOS のインストール（TWRP から）

```sh
adb devices -l
adb shell getprop ro.twrp.version        # 3.7.0_9-0 であること
adb shell twrp wipe cache
adb shell twrp wipe data
adb push downloads/lineage/lineage-18.1-20261101-UNOFFICIAL-cronos.zip /sdcard/update.zip
adb shell twrp install /sdcard/update.zip
```

- エラーや `assert failed` が出たら**再起動せずに止めて**、Claude に出力を貼る
- 成功したら `adb shell rm /sdcard/update.zip && adb reboot`
- 初回起動には 1〜2 分かかる。画面に「USB デバッグを許可」が出たら「常に許可」で許可する

## ステップ 5: OS の初期設定

```sh
adb shell getprop sys.boot_completed        # 1 なら起動完了
adb root
adb remount
# 国コード JP を固定する（cmd wifi force-country-code は再起動で消えるため使わない）
adb pull /system/vendor/build.prop backups/lineage-vendor-build.prop.orig
adb shell "grep -q '^ro.boot.wificountrycode=' /system/vendor/build.prop || echo 'ro.boot.wificountrycode=JP' >> /system/vendor/build.prop"
adb push scripts/gpio-privacy-button.kl /system/usr/keylayout/gpio-privacy-button.kl
adb shell chmod 644 /system/usr/keylayout/gpio-privacy-button.kl
adb shell pm list features | grep -i bluetooth   # bluetooth_le が出るか確認
adb reboot
adb shell cmd wifi get-country-code         # 再起動後に JP と出ること
```

- `adb root` には、開発者向けオプションの「ルート権限でのデバッグ」をオンにする必要がある
- `android.hardware.bluetooth_le` が一覧に**出なければ**、Muse アプリとの BLE ペアリングができない。出力を Claude に貼れば修正手順を用意する（`/vendor/etc/permissions/` への宣言ファイルの追加で対応する見込み）
- ここで初めて Wi-Fi に接続してよい（LineageOS の設定画面から接続する）

## ステップ 6: Echo Muse のインストールとペアリング

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n jp.nuits.echomuse/.ui.MainActivity   # 初回起動。マイクと位置情報を許可する
adb shell appops set jp.nuits.echomuse SYSTEM_ALERT_WINDOW allow   # 再起動後に自分で画面を開くために必要
scripts/set-sdk-token.sh --open-pairing                     # トークンは伏せて入力する
```

その後、スマホの Muse アプリで Settings > Devices > Developer mode > **Allow community devices** をオンにし、＋ から `MuseGadgetXXXXXX` を選ぶ。

## 困ったとき
- 再起動や停電のあと、ホーム画面のままで Echo Muse が開かない: 設定の「他のアプリの上に重ねて表示」で Echo Muse を許可する（上の `appops` コマンドと同じ）
- USB には見えるのに `adb devices` が空（macOS）: `adb kill-server && ADB_LIBUSB=1 adb start-server` で libusb 方式に切り替える
- fastboot が認識されない: ケーブルを替える（データ通信対応か）、Mac 本体のポートに直接挿す、`fastboot devices` を再実行する
- 判断に迷ったら、**先に進まずに**画面の表示とコマンドの出力を Claude に共有する
