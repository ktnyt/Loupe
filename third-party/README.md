# Third-party sources

ThumbHash Java: https://github.com/evanw/thumbhash
Pinned commit: a652ce6ed691242f459f468f0a8756cda3b90a82
Upstream source copied without modification to app/src/main/java/com/madebyevan/thumbhash/ThumbHash.java.
MIT copyright and license: thumbhash-LICENSE.md; also packaged in assets/licenses/thumbhash.txt.

## Offline review detector

[TensorFlow EfficientDet Lite0 V1](https://www.kaggle.com/models/tensorflow/efficientdet/tfLite/lite0-detection-metadata/1)
is distributed under Apache 2.0, as recorded in the model metadata.
The unmodified `1.tflite` from the [publisher archive](https://www.kaggle.com/api/v1/models/tensorflow/efficientdet/tfLite/lite0-detection-metadata/1/download)
is packaged as `app/src/main/assets/efficientdet_lite0.tflite`.
SHA-256: `2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b`.

[LiteRT](https://github.com/google-ai-edge/LiteRT) is resolved from Google Maven
(`com.google.ai.edge.litert:litert` and `litert-api`, 1.4.1).
Both runtime AARs contain the same LICENSE. The app packages it with the model
at `app/src/main/assets/licenses/efficientdet-litert.txt`.
