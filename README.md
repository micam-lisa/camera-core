# camera-core

Core camera library for `micam-lisa` (`org.micam.lisa:camera-core`):
Direct Camera2 pipeline (CameraManager/CameraDevice/CaptureSession), capture queue and session management. Migrated from CameraX 2026-12-15 after CameraX session stalls on lisa's CamX HAL.
Device-agnostic by design — lens-role mapping lives in
[`device-lisa-config`](https://github.com/micam-lisa/device-lisa-config),
stabilisation negotiation in
[`eis-engine`](https://github.com/micam-lisa/eis-engine).

## API surface

- `CapabilityProbe.probeAll(context)` → `List<CamCapabilities>` from
  `CameraCharacteristics` (video-stabilisation modes, OIS modes, JPEG/video
  sizes, HSR sizes, manual-sensor ranges, RAW support). Single source of
  truth for gating features; logged under tag `CaptureProbe`.
- `CameraCore.bind(lifecycle, previewView, CoreConfig)` — binds
  Preview/ImageCapture/VideoCapture; programs public Camera2 keys via
  Camera2Interop (`CONTROL_VIDEO_STABILIZATION_MODE`, manual
  exposure/ISO/focus, capture intent).
- `takePhoto / takeBurst / startTimelapse / capturePanoramaFrames` — stills
  pipeline with optional watermark burn-in and portrait background blur
  (`PostProcess`, pure framework graphics).
- `startRecording / stopRecording` — `MediaRecorder` (H.264/AAC) to mp4 file.
- `CameraMode` enum: PHOTO, PORTRAIT, NIGHT, PRO, VIDEO, SLOW_MOTION,
  TIMELAPSE, PANORAMA.

Build standalone:

```bash
./gradlew :core:assembleRelease :core:testDebugUnitTest
```

Consumed by [`camera-ui`](https://github.com/micam-lisa/camera-ui) via Gradle
composite build. See [`docs`](https://github.com/micam-lisa/docs) and
[`docs/app-layer-gaps.md`](docs/app-layer-gaps.md) (App-Layer rows vs.
`PostProcess` implementation status).

> HAL is proprietary Qualcomm/Xiaomi (CamX + chi-cdk); this library is an
> app-layer capture pipeline over direct Camera2, not a HAL.

## License

Apache-2.0.
