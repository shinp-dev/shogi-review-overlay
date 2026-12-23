# 検討盤の1手入力と解析ボタンの復帰

対象は [release/0.4.41 の 3e56162](https://github.com/shinp-dev/shogi-review-overlay/commit/3e56162a359723fb4c5b0089bc4b48664ab4f08b) と、その上に作った修正ブランチ。対象端末は Pixel 8a、将棋クエストのアプリ単体共有。対局後の検討画面でのみ「検討中」をオンにする。ウィンドウの検査で確認するのはアプリ、フォーカス、表示領域。同じアプリ内の対局画面と検討画面を自動で識別する仕組みはない。

## 0.4.41 で確認できたこと

**不安定な画像が1枚返るだけなら再確認は続く。スクリーンショットの応答が途切れると、その時点で再確認の連鎖が止まる。** 着手側には別の解除タイマーもあり、これだけで無期限停止とは結論できない。実機でどこに止まったかは未確定。

以下の行番号はすべて修正前のもの。

| 段階 | コードと条件 | 結果 |
|---|---|---|
| 押下 | [OverlayService 386–405、500–517](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/OverlayService.kt#L386-L517)、[requestScan 39–49](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewCaptureService.kt#L39-L49) | 調整中または busy、pendingInput があれば解析不可。先手・後手で同じフラグを使う。チェックなしは解析のみ。 |
| 画像取得 | [grabFrame 487–586、attachCapture 619–654](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewCaptureService.kt#L487-L654) | アプリ共有では取り付け直後に latestFrame を読む。前の画像が保持され、新しい描画の通知がまだ来ていない順序で押すと、押下前の画像で進む。画像なしは950msで終了。 |
| 認識・探索 | [scan 656–744、779–871](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewCaptureService.kt#L656-L871) | 直接認識、手番、合法手、探索結果を検査。プレビュー、代替エンジンへのフォールバック、未確定の駒や持ち駒は入力しない。例外も通常はワーカーの finally で解除する。 |
| 解除に期限がない区間 | [565–586](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewCaptureService.kt#L565-L586)、[372–382](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewCaptureService.kt#L372-L382) | 画像コピー後に取得タイマーを解除し、ワーカーの終了を待つ。ここで処理を止めると、着手側のタイマーはまだ無く、共有世代が変わっても pendingCapture は既に空。busy はワーカーが戻るまで残る。これは停止を作れる条件で、実機での発生の証明ではない。 |
| 入力予約 | [874–898](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewCaptureService.kt#L874-L898)、[tryMove 98–147](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/QuestReviewInputService.kt#L98-L147) | ワーカーが pendingInput を予約し、メインで解除タイマーを設定。直前のウィンドウ画像、時間、合法手を照合し、移動元と移動先を一つのジェスチャーで送る。失敗は確認終了。応答が来ない場合は外側のタイマー待ち。 |
| 再確認 | [settleInput 105–158](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewCaptureService.kt#L105-L158)、[snapshot 77–96](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/QuestReviewInputService.kt#L77-L96) | null、エフェクト、同一トークンは360ms後に再試行。返答自体がない、または検証ワーカーが戻らない場合は次の予約に届かない。照合前後の別経路のRGB完全一致で1画素の差も拒否する。期限は確認開始時だけ検査し、遅着した成功を受け入れる余地もあった。 |
| 復帰 | [endInput 75–92、finishScan 175–191](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewCaptureService.kt#L75-L191)、[OverlayService 115–127](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/OverlayService.kt#L115-L127) | busy と pendingInput は別々に解除。世代変更で古い通知が捨てられるが、共有状態やステータスの更新でも再描画する。通知落ち単独による永続停止は確認できていない。 |

通常手の確認はジェスチャー完了から4.5秒、成りなどは12秒。別途、入力準備を開始した時点から6.5秒／14秒の解除がある。メインループが動いていれば、画像の無応答や色差だけでこの解除は消えない。これらの秒数には解析開始から入力準備までの時間が含まれない。[自動観測は初期化時にオフ](https://github.com/shinp-dev/shogi-review-overlay/blob/3e56162/app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewCaptureService.kt#L323-L334)で、オンへの代入もない。

### 切り分け用の再現条件

1. 最初の観測で着手エフェクトを返し、2回目の取得要求を無応答にする。旧処理では3回目を予約する箇所を通らない。修正後は2回目を850msで破棄し、300ms後に3回目を要求する。2回目の遅着は無効。
2. 安定した2枚の画像を用意し、もう一方の取得経路だけ盤・持ち駒の範囲内のRGBを変える。旧処理は期待局面の認識に入る前に拒否する。修正後は両画像が同一の合法な着手結果を示す場合だけ確認成功とする。入力直前の一致条件は維持する。
3. 画像取得後に認識または探索完了を保留し、共有対象の表示状態を変更する。旧処理はワーカーが戻るまで busy を保持し得る。新処理ではその要求を終了し、遅着した結果からの入力と新しい要求の解除を禁止する。
4. 旧処理でウィンドウ画像が保持された状態から、次の描画通知より先に解析を押す。新処理では同じ VirtualDisplay に新しい ImageReader の Surface を接続し、古い reader の通知を無視する。新しい画像が無ければ解析を行わない。

## 修正後の担当範囲

| 担当 | 責務 |
|---|---|
| [QuestReviewTurn.java](../app/src/main/java/com/shinpstudio/shogireviewoverlay/QuestReviewTurn.java) | 押下ごとに一つ。フレーム受理、入力権、観測番号、期限、終了をメインスレッドで管理。終了の通知は一度だけ。 |
| [ReviewCaptureService.kt](../app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewCaptureService.kt) と [AppWindowCapture.kt](../app/src/main/java/com/shinpstudio/shogireviewoverlay/AppWindowCapture.kt) | 画面共有、世代、画像の受け渡し。active を変更できるのは開始と終了のみ。終了時のボタン更新を解析結果の配送から独立させる。 |
| [ReviewWorker.kt](../app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewWorker.kt) | モデルとエンジンを直列実行し、画像を解放する。処理中に期限を迎えた場合は次の押下を別のワーカーに渡す。2本とも戻らない場合は追加生成を止めて共有の再開を案内する。 |
| [ReviewAnalysis.kt](../app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewAnalysis.kt) | 新規認識、手番・合法手の判定と探索。入力できる結果だけを返す。チェックなしでは候補表示まで。実測経路でも駒を動かさない。 |
| [QuestReviewInputService.kt](../app/src/main/java/com/shinpstudio/shogireviewoverlay/QuestReviewInputService.kt) | 対象ウィンドウの確認、直前の画面一致、1回限りのジェスチャー。持ち駒は自分の駒台で一意に確定できる場合だけ。成り選択に触れない。 |
| [QuestInputVerifier.kt](../app/src/main/java/com/shinpstudio/shogireviewoverlay/QuestInputVerifier.kt) と [QuestInputSettlement.kt](../app/src/main/java/com/shinpstudio/shogireviewoverlay/QuestInputSettlement.kt) | 異なる時刻の2画像と、81マスおよび双方の持ち駒を照合。成りと不成の両方が合法でも、異なる選択結果を両経路で観測したら拒否する。確認処理が受け取る Sample に着手用のメソッドはない。 |
| [OverlayService.kt](../app/src/main/java/com/shinpstudio/shogireviewoverlay/OverlayService.kt) | active と枠調整状態を読み、両方のボタンを同時に更新する。押下を予約しない。 |

### 「検討中」の有効範囲

[ReviewInputSession.java](../app/src/main/java/com/shinpstudio/shogireviewoverlay/ReviewInputSession.java) はオーバーレイごとに作成する。枠調整の開始と完了で操作パネルを作り直す際は、現在の選択をチェックボックスに反映してからリスナーを付ける。枠調整中は引き続き解析不可。調整完了だけでは解析や入力を開始しない。解除すると直前の許可を破棄し、再度オンにしても古い解析結果には入力を許可しない。終了、サービス破棄後はオフで開始する。設定ファイルには保存しない。

### 期限と失敗時の動き

新しい画像の取得は950ms。押下から解析終了までの上限は1手入力ありで10秒、通常解析・実測は40秒。入力前の元画像は従来どおり8秒以内、再撮影から入力まで420ms以内。入力準備とジェスチャー完了待ちは合計2秒。着手確認の上限は完了通知から4.5秒／12秒。1枚の応答待ちは850ms。通常の確認経路では初回は着手完了の200ms後、以後は前の応答または応答期限から300ms後に再確認する。実際の撮影要求の間隔は別に制限する。端末のメインスレッド自体が停止した間は Android のタイマーもUIも実行できない。復帰後はコールバック処理でも期限を再確認する。

失敗時は成功扱いにせず、結果が不明な着手を再送しない。押し直すと認識キャッシュを消して最新画像を読む。自動観測は元の版で無効だったため手動サービスから未使用の分岐と専用ゲートを除外した。最終手マーカーの読み取りと判明している手番矛盾の拒否は残した。

## 解析と着手確認の高速化

Androidの[ウィンドウ撮影の判定](https://android.googlesource.com/platform/frameworks/base.git/+/f474c5c3e2d9f45c4360d8fc75ae8d416ed45996/services/accessibility/java/com/android/server/accessibility/AbstractAccessibilityServiceConnection.java#1372)は、同じウィンドウへの要求間隔が[333ms](https://android.googlesource.com/platform/frameworks/base/+/main/core/java/android/accessibilityservice/AccessibilityService.java#792)以下だと拒否する。[QuestScreenshotPacer.java](../app/src/main/java/com/shinpstudio/shogireviewoverlay/QuestScreenshotPacer.java) は入力直前の画像と着手後の確認を通じて撮影要求を340ms以上離す。遅延中に世代、期限、フォーカスが変わった場合は取り直さない。待ち時間は入力直前の420ms、観測ごとの850msの内側に含める。

着手完了から2枚目の撮影要求までを仮想時計で比較した。1枚目の応答時間にはコピーとハッシュ計算を含める。この表は従来の2回のウィンドウ撮影を使い、着手前の取得からジェスチャー完了までは143msと仮定。2枚目の取得、最終照合、UI更新は計測外。実機の速度は未測定。

| 1枚目の応答時間 | [変更前](https://github.com/shinp-dev/shogi-review-overlay/commit/fbd7bd624bae656ae58a08baf22e2362bfe21b9b) | 変更後 | 短縮 |
|---|---|---|---|
| 0ms | 720ms | 540ms | 180ms |
| 20ms | 740ms | 540ms | 200ms |
| 40ms | 760ms | 540ms | 220ms |
| 100ms | 820ms | 600ms | 220ms |

- 共有中は未接続の ImageReader を1つ準備する。押下後に初めて接続し、前のキューと保持画像を破棄する。画面サイズ変更や共有停止で予備も破棄する。
- 「検討中」がオンでアプリ共有が使用可能なら、エンジンの起動と初期設定を先に行う。局面の送信や探索はしない。定跡ヒットは起動を待たず、通常の探索は設定と合法手数を確認してから開始する。探索時間と候補数の設定は維持する。
- 1回の解析で合法手を生成し、探索、成り・不成の候補生成、入力直前の合法性チェックで共有する。入力直前の盤と持ち駒の画像一致は必須。ウィンドウ画像のコピーとハッシュ計算、解析用画像のハッシュ計算はバックグラウンドで行う。
- V8では、着手後の1枚目で期待局面の認識を先に進める。次の画像が別時刻で盤と持ち駒のRGBが一致し、同じ観測ペアと確認できたときだけ結果を使う。失敗、遅着、重複、補正、変化があれば先読み結果を使わない。異なる画素の共有画像は独立して読み、同じ着手結果か照合する。
- 押すたびに新しい画像の81マスと両駒台を読む。直前の着手を確認でき、同じ共有世代・許可・認識ワーカーと盤面枠が続く場合、V8は32×32の分類入力が全画素一致するマスだけ推論を省ける。変化したマスを再分類し、持ち駒、手番、合法手と入力直前の画面を毎回確認する。未確認の着手からは引き継がない。

### 画像処理と定跡の再利用

- 共有が使用可能になったら認識ワーカーでモデルを準備する。V8で使わない旧分類器は必要になった時に読み込む。画像の縮小係数だけを変換前後の長さで最大32組保持する。画素や推論結果はこの表に入れない。
- 検討用ワーカーは読み取り専用の定跡DB接続を使い、検索ごとに現在の局面と合法手を照合する。カーソルは毎回閉じ、接続はワーカー終了か検索例外で閉じる。単発の手入力SFEN解析では接続も毎回閉じる。
- [CaptureLease.java](../app/src/main/java/com/shinpstudio/shogireviewoverlay/CaptureLease.java) で Image と ImageReader の解放順を管理する。解析用と着手確認用の画像はワーカーでコピーし、推論前にワーカー側の保持を解除する。照合中に共有フレームが更新された場合の最終再照合は、UIを戻す瞬間の画像を確認するためメインスレッドで行う。
- [QuestRgbDigest.java](../app/src/main/java/com/shinpstudio/shogireviewoverlay/QuestRgbDigest.java) は32行ずつ読み、旧方式と同じ順番で全画素のRGBを照合する。合成画像の盤と両駒台の高さを1180、119、128行にしたテストでは、画素取得の呼び出しが1427回から45回に減った。処理時間の短縮率は端末で確認する。

### 1手入力時の表示と待ち時間

「検討中」がオンのとき、押下を受理した時点で前回の表示を消し、端末設定に従って触覚で知らせる。探索途中の候補生成と矢印表示を省き、確定手の入力後も矢印を描かない。ボタンは「解析中」「確認中」「解析」の順で切り替わる。入力を見送った理由や認識エラーは引き続き表示する。オフのときの解析と、独立した「実測」は従来どおり。

- 入力前に、対象ウィンドウを撮影直前と結果受領時に検査する。撮影結果の受領と入力の間に別の処理を予約しない。入力前の画像一致、期限、許可と合法性をすべて確認する。盤上の移動は移動先のタップ開始を105msから76msに変更。各タップは38ms、持ち駒打ちは従来の105ms間隔を使う。
- 成りの選択がなく、持ち駒を打たない通常手でV8を使うときは、ジェスチャー完了50ms後に共有フレームを調べる。ジェスチャー送信直前より新しい画像を補正なしで認識し、変更後の盤と両駒台が期待局面に一致した場合だけ、最初の観測として採用する。200ms後の通常撮影に先読みが間に合わなければ、予定どおり撮影する。
- 採用した場合、その観測から300ms以上離して未接続の ImageReader に切り替え、新しい共有画像を1回だけ要求する。同じウィンドウのフォーカス、画像の時刻差300ms以上、盤と両駒台のRGB一致、最新画像との一致を確認できれば着手後のウィンドウ撮影を省く。入力直前のウィンドウ撮影は毎回行う。
- 画像の取得・照合が90ms以内に完了しない場合や新しい画像と判断できない場合は従来のウィンドウ撮影に戻す。画像の不一致が判明した場合は新しいウィンドウ画像2枚を要求する。切り替え後の5秒間は共有画像の再取得を試さない。通常の確認期限は延長しない。
- ウィンドウ撮影で最初の観測と照合する場合、入力前より新しい撮影時刻、共有画像とのRGB一致、最終照合時の共有画像の一致を求める。2種類の取得元の時刻は互いに比較しない。エフェクトや撮影失敗で一致しなければ、通常の再確認を続ける。着手を再送する経路はない。
- 仮想時計で条件がそろうと、完了から最後の撮影要求までが従来の最短540msから350msになる。端末での撮影、照合、描画時間は別途かかる。先読みした後に絵が変わると通常より遅くなることもある。次回の押下は新しい画像から解析し直す。定跡がない場合の探索時間も設定どおり。

### 押下から再び押せるまでの時間

[直前の版](https://github.com/shinp-dev/shogi-review-overlay/commit/f16545224b203776d53279dd2f908748fcd67ab4)では、移動先タップで盤面が描き変わり、Androidの完了通知時点ですでに最後の共有フレームに切り替わっていると、その画像が比較の基準になっていた。その後に描画がなければ先読みは成立しない。この順序は仮想時計で再現できる。実機での発生頻度は未測定。

- 比較の基準は送信直前に1回だけ記録する。安定時間の起点は従来どおり完了通知後の観測時刻。従来のウィンドウ撮影に戻った場合は別途撮影した画像との一致まで確認する。最後まで共有フレーム自体が変わらなければ、同じ画像の再コピーと再計算を省く。共有画像が切り替われば最新画像を照合する。
- V8は同じ入力画像から盤面・両駒台を切り出し、[QuestFrameReader](../app/src/main/java/com/shinpstudio/shogireviewoverlay/QuestFrameReader.java) で並行に認識する。駒台用の専用スレッドは1本。画像本体と盤面の認識キャッシュは渡さない。失敗時も両方の終了を確認してから次の画像を処理する。補正用モデル3個は必要時に初期化する。
- 1手入力を有効にして共有の準備ができた時点で、同梱定跡の初回展開を開始する。初回検索は展開処理が終わっていれば待たずに進む。押下前に探索や入力を行わない。

設定画面に戻ると「直前の操作」に処理時間を表示する。合計は解析を受け付けてから処理を終えるまで。画面にボタンが再描画される時間は含まない。記録はプロセス内の直近1件で、実測ボタンとキャンセルでは上書きしない。

| 表示 | 含む時間 |
|---|---|
| 取得 | 共有画像の新規取得、コピー、入力前の画像照合用データ作成など |
| 認識 | 盤上の全マスと両駒台の読み取り、必要な補正 |
| 解析 | 合法手生成、定跡検索、必要時のエンジン起動と探索 |
| 入力準備 | 候補確定から入力直前の撮影待ち、画面・許可・期限の検査まで。「撮影待ち」は内訳なので合計に足さない |
| タップ | ジェスチャーの送信からAndroidの完了通知まで |
| 確認 | 着手後の安定確認。「画面共有で確認」または着手後のウィンドウ撮影の要求回数 |

### 連続押下の試算

仮想時計で通常手を200回繰り返し、確認後すぐ押し直したときの2回目以降を比較した。取得・認識80ms、入力前と着手後の撮影・照合はそれぞれ20ms、ジェスチャー114ms、移動先の描画はジェスチャー開始76ms後、最初の共有画像の判定は70msと仮定した。実機での所要時間や成功率は未測定。

| 条件 | 従来の確認 | 共有画像2枚で確認 |
|---|---:|---:|
| 定跡等で探索0ms | 824ms | 584ms |
| 300ms探索 | 884ms | 884ms |

探索0msの例では、次の入力前の撮影待ちが240msから0msになった。初回や、前の着手から十分に時間を置いた場合、この待ち時間はもともと発生しない。2枚目の取得・照合が遅い端末や描画が続く場面では逆に遅くなることがある。

## 検証と実機での観測

追加のJavaテスト10件で、選択の維持と解除、停止中の画像保持、解放競合100回、ランダムな200組の領域での旧方式との一致、駒台1画素の差を検証した。実機ではオン、オフの両方で「枠」から「調整完了」へ進み、選択が変わらないことを確認する。調整中に自分で切り替えた場合は最後に選んだ状態を維持し、「終了」から起動し直した場合はオフになることも確認する。

[状態遷移テスト](../app/src/test/java/com/shinpstudio/shogireviewoverlay/QuestReviewTurnTest.java) は仮想時計で51件を実行し全件通過。共有フレームの遅着、無応答、撮影時刻の重複、先読み後のエフェクト、キャンセル、成りを含む。Java 21のコンパイラをJava 17のソース・ターゲット設定で使用。ローカルではテストメソッドを検出するための注釈と簡易ランナーを使い、製品の状態管理クラスとテスト本体を直接実行した。連続200回、固定シードの2,000試行、無応答、遅着、失敗、世代取消相当のイベント、例外、期限切れを含む。画面の実タップやネイティブエンジンの実行は含まない。

[盤・持ち駒の照合テスト](../app/src/test/java/com/shinpstudio/shogireviewoverlay/QuestInputSettlementTest.kt) は追加済み。[変更前のmainの再実行](https://github.com/shinp-dev/shogi-review-overlay/actions/runs/51295231906)ではKotlinを含むテストと通常版APKビルドが通過。1手入力の実機確認は個人版（`-PpersonalReview`）または1手テスト版が必要。Pixel 8aでの速度は未測定。手元ではGradle 9.4.1の取得に失敗し、[元のCI](https://github.com/shinp-dev/shogi-review-overlay/actions/runs/51108434025) と [修正ブランチの初回CI](https://github.com/shinp-dev/shogi-review-overlay/actions/runs/51115165622) は、どちらも両OSで実行ステップが0件だった。

同じ turn の press_to_gesture_ms で押下からジェスチャー完了、settle_ms で完了から確認終了、total_ms で全体の経過時間を追える。成功例は end=CONFIRMED に絞り、prepared_hit と定跡ヒットの有無を分けて比較する。失敗率とタイムアウト数も併記する。

個人版のビルドとログ確認に使うコマンド

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug -PpersonalReview
adb logcat -v threadtime -s ShogiReviewOneMove ShogiPerf ShogiLabAB
```

対局後の検討画面で、チェックなし、通常手、ユーザーが成り・不成を選ぶ手、持ち駒打ちを順に確認する。次に、両ボタンを交互に押し、操作できない間の押下が後から実行されないことを確認する。確認中のチェック解除、他アプリへの切り替え、共有停止も試す。アプリ単体共有時に静止局面でも新しいフレームが来ること、座標と表示がずれないことは特に実機確認が必要。

| 同じ turn 番号で最後に見えるログ | 確認する箇所 |
|---|---|
| start のみ | 共有先の可視性、フレーム取得、メインスレッド。FRAME_TIMEOUT まで進むか。 |
| fresh_frame_received | 認識または探索。ShogiPerf と ShogiLabAB の所要時間、SCAN_TIMEOUT の有無。 |
| dispatch | 確定から送信直前までの decision_to_dispatch_ms、撮影間隔の待ちを含む preflight_wait_ms、画面取得と照合の window_check_ms、移動先タップの指定時刻 destination_ms を区別する。 |
| projection_prepared | 1枚目の共有画像の判定が成立。confirmed_by_projection が続けば新規共有画像で確認した。hybrid=true と verify が続けば新しい共有画像とウィンドウ画像で照合した。 |
| gesture_completed | 入力結果の通知。成功時だけ画像の再確認に進む。 |
| snapshot があり同番号の reply がない | 画像取得が無応答、または応答が遅着。次の番号か UNCONFIRMED に進むか。 |
| stable が false のまま | 取得失敗、着手前の絵、同一時刻、エフェクト継続。 |
| sourcesEqual が false | 両方の認識が同じ着手結果かを sameOutcome で確認する。 |
| end があり次の start がないのにボタンが灰色 | 進行状態の終了後。枠調整の有無、操作パネルの再構築、メインスレッドを調べる。 |

参考資料は Android の [アプリ単体共有](https://developer.android.com/media/grow/media-projection)、[VirtualDisplay.setSurface](https://developer.android.com/reference/android/hardware/display/VirtualDisplay#setSurface(android.view.Surface))、[AccessibilityService.takeScreenshotOfWindow](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshotOfWindow(int,java.util.concurrent.Executor,android.accessibilityservice.AccessibilityService.TakeScreenshotCallback))。将棋クエスト内の着手エフェクトは共有対象の一部になり得る。自アプリの矢印混入を示す実機証拠はない。
