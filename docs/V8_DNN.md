# Experimental v8 on-device recognition

The v8 model format uses a board grid CNN (81 x 3 x 24 x 24), a hand strip detector (2 x 3 x 48 x 320), and a digit strip detector (2 x 3 x 96 x 640). All models use ONNX opset 13 and ship in the APK. The 320x320 board is sampled in a single 81-cell batch. The hand and digit detection threshold is 0.15.

Shogi Quest selects the models in `shogi_v8/quest/`. The hand and digit models were fine-tuned on Quest replay screenshots and augmented crops with the same manual frame input used by the app. In desktop evaluation on screenshots from a reserved match, the board and both hands matched the game record in all 116 positions with both the standard-like and narrower hand frames. Shogi Wars selects the original `shogi_v8/` models exported from shogi-detector-bench v8.

Settings: enable 新DNN認識（試験版） (default on); use 枠 to select 上持ち駒 / 盤面 / 下持ち駒 independently. Move the active rectangle, resize with bottom-right handle, 完了 saves all three for the selected app. Avoid clocks and include count badges. Top and bottom rectangles must not overlap the board. All annotation ink is hidden while capturing in v8. Recognition failures fail closed; switch off the experimental recognizer to use the existing path. As before, the user selects the side to move and must only use this for post-game review.

Original model blob SHA-1s: board.onnx: a8537d3cd945ce4681bb1e78820b137b4671effa; digit.onnx: be2b1ed69008efb65682e3597581497260b247ad; hand.onnx: 81c60b4ae68457e8a7a13d5ebabff5b87d9c01f6.
