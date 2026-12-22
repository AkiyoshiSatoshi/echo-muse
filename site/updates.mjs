// 更新は updates に1件ずつ追加。date は main への取り込み日時（ISO 8601、日本時間 +09:00）。
// commits は関連する実装コミットの SHA を古い順に列挙。同じ変更を複数の記事から参照できる。
// id は記事URLの一部。半角英数字とハイフンで重複しない名前を付け、公開後は変更しない。
// picture は layout.html 内の SVG シンボル ID または画像パス。
// kind は絞り込み、summary は一覧、body は本文のHTML、task は記事ごとの適用指示。
export const updates = [
 {
 id:'muse-gadget-android-sdk',
 date:'2026-12-22T06:28:05+09:00',
 commits:[
  '7d87cbcf364b1510db5992eb80c63ab96cba0765',
  '447781e1d2dffd34833b582a90a97f4d11cd53b2'
 ],
 picture:'#blocks',
 kind:'改善',
 title:'Muse との通信部分を共通配布にし、手元の更新を手軽に',
 summary:'Muse 側の変更で通信が不安定になったり接続できなくなったりした際、これまでは各自で通信プログラムを直す必要がありましたが、今後は Echo Muse 側で開発・検証した部品を配布します。手元で開発コストをかけずに、番号を書き換えるだけで対応できます。',
 body:`<p>Meta の AI「Muse」は日々アップデートされており、通信の仕組みが変わったときに通信が不安定になったり、接続できなくなったりする可能性があります。これまではそうした対応が必要になった際、Echo Muse を使っている皆さんがそれぞれの手元で複雑な通信プログラムを直して取り込む必要がありました。</p>
 <p>今回から、Muse との接続・通話・「Hey Muse」の呼びかけ検知といった通信プログラムの開発と検証は Echo Muse 側でまとめて請け負い、完成した部品として配布する形に切り替えました。</p>
 <h2>手間をかけずに最新の Muse へ対応</h2>
 <p>一度この変更を取り込んでおけば、今後 Muse 側の変更への対応が必要になったときや新しい機能を取り入れたいときも、手元の AI に複雑な開発や手直しをさせる必要はありません。配布された新しい部品の番号に切り替えるだけで、手軽に更新できます。画面のデザインや独自の機能など、自分の作りたいことだけに集中できます。</p>
 <h2>大事な更新が出たときだけ Muse がお知らせ</h2>
 <p>セキュリティに関わる修正や、そのまま使い続けるとつながりにくくなる変更が出たときだけ、Muse から更新のお知らせを受け取れるようにしました。普段の細かな改善のたびに通知が届くことはありません。</p>
 <p>この記事の「AI用プロンプト」をお使いの AI に貼り付けて反映すると、最後に <a href="https://muse.ai/" target="_blank" rel="noopener">muse.ai</a> へ送る案内文が表示されます。一度だけ Muse に伝えておけば、あとは毎日自動でチェックしてくれます。</p>
 <h2>そのほかの改善とご注意</h2>
 <p>Muse が用意した短い効果音や通知音を Echo のスピーカーから鳴らせるようになりました。また、一般的な Android タブレットやスマートフォン向けの部品も同梱しています。</p>
 <blockquote><strong>更新するときの注意</strong>
 <p>古いバージョンから更新したあと画面に「未ペアリング」と出た場合は、スマートフォンの Muse アプリからもう一度ペアリングし直してください。</p></blockquote>
 <h2>動作確認の範囲</h2>
 <p>Echo Show 5（第2世代 / LineageOS 18.1）実機で、ペアリング、「Hey Muse」の呼びかけとミュート切り替え、音声通話、効果音の再生、音量や音楽などの音声操作、および重要な更新が出たときの Muse からの通知（チャットと待機画面への表示）が動くことを確認済みです。Echo Show 5 以外の端末での実機動作は未確認です。</p>`,
 task:`Echo Muse の通信・通話・ウェイクワード実装を JitPack の muse-gadget-android（v0.1.0）へ移行し、sound.play・両 ABI 同梱・echomuse.health での sdk_version 公開に対応してください。手元で加えている UI・キャラクター演出・独自コマンド等のカスタマイズは維持してください。
・settings.gradle.kts に com.github.nuitsjp.muse-gadget-android グループ限定の JitPack リポジトリを追加し、app/build.gradle.kts で val museGadgetSdkVersion = "v0.1.0" を定義して media-rtc:$museGadgetSdkVersion・wakeword:$museGadgetSdkVersion・kotlinx-coroutines-*:1.11.0 へ切り替えてください。android.buildFeatures.buildConfig = true と defaultConfig の buildConfigField("String", "MUSE_GADGET_SDK_VERSION", "\\"$museGadgetSdkVersion\\"") を設定し、ndk.abiFilters、直接の okhttp / bcprov 依存、interopClasspath タスクは削除してください。
・app/src/main/java/jp/nuits/echomuse/{ble,protocol,rtc,video,wakeword}、jniLibs、native/、scripts/build_{opus,wakeword}.py、tools/interop/、upstream/、.agents/skills/muse-upstream-sync/、app/src/test/java/jp/nuits/echomuse/protocol/、app/src/test/resources/vectors/、mise.toml を削除し、AndroidAudioEngine.kt からは AndroidPcm24kTrack のみを削除してください。
・EchoMuseService.kt・CommandPermissions.kt・MediaControls.kt・MainActivity.kt を jp.nuits.muse.* API へ適合させてください。SavedPairing.pairingId、GadgetStateStore.refresh / wake / crashReports、AndroidPcm24kTrack.close()、委譲ラッパー（runtimeSoundPlayer）経由の AndroidSoundPlayer と soundPlayCommand（close() 後も CLOSED で固定せず再生成し、音声通話開始・制御セッション終了・アンペアリング・サービス終了時に停止）、Command / Parameter / JsonType / CommandFailure 契約への移行を行い、device.health を echomuse.health へ改名して応答 JSON に sdk_version（BuildConfig.MUSE_GADGET_SDK_VERSION）を含め、DEVICE_GUIDE_MD を 4,096 バイト以内で更新してください。旧 pairing.json 向けの自動補完フォールバックは実装しないでください。
・手元で独自コマンドを追加している場合は、system. / file. / device. / link. の予約プレフィックスを避けた名前と Parameter / JsonType で jp.nuits.muse.protocol.Command を定義し、成功時は結果ペイロードの JSONObject のみを返し（SDK が {"ok": true, "payload": ...} で包みます）、失敗時は CommandFailure(code, message, payload) を送出する形へ書き換えてください。
・CommandPermissions.Pending.retry が設定画面復帰後の CommandFailure（permission_required、unpaired、no_active_media_session、その他）を従来の日本語メッセージにマッピングすることを CommandPermissionsTest.kt で、コマンド登録一覧・echomuse.health の sdk_version（^v\\d+\\.\\d+\\.\\d+$）・CommandFailure 契約・SoundPlayer の close 後復帰を DeviceControlsTest.kt で検証してください。
・.\\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleRelease を実行し、Release APK 内に arm64-v8a / armeabi-v7a の libmuse_opus.so・libmuse_wakeword.so 計4ファイルが含まれることを確認してください。
・実装が既に適用済みの場合も含め、作業完了時の報告の最後に、新しい APK を実機へ入れたあと https://muse.ai/ のチャットへ一度だけ貼り付けて定期確認を登録するための以下の依頼文を、そのままコピーできる形で利用者に提示してください。
  「1日1回、Echo Muse が接続中のときに echomuse.health で現在の sdk_version を確認し、https://api.github.com/repos/nuitsjp/muse-gadget-android/releases?per_page=20 の公開リリース（draft・prerelease を除く）から現在の sdk_version より新しい SemVer リリースをすべて調べてください。各リリース本文の <!-- muse-gadget-release-meta --> 直後の JSON ブロックを読み、未適用のリリースの中に notify: true（reasons に security または protocol_compatibility を含む重要な更新）が1件でも含まれるときだけ、最新バージョン番号・summary_ja の理由・更新手順（未適用リリースに upgrade: "see_echo_muse_notes" が含まれれば https://echo-muse.dev/ の開発ノートのプロンプト適用、すべて "version_bump_only" なら app/build.gradle.kts の museGadgetSdkVersion 書き換えと再ビルド）をチャットと display.card で一度だけ知らせてください。Echo Muse が未接続のときや、notify: true の更新がない通常のアップデート時は一切通知しないでください。同じ最新バージョンについて重複通知もしないでください。登録とあわせて、今すぐ初回の確認も実行してください。」`
 },
 {
 id:'pairing-switch',
 date:'2026-12-20T06:57:50+09:00',
 commits:['c838e0e5b0713e920c6d81521ca56a35087da2af'],
 picture:'#pairing',
 kind:'改善',
 title:'再ペアリングと再接続をより安定に',
 summary:'別のアカウントにつなぎ直したとき前の人の表示が残る不具合を直し、混み合ったときの再接続も安定させました。',
 body:`<p>1台の Echo を別のアカウントでつなぎ直したとき、前の人のアバターや画面の通知が残ってしまう問題を直しました。</p>
 <h2>アカウントを切り替えたとき</h2><p>前の人のアバターや通知を消し、残っていた通話終了の連絡も整理します。古い接続のエラーが遅れて届いても、新しい接続に影響しません。</p>
 <h2>接続の更新が重なったとき</h2><p>ログイン情報の更新が同時に起きないよう順番に処理します。通信の返事が届かないまま同じ内容でやり直して失敗するのも防ぎます。</p>
 <h2>サーバーが混み合っているとき</h2><p>サーバーから待ち時間の指定があれば従い、指定がなくても少しずつ間隔を空けて再接続します。アカウントを切り替えたら待ち時間はリセットされます。</p>`,
 task:`再ペアリング時の状態管理と接続失敗時の再試行を改善してください。
・前の利用者の固定通知、アバターキャッシュ、通話終了の再送待ちを整理し、新しい利用者のデータを保護してください。
・古い接続の終了や認証エラーが切り替え後に届くケース、手動解除、同じ利用者のトークン更新をテストしてください。
・認証更新を直列化し、送信前の失敗と送信結果が不明な場合を区別してください。古い応答で新しい認証情報を上書きしないでください。
・VM 起動の共通の最小間隔と VM ごとの待ち時間を管理し、429・503 の Retry-After を考慮してください。
・並行実行、応答の欠落、長い待ち時間、再ペアリング後の待ち時間のリセットをテストしてください。`
 },
 {
 id:'vm-recovery',
 date:'2026-12-21T06:00:24+09:00',
 commits:['3ad98d7486c1fa4f5d2eb19801fd7fa355736d2a','55f73e6edbc4963ac9802f335999a9b10ebf0f6a'],
 picture:'#night',
 kind:'改善',
 title:'Muse が休止したら公式 Web から復帰',
 summary:'「Muse は休止中です」と出たら、スマホか PC で muse.ai を開いてください。つながり直すと自動で待機画面に戻ります。',
 body:`<p>Echo Muse に「Muse は休止中です」と表示されたら、スマホか PC で <a href="https://muse.ai/" target="_blank" rel="noopener">muse.ai</a> を開き、同じアカウントでログインしてください。Muse が動き出すと、Echo Muse が自動でつなぎ直します。</p>
 <h2>なぜ公式 Web を開くのか</h2><p>Echo をつないだままでも Muse 側が休止してしまい、Echo からだけでは起こせないことがあります。<a href="https://github.com/meta/muse-gadget-sdk/issues/701">Meta の公式開発キットでも同じ問題</a>が報告されています。</p>
 <p><a href="https://github.com/meta/muse-gadget-sdk/commit/781785734a5991f3ce74875c4de51aef50c6d888">2026年12月17日の公式記録</a>によると、サーバー側が Echo からの起動依頼を受け付けていないため、自動復帰ができない状態でした。</p>
 <p>公式 Web から開く手順は、Muse 側で問題が直るまでの一時的な対処です。解決が確認できたら、この開発ノートで改めてお知らせします。</p>
 <h2>つながり直せばそのまま待機画面へ</h2><p>Echo Show 5（第2世代）で、公式 Web を開いたあとに自動で再接続できることを確認済みです。つながると案内が消え、操作しなくても待機画面に戻ります。</p>`,
 task:`Muse の休止時には公式Webで復帰する手順だけを表示してください。
・接続対象の VM の vm_state が SUSPENDED の場合だけ、スマートフォンかPCで https://muse.ai/ を開き、ペアリングに使ったアカウントでログインするよう大きく表示してください。タイムアウトや HTTP 502 だけで休止と判定しないでください。
・既存の VM 起動要求と自動再接続は維持し、制御接続の登録が成功したら案内を消して待受に戻してください。ペアリングや対象 VM が変わったときは前の案内を残さないでください。
・復帰専用のチャット送信、音声再生、定期タスクの提案・設定依頼と関連する画面や処理があれば削除してください。
・実装が適用済みの場合も、利用者に「VM の休止対策だけを目的に、Echo Muse の接続を5分ごとに確認する定期タスクを Muse に設定していた場合は、そのタスクを取りやめて構いません」と案内してください。ほかの目的で使っているタスクは対象外です。タスクの変更は行わないでください。
・休止、通常の再接続、接続先や利用者の切り替え、再登録後に案内が消えることをテストしてください。`
 },
 {
 id:'media-controls',
 date:'2026-12-21T06:00:24+09:00',
 commits:[
  '2446ed5d916573faf0908003a376aa0dc70813de',
  'ae9933108294248935cec52d802c89d85e2536ed',
  '4f4532e206d88ec54ee9d54bfe5d82b1cfbea99d'
 ],
 picture:'#music',
 kind:'機能追加',
 title:'音量・明るさ・音楽を声で操作',
 summary:'「音量を30%にして」「画面を40%の明るさにして」「次の曲にして」と Muse に声で頼めます。',
 body:`<p>Echo Muse を画面に表示したまま、音量や画面の明るさをパーセントで指定したり、再生中の音楽を操作したりできます。</p>
 <h2>音量と画面の明るさ</h2>
 <p>「音量を30%にして」で音量を調整できます。追加の許可はいりません。</p>
 <p>「画面の明るさを40%にして」と頼むと、Echo 全体の明るさが手動設定に切り替わります。</p>
 <h2>音楽の再生と曲送り</h2>
 <p>音楽アプリで曲を流した状態で、「次の曲にして」「音楽を止めて」「今の曲は何？」と話しかけてください。再生の再開や前の曲へ戻ることもできます。</p>
 <p>Android の再生操作に対応した音楽アプリが対象で、使える操作はアプリによって異なります。アプリの起動や曲の検索には対応していません。</p>
 <blockquote><strong>初めて使うときの許可について</strong>
 <p>明るさの変更には「システム設定の変更」、音楽の操作には「通知へのアクセス」の許可が必要です。「通知へのアクセス」は再生中のアプリを見つけるためだけに使い、通知の中身を読んだり外に送ったりしません。</p>
 <p>許可が必要なときは設定画面が自動で開き、Muse が手順を声で案内します。許可して2分以内に戻ると頼んだ操作が実行され、許可せずに戻れば取り消されます。</p></blockquote>`,
 task:`音量・画面の明るさの調整と音楽アプリの操作を、Muse への音声指示で行えるようにしてください。
・音量と明るさは 0〜100 の整数で指定します。audio.set_volume は AudioManager でメディア音量を調整し、追加の許可は求めません。display.set_brightness は Settings.System.canWrite を確認し、端末全体の明るさを手動設定に切り替えます。
・MediaSessionManager で再生中のアプリを探し、MediaController で再生、一時停止、次・前の曲、曲情報の取得に対応してください。アプリの起動や通知本文の取得・送信は行いません。
・明るさには「システム設定の変更」、音楽操作には「通知へのアクセス」が必要です。未許可なら Echo Muse が前面にあるときに設定画面を開き、Muse に許可方法の音声案内を依頼します。
・同じペアリングで2分以内に許可して戻った場合だけ、保留した操作を一度実行し、結果を画面に表示してください。未許可や期限切れなら取り消します。
・範囲外の値、権限の有無、操作の重複、期限切れ、ペアリングの変更、再生セッションなし、未対応の操作をテストしてください。`
 },
];

// 下書きは公開用 HTML、RSS、JSON に含めない。
// main へのマージ時に date（日本時間 ISO 8601）と commits（実装コミット SHA）を記入して updates へ移す。
const unpublished = [];

// 各記事の指示に共通の前提と確認手順を添える。
export function commitUrl(sha){
 return 'https://github.com/nuitsjp/echo-muse/commit/'+sha;
}
export function promptFor(n){
 const references=n.commits ? `関連コミットをすべて読み、後続の修正も含めてこの記事に関係する変更だけを取り込んでください。
${n.commits.map(commitUrl).join('\n')}

` : '';
 return `Echo Muse（Echo Show 5 第2世代、LineageOS 18.1）の「${n.title}」について、手元のコードとテストを確認し、未適用の部分だけを実装してください。既存のカスタマイズは維持し、適用済みなら変更は不要です。

${references}${n.task}

Gradle Wrapper で testDebugUnitTest と assembleDebug を実行し、変更内容、テスト結果、未確認事項を報告してください。実機のインストールや権限の変更は行わないでください。`;
}
