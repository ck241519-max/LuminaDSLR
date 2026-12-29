# LuminaDSLR

A native Android DSLR Pro Camera app built with **Camera2 API**, **OpenGL ES 2.0 real-time GLSL shaders**, **on-device ML Kit AI subject segmentation**, and a built-in **Lumina Studio** post-editor.

## Features
- **DSLR Bokeh & Background Color**
  - On-device **AI Subject Cutout** (`f/1.2` – `f/16` aperture slider) — works 100% offline
  - **Radial** & **Tilt-Shift** optical bokeh modes for objects, food, and landscapes
  - **Background Color Modes:** Natural, Color Pop (B&W bg), Moody Dark, Golden BG, Cool Teal BG, Studio BW + manual BG Saturation & Brightness sliders
- **Pro Focus & Focus Peaking**
  - Tap-to-Focus & Long-Press `AF/AE LOCK`
  - Hardware Manual Focus (`MF FOCUS`) slider (∞ to Macro where supported)
  - Real-time GPU Sobel **Focus Peaking** (`GREEN` / `RED` / `AMBER`)
- **Stabilization & Clean Sharp Shots**
  - Automatic hardware **OIS** + **EIS**
  - Electronic **Horizon Level** (snaps green when level)
  - **STEADY** anti-shake shutter assist + multi-frame burst denoise stacking (`NIGHT` 3-frame, `STEADY` 2-frame)
  - `3s` / `10s` shutter timer
- **Live Color Grading & Film LUTs**
  - 60fps real-time preview with **10 Camera/Film LUTs:** Natural, Canon Warm, Sony Cine, Fuji Film, Teal&Org, Moody, Golden, Vivid HDR, Leica B&W, Kodak 400
  - **11 Manual Sliders:** Exposure, Contrast, Highlights, Shadows, Saturation, Vibrance, Temperature, Tint, Clarity, Vignette, Film Grain
  - Hold `ORIG` button for instant before/after compare
- **Manual Pro Controls**
  - Manual **ISO** (`50`–`3200`), **Shutter Speed** (`1/4000s`–`1s`), **EV**, **White Balance** (`3200K`–`7500K`), **`RAW+JPG` (`.dng`)**, live **RGB Histogram**, composition grids (`3x3`, `PHI`, `LEVEL`), zoom (`1x / 2x / 3x / 5x` + pinch), and `4:3 / 16:9 / 1:1`
- **Lumina Studio Post-Editor**
  - Import any photo from gallery or edit your latest capture with full AI bokeh, background color, LUTs, and color grading, saved in HD to `DCIM/LuminaDSLR/`.

## Download APK
Grab the latest signed APK from the [**Releases**](../../releases/latest) page.
- Requires Android 7.0+ (`minSdk 24`, `targetSdk 35`)
- SHA-256 (`LuminaDSLR-v1.0.apk`): `1b52ec6b923d4c5063858ea558e13ed2f4f3a7485ff2c168b5a05ca1578b92af`
