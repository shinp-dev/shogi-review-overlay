# Experimental v8 on-device recognition

The v8 model format uses a board grid CNN (81 x 3 x 24 x 24), a hand strip detector (2 x 3 x 48 x 320), and a digit strip detector (2 x 3 x 96 x 640). All models use ONNX opset 13 and ship in the APK. The 320x320 board is sampled in a single 81-cell batch. The hand and digit detection threshold is 0.15.

The Shogi Quest path reads the three calibrated regions from the original screenshot and downsamples only the board crop to 160 px wide, preserving its aspect ratio. It uses the original board sampling grid and model input dimensions. The hand and digit inputs are built from the original-resolution tray crops.

Shogi Quest selects the models in `shogi_v8/quest/`. The hand and digit models were fine-tuned on Quest replay screenshots and augmented crops with the same manual frame input used by the app. In desktop evaluation on screenshots from a reserved match, the board and both hands matched the game record in all 116 positions with both the standard-like and narrower hand frames. Shogi Wars selects the original `shogi_v8/` models exported from shogi-detector-bench v8.

Version `0.4.6-dnn` further trains the Quest hand and digit models on the same training match using hand crops based on the saved Pixel 8a frame settings. On the 116-position replay set, desktop evaluation using the saved device frames improved from 43 to 111 complete matches. Both reference frame configurations retained 116 complete matches on the same set. The replay data and v2 evaluation are available in the [dataset release](https://github.com/shinp-dev/shogi-review-overlay/releases/tag/quest-dnn-v2-data).

Version `0.4.7-dnn` adds Quest hand-lance examples in both orientations, board augmentation for all 28 non-empty classes, and additional promoted-knight examples to distinguish them from promoted silvers. The desktop replay checks had 118/118 complete matches on the previously evaluated match and 116/116 on the other replay set using the saved Pixel 8a frame geometry. These results cover recognition of recorded screenshots on a PC.

Settings: enable 新DNN認識（試験版） (default on); use 枠 to select 上持ち駒 / 盤面 / 下持ち駒 independently. Move the active rectangle, resize with bottom-right handle, 完了 saves all three for the selected app. Avoid clocks and include count badges. Top and bottom rectangles must not overlap the board. All annotation ink is hidden while capturing in v8. Recognition failures fail closed; switch off the experimental recognizer to use the existing path. As before, the user selects the side to move and must only use this for post-game review.

Original model blob SHA-1s: board.onnx: a8537d3cd945ce4681bb1e78820b137b4671effa; digit.onnx: be2b1ed69008efb65682e3597581497260b247ad; hand.onnx: 81c60b4ae68457e8a7a13d5ebabff5b87d9c01f6.

## Capture latency and automatic replay analysis

- Manual capture gives the overlay 150 ms to redraw, drains any queued frame, and attaches the display surface. The first frame that can be acquired starts recognition. If no frame arrives, a final acquisition runs after a 950 ms timeout. Measure capture, recognition, and engine time separately on the Pixel 8a and verify that the controls and recognition marks stay out of the capture.
- Explore opt-in automatic analysis for confirmed, completed replays. When stepping through a match, wait for a stable and validated position, skip repeats, and discard results if the board has advanced. Preserve the manual analysis button and validate rapid forward and backward stepping. Automatic analysis must stay inactive during live games.

## 0.4.8 Quest crop-jitter recovery

Quest first uses the existing RGB board and hand-kind networks with a new red-count detector. If the complete inventory is invalid, it can retry the previous count model and then a board model trained with translated crops and two additional dark/red stroke channels. The fallback also requires valid kings and total piece inventory, preserves the original result if still uncertain, and defers promoted-lance labels to the original board model. The Shogi Wars models and normal analysis flow are unchanged.

PC replay checks on a separate 116-position Quest game: the RGB+stroke candidate matched 116/116 boards at the normal frame and 463/464 boards across four artificial offset configurations (the shipped RGB model matched 234/464 under the same offsets). The new count model with the unchanged hand-kind model matched both hands in 116/116 normal and 464/464 shifted cases (previously 462/464 shifted). Training used game 01 of the replay dataset and did not use the evaluation game. These are per-model replay scores, not Android-device or end-to-end recovery scores; the six-pawn case was not covered.

## 0.4.9 Quest single-square recovery

The normal Quest crop remains 160 pixels wide. After both count paths fail, the stroke model rereads only occupied squares of an excess piece kind when one kind is off by +1 and another by -1. Any correction must retain the piece owner, complete a valid inventory, and be the only compatible board/hand result. Empty-square changes, king changes, and promoted-lance recovery are excluded. No full-board replacement or choice between ambiguous candidates is made. The shipped weights are unchanged; the recovery model now supports a variable number of tiles.
