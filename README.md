# VisionStab (LSPosed module)

Vision-only video stabilization for Android phones without a gyroscope or electronic stabilization. It estimates camera motion from the image itself and compensates it with a GPU transform, intercepting Camera2 sessions inside each app via LSPosed.

## Status

- Offline proof: FFmpeg vidstab two-pass stabilization produced a clean result on a Moto E7 Plus (no gyro hardware).
- Phase 1 (this code): substitutes Camera2 output surfaces with proxy SurfaceTextures and renders frames to the original surface through EGL/GLES2 with a static center crop. Goal: prove surface interception works in real apps.
- Phase 2: causal vision tracker + trajectory smoothing fed to the shader.

## Install

1. Install LSPosed (Magisk).
2. Build or download app-debug.apk and install it.
3. In LSPosed manager enable VisionStab and select its scope. Force-stop target app after changing scope.
4. Logs: logcat filter VisionStab (tag Xposed).

Warning: hooks modify WhatsApp/TikTok/Instagram in memory. Use a test account first; start with the stock camera to validate.

## Build

JDK 17 + Android SDK 34. ./gradlew assembleDebug (GitHub Actions workflow builds it as an artifact).
