# App-layer gap check (2026-12-14)

Source: `re-camera-app/docs/feature-matrix.md` rows classified **App-Layer**,
compared against `camera-core` (`PostProcess`, capture pipeline).

| # | App-Layer feature | Implemented? | Where / gap |
|---|---|---|---|
| 8 | Documents (edge detect/correct) | ❌ Not implemented | Stock uses APK-bundled `libDocumentProcess.so` (proprietary). No edge-detection/correction code in `camera-core`; capture-only. Gap: needs an app-layer CV implementation (no HAL dependency). |
| 13 | Filters / colour styles | ✅ Yes | `ColorFilters` (Mono/Sepia/Vivid/Cool/Warm pure pixel math) + `PostProcess.applyColorFilter` + UI cycle button; unit-tested, CI-built. Stock LUTs themselves proprietary — clean-room equivalents. |
| 14 | Watermark | ✅ Yes | `PostProcess.burnWatermark` (Canvas text burn-in, tested on device with timestamp lines). |
| 15 | Voice shutter | ✅ Yes (UI) | `camera-ui` SpeechRecognizer keyword trigger; `camera-core` capture path is recognizer-agnostic. |
| 16 | Timed burst | ✅ Yes | `CameraCore.takeBurst` (sequential `takePhoto`, queue-safe across rebinds). |
| 17 | Hand-gesture shutter | ❌ Blocked | ArcSoft gesture libs are proprietary APK-bundled binaries; reimplementing gesture recognition is out of scope without the libs. Listed, not attempted. |
| 18 | Barcode / QR scanner | ❌ Not implemented | Stock bundles ML Kit + `libbarhopper_v3`. No scanner dependency/use-case in `camera-core` v1. Gap: add ML Kit barcode use-case (app-layer only). |
| 25 | Time-lapse | ✅ Yes | `CameraCore.startTimelapse` (interval stills to MediaStore). |
| 34 | Vlog / short-video filters + editor | ❌ Not implemented | ijkplayer filter/editor surface; no editor in `camera-core`. Gap: editor is a separate product surface (app-layer). |

**Summary:** 5 of 9 App-Layer rows implemented (13, 14, 15, 16, 25). Open gaps:
Documents correction (8, partial via native-ports `DocumentEnhance`), Barcode (18), Vlog editor (34) —
all implementable at the app layer without HAL access; Hand-gesture (17) is
blocked on proprietary ArcSoft libs. No HAL-Private feature is implemented or
claimed here.
