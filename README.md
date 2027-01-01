# Video Photo Rip

A small app for Windows and Android that turns any moment of a video into a polished photo.

1. **Open a video**, or drop one on the window.
2. **Stop where you like.** Step frame by frame with the arrow keys, or press
   **Find sharpest** to jump to the least blurry frame within half a second.
3. **Grab photo.** The frame is enlarged with AI and given a light professional
   edit. Drag the divider to compare before and after, and scroll to zoom.
4. **Save** as JPEG or PNG.

Everything runs on your own device. No video or photo is uploaded.

## Getting the Windows app

Open the **Actions** tab on GitHub, choose the latest *Build Windows app* run and
download **VideoPhotoRip** at the bottom. Unzip it and run `VideoPhotoRip.exe`;
there is nothing to install. Pushing a tag such as `v0.1.0` also publishes the
app on the Releases page.

Windows may warn that the app is from an unknown publisher because it isn't
code-signed. Choose *More info → Run anyway*.

## Getting the Android app

Needs Android 10 or later. Download **VideoPhotoRip-Android** from the latest
*Build Android app* run, unzip it and open `VideoPhotoRip.apk` on the phone.
Android asks you to allow installing from that app the first time.

To update, install the newer APK over the old one. The version is shown on the
app's opening screen.

It works like the Windows app, with a few differences:

- Open a video from inside the app, or share one to it from your gallery.
- Photos are saved as JPEG in *Pictures/Video Photo Rip*.
- Videos larger than 1280 pixels default to 2×, which takes the same time as 4×
  but far less memory. You can switch to 4×.
- Keep the app open while it enhances; Android may stop it in the background.

## Good to know

- **Playback is silent.** The app is for picking a frame.
- **Size:** 4× by default, or 2× for videos larger than Full HD. A Full HD frame
  becomes 7680 × 4320 (33 megapixels).
- **Speed:** it uses your graphics card through DirectML when it can, and the
  processor otherwise. On a 4-core processor a Full HD frame takes about 45 seconds.
- **Look:** *Natural* corrects white balance, light, contrast, colour and
  sharpness within tight limits. *Vivid* goes further. *No colour edit* only enlarges.
- **Faces:** the AI can redraw a small or blurred face so that it no longer looks
  like the person. Faces are therefore found automatically (on your device; nobody
  is identified) and *Natural* keeps the real footage there. *Balanced* mixes in
  half of the AI version, and *Full AI* is the sharpest but least faithful.
- **HDR** phone video (HLG and HDR10) is converted to normal photo colours. On
  Android the phone does this itself, so results vary by model.
- AI enlargement cleans and sharpens, but can't recover what the camera never
  recorded. Small, distant faces and lettering stay approximate.

| Key | Action |
| --- | --- |
| Space | Play or pause |
| ← → | One frame back or forward |
| Enter | Grab photo |
| Ctrl+O, Ctrl+S | Open video, save photo |
| Esc | Back to the video |

## Android updates

Every build in GitHub Actions gets a higher version number (`1.0.<run number>`)
and is signed with the key in the `ANDROID_SIGNING_KEY` repository secret, which
is the keystore file encoded as base64. Android refuses updates signed with a
different key, so keep a backup of it and never commit it. Builds of `main` fail
if the secret is missing; on other branches they fall back to a temporary key.

## Development

```
pip install -r requirements.txt pytest pyinstaller
python -m videophotorip     # run
python -m pytest            # test
python build.py             # make dist/VideoPhotoRip.exe (on Windows)
```

| File in `videophotorip/` | Purpose |
| --- | --- |
| `video.py` | Frame-accurate reading, rotation, colour and HDR conversion |
| `enhance.py` | AI upscaling and the finishing edit |
| `player.py` | Background playback thread |
| `views.py`, `window.py` | The interface |

The Android app is in `android/` (Kotlin, no UI libraries) and shares the model
files. `Enhance.kt` and `Faces.kt` mirror `enhance.py`, so change them together. Build it with
Android Studio, or `gradle assembleRelease` in that folder.

Upscaling uses [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN)
(`realesr-general-x4v3`, BSD 3-Clause, licence in `videophotorip/models`),
converted by `tools/convert_model.py`. Faces are found with
[YuNet](https://github.com/ShiqiYu/libfacedetection.train) (BSD 3-Clause). The packaged app also contains Qt/PySide6
(LGPL) and FFmpeg via PyAV (LGPL/GPL); check their terms before distributing
it commercially.
