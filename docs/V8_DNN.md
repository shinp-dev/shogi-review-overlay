# Experimental v8 on-device recognition

Models exported from shogi-detector-bench v8: board grid CNN (81 x 3 x 24 x 24), hand strip detector (2 x 3 x 48 x 320), digit strip detector (2 x 3 x 96 x 640). All three use ONNX opset 13, bundled in APK; no model download. Python PyTorch and PC OpenCV DNN outputs matched within 0.0001 on test tensors. Source checkpoint validation: 127/128 new synthetic positions exact, no false accepts; real app screenshots and Android latency not validated. The 320x320 board is sampled in a single 81-cell batch. Hand/digit thresholds: 0.15. Existing recognition and USI engine remain available.

Settings: enable 新DNN認識（試験版） (default on); use 枠 to select 上持ち駒 / 盤面 / 下持ち駒 independently. Move the active rectangle, resize with bottom-right handle, 完了 saves all three for the selected app. Avoid clocks and include count badges. Top and bottom rectangles must not overlap the board. All annotation ink is hidden while capturing in v8. Recognition failures fail closed; switch off the experimental recognizer to use the existing path. As before, the user selects the side to move and must only use this for post-game review.

Model blob SHA-1s: board.onnx: a8537d3cd945ce4681bb1e78820b137b4671effa; digit.onnx: be2b1ed69008efb65682e3597581497260b247ad; hand.onnx: 81c60b4ae68457e8a7a13d5ebabff5b87d9c01f6.
