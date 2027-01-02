# 診断ログ（Issue #15）

## 目的と契約

Issue #3の「5〜6枚でも数秒待つ」現象を原因から調査できるようにする。
高速化は行わず、5990ae7をrevertした従来のFIFO・2ワーカー・サムネイル先行順を維持する。
実装前の契約はIssue #15本文。ログ導入の完了をIssue #3の解決と扱わない。

Debugでは処理の診断記録が既定で有効です。Releaseでは既定で停止しており、利用者が処理の状況から開始・停止を選べます。選択は再起動後も保持します。
時刻はelapsedRealtimeNanos（単調増加）。session行のwall_msはJST等への換算に使う。ファイルが入れ替わるときは、新しいファイルの先頭に時刻とアプリ版を示す `clock.anchor` を書く。経過時間は同一セッション内のnsの差で求める。
session、seq、request、parent、threadで関連を追う。イベント書込み順は複数スレッドで前後するので解析時にnsで並べる。
写真はセッションごとの匿名ID。写真名・URI・パス・入力文字・例外メッセージ・認証情報は記録しない。

## 記録する境界

| 範囲 | イベント |
| --- | --- |
| 全4 Activity | create/resume/pause/destroy、touchの全actionとdispatch終了、key（文字キーの値は除外）、戻る |
| 共通ボタンとSheet | action.button、dialog.show/input（ボタン名や入力内容は記録しない） |
| 主画面 | 一覧・アルバム・連写・拡大・順位・共有等の画面構築、grid選択、burst.open/select |
| 非同期処理 | Mainのscans/images/actions、タグworker/analysis、Cloud/Sync、GalleryIndex、SyncJobのenqueue/start/end/fail/cancel |
| 連写hero/strip | image.request（burst ID・匿名写真ID・形式・要求サイズ）、memory hit/miss、post、bind、fail、failure_applied、discard |
| 全repository画像処理 | preview/sourcePreviewの呼出・生成枠または背景ロックの待ち/獲得・終了/失敗、compact/sourceキャッシュ有無、RAW inspect/extract、JPEG source、縮小、trim、decode |
| 連写hero描画 | image.draw、image.frame_commit（描画コマンドがGPUに提出されたフレーム）、取得不能時frame_unavailable |

`burst.open → 最初のheroのframe_commit`を初回表示の指標とする。
**frame_commitはディスプレイ走査完了ではない**。視覚的な初回表示との照合が必要なら画面録画等を併用する。bind、drawだけで実際の画面表示完了と断定しない。
後続の前後移動はimage.requestから測り、元のburst.openからの経過を初回表示として数えない。
repository の lock 待ちは、取得試行から前景の生成枠または背景ロックを得るまで。
cacheのhitはファイル対の存在を表す。破損して再生成された場合は後続のsource/compactイベントで判別する。

手動の容量解放では、原本の確認が完了した組ごとに `e2_space.verify` を記録する。復元一覧の読み込み開始から確認完了までの経過時間が `elapsed_ns`、一覧取得が `catalog_ns`、端末の原本と保管記録の照合が `local_ns`、取得した原本の再照合とプレビュー作成が `preview_check_ns`。各原本の取得と一時保存にかかった時間の合計が `download_sum_ns`。並行した時間が重複するため、これらの合計は経過時間と一致しない。削除の最終確認と実行は含まない。

## 保持と回収

アプリ内部の`files/diagnostics/events.jsonl`と`previous.jsonl`の2ファイル、各最大2MiB。
書込み待ちは最大2048行。I/Oは専用スレッドで行い、満杯時は操作を止めず破棄し、後続行のdroppedに累計を記録する。
書き込んだ行をflushし、アイドル時は次の行が届くまで待機する。記録先を開けた場合にだけ開始を確定する。停止成功は受付済みの行をすべて書き込んだ後に表示する。強制終了直前のキューは失われ得る。
保存失敗はlogcatのLoupeDiagnosticにwriter_failedを出し、保存を停止する。

処理中に捕捉した例外は `operation.exception` イベントに固定の工程名、結果、例外クラスを記録する。例外本文、原因の連鎖、スタック、資格情報、URIは記録しない。RawEditLogは従来どおりdebugの描画計測用logcatを使う。

RAW編集画面が入力画像の読み込みを受け付けると、記録中は `raw_edit.load.start` を残す。同じリクエストの `raw_edit.load.end` には、最初のプレビュー反映（`PREVIEW_APPLIED`）、画面に表示した読み込みエラー（`IO`、`NATIVE`、`MEMORY`、`RUNTIME`）、画面を離れたための中止（`CANCELLED`）のいずれかを残す。JPEGをRAW編集画面で開いた場合も対象になる。入力を選ぶ時間は含めない。経過時間は同一セッション・リクエストの `ns` の差で求める。プレビュー反映は画面への画像の設定を指し、描画の完了時刻は記録しない。

開始時のレコーダーにだけ結果を渡す。途中で記録を停止した場合、停止後に完了した処理の結果は残らない。詳細記録の停止中は個々のRAW読み込みの計測値を保存しない。RAW処理を開始・終了した際の概要は、他の操作と同様に直近の操作履歴の対象となる。詳細記録のZIPにはイベント名、セッション、連番、時刻、リクエストID、固定の結果だけを含める。

e2の復元先への書き出しに失敗した場合は、工程名 `e2.restore.export` で `operation.exception` を1件記録する。復元先の選択中止では記録しない。

順位の保存と補償は、失敗した保存試行ごとに `ranking.commit` または `ranking.restore` を工程名として記録する。例外が発生した場合は `operation.exception`、保存先が失敗を返した場合は例外クラスを持たない `ranking.persistence.failed` を使う。記録の結果にかかわらず、保存結果と補償の扱いは[順位保存の契約](ranking-persistence.md)に従う。

未捕捉例外が起きると、プロセスごとに最初の1件を `files/diagnostics/last-crash.json` に保存する。アプリ版（`version_code`）と例外クラスに加え、検証できた先頭フレーム（`frame`）、先頭8枠のうち検証できたフレーム（`frames`）、先頭1,024枠以内で最初に検証できた `jp.nano.rawgallery.*` のフレーム（`app_frame`）を記録する。検証できない最上位の例外クラスは固定値 `unknown` とし、他の項目は保存する。

フレームにはクラス、メソッド、行番号を記録する。クラスとメソッドは最大240文字の許可されたASCIIラベルに限る。クラスが許可範囲にあり読み込めることと、そのクラスにメソッドが宣言されていることを検査する。`<init>` と `<clinit>` はクラスを確認できれば固定のJVMラベルとして扱う。

スタックの取得中に例外やエラーが発生したときや、スタックが取得できなかったときは、フレームを空にして取得できた項目を保存する。原因例外（`causes`）はクラス名を最大8件記録し、循環や取得中の失敗があれば、そこまでに取得した項目を残す。例外メッセージ、ファイル名、写真名、URIは記録しない。

通常の診断キューやdebug設定とは独立した端末内保存で、同じプロセスの複数スレッドで未捕捉例外が発生した場合も最初の書込み試行が終わってから、各スレッドの元の例外を前のハンドラへ渡す。書込みエラーやプロセスの強制終了時には残らない場合がある。

USB取り込みの時系列は `files/import-log-v2.txt` とその3世代に保存する。logcatと同じ内容で、写真名・機器名・例外本文は含めない。debug版では `adb exec-out run-as jp.nano.rawgallery cat files/import-log-v2.txt` で最新世代だけを確認できる。旧 `import-log.txt` と `import-log.[1-3].txt` には平文が残り得るため、回収・共有の対象から除外する。

診断ZIPに含めるファイル名と項目は許可リストで定める。ImportLogの元ファイルは収集しない。

```sh
# 操作直後、プロセスを止める前に回収。画像やDBは取得しない。
python3 scripts/collect-diagnostics.py --output /tmp/loupe-diagnostics
python3 scripts/analyze-diagnostics.py /tmp/loupe-diagnostics/*.jsonl
```

複数端末がある場合はcollectに`--serial`。ファイルが流れた場合は再現し直す。
回収先は実行ごとに新しいディレクトリにする。JSONLとwriter-status.txtを確認し、droppedや破損行がある区間を完全な計測として使わない。
ローテーションで消えた開始イベント、強制終了直前、別プロセス、取得不能な描画は推測で補わない。

### 端末から診断ZIPを保存する

「処理の状況」→「診断記録」→「ZIPを保存」で、ダウンロードまたは端末内のフォルダを選ぶ。写真一覧を開くとクラッシュする場合は、対応するホームアプリでLoupeのアイコンを長押しし、「診断記録」を選ぶと、一覧を起動せずに同じダイアログが開く。保存したZIPは利用者が選んで共有する。

公開版では、詳細記録を事前に始めていなくても次の項目を確認できる。診断情報は写真、ファイル名、URI、例外メッセージ、端末やカードの識別子を含まない。

| ファイル | 読み取れること |
| --- | --- |
| `last-crash.json` | 保存できた直近のJava未捕捉例外。発生時刻、当時の版とAndroid API、スレッドの種類、最後に観測した画面、検証できたスタックフレーム、原因例外までの深さ、直前の操作を含む。ストレージの状態を観測していれば、その時刻と状態も含む。 |
| `process-exits.json` | Androidが保持する直近16回までの終了理由と時刻。Java・ネイティブのクラッシュ、ANR、メモリ不足、利用者による停止などを区別する。Androidにトレースが残る場合、最大4件の異常終了について、ANRのメインスレッドかネイティブのライブラリ名・相対位置を抽出する。終了したプロセスで記録できた版だけをその履歴に付ける。 |
| `operations.jsonl` | 主要操作と段階転送の時系列。詳細イベントやストレージ調査とは別に最大384件、128 KiBまで非同期で保存する。保存前にプロセスが終了すると末尾が欠ける場合がある。 |
| `recent-operations.json` | 現プロセスの直近30分から最大32件の工程と結果。過去7日以内に保存された別プロセスの直近の主要操作と重大な処理失敗も、それぞれの保存時刻・アプリ版とともに含む。主要操作を行ったときだけ非同期で保存し、書き込み間隔は3秒以上。保存前の終了で欠ける場合があり、直前の操作だけでは終了原因は確定できない。 |
| `report-context.json` | ZIP作成時点のアプリ版、Android API、ABI、メディア権限、アプリ保存領域の空き、メモリとネットワークの状態。 |
| `storage-now.json` | ZIP作成時点のUSB機器数・マスストレージ機器数、取り外し可能なボリュームの状態と、MediaStoreが返す対象メディアの行数。取得失敗や時間切れも記録する。`matching_rows`は指定したボリュームへの問い合わせにプロバイダーが返す行数。各行の所属はこの集計では検証しない。 |

### 操作と転送の時系列

`operation` はライブラリ、索引、取り込み、写真移動、クラウド、RAW、共有、生成、動画の主要工程で観測した `phase` と `result` を示す。同じ工程・結果は1秒以内の重複を省く。開始と結果が必ず対になるわけではない。`operations.jsonl` の `seq` はこのファイル専用の連番。各ファイルの同一セッション内では `ns` の差で経過時間を測る。プロセスをまたぐ場合は端末の時計変更に注意して `wall_ms` を参照する。

`transfer` は次の順で調べる。写真ごとの履歴ではない。非ゼロの `request` は起点と予約ジョブを結ぶ乱数で、同じジョブの再試行では共通。再予約、マウント、前景サービスには別の番号を使う。0は対応不明を示す。

- `INTAKE_END` は外部保存を指定したSD処理の終了時点。保存枚数とAndroid登録待ち枚数を記録する。成否は前後の `CAMERA_SD_IMPORT` で確認する。`MOUNT` はマウント通知の受信で、転送先の確定前に記録する。`storage.jsonl` のUSB接続・マウント観測と照合する。
- `SCHEDULE` から `ACCEPTED`、`EXISTING`、`REJECTED` までが予約処理。`SKIPPED` では見送った理由を確認する。`JOB_START` は実際の起動、`JOB_STOP` はシステムの停止通知、`SERVICE_START` は前景処理の開始を示す。
- `PROBE_START` と `PROBE_END` は初回の転送先確認。連続する成功は省き、失敗は記録する。後続の確認が失敗した場合も `PROBE_END.elapsed_ms` でその確認の所要時間を読める。`STEP` は処理結果の変化、`MOVE_FAILURE` は移動時の失敗理由と段階、`FINISH` は実行単位の終了を示す。終了だけで転送成功とは判断できない。
- `operations.jsonl` の `sd.import` は同じ `request` で一度のSD取り込みを追える。`START` からの経過時間は `elapsed_ms`、処理済み・保存済み・Androidの登録待ちは `processed`、`saved`、`pending`。登録待ちの開始・解消や処理中の節目を `PROGRESS`、再確認までの待機を `INDEX_WAIT` に記録する。`waits` は待機開始回数で、`delay_ms` は予定時間。処理が戻らない間は定期記録も進まない。
- `SCREEN_STOP` と `SCREEN_START` は取り込み画面が非表示になった時点と再び表示された時点を示す。画面の再作成でも記録される。`stage` は受理前後の確認（`ADMISSION`）、一覧取得（`LISTING`）、履歴照合（`CLASSIFY`）、候補の取り込み（`COPY`）、登録待ち（`INDEX_WAIT`）、再確認（`INDEX_RETRY`）、終了処理（`FINISH`）を示す。`since_progress_ms` は一覧取得の完了、履歴照合、写真・動画の読み書き、候補の処理などで最後に進捗を確認してからの経過時間。最初の進捗までは取り込み開始から計る。画面の表示・非表示や通知だけではこの時間をリセットしない。数値だけでは待機の原因や読み込みの停止を判定できない。
- `ITEM_FAILURE` は先頭から16件まで、候補の順番（`ordinal` は1始まり）、写真か動画か、失敗した処理と理由を示す。順番は再確認時にも保持する。別の取り込みでは順番が変わり得る。`failures` は記録上限を超えても件数を数える。ファイル名、URI、例外メッセージは含めない。
- 取り込み画面の中止操作は `STOP_BUTTON`、サービス破棄の通知は `SERVICE_DESTROYED`。終了時は `END` の `reason` と照合する。終了記録がない場合は、ログの保持範囲やプロセス終了の記録も確認する。
- `storage.jsonl` の `storage.reprobe.finish` が `UNSUPPORTED` のときは、`reason` で端末とAndroidのバージョン、USB機器、ボリューム構成、保存先のどの条件に合わなかったかを確認できる。過去の記録に `FIRMWARE` がある場合は、既知の書式に合う公開版番号だけを `firmware` に残して書き出す。ビルドフィンガープリントは出力しない。
- 転送再開時は、移動先の照会失敗（`TARGET_LOOKUP_FAILED`）、記録の矛盾や既存の登録（`TARGET_RECORD_CONFLICT`）、ファイルの残存（`TARGET_FILE_PRESENT`）、パスの確認失敗（`TARGET_PATH_UNAVAILABLE`）、原本を指す履歴の不一致（`TARGET_RECEIPT_CHANGED`）を区別する。いずれも原本を保持する。
- 公開後の履歴更新時（`stage=3`）も、移動先の行の取得、所有者、ゴミ箱、未公開状態、保存先の割り当て、行の同一性、版の差分を `MOVE_TARGET_DIAGNOSTIC` で区別する。
- 段階転送で検証済みの移動先を公開できなかった場合は、同じ `request` の `MOVE_TARGET_DIAGNOSTIC` と `MOVE_FAILURE` を照合する。`REVISION_MISMATCH` の `fields` は台帳に記録した更新世代（`pin_generation_modified`）や版情報のうち差があった項目名を示す。未公開の転送先を読み戻す前後で情報が変わった場合は、コピー中でも検証済みでも `READBACK_CHANGED` の `fields` に差分を残す。`is_pending` は公開状態の変化を示す。値は記録しない。文字列の境界が不明な場合は `version_text_ambiguous`、版を解釈できない場合は `version_unavailable` とする。`PUBLISH_SECURITY_EXCEPTION` は条件付き更新が拒否された場合、`PUBLISH_ZERO_ROWS` は更新件数が0件の場合を示す。どちらも原因や変更した主体までは特定できない。
- 同じ表示内容を別の実行で再確認した場合は `UNCHANGED` とし、表示中の状態に元の番号を保つ。`STATE` で状態の変化を、`BANNER_DRAW` と `DETAILS_DRAW` で各表示欄がその状態を最初に描画した時刻を確認する。画面に表示欄がない期間は描画記録がなく、描画はディスプレイへの反映を保証しない。

起動時の機器確認は別スレッドで行う。完了を待つ間にUSB切断などの新しい観測があれば、`last-crash.json` の `last_storage` はその観測を保持する。起動時の確認結果も `storage.jsonl` の履歴には残す。

詳細記録がオフでも、`storage.jsonl`には、起動直後に確認できた機器とボリュームの構成、Loupeのプロセスが受け取ったUSBの接続・取り外し、マウント状態の変化、写真索引を実際に走査した際のボリューム別の結果と件数が残る。詳細記録をオンにすると、走査の前後に観測した機器・ボリュームの構成も確認できる。カードは匿名の番号で示す。番号は履歴ではセッション内、`storage-now.json`ではそのスナップショット内で有効。両者の番号やUSBとの物理的な対応は同一視できない。実際の走査で見つかったボリュームの不一致は `rows_wrong_volume` に記録する。写真一覧が扱う動画も件数に含む。最新384行・128 KiB以内をイベントログとは別に保持する。アプリが停止していた間の接続や、終了直前で保存が間に合わなかった観測は欠ける場合がある。

取り外し可能なボリュームの走査で、MediaStoreのバージョンが同じまま更新世代が変化し、行の取得に成功した場合は、そのボリュームを一度だけ読み直す。`storage.jsonl` の `storage.media_query` には試行ごとに結果を残す。最初の `validation` が `generation_changed` で、再照会の `query`（行の取得）と `validation`（版と世代の照合）がともに `complete` なら、後の結果で削除を判定する。`validation` だけが `complete` でも、`query` が `null_cursor` や `wrong_volume` なら正常な0件とは扱わない。再び世代が変化した場合は走査完了と扱わない。バージョンの変更や再照会の失敗時には最初の行を再利用しない。

取り込み画面を開くと `storage.reprobe.open`、再認識を要求すると `storage.reprobe.request` を記録する。再試行は新しい `request` を使い、`import_open` で元の操作と結ぶ。同じセッションと要求番号で `claim_start`、`claim_result`、`release`、`finish` を照合する。取得開始から30秒間は画面を閉じた後も最新の要求に `storage.reprobe.mount` を関連付ける。`admitted` は開始時に確認したカードとの一致を示す。時間内の通知だけでは再認識との因果関係は確定できない。詳細記録の `index.storage_changed` は索引更新を取り消したことを示す。再走査の確定は後続の `index.published` で確認する。

従来の `events.jsonl`、`previous.jsonl`、プレビュー準備・SD取り込みの記録も、それぞれの保存条件と上限に従ってZIPに含める。保存先の選択を取り消した場合はファイルを作らない。保存先を選んでいる間にプロセスが終了した場合は、アプリを開いて保存し直す。

従来の `frame` だけを含む要約も扱う。ZIPを組み立てるときは、検証できた最上位の例外クラスか固定値 `unknown` を含む要約を対象とする。フレームのクラス・メソッドと原因例外のクラスも検査する。端末内に記録されていても、たとえば `org.json.JSONException` はZIPの `causes` から省かれる。アプリ版と行番号は符号付き32ビット整数の範囲に限る。

### USB再認識後のアルバム選択

`storage.jsonl` の `storage.reprobe.finish` が `RECENT_READY` なら、直近の再認識に成功して接続状態が一致したため、追加のUSB操作と自動取り込みを見送った。

写真一覧で外部ストレージの確認中に操作を保留すると `action.grid_mount_wait`、連写設定の反映待ちでは `action.grid_group_wait` を記録します。`position` は一覧の位置で、一覧全体の操作は -1 です。`screen.grid_patch` の `count` は表示中の行を作り直さずに更新したセル数です。描画の完了は別途フレームの記録で確認します。

`screen.album_tap` の `request` と、一覧の `image.request` の `album_request` を同じセッション内で照合します。その画像の `request` に対応する最初の可視 `scroll.frame_commit` までが、アルバムを押してから写真が表示されるまでの時間です。連写は同じ `screen.burstDetail` 内で `burst.select` 直後の大画像の `image.request` にある `selection` を基準にします。各コマは `strip_index`（0始まり）で識別し、要求時の `selection` と `image.frame_commit` の `draw_selection`、`commit_selection` がすべて一致し、`visible_draw` と `visible_commit` がともに真のときだけ、その選択後の新規表示として数えます。前の選択から続く読み込みや既に表示済みのコマは除外します。画面離脱や記録の欠落で描画が確認できない場合は未計測です。

`storage.album` は保留したタップから画面遷移の判断までを同じ `request` で記録する。`WAIT_MOUNT` は接続待ちの仮表示、`WAIT_INDEX` は一覧の更新待ちを示す。同じボリュームとフォルダが最新の一覧に戻ると `OPEN`、選び直しは `REPLACED`、画面離脱は `LEFT`、90秒経過は `TIMEOUT`、更新失敗は `FAILED`、照合不一致や一覧からの消失は `CHANGED`。ボリュームを識別できない場合は `UNKNOWN_VOLUME` とし、自動で開かない。`elapsed_ms` は選択からの経過時間で、写真の描画時間を含まない。フォルダ名、UUID、写真のURIは記録しない。

## バックグラウンドのプレビュー準備

記録中に受け付けた準備jobは、既存の `task.enqueue`、`task.start`、`task.end` に
`pool=PreviewPreparation.worker` を残す。キューに入れた行の `parent` が準備の試行IDで、
同じタスクの `request` で開始と終了を追う。準備の各イベントは試行IDを `request` に使う。
時間差は同じセッションの単調時刻 `ns` から求める。準備の各行に試行受付時刻 `queued_ns` と
worker開始時刻 `worker_started_ns` も入るため、タスクの行がローテーションで消えても待機時間と実行時間を求められる。
workerの開始前に停止通知を受けた場合は `worker_started_ns=0` とする。

- `report-context.json` の `preview_preparation` には、件数が分かる場合に採取時の自動同期（`auto_sync_now`）、転送などの中断条件（`transfer_blocker_now`）、閲覧状態（`browsing_now`）を含める。過去に中断した時点とは区別する。計測済みの場合は解析と仮画像の完了数・追加数、経過時間、処理待ちを含む同時受付件数の最大値（maxInFlight）も保存する。
- `preparation.assist` は処理画面からの準備開始、`preparation.handoff` は実行中の準備をAndroidの予約ジョブが引き継いだことを同じ試行IDで示す。
- `preparation.phase` は索引読込、対象枚数確認、準備対象の再確認と、最初のプレビュー・ThumbHash処理の境界を記録する。
- `preparation.sample` は処理が進んだときに最大30秒に1回、`preparation.exit` はworkerを抜けるときに集計を記録する。
  `inventory_checked` は確認済み索引行数、`total` は準備対象数、`prune_checked` は過去の整理処理で走査したファイル数（現在は走査しない）、
  `preparation_visited` は2回目の走査で取り上げた索引行数。プレビューとThumbHashは処理から正常に戻った回数と、各工程で進捗を管理するスレッドが費やした時間を残す。プレビューは並行生成のため待ち時間を含み、生成自体の所要時間とは異なる。
  整理数は削除数と、処理回数は新規書込み数と区別する。
- `preparation.stop` はAndroidから停止の通知が来た時点の処理箇所と `JobParameters.getStopReason()` の数値を残す。
  API 30では停止理由が取れないため `-1` とする。停止通知後もworkerが同期処理から戻るまでは `preparation.exit` が出ない場合がある。

`preparation-attempts.json` は診断記録を有効にしてから受け付けた準備試行のうち、
最後に受け付けた試行を `latest`、最後に Android から停止通知を受けた試行を `stopped` に保持する。
両者が同じ試行を指すこともある。各試行には `accepted`、直近の工程または集計 `observation`、
観測できた場合の `stop` と `exit` が入る。`accepted` はこのファイルだけに記録する。
通常ログに対応する行が残っていれば、同じ `session`、`request`、`seq`、`ns` で照合できる。
`exit_state=unknown` は終了が観測されていないことを示す。終了の成否、停止理由、電池消費はこの値から判定できない。
新しい試行の受付や通常ログの回転後も、別の停止通知で置き換わるまで `stopped` を保持する。
保存は診断 writer がまとめて行い、ファイルは 16 KiB 以下。記録を停止する操作は確定済みの更新を書き切ってから戻り、
停止後に古い試行から届く更新は破棄する。プロセス終了前に保存されなかった更新や、保存失敗時の更新は回収できない場合がある。

準備の集計イベントに写真を識別する項目はない。記録の途中切り替え、ログのローテーション、イベント欠落がある区間は境界が揃っているか確認する。
停止区間の最後に件数の進行が見えても、停止理由や経過時間だけでは消費電力と個別I/Oの原因は確定しない。

## 画面取得による計測への影響を避ける

画面は端末の共有領域へ保存せず、Macへ直接取得する。

```sh
/opt/homebrew/share/android-commandlinetools/platform-tools/adb exec-out screencap -p > /tmp/loupe-screen.png
```

`adb shell screencap -p /sdcard/...` は画像追加の通知を発生させ、一覧更新・処理負荷・操作位置を変える場合がある。スクロールが静止してから操作対象を確認し、取得後の画面更新がないことと、診断ログの枚数・対象が予定と一致することを確認する。録画も計測負荷を含むため、撮影の有無を条件に記す。写真入りキャプチャはローカルに留める。

## 範囲と限界

「全て」はアプリの入力と処理境界を追えることを目的とし、Android/OS/ネットワーク/WebView内部の全イベントや、毎行の実行トレースではない。
指の移動も記録するが座標・入力文字は保持しない。IME内部や他アプリの共有先の操作は対象外。
非同期タスク内部で独自に例外を握り潰す場合、task.endだけでは成功を意味しない。個別のimage/repositoryの結果を読む。
shutdownNowで未実行のキューが除去された場合やクラッシュ時は終了が欠け得る。終了なしを成功扱いしない。
画面ごとのフレーム提出の記録範囲は、連写heroと各画面の計測契約を参照する。
診断I/O・JSON生成による負荷はゼロではない。性能比較は同じログ設定で行う。絶対時間の無負荷保証はしていない。

## 再検証

```sh
mkdir -p /tmp/loupe-diagnostic-tests
javac -d /tmp/loupe-diagnostic-tests app/src/main/java/jp/nano/rawgallery/DiagnosticWriter.java tests/DiagnosticWriterTest.java
java -cp /tmp/loupe-diagnostic-tests jp.nano.rawgallery.DiagnosticWriterTest
ANDROID_HOME=/opt/homebrew/share/android-commandlinetools gradlew -p . assembleDebug assembleDebugAndroidTest lintDebug
# APKとandroidTest APKをデータ保持で更新した後
/opt/homebrew/share/android-commandlinetools/platform-tools/adb shell am instrument -w -e mode diagnostics jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation
```

合成JPEGだけを使うテストでcache miss/hit、bind/draw/frame_commit、失敗、旧要求破棄、名前漏洩を確認する。写真オリジナルや順位・タグの書換えはしない。

## 開発手順の見直し

2026-10-25、ホーム全体探索とキャッシュ後のms比較による不適切な改善報告を受け、共通AGENTS.mdとこのリポジトリの規約に限定探索・同条件検証を追加した。
追加負担は短い規約と必要時のログ回収のみ。次のIssue #3再調査で、不必要な探索や条件違いの報告が再発しないか確認する。現時点で将来の遵守効果は未確認。負担が効果を上回れば該当規約を短縮する。戻す場合は追加した節だけを外す。

## 2026-10-25 実測した検証結果

- 25128PNA1G / Android 16に0.17.4(29)をデータ保持で更新。Issue #3の優先キュー修正は撤回済み。
- Writerのローテーション・上限・再起動追記・過大行失敗、解析の時系列整列・欠損フレーム・再選択区別のテスト成功。
- clean assembleDebug / assembleDebugAndroidTest / lintDebug成功。
- 合成画像でキャッシュmiss/hit、成功・失敗・旧要求破棄、bind/draw/frame commit、写真名非記録を確認。frame commitは追加のUI更新を起こさずに到着することも検査。
- 初期のonDraw内callback登録は次フレームへ遅れることが実測で分かったためonPreDrawへ移動。誤った成功記録と旧APKによる試験はIssueに訂正し、最終APKで再試験済み。
- 通常のJPEG6枚連写でinput→burst.open→hero request→task→repository→bind→draw→frame_commitを回収・解析。破損行0、dropped=0、writerエラーなし。タップから最初のframe_commitは61.8msだったが、生成済みキャッシュを使った**計測基盤の動作確認**であり、数秒待つ問題の解消・原因の証拠ではない。
- 通常画面の確認中、既存のloadAlbumsが再更新時にAdapterView.removeViewを呼び停止した。元のa62aa2aにも同じ処理がある。検証阻害を除くため既存のScrollingGridを再利用し、2回の再読込と通常アルバム操作を実機確認した。この修正はログ基盤とは別コミットに分ける。
- 実機の長時間連続収集・故意の容量枯渇・プロセスクラッシュ直前の保存保証・release APKでの非記録動作は未実施。releaseの無効化条件はコードで確認した。

frame commitの意味: [Android公式API](https://developer.android.com/reference/android/view/ViewTreeObserver#registerFrameCommitCallback(java.lang.Runnable))。

## 共通Sheetの初回描画

`dialog.show`（window attach）、`dialog.first_draw`（実際のMaterial surfaceに寸法が付いた最初のpreDraw）、`dialog.frame_commit`を同じrequestで記録する。再表示は新しいrequest。first_drawには画面上のx/y/width/heightのみ記録し、項目名・入力内容は含めない。frame_commitはGPUへの提出であり画面録画と併用する。非hardware描画はframe_unavailable。入力からの区間は直前の対応するinput/actionと照合する。

`am instrument -w -e mode sheets jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation`はダミーの短い/長い/入力Sheetの初回・同一Dialog再表示を検査する。onShowを置換した経路でも診断を保持する。入場アニメーション後のsurfaceの位置・寸法の安定性、bottom sheet本体の利用可能幅/640dp上限、メニューcontentの高さ48%上限、項目選択を確認する。MaterialAlertDialogはnative中央配置を使い、非ゼロの寸法を確認する。scrimを含むwindow decorの寸法をsheet本体の寸法として扱わない。長いリストはfontScale 1.3倍の条件でも検査し、端末の文字サイズ設定は変更しない。実際のTalkBack、IME、OSアニメーションは録画・操作で別途確認する。

## 一覧のスクロール停止後に写真が描画されるまで（#319）

写真一覧とアルバム一覧では、`ListView` の状態が `TOUCH_SCROLL` または `FLING` から `IDLE` になった通知を停止時点とします。通知を受けた時刻（`stop_ns`）と一覧の種類（写真は1、アルバムは2）を `scroll.stop` に記録します。その時点で一覧の表示領域と写真表示領域が重なるセルを `scroll.cell` に記録します。ヘッダーは除き、写真要求がなければ要求IDを0とします。スクロール開始時には `scroll.motion` を記録し、次のスクロール開始または一覧の切り離しで `scroll.end` を記録します。

停止時のセルと同じ要求IDについて、可視のハードウェアCanvasで描画したパスの提出通知を確認できたときに `scroll.frame_commit` を記録します。提出通知の時点でもセルは可視で、同じ描画が有効である必要があります。解析結果の `scroll_stops` には、停止前に提出を確認できたセルと、停止後に提出を確認できたセルが出ます。時間の単位はmsで、停止後に同じ要求の提出を確認できた場合だけ値が入ります。観測は次のスクロール開始、一覧を離れた時点、記録の末尾、指定した観測時間（既定2,000ms）のうち最も早い時点までです。提出通知が計測の終点です。ディスプレイの走査完了は計測対象外です。必要なイベントが欠けたセルは未観測とし、要求の置換や切り離しは区別します。セル件数の不一致、記録の打ち切り、行の破棄も結果に残します。記録の再開やログの欠落をまたぐ停止後の提出は計測値に含めません。

`scroll_requests` では、同じセッションの画像要求から画像タスクをたどり、キュー待ちと `ContentResolver.loadThumbnail` の呼出回数・時間を確認できます。`thumbnail.call` の区間はメソッド呼出直前から返却または例外捕捉直後までです。結果コードは1が成功、2がnull、3が `OperationCanceledException`、4がその他の捕捉した例外です。従来の `thumbnail.provider` は参照の照合、取消確認、縮小も含みます。Provider内部のDB開閉や照会回数は取得できません。`load_thumbnail_calls` は観測した呼出の一覧です。メモリキャッシュの命中や開始前の除去を確認した場合、`load_thumbnail_call_count` は0です。呼出の総数を確定できない場合はnullです。

キューからの除去に成功したか、取消シグナルをいつ要求したか、要求時刻が呼出区間内か、呼出が取消例外を返したかは別々に確認できます。取消行が記録されていなければ、呼出区間との重なりは未観測です。`scroll.discard` はデコード済み画像を破棄した時点を記録します。`observed_late_discards` の理由コードは、1がワーカー側での無効化、2がUI配送時の無効化、3がUI配送の失敗、4がProvider返却後の取消による破棄です。空の一覧は観測された破棄がなかったことを示します。追加のイベント項目は数値のみで、共有用ZIPにも写真名、URI、パスは含めません。

専用エミュレータでは、`scroll-measurement` のinstrumentationモードで合成JPEGを使い、写真一覧とアルバム一覧にタッチ入力を送り、共有用診断ZIPを取得できます。性能を比較する場合は同じベースと計測コードを使い、#300の製品差分だけを戻した対照ビルドを用意します。端末、MediaStoreの入力、開始位置、表示枠、ジェスチャー、キャッシュ条件、記録設定をそろえ、実行順を入れ替えて繰り返します。エミュレータでの計測経路の確認と、実機での変更前後の比較は、それぞれの条件と結果を記録します。

## 通常ビューアの実画像フレーム

`viewer.open` は静止画を開く選択をアプリが受理した時刻です。`origin` は単独の一覧セルから開く `grid` と、それ以外の `other` に分かれます。同じ匿名requestで `preview` と `original` の各段階を記録します。`viewer.start` はワーカーが段階を開始した時刻、`viewer.decoded` は実Bitmapを得た時刻で、幅・高さ・1枚分の割当バイト数を含みます。PSSやピークメモリは別に測ります。

`viewer.bind` はビューへの画像設定、`viewer.draw` は対象Bitmapの描画です。同じbindが自然なハードウェアフレームで描かれ、提出通知を受けた時点でも接続と世代が有効なときだけ `viewer.frame_commit` を記録します。提出通知までの時間にはcallbackの配信待ちが含まれ、ディスプレイの走査完了は測りません。取得不能、置換、離脱、失敗は `viewer.end` の有限な理由で区別します。記録停止や保存範囲外で必要なイベントが欠ける場合があります。

`python3 scripts/analyze-diagnostics.py <previous.jsonl> <events.jsonl>` の `viewers` に、同じsession・requestの段階と `first_frame_commit_ms` が出ます。必要なイベントや順序を確認できない時間は `null` です。`first_frame_commit_ms` はログで確認できた有効な提出のうち最初の時刻です。先行段階の提出記録が欠けている場合、実際の初回提出時刻とは断定できません。通常一覧の比較には `origin=grid` の行を使い、既存の連写heroは `images` を参照します。比較では端末、対象、キャッシュ条件、操作、記録設定をそろえます。

専用AVDの `am instrument -w -e mode viewer-frame-trace jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation` は合成画像で通常一覧からの起点、供給を制御した実ハードウェア描画、置換・離脱・再生成、記録再開、部分失敗、ソフトウェア描画と未描画、ZIPの項目制限を確認します。`python3 scripts/test-diagnostics.py` は既存ログ、順序、ローテーションの重複や欠落を検査します。

### ビューアの生成枠を待つ時間

現行版では、前景の通常枠とビューア専用枠は各1件です。同じキーを反対の枠が使用中なら空き枠があっても待ちます。`repository.admission_start` / `repository.admission_end` の `lane` は `normal`、`viewer`、または専用モニターを使う `background` です。前景の `reason_bits` は、自枠が使用中なら1、反対枠が同じキーを使用中なら2で、待機中に両方を観測すると3です。2つの理由があっても経過時間は1件として記録します。前景は期限付きの待機を繰り返し、各周回と取得直後に取消を確認します。取得した要求では取得時点、待機中に止めた要求では取消・割り込みを検出した時点を使います。prepared hit と直接読む JPEG オリジナルは `repository.admission_bypass` に記録します。公開ロックの待機・保持はこの計測の対象外です。

過去の直列計測版では、一覧・アルバムと共通のモニターを使い、ビューアの待機を `lane=serial` として記録していました。その版の `cancelled` / `interrupted` の待ち時間は、取得試行からモニターの取得直後に取消・割り込みを検出するまでです。

書き出しの `viewer.start.parent` は正のタスクIDの場合だけ残り、タスクのpoolは actions / images の固定名だけを許可します。解析結果の `spans` は確認できた開始・終了の全組を含み、actions / images については確認できた投入から開始までの時間も残します。 `viewers` の各段階では、同じsessionのactionsタスクまで親をたどり、段階の時間内に収まる `repository_spans` と `admission` を結びます。関連を証明できない待ち時間は `null` です。記録停止・再開や欠落が観測された段階は結合しません。キャッシュやデコードの親子spanには重複する時間があるため合算しません。記録をOFFにすると取得試行用の新しいオブジェクト、時計の読み取り、イベント引数を作りません。

E2の取消判定が共有公開ロック内で行う同期ネットワーク照会は、生成枠のadmission待ち時間には含まれない。公開ロックの待機・保持も未計測であり、admissionが短いことだけでE2とビューアの競合がないとは判断しない。[Issue #317](https://github.com/ktnyt/Loupe/issues/317)で別に追跡する。

## 新規取り込みから一覧反映まで

`index.scan_start` の `count` は走査を決めた最初の理由を表す。1 は強制更新、2 は前回未完了、3 はストレージ変更、4 は保留分あり、5 はアルバムの再照合、6 は索引の署名が変化または取得不能、7 は15分経過、8 は撮影候補の変化。同じカードが短時間で戻り、直前の索引を再利用した場合は `index.reused` を記録する。

`media.changed`はMediaStoreの変更通知。`index.start/end`を同じrequestで結び、`index.scan_start/end`、`index.metadata_start/end`、`index.publish_start/published`で走査・メタデータ解析・連写判定後の索引公開を区別する。`index.end`は終了境界であり、成功・変更ありの証拠には`index.published`を使う。変更なし・中断・例外ではpublishedを記録しない。

`index.scan_mediastore`はMediaStoreのクエリからカーソルを閉じるまで、`index.scan_saf`は保存されたフォルダ権限の取得から対象ツリーの走査終了までを、同じ索引requestの`elapsed_ns`で示す。対象フォルダがなくても権限の確認時間を記録する。各値は試行が終了するまでの経過時間で、読み込み成功を表さない。移動履歴の照合、アーカイブの追加、並べ替えは索引走査全体の時間に含まれ、これら2区間には含まれない。

`screen.index_applied`は一覧データの適用であり、写真描画完了ではない。新写真の匿名photo IDから`image.request`を結び、`image.frame_commit`を別の終点として扱う。解析時はsession内でns順に並べ、別セッション・端末再起動後の時刻やrequestを混ぜない。

`am instrument -w -e mode import-latency jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation`は、一意の試験フォルダへ合成RAW6枚（各24MiBのパディングと640×480の合成JPEG）を新規に作り、MediaStore公開開始→一覧への全件反映と初回実画像frame_commitを測る。毎回新しいURIを使い、既存写真やキャッシュを削除しない。終了時はこの試験でinsertが返したURIだけを削除し、再構築可能な索引を更新する。プロセス強制終了時にはfinallyの実行は保証できない。写真形式・枚数・ファイルサイズ・端末内の総枚数・ログ設定・電池温度・サンプル数を比較条件に残す。

試験中は対象画面の操作を控える。画面遷移や対象Activityのpauseは`test.import_interrupted`で失敗にし、一時退避後に復帰した回も比較に採用しない。`import-interruption`モードは戻る操作、`import-pause-interruption`は端末ホームへの退避と復帰を意図的に実行し、この検出と後片付けを検査する。合成コンテナでの結果を、利用者が取り込んだ実RAWや外部転送アプリの速度の検証済み結果として扱わない。

索引の入力署名はMediaStoreの世代とArchiveStoreの写真レコード変更世代を使う。派生metadataの保存とDB/WALのcheckpointは再走査の理由にしない。走査中の入力変更は次の確認で検出する。前面の確認が変更なしでも、先行する背景更新で完成した索引を表示し、開いている連写の全コマが同じ束に残る場合は一覧を更新する。複数選択・写真の表示・比較中は一覧に戻るまで反映を保留する。

`index-signature`モードは一時DBだけを使い、ArchiveStoreのschema1/2から3への移行と新規作成、既存記録の保全、metadata/checkpointで署名が変わらないこと、写真レコードの変更とrollbackを検査する。`import-deferred`は合成画像の拡大中に新規取り込みを行い、更新結果が保留され、戻る操作で一覧へ反映されることを検査する。

更新の保留は非同期読込の依頼時には解除せず、同じ更新世代のデータを一覧へ適用できた時点で解除する。`index-apply-race`は読込を止めて拡大へ移り、破棄された結果の保留が残ることと、古い読込が新しい更新の保留を解除しないことを合成データで検査する。

### 通常のSD取り込みで最初の画像が表示されるまで（Issue #43）

診断記録を有効にした状態で、「SDカードから取り込む」を押します。取り込み元と写真形式が登録済みならこの操作が計測の開始です。形式を確認する画面が開いた場合は、最後の「取り込む」から計測します。取り込み元の確認、サービスへの送信と受理、処理開始、SDの一覧取得と履歴照合を区別します。

自動取り込み（`AUTOMATIC_SD`）はサービスが処理を開始した時点を起点にします。カードを挿してからサービスが動くまでの時間は含みません。手動の試行と同じく、診断記録が有効なときだけ計測します。

保存と履歴の確定後、Loupeは公開済みの写真を照合して、索引を作る間もアルバムと写真一覧に加えます。移動前の撮影情報を引き継いだ写真は先行表示中も連写をまとめます。索引の完成後に全体の撮影順と連写グループを反映します。写真の拡大中や選択中は通常の一覧に戻ってから反映します。先行表示はプロセス内に限られ、再起動後や保存先を確認できないときは通常の索引を使います。

公開時はMediaStoreの更新を呼び出した時刻、正常に戻った時刻、それに続く検証と履歴記録の完了時刻を残します。内部ストレージに取り込んだ写真が外部へ転送された場合は、内部と転送先の両方で対象写真を追います。転送先で観測した描画時刻が記録に入るのは、転送後の読み戻しと照合が完了したときです。取り込み元SDの写真や既存の写真は対象に含めません。フォルダの読み取り許可を通じて表示する画像は、既存の照合処理で公開した画像と同じファイルだと確認できたものを対象とします。 行の作成世代を持たない内部ストレージの写真は、同じMediaStoreのデータベースが使われ続けることを前提に行IDで照合します。

一覧に対象写真が適用された時刻と、その写真の画像を描いた最初のハードウェアフレームの提出時刻を分けて記録します。描画済みの時刻は後の再描画で更新しません。提出時刻はディスプレイの走査完了時刻ではありません。公開の呼び出しと復帰の間に描画した場合は、公開から描画までの正確な時間は分かりません。対象が一覧にあっても描画を観測できなかった場合や、一覧反映の時刻を確認できなかった場合は、所要時間を0として扱いません。

「処理の状況」→「診断記録」→「ZIPを保存」で回収したZIPで `sd-import-latency.json` を確認できます。通常のログが入れ替わった後も、直近の1試行と最大32件の写真を別ファイルに保持します。上限は32KiBです。上限を超えた写真は件数を残します。その写真の描画時刻は計測の対象外です。写真の識別子はその試行内の番号です。写真名、URI、パス、画像は含めません。

#### 改善効果の読み方

同じ試行の `photos` で、対象写真の `intake`（取り込み先）と `destination`（転送先）を確認します。写真一覧の初回描画は `frame_ns`、アルバムの表紙は `cover_frame_ns` です。表紙は最初に提出されたフレームを確認できた側にだけ記録します。画面を開かなかった場合、対象が画面外だった場合、表紙に別の写真が選ばれた場合などは、対象の描画時間は分かりません。

- 取り込み操作から初回描画までのミリ秒は、描画時刻から `input_ns` を引き、1,000,000で割ります。保存確認後の待ち時間を調べるときは、同じ写真の `intake.verified_ns` を引きます。転送先の描画が転送確認よりも先になることがあります。
- `catalog.rebuilds` の `metadata_start_ns` と `metadata_end_ns` がメタデータ処理の開始・終了です。対象写真を解析中の再構築だと確認できる検査では、描画時刻と解析終了時刻の前後を比較できます。通常のログでは個々の写真と再構築を対応付けられないため、時刻だけではその再構築に対象写真が含まれるか判断できません。時刻が0または欠落した場合は差を計算しません。操作前の開始・終了にはそれぞれ `metadata_started_before_input`、`metadata_ended_before_input` が付きます。
- 完了した処理では `inspect_metadata`（撮影情報の解析）、`burst_probe`（連写情報の確認）、`batch_write`（一括書き込みの呼び出し）にそれぞれ `[累計ナノ秒, 呼び出し回数]` を記録します。キャッシュの読み取りや並べ替えなどはこの合計に含みません。操作前から続く処理では累計に操作前の分も含みます。

保持ファイルへの保存を確認できた記録は `storage=PERSISTED`、アプリ内で観測し、保存の完了をまだ確認できない記録は `storage=LIVE_ONLY` と表示します。書き込みに失敗すると、間隔を空けて再試行します。強制終了や再試行でも保存できない状態が続く場合、再起動後に最新の観測が残らないことがあります。診断記録を無効にすると保持ファイルの削除を試みます。削除できなかった保持ファイルも、その後のZIPには含めません。 保存先の選択中に診断記録を無効にした場合も、選択前に用意したSD取り込みの記録をZIPから除外します。

`catalog`（`version=1`）には、索引の再構築と写真一覧への反映をそれぞれ観測順に最大8件残します。9件目を観測すると、該当する `rebuild_overflow` または `apply_overflow` が `true` になります。この上限は再構築と一覧反映の件数に適用し、対象写真ごとの反映と描画の観測は続きます。`catalog` がない従来の記録では、再構築や一覧反映の有無は不明です。

`rebuilds` の各行には、再構築の開始、走査の開始・終了、データベースへのコミット、再構築処理の終了の時刻が入ります。走査結果の件数は `scan_count`、コミットした件数は `commit_count` に記録します。トランザクションのコミットを確認すると `PUBLISHED` になります。`UNCHANGED` は変更なしと判定して走査を省略した場合、`UNPUBLISHED` はコミットせずに終了した場合です。`RUNNING` では、記録時点までに観測できた時刻が入ります。

取り込み操作の前に始まり、試行の受理時に実行中だった再構築は `carry_in=true` になります。操作前に済んだ段階の時刻は0です。`scan_started_before_input` などのフラグで、どこまで進んでいたかを示します。走査が操作前に完了していた場合も件数は残ります。`carry_in_overflow=true` の場合は、試行を受理した時点で実行中の再構築をすべて追跡できていません。

`applies` には、画面が写真一覧を読み始めた時刻、実際に反映した時刻、件数、アルバムと機種の絞り込みの有無が入ります。既存の索引を使った一覧や0件の一覧も対象です。取り込み操作より前に読み始めた一覧では、読込開始時刻を0で示します。取り込みの終了後に行われた反映や再構築も記録します。時刻が近い再構築と一覧反映でも、どの再構築結果を読み込んだかは時刻だけでは分かりません。

`destination_coverage` は、取り込みの最終保存先が読込開始時点で分かり、一覧に含まれるローカルの行の保存先をすべて判別できた場合に `COMPLETE` になります。保存先を判別できないローカルの行が含まれる場合は `PARTIAL` です。`UNKNOWN` は、読込開始時に最終保存先が分からなかった場合や、読込中に試行または保存先の確認状況が変わった場合です。`COMPLETE` で `destination_rows=0` なら、反映した一覧に最終保存先の写真が0件だったと分かります。端末全体の保存状況や、保存先ストレージの接続状態を判断するには別の観測が必要です。

`exact_intake` と `exact_destination` は反映時に一致を確認できた取り込み先と転送先の件数です。`weak_unmatched` は、同じボリュームと行IDを持つ行を読んだものの、写真の同一性を確認できなかった件数です。写真ごとの一覧反映と描画は、同一性を確認できた写真を対象に記録します。`match_coverage=false` の場合は、試行が切り替わる前の読込など、一致件数が不明です。個々の写真の表示条件を判断するには、試行時に選んだアルバムや機種の情報が必要です。

## 内蔵現像の調整応答（Issue #53）

`LoupeRawEdit` のdebugログは `adjust.input ticket/ns` と `adjust.frame ticket/input_ns/commit_ns` を対応づける。要求IDは現像画面内だけの匿名IDで、写真名・URI・座標・例外本文は記録しない。状態・入力時刻・IDは1つの不変スナップショットへまとめる。`adjust.render` はGPU描画とreadbackの時間であり、入力からの応答時間ではない。`source.copy` / `source.raw` / `load.failed.*` は選択入力のコピーとRAW展開と固定の失敗分類を区別する。

```sh
python3 scripts/raw-editor-profile.py --serial SERIAL --output /tmp/loupe-edit-new-run
# 同じ実写真を明示的に再利用する場合だけ、許可済みcontent URIをローカルファイルで指定する。
python3 scripts/raw-editor-profile.py --serial SERIAL --output /tmp/loupe-edit-real-run --uri-file /tmp/selected-raw-uri.txt
```

独立実験アプリを終了・起動し、通常は1200x800の合成写真、URI指定時はその入力を使う。質感の同じ面を1.8秒往復×3で操作し、入力からframe commitまでの中央値/p95、各ドラッグ中の反映回数、最後の入力の反映時間を記録する。URIファイルはリポジトリへ追加しない。前景の動画とPiPを止め、ロック状態を確認する。ロック設定や認証を変更しない。CLIは画面を保持する設定を変更せず、検証中は連続操作を行う。終了後の長い待機前に別途端末の状態を確認する。

表示された要求の中央値だけでは、描画破棄による飢餓を検知できない。入力要求数・反映回数・操作中の反映回数を合わせて判断し、合成写真の改善を実写真の性能の証明にしない。frame commitはディスプレイ走査完了を表さない。


## 原寸準備と競合中の調整応答（Issue #55）

`full.prepare.start/complete` は原寸キャッシュの準備区間、`full.detail.complete` は現在領域の精細画像組立完了を示す。固定イベントには `ns` を付け、同じ端末の `adjust.input/frame` と対応づける。`full.detail.complete` 自体は画面への反映完了を表さない。準備時間、連続操作の応答、保存時間を混ぜない。

```sh
# 起動から記録し、原寸準備と重なったドラッグ入力が100件以上・反映が1件以上あることを要求する。
python3 scripts/raw-editor-full-profile.py --serial SERIAL --output /tmp/loupe-full-overlap-new --uri-file /tmp/selected-raw-uri.txt --require-preparation-overlap
# 同じ入力・同じ6ドラッグを、原寸準備完了後に測る。
python3 scripts/raw-editor-full-profile.py --serial SERIAL --output /tmp/loupe-full-ready-new --uri-file /tmp/selected-raw-uri.txt --wait-prepared
python3 scripts/test-raw-editor-full-profile.py
```

出力先は毎回新規ディレクトリ。URI指定を省略すると合成画像を使う。開始前に実験アプリだけを終了し、動画・PiPを止め、ロックと前景を確認する。ログは対象タグだけを収集し、端末全体のログを消去しない。各1.8秒のドラッグ6回について入力数・反映数・最終入力の反映時間を出し、準備中と完了後の中央値/p95を別々に示す。起動やタブ切替の入力はドラッグ計測から分ける。準備との重複が足りなければ失敗とし、準備後の結果で代用しない。

電池温度を前後で記録し、RSS/HWM/PSSは入力計測終了後に取得する。取得できない値や反映のない区間はnullを残す。終了後のPSSは準備中のピークではなく、HWMもOSから取得できた場合のプロセス全体の値である。LibRaw内部のピークをタイル用メモリの上限と同一視しない。画質、原寸の保存寸法、オリジナルhash、ズーム時の見え方は別の実機検査で確認する。


## 取り込み済み写真の保存先移動（Issue #162）

`photo_move.run` は `PhotoMove.run` の開始から、移動記録の終了または中断・失敗までの集計を1回出す。対象抽出、移動記録の開始、サービスの起動、画面への反映はこの時間に含まれない。`result` は `completed` / `cancelled` / `failed`。`completed` の数値欄はその呼び出しで完了した写真数で、以前の試行の完了分は含めない。

`elapsed_ns` は全体時間。`allocate_ns`、`copy_ns`、`sync_ns`、`target_verify_ns`、`source_verify_ns`、`publish_ns`、`history_ns`、`delete_ns` は対応する処理の時間で、値はナノ秒。`copy_ns` は `sync_ns` を含む。すべてのSQLや所有・容量確認を区間欄に分配しているわけではなく、区間の合計を全体時間と見なさない。

`target_verified_passes` と `target_verified_bytes` は成功した移動先の全量照合の回数とバイト数。失敗・中断した読み取りの途中までのバイト数や、元ファイルの読み取りは含まない。通常の未中断移動は1枚につき4回で、再開や失敗の場合も4回とは限らない。ファイル名、URI、パス、ハッシュ、画像の内容は記録しない。既存のdebug用ローカル診断に限り、公開ビルドを含め実際のログ有効状態を確認する。

専用emulatorと隔離applicationId `jp.nano.rawgallery.sd162` では、次の合成写真検査を使える。`secondaryVolume` は確認済みの仮想SDのボリューム名に置き換える。実写真のあるアプリや実機でこの計測モードは実行しない。

```sh
adb -s SERIAL shell am instrument -w -e mode photo-storage-performance \
  -e secondaryVolume VOLUME -e profile_count 12 -e profile_bytes 8388608 \
  jp.nano.rawgallery.sd162.test/jp.nano.rawgallery.ArchiveInstrumentation
```

既定のbackend計測は対象抽出、記録開始、`run`完了を分ける。`-e profile_runner service` ではMainActivityと保存先画面を起動し、実サービスの開始から終了状態までを測る。画面の完了表示も観測するが、実際の確認ボタンからの応答時間ではない。どちらも計測後に全保存バイトと両履歴、元URIの不在を確認し、今回生成したfixtureだけを片付ける。

枚数は最大1900、1枚は1KiB〜16MiB、合計は512MiBまで。元ファイルは直前に作成するため、OSキャッシュが温まっている可能性がある。実SDや既存実写真の初回読み込み、1900枚の大容量写真の性能の証拠にはしない。比較結果と実測条件はIssueに記録する。

## 連写の先行表示

`index.early_bursts` は索引更新前に一覧に追加した写真の集計です。`count` は先行表示の枚数、`ready` は機種・撮影時刻を確認できた枚数、`numbered` はそのうち連写番号のある枚数、`groups` は単写を含む表示単位の数です。キャッシュを読めなかった場合は `failed` に対象枚数を記録します。画面への反映時は `screen.index_applied` の `count` と `groups` を比較します。開いている連写への反映は `burst.updated` の `count` で確認できる。全体の索引は `index.publish_start` と `index.published` で確認できます。

## SD reader availability

PERMISSION_REQUIRED means automatic entry could not check a supported USB reader without permission. SD_READ_FAILURE_LIMIT means eight consecutive originals were unavailable. Neither event proves physical removal.

## ストレージの内訳

記録中にストレージ画面の集計が完了すると、`storage.breakdown` に写真数、サイズ不明数、保存先内外のセレクト数、一覧と対応しない個別記録数、自動保管記録との一致・不一致・判定不能の件数を出力する。未確認の項目は -1 とする。写真名や写真キーは含めない。

診断 ZIP の名前には端末の日時を秒単位で付ける。`preview_preparation` は直近のプレビュー生成状況を保存済みの進捗から出力する。個別イベントが消えても失敗の内訳を確認できる。旧版で内訳を記録していない場合は原因を推定しない。

`inventoryMs` は索引を開いた後の再確認時間、`absentPairs` はファイル一覧でプレビュー画像が見つからず個別確認を省いた行数。直近の正常に照合できた準備記録と今回の生成開始前の状態を、端末内で写真の版ごとに比較する。前回の準備済みのうち、再利用できた数を `previousReadyReused`、現在の一覧に同じ版がない数を `previousReadyOutsideIndex`、同じ版で準備済みと判定できなくなった数を `previousReadyMissing`、照合時のエラーを `previousReadyUnavailable` に記録する。今回初めて確認できた版は `newlyObservedReady` に数える。比較元がなければ -1。件数差だけで原本の削除とは判断できない。

### 写真の内容とセレクト・共有履歴の照合

`records.indexed` には、照合の対象になった件数（`candidates`）、内容を確認できた件数（`verified`）、確認できなかった件数（`rejected`）を記録する。`selected` はセレクト済みの件数、`shared` は共有履歴がある件数を示す。`hashed` は写真を読み取ってハッシュを計算した件数、`reused` は保存済みのハッシュを再利用した件数。診断 ZIP に写真ごとの識別子、ファイル名、ハッシュ値、共有先は含めない。

### 保存先の読み取りが途中で止まった場合

写真一覧の更新が保留になった場合は、前回の一覧を保持する。履歴の照合で確認できなかった写真は、`records.indexed` の `revision_changed`（更新情報の変化）、`file_missing`（原本が見つからない）、`access_denied`（権限不足）、`identity_conflict`（識別子の競合）、`other_failure`（その他）で件数を確認できる。旧版にない項目は未計測として扱う。原本が見つからない場合も、ファイルが削除されたとは限らない。

同じ保存元で原本が見つからないか読み取りを拒否される状態が8枚続くと、その保存元だけ読み出しの間隔を広げる。別の保存元と準備済み画像の処理は続け、読み出しが成功すれば通常の間隔に戻す。`sourceDeferred` は今回読み出しを延期した枚数、`sourceProbes` は間隔を広げた後に読み出しを試した回数。全体を一巡した後に再試行を待つ。`sourceUnavailable` はこの停止理由を、`sourceRetryDelayMs` は自動再試行までの待ち時間をミリ秒で示す。30分後から充電などの実行条件がそろうと再開する。保存先を接続し直した場合は手動でも再試行できる。

### SDを再接続してから写真が表示されるまで

アプリのプロセスが接続通知を受けた場合は、定期更新（7012）を待たずに一覧の更新を予約する。単発ジョブ（7014）は中断時の再試行に使う。アプリのプロセスが動いていない間に接続した場合は、次の起動時や定期更新で確認する。

保存済みの一覧にないSDで、写真と動画の読み取り権限があり、登録済みのフォルダを照合する場合は、MediaStoreの版と保存済みの識別子を照合できた写真から先に表示する。移動処理で非表示の原本や、読み取り中に世代が変わり続けた保存先は対象外。先行表示は閲覧用で、写真一覧のDBや履歴には書き込まない。

診断記録では、同じセッションの `storage.volume` の mounted 通知、`storage.usb` の scan_before、`index.mounted_ready`（先行表示する写真数）、`screen.mounted_albums`（先行表示を含むアルバム一覧の反映、全アルバム数）、`index.published`（全体の確定）を区別する。アルバムの自動オープン時は `screen.index_applied` を確認する。画面への反映と画像の描画は別なので、表示時間を評価するときはサムネイルのフレーム記録まで確認する。


`report-context.json` の `cloud_sync` はクラウド同期の状態と記録時刻、計測済みの件数を示す。`step` は直近の同期で例外が起きた工程、または終了時の判定（空き容量不足、カタログ更新失敗、残件あり、個別の転送失敗、完了）を示す。`itemError` と `catalogError` は原本と復元一覧それぞれの失敗分類、許可したクラス名と行番号を示す。`itemErrorAt` と `catalogAt` は記録時刻、`catalogMs` は一覧保存の所要時間、`catalogRows` は保存成功時の件数を示す。時刻と所要時間の単位はミリ秒。保存先や写真の情報、例外本文は含めない。
