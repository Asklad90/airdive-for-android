# AirDive for Android

AirDive is a native Kotlin **voice and live-screen phone-control copilot for Android 11+** — no root, no PC, and no ADB required. Bring your own **Gemini API key** (Google AI Studio free tier supported) plus an optional free OpenRouter / Groq backup key.

## Highlights (v4.8.0)

- **Dual Engine (Gemini Live + Smart Turn Auto-Fallback):**
  - Connects via real-time Gemini Live WebSockets (`gemini-live-1` / `gemini-4-live`) and automatically falls back to **Smart Turn** (zero idle quota burn, rotating across Gemini Flash/Flash-Lite REST models and optional OpenAI-compatible backup providers) if Live quota runs out.
  - **LocalFastPath (0 API calls):** Instant on-device execution for common commands (open apps, scroll, screenshot, flashlight, volume, brightness, media controls, timers, alarms, quick screen monitors, and repeat loops).
- **Live Screen Vision + Offline On-Device ML Kit OCR:**
  - Streams live screen frames via Android `MediaProjection` (with Accessibility screenshot fallback) and inspects the live Accessibility UI tree with `[N/M]` duplicate-label disambiguation and `[overlapped]` occlusion warnings.
  - Automatically runs bundled **offline ML Kit Latin OCR** on sparse canvases (Unity/OpenGL games, WebGL, custom views) to extract exact text coordinates, detect painted loading bars, and support canvas popup monitoring.
  - Includes a **Blank-Frame Readiness Guard** that retries empty black/white transition frames before sending them to the model.
- **Persistent Tasks, Screen Monitoring & Active Game Playing:**
  - **`watch_screen`:** Continuously monitors the screen locally (0 API calls) and taps target popups (`OK`, `Allow`, `Skip`, `Claim`, `Retry`, etc.) every time they appear until you say `"stop"`.
  - **`repeat_action`:** Repeats taps, swipes, long-press holds (up to 5 s), scrolls, or keys indefinitely at configurable intervals.
  - **Continuous Game Mode:** Up to 250 continuous steps, sliding 8-turn history window, expanded fast flicks (50 ms) and joystick drags (up to 3 s), raw canvas taps, and live `"stop playing"` voice interruption.
- **Human Patience & Loading Awareness:**
  - Detects browser `"Stop loading"` buttons, active `ProgressBar` widgets (including thin 2 px+ browser bars), loading/processing text, and OCR-read game loading screens (`Loading 42%...`), waiting locally with 0 API calls instead of tapping or backing out prematurely.
- **Memory & Encrypted Secrets:**
  - Save reusable routines (e.g., `task 33`) and sensitive values (like a PIN) in **Settings → Memory**.
  - Secrets are encrypted on-device with **Android Keystore (AES-256-GCM)**; the AI only ever sees a placeholder like `{{secret:bank_pin}}` while AirDive types or enters the real value locally and redacts it from logs.
- **Privacy & Safety:**
  - 100% BYOK — no API keys are bundled or logged.
  - Built-in **Safety Gate** pauses before high-risk actions (Send, Pay, Transfer, Delete) unless you explicitly enable **Allow all commands**.
  - Disk-persistent Activity & crash log for easy troubleshooting.

## Quick Setup on Android (11+)

1. Build or install the APK on an Android 11+ (`minSdk 30`) device.
2. Paste a Gemini API key from [Google AI Studio](https://aistudio.google.com/apikey) (and optionally a free OpenRouter / Groq backup key).
3. Grant **Microphone**, **Notifications**, **Display over other apps**, and **Accessibility Service** (*AirDive Live Screen Control*).
   - *Android 13+ sideload note:* If the Accessibility toggle is greyed out, open **Settings → Apps → AirDive → ⋮ → Allow restricted settings**, then enable it.
4. Tap **Start** and command AirDive by voice or text from the floating orb.

## Build & Test From Source

Requires JDK 21 and Android SDK (compileSdk/targetSdk 35):

```bash
GEMINI_API_KEY="" gradle testDebugUnitTest assembleDebug --no-daemon
```

- Runs all **49 JVM unit tests** (accessibility tree labeling, loop guard, safety guard, memory/secret redaction, persistent task rules, loading detection, blank-frame guard, and OCR screen merging).
- Output APK: `app/build/outputs/apk/debug/app-debug.apk`
