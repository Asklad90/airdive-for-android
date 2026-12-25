# AirDive for Android

AirDive is a native Kotlin **voice and live-screen phone-control copilot for Android 11+** — no root, no PC, and no ADB required. Bring your own **Gemini API key** (Google AI Studio free tier supported) plus an optional free OpenRouter / Groq backup key.

## Highlights (v5.1.0)

- **Phone Intelligence & Capability (Phase 3):**
  - **Replayable Recipes (0 API calls on repeats):** Automatically saves verified tool sequences after successful runs and replays them locally with `ok && screenChanged` checks, falling back to the model only if the UI diverges (and self-healing stale recipes after 2 failures).
  - **Durable Tasks:** Persists active multi-step checkpoints to disk so `"continue"` resumes cleanly even across service restarts or reconnects.
  - **Notify, Don't Tap (`watch_screen` `notify_only=true`):** Watches for any visible text (via Accessibility or offline ML Kit OCR) and fires a high-priority alert notification without tapping, with timeout support and a one-tap **Cancel Task** button.
  - **Steerable Controls & `"Show me"` Mode:** Ongoing notification adds **Pause/Resume** alongside Mute & Stop; `"Show me where ..."` highlights controls with `annotate_screen` without touching them.
  - **Per-App Quirks, Spend Guard, Two-Failures-Then-Ask & Paraphrase-Proof FastPath:** Learns per-package tap/scroll hints, enforces a per-session call budget (`"continue"` extends it), routes tree-only ticks to Flash-Lite first, pauses to ask after 2 consecutive failures in the same app, and matches natural paraphrases like `"throw on the torch"`, `"dim the screen"`, or `"fire up spotify"` locally with 0 API calls.
- **Trust & Instant Stop (Zero Gestures After Stop):**
  - Monotonic **`instructionEpoch`** checked immediately before every gesture and accessibility click; user touch, pause, stop, or Live `ToolCallCancellation` cancels in-flight jobs and aborts queued taps instantaneously, and Smart Turn HTTP requests cancel cleanly via `suspendCancellableCoroutine`.
  - Self-rearming **`VoiceTurnCapture`** keeps the mic listening through continuous/game runs so saying `"stop"` always works.
  - Real-target **`SafetyGuard`** inspects the actual node under `(x,y)` taps, covers `double_tap`, `press_key("enter")`, `watch_screen`, and `repeat_action`, and raises actionable **Allow / Deny** notifications in orb-less Minimal HUD mode.
  - Unified fatal-error teardown with one-tap **Retry** notification and explicit step-limit pause/resume (`"continue"`).
- **Freshness, Cost & Security:**
  - **`PendingFrameGate`** trailing decode, continuous live `MediaProjection` streaming, `VirtualDisplay` rotation reconfigure, cached UI tree + depth-limited `quickLoadingProbe()`, carry-forward post-action captures, sensitive password/PIN masking before upload, **`VisionGate`** tree-only mode + `look {reason}`, decoupled `SessionBus.micLevel` / `SessionBus.logs` flows, bitmap-direct ML Kit OCR, and **Android Keystore (AES-256-GCM)** encryption for both saved API keys and Memory secrets.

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
