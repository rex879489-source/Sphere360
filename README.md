# Sphere 360

Finds every equirectangular photosphere on the device (by GPano XMP metadata, hidden `.folders`
included) and opens them in a full-resolution OpenGL ES 3 viewer.

## Build the APK
1. Open this folder in **Android Studio** (Koala / 2024.1 or newer; JDK 17 is bundled).
2. Let Gradle sync (it downloads Gradle 8.7 + Android Gradle Plugin 8.5.2 automatically).
3. **Build > Build Bundle(s) / APK(s) > Build APK(s)** -> `app/build/outputs/apk/debug/app-debug.apk`
   (or run on a connected phone with the green Run button).

## Use
* First launch: tap **Allow access to all files** and enable the switch for Sphere 360, then go back.
* Grid: edge-to-edge 2:1 previews with the file name on top. Top-right: **sort** (Newest, Oldest,
  Name A-Z, Name Z-A) and **refresh**.
* Viewer: swipe = look around (with inertia), pinch = zoom, double-tap = quick zoom, back = close.

## How quality is kept
* A fast 4096px base appears first, then the original image streams in as seam-free padded tiles
  (BitmapRegionDecoder), so 12k/16k/24k px images are shown at native resolution, not downscaled
  to the GPU texture limit.
* Mipmaps + trilinear + anisotropic filtering, 2-degree sphere mesh, sRGB colour handling.
* Very large images fall back to 1/2 resolution only if they would exceed ~15% of device RAM.
* Zoom-in is limited to ~3.5 screen pixels per image pixel.
