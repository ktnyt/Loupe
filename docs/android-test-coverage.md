# Android計測テストの実行条件

GitHub Actionsではホスト回帰・JUnit・Lint・整形（`verify-host`）、APK作成（`verify-build`）、4台のエミュレータの起動を並行して行う。各台は `verify-build / build` の `Upload debug APKs attempt <番号>` が成功すると、本体と計測用のDebug APKを取得する。`settings` は本体の検査後にビルド全体の成功を確認し、同じビルドで作ったRAW実験版と配布版の検査用APKも取得する。更新前後のAPKには同じ一時鍵を使う。

成果物はワークフローの実行IDとビルドの試行番号で区別し、導入前にコミットと各APKのSHA-256を照合する。検査ジョブだけを再実行するときはアップロード工程名に残した番号を使い、成功済みのビルドを再利用できる。成果物の期限が切れた場合はワークフロー全体を再実行する。

Android SDKのうち、NDKとCMakeはバージョンごとに、エミュレータとAPI 35のシステムイメージは月ごとにキャッシュする。復元後も `sdkmanager` で対象パッケージを確認し、取得失敗時は1回再試行する。保存はホスト検査と `ranking` のジョブだけで行う。AVD、署名鍵、検査用の写真やAPKは環境キャッシュに含めない。

[CIの合成モード一覧](../tests/ci-android-modes.txt) を次の4区間に分け、区間ごとに空のAndroid 15エミュレータで上から順に実行する。各区間は次の区間の先頭の直前までを含む。

| 区間 | 先頭 | 仮想ディスク |
|---|---|---|
| `ranking` | 一覧の先頭 | なし |
| `sharing` | `album-tags` | なし |
| `camera` | `camera-pilot-usb-launch` | あり |
| `settings` | `sheets` | あり |

`settings` は一覧の末尾まで実行し、続けてRAW実験版で `raw-edit-full`、合成データを作った本体を上位versionCodeの配布版に更新し、データ保持を確認してから `diagnostic-local-export` と `raw-edit-diagnostics` を検査する。`verify` はホスト検査とビルド、4区間すべてが成功したときだけ通過する。写真オリジナル、カメラ、サービスの認証情報は使わない。

CIではAndroid SDKの `system-images;android-35;google_apis;x86_64` とXvfb上のMesaによるソフトウェア描画（`-gpu host`）を使い、SurfaceFlingerのGLES情報を記録する。手元では既定の `-gpu swangle` を使う。 `:app` と `:raw-experiment` それぞれの `assembleDebug` と `assembleDebugAndroidTest` を実行してから `bash tests/ci-android-instrumentation.sh` を実行する。区間を指定する場合は上表の区間名を引数にする。配布版の検査には同じ署名のRelease APKと `LOUPE_VERIFY_RELEASE_RAW=true` が必要。従来の2分割用の引数 `before-camera` と `camera-onward` も利用できる。Apple siliconでは `LOUPE_INSTRUMENTATION_IMAGE='system-images;android-35;google_apis;arm64-v8a'` を指定する。既定ポート5580を使用中なら `LOUPE_INSTRUMENTATION_PORT` に空いている偶数ポートを指定する。

合成モードの一覧は実行順。共有履歴とカメラ資格情報の再起動確認ではseedからverifyへ進み、USBの選択状態は最後に既定へ戻す。UIを計測するモードへ幅400dp・文字倍率1.0を渡す。`camera-pilot-ble-diagnostics` では、検査用APKへの権限付与後にBLEの事前検査で保存する診断項目を合成入力で検証する。CIは、adbが終了値0を返し、標準出力にPASSを示す結果が1件あり、最後にAndroidの結果コード `-1` が1件あることを確かめる。`camera-history-migration` では結果の行全体を、`confidence-store`・`camera-ledger`・`camera-ledger-teardown` では行の先頭を、モード固有の文言と照合する。標準エラーは判定に使わず、読み返せるように出力する。[ホスト回帰テスト](../tests/test-ci-android-instrumentation.py)では、adbの応答を差し替え、同じ判定処理をエミュレータなしで実行する。

CIは各モードを空の標準入力で実行し、モード一覧の読み取り口を子プロセスに渡さない。成功した行の順序・件数・引数を設定一覧と照合し、一致しなければ失敗とする。別枠の `raw-edit-full` は必須で、一覧の件数には含めない。

`burst-gap-millis numbered true` は、キーボード操作、保存失敗後の再試行、番号なしJPEGの再索引と古い選択の無効化を確認してから、連写番号付きJPEGのキャッシュ、一覧と復元を検査する。CIは番号付きグループを開いて戻った後の成功メッセージを必須とする。

SDの取り込み履歴は、JVMの `CameraImportHistoryPlanTest` で本番の判定を呼び、既知4,800件と新規2件の識別、削除・競合、修復後のサイズと保存先の一致を確認する。`camera-pilot-import-history` ではAndroidの合成プロバイダから取得した保存先を同じ判定に渡し、公開済み・保留中・ゴミ箱・該当なしの違いを確認する。問い合わせ拒否、フォルダ、再試行もAndroidで検査する。

`storage-contracts` は、履歴移行、信頼度、取り込み台帳、台帳の後片付け、インデックス、外部アルバムの保持、タグ、自動タグの8件をこの順で同一プロセスで検査する。各検査は専用の合成データを使い、個別のモード名でも実行できる。開始時に `storage_check`、成功時に検査結果を出力し、失敗した時点で停止する。CIは最終結果に含まれる8件の名前と順序を照合する。CPU時間の計測単位は8件の合計。再起動や初回起動、画面のライフサイクルを検証するモードは含めない。

`removable-album-persistence` は更新世代の変化、再照会時のカード変更・取得失敗と削除後の保持期限を確認する。`removable-album` は仮想SDを実際にアンマウント・再マウントし、最終削除時に一覧から消えなければ、MediaStoreと索引の件数、保持期限までの時間、再認識状態と走査結果を出力する。

`viewer-screen` と `tag-detail` のスワイプは、テストスレッドの実行間隔に左右されないよう、144ミリ秒分のタッチイベントをAndroidの入力経路に送る。`generation-indicator` は、状態メニューにフォーカスが移ってから戻る操作を行い、写真画面に戻ってから生成を完了させる。通知と操作部の位置は実際の画面で確認する。

`ep7-wifi` では、SD設定と、表示条件を満たす場合のWi-Fi識別ダイアログについて、対象の文言を含むウィンドウがフォーカスを得るまで最長5秒待つ。操作を繰り返さず、期限内に確認できなければ失敗とする。

`camera-ledger-teardown` は `camera-ledger` の直後に実行する。合成データ用にアプリの非公開領域に作った実際のSQLiteデータベースを使い、最初の削除を失敗させても後続のデータベースが削除されることを確かめる。検査本体が例外やエラーを出したときは、その失敗が主例外のまま残り、後片付けの失敗も記録されることを確かめる。後片付けだけが失敗する場合と、すべて成功する場合も検査する。

`RawEditInstrumentation` の `full` はEGLの色・向き・比較表示に加え、合成DNGのデコード、原寸タイル、JPEG保存と中止を検査する。本体の `photo-storage-import-guard` は、移動が取り込み履歴を更新する間だけ、新しい取り込みを止めることを確かめる。`diagnostic-failures` は合成エラーを使い、クラッシュや保存失敗の記録と、個人データを出力しないことを検査する。

`tag-confidence confidence_rebuild_delay_ms both` では、学習と取消の操作を済ませたあと、通常時と画面再構築を12秒遅らせた場合の両方で、解析中の進捗表示（6/12）と画面遷移を確認する。各回で別のタグを作成し、ワーカーを個別に停止・再開する。単独で調べる場合は `both` に代えて `0` または `12000` を指定する。

`album-tags` と `library-navigation` はそれぞれ、空のAVDに合成JPEG 72枚と24アルバムを作り、実際の索引を使う。後者は `library-tabs` と `gallery-position` で写真と索引を共有し、画面は個別に起動する。いずれも `libraryFixture true` を指定して単独でも検査できる。セル8／上端-37px（アルバム）とセル27／上端-49px（3列の写真一覧）の位置復帰、アルバムと写真のセルから開いたビューアとタグ画面の往復、索引を再読込したあとの位置を検査する。CIは素材不足で検査が省略された場合に失敗する。各モードの終了時に作成した写真を削除し、索引を更新する。

`media-observer-lifecycle` は開いている一覧の通常更新と、Activityの破棄後に届くMediaStore通知と更新処理が再実行されないことを確かめる。

`import-latency`、`import-deferred`、`import-interruption`、`import-pause-interruption` は、合成RAWを使って新規入力の表示と中断を確認する。処理速度を比較する場合は、端末、画面、画像、診断の条件をそろえて測定する。[取り込みから一覧反映まで](diagnostics.md#新規取り込みから一覧反映まで)

`sd-import-latency` は書き込み可能な副ストレージを備えた専用 AVD で、合成 JPEG の MediaStore 公開、一覧索引の適用、実際のハードウェアフレーム提出を検査する。メタデータ解析を止めた状態で新規写真が写真一覧とアルバムの表紙に描画され、解析の再開後に重複せず索引へ移ることを確認する。索引の更新が反映された場合、変更がなく走査を省いた場合、書き込み中に失敗して前の索引が残った場合を区別できることも確かめる。保存済みの索引から写真一覧を表示し、絞り込みで写真が0件になった場合も実際の一覧反映が記録されることを確認する。通常ログの回転とキューの飽和を発生させ、保持記録の ZIP 出力、外部保存先の検証前後、記録を無効にした後の扱いも確かめる。`sd-import-latency-restart-seed` と `sd-import-latency-restart-verify` はこの順に別プロセスで実行し、保存済み観測を出力できることと、写真との対応付けが復元されないことを検査する。実際の SD カードの選択や取り込み時間は実機で別に測る。

`camera-pilot-sd-usb-reprobe` はUSB機器を接続していない専用エミュレータで、手動で開く操作と長押し、再認識の表示、USB許可の保留・拒否、フォルダ選択、取り込みとの排他を検査する。実機やUSBパススルーでは実行を拒否する。実際のUSB許可、マウント中のリーダーの取得と解放、カードの再認識と転送は別途実機で確認する。[SD再認識の契約](sd-usb-reprobe.md)

`thumbnail-cancellation` uses isolated synthetic MediaStore thumbnail reads to hold both image workers and check the gallery adapter. Rebinding removes obsolete queued work and cancels a running request without cancelling another cell. It checks the active FIFO, late result disposal, normal fallback, frame submission, memory-cache eviction, navigation and Activity destruction. Provider support for cancellation and flick-to-display latency are separate observations.

`foreground-preview-lanes` は専用AVDの合成検査。通常の一覧セルAが生成枠を取得し、読取専用providerで停止している間に、別キーBを実際の一覧セルから開く。Bの一覧表示用400pxメモリキャッシュだけを用意し、compact・source・オリジナルのキャッシュが空であることを確認する。直列版ではBが取得待ちに入り、Aの解除後に初めて実画像を描画しフレームを提出する。`expectedSerial=false` の候補版ではAの解除前の描画と提出を要求する。別の通常要求もAの解除を待つことを確かめる。専用クローンのrunnerも同じfixtureを含む。端末上の実写真や性能値は扱わない。

`foreground-preview-lanes` のCIは `expectedSerial=false` で予約ビューア枠の実描画を検査する。保存した直列版との対照は同じfixtureで `expectedSerial=true` を明示する。

`camera-pilot-staged-transfer` verifies synthetic staged publication, durable queue recovery and verified relocation. `camera-pilot-staged-transfer-ui` captures distinct intake/external-transfer states on a USB-free emulator. Its `ui_profile narrow` variant uses an actual 320dp display width and font1.3, then restores the previous display overrides. The `width 320` and `font 1.3` variants also cover 320dp/font1.0 and 400dp/font1.3. These checks never authorize physical USB refresh or original-card writes. Real-card intake, source-absent background continuation, destination identity and readback are separate device checks. See [the staged transfer contract](staged-sd-transfer.md).

## 手動移動と事前検証

ホスト検査の `move` は通常の4区間とは別の使い捨てエミュレータで、専用の仮想SDを用意する。検査専用のアプリIDは `jp.nano.rawgallery.sd162`。配布版と通常のDebug APKはこの検査には使わない。

```sh
./gradlew -I tests/isolated-move.gradle :app:assembleDebug :app:assembleDebugAndroidTest
bash tests/ci-android-instrumentation.sh move
```

`photo-storage` は現行・旧履歴、ORI、対象外と中断復旧を検査する。`photo-storage-archive` は原本の照合、候補順・容量、除外数、事前検証後に変わった候補の拒否を検査する。`photo-storage-legacy-folder` の `legacy_case success` は両方の履歴に残る写真の往復移動を含む。続く `legacy_case journal` は現行台帳の更新後、旧履歴の更新後、参照の更新後、原本の削除前後で中断し、同じ移動先で完了できることを確認する。移動の取り消しと参照が失われた場合の停止も検査する。通常のデバッグ用APKが必要なら、検査後に初期化スクリプトを外して再ビルドする。

## 専用の準備が必要なモード

| モード | 必要な準備と確認先 |
| --- | --- |
| `release-upgrade-seed`、`release-upgrade-verify` | 専用AVDで、デバッグ版に合成データを作り、同じ署名かつ上位versionCodeの非デバッグ版をデータ保持で上書きする。上書き後に写真・履歴・順位・タグ・暗号化された合成設定を照合する。[非デバッグ版への移行 #199](https://github.com/ktnyt/Loupe/issues/199) |
| `diagnostic-local-export` | 新規アプリデータの専用AVDに非デバッグ版と対応する計測APKを導入する。診断ファイルや永続URI権限がない状態から実行する。CIでは公開版と同じ非デバッグ設定で実行し、記録開始・停止、クラッシュとストレージの履歴、個人情報の除外、ZIP出力の失敗、システムのフォルダ選択先を検査する。[診断ZIPのローカル出力 #221](https://github.com/ktnyt/Loupe/pull/221) |
| `jpeg` | 読み取り許可のあるJPEG 3枚をMediaStoreに用意する。元データと表示用プレビューの照合を行う。 |
| `tag-lifecycle`、`related` | タグの付いた検査用写真を索引に登録する。`tag-lifecycle` は `DCIM/OMDS/`、`related` は同じフォルダにタグ付与済みの例と未判定の候補が必要。素材がない場合、`related` の合成画像によるモデル推論までは動くが、類似写真の選出やキャッシュ再読込は未検査。 |
| `camera-pilot-dual-slot-ui`、`camera-pilot-sd-swap`、`camera-pilot-sd-revision` | 合成カードでもテストコードが隔離APKのapplicationIdとエミュレータを要求する。通常の本体APKは起動時に拒否される。UIは400dp/1.0と320dp/1.3の既存手順で確認する。[二つのSDスロットの検証 #184](https://github.com/ktnyt/Loupe/issues/184)、[再挿入と保存済み判定 #166](https://github.com/ktnyt/Loupe/issues/166) |
| `burst-real`、`burst-gap-millis` の実RAW指定 | 承認済みのRAWコーパスを検査用領域に用意する。合成fixtureによる連写状態と区別する。[連写番号の検証](https://github.com/ktnyt/Loupe/blob/b7b917850eb45aa85dfe4352151071a89c61cc75/docs/design/burst-gap-millis/README.md) |
| `camera-benchmark`、`camera-pilot-wifi`、`camera-pilot-paired-wifi` | 実際のカメラへのWi-Fi経路、検査用の写真、ペア接続が必要。[ペア接続の契約](camera-paired-connection.md) |
| `camera-pilot-qr-status`、`camera-pilot-ble-advertisement`、`camera-pilot-ble-saved` | 実カメラの登録状態、BLE通知、無線接続条件を指定。合成QRやペアセッションの検査とは区別する。[BLE起動の契約](camera-ble-wake.md) |
| `camera-pilot-sd`、`camera-pilot-sd-source-diagnostic`、`camera-pilot-cleanup` | 参照元のSD、必要な読み取り許可、承認済みfixture、対応する既存試行の記録が必要。[カメラ取り込みの契約](camera-import-contract.md) |
| `gallery-screen-talkback`、`dashboard-talkback`、`ranking-result-talkback`、`talkback-status` | TalkBackを使用する実機手順。通常のラベル・状態の計測とは区別し、フォーカス・音声・ジェスチャーを確認する。[TalkBackの検査手順](development-workflow.md#talkbackを一時的に使う検証) |
| `amazon-retirement-seed`、`amazon-retirement-verify`、`amazon-retirement-viewer`、`amazon-retirement-controls` | ネットワークを無効にした、使い捨ての専用Debug AVDで `-e disposable-avd true` を指定する。seedは旧APK上で `-e consent absent`、`active`、`contradictory` のいずれかを明示し、各条件で別の空のAVDを使う。同じ署名の候補APKへデータを保持して更新し、保存済み履歴・暗号化された合成設定・容量整理への同意・旧タスクを照合する。viewerとcontrolsは合成素材による表示と操作を確認する。外部サービスへ接続せず、AVDは検査後もオフラインのまま停止する。[旧操作の廃止 #254](https://github.com/ktnyt/Loupe/issues/254) |
| `amazon-retirement-consent-write`、`amazon-retirement-consent-read` | オフラインの使い捨て専用Debug AVDで、同じ一意の `-e consent-run <ID>` と `-e disposable-avd true` を指定し、別々に起動する。旧Amazon Photosの整理が有効でなかった端末について、既存のe2同意と新規インストール後の同意の両方で、停止の設定保存と再試行が失敗しても、次のプロセスで容量整理が止まっていることを確認する。旧同意の引き継ぎ、有効化、他の保存障害も同じ検査で確認する。 |
| `e2-archive`、`e2-background`、`e2-large-original`、`e2-mixed-{backup,consent,restore}`、`e2-catalog-{publish,republish,restore,previous}` | 認証情報と隔離されたバージョニング有効の検査用バケットが必要。復元専用モードは発行したカタログまたは元の検査IDにも依存する。[e2接続試行](e2-android-pilot.md)、[実運用契約](e2-production-contract.md) |
| `e2-large-cache`、`e2-cleanup-boundary`、`e2-cleanup-product-{seed,sync,offline,restore,stop}`、`e2-cleanup-shared-{seed,denied,allowed,live,preview}` | `e2verify` や `e2fixture` の別APK、空のライブラリ、権限とユーザーの切り替え、各試行固有のIDが必要。サービスとの照合を含むモードには隔離バケットも用意する。[e2の実運用移行 #117](https://github.com/ktnyt/Loupe/issues/117) |
| `photo-storage-{archive-snapshot,archive-ui,inventory,inventory-ui,performance,ui,ui-run,ui-run-skipped}`、`photo-storage-{detach,abandon-detach}-{seed,absent,restored}`、`photo-storage-saf-{seed,verify}` | 書き込み可能な副ストレージを持つ専用エミュレータまたは検査用カードを使う。付け外し・SAF権限・別アプリ所有・移動性能はトリガーと順序をそろえる。[保存先と移動の検証](photo-storage-contract.md#検証)、[移動時間の計測](diagnostics.md#取り込み済み写真の保存先移動issue-162) |
| `RawEditInstrumentation` の `real`、`viewportUri`、個別の編集UIと開発用キャプチャ | 実素材を使う `real` または `viewportUri` には承認済みのRAWが必要。画面・入力状態まで確認する専用検査は、対象の実験APKと計測APKを用い、目的に応じた引数と画面条件を指定する。[RAW実験アプリの検証](cnt-look-poc.md#開発と確認)、[原寸表示と保存状態](raw-full-resolution-contract.md) |

CIの sharing 区間の最後に通信を切り、容量整理の停止を別プロセスで読み直す。Nano Bananaの取り消しも nano-cancel-write と nano-cancel-read で再起動をまたいで確認する。

手動計測では使い捨ての専用Debug AVDで `-e disposable-avd true` を指定し、 `share-selection-timing`（1万枚の一括選択から共有メニュー描画まで）と `e2-preview-growth`（未設定の保存先、合成画像で保存量と容量不足の判定を確認）を使う。

CIは settings 区間の最後に、使い捨てAVDで検証用の鍵で署名したRelease APKへ切り替え、合成データの引き継ぎを検査した後、アプリデータを初期化して `raw-edit-diagnostics` を実行する。既存の本体計測APKを使い、対象が非デバッグで診断設定が未変更であることを確認する。有効・無効で合成DNGの表示と読取エラーを試し、キューで待つ入力の中止、読み込み途中での記録開始とレコーダーの切り替え、ZIPの項目制限を検査する。実機上の待ち時間はこの検査の対象外。

本体の専用モードは、対象の入力を準備したあと、該当手順で `adb -s SERIAL shell am instrument -w -e mode MODE jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation` に必要な引数を渡す。端末の選定、実施記録、利用者データの取り扱いは[開発手順](development-workflow.md)に従う。

## 診断ログの書き込み時間を測る手動モード

`diagnostic-log-write-cost` は通常のCI一覧に含めない。起動中のActivityと診断recorderがない専用のオフラインAVDに、非デバッグの本体APKと対応する計測APKを入れる。実行前にホストで端末、APKとソースの対応を照合し、ホスト側にも実行の制限時間を設ける。

```sh
adb -s SERIAL shell am instrument -w \
  -e mode diagnostic-log-write-cost -e disposable-avd true \
  -e source-commit FULL_COMMIT_SHA \
  jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation
```

1スレッドで128バイトの固定ASCII文字列を診断イベントに渡す。診断OFFの32件、診断ONで20ms間隔の8件、間隔を設けない32件、2MiB上限の2KiB手前から回転する32件を実行する。各条件の1回目はウォームアップで集計から外し、その後に条件の順をずらして3回測る。診断ONの2回は末尾がファイルに見えるまで確認してから停止し、別の1回は投入直後に停止してキューの排出を待つ。

標準出力の `log_write_environment`、各 `log_write_trial`、`log_write_restore` はJSON。環境、試行順、呼び出しごとの経過時間と開始時点、ファイルで末尾を観測した時点または停止完了、行数と回転、記録された欠落カウンタと後片付けを保存する。末尾は1ms間隔を目安に最大5秒観測するため、値には読取りとスケジューリングの時間が含まれる。停止の値は設定保存とスレッドの終了待ちを含む。成功の判定では末尾の読み戻し、行順、保持上限、設定とファイルの分離を確認する。性能値による合否判定は設けない。

末尾の観測や停止に失敗した試行は失敗のまま扱う。停止したことを確認できた場合は、後片付けの前に残った行と欠落カウンタを読む。読み戻しが途中で止まった場合は、そこまで観測した件数と読み戻しの失敗を残す。停止を確認できない場合は読み戻せない理由を出力し、書き込み中のファイルを削除しない。末尾の行が欠けると、後続行に引き継がれる欠落カウンタから欠落総数を確定できない。

失敗時の出力を確認するときは、同じコマンドに `-e controlled-failure visibility-deadline` を加える。ローテーション条件を1回実行し、観測の制限時間を0msとして意図的に失敗させる。Androidの結果コードは `0`。試行のJSONで、元の観測エラー、最終行を含む32件の読み戻し、専用のファイルと設定の削除を確認する。集計には `outcome=pass` かつ `performance_sample=true` の試行だけを使い、失敗やウォームアップは含めない。実際の書き込みタイムアウトやログ欠落を起こす検査は別途必要。

ログと設定は試行ごとの専用ディレクトリと専用のSharedPreferencesへ書く。既存のログと設定を保持し、停止後に専用品だけを削除する。プロセス内の採番・欠落累計と停止済みrecorderの識別子は本体の停止処理に従い、初期化せずに計測プロセスを終了する。このモードは合成入力での診断書き込みを測る。元のContextへ戻すAPIがないImportLogの計測、実際のUSB取り込みや画面表示、端末の物理ストレージへの永続化は別の検証が必要。[Issue #257](https://github.com/ktnyt/Loupe/issues/257)
