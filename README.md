# Dhwani Shield

On-device real-time deepfake voice detector for live Android phone calls (optimized for **Malayalam**, **English**, and **Manglish**).

## Features

- **100% Offline On-Device Inference** — Runs a dual INT8 ONNX ensemble directly inside Android via `onnxruntime-android` (`1.32.0`), with zero laptop or internet required during calls:
  - **Dhwani INT8** (`ayush2635/Dhwani-Multilingual-Deepfake-Audio-Detection-Model`, `Wav2Vec2 XLS-R 300M + AASIST`, `339.1 MB`) — primary Malayalam / Indic / English model (`[real, fake]`).
  - **MelodyMachine V2 INT8** (`MelodyMachine/Deepfake-audio-detection-V2`, `Wav2Vec2-Base`, `116.5 MB`) — corroborator model (`[fake, real]`).
  - **Weighted Fusion:** `0.80 × DHW + 0.20 × MM` with speech-band (`300–3400 Hz`) adaptive VAD, EMA smoothing (`α = 0.55`), 2-window hysteresis, and ultra-high-confidence fast-track (`≥ 0.95`).
- **Shizuku `VOICE_DOWNLINK` Call Capture** — AIDL-backed `UserService` (`dev.rikka.shizuku:api` & `provider` `13.1.5`) with Android 12–16 `com.android.shell` `AttributionSource` handling to capture 16 kHz mono 16-bit PCM incoming call audio.
- **Automatic Live Call Monitoring** — Foreground service (`CallMonitorService`, `specialUse`) watches call state (`TelephonyCallback.CallStateListener`), auto-starts analysis on active calls (`OFFHOOK`), stops cleanly on hang-up (`IDLE`), and posts high-priority heads-up **`DEEPFAKE VOICE DETECTED`** alerts.
- **Live Calibration & Logging** — Adjustable threshold slider (default **`60%`**, persisted in `SharedPreferences`), live `DHW` / `MM` / `RMS` / `VOICE` / latency readouts, and automatic CSV logging to `predictions_v2.csv`.
- **Optional Laptop Server & Calibration Tools** — Includes [server.py](server.py) (FastAPI + WebSocket `/ws/live-call`) and [calibrate_malayalam.py](calibrate_malayalam.py) for FP32 vs INT8 benchmarking on WAV clips.

## Download APK

Grab the all-in-one offline APK (`DhwaniShield-v1.3.apk`, Android 11+, `arm64-v8a`) from the [Releases](../../releases) page.

### Quick Setup on Android
1. Install **DhwaniShield-v1.3.apk** (allow *"Install unknown apps"* if prompted).
2. Install **Shizuku** from the Play Store and start it via **Wireless Debugging** (or root).
3. Open **Deepfake Detector** — both ONNX models auto-extract once on first launch.
4. Tap **Grant Shizuku Permission**.
5. Toggle **Auto-Detect Live Calls** **ON** and allow **Phone** + **Notifications**.

## Repository Structure

```text
├── deepfake_detector_app/   # Flutter Android app (Kotlin MethodChannel, AIDL UserService, ONNX Runtime)
├── server.py                # Optional FastAPI WebSocket server running Dhwani FP32 ONNX
├── calibrate_malayalam.py   # Offline FP32 vs INT8 benchmark & threshold sweep script
└── requirements.txt         # Python dependencies for server & calibration
```

## Notes

- Large model weights (`*.onnx`) and built APKs (`*.apk`) are excluded from Git and distributed via GitHub Releases.
- `VOICE_DOWNLINK` capture via non-root Shizuku works on supported devices (tested on Samsung `SM-S942B`, Android 16); availability may vary by OEM ROM.
