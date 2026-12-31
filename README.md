# VisionStab

Vision-only video stabilization for Android phones without a gyroscope or
electronic stabilization.

VisionStab intercepts camera output inside apps via LSPosed, estimates motion
from the image itself using block matching, and compensates it on the GPU.
It works with Camera2 sessions (preview and recording) and Camera1 previews,
so it can be used with the stock camera, WhatsApp, Instagram, TikTok, and
other camera apps.

## Features

- Stabilizes video using only the camera image (no IMU or gyroscope).
- Fixed 1.25x center crop to avoid edge gaps.
- On/off switch and adjustable strength (0–100%).
- Modern libxposed API 102 module with `XposedService` remote preferences.
- Universal scope option for rooted Vector/LSPosed setups.

## Requirements

- Android 9 or newer (minSdk 28).
- Root access with a libxposed API 102 framework compatible with
  `XposedService` (for example Vector-TS 1.0).

## Install

1. Build the APK or download it from the GitHub Actions artifact/release
   and install it.
2. Enable VisionStab in Vector/LSPosed and add the camera apps you want to
   its scope. On rooted setups with `/data/adb/lspd/cli`, the app's
   **Aplicar alcance universal (root)** button can add all camera apps.
3. Force-stop and reopen the target app, or reopen the camera.

Settings are read when a new camera surface is created; reopen the camera
after changing the switch or strength.

## Notes

- Camera1 recording is preview-only; Camera1 MediaRecorder output is not
  stabilized.
- HDR, 10-bit, and other non-EGL/YUV camera outputs pass through untouched.
- Low-texture scenes can weaken motion tracking.
- Logs: `adb logcat -s VisionStab VisionStab/GL`.

## Build

Requires JDK 17, Android SDK 37 (`platforms;android-37.0` and build-tools
37.0.0), AGP 9.5.3 and Gradle 9.6.0.

```sh
gradle assembleDebug
```

The GitHub Actions workflow builds the debug APK automatically.
