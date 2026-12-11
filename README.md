# Number Finder / Znajdź numer

Android app (Kotlin, CameraX + ML Kit text recognition, fully offline) that watches through the rear camera and
draws a red outline around every place where the number you typed appears — handy for finding one 4-digit bin
label on a shelf full of them.

* Numeric search field; matches digit sequences in the recognised text, ignoring spaces / dots / dashes between digits.
* Only whole numbers match (`6461` does not light up inside `64615`), and only the matching digits are boxed.
* Tolerates common OCR confusions (O/o/D→0, I/l/|→1, S→5, B→8, Z→2, G→6) with strict rules so random words never match.
* High-resolution analysis (≈5 MP, 4:3) for small labels, tap to focus, pinch / button zoom, torch, match counter.
* Boxes stay for ~0.8 s after OCR misses a frame, so they do not flicker.
* English and Polish UI (system language). minSdk 24, target 36. Package `pl.vashats.numberfinder`.

## High-detail photo scan (1.2.0)
Three ways to get a sharp photo, all ending in the same tiled OCR and a zoomable result:
* **Camera app** (primary): launches the phone's own camera app (`ACTION_IMAGE_CAPTURE` into a FileProvider file), so the photo has the stock camera's quality and multi-frame processing.
* **Gallery** and **Share → Number Finder** (`ACTION_SEND image/*`): analyse any existing photo.
* **Quick scan**: in-app still. Live analysis is unbound and only preview + a max-size `ImageCapture` (JPEG quality 100) are bound, with CameraX Extensions AUTO, then HDR, when the phone offers them; autofocus is given time to settle.

The photo stays a file; nothing is downsampled for OCR or display. OCR passes (cheapest first, later ones only if nothing was found
or when you press SEARCH DEEPER): COARSE = overview + 1280 px tiles (256 px overlap) decoded with `BitmapRegionDecoder`;
FULL = the same at full resolution for pictures above 4608 px; DEEP = 768 px tiles upscaled 2x for tiny text. Tiles are rotated
upright by us (EXIF rotation) and OCR'd with rotation 0. Matches touching a tile's cut edge are ignored (a cut "64915" must not read as 6491), duplicates from the overlaps are collapsed.
The result view (`ScanPhotoView`) shows a small overview bitmap and decodes sharp tiles from the full-resolution file for whatever part you zoom into.

## Debug view
Long-press the counter pill at the bottom: yellow boxes show every line the OCR recognised (with its text), plus the
analysis buffer size, rotation and which coordinate mapper is in use; on a photo also the JPEG size in MP, EXIF rotation, source, extension mode, per-pass times. Long-press again to turn it off.

## Coordinates (lesson from 1.0.0)
ML Kit reports boxes in the *unrotated camera buffer*, not the upright picture. 1.0.0 treated them as upright, which on a
portrait phone (rotation 90) gave tall, narrow, shifted boxes. 1.0.1 maps buffer -> preview with CameraX's
`CoordinateTransform(ImageProxyTransformFactory, PreviewView.outputTransform)`, with `BufferToView` (unit-tested for
rotations 0/90/180/270) as fallback.

## Code map
* `DigitMatcher.kt` – matching rules (pure Kotlin, unit-tested)
* `Geometry.kt` – `ViewTransform` / `BufferToView`: camera buffer → PreviewView (FILL_CENTER) mapping (unit-tested)
* `MlKitAdapter.kt` – ML Kit `Text` → plain `OcrLine`s (symbol-level boxes)
* `Tiling.kt` – tile grid, upright→raw rect, merge/de-dup of tile results (unit-tested); `ScanRunner.kt`, `ScanPhotoView.kt`
* `MatchSmoother.kt`, `OverlayView.kt`, `MainActivity.kt`

## Build
```
export JAVA_HOME=/path/to/jdk-17
./gradlew testDebugUnitTest lintRelease assembleRelease bundleRelease
```
Release signing reads `keystore.properties` (not in git): `storeFile`, `storePassword`, `keyAlias`, `keyPassword`.
Without it the release build is unsigned.
