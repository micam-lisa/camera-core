# App-layer gap check (2026-12-14)

Source: `re-camera-app/docs/feature-matrix.md` rows classified **App-Layer**,
compared against `camera-core` (`PostProcess`, capture pipeline).

| # | App-Layer feature | Implemented? | Where / gap |
|---|---|---|---|
| 8 | Documents (edge detect/correct) | ✅ Yes (clean-room) | `DocumentPerspective` quad detect + Coons warp + enhance (`PostProcess.warpDocument`, UI Doc=Binary); unit-tested on synthetic quads. Original algorithm, not Xiaomi's lib. |
| 13 | Filters / colour styles | ✅ Yes | `ColorFilters` (Mono/Sepia/Vivid/Cool/Warm pure pixel math) + `PostProcess.applyColorFilter` + UI cycle button; unit-tested, CI-built. Stock LUTs themselves proprietary — clean-room equivalents. |
| 14 | Watermark | ✅ Yes | `PostProcess.burnWatermark` (Canvas text burn-in, tested on device with timestamp lines). |
| 15 | Voice shutter | ✅ Yes (UI) | `camera-ui` SpeechRecognizer keyword trigger; `camera-core` capture path is recognizer-agnostic. |
| 16 | Timed burst | ✅ Yes | `CameraCore.takeBurst` (sequential `takePhoto`, queue-safe across rebinds). |
| 17 | Hand-gesture shutter | ❌ Blocked | ArcSoft gesture libs are proprietary APK-bundled binaries; reimplementing gesture recognition is out of scope without the libs. Listed, not attempted. |
| 18 | Barcode / QR scanner | ✅ Yes | `BarcodeAnalyzer` (ML Kit `barcode-scanning` 17.3.0, standalone) + BARCODE mode live-scan in UI. CI-built; on-device scan pending reconnect. |
| 25 | Time-lapse | ✅ Yes | `CameraCore.startTimelapse` (interval stills to MediaStore). |
| 34 | Vlog / short-video filters + editor | ❌ Not implemented | ijkplayer filter/editor surface; no editor in `camera-core`. Gap: editor is a separate product surface (app-layer). |

**Summary:** 7 of 9 App-Layer rows implemented (8, 13, 14, 15, 16, 18, 25). Open gaps:
Vlog editor (34) —
all implementable at the app layer without HAL access; Hand-gesture (17) is
blocked on proprietary ArcSoft libs. No HAL-Private feature is implemented or
claimed here.

## HAL-gap remakes implemented at app layer (2026-12-15)

- Row 5 Super Night → `takeNightStack` mean stack (MFNR-lite).
- Row 11 HDR photo → `takeHdrBracket` −2/0/+2 EV manual-exposure brackets + weighted merge.
- Row 30 Auto-zoom → ML Kit face-size zoom (`FaceEffects.autoZoomRatio`).
- Row 32 Dolly zoom → synchronised zoom ramp during recording (`startRecordingDolly`).
- Row 33 Clone → two-shot diff composite (`CloneComposite`).
- Row 39 Beauty → face-region smoothing blend (`FaceEffects.smoothRegion`).
- Smile trigger (voice-shutter class) → ML Kit smiling-probability capture.
