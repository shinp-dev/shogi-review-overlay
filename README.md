# 将棋クエスト レビュー 0.4.41

## 0.4.41 personal review build (2026-12-23)
- Explicit post-game review input holds the automatic probe/analysis gate until independent settlement succeeds or terminates. Automatic observation and input reservation are serialized, and after completion the next automatic observation starts fresh. Unstable frames are retried; no extra move is queued. 177 JVM tests passed (46 suites, zero failures), including four new gate tests. APK signature matches 0.4.40. Physical device interaction is not yet verified.

## 0.4.40 personal review build (2026-12-23)
- Build: `./gradlew :app:testDebugUnitTest :app:assembleDebug -PpersonalReview`. The APK uses the existing personal package `com.shinpstudio.shogireviewoverlay.personal`, versionCode 44. Normal unchecked analysis remains unchanged. This is intended only for explicitly selected post-game review.
- One requested review move owns the input gate until the gesture callback, independent stable window screenshots, current app-window screen agreement and verification of the expected position. Repeated button presses are not queued. Timeout or missing evidence reopens the controller with a failure status; it does not issue an extra move.
- Missing previous-move marker alone no longer blocks input. A known contradictory turn, invalid board, and unverified input target still block.
- Drop input uses one unique recognized matching piece/count box within the selected side's hand tray. Promotion choices remain user taps; either legal outcome of the same source/destination is accepted.
- A narrowly checked promoted-knight to promoted-lance correction runs only after the usual recognition fails, where fixed hand inventory identifies exactly one excess knight and missing lance and the independent template has adjacent agreeing samples and no qualifying contradiction. General model and template thresholds are unchanged.
- Validation: 173 JVM unit tests passed, zero failures (45 suites), APK ZIP and signature verified; on-device interactive review remains unverified. A supplied recording reproduced transient phantom-king output from a position-effect label in the local ONNX replay; the sample's raw image and personal game data are not included.

将棋クエストの対局後の振り返り・観戦用Androidオーバーレイです。自分の対局中には使用しないでください。ネット接続なしで動作します。

## 使い方
1. 「解析オーバーレイを開始」を押して、画面共有の対象に将棋クエストを選びます。
2. ピンクの最終手を自動で追います。手動の解析ボタンでは、次に指す駒の向きを指定します。必要に応じて盤面・上下の持ち駒を「枠調整」で調整し、「枠セットを保存・切替」でまとめて保存できます。
3. 設定の「レビューに11miniを使う（1秒）」がオフなら従来のやねうら王（MaterialLv1）です。オンの場合もクイック300msは従来エンジンです。Android 14未満では11miniは選択できません。定跡は共通で、選んだエンジンの実検索中は最初に揃った候補を「暫定」と表示します。

## 更新と署名
- 既存のアプリIDは `com.shinpstudio.shogireviewoverlay`。以前と同じ鍵で署名した更新であれば、Androidが保存済み設定を維持します。Questの保存枠・盤面補正・枠セットのキーは変更していません。
- `-PquestPreview` は別IDの検証版です。本番版に上書きせず、既存版の設定も読みません。オーバーレイは一度に1アプリだけ起動してください。元アプリのアンインストールは不要です。
- ウォーズ選択と実行時のモデルを外しました。従来のテスト資料や文書は参考として残しています。

## ビルド
JDK 17以上、Android SDK API 37 / Build Tools 36.0.0、Gradle Wrapper 9.4.1、Python 3。ARM64バイナリ同梱のため、通常ビルドにNDKは不要です。
`./gradlew :app:testDebugUnitTest :app:assembleDebug -PquestPreview`
定跡の仕組みは [docs/REVIEW_BOOK.md](docs/REVIEW_BOOK.md) を参照。AB2と同じ定跡を同梱します。定跡をビルド時に再生成するか、SHA-256で照合済みの `review-book-v2.sqlite` を `SHOGI_LAB_BOOK_SQLITE` で指定できます。

従来エンジンの対応ソースは [docs/ENGINE.md](docs/ENGINE.md)、11mini ARM64の対応ソース・ビルド方法は同梱の `third_party/11mini/11mini-android-arm64-corresponding-source.zip`。11mini評価ファイルは同梱のMITライセンス参照。研究用の認識高速化は今回混ぜていません。

## 0.4.28 安定判定検証
- 新しいフレームだけを観測に数えます。160msの安定待ちと120msの確認周期は不変です。Android 17のアプリ単体共有では、盤面の着手マーク・駒の変化だけでなく上下の持ち駒画像も比較します。旧OSの全画面共有ではオーバーレイ表示切替の影響を避けるため、従来の盤面プローブと認識後の駒の照合を維持します。
- 確定済みと同じ画像なら全認識と探索を省きます。実画像が違っても、認識結果の盤面・持ち駒・手番と解析設定が一致する場合は探索だけを省きます。罫線や駒マスを外側の画像から補正したケースは後者に限定します。再表示時にも現在の局面を照合します。
- Android 17 SDKはそのまま。C++化や枠の既定値変更は含みません。Pixel上のカメラ／描画を含む速度は未計測です。
- 0.4.26検証版とも別アプリIDです。従来のアプリや設定は削除しません。

## 安定判定の設計メモ
[採用した範囲と、追加の高速化候補](docs/QUEST-STABILITY-DECISIONS.md)
