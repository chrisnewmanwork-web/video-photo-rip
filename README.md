# Video Photo Rip

A small Windows app that turns any moment of a video into a polished photo.

1. **Open a video**, or drop one on the window.
2. **Stop where you like.** Step frame by frame with the arrow keys, or press
   **Find sharpest** to jump to the least blurry frame within half a second.
3. **Grab photo.** The frame is enlarged with AI and given a light professional
   edit. Drag the divider to compare before and after, and scroll to zoom.
4. **Save** as JPEG or PNG.

Everything runs on your PC. No video or photo is uploaded.

## Getting the app

Open the **Actions** tab on GitHub, choose the latest *Build Windows app* run and
download **VideoPhotoRip** at the bottom. Unzip it and run `VideoPhotoRip.exe`;
there is nothing to install. Pushing a tag such as `v0.1.0` also publishes the
app on the Releases page.

Windows may warn that the app is from an unknown publisher because it isn't
code-signed. Choose *More info → Run anyway*.

## Good to know

- **Playback is silent.** The app is for picking a frame.
- **Size:** 4× by default, or 2× for videos larger than Full HD. A Full HD frame
  becomes 7680 × 4320 (33 megapixels).
- **Speed:** it uses your graphics card through DirectML when it can, and the
  processor otherwise. On a 4-core processor a Full HD frame takes about 45 seconds.
- **Look:** *Natural* corrects white balance, light, contrast, colour and
  sharpness within tight limits. *Vivid* goes further. *No colour edit* only enlarges.
- **HDR** phone video (HLG and HDR10) is converted to normal photo colours.
- AI enlargement cleans and sharpens, but can't recover what the camera never
  recorded. Small, distant faces and lettering stay approximate.

| Key | Action |
| --- | --- |
| Space | Play or pause |
| ← → | One frame back or forward |
| Enter | Grab photo |
| Ctrl+O, Ctrl+S | Open video, save photo |
| Esc | Back to the video |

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

Upscaling uses [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN)
(`realesr-general-x4v3`, BSD 3-Clause, licence in `videophotorip/models`),
converted by `tools/convert_model.py`. The packaged app also contains Qt/PySide6
(LGPL) and FFmpeg via PyAV (LGPL/GPL); check their terms before distributing
it commercially.
