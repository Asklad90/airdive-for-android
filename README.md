# AirDive for Android

AirDive is a native Kotlin **voice and live-screen phone-control copilot for Android 11+** — no root, no PC, and no ADB required. Bring your own **Gemini API key** (Google AI Studio free tier supported) plus an optional free OpenRouter / Groq backup key.

## Highlights (v5.0.0)

- **Trust & Instant Stop (Zero Gestures After Stop):**
  - Monotonic **`instructionEpoch`** checked immediately before every gesture and accessibility click; user touch, pause, stop, or Live `ToolCallCancellation` cancels in-flight jobs and aborts queued taps instantaneously, and Smart Turn HTTP requests cancel cleanly via `suspendCancellableCoroutine`.
  - Self-rearming **`VoiceTurnCapture`** keeps the mic listening through continuous/game runs so saying `"stop"` always works.
  - Real-target **`SafetyGuard`** inspects the actual node under `(x,y)` taps, covers `double_tap`, `press_key("enter")`, `watch_screen`, and `repeat_action`, and raises actionable **Allow / Deny** notifications in orb-less Minimal HUD mode.
  - Unified fatal-error teardown with one-tap **Retry** notification and explicit step-limit pause/resume (`"continue"`).
- **Freshness & Privacy:**
  - **`PendingFrameGate`** in `LiveScreenStreamEngine` schedules a trailing decode so the last visual transition is never dropped, and only advances frame timestamps once pixels exist.
  - Continuous live `MediaProjection` streaming while thinking/acting, automatic `VirtualDisplay` reconfiguration on screen rotation, cached Accessibility tree snapshots with depth-limited `quickLoadingProbe()`, carry-forward post-action captures (eliminating double `takeScreenshot()`), and **sensitive password/PIN field masking** before JPEG upload.
- **Cost & Smoothness:**
  - **`VisionGate`** sends Accessibility trees alone on rich follow-up screens (cutting image uploads and tokens) with an on-demand **`look {reason}`** tool for visual inspection.
  - Dedicated `SessionBus.micLevel` and `SessionBus.logs` flows remove 10 Hz Activity log rebuild jank; atomic `SessionBus.update` with async batched disk logging and redacted tool args.
  - **Bitmap-direct ML Kit OCR** (zero JPEG decode round-trip) and bulk `getPixels()` luma outlines.
- **Dual Engine, Persistent Tasks, Loading Awareness & Encrypted Secrets:**
  - Gemini Live + Smart Turn auto-fallback + 0-API-call `LocalFastPath`, `watch_screen`, `repeat_action`, Continuous Game Mode (up to 250 steps), human-patience `LoadingDetector`, and **Android Keystore (AES-256-GCM)** encryption for both saved API keys and Memory secrets.

## Quick Setup on Android (11+)

1. Build or install the APK on an Android 11+ (`minSdk 30`) device.
2. Paste a Gemini API key from [Google AI Studio](https://aistudio.google.com/apikey) (and optionally a free OpenRouter / Groq backup key).
3. Grant **Microphone**, **Notifications**, **Display over other apps**, and **Accessibility Service** (*AirDive Live Screen Control*).
   - *Android 13+ sideload note:* If the Accessibility toggle is greyed out, open **Settings → Apps → AirDive → ⋮ → Allow restricted settings**, then enable it.
4. Tap **Start** and command AirDive by voice or text from the floating orb.

## Build & Test From Source

Requires JDK 17+ (tested on JDK 21, `jvmTarget = 17`) and Android SDK (`compileSdk`/`targetSdk 35`):

```bash
GEMINI_API_KEY="" gradle testDebugUnitTest assembleDebug --no-daemon
```

- Runs all JVM unit tests (trust/epoch/stale-frame/mic-rearm/VisionGate, accessibility tree labeling, loop guard, safety guard, memory/secret redaction, persistent task rules, loading detection, blank-frame guard, and OCR screen merging).
- Output APK: `app/build/outputs/apk/debug/app-debug.apk`
